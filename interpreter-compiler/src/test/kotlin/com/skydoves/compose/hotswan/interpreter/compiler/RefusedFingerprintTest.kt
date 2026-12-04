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
package com.skydoves.compose.hotswan.interpreter.compiler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Issuetracker #41: an edit inside a declaration HotSwan leaves native (a generic function here) was reported as
 * applied, and the IDE named every refused declaration of the edited file. Each refusal now carries the fingerprint of
 * its own source text beside the manifest, so a reload can tell an edit inside it from an edit beside it.
 */
class RefusedFingerprintTest {

  @get:Rule val tmp = TemporaryFolder()

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """.trimIndent()

  private val v1 = """
    package demo

    fun plain(): Int = 1

    fun <T> generic(x: T): T {
      return x
    }
  """.trimIndent()

  /** The fingerprints the compile of [source] wrote beside `Demo.kt`'s manifest. */
  private fun fingerprints(dir: String, source: String): Map<String, String> {
    val sidecar = tmp.newFolder("$dir-sidecar")
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder(dir),
      sources = mapOf("Interpreter.kt" to interpreterStub, "Demo.kt" to source),
      sidecarBuildDir = sidecar,
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    val file = File(sidecar, SkipManifest.RELATIVE_DIR)
      .listFiles { f -> f.name.startsWith("Demo.kt-") && f.name.endsWith(SkipManifest.FILE_SUFFIX + SkipManifest.FINGERPRINT_SUFFIX) }
      .orEmpty().single()
    return file.readLines().filter { it.isNotBlank() }.associate { it.substringBefore('\t') to it.substringAfter('\t') }
  }

  @Test fun `an edit above a refused declaration keeps its fingerprint, an edit inside changes it`() {
    val before = fingerprints("v1", v1)
    assertEquals("the refused declaration is fingerprinted", setOf("demo.DemoKt.generic"), before.keys)
    val above = fingerprints("above", v1.replace("fun plain(): Int = 1", "fun plain(): Int = 1\n\nfun added(): Int = 2"))
    assertEquals("moved, not edited", before, above)
    val inside = fingerprints("inside", v1.replace("  return x", "  println(x)\n  return x"))
    assertNotEquals("edited", before.getValue("demo.DemoKt.generic"), inside.getValue("demo.DemoKt.generic"))
  }

  private fun sha(text: String) =
    java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

  /**
   * The oracle is the declaration's own text, hashed here, not anything the plugin computes: the fingerprint must be
   * exactly that, whichever line endings or BOM the file on disk has. The compiler's offsets index the text without a
   * BOM and with `\r\n` as `\n`; sliced from the raw bytes instead, every line above it on a Windows checkout would
   * shift the slice.
   */
  @Test fun `the fingerprint is the declaration's own text in any line ending, with or without a BOM`() {
    val expected = sha("fun <T> generic(x: T): T {\n  return x\n}")
    val encodings = mapOf(
      "lf" to v1,
      "crlf" to v1.replace("\n", "\r\n"),
      "bom-lf" to "\uFEFF" + v1,
      "bom-crlf" to "\uFEFF" + v1.replace("\n", "\r\n"),
    )
    for ((label, text) in encodings) {
      assertEquals(label, mapOf("demo.DemoKt.generic" to expected), fingerprints(label, text))
    }
  }

  @Test fun `overloads share one row, which an edit to either changes`() {
    val two = v1 + "\n\nfun <T> generic(x: T, y: Int): T {\n  return x // second\n}\n"
    val before = fingerprints("overloads", two)
    assertEquals(setOf("demo.DemoKt.generic"), before.keys)
    val second = fingerprints("overload-second", two.replace("  return x // second", "  println(y)\n  return x // second"))
    assertNotEquals(before.getValue("demo.DemoKt.generic"), second.getValue("demo.DemoKt.generic"))
  }

  @Test fun `a refusal without a source range gets no fingerprint`() {
    val text = "fun <T> a(x: T): T = x\n"
    val rows = SkipManifest.renderFingerprints(
      text,
      listOf(
        SkipManifest.Refusal("demo.AKt.a", "GENERIC_DECLARATION", "-", "why", listOf(0 until text.length - 1)),
        SkipManifest.Refusal("demo.Adapter", "SOME_ADAPTER_CODE", "-", "why"),
        SkipManifest.Refusal("demo.Out", "GENERIC_DECLARATION", "-", "why", listOf(0 until text.length + 5)),
      ),
    )
    assertEquals(listOf("demo.AKt.a"), rows.lines().filter { it.isNotBlank() }.map { it.substringBefore('\t') })
  }

  /** The other artifact (the Gradle plugin's `RefusedDeclarations`) hard-codes these. */
  @Test fun `the fingerprint file's name is pinned`() {
    assertEquals(".refused", SkipManifest.FILE_SUFFIX)
    assertEquals(".fp", SkipManifest.FINGERPRINT_SUFFIX)
  }
}
