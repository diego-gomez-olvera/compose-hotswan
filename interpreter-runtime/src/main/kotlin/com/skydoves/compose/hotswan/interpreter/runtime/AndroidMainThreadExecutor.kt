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
 * The Android [MainThreadExecutor]: a single `Handler` bound to `Looper.getMainLooper()`. The desktop JVM
 * shell supplies its own implementation.
 */
internal class AndroidMainThreadExecutor : MainThreadExecutor {
  private val handler = android.os.Handler(android.os.Looper.getMainLooper())

  override fun post(action: () -> Unit) {
    handler.post(action)
  }

  override fun postDelayed(delayMs: Long, action: () -> Unit) {
    handler.postDelayed(action, delayMs)
  }
}
