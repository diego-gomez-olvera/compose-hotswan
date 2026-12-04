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
package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.Composable

/** Written by [ExternalArity2Callee]'s default content, so a test can tell the callee ran its own default. */
object ExternalArity2Recorder {
  var defaultRan = 0
  var lastText: String? = null

  fun reset() {
    defaultRan = 0
    lastText = null
  }
}

/**
 * A callee in this klib whose arity-2 content a call may omit, called from the test compilation so the test
 * compilation's registrar reaches it as an external callee (`OmittedArity2ContentExitTest`).
 */
@Composable
fun ExternalArity2Callee(
  t: String,
  cell: @Composable (Int, String) -> Unit = { _, s ->
    ExternalArity2Recorder.defaultRan++
    ExternalArity2Recorder.lastText = s
  },
) {
  cell(0, t)
}
