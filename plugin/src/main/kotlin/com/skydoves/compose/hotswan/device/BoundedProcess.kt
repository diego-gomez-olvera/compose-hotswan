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

import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/*
 * Bounded child processes.
 *
 * Every spawn in the IDE plugin (`xcrun simctl`, `adb`, `gradlew`) runs a child the plugin does not
 * control, from a thread the user needs back (device polls, the reload coroutine, the HTTP bridge).
 *
 * [runCommandBounded]: reading stdout to EOF before `waitFor` makes the timeout unenforceable, because
 * EOF arrives only when the child exits, so a wedged CoreSimulator or `adb` parks the caller forever.
 * Stdout is drained on a daemon thread and the caller waits on the deadline instead.
 *
 * [awaitProcessOrCancel]: `Job.cancel()` cannot interrupt a blocking `waitFor`, so a cancelled reload
 * would keep a Gradle or Kotlin/Native build running for minutes while the next save starts on the same
 * incremental caches. Waiting in slices makes a cancel observable, and killing the child makes it real.
 *
 * `HotReloadService.kt`'s `drainProcessBounded` is a test-only variant for an already-started process;
 * production spawn sites use [runCommandBounded].
 */

/** [BoundedCommandResult.exitCode] when the deadline expired and the child was killed. */
internal const val COMMAND_TIMED_OUT: Int = -1

/** [BoundedCommandResult.exitCode] when the child could not be started at all. */
internal const val COMMAND_NOT_SPAWNED: Int = -2

/** How long the drain thread is given to hand over the tail a child writes just before it exits. */
private const val PROCESS_DRAIN_JOIN_MS: Long = 2_000L

/** Slice length for [awaitProcessOrCancel]'s wait: how stale a cancel observation can be. */
internal const val PROCESS_CANCEL_POLL_MS: Long = 250L

/** How long a child gets to honour `SIGTERM` before [awaitProcessOrCancel] escalates to `SIGKILL`. */
internal const val PROCESS_CANCEL_GRACE_MS: Long = 5_000L

/** Read-buffer size for the drain thread. */
private const val PROCESS_DRAIN_CHUNK: Int = 8 * 1024

/**
 * What one bounded child produced: its [exitCode] (or the negative [COMMAND_TIMED_OUT] /
 * [COMMAND_NOT_SPAWNED], which cannot be mistaken for a clean exit) and whatever it wrote to stdout.
 */
internal class BoundedCommandResult(val exitCode: Int, val output: String) {
  /** The deadline expired and the child was killed; [output] is a partial, possibly empty prefix. */
  val timedOut: Boolean get() = exitCode == COMMAND_TIMED_OUT

  /** The child ran to completion inside the deadline and exited 0. */
  val succeeded: Boolean get() = exitCode == 0

  /** [output] only when the child exited 0 inside the deadline. */
  fun outputOrNull(): String? = output.takeIf { succeeded }
}

/**
 * Runs [builder] to completion under an enforced [timeoutMs], returning its stdout and exit code.
 *
 * Stdout is drained by a daemon thread while the calling thread waits, so the deadline binds however the
 * child behaves; at the deadline the child is `destroyForcibly()`d, which also releases the drain thread.
 *
 * An undrained stderr pipe can wedge a child too, so a builder that neither merges nor redirects stderr
 * is switched to `DISCARD`. Callers that want error text use `redirectErrorStream(true)`.
 *
 * Never throws: a spawn failure is [COMMAND_NOT_SPAWNED] with the exception message as [output].
 */
internal fun runCommandBounded(builder: ProcessBuilder, timeoutMs: Long): BoundedCommandResult {
  if (!builder.redirectErrorStream() && builder.redirectError() == ProcessBuilder.Redirect.PIPE) {
    builder.redirectError(ProcessBuilder.Redirect.DISCARD)
  }
  val process = try {
    builder.start()
  } catch (e: Exception) {
    return BoundedCommandResult(COMMAND_NOT_SPAWNED, e.message.orEmpty())
  }
  // ByteArrayOutputStream's methods are synchronized, which publishes the drained bytes to the reader below.
  val collected = ByteArrayOutputStream()
  val drain = Thread({
    try {
      val chunk = ByteArray(PROCESS_DRAIN_CHUNK)
      process.inputStream.use { stream ->
        while (true) {
          val n = stream.read(chunk)
          if (n < 0) break
          collected.write(chunk, 0, n)
        }
      }
    } catch (_: Exception) {
      // The deadline closed the pipe under this read; that is the bound working, not a failure.
    }
  }, "hotswan-process-drain")
  drain.isDaemon = true
  drain.start()

  val exited = try {
    process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
  } catch (_: InterruptedException) {
    Thread.currentThread().interrupt()
    false
  }
  if (!exited) {
    process.destroyForcibly()
    drain.join(PROCESS_DRAIN_JOIN_MS)
    return BoundedCommandResult(COMMAND_TIMED_OUT, String(collected.toByteArray(), Charsets.UTF_8))
  }
  // The child has exited, so its stdout is at EOF; the join catches the tail. A grandchild holding the
  // pipe open cannot extend this past the join.
  drain.join(PROCESS_DRAIN_JOIN_MS)
  return BoundedCommandResult(process.exitValue(), String(collected.toByteArray(), Charsets.UTF_8))
}

/** Whether this JVM runs on Windows, where `gradlew.bat` runs the Gradle client as a child of `cmd.exe`. */
internal val HOST_IS_WINDOWS: Boolean = System.getProperty("os.name").orEmpty().lowercase().contains("win")

/**
 * Ends the Gradle client [process] runs, which on Windows is not [process]: `gradlew.bat` runs in
 * `cmd.exe` and starts the client as its child, and `destroy()` ends only `cmd.exe`. The direct children
 * are therefore ended too, read before the wrapper goes, and never deeper: a daemon the client starts is
 * shared and must outlive it. On macOS and Linux `gradlew` execs the client, so [process] is the client
 * and its children are left alone. Returns the children it signalled.
 */
internal fun destroyGradleClient(
  process: Process,
  forcibly: Boolean,
  clientIsChild: Boolean = HOST_IS_WINDOWS,
): List<ProcessHandle> {
  val clients = if (clientIsChild) {
    runCatching { process.toHandle().children().toList() }.getOrDefault(emptyList())
  } else {
    emptyList()
  }
  if (forcibly) process.destroyForcibly() else process.destroy()
  for (client in clients) if (forcibly) client.destroyForcibly() else client.destroy()
  return clients
}

/** How [awaitProcessOrCancel] left the child. */
internal enum class ProcessWaitOutcome {
  /** It exited on its own inside the deadline, with no cancel requested. */
  EXITED,

  /** A cancel was requested and the child was stopped, gracefully if it honoured `SIGTERM`. */
  CANCELLED,

  /** Neither: the deadline expired first. The caller owns the kill. */
  TIMED_OUT,
}

/**
 * Waits for [process] for up to [timeoutMs] in slices, so a cancel arriving mid-wait is observed.
 * `waitFor(timeout)` is a blocking call that `Job.cancel()` cannot interrupt, so polling
 * [isCancelRequested] around it is the only shape that works.
 *
 * On the first observed cancel the child gets `destroy()` (`SIGTERM`). For a `gradlew` client that is a
 * build cancel: its shutdown hook stops the build like Ctrl-C, and the daemon stays healthy and warm for
 * the next reload. `destroyForcibly()` (`SIGKILL`) is used only if the child has not exited after [graceMs].
 *
 * An interrupt is treated as a cancel: the process is killed, [ProcessWaitOutcome.CANCELLED] returned and
 * the interrupt flag restored. Every signal goes through [destroyGradleClient], so on Windows it reaches
 * the client and not only `cmd.exe`.
 */
internal fun awaitProcessOrCancel(
  process: Process,
  timeoutMs: Long,
  isCancelRequested: () -> Boolean,
  pollMs: Long = PROCESS_CANCEL_POLL_MS,
  graceMs: Long = PROCESS_CANCEL_GRACE_MS,
  clientIsChild: Boolean = HOST_IS_WINDOWS,
): ProcessWaitOutcome {
  val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
  val graceNanos = TimeUnit.MILLISECONDS.toNanos(graceMs)
  var terminatedAtNanos = 0L
  // The clients this loop signalled: once their wrapper has gone they are nobody's children, and only this
  // list can still reach them.
  var clients: List<ProcessHandle> = emptyList()
  while (true) {
    val exited = try {
      process.waitFor(pollMs, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
      clients = clients + destroyGradleClient(process, forcibly = true, clientIsChild)
      clients.forEach { it.destroyForcibly() }
      return ProcessWaitOutcome.CANCELLED
    }
    if (exited) {
      // A client its wrapper left behind is ended with it.
      clients.filter { it.isAlive }.forEach { it.destroyForcibly() }
      // Re-ask `isCancelRequested()`: another thread (the EDT's Cancel button) may have killed the child
      // itself, and without this the user would see a Gradle error for a build they stopped. But a child
      // that exited 0 finished before the click; a signal from another thread ends it non-zero.
      return when {
        terminatedAtNanos != 0L -> ProcessWaitOutcome.CANCELLED
        isCancelRequested() && process.exitValue() != 0 -> ProcessWaitOutcome.CANCELLED
        else -> ProcessWaitOutcome.EXITED
      }
    }
    if (isCancelRequested()) {
      if (terminatedAtNanos == 0L) {
        clients = destroyGradleClient(process, forcibly = false, clientIsChild)
        terminatedAtNanos = System.nanoTime()
      } else if (System.nanoTime() - terminatedAtNanos >= graceNanos) {
        destroyGradleClient(process, forcibly = true, clientIsChild)
        clients.forEach { it.destroyForcibly() }
      }
    }
    if (System.nanoTime() >= deadlineNanos) {
      return if (terminatedAtNanos != 0L) ProcessWaitOutcome.CANCELLED else ProcessWaitOutcome.TIMED_OUT
    }
  }
}
