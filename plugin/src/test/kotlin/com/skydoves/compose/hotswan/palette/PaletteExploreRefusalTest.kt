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

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An explore in which no variant moved the screen is a refusal, not a result.
 *
 * A patch count cannot answer that question: `runLiteralPatch(...).reloadedCount` traces back to
 * `Interpreter.applyLiteralPatch` returning `typedValues.size`, a receipt for map insertions that
 * equals what was sent whether or not any compiler-emitted wrapper exists for those keys. Gating on
 * `reloadedCount >= patches.size` would pass by construction and report five identical screenshots
 * as five variants.
 */
class PaletteExploreRefusalTest {

  private fun snapshot(id: String, changed: Boolean?) = PaletteService.VariantSnapshot(
    variantId = id,
    name = id,
    description = "",
    screenshotPath = "/snapshots/$id.png",
    screenshotId = 1,
    screenChanged = changed,
  )

  @Test fun `one proven variant is enough to return a result`() {
    assertNull(
      paletteExploreRefusal(
        "Color.kt",
        listOf(snapshot("a", false), snapshot("b", true), snapshot("c", false)),
      ),
    )
  }

  @Test fun `all variants proven is a result`() {
    assertNull(paletteExploreRefusal("Color.kt", listOf(snapshot("a", true), snapshot("b", true))))
  }

  @Test fun `no variant changing the screen is refused, not returned with a warning`() {
    val reason = paletteExploreRefusal("Color.kt", List(5) { snapshot("v$it", false) })
    assertNotNull(reason)
    assertTrue("the refusal must name the file it rewrote", reason!!.contains("Color.kt"))
    assertTrue("and say what the caller would otherwise have believed", reason.contains("5 identical screenshots"))
    assertTrue("and name what to check", reason.contains("HotSwan Gradle plugin applied"))
  }

  @Test fun `an unmeasured verdict never counts as proof`() {
    // null means "Palette did not measure this": a manual snapshot, or one whose capture failed.
    // Treating it as success is how a no-op becomes a green.
    assertNotNull(paletteExploreRefusal("Color.kt", listOf(snapshot("a", null), snapshot("b", null))))
    assertNotNull(paletteExploreRefusal("Color.kt", listOf(snapshot("a", null), snapshot("b", false))))
  }

  @Test fun `capturing nothing at all is refused and carries the notes explaining why`() {
    val reason = paletteExploreRefusal("Color.kt", emptyList(), listOf("variant 'soft-pastel' was skipped: reason."))
    assertNotNull(reason)
    assertTrue(reason!!.contains("no variant could be applied to Color.kt"))
    assertTrue("the skip reasons must survive into the refusal", reason.contains("soft-pastel"))
  }
}
