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
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The gate that decides whether a reload may push only the module that changed.
 *
 * Pushing one module is much faster than pushing everything downstream, and it is only safe when nothing
 * downstream can be holding an inlined copy of what moved. These pin the rule in both directions, because the
 * two failures are not symmetric: refusing when it was safe costs a slower reload, and allowing when it was not
 * costs a green over an app running old code.
 */
class CrossModuleSurfaceTest {

  private val base = mapOf(
    "com.example.Utils.plusOne" to "h1",
    "com.example.Consts.MAX" to "h2",
  )

  @Test fun `an identical surface is safe`() {
    assertEquals(CrossModuleSurface.Verdict.MODULE_LOCAL_SAFE, CrossModuleSurface.verdict(base, base))
  }

  @Test fun `a purely ADDED declaration is safe — nothing can have inlined it yet`() {
    // The whole point of comparing by name rather than by count: a declaration that did not exist when
    // the app was built cannot be inlined into it, so adding one leaves every downstream module correct.
    val grown = base + ("com.example.Utils.brandNew" to "h3")
    assertEquals(CrossModuleSurface.Verdict.MODULE_LOCAL_SAFE, CrossModuleSurface.verdict(base, grown))
  }

  @Test fun `a CHANGED inline body is not safe, and is named`() {
    val changed = base + ("com.example.Utils.plusOne" to "h1-different")
    assertEquals(CrossModuleSurface.Verdict.DOWNSTREAM_AFFECTED, CrossModuleSurface.verdict(base, changed))
    assertEquals(listOf("com.example.Utils.plusOne"), CrossModuleSurface.offenders(base, changed))
  }

  @Test fun `a REMOVED declaration is not safe`() {
    // Downstream still holds the copy it inlined; nothing in this module will ever overwrite it.
    val shrunk = base - "com.example.Consts.MAX"
    assertEquals(CrossModuleSurface.Verdict.DOWNSTREAM_AFFECTED, CrossModuleSurface.verdict(base, shrunk))
    assertEquals(listOf("com.example.Consts.MAX"), CrossModuleSurface.offenders(base, shrunk))
  }

  @Test fun `NOTHING RECORDED is not a pass`() {
    // A module compiled before this existed, or a file that could not be read. The unknown direction
    // has to be the slow one; treating absence as safety makes the fast path wrong on exactly the
    // builds that cannot answer for themselves.
    assertEquals(CrossModuleSurface.Verdict.DOWNSTREAM_AFFECTED, CrossModuleSurface.verdict(null, base))
  }

  @Test fun `serialize round-trips`() {
    assertEquals(base, CrossModuleSurface.parse(CrossModuleSurface.serialize(base)))
  }

  @Test fun `an empty surface round-trips too`() {
    // A module with no inline functions and no const vals is the common case, and "no entries" must be
    // readable as a surface rather than as a parse failure: the two mean opposite things here.
    val empty = emptyMap<String, String>()
    assertEquals(empty, CrossModuleSurface.parse(CrossModuleSurface.serialize(empty)))
    assertEquals(CrossModuleSurface.Verdict.MODULE_LOCAL_SAFE, CrossModuleSurface.verdict(empty, empty))
  }

  @Test fun `a surface from another schema is unreadable, not misread`() {
    val other = CrossModuleSurface.serialize(base).replace("\"schemaVersion\": 1", "\"schemaVersion\": 99")
    assertNull(CrossModuleSurface.parse(other))
    assertEquals(
      CrossModuleSurface.Verdict.DOWNSTREAM_AFFECTED,
      CrossModuleSurface.verdict(CrossModuleSurface.parse(other), base),
    )
  }

  @Test fun `garbage parses to null rather than to an empty surface`() {
    // These are opposite claims: an empty surface says "this module inlines nothing", null says "I do
    // not know". Conflating them would turn an unreadable file into a pass.
    assertNull(CrossModuleSurface.parse("not json at all"))
    assertNull(CrossModuleSurface.parse(""))
    assertNull(CrossModuleSurface.parse(null))
  }
}
