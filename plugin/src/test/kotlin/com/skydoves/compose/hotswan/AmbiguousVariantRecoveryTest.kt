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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Running-app variant auto-detection recovery (pure helpers).
 *
 * An app can declare its `demo`/`prod` `productFlavors {}` only inside a
 * precompiled convention plugin (`Flavor.entries.forEach { register(it.name) }`),
 * so the app's `build.gradle.kts` has no literal `productFlavors {}` text and
 * the IDE's pure scan ([parseProductFlavors]) sees no flavors. The resulting
 * `:app:hotReloadDebug` fails with `task 'hotReloadDebug' is ambiguous …
 * Candidates are: 'hotReloadDemoDebug', 'hotReloadProdDebug'`. The recovery path
 * parses Gradle's authoritative candidate list
 * ([parseAmbiguousHotReloadCandidates]), reads the running app's component from
 * `dumpsys` ([parseForegroundPackage]), and picks the matching variant without
 * any user setting ([pickCandidateForRunningApp]).
 */
class AmbiguousVariantRecoveryTest {

  // ---- parseAmbiguousHotReloadCandidates ---------------------------------

  @Test fun `parses the exact Gradle ambiguity phrasing — 2 candidates`() {
    val out = """
      FAILURE: Build failed with an exception.

      * What went wrong:
      Cannot locate tasks that match ':app:hotReloadDebug' as task 'hotReloadDebug' is ambiguous in project ':app'. Candidates are: 'hotReloadDemoDebug', 'hotReloadProdDebug'.

      * Try:
      > Run with --stacktrace option to get the stack trace.
    """.trimIndent()
    assertEquals(
      listOf("hotReloadDemoDebug", "hotReloadProdDebug"),
      parseAmbiguousHotReloadCandidates(out),
    )
  }

  @Test fun `parses 3 candidates with trailing period`() {
    val out = "task 'hotReloadDebug' is ambiguous in project ':app'. " +
      "Candidates are: 'hotReloadDemoDebug', 'hotReloadProdDebug', 'hotReloadMockDebug'."
    assertEquals(
      listOf("hotReloadDemoDebug", "hotReloadProdDebug", "hotReloadMockDebug"),
      parseAmbiguousHotReloadCandidates(out),
    )
  }

  @Test fun `tolerates the candidate list wrapping across lines`() {
    val out = "task 'hotReloadDebug' is ambiguous in project ':app'. Candidates are:\n" +
      "  'hotReloadDemoDebug',\n  'hotReloadProdDebug'."
    assertEquals(
      listOf("hotReloadDemoDebug", "hotReloadProdDebug"),
      parseAmbiguousHotReloadCandidates(out),
    )
  }

  @Test fun `returns empty for a non-ambiguous failure (no false recovery)`() {
    assertTrue(parseAmbiguousHotReloadCandidates("hotReload: failed to talk to server").isEmpty())
    assertTrue(parseAmbiguousHotReloadCandidates("").isEmpty())
  }

  @Test fun `ignores an ambiguous failure for a non-hotReload task`() {
    val out = "task 'assembleDebug' is ambiguous in project ':app'. " +
      "Candidates are: 'assembleDemoDebug', 'assembleProdDebug'."
    assertTrue(parseAmbiguousHotReloadCandidates(out).isEmpty())
  }

  // ---- pickCandidateForRunningApp ----------------------------------------

  private val flavorCandidates = listOf("hotReloadDemoDebug", "hotReloadProdDebug")

  @Test fun `demo running app picks hotReloadDemoDebug`() {
    assertEquals(
      "hotReloadDemoDebug",
      pickCandidateForRunningApp(
        flavorCandidates,
        "com.example.app.demo.debug",
        "Debug",
      ),
    )
  }

  @Test fun `prod running app picks hotReloadProdDebug`() {
    assertEquals(
      "hotReloadProdDebug",
      pickCandidateForRunningApp(
        flavorCandidates,
        "com.example.app.prod.debug",
        "Debug",
      ),
    )
  }

  @Test fun `multi-dimension DemoFree vs ProdFree disambiguates on flavor words`() {
    val candidates = listOf("hotReloadDemoFreeDebug", "hotReloadProdFreeDebug")
    assertEquals(
      "hotReloadDemoFreeDebug",
      pickCandidateForRunningApp(candidates, "com.x.app.demo.free.debug", "Debug"),
    )
    assertEquals(
      "hotReloadProdFreeDebug",
      pickCandidateForRunningApp(candidates, "com.x.app.prod.free.debug", "Debug"),
    )
  }

  @Test fun `no overlap with running app returns null`() {
    assertNull(
      pickCandidateForRunningApp(flavorCandidates, "com.totally.unrelated.app", "Debug"),
    )
  }

  @Test fun `build-type tiebreak — only the Debug candidate is eligible`() {
    val candidates = listOf("hotReloadDemoDebug", "hotReloadDemoRelease")
    // Both share the `Demo` flavor word; only the Debug one is build-type
    // eligible for the debug hot-reload workflow.
    assertEquals(
      "hotReloadDemoDebug",
      pickCandidateForRunningApp(candidates, "com.x.demo.debug", "Debug"),
    )
    // Release workflow → the Release one.
    assertEquals(
      "hotReloadDemoRelease",
      pickCandidateForRunningApp(candidates, "com.x.demo.debug", "Release"),
    )
  }

  @Test fun `tie on equal flavor scores returns null (no risky guess)`() {
    // Contrived: both flavor words appear in the appId → equal score → null.
    val candidates = listOf("hotReloadDemoDebug", "hotReloadProdDebug")
    assertNull(
      pickCandidateForRunningApp(candidates, "com.x.demo.prod.debug", "Debug"),
    )
  }

  @Test fun `empty candidates or blank appId returns null`() {
    assertNull(pickCandidateForRunningApp(emptyList(), "com.x.demo", "Debug"))
    assertNull(pickCandidateForRunningApp(flavorCandidates, "  ", "Debug"))
  }

  // ---- parseForegroundPackage --------------------------------------------

  @Test fun `parses topResumedActivity from dumpsys activity activities`() {
    val out = """
      ACTIVITY MANAGER ACTIVITIES (dumpsys activity activities)
        topResumedActivity=ActivityRecord{abc123 u0 com.example.app.demo.debug/com.example.app.MainActivity t42}
    """.trimIndent()
    assertEquals(
      "com.example.app.demo.debug",
      parseForegroundPackage(out),
    )
  }

  @Test fun `parses mResumedActivity fallback`() {
    val out = "  mResumedActivity: ActivityRecord{x u0 com.x.app.prod.debug/.ui.MainActivity}"
    assertEquals("com.x.app.prod.debug", parseForegroundPackage(out))
  }

  @Test fun `parses mCurrentFocus from dumpsys window`() {
    val out = "  mCurrentFocus=Window{deadbeef u0 com.x.app.demo.debug/com.x.app.MainActivity}"
    assertEquals("com.x.app.demo.debug", parseForegroundPackage(out))
  }

  @Test fun `parses mFocusedApp from dumpsys window`() {
    val out = "  mFocusedApp=ActivityRecord{f00 u0 com.example.demo/com.example.Main t1}"
    assertEquals("com.example.demo", parseForegroundPackage(out))
  }

  @Test fun `null when no recognizable component present`() {
    assertNull(parseForegroundPackage("nothing useful here"))
    assertNull(parseForegroundPackage(null))
    assertNull(parseForegroundPackage(""))
  }
}
