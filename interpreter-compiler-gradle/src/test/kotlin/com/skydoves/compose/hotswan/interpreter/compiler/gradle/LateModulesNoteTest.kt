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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A reload with nothing to push names the Android modules propagation skipped (#24's late modules).
 * Without it an edit in such a module compiles, pushes nothing, and reads as a comment-only save: the
 * configuration-time warning is hidden by the IDE's `-q` and by a configuration-cache hit.
 */
class LateModulesNoteTest {

  @Test fun `nothing skipped adds nothing`() {
    assertEquals("", LateModulesNote.of(emptyList()))
  }

  @Test fun `a skipped module is named with what it costs and how to include it`() {
    val note = LateModulesNote.of(listOf(":analytics (variant API closed)", ":auth (variant API closed)"))
    assertTrue(note, note.startsWith("; ${LateModulesNote.LATE_MODULES_PHRASE} :analytics (variant API closed), :auth"))
    assertTrue(note, "never reaches the app" in note)
    assertTrue(note, "`plugins { }`" in note)
  }

  @Test fun `every no-classes outcome carries the note`() {
    // The three places a leg ends with nothing to push; a fourth added without the note would leave its users
    // with the comment-only sentence again.
    val src = File("src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadTask.kt").readText()
    val outcomes = Regex("receipt\\.outcome = ReceiptLegOutcome\\.NO_CLASSES\\s*\\n\\s*logger\\.quiet\\(([^\\n]*)\\)\\n")
      .findAll(src).map { it.groupValues[1] }.toList()
    assertEquals("the no-classes outcomes this pin knows: $outcomes", 4, outcomes.size)
    for (line in outcomes) assertTrue("missing the late-module note: $line", line.endsWith("+ lateModulesNote()"))
  }

  /**
   * Under isolated projects without the settings plugin, every other module is unreachable, and the only line the IDE
   * (`-q`) and the CLI show is the `no-classes` outcome. The note must carry the phrase the IDE shows a note from, and
   * the one line that fixes it.
   */
  @Test fun `isolated projects without the settings plugin name the line to add, in words the IDE shows`() {
    val note = LateModulesNote.isolatedProjects("9.9.9")
    // Not "every module but the app": a module that applies HotSwan itself (a convention plugin) still reloads.
    assertTrue(note, note.startsWith("; ${LateModulesNote.LATE_MODULES_PHRASE} every module that does not apply HotSwan itself"))
    assertTrue(note, "id(\"com.github.skydoves.compose.hotswan.settings\") version \"9.9.9\"" in note)
    assertTrue(note, "settings.gradle.kts" in note)
  }

  @Test fun `the no-classes note carries the hand-off note after the late modules`() {
    val src = File("src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadTask.kt").readText()
    assertTrue(
      "lateModulesNote() must append the hand-off note, or the isolated-projects remedy never reaches the screen",
      Regex("private fun lateModulesNote\\(\\): String =\\s*LateModulesNote\\.of\\(lateAndroidModules\\.getOrElse\\(emptyList\\(\\)\\)\\) \\+ handOffNote\\.getOrElse\\(\"\"\\)")
        .containsMatchIn(src),
    )
  }

  /** The iOS leg's zero-update note is its `no-classes` line, so the hand-off note follows it there. */
  @Test fun `the iOS zero-update note carries the hand-off note`() {
    val src = File("src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadIosTask.kt").readText()
    val sites = Regex("iosZeroUpdateNote\\(push\\.noOpProven, push\\.literalPatchesDropped\\)\\)\\s*\\n\\s*(.*)\\n").findAll(src).toList()
    assertEquals("the zero-update sites this pin knows", 1, sites.size)
    assertTrue(
      "the line after the zero-update note must print the hand-off note, got: ${sites[0].groupValues[1]}",
      sites[0].groupValues[1].startsWith("handOffNote.orNull?.takeIf { it.isNotEmpty() }?.let { logger.quiet(\"hotswan-ios: note — {}\", it) }"),
    )
  }
}
