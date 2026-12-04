/*
 * Designed and developed by 2026 skydoves (Jaewoong Eum)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * The host half of the warm Kotlin/Native compiler: one [HotSwanKonanWorkerMain] process per Gradle daemon per
 * Kotlin/Native distribution, reused by every reload delta the session builds.
 *
 * A second run of the same `konanc` command line in the same JVM is much faster than a cold spawn: the
 * difference is JVM boot, class loading of the large compiler jar, and a JIT that a spawn throws away after
 * every save.
 *
 * It is an accelerator, so every failure falls back: everything answers `null`, and the caller then spawns
 * `konanc` ([IosDynamicCacheDriver.runKonanForDelta]). That covers a missing distribution jar, a worker that
 * will not start, a lock this reload could not take, an unparseable frame, a timeout, a dead process, and a
 * failure of the worker rather than of the compiler ([HotSwanKonanWorkerMain.STATUS_WORKER_BROKEN]).
 *
 * That last distinction matters: a non-zero exit reported as the compiler's sends the reload to the full leg,
 * a warm restart that latches `delta-superseded` in the app process, so every later delta is refused until the
 * app restarts. An `OutOfMemoryError` in a long-lived worker says nothing about the developer's code.
 *
 * The dependency caches ([IosDynamicCacheDriver.buildDependencyCaches]) deliberately keep spawning `konanc`:
 * they run concurrently within a dependency level, once per app build, and one serialized worker would trade
 * that concurrency for warmth.
 *
 * Kill switch: `-Dhotswan.iosKonanWorker=false` (a JVM system property, so it reaches the daemon) forces every
 * delta back onto the spawn path.
 */
internal object IosKonanWorkers {

  /** How long a worker may take to connect and say hello before it is written off as un-startable. */
  private const val HANDSHAKE_TIMEOUT_MS: Int = 20_000

  /**
   * How long one delta compile may take before the worker is destroyed and the caller falls back.
   *
   * A bound on a hang, not a performance budget. Enforced as the socket's own `SO_TIMEOUT`, which makes it a
   * real deadline: a blocking read on a pipe cannot be interrupted, so a thread-based timeout would leak one
   * reader per timeout.
   */
  private const val COMPILE_TIMEOUT_MS: Int = 120_000

  /**
   * How long a reload waits for a worker another reload is using before it gives up and spawns.
   *
   * The lock exists because the frames are a conversation and two concurrent compiles would read each other's
   * replies. A `--continue` multi-module save can queue a second delta task behind the first, and making it
   * wait out a whole [COMPILE_TIMEOUT_MS] uninterruptibly would be worse than spawning.
   */
  private const val LOCK_TIMEOUT_MS: Long = 30_000

  /**
   * After this many consecutive failures the worker path stays off for the life of the daemon.
   *
   * Counts compile failures as well as start failures: a worker that starts and then dies on every compile (not
   * enough heap, a wedged LLVM load) would otherwise pay a fresh JVM launch and a timeout on every save.
   */
  private const val FAILURE_BUDGET: Int = 2

  private val workers = ConcurrentHashMap<String, Worker>()
  private val failures = ConcurrentHashMap<String, Int>()
  private val startLocks = ConcurrentHashMap<String, ReentrantLock>()

  /**
   * Runs [arguments] on the warm compiler, or returns `null` when this call must fall back to spawning `konanc`.
   *
   * @param arguments the full command line as [IosKonanInvocation.dynamicCacheArguments] builds it, with the
   *   `konanc` launcher path at index 0. The launcher is dropped: the worker already is the JVM that launcher
   *   would start, and `K2Native` takes the arguments without it.
   * @param info where a fallback says why (INFO level, like the rest of this driver's diagnostics).
   */
  fun run(
    konanHome: File,
    arguments: List<String>,
    info: (String) -> Unit = {},
  ): ToolResult? {
    if (!enabled()) return null
    if (arguments.size < 2) return null
    val jitMode = System.getProperty(PROP_WORKER_JIT)
    val key = workerKey(runCatching { konanHome.canonicalPath }.getOrElse { konanHome.path }, jitMode)
    if ((failures[key] ?: 0) >= FAILURE_BUDGET) return null
    val worker = workerFor(key, konanHome, jitMode, info) ?: return null
    val result = worker.compile(arguments.drop(1), info)
    if (result == null) {
      // Two-argument `remove`: after a concurrent restart, the entry under the key may be a different, healthy
      // worker someone else is compiling on.
      workers.remove(key, worker)
      worker.destroy()
      failures[key] = (failures[key] ?: 0) + 1
      return null
    }
    failures.remove(key)
    return result
  }

  /** Stop every worker. For tests, and for a daemon that wants its children gone before it exits. */
  fun shutdown() {
    workers.keys.toList().forEach { key -> workers.remove(key)?.destroy() }
    failures.clear()
  }

  private fun enabled(): Boolean =
    System.getProperty("hotswan.iosKonanWorker")?.trim()?.lowercase() != "false"

  /** `-Dhotswan.iosKonanWorkerJit=c1` puts the worker back on the C1-only JIT `run_konan` uses. */
  const val PROP_WORKER_JIT: String = "hotswan.iosKonanWorkerJit"

  /**
   * The worker's JIT flags: tiered, unless [mode] is `c1`.
   *
   * `run_konan` pins `-XX:TieredStopAtLevel=1` because it starts one JVM per compile, where C2 never pays for
   * itself. This worker lives across saves, where tiered compilation is clearly faster on warm compiles.
   */
  internal fun workerJitFlags(mode: String?): List<String> =
    if (mode?.trim()?.lowercase() == "c1") listOf("-XX:TieredStopAtLevel=1") else emptyList()

  /** One worker per distribution and JIT mode, so flipping [PROP_WORKER_JIT] starts a worker that has it. */
  internal fun workerKey(konanHomePath: String, mode: String?): String =
    if (workerJitFlags(mode).isEmpty()) konanHomePath else "$konanHomePath#c1"

  /**
   * The worker's command line. `-ea` is what the compiler's own assertions expect and `konan.home` is how it finds
   * its distribution, both as `run_konan` passes them; the JIT is [workerJitFlags]'s. `run_konan` appends
   * `${'$'}JAVA_OPTS` to exactly this list, so [javaOpts] follows the fixed flags.
   */
  internal fun workerCommand(
    java: File,
    konanHome: File,
    classpath: List<File>,
    port: Int,
    token: String,
    jitMode: String?,
    javaOpts: List<String>,
  ): List<String> = buildList {
    add(java.path)
    add("-ea")
    add("-Xmx3G")
    addAll(workerJitFlags(jitMode))
    add("-Dfile.encoding=UTF-8")
    add("-Dkonan.home=${konanHome.path}")
    // Without JAVA_OPTS the dependency caches and the delta would run on different JVM configurations, e.g. a raised
    // compiler heap would apply everywhere except the inner loop.
    addAll(javaOpts)
    add("-cp")
    add(classpath.joinToString(File.pathSeparator) { it.path })
    add(HotSwanKonanWorkerMain::class.java.name)
    add(port.toString())
    add(token)
  }

  private fun workerFor(key: String, konanHome: File, jitMode: String?, info: (String) -> Unit): Worker? {
    workers[key]?.let { live ->
      if (live.isAlive()) return live
      workers.remove(key, live)
      live.destroy()
    }
    // Per key, so a machine with several Kotlin/Native distributions does not serialise one worker's startup behind
    // another's handshake timeout.
    return startLocks.computeIfAbsent(key) { ReentrantLock() }.let { lock ->
      lock.lock()
      try {
        workers[key]?.let { live ->
          if (live.isAlive()) return@let live
          workers.remove(key, live)
          live.destroy()
        }
        val started = startWorker(konanHome, jitMode, info)
        if (started == null) {
          failures[key] = (failures[key] ?: 0) + 1
          null
        } else {
          failures.remove(key)
          workers[key] = started
          started
        }
      } finally {
        lock.unlock()
      }
    }
  }

  private fun startWorker(konanHome: File, jitMode: String?, info: (String) -> Unit): Worker? {
    val embeddable = File(konanHome, EMBEDDABLE_JAR_PATH)
    if (!embeddable.isFile) {
      info("hotswan-ios: no $EMBEDDABLE_JAR_PATH under ${konanHome.path} — this delta spawns konanc")
      return null
    }
    val own = ownClasspathEntry() ?: return null
    val java = konanJavaBinary() ?: return null
    var listener: ServerSocket? = null
    var process: Process? = null
    return try {
      // Port 0 = an ephemeral port; backlog 1 on the loopback address, so nothing off this machine can reach it.
      // The token proves the accepted peer is the process launched here.
      val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).also { listener = it }
      server.soTimeout = HANDSHAKE_TIMEOUT_MS
      val token = newToken()
      val command = workerCommand(java, konanHome, listOf(own, embeddable), server.localPort, token, jitMode, javaOpts())
      val builder = ProcessBuilder(command)
      // This is why the transport is a socket: Kotlin/Native runs the system linker with
      // `redirectOutput(INHERIT)` and `redirectInput(INHERIT)`, so `ld`/`clang`/`dsymutil` inherit these
      // descriptors. Pointing them at DISCARD and /dev/null makes that harmless. See [HotSwanKonanWorkerMain].
      builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
      builder.redirectError(ProcessBuilder.Redirect.DISCARD)
      builder.redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
      // Match `run_konan`: unset the Xcode-injected variables in the distribution's own blacklist and set this
      // flag, so worker output does not differ from the spawn path's.
      envBlacklist(konanHome).forEach { builder.environment().remove(it) }
      builder.environment()["LIBCLANG_DISABLE_CRASH_RECOVERY"] = "1"
      process = builder.start()
      val socket = server.accept()
      socket.tcpNoDelay = true
      socket.soTimeout = HANDSHAKE_TIMEOUT_MS
      if (readLine(socket.getInputStream()) != token) {
        info("hotswan-ios: the warm konanc worker did not prove its identity — this delta spawns konanc")
        socket.close()
        return null
      }
      when (val hello = readLine(socket.getInputStream())) {
        HotSwanKonanWorkerMain.READY -> Unit
        else -> {
          // Keep the worker's own diagnosis: it is the one line that explains why the accelerator is off.
          info(
            "hotswan-ios: the warm konanc worker could not start (" +
              (hello?.removePrefix(HotSwanKonanWorkerMain.UNAVAILABLE) ?: "it said nothing") +
              ") — deltas spawn konanc instead",
          )
          socket.close()
          return null
        }
      }
      socket.soTimeout = COMPILE_TIMEOUT_MS
      info(
        "hotswan-ios: warm konanc worker started for ${konanHome.path} " +
          "(${if (workerJitFlags(jitMode).isEmpty()) "tiered" else "C1-only"} JIT)",
      )
      Worker(process, socket)
    } catch (failure: Exception) {
      info("hotswan-ios: the warm konanc worker could not start ($failure) — deltas spawn konanc instead")
      process?.destroyForcibly()
      null
    } finally {
      runCatching { listener?.close() }
    }
  }

  private fun newToken(): String {
    val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
    return bytes.joinToString("") { "%02x".format(it) }
  }

  /** The distribution's list of environment variables the compiler must not inherit from Xcode. */
  private fun envBlacklist(konanHome: File): List<String> =
    runCatching { File(konanHome, "tools/env_blacklist").readLines() }
      .getOrDefault(emptyList())
      .map { it.trim().trimEnd('\r') }
      .filter { it.isNotEmpty() }

  /**
   * The same `java` the spawned `konanc` would use, which is not always this daemon's own.
   *
   * `run_konan` resolves `$JAVA_HOME/bin/java` when it is executable and otherwise falls back to `java` on `PATH`;
   * the Gradle daemon's `java.home` may differ from both. Using the daemon's JVM could compile the reload delta on a
   * different runtime from the one that built every cache it links against.
   */
  private fun konanJavaBinary(): File? {
    val fromEnv = System.getenv("JAVA_HOME")?.takeIf { it.isNotBlank() }
      ?.let { File(File(it, "bin"), "java") }
      ?.takeIf { it.isFile && it.canExecute() }
    return fromEnv ?: File(File(System.getProperty("java.home"), "bin"), "java").takeIf { it.isFile }
  }

  /** `${'$'}JAVA_OPTS` as `run_konan` splits it: on whitespace, empties dropped. */
  private fun javaOpts(): List<String> =
    System.getenv("JAVA_OPTS").orEmpty().split(Regex("\\s+")).filter { it.isNotBlank() }

  /** The jar (or classes directory) this plugin is loaded from: the worker's own half of its classpath. */
  private fun ownClasspathEntry(): File? = runCatching {
    File(HotSwanKonanWorkerMain::class.java.protectionDomain.codeSource.location.toURI())
  }.getOrNull()?.takeIf { it.exists() }

  /**
   * Reads one handshake line, byte at a time. Not a `BufferedReader`: the same stream carries binary frames
   * immediately afterwards, and a buffered reader would swallow the head of the first one.
   */
  private fun readLine(stream: InputStream): String? {
    val out = StringBuilder()
    while (true) {
      val byte = stream.read()
      if (byte < 0) return if (out.isEmpty()) null else out.toString()
      if (byte == '\n'.code) return out.toString()
      out.append(byte.toChar())
      if (out.length > 4_096) return out.toString()
    }
  }

  private const val EMBEDDABLE_JAR_PATH = "konan/lib/kotlin-native-compiler-embeddable.jar"

  /**
   * One warm compiler process and the socket that carries the whole conversation with it.
   *
   * Serialized by [lock] because two concurrent compiles would interleave requests and read each other's replies.
   * Every exit from [compile] that is not a clean reply destroys this worker before returning, under the lock, so a
   * second reload can never write into a stream a timed-out read is still sitting on.
   */
  private class Worker(private val process: Process, private val socket: Socket) {

    private val lock = ReentrantLock()

    @Volatile
    private var broken = false

    fun isAlive(): Boolean = !broken && process.isAlive && !socket.isClosed

    fun destroy() {
      broken = true
      // Closing the socket unblocks a read the deadline has abandoned; killing the process frees its memory. Both,
      // in that order, and neither may throw.
      runCatching { socket.close() }
      runCatching { if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly() }
    }

    fun compile(arguments: List<String>, info: (String) -> Unit): ToolResult? {
      if (!lock.tryLock(LOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
        info("hotswan-ios: the warm konanc worker was busy — this delta spawns konanc instead")
        // Not a worker failure: it is healthy and in use. Answer `null` without destroying it so this reload spawns
        // while the other keeps its warm compiler.
        return null
      }
      try {
        if (!isAlive()) return null
        val reply = runCatching {
          HotSwanKonanWorkerMain.writeRequest(socket.getOutputStream(), arguments)
          HotSwanKonanWorkerMain.readResponse(socket.getInputStream())
        }.getOrElse { failure ->
          info("hotswan-ios: the warm konanc worker failed ($failure) — this delta spawns konanc instead")
          destroy()
          return null
        }
        if (reply == null) {
          info("hotswan-ios: the warm konanc worker closed its connection — this delta spawns konanc")
          destroy()
          return null
        }
        if (reply[0] as Int != HotSwanKonanWorkerMain.STATUS_COMPILER) {
          // The worker broke, which says nothing about the source. Reporting it as a compiler exit would send this
          // reload to the full leg (a warm restart that latches `delta-superseded`). Spawn instead.
          info(
            "hotswan-ios: the warm konanc worker broke, so this delta spawns konanc instead " +
              "(${(reply[2] as String).lineSequence().firstOrNull().orEmpty().take(200)})",
          )
          destroy()
          return null
        }
        return ToolResult(reply[1] as Int, reply[2] as String)
      } finally {
        if (lock.isHeldByCurrentThread) lock.unlock()
      }
    }
  }
}
