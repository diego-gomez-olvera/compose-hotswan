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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **`captureAllPreviews` must not report a capture it never ran.**
 *
 * If the `am start` at the top of the capture loop could not fail, then when `HotSwanPreviewActivity` is
 * absent (the default state of an app, because the plugin deliberately does not auto-add `:preview`) the
 * launch would fail, the loop would sleep, `screencap` would file whatever was already on screen under
 * the preview's name, and the task would print `Captured N/N preview(s)` over an HTML catalog of the
 * wrong screen.
 *
 * `registerCapturePreviewsTask`'s KDoc says the task fails per-preview with a clear diagnostic from
 * `CapturePreviewsTask`; these pin that claim. Every string below was captured on a real device.
 */
class PreviewLaunchFailureTest {

  @Test fun `a good launch is not a failure`() {
    // Exit 0, and `am` narrates the intent it started.
    assertNull(
      previewLaunchFailure(
        exitCode = 0,
        output = "Starting: Intent { cmp=com.example.app.compose/.MainActivity }\n",
      ),
    )
  }

  @Test fun `the missing preview dependency is named, not spelled 'Error type 3'`() {
    // Verbatim, and the single most likely failure in the field: the plugin does not add `:preview` for
    // you, so an app that was never given the dependency is the normal case.
    val failure = previewLaunchFailure(
      exitCode = 1,
      output = "Starting: Intent { cmp=com.example.app.compose/com.skydoves.compose.hotswan." +
        "preview.HotSwanPreviewActivity (has extras) }\nError type 3\nError: Activity class " +
        "{com.example.app.compose/com.skydoves.compose.hotswan.preview.HotSwanPreviewActivity} " +
        "does not exist.\n",
    )
    assertNotNull("a failed launch must be reported as one", failure)
    assertTrue(
      "the user must be told WHICH dependency, not handed adb's error code: $failure",
      failure!!.contains("add the preview dependency"),
    )
    assertTrue("…and where to read about it", failure.contains("hotswan.dev/docs/preview"))
  }

  /**
   * The half an exit code cannot see: `am` may refuse on stdout under a zero exit (a permission
   * denial, a stopped user). [previewLaunchFailure] deliberately uses the same both-halves rule as
   * `DeviceBridge.launchPreview`, rather than a second opinion.
   */
  @Test fun `an Error printed under a zero exit is still a failure`() {
    val failure = previewLaunchFailure(
      exitCode = 0,
      output = "Starting: Intent { … }\nError: Permission Denial: starting Intent\n",
    )
    assertEquals("Error: Permission Denial: starting Intent", failure)
  }

  /** A non-zero exit that printed nothing must still say something a human can act on. */
  @Test fun `a silent non-zero exit still produces a message`() {
    val failure = previewLaunchFailure(exitCode = 137, output = "   \n")
    assertNotNull(failure)
    assertTrue("the exit code is the only fact there is, so it must be in the message: $failure", failure!!.contains("137"))
  }
}
