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

import com.skydoves.compose.hotswan.analyzer.ComposableFixtures
import com.skydoves.compose.hotswan.analyzer.LiteralDiffAnalyzer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the literal fast path against **incidental whitespace**.
 *
 * `tokenize` emits each whitespace run as a non-literal token, and an editor reformat that moves the
 * line being tweaked must not disqualify a literal edit. Kotlin whitespace is insignificant outside a
 * string literal (which is one token here), and the patch key is anchored to the compile-time line,
 * so neither can be a reason to fall back to a full reload.
 *
 * The rejections at the bottom are the other half of the contract: widening must not swallow an edit
 * that genuinely changes bytecode.
 */
class LiteralDiffWhitespaceTest {

  /**
   * Fixtures are wrapped in a `@Composable fun` ([ComposableFixtures.wrap]) because the analyzer models
   * the compiler's composable/`remember`/annotation scopes: outside a composable body no
   * `Interpreter.literalXxx` wrapper exists, so no key does either.
   */
  private fun analyze(old: String, new: String, compile: String? = null) =
    LiteralDiffAnalyzer.analyzeFileDiff(
      "/x/ScheduleScreen.kt",
      ComposableFixtures.wrap(old),
      ComposableFixtures.wrap(new),
      compile?.let { ComposableFixtures.wrap(it) },
    )

  private fun assertLiteralOnly(label: String, old: String, new: String, expectedChanges: Int = 1) {
    val r = analyze(old, new)
    assertTrue("$label must ride the literal fast path", r.isLiteralOnly)
    assertEquals("$label change count", expectedChanges, r.changes.size)
  }

  private fun assertFallsBack(label: String, old: String, new: String) {
    assertFalse("$label must fall back to the full reload", analyze(old, new).isLiteralOnly)
  }

  // --- A value edit that also moved the line. ---

  @Test
  fun paddingValueChangeSurvivesAReIndent() {
    assertLiteralOnly(
      "padding tweak whose line got re-indented",
      "  Column(Modifier.fillMaxSize().padding(10.dp)) {",
      "      Column(Modifier.fillMaxSize().padding(20.dp)) {",
    )
  }

  @Test
  fun valueChangeSurvivesIncidentalInteriorAndTrailingSpace() {
    assertLiteralOnly("trailing space added", "  .padding(16.dp)", "  .padding(24.dp) ")
    assertLiteralOnly("interior space added", "  .padding(16.dp)", "  .padding( 24.dp )")
  }

  @Test
  fun theIndentAnchorComesFromTheCompileLineNotTheBaseline() {
    // The baseline has drifted (an earlier patch re-indented it) while the bytecode still matches
    // the compile line. The key must be anchored to the compile line, so the same literal edit
    // produces the same key regardless of the baseline's indent.
    val compile = "  .padding(16.dp)"
    val fromCompileIndent = analyze("  .padding(16.dp)", "  .padding(24.dp)", compile)
    val fromDriftedIndent = analyze("        .padding(16.dp)", "        .padding(24.dp)", compile)
    assertTrue(fromCompileIndent.isLiteralOnly && fromDriftedIndent.isLiteralOnly)
    assertEquals(
      "a drifted baseline indent must not move the patch key",
      fromCompileIndent.changes.single().key,
      fromDriftedIndent.changes.single().key,
    )
  }

  // --- Everyday padding shapes. ---

  @Test
  fun everydayPaddingShapesRideTheFastPath() {
    assertLiteralOnly("single positional", "  .padding(10.dp)", "  .padding(20.dp)")
    assertLiteralOnly(
      "named args, one changes",
      "  .padding(horizontal = 12.dp, vertical = 8.dp)",
      "  .padding(horizontal = 24.dp, vertical = 8.dp)",
    )
    assertLiteralOnly(
      "named args, both change",
      "  .padding(horizontal = 12.dp, vertical = 8.dp)",
      "  .padding(horizontal = 24.dp, vertical = 16.dp)",
      expectedChanges = 2,
    )
    assertLiteralOnly("size", "  .size(3.dp)", "  .size(9.dp)")
    assertLiteralOnly("digit count grows", "  .padding(16.dp)", "  .padding(160.dp)")
    assertLiteralOnly("line carries a comment", "  .padding(16.dp) // gap", "  .padding(24.dp) // gap")
  }

  // --- Must still fall back: these change bytecode, not just a constant. ---

  @Test
  fun edgesThatGenuinelyChangeBytecodeStillFallBack() {
    // `Int.dp` and `Float.dp` are different functions: the call itself changes.
    assertFallsBack("int to decimal", "  .padding(16.dp)", "  .padding(16.5.dp)")
    // A different extension property entirely.
    assertFallsBack("dp to sp", "  .padding(16.dp)", "  .padding(16.sp)")
    assertFallsBack(
      "named args reordered",
      "  .padding(horizontal = 12.dp, vertical = 8.dp)",
      "  .padding(vertical = 8.dp, horizontal = 12.dp)",
    )
    assertFallsBack("a line was added", "  .padding(10.dp)", "  .padding(10.dp)\n  .size(4.dp)")
    // Nothing to patch: no literal actually changed.
    assertFallsBack("indent only", "  .padding(10.dp)", "      .padding(10.dp)")
  }
}
