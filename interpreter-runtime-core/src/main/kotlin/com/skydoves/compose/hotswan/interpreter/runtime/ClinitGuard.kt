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
package com.skydoves.compose.hotswan.interpreter.runtime

import java.util.concurrent.locks.ReentrantLock

/**
 * Per-class `<clinit>` guard implementing JVMS 5.5 initialization:
 *   - NOT_RUN: runs lazily on first active use;
 *   - RUNNING on the same thread: re-entry returns immediately (recursive initialization);
 *   - RUNNING on another thread: blocks until it finishes;
 *   - DONE: no-op;
 *   - ERRONEOUS: rethrows the cached error every time, a deterministic failure like the JVM's.
 *
 * Only sequences entry; [StackInterpreter] runs the `<clinit>` body.
 */
internal class ClinitGuard {
  private enum class State { NOT_RUN, RUNNING, DONE, ERRONEOUS }

  private val lock = ReentrantLock()
  private val condition = lock.newCondition()

  @Volatile private var state: State = State.NOT_RUN

  // Owning thread when state == RUNNING, so same-thread re-entry is detected.
  @Volatile private var runningThread: Thread? = null

  @Volatile private var error: Throwable? = null

  /**
   * Enters initialization under JVMS 5.5 sequencing. Returns true when the caller must run
   * `<clinit>`, false when there is nothing to do (already done, a recursive entry, or another
   * thread finished it while this one waited).
   *
   * Call-site pattern: if this returns true, run `<clinit>`; on failure call [markErroneous] and
   * rethrow; finally call [endInit].
   */
  fun beginInit(): Boolean {
    lock.lock()
    try {
      while (true) {
        when (state) {
          State.DONE -> return false
          State.ERRONEOUS -> throw ExceptionInInitializerError(error)
          State.NOT_RUN -> {
            state = State.RUNNING
            runningThread = Thread.currentThread()
            return true
          }
          State.RUNNING -> {
            if (runningThread === Thread.currentThread()) {
              // Recursive entry from the thread already running `<clinit>`: JVMS 5.5 says return
              // without re-running.
              return false
            }
            // Another thread is running `<clinit>`: wait for it to finish.
            condition.await()
            // Then re-check the state.
          }
        }
      }
    } finally {
      lock.unlock()
    }
  }

  fun endInit() {
    lock.lock()
    try {
      check(state == State.RUNNING) { "endInit() called outside RUNNING state ($state)" }
      state = State.DONE
      runningThread = null
      condition.signalAll()
    } finally {
      lock.unlock()
    }
  }

  /**
   * Forces the guard back to NOT_RUN so the next [beginInit] re-runs `<clinit>`.
   *
   * Reload use only ([ClassTable] swap path): a swap can add a `<clinit>` to a class whose guard is
   * already DONE, for example a new top-level `val Foo = Color(0x…)` merged into the interpreted
   * sibling. Without a reset the new static stays at its JVM default (`0L`, transparent black).
   *
   * Only called when the new `<clinit>` body differs from the one that last ran
   * ([ClassTable.applyShapeAndMethodTable]). Re-running is safe for file facades with plain `val`
   * initializers; classes with stateful `<clinit>` side effects are out of scope. Waits for an
   * in-flight initialization on another thread first, so the reset cannot race it.
   */
  fun reset(): Unit = resetAround {}

  /**
   * [reset], with [publish] run in the same critical section, so no [beginInit] can start in between
   * and the next initialization runs the `<clinit>` that [publish] installs. Resetting and publishing
   * separately would let another thread (for example the main thread drawing an animation that
   * reads the class every frame) run the old `<clinit>` in between and mark the class done, leaving
   * the new statics at their defaults.
   */
  fun resetAround(publish: () -> Unit) {
    lock.lock()
    try {
      while (state == State.RUNNING && runningThread !== Thread.currentThread()) {
        condition.await()
      }
      publish()
      state = State.NOT_RUN
      runningThread = null
      error = null
      condition.signalAll()
    } finally {
      lock.unlock()
    }
  }

  fun markErroneous(t: Throwable) {
    lock.lock()
    try {
      state = State.ERRONEOUS
      error = t
      runningThread = null
      condition.signalAll()
    } finally {
      lock.unlock()
    }
  }
}
