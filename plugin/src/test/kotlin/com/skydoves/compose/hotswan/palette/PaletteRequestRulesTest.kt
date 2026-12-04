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
package com.skydoves.compose.hotswan.palette

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The MCP parameters must each have a fate, and "quietly ignored" is not one of them.
 *
 * `axes`, `variantCount`, `scopeFile` and `scopeFunction` are serialized by `BridgeClient` and put on
 * the wire; an endpoint that read none of them would answer a `spacing` request with five colour
 * palettes and report success. These tests pin the rule: every parameter is honoured, rejected by
 * name, or acknowledged in `notes`.
 */
class PaletteRequestRulesTest {

  private fun request(
    axes: List<String> = listOf("color"),
    variantCount: Int? = null,
    scopeFile: String? = null,
    scopeFunction: String? = null,
  ) = PaletteExploreRequest(axes, variantCount, scopeFile, scopeFunction)

  private fun accept(v: PaletteRequestVerdict): PaletteRequestVerdict.Accepted {
    assertTrue("expected Accepted, got $v", v is PaletteRequestVerdict.Accepted)
    return v as PaletteRequestVerdict.Accepted
  }

  private fun reject(v: PaletteRequestVerdict): String {
    assertTrue("expected Rejected, got $v", v is PaletteRequestVerdict.Rejected)
    return (v as PaletteRequestVerdict.Rejected).reason
  }

  // ── axes ─────────────────────────────────────────────────────────────────────────────────────

  @Test fun `the color axis is the one axis that runs`() {
    val accepted = accept(PaletteRequestRules.validate(request(axes = listOf("color")), 5))
    assertEquals(5, accepted.variantCount)
    assertTrue("an unremarkable request needs no notes", accepted.notes.isEmpty())
  }

  @Test fun `an unimplemented-but-declared axis is refused by name, never silently swapped for color`() {
    for (axis in listOf("spacing", "radius", "typography", "density")) {
      val reason = reject(PaletteRequestRules.validate(request(axes = listOf(axis)), 5))
      assertTrue("'$axis' must be named in its own refusal: $reason", reason.contains("'$axis'"))
      assertTrue("the refusal must say it is not implemented: $reason", reason.contains("NOT implemented"))
    }
  }

  @Test fun `color plus an unimplemented axis is refused, because half a request is not the request`() {
    val reason = reject(PaletteRequestRules.validate(request(axes = listOf("color", "spacing")), 5))
    assertTrue(reason.contains("'spacing'"))
  }

  @Test fun `every axis the MCP schema enum offers is either implemented or refused by name`() {
    // The schema's enum is the promise the agent reads. Each entry must reach a decision here;
    // an entry that fell through to Accepted would advertise an axis nothing implements.
    for (axis in PaletteRequestRules.DECLARED_AXES) {
      val verdict = PaletteRequestRules.validate(request(axes = listOf(axis)), 5)
      if (axis == PaletteRequestRules.IMPLEMENTED_AXIS) {
        accept(verdict)
      } else {
        assertTrue("'$axis' must be named", reject(verdict).contains("'$axis'"))
      }
    }
  }

  @Test fun `an axis name outside the schema enum is refused as unknown`() {
    val reason = reject(PaletteRequestRules.validate(request(axes = listOf("elevation")), 5))
    assertTrue(reason.contains("unknown axis"))
    assertTrue(reason.contains("'elevation'"))
  }

  @Test fun `a missing or blank axes list is refused rather than defaulted to color`() {
    assertTrue(reject(PaletteRequestRules.validate(request(axes = emptyList()), 5)).contains("'axes' is required"))
    assertTrue(reject(PaletteRequestRules.validate(request(axes = listOf("  ")), 5)).contains("'axes' is required"))
  }

  @Test fun `axis names are matched after trimming, so whitespace is not an unknown axis`() {
    accept(PaletteRequestRules.validate(request(axes = listOf(" color ")), 5))
  }

  // ── variantCount ─────────────────────────────────────────────────────────────────────────────

  @Test fun `variantCount slices the generated list instead of being ignored`() {
    val accepted = accept(PaletteRequestRules.validate(request(variantCount = 3), 5))
    assertEquals(3, accepted.variantCount)
    assertTrue(
      "an honoured-but-reducing count must be visible to the caller: ${accepted.notes}",
      accepted.notes.any { it.contains("variantCount=3 was honoured") },
    )
  }

  @Test fun `an absent variantCount explores everything available and says nothing about it`() {
    val accepted = accept(PaletteRequestRules.validate(request(variantCount = null), 5))
    assertEquals(5, accepted.variantCount)
    assertTrue(accepted.notes.isEmpty())
  }

  @Test fun `asking for more variants than exist is refused rather than silently clamped`() {
    // The MCP schema advertises "max 9" while the generator ships 5 curated palettes. Returning 5
    // for a request of 9 and calling it success would be a false success.
    val reason = reject(PaletteRequestRules.validate(request(variantCount = 9), 5))
    assertTrue(reason.contains("variantCount=9"))
    assertTrue(reason.contains("at most 5"))
  }

  @Test fun `exactly the available count is honoured`() {
    assertEquals(5, accept(PaletteRequestRules.validate(request(variantCount = 5), 5)).variantCount)
  }

  @Test fun `a nonsensical variantCount is refused`() {
    assertTrue(reject(PaletteRequestRules.validate(request(variantCount = 0), 5)).contains("variantCount=0"))
    assertTrue(reject(PaletteRequestRules.validate(request(variantCount = -1), 5)).contains("variantCount=-1"))
  }

  @Test fun `with no variants available nothing is accepted`() {
    assertTrue(reject(PaletteRequestRules.validate(request(), 0)).contains("no palette variants"))
  }

  // ── scopeFile / scopeFunction ────────────────────────────────────────────────────────────────

  @Test fun `scopeFile is honoured and the caller is told so`() {
    val accepted = accept(PaletteRequestRules.validate(request(scopeFile = "/p/Color.kt"), 5))
    assertEquals("/p/Color.kt", accepted.scopeFile)
    assertTrue(accepted.notes.any { it.contains("scopeFile='/p/Color.kt' was honoured") })
  }

  @Test fun `scopeFunction cannot be honoured, so it comes back named as ignored`() {
    // Hard-failing it would make scopeFile unusable: the MCP schema documents scopeFunction as
    // required whenever scopeFile is given. Named in the reply is the opposite of silent.
    val accepted = accept(
      PaletteRequestRules.validate(request(scopeFile = "/p/Color.kt", scopeFunction = "AppTheme"), 5),
    )
    val note = accepted.notes.firstOrNull { it.contains("scopeFunction") }
    assertTrue("scopeFunction must be reported, not dropped: ${accepted.notes}", note != null)
    assertTrue(note!!.contains("IGNORED"))
    assertTrue(note.contains("AppTheme"))
  }

  @Test fun `a blank scope parameter is treated as absent, not as an ignored one`() {
    val accepted = accept(PaletteRequestRules.validate(request(scopeFile = "  ", scopeFunction = ""), 5))
    assertEquals(null, accepted.scopeFile)
    assertTrue(accepted.notes.isEmpty())
  }

  @Test fun `every non-honoured parameter produces a note, so notes is never empty when one was dropped`() {
    val accepted = accept(
      PaletteRequestRules.validate(
        request(variantCount = 2, scopeFile = "/p/Color.kt", scopeFunction = "AppTheme"),
        5,
      ),
    )
    assertEquals("one note per non-default parameter: ${accepted.notes}", 3, accepted.notes.size)
  }
}
