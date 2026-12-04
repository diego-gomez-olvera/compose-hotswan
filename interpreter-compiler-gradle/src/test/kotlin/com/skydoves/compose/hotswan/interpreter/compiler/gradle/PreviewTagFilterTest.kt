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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * `@PreviewScreenshot(tags = […])` filtering.
 *
 * `preview.api` exports `tags()`, and the annotation's KDoc documents `-Photswan.preview.tags=smoke`,
 * multipreview inheritance and "the captured set is their union". `CapturePreviewsTask` scans source, so
 * these pin its rules against that documented contract.
 */
class PreviewTagFilterTest {

  @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

  // ── the filter rule ────────────────────────────────────────────────────────────────────────────

  @Test fun `no filter captures everything, tagged or not`() {
    assertTrue(matchesPreviewTags(emptyList(), emptyList()))
    assertTrue(matchesPreviewTags(listOf("smoke"), emptyList()))
    // Blank labels are not a filter: `-Photswan.preview.tags=` must not silently capture nothing.
    assertTrue(matchesPreviewTags(emptyList(), listOf("", "   ")))
  }

  @Test fun `a filter keeps ANY overlap`() {
    assertTrue(matchesPreviewTags(listOf("detail", "smoke"), listOf("smoke")))
    assertTrue(matchesPreviewTags(listOf("smoke"), listOf("smoke", "detail")))
    assertFalse(matchesPreviewTags(listOf("detail"), listOf("smoke")))
  }

  /**
   * Verbatim from the annotation's KDoc: *"Empty (default) means the preview is captured only in an
   * unfiltered (capture-all) run."* An untagged preview is therefore skipped under a filter, the one rule a
   * reader is most likely to assume the other way round.
   */
  @Test fun `an UNTAGGED preview is skipped under a filter`() {
    assertFalse(matchesPreviewTags(emptyList(), listOf("smoke")))
  }

  // ── reading the annotation ─────────────────────────────────────────────────────────────────────

  @Test fun `tags are read in the forms the Kdoc uses`() {
    assertEquals(listOf("smoke", "detail"), parsePreviewScreenshotTags("""@PreviewScreenshot(tags = ["smoke", "detail"])"""))
    assertEquals(listOf("smoke"), parsePreviewScreenshotTags("""@PreviewScreenshot(tags=["smoke"])"""))
    // renderDelay on either side of tags: both are documented parameters of the same annotation.
    assertEquals(listOf("a"), parsePreviewScreenshotTags("""@PreviewScreenshot(renderDelay = 500, tags = ["a"])"""))
    assertEquals(listOf("a"), parsePreviewScreenshotTags("""@PreviewScreenshot(tags = ["a"], renderDelay = 500)"""))
  }

  @Test fun `a renderDelay-only annotation carries no tags, and neither does no annotation`() {
    assertEquals(emptyList<String>(), parsePreviewScreenshotTags("@PreviewScreenshot(renderDelay = 500)"))
    assertEquals(emptyList<String>(), parsePreviewScreenshotTags("@Preview\n@Composable"))
  }

  // ── multipreview indexing, the half that makes inheritance reachable ───────────────────────────

  /**
   * The KDoc's own example. The function has no literal `@Preview`, so a source regex anchored on
   * `@Preview` cannot see it at all and its inherited tags would never matter without this index.
   */
  @Test fun `a project-declared multipreview lends its tags`() {
    val root = tmp.newFolder("proj")
    write(
      root,
      "src/main/kotlin/Anns.kt",
      """
      package demo
      @Preview
      @PreviewScreenshot(tags = ["smoke"])
      annotation class SmokePreview
      """.trimIndent(),
    )
    val index = indexMultipreviewTags(root)
    assertEquals(listOf("smoke"), index["SmokePreview"])
  }

  @Test fun `an annotation class WITHOUT @Preview is not a multipreview`() {
    val root = tmp.newFolder("proj")
    write(
      root,
      "src/main/kotlin/Anns.kt",
      """
      package demo
      @PreviewScreenshot(tags = ["smoke"])
      annotation class NotAPreview
      """.trimIndent(),
    )
    // `@Preview` is what makes it a multipreview; a bare tag carrier would make every annotated function a
    // preview, which Compose would not agree with.
    assertFalse(indexMultipreviewTags(root).containsKey("NotAPreview"))
  }

  /** AndroidX's built-ins live in an AAR, so no scan of the project can find them; they are seeded. */
  @Test fun `the AndroidX built-in multipreviews are seeded, untagged`() {
    val index = indexMultipreviewTags(tmp.newFolder("empty"))
    for (name in listOf("PreviewLightDark", "PreviewScreenSizes", "PreviewFontScale", "PreviewDynamicColors")) {
      assertTrue("$name must be known even with no source declaring it", index.containsKey(name))
      assertEquals(emptyList<String>(), index[name])
    }
  }

  // ── the order-independence the annotation's own KDoc requires ─────────────────────────────────

  /**
   * The KDoc shows `@PreviewScreenshot` below `@Preview` in one example and above it in the multipreview
   * one. The scanner's regex starts at the preview annotation, so without walking backwards one of the two
   * documented spellings would silently carry no tags.
   */
  @Test fun `an annotation written ABOVE the preview annotation is still read`() {
    val content = "@PreviewScreenshot(tags = [\"smoke\"])\n@Preview\n@Composable\nfun Foo() {}"
    val previewAt = content.indexOf("@Preview\n")
    assertEquals("@PreviewScreenshot(tags = [\"smoke\"])", annotationRunBefore(content, previewAt))
  }

  @Test fun `the run stops at the first non-annotation line`() {
    val content = "fun Unrelated() {}\n\n@Preview\n@Composable\nfun Foo() {}"
    assertEquals("", annotationRunBefore(content, content.indexOf("@Preview")))
  }

  // ── the preview-function regex ─────────────────────────────────────────────────────────────────

  /**
   * A wrongly interpolated raw string can produce a regex that matches nothing, and then
   * `captureAllPreviews` reports "No @Preview functions found in project" on a project full of them while
   * every filter test above stays green. These drive the regex itself.
   */
  @Test fun `a literal @Preview function is found`() {
    val re = previewFunctionRegex(emptyList())
    assertEquals("Foo", re.find("@Preview\n@Composable\nprivate fun Foo() {}")?.groupValues?.get(1))
    assertEquals("Bar", re.find("@Preview(showBackground = true)\n@Composable\nfun Bar() {}")?.groupValues?.get(1))
  }

  @Test fun `a multipreview-only function is found once its annotation is known`() {
    val src = "@SmokePreview\n@Composable\nprivate fun Foo() {}"
    assertEquals(
      "unknown annotation — not a preview",
      null,
      previewFunctionRegex(emptyList()).find(src)?.groupValues?.get(1),
    )
    assertEquals("Foo", previewFunctionRegex(listOf("SmokePreview")).find(src)?.groupValues?.get(1))
  }

  /** `@PreviewScreenshot` is a tag carrier. Compose does not render it, so it is not a preview. */
  @Test fun `@PreviewScreenshot alone is NOT a preview`() {
    val re = previewFunctionRegex(emptyList())
    assertEquals(null, re.find("@PreviewScreenshot(tags = [\"a\"])\n@Composable\nfun Foo() {}")?.groupValues?.get(1))
  }

  /** The AndroidX built-ins must be discoverable with no source declaring them. */
  @Test fun `a built-in multipreview is found through the seeded index`() {
    val re = previewFunctionRegex(indexMultipreviewTags(tmp.newFolder("empty")).keys)
    assertEquals("Foo", re.find("@PreviewLightDark\n@Composable\nfun Foo() {}")?.groupValues?.get(1))
  }

  // ── the wiring, without which every rule above is a no-op ─────────────────────────────────────

  /**
   * An unwired `ListProperty` does not fail: it captures everything. The pure rules above would all stay
   * green with the `-P` flag never reaching the task, so the wiring is checked too. Source scan, because the
   * plugin registers the task against a real Android project this module cannot construct.
   */
  @Test fun `the plugin reads hotswan-preview-tags and the task applies it`() {
    val plugin = source("InterpreterCompilerGradlePlugin.kt")
    assertTrue(
      "the established property name must be kept — existing users must not relearn the flag",
      plugin.contains("\"hotswan.preview.tags\""),
    )
    assertTrue("…and it must reach the task's own property", plugin.contains("task.tags.convention("))

    val task = source("CapturePreviewsTask.kt")
    assertTrue(
      "the action must consult the filter; a property nothing reads is a flag that does nothing",
      task.contains("matchesPreviewTags(it.tags, requestedTags)"),
    )
    assertTrue(
      "a filter that matches nothing must SAY so — otherwise it reads as a project with no previews",
      task.contains("No previews match tags"),
    )
  }

  private fun source(name: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      val f = File(
        dir,
        "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/" +
          "compiler/gradle/$name",
      )
      if (f.isFile) return f.readText()
      dir = dir.parentFile
    }
    throw AssertionError("$name not found from user.dir=${System.getProperty("user.dir")}")
  }

  private fun write(root: File, relative: String, text: String) {
    val file = File(root, relative)
    file.parentFile.mkdirs()
    file.writeText(text)
  }
}
