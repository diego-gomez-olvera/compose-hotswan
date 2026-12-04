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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **The Marketplace listing metadata must track the product version.**
 *
 * A shipped plugin zip can declare a new `<version>` next to `<change-notes>` whose newest heading is an
 * old release, showing users an outdated "What's New". Two things allow that, and both are pinned here:
 *
 *  1. **Notes with no tie to the version.** Nothing fails when they diverge.
 *  2. **Two copies, with the visible one dead.** `patchPluginXml` overwrites `<change-notes>` from
 *     `build.gradle.kts`, so notes kept in `plugin.xml` are silently discarded. Anyone fixing the notes
 *     by editing the XML (the obvious place) would change nothing at all and be unable to tell.
 *
 * These tests read the real repository files, so they pin the artifact rather than a fixture.
 */
class ChangeNotesContractTest {

  /**
   * Walk up to the repo root, the way `ResolveHotReloadTaskSuffixTest` does: the working directory
   * of a Gradle test JVM is the module dir, not the root.
   */
  private fun repoRoot(): File {
    var d = File(System.getProperty("user.dir"))
    while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) {
      d = d.parentFile
    }
    check(File(d, "settings.gradle.kts").isFile) { "could not locate the repo root from ${System.getProperty("user.dir")}" }
    return d
  }

  /** `VERSION_NAME` without a trailing `-SNAPSHOT`: a snapshot of 2.3.0 is documented under `2.3.0`. */
  private fun shippedVersion(): String {
    val text = File(repoRoot(), "gradle.properties").readText()
    return Regex("""^VERSION_NAME=(.+)$""", RegexOption.MULTILINE)
      .find(text)?.groupValues?.get(1)?.trim()?.removeSuffix("-SNAPSHOT")
      ?: error("VERSION_NAME not found in gradle.properties")
  }

  /**
   * `plugin.xml` with every `<!-- … -->` removed. The assertions below are about *declarations*,
   * and the comments left in place of the deleted `<change-notes>` and `<depends>` quote the very
   * text they warn about: matching those would make both tests fail on the fix itself.
   */
  private fun pluginXmlDeclarations(): String =
    File(repoRoot(), "plugin/src/main/resources/META-INF/plugin.xml")
      .readText()
      .replace(Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL), "")

  /** The `changeNotes = """ … """` block of `plugin/build.gradle.kts`: the copy that ships. */
  private fun changeNotesBlock(): String {
    val text = File(repoRoot(), "plugin/build.gradle.kts").readText()
    val start = text.indexOf("changeNotes = \"\"\"")
    check(start >= 0) { "no `changeNotes = \"\"\"` in plugin/build.gradle.kts" }
    val end = text.indexOf("\"\"\".trimIndent()", start)
    check(end > start) { "unterminated changeNotes block" }
    return text.substring(start, end)
  }

  /**
   * Bumping `VERSION_NAME` without writing that version's notes fails the build instead of shipping
   * the previous release's "What's New" to every user who opens the listing.
   */
  @Test
  fun `THE POINT — the newest change-note names the version actually being shipped`() {
    val version = shippedVersion()
    val newest = Regex("""<h3>([^<]+)</h3>""").find(changeNotesBlock())?.groupValues?.get(1)?.trim()
    assertEquals(
      "the newest <h3> in plugin/build.gradle.kts' changeNotes must be the version in " +
        "gradle.properties (without -SNAPSHOT). If you just bumped VERSION_NAME, add that version's " +
        "notes: the Marketplace 'What's New' is generated from this block, and a stale one shows users " +
        "the previous release's notes.",
      version,
      newest,
    )
  }

  /**
   * The plugin is free: a `<product-descriptor>` would make Marketplace treat it as paid again.
   * `patchPluginXml` writes the element from a `productDescriptor { }` block in `plugin/build.gradle.kts`,
   * so both places are checked; either one alone can put a descriptor in the shipped plugin.xml.
   */
  @Test
  fun `the shipped plugin carries no product descriptor`() {
    val buildScript = File(repoRoot(), "plugin/build.gradle.kts").readText()
    assertFalse(
      "plugin/build.gradle.kts declares a productDescriptor block; patchPluginXml would write a " +
        "<product-descriptor> into the shipped plugin.xml and Marketplace would list the plugin as paid.",
      Regex("""\bproductDescriptor\b""").containsMatchIn(buildScript),
    )
    assertFalse(
      "plugin.xml declares <product-descriptor>; Marketplace would list the plugin as paid.",
      pluginXmlDeclarations().contains("<product-descriptor"),
    )
    // Not vacuous: the build script read is the one that configures the plugin.
    assertTrue(
      "plugin/build.gradle.kts must still configure intellijPlatform, or this test reads the wrong file",
      buildScript.contains("intellijPlatform {"),
    )
  }

  /**
   * The trap that makes the first defect invisible. `patchPluginXml` overwrites `<change-notes>`,
   * so a second copy in `plugin.xml` is not a duplicate: it is a decoy that absorbs the fix.
   */
  @Test
  fun `plugin_xml carries no change-notes decoy for someone to edit by mistake`() {
    val xml = pluginXmlDeclarations()
    assertFalse(
      "plugin.xml must NOT declare <change-notes>: patchPluginXml overwrites that element from " +
        "plugin/build.gradle.kts, so anything here never ships and editing it silently does " +
        "nothing. Put the notes in build.gradle.kts.",
      xml.contains("<change-notes"),
    )
  }

  /**
   * A hard `<depends>` on the Marketplace plugin makes the IDE refuse to load HotSwan wherever
   * Marketplace is absent or disabled, the normal state of an air-gapped or locked-down enterprise
   * install. Nothing in the plugin binds to it.
   */
  @Test
  fun `the plugin does not hard-depend on the Marketplace plugin`() {
    val xml = pluginXmlDeclarations()
    val hardDepends = Regex("""<depends>\s*com\.intellij\.marketplace\s*</depends>""")
    assertFalse(
      "a hard <depends> on com.intellij.marketplace makes the plugin refuse to load in any IDE " +
        "without it, and nothing in the plugin binds to it.",
      hardDepends.containsMatchIn(xml),
    )
    // The platform modules genuinely are required, so the test must not pass by the file having
    // lost all its <depends> in some unrelated edit.
    assertTrue(
      "the platform dependencies must still be declared — otherwise this test passes vacuously",
      xml.contains("<depends>com.intellij.modules.platform</depends>"),
    )
  }

  /**
   * The notes and the changelog are two hand-written copies; nothing else keeps them in step.
   *
   * Between releases `VERSION_NAME` stays the released version while new entries collect under a leading
   * `## Unreleased`, so that heading is skipped. Bumping `VERSION_NAME` without renaming it still fails.
   */
  @Test
  fun `CHANGELOG documents the version being shipped`() {
    val version = shippedVersion()
    val changelog = File(repoRoot(), "CHANGELOG.md").readText()
    val headings = Regex("""^## (\S+)""", RegexOption.MULTILINE)
      .findAll(changelog).map { it.groupValues[1].trim() }.toList()
    val newest = headings.dropWhile { it.equals("Unreleased", ignoreCase = true) }.firstOrNull()
    assertEquals(
      "CHANGELOG.md's newest `## ` heading must name the version in gradle.properties (without -SNAPSHOT)",
      version,
      newest,
    )
  }

  /**
   * If someone truncates the notes back to older entries, the version test above would still pass on
   * an older `VERSION_NAME`, so the presence of the 2.x line is pinned explicitly while this is a 2.x
   * product.
   */
  @Test
  fun `the change notes cover the 2_0 line, not just 1_x`() {
    val version = shippedVersion()
    if (!version.startsWith("2.")) return
    val block = changeNotesBlock()
    val twoOhHeadings = Regex("""<h3>(2\.\d[^<]*)</h3>""").findAll(block).map { it.groupValues[1] }.toList()
    assertTrue(
      "a 2.x build must ship 2.x change notes; found headings: " +
        Regex("""<h3>([^<]+)</h3>""").findAll(block).map { it.groupValues[1] }.take(6).toList(),
      twoOhHeadings.isNotEmpty(),
    )
  }
}
