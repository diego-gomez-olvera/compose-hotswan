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

/**
 * Runs work on the platform's main (UI) thread.
 *
 * [HotSwanV2Server] receives reload pushes on a socket thread but must apply the recompose and run
 * the drain poll on the Compose main thread: the slot table is main-thread-confined, and a
 * cross-thread mutation corrupts it. Android uses `Handler(Looper.getMainLooper())`
 * ([AndroidMainThreadExecutor]); desktop uses the AWT event thread ([SwingMainThreadExecutor]).
 *
 * There is deliberately no default: posting reload work to the wrong thread silently corrupts
 * composition, so every construction site must pass the platform's executor.
 */
public interface MainThreadExecutor {
  /** Enqueues [action] to run on the main thread as soon as possible. */
  public fun post(action: () -> Unit)

  /** Enqueues [action] to run on the main thread after [delayMs] (used by the reload drain poll). */
  public fun postDelayed(delayMs: Long, action: () -> Unit)
}
