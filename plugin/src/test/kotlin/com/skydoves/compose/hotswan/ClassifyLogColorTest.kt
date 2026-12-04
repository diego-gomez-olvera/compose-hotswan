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

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure log-line color classification ([classifyLogColor]): failure lines must
 * be red and idle/success lines green, so a recurring failure (such as a variant
 * ambiguity) never renders in the neutral default.
 */
class ClassifyLogColorTest {

  @Test fun `hot reload failed renders RED`() {
    assertEquals(
      LogColor.ERROR,
      classifyLogColor("hot reload failed: Cannot locate tasks that match ':app-android:hotReloadDev'"),
    )
  }

  @Test fun `incomplete-variant guided error renders RED`() {
    assertEquals(
      LogColor.ERROR,
      classifyLogColor(
        "hot reload failed: build variant 'dev' is incomplete for ':app-android' — " +
          "available variants: devDebug, devRelease",
      ),
    )
  }

  @Test fun `ambiguous gradle text renders RED`() {
    assertEquals(LogColor.ERROR, classifyLogColor("task 'hotReloadDev' is ambiguous in project ':app-android'"))
  }

  @Test fun `RESTART_REQUIRED renders RED`() {
    assertEquals(LogColor.ERROR, classifyLogColor("RESTART_REQUIRED — incompatible class change; restarting"))
  }

  @Test fun `nothing applied renders RED`() {
    assertEquals(LogColor.ERROR, classifyLogColor("nothing applied — every class was an R-skip"))
  }

  @Test fun `Watching for changes renders GREEN`() {
    assertEquals(LogColor.SUCCESS, classifyLogColor("Watching for changes..."))
  }

  @Test fun `hot reload reloaded N classes renders GREEN`() {
    assertEquals(LogColor.SUCCESS, classifyLogColor("hot reload: reloaded (3 class(es))"))
  }

  @Test fun `literal hot reload renders GREEN`() {
    assertEquals(LogColor.SUCCESS, classifyLogColor("literal hot reload: patched 1 literal(s) via 0x0F"))
  }

  @Test fun `partial renders WARN`() {
    assertEquals(LogColor.WARN, classifyLogColor("hot reload: reloaded (2 class(es)) — partial: skipped R-refs"))
  }

  @Test fun `resource change ignored renders WARN`() {
    assertEquals(LogColor.WARN, classifyLogColor("Resource change ignored (values.xml) — structural"))
  }

  @Test fun `neutral lines stay NEUTRAL`() {
    assertEquals(LogColor.NEUTRAL, classifyLogColor("Detected: AboutScreen.kt modified"))
    assertEquals(LogColor.NEUTRAL, classifyLogColor("running: :app-android:hotReloadDevDebug"))
    assertEquals(LogColor.NEUTRAL, classifyLogColor("adb forward tcp:8601 -> tcp:8601 (-s emulator-5554)"))
    assertEquals(LogColor.NEUTRAL, classifyLogColor("Compose HotSwan 2.0.0-SNAPSHOT — starting (hot-reload server port 8601)"))
  }

  @Test fun `failure-with-partial is RED (failure checked first)`() {
    assertEquals(LogColor.ERROR, classifyLogColor("hot reload failed: partial applied 0"))
  }

  @Test fun `an iOS render check is AMBER by its head, whatever the device's sentence says`() {
    // The sentence is data: "not running" and "REVERTED" would paint it red through the keyword pass, and the
    // outcome it folds into is amber.
    assertEquals(
      LogColor.WARN,
      classifyLogColor(
        "hotswan-ios: render check — the app re-ran 1 of the installed update(s) and its post-settle gate took " +
          "them back, so your edit is not on screen; the app's log says why (HOTSWAN reload REVERTED)",
      ),
    )
    assertEquals(
      "the same verdict family printed as a note stays neutral",
      LogColor.NEUTRAL,
      classifyLogColor("hotswan-ios: note — the app's composition re-ran the new body for all 2 installed update(s)"),
    )
  }
}
