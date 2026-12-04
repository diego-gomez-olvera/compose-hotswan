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
package com.skydoves.compose.hotswan

import com.skydoves.compose.hotswan.device.HOST_IS_WINDOWS
import com.skydoves.compose.hotswan.device.PROCESS_CANCEL_GRACE_MS
import com.skydoves.compose.hotswan.device.destroyGradleClient
import kotlinx.coroutines.Job
import kotlinx.coroutines.ThreadContextElement
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext

// Primitives that keep two Gradle builds off one set of incremental caches.

/**
 * Which reload owns the busy state, by reload id. The admitted reload [own]s it; only that reload may
 * [release] it, by compare-and-set, and only a successful release may park the state or drain the queue. A
 * reload that was cancelled, stopped or superseded and whose blocking body is still running therefore can
 * never re-arm the gate under a newer reload.
 */
internal class ReloadOwnership {
  private val owner = AtomicLong(NO_OWNER)

  fun own(reloadId: Long) = owner.set(reloadId)

  fun release(reloadId: Long): Boolean = owner.compareAndSet(reloadId, NO_OWNER)

  /** A Cancel or a Stop: no reload owns anything any more, so a late park finds nothing. */
  fun forget() = owner.set(NO_OWNER)

  companion object {
    /** Save-watchdog reload ids start at 1 and resource reloads count down from -2, so this never names one. */
    const val NO_OWNER: Long = -1L
  }
}

/**
 * The reload job running on this thread, for the blocking code under it. A cancel reaches a blocking body
 * only where that body asks, and the Gradle spawn must ask, or a cancel that found no live child is lost
 * and the build started afterwards runs to completion. `HotSwanService` installs this on its reload
 * coroutine; any other thread (the manual action, a pre-warm) reads no job and is never refused.
 */
internal object ReloadJobOfThread :
  ThreadContextElement<Job?>,
  CoroutineContext.Key<ReloadJobOfThread> {

  private val current = ThreadLocal<Job?>()

  override val key: CoroutineContext.Key<*> get() = this

  override fun updateThreadContext(context: CoroutineContext): Job? =
    current.get().also { current.set(context[Job]) }

  override fun restoreThreadContext(context: CoroutineContext, oldState: Job?) =
    current.set(oldState)

  /** Whether a session reload is running on this thread. */
  fun onReloadThread(): Boolean = current.get() != null

  /** Whether the reload running on this thread has been cancelled. */
  fun isCancelled(): Boolean = current.get()?.isCancelled == true
}

/**
 * One Gradle build at a time, whoever starts it: a session reload, the manual action, or a pre-warm.
 * Held from just before a child is started until that child is gone, and never across anything else, so a
 * holder waits only on its own child, whose wait is bounded. It guards builds rather than reload jobs: a
 * job can be alive without building (blocked in an adb read), and a build can run outside any job.
 *
 * The bound covers the `gradlew` client, not the daemon: a client stopped mid-build exits within the cancel
 * grace.
 */
internal class GradleBuildPermit {
  private val semaphore = Semaphore(1, true)

  /** A held permit. [release] is idempotent, so a `finally` can back up the release taken once the child is gone. */
  inner class Held internal constructor() {
    private val released = AtomicBoolean(false)

    fun release() {
      if (released.compareAndSet(false, true)) semaphore.release()
    }
  }

  /**
   * Waits for the permit, or returns `null` once [isCancelled] turns true (asked again after the permit is won, so a
   * cancel that lands during the wait starts nothing). Calls [onWait] once, when the wait outlasts [quietMs]: a build
   * that ends a moment after this one is asked for is not worth a line.
   */
  fun acquire(
    isCancelled: () -> Boolean,
    quietMs: Long = QUIET_BUILD_WAIT_MS,
    pollMs: Long = BUILD_WAIT_POLL_MS,
    onWait: () -> Unit,
  ): Held? {
    var said = false
    val started = System.nanoTime()
    try {
      while (true) {
        if (isCancelled()) return null
        if (semaphore.tryAcquire(pollMs, TimeUnit.MILLISECONDS)) {
          if (!isCancelled()) return Held()
          semaphore.release()
          return null
        }
        if (!said && System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(quietMs)) {
          said = true
          onWait()
        }
      }
    } catch (_: InterruptedException) {
      // An interrupted reload thread is a cancelled one; the flag goes back for whoever asks next.
      Thread.currentThread().interrupt()
      return null
    }
  }

  /** The permit now, or `null`: a pre-warm never waits for a build, it only must not run beside one. */
  fun tryAcquire(): Held? = if (semaphore.tryAcquire()) Held() else null
}

/**
 * Gives [permit] back once [child] has gone. A SIGTERM-ed client gets the cancel grace to exit; one still
 * alive after it is ended forcibly and reaped, so the permit is never released while a client still builds.
 */
internal fun releaseAfterExit(
  permit: GradleBuildPermit.Held?,
  child: Process?,
  graceMs: Long = PROCESS_CANCEL_GRACE_MS,
  reapMs: Long = GRADLE_REAP_MS,
) {
  try {
    if (child != null && child.isAlive && !waitForExit(child, graceMs)) {
      destroyGradleClient(child, forcibly = true)
      waitForExit(child, reapMs)
    }
  } finally {
    permit?.release()
  }
}

private fun waitForExit(process: Process, ms: Long): Boolean = try {
  process.waitFor(ms, TimeUnit.MILLISECONDS)
} catch (_: InterruptedException) {
  Thread.currentThread().interrupt()
  false
}

/** How long [GradleBuildPermit.acquire] waits before saying so. */
internal const val QUIET_BUILD_WAIT_MS: Long = 200L

/** How often a waiting build asks whether it was cancelled. */
internal const val BUILD_WAIT_POLL_MS: Long = 100L

/**
 * The Gradle child a session's cancel should reach. A reload body is blocking code, so a cancel reaches
 * its build only through the child process: registered here, signalled by [cancel], and polled by the
 * reload thread through [isCancelRequested] (see `awaitProcessOrCancel` for the SIGTERM-then-SIGKILL
 * escalation). [GradleBuildPermit] guarantees at most one child is alive.
 */
internal class GradleChildRegistry(private val clientIsChild: Boolean = HOST_IS_WINDOWS) {
  private val lock = Any()

  /** The `gradlew` child of the invocation in flight, or the (dead) child of the last one. */
  private var active: Process? = null

  /** Whether the session started [active]; a manual build's child is the user's, never the session's to stop. */
  private var activeIsSession = false

  /**
   * The child a user cancel was requested for: the process, never a sticky boolean, so a cancel cannot
   * leak into the next reload and kill a build the user did not cancel.
   */
  private var cancelled: Process? = null

  /**
   * Signals the registered child, if the session started it. True only when a live child was signalled,
   * the one case a log may claim a stop.
   */
  fun cancel(): Boolean = synchronized(lock) {
    val process = active ?: return@synchronized false
    if (!activeIsSession) return@synchronized false
    cancelled = process
    if (!process.isAlive) return@synchronized false
    // The client, which on Windows is the child of the `cmd.exe` this process is.
    destroyGradleClient(process, forcibly = false, clientIsChild)
    true
  }

  /**
   * Registers [process] as the child a cancel should reach. A new child starts uncancelled unless the reload
   * running on this thread already is: a cancel that landed before the spawn found no live child, and is
   * caught here under the lock [cancel] also takes, whichever ran first.
   */
  fun register(process: Process, sessionOwned: Boolean) = synchronized(lock) {
    active = process
    activeIsSession = sessionOwned
    cancelled = if (ReloadJobOfThread.isCancelled()) process else null
  }

  /** Whether a cancel has been requested for exactly [process]. */
  fun isCancelRequested(process: Process): Boolean = synchronized(lock) { cancelled === process }
}
