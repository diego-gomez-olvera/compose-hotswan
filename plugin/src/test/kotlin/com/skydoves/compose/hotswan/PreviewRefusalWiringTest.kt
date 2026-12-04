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

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * **Both bridge preview endpoints use the preview refusal.**
 *
 * `PreviewLauncher.launch` refuses an iOS-only session by name, because without it an iOS session with
 * an Android emulator incidentally attached would silently launch the preview on Android.
 * `HttpBridgeServer`'s `/api/run-preview` and `/api/capture-previews` (the endpoints behind the MCP
 * `hotswan_run_preview` and `hotswan_capture_all_previews` tools, i.e. the ones an agent drives) must call
 * the same guard rather than taking `listDevices().firstOrNull()` and answering `success:true`.
 *
 * `IosUnsupportedFeatureRefusalTest` calls the pure function and the launcher path directly, so it
 * cannot see the bridge: the hole `IosFailureReasonWiringTest` was written for (*"the pure function is
 * pinned, the wiring is not"*). This pins the wiring for both bridge endpoints, by the same
 * comment-stripped source scan, because they are private handlers behind an `HttpServer` no unit test
 * here reaches.
 *
 * This does not prove that the refusal renders correctly through a real MCP client, or that a
 * Desktop-only session is refused: it is not, deliberately, and both tool descriptions say so.
 */
class PreviewRefusalWiringTest {

  @Test
  fun `both bridge preview endpoints refuse an iOS-only session through the shared guard`() {
    val src = lineStripped("bridge/HttpBridgeServer.kt")

    for (handler in listOf("handleRunPreview", "handleCapturePreviews")) {
      val body = sliceBetween(src, "private fun $handler(", "\n  private fun ")
      assertTrue(
        "$handler must refuse an iOS-only session through iosUnsupportedFeatureRefusal — without it an " +
          "incidentally attached Android device is used and the call answers success:true",
        body.contains("iosUnsupportedFeatureRefusal("),
      )
      assertTrue(
        "$handler must ask for the PREVIEW feature specifically, not some other refusal",
        body.contains("IosUnsupportedFeature.PREVIEW"),
      )
      assertTrue(
        "$handler must RETURN on the refusal — computing it and falling through would launch the " +
          "preview anyway, which is the defect wearing a guard",
        body.contains("?.let { refusal -> return "),
      )
      assertTrue(
        "$handler must derive the plan from the CURRENT selection, or the guard reads a stale one",
        body.contains("planReloadTargets(HotSwanSettings.getInstance(project).getSelectedSerials())"),
      )
    }
  }

  /**
   * The scan above is only worth something if the guard it looks for is genuinely absent elsewhere in
   * the file; otherwise a single unrelated call would satisfy every assertion above by accident.
   */
  @Test
  fun `the guard appears exactly twice, once per preview endpoint`() {
    val src = lineStripped("bridge/HttpBridgeServer.kt")
    val calls = Regex("""iosUnsupportedFeatureRefusal\(""").findAll(src).count()
    assertTrue(
      "expected exactly 2 guard calls in HttpBridgeServer.kt (run-preview, capture-previews), found " +
        "$calls — a third would mean this pin can pass for the wrong handler",
      calls == 2,
    )
  }

  /**
   * **The other half of the same hazard, which the refusal above does not cover.**
   *
   * Refusing an iOS session fixes *where* the preview fires, not whether it fired at all.
   * `DeviceBridge.launchPreview` returns the device's refusal and even builds the friendly form of it
   * ("Preview library not found …"); `PreviewLauncher` reads it and raises a notification. The bridge
   * endpoints must not discard it and answer `success:true`, and because the plugin deliberately does
   * not auto-add `:preview`, the missing Activity is the default state of an app, not a rare one. On a
   * device, `am start` exits 1 and prints `Error: Activity class {…HotSwanPreviewActivity} does not exist.`
   */
  @Test
  fun `neither preview endpoint may discard the launch error the device already reported`() {
    val src = lineStripped("bridge/HttpBridgeServer.kt")
    val calls = src.lines().filter { it.contains("bridge.launchPreview(") }
    assertTrue(
      "expected exactly 2 launchPreview callers in HttpBridgeServer.kt (run-preview, capture-previews), " +
        "found ${calls.size} — a third would let this pin pass for the wrong handler",
      calls.size == 2,
    )
    for (line in calls) {
      assertTrue(
        "a bare `bridge.launchPreview(...)` throws away the only signal the device gives: $line",
        line.trim().startsWith("val ") && line.contains("="),
      )
    }
    for (handler in listOf("handleRunPreview", "handleCapturePreviews")) {
      val body = sliceBetween(src, "private fun $handler(", "\n  private fun ")
      assertTrue(
        "$handler must BRANCH on the launch error — binding it and carrying on is the defect with a " +
          "local variable in front of it",
        body.contains("launchError != null"),
      )
    }
  }

  /**
   * `captured` must count images, not `captures.size` (which counts failure rows too), or a capture run
   * in which nothing rendered answers `captured == totalPreviews`.
   */
  @Test
  fun `capture-previews counts images, never entries`() {
    val body = sliceBetween(
      lineStripped("bridge/HttpBridgeServer.kt"),
      "private fun handleCapturePreviews(",
      "\n  private fun ",
    )
    assertFalse(
      "\"captured\" must not be reported as captures.size — that counts errors as captures",
      body.contains("\"captured\":${'$'}{captures.size}"),
    )
  }

  private fun sliceBetween(src: String, from: String, to: String): String {
    val start = src.indexOf(from)
    assertTrue("anchor not found: $from", start >= 0)
    val end = src.indexOf(to, start + from.length).let { if (it > start) it else src.length }
    return src.substring(start, end)
  }

  /** The file, comment-stripped line-wise: same discipline as [IosFailureReasonWiringTest]. */
  private fun lineStripped(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (prefix in listOf("src/main/kotlin", "plugin/src/main/kotlin")) {
        File(dir, "$prefix/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }?.let { file ->
          return file.readText().lines()
            .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
            .joinToString("\n") { it.substringBefore("//") }
        }
      }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }
}
