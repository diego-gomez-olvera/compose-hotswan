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
package com.skydoves.compose.hotswan.device

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A Gradle build run through a kept Tooling API connection, seen as a [Process].
 *
 * A kept connection avoids a client JVM start and daemon handshake on every save. Everything around the
 * spawn (the cancel registry, the polled wait, the SIGTERM-then-SIGKILL escalation, the stdout reader) is
 * written against [Process], so the build is wrapped in one: [destroy] cancels it through the token, the
 * output reaches [getInputStream] (or the file the [ProcessBuilder] redirected to), and the exit code is 0
 * for a successful build. A failure is printed the way the Gradle client prints it ([renderGradleFailure]),
 * because the failure parsers read that block and the Tooling API reports it as an exception instead.
 *
 * [run] executes the build on this object's own thread and returns normally for a success; [cancel] is the
 * Tooling API's cancellation token. When [run] throws [ToolingUnavailable] (the Tooling API itself failed,
 * not the build), the same save runs through [fallback], a spawned `./gradlew`, whose output and exit code
 * become this one's.
 */
internal class ToolingApiProcess(
  outputFile: File?,
  private val cancel: () -> Unit,
  private val fallback: (() -> Process)? = null,
  onFallback: (String) -> Unit = {},
  run: (out: OutputStream) -> Unit,
) : Process() {
  private val pipe = BytePipe()
  private val done = CountDownLatch(1)

  @Volatile private var exit = -1

  @Volatile private var spawned: Process? = null

  @Volatile private var cancelled = false

  init {
    Thread({
      val out: OutputStream = outputFile?.let { FileOutputStream(it) } ?: pipe.sink
      try {
        try {
          run(out)
          exit = 0
        } catch (unavailable: ToolingUnavailable) {
          val spawn = fallback
          if (spawn == null || cancelled) throw unavailable.cause ?: unavailable
          onFallback("Gradle through the Tooling API failed (${unavailable.cause?.javaClass?.simpleName}: " +
            "${unavailable.cause?.message?.take(200)}); this save spawns ./gradlew instead")
          val child = spawn()
          spawned = child
          if (cancelled) child.destroy()
          if (outputFile == null) child.inputStream.copyTo(out)
          exit = child.waitFor()
        }
      } catch (failure: Throwable) {
        exit = 1
        runCatching { out.write(renderGradleFailure(failure).toByteArray(Charsets.UTF_8)) }
      } finally {
        runCatching { out.close() }
        pipe.sink.close()
        done.countDown()
      }
    }, "hotswan-gradle-tooling").apply { isDaemon = true }.start()
  }

  override fun getInputStream(): InputStream = pipe.source

  override fun getErrorStream(): InputStream = InputStream.nullInputStream()

  override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()

  override fun waitFor(): Int {
    done.await()
    return exit
  }

  override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = done.await(timeout, unit)

  override fun exitValue(): Int {
    if (done.count > 0) throw IllegalThreadStateException("the Gradle build is still running")
    return exit
  }

  override fun isAlive(): Boolean = done.count > 0

  /** A cancel, as SIGTERM is for the `gradlew` client: the daemon stops the build and stays healthy. */
  override fun destroy() {
    if (!isAlive) return
    cancelled = true
    spawned?.destroy() ?: cancel()
  }

  override fun destroyForcibly(): Process {
    if (!isAlive) return this
    cancelled = true
    spawned?.destroyForcibly() ?: cancel()
    return this
  }
}

/** The Tooling API failed to run a build at all (not a build that failed); [ToolingApiProcess] spawns instead. */
internal class ToolingUnavailable(cause: Throwable) : Exception(cause)

/**
 * The CLI's failure block for a build the Tooling API reported by exception: `* What went wrong:` and the cause chain
 * as `>` lines, then `BUILD FAILED`, which is what `extractGradleFailureBody` and the task-not-found readers parse. The
 * Tooling API's own wrappers ("Could not execute build using …") say nothing about the build and are skipped.
 */
internal fun renderGradleFailure(failure: Throwable): String {
  val chain = generateSequence(failure) { it.cause.takeIf { c -> c !== it } }.take(MAX_FAILURE_DEPTH).toList()
  val messages = chain.mapNotNull { it.message?.trim()?.takeIf(String::isNotEmpty) }
    .filterNot { msg -> TOOLING_WRAPPER_HEADS.any { msg.startsWith(it) } }
    .fold(ArrayList<String>()) { acc, msg -> if (acc.lastOrNull() != msg) acc += msg; acc }
  val body = if (messages.isEmpty()) {
    listOf(failure.javaClass.simpleName)
  } else {
    listOf(messages.first()) + messages.drop(1).mapIndexed { depth, msg -> "   ".repeat(depth) + "> " + msg.replace("\n", " ") }
  }
  return "\nFAILURE: Build failed with an exception.\n\n* What went wrong:\n" + body.joinToString("\n") + "\n\nBUILD FAILED\n"
}

private val TOOLING_WRAPPER_HEADS = listOf(
  "Could not execute build using",
  "Could not run build action using",
  "Could not fetch model of type",
)

private const val MAX_FAILURE_DEPTH = 12

/**
 * The spawned command as a Tooling API build: tasks and arguments, or null when a token has no Tooling API form. The
 * Tooling API always runs a daemon and writes plain text, so `--daemon` and `--console=plain` are dropped; anything
 * else that starts with `-` is an argument, and every other token (after the `gradlew` path) is a task.
 */
internal fun toolingInvocationOf(command: List<String>): ToolingInvocation? {
  if (command.isEmpty()) return null
  val tasks = ArrayList<String>()
  val args = ArrayList<String>()
  for (token in command.drop(1)) {
    when {
      token == "--daemon" || token == "--console=plain" -> Unit
      token == "--no-daemon" || token.startsWith("--console") -> return null
      token.startsWith("-") -> args += token
      else -> tasks += token
    }
  }
  return ToolingInvocation(tasks, args)
}

internal data class ToolingInvocation(val tasks: List<String>, val arguments: List<String>)

/** A byte queue in place of `PipedInputStream`, whose writer-thread liveness check breaks on the Tooling API's own threads. */
private class BytePipe {
  private val queue = LinkedBlockingQueue<ByteArray>()

  val sink: OutputStream = object : OutputStream() {
    @Volatile private var closed = false

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
      if (closed || len <= 0) return
      queue.put(b.copyOfRange(off, off + len))
    }

    override fun close() {
      if (closed) return
      closed = true
      queue.put(EOF)
    }
  }

  val source: InputStream = object : InputStream() {
    private var chunk: ByteArray? = null
    private var pos = 0
    private var eof = false

    private fun next(): ByteArray? {
      if (eof) return null
      chunk?.let { if (pos < it.size) return it }
      val taken = queue.take()
      if (taken === EOF) {
        eof = true
        return null
      }
      chunk = taken
      pos = 0
      return taken
    }

    override fun read(): Int {
      val c = next() ?: return -1
      return c[pos++].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      if (len == 0) return 0
      val c = next() ?: return -1
      val n = minOf(len, c.size - pos)
      System.arraycopy(c, pos, b, off, n)
      pos += n
      return n
    }
  }

  private companion object {
    val EOF = ByteArray(0)
  }
}

/**
 * Starts the Gradle build [pb] describes: through a kept Tooling API connection when [toolingApi] is on and
 * the command has a Tooling API form, else by spawning it. Any failure to start that way (the IDE's Gradle
 * plugin absent, a connection refused) spawns instead and says why through [onFallback], once per cause,
 * so a missing accelerator never costs a save. A build that starts and then fails is reported as usual.
 */
internal fun startGradleBuild(pb: ProcessBuilder, toolingApi: Boolean, onFallback: (String) -> Unit): Process {
  if (!toolingApi) return pb.start()
  val invocation = toolingInvocationOf(pb.command()) ?: return pb.start()
  val projectDir = pb.directory() ?: return pb.start()
  val outputFile = pb.redirectOutput().file()
  return try {
    GradleToolingLauncher.start(projectDir, invocation, HashMap(pb.environment()), outputFile, fallback = { pb.start() }, onFallback)
  } catch (failure: Throwable) {
    val cause = "${failure.javaClass.simpleName}: ${failure.message?.take(200)}"
    if (reportedToolingFallbacks.add(failure.javaClass.name)) {
      onFallback("Gradle through the Tooling API unavailable ($cause); spawning ./gradlew instead")
    }
    pb.start()
  }
}

private val reportedToolingFallbacks: MutableSet<String> = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())
