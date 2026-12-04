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
package com.skydoves.compose.hotswan.bridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * The path rules of [BridgePathGuard] are only as good as their call sites, and those sit behind an IntelliJ
 * `Project` (`PaletteService`, `HttpBridgeServer`), so the calls are pinned on the source here.
 */
class BridgePathWiringTest {

  private fun code(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      val file = File(dir, relative)
      if (file.isFile) {
        return file.readLines()
          .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
          .joinToString("\n")
      }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  private fun functionBody(source: String, signature: String): String {
    val start = source.indexOf(signature)
    assertTrue("$signature not found", start >= 0)
    val next = Regex("""\n {2}(?:private |internal )?fun """).find(source, start + signature.length)?.range?.first
    return source.substring(start, next ?: source.length)
  }

  private val palette by lazy { code("plugin/src/main/kotlin/com/skydoves/compose/hotswan/palette/PaletteService.kt") }
  private val bridge by lazy { code("plugin/src/main/kotlin/com/skydoves/compose/hotswan/bridge/HttpBridgeServer.kt") }

  private fun assertBefore(body: String, first: String, then: String) {
    val a = body.indexOf(first)
    val b = body.indexOf(then)
    assertTrue("'$first' is missing:\n$body", a >= 0)
    assertTrue("'$then' is missing:\n$body", b >= 0)
    assertTrue("'$first' must run before '$then'", a < b)
  }

  @Test fun `manual edits are refused against the project root before anything is read or registered`() {
    val body = functionBody(palette, "fun showManualVariants(")
    val refusal = "editsOutsideProjectRefusal(variants.flatMap { it.edits }.map { it.file })?.let { refuse(it) }"
    assertBefore(body, refusal, "readText()")
    assertBefore(body, refusal, "activeSession.set(")
  }

  @Test fun `auto explore is refused against the project root before anything is captured or written`() {
    val body = functionBody(palette, "private fun exploreLocked(")
    val refusal = "editsOutsideProjectRefusal(literals.map { it.absolutePath }.distinct())?.let { refuse(it) }"
    assertBefore(body, refusal, "readBaselineTexts(")
    assertBefore(body, refusal, "writeTexts(")
  }

  @Test fun `every write returns early when a target is outside the project`() {
    val body = functionBody(palette, "private fun writeTexts(")
    val refusal = Regex(
      """editsOutsideProjectRefusal\(texts\.keys\)\?\.let \{ reason ->\s*log\([^)]*\)\s*return WriteOutcome\(false, 0, reason\)\s*}""",
    )
    val at = refusal.find(body)?.range?.first ?: -1
    assertTrue("writeTexts must return before writing when a target is outside the project:\n$body", at >= 0)
    assertTrue("…and before any file is resolved", at < body.indexOf("refreshAndFindFileByIoFile"))
  }

  @Test fun `the containment check delegates to the pure rule`() {
    val refusal = functionBody(palette, "private fun editsOutsideProjectRefusal(")
    assertTrue(refusal, refusal.contains("paletteEditsOutsideProject("))
    val rule = palette.substring(palette.indexOf("internal fun paletteEditsOutsideProject("))
    assertTrue(rule.substringBefore("\n}"), rule.substringBefore("\n}").contains("BridgePathGuard.isInside("))
  }

  @Test fun `a refused show reaches the caller as a refusal`() {
    val body = functionBody(bridge, "private fun handlePaletteShow(")
    assertTrue(body, body.contains("catch (e: com.skydoves.compose.hotswan.palette.PaletteService.PaletteRefusal)"))
  }

  @Test fun `the screenshot endpoint sends only what the pure decision returns`() {
    val body = functionBody(bridge, "private fun handlePaletteScreenshot(")
    assertTrue(body, body.contains("val image = BridgePathGuard.paletteScreenshot("))
    assertTrue(body, Regex("""if \(image == null\) \{\s*exchange\.sendResponseHeaders\(404, -1\)\s*return\s*}""").containsMatchIn(body))
    assertTrue(body, body.contains("val bytes = image.bytes") && body.contains("image.contentType"))
    assertFalse("the bytes judged are the bytes sent; the file is not read a second time: $body", body.contains("readBytes"))
    assertTrue(body, body.contains("currentSession()?.snapshots"))
    assertTrue(body, body.contains("sessionShots = {"))
    assertFalse("the endpoint reads no file but the decided one: $body", Regex("""File\(params""").containsMatchIn(body))
    assertFalse("the old home-directory rule must not return: $body", body.contains("user.home"))
  }
}
