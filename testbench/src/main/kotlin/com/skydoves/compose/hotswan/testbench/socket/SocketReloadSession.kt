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
@file:OptIn(com.skydoves.compose.hotswan.interpreter.runtime.InternalHotSwanApi::class)

package com.skydoves.compose.hotswan.testbench.socket

import com.skydoves.compose.hotswan.interpreter.runtime.ClassTable
import com.skydoves.compose.hotswan.interpreter.runtime.HotSwanV2Server
import com.skydoves.compose.hotswan.interpreter.runtime.InterpreterDispatcher
import com.skydoves.compose.hotswan.interpreter.runtime.MainThreadExecutor
import com.skydoves.compose.hotswan.interpreter.runtime.PortFilePersistence
import com.skydoves.compose.hotswan.interpreter.runtime.RecomposerInvalidator
import com.skydoves.compose.hotswan.interpreter.runtime.ReflectionArtBridge
import com.skydoves.compose.hotswan.protocol.Version
import com.skydoves.compose.hotswan.testbench.fastpath.CompileResult
import com.skydoves.compose.hotswan.testbench.fastpath.InProcessCompiler
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URLClassLoader
import java.util.Base64

/**
 * The socket round trip: a real [HotSwanV2Server] on an ephemeral loopback port, fed by the shipped pusher
 * ([RealPusher]) exactly as `./gradlew hotReload` feeds a device.
 *
 * ```
 * start()    compile -> ClassTable + ReflectionArtBridge + InterpreterDispatcher -> baseline -> HotSwanV2Server
 * reload()   compile the edit -> Base64 classes -> the pusher's frame writer and sendAndReceive -> 0x12 reply
 * dispatch() run the body that arrived over the wire
 * ```
 *
 * Covers transport, framing, the accept/refuse gate, port negotiation, and the server's `Protocol` against the pusher's
 * hand-rolled JSON. Does not cover the screen (an `Ok` means the ClassTable took the bytes; under [InlineMainThread] the
 * recompose even runs before the reply), `adb`, the task action's other steps, ART, DEX, the JNI agent or Kotlin/Native.
 *
 * @param workRoot scratch root; one subdirectory per compile, never reused.
 * @param basePort the port to bind; reserve one with [freeLoopbackPort].
 * @param portScanRange 1 for an exact bind, more for a scan window.
 */
public class SocketReloadSession(
  public val fixtureDir: File,
  private val workRoot: File,
  public val basePort: Int = freeLoopbackPort(),
  private val portScanRange: Int = 1,
  private val appIdentity: String = "",
) : AutoCloseable {

  /** Constant per session: the server latches `RESTART_REQUIRED` on a second buildId, so pass one to [reload] to test that. */
  public val buildId: String = "testbench-" + java.util.UUID.randomUUID()

  /** Records the port the server publishes through `PortFilePersistence.writePort`, the product's own channel. */
  public val portFile: RecordingPortFile = RecordingPortFile()

  /** Every main-thread post the server made, run inline. See [InlineMainThread]. */
  public val mainThread: InlineMainThread = InlineMainThread()

  public var dispatcher: InterpreterDispatcher? = null
    private set

  private var server: HotSwanV2Server? = null
  private var classLoader: ClassLoader? = null
  private var compiles = 0

  /** The internal names registered as the baseline at [start]: what a push may swap. */
  public var baselineClasses: List<String> = emptyList()
    private set

  /** The port the server actually bound, from [portFile]. Null until it binds, or if it never does. */
  public val boundPort: Int? get() = portFile.written

  /** Compiles the fixture, registers it as the interpreter's baseline, and starts the server; compile errors are results. */
  public fun start(): SocketCycleResult {
    val t0 = System.nanoTime()
    val compiled = compile("base")
    val compileMillis = millisSince(t0)
    if (!compiled.ok) return SocketCycleResult.compileFailed(compiled.errors, compileMillis)

    val loader = URLClassLoader(
      arrayOf(compiled.classesDir.toURI().toURL()),
      SocketReloadSession::class.java.classLoader,
    )
    val table = ClassTable()
    val artBridge = ReflectionArtBridge(loader)
    // As in `DesktopBootstrap`: a class the platform already resolves must not be shadowed as interpreter-resident.
    table.setArtClassProbe { internalName ->
      try {
        artBridge.loadArtClass(internalName)
        true
      } catch (_: ClassNotFoundException) {
        false
      } catch (_: NoClassDefFoundError) {
        false
      }
    }
    val d = InterpreterDispatcher(table, artBridge)
    baselineClasses = compiled.emittedClassInternalNames().onEach { name ->
      d.registerBaseline(File(compiled.classesDir, "$name.class").readBytes())
    }
    dispatcher = d

    val s = HotSwanV2Server(
      d,
      loader,
      basePort = basePort,
      portScanRange = portScanRange,
      portFile = portFile,
      mainThread = mainThread,
      appIdentity = appIdentity,
    )
    s.start()
    server = s
    classLoader = loader
    return SocketCycleResult(
      ok = true,
      verdict = Verdict.BOOTED,
      compileMillis = compileMillis,
      wallMillis = millisSince(t0),
      pushedClasses = emptyList(),
    )
  }

  /**
   * One reload over the fixture's current contents. [buildId] and [port] override the defaults to reach the mismatch
   * guard or a negotiated port; [rewrite] edits the class map before serialization to construct refusals.
   */
  public fun reload(
    buildId: String = this.buildId,
    port: Int = boundPort ?: basePort,
    rewrite: (Map<String, String>) -> Map<String, String> = { it },
  ): SocketCycleResult {
    val t0 = System.nanoTime()
    val compiled = compile("delta")
    val compileMillis = millisSince(t0)
    if (!compiled.ok) return SocketCycleResult.compileFailed(compiled.errors, compileMillis)

    val encoder = Base64.getEncoder()
    val classes = compiled.emittedClassInternalNames().associateWith { name ->
      encoder.encodeToString(File(compiled.classesDir, "$name.class").readBytes())
    }
    val payload = rewrite(classes)

    val t1 = System.nanoTime()
    val reply = RealPusher.push(
      host = "127.0.0.1",
      port = port,
      buildId = buildId,
      compilerPluginVersion = COMPILER_PLUGIN_VERSION,
      interpClasses = payload,
      changedGroupKeys = emptyList(),
    )
    val pushMillis = millisSince(t1)
    val pushMicros = microsSince(t1)

    return SocketCycleResult(
      ok = true,
      verdict = Verdict.of(RealPusher.jsonString(reply, "type")),
      reply = reply,
      message = RealPusher.jsonString(reply, "message").orEmpty(),
      reason = RealPusher.jsonString(reply, "reason").orEmpty(),
      reloadedCount = RealPusher.jsonInt(reply, "reloadedCount") ?: 0,
      appliedCount = RealPusher.jsonInt(reply, "appliedCount") ?: 0,
      refusedClasses = RealPusher.jsonStringArray(reply, "refusedClasses"),
      skippedRClasses = RealPusher.jsonStringArray(reply, "skippedRClasses"),
      pushedClasses = payload.keys.toList(),
      compileMillis = compileMillis,
      pushMillis = pushMillis,
      pushMicros = pushMicros,
      wallMillis = millisSince(t0),
    )
  }

  /** Runs the body that arrived over the wire: an `Ok` reply only says the ClassTable took the bytes. */
  public fun dispatch(internalName: String, nameAndDesc: String, vararg args: Any?): Any? =
    requireNotNull(dispatcher) { "the session is not started" }
      .dispatch(internalName, nameAndDesc, arrayOf(*args))

  /**
   * Stops the server through its `internal` `stop()` (reflection over the mangled name), so no socket, thread or Compose
   * flag leaks into later tests.
   */
  override fun close() {
    val loader = classLoader
    server?.let { s ->
      val stop = s.javaClass.declaredMethods.firstOrNull { it.name == "stop" || it.name.startsWith("stop$") }
      checkNotNull(stop) {
        "HotSwanV2Server.stop() is gone or renamed — the harness cannot free the port it bound. " +
          "Declared methods: " + s.javaClass.declaredMethods.map { it.name }.sorted()
      }
      stop.isAccessible = true
      stop.invoke(s)
    }
    // `start()` enables Compose's hot-reload flag before binding and `stop()` skips a never-bound server, so restore it
    // explicitly; otherwise the process-wide flag stays on.
    if (loader != null) runCatching { RecomposerInvalidator.setHotReloadEnabled(loader, false) }
    server = null
    dispatcher = null
    classLoader = null
  }

  private fun compile(tag: String): CompileResult = InProcessCompiler.compile(
    // Never reuse an output directory: a compile that emitted nothing would leave the previous classes findable.
    workDir = File(workRoot, "$tag-${++compiles}"),
    moduleName = "testbenchsocket$compiles",
    sources = fixtureDir.walkTopDown().filter { it.isFile && it.extension == "kt" }
      .associate { it.relativeTo(fixtureDir).path to it.readText() },
    origins = fixtureDir.walkTopDown().filter { it.isFile && it.extension == "kt" }
      .associate { it.relativeTo(fixtureDir).path to it.absolutePath },
  )

  public companion object {
    /** What the pusher stamps into every request: this HotSwan's version, the only one the server accepts. */
    public const val COMPILER_PLUGIN_VERSION: String = Version.LIBRARY_VERSION

    private fun millisSince(nanos: Long): Long = (System.nanoTime() - nanos) / 1_000_000

    /** The round trip in microseconds: at about a millisecond, the millisecond figure truncates to 0 in a warm JVM. */
    private fun microsSince(nanos: Long): Long = (System.nanoTime() - nanos) / 1_000

    /** An ephemeral loopback port, reserved and released; check [boundPort], since `start()` swallows `BindException`. */
    public fun freeLoopbackPort(): Int = ServerSocket().use {
      it.reuseAddress = true
      it.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
      it.localPort
    }
  }
}

/** How the server answered. Read from the reply's `type` discriminator with the pusher's own parser. */
public enum class Verdict {
  /** No push: the session booted. */
  BOOTED,

  /** `Messages.InterpreterReloadResponse.Ok`. Accepted; see `appliedCount` for how much of it. */
  OK,

  /** `Failed`: the request was refused and nothing was changed. */
  FAILED,

  /** `RestartRequired`: refused, and this process is latched until it is restarted. */
  RESTART_REQUIRED,

  /** The compile never produced anything to push. */
  COMPILE_ERROR,

  /** A `type` the pusher's parser did not recognize. Never expected; loud rather than silent. */
  UNKNOWN,
  ;

  public companion object {
    public fun of(type: String?): Verdict = when (type) {
      "ok" -> OK
      "failed" -> FAILED
      "restart_required" -> RESTART_REQUIRED
      else -> UNKNOWN
    }
  }
}

/** One socket cycle's verdict: the reply as the shipped pusher reads it, plus what it cost. */
public class SocketCycleResult(
  /** The cycle completed a round trip (or a boot). Says nothing about the server's answer. */
  public val ok: Boolean,
  public val verdict: Verdict,
  /** The raw `0x12` payload. Kept whole so a failing assertion can print what actually came back. */
  public val reply: String = "",
  /** `Ok.message`: the partial-refusal channel (R-class skips, decline notes, restructure notes). */
  public val message: String = "",
  /** `RestartRequired.reason` / `Failed.message`, whichever the reply carried. */
  public val reason: String = "",
  public val reloadedCount: Int = 0,
  public val appliedCount: Int = 0,
  /** Classes the ClassTable refused inside an `Ok`: the gate's partial-refusal half. */
  public val refusedClasses: List<String> = emptyList(),
  public val skippedRClasses: List<String> = emptyList(),
  public val pushedClasses: List<String> = emptyList(),
  public val errors: List<String> = emptyList(),
  public val compileMillis: Long = 0,
  public val pushMillis: Long = 0,
  /** The round trip in microseconds; liveness assertions belong here (see `SocketReloadSession.microsSince`). */
  public val pushMicros: Long = 0,
  /** The whole cycle end to end: read the fixture, compile, encode, push, parse. */
  public val wallMillis: Long = 0,
) {

  public val accepted: Boolean get() = verdict == Verdict.OK

  public val refused: Boolean get() = verdict == Verdict.FAILED || verdict == Verdict.RESTART_REQUIRED

  /** `Failed`/`RestartRequired` carry their text under different keys; this is whichever arrived. */
  public val refusalText: String get() = if (reason.isNotBlank()) reason else message

  public fun timings(): String = "$wallMillis ms (compile $compileMillis · push $pushMillis)"

  public override fun toString(): String =
    "$verdict applied=$appliedCount/${pushedClasses.size} refused=$refusedClasses " +
      "message='$message' reason='$reason' ${timings()}"

  public companion object {
    public fun compileFailed(errors: List<String>, compileMillis: Long): SocketCycleResult =
      SocketCycleResult(
        ok = false,
        verdict = Verdict.COMPILE_ERROR,
        errors = errors,
        compileMillis = compileMillis,
      )
  }
}

/** Records the port `HotSwanV2Server.tryBind` publishes, proving the bind happened and where. */
public class RecordingPortFile : PortFilePersistence {

  /** The port the server published, or null if it never bound. */
  public var written: Int? = null
    private set

  /** Every port ever published on this instance, in order. A scan publishes exactly one. */
  public val history: MutableList<Int> = ArrayList()

  public var deleted: Int = 0
    private set

  override fun writePort(port: Int): Boolean {
    written = port
    history += port
    return true
  }

  override fun deletePort() {
    deleted += 1
    written = null
  }
}

/**
 * Runs posts inline on the calling thread (the server's connection thread) and counts them, the test-executor shape
 * `HotSwanV2Server` expects (its `MAX_LITERAL_DRAIN_POLLS` cap exists because inline `postDelayed` never advances time).
 */
public class InlineMainThread : MainThreadExecutor {

  public var posts: Int = 0
    private set

  public var delayedPosts: Int = 0
    private set

  /** Anything a posted block threw. The server swallows some of these; a test should not have to. */
  public val failures: MutableList<Throwable> = ArrayList()

  override fun post(action: () -> Unit) {
    posts += 1
    runCatching(action).onFailure { failures += it }
  }

  override fun postDelayed(delayMs: Long, action: () -> Unit) {
    delayedPosts += 1
    runCatching(action).onFailure { failures += it }
  }
}
