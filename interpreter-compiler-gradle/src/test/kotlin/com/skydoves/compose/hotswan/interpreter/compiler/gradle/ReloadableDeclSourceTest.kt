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
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A `reloadableDecls[]` row records the source file it was compiled from.
 *
 * The gate's rule is `removed = baseline.keys - current.keys`, and it cannot tell a declaration deleted
 * from the source from one whose file simply was not recompiled. Every route to a cheaper compile unit
 * needs that distinction: a narrowed compile produces a manifest describing one file, so every
 * uncompiled declaration would read as `removed` and the fast path would never be taken. The owning
 * file has to be recorded by the compile that saw the declaration, not inferred afterwards: "absent
 * from every manifest I can see" is ambiguous between "deleted" and "lives in a file I have no evidence
 * about", and guessing wrong in the second direction is a silent stale.
 *
 * The polarity inverts from the literal path and must not be copied by phrase. `LiteralKeyManifest`'s
 * rule is "if the hash does not match you know nothing, so fail open", because there open means
 * attempt the patch. Here the safe behaviour for an unaccounted declaration is to refuse, so a `null`
 * source must never be read as permission.
 */
class ReloadableDeclSourceTest {

  private fun manifest(rows: String) = """{"schemaVersion": 4, "reloadableDecls": [$rows]}"""

  @Test
  fun `a row carrying a source parses it back`() {
    val d = parseReloadableDecls(
      manifest("""{"key":"a.B()","fp":"f1","covered":true,"source":"/m/src/B.kt"}"""),
    ).single()
    assertEquals("/m/src/B.kt", d.source)
    assertEquals("a.B()", d.key)
  }

  @Test
  fun `a row from an OLDER manifest has no source, and that is null rather than blank`() {
    // Backward compatibility is the whole reason this is an added field rather than a schema bump:
    // manifests written without it must keep parsing exactly as they did.
    val d = parseReloadableDecls(manifest("""{"key":"a.B()","fp":"f1","covered":true}""")).single()
    assertNull("an absent source is UNKNOWN, and unknown must not masquerade as a value", d.source)
  }

  @Test
  fun `a blank source is treated as absent, not as a file named empty string`() {
    val d = parseReloadableDecls(
      manifest("""{"key":"a.B()","fp":"f1","covered":true,"source":"   "}"""),
    ).single()
    assertNull(d.source)
  }

  @Test
  fun `the field does not disturb the fields the gate already reads`() {
    val d = parseReloadableDecls(
      manifest("""{"key":"a.B()","fp":"f1","covered":true,"sigFp":"s1","source":"/m/src/B.kt"}"""),
    ).single()
    assertEquals("f1", d.fp)
    assertEquals(true, d.covered)
    assertEquals("s1", d.sigFp)
    assertEquals("/m/src/B.kt", d.source)
  }

  @Test
  fun `an unknown future field is still ignored, so this stays additive for the next one too`() {
    val d = parseReloadableDecls(
      manifest("""{"key":"a.B()","fp":"f1","covered":true,"source":"/m/src/B.kt","somethingNew":7}"""),
    ).single()
    assertEquals("/m/src/B.kt", d.source)
  }

  @Test
  fun `decls group by source, which is the decomposition every per-file design needs`() {
    val decls = parseReloadableDecls(
      manifest(
        """{"key":"a.A()","fp":"1","covered":true,"source":"/m/src/A.kt"},""" +
          """{"key":"a.B()","fp":"2","covered":true,"source":"/m/src/A.kt"},""" +
          """{"key":"a.C()","fp":"3","covered":true,"source":"/m/src/C.kt"}""",
      ),
    )
    val byFile = decls.groupBy { it.source }
    assertEquals(2, byFile.size)
    assertEquals(listOf("a.A()", "a.B()"), byFile["/m/src/A.kt"]!!.map { it.key })
    // Re-merging must return the original set, or a per-file manifest cannot stand in for the blob.
    assertEquals(decls.map { it.key }.toSet(), byFile.values.flatten().map { it.key }.toSet())
  }
}
