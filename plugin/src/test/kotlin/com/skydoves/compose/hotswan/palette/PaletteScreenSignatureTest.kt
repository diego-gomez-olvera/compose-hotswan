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

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The screenshot signature that auto mode's "distinct variant" verdict stands on.
 *
 * Palette's claim is "here are N different-looking variants". The reload pipeline cannot substantiate
 * that claim (it reports on a file); the per-variant screenshot can. These tests pin the two ways the
 * measurement could betray it: calling a real theme change "unchanged" (which would refuse a working
 * explore), and calling device noise "changed" (which would report identical variants as distinct).
 */
class PaletteScreenSignatureTest {

  private fun frame(
    width: Int = 320,
    height: Int = 640,
    background: Color = Color(0xF8, 0xFA, 0xFC),
    paint: (BufferedImage) -> Unit = {},
  ): BufferedImage {
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    val g = image.createGraphics()
    g.color = background
    g.fillRect(0, 0, width, height)
    g.dispose()
    paint(image)
    return image
  }

  private fun png(image: BufferedImage): ByteArray {
    val out = ByteArrayOutputStream()
    ImageIO.write(image, "png", out)
    return out.toByteArray()
  }

  /** Repaint a rectangle, as a status-bar clock or a recoloured surface would. */
  private fun BufferedImage.fill(x: Int, y: Int, w: Int, h: Int, color: Color) {
    val g = createGraphics()
    g.color = color
    g.fillRect(x, y, w, h)
    g.dispose()
  }

  // ── the measurement itself ───────────────────────────────────────────────────────────────────

  @Test fun `the signature is one mean RGB triple per grid cell`() {
    val sig = PaletteScreenSignature.ofImage(frame())
    assertEquals(PaletteScreenSignature.GRID * PaletteScreenSignature.GRID * 3, sig.size)
    assertEquals(0xF8, sig[0])
    assertEquals(0xFA, sig[1])
    assertEquals(0xFC, sig[2])
  }

  @Test fun `the same frame twice is a distance of zero`() {
    assertEquals(0.0, PaletteScreenSignature.distance(PaletteScreenSignature.ofImage(frame()), PaletteScreenSignature.ofImage(frame())), 0.0001)
    assertFalse(PaletteScreenSignature.isDistinct(PaletteScreenSignature.ofImage(frame()), PaletteScreenSignature.ofImage(frame())))
  }

  // ── must not report "changed" for device noise ───────────────────────────────────────────────

  @Test fun `a status-bar clock ticking is NOT a changed screen`() {
    // ~2% of the width and ~1% of the height, in the top-left cell, flipped to pure black. This is
    // the case that makes byte comparison useless and that the threshold exists to reject.
    val after = frame().also { it.fill(6, 4, 40, 14, Color.BLACK) }
    val distance = PaletteScreenSignature.distance(
      PaletteScreenSignature.ofImage(frame()),
      PaletteScreenSignature.ofImage(after),
    )
    assertTrue("clock tick moved the signature by $distance", distance < PaletteScreenSignature.DISTINCT_THRESHOLD)
    assertFalse(PaletteScreenSignature.isDistinct(PaletteScreenSignature.ofImage(frame()), PaletteScreenSignature.ofImage(after)))
  }

  @Test fun `a one-pixel-per-cell speckle is NOT a changed screen`() {
    val after = frame().also { image ->
      for (gy in 0 until PaletteScreenSignature.GRID) {
        for (gx in 0 until PaletteScreenSignature.GRID) {
          image.fill(gx * 40 + 1, gy * 80 + 1, 2, 2, Color.BLACK)
        }
      }
    }
    assertFalse(
      PaletteScreenSignature.isDistinct(
        PaletteScreenSignature.ofImage(frame()),
        PaletteScreenSignature.ofImage(after),
      ),
    )
  }

  // ── must report "changed" for a real palette swap ────────────────────────────────────────────

  @Test fun `a whole-surface recolour IS a changed screen`() {
    val light = frame(background = Color(0xF8, 0xFA, 0xFC))
    val dark = frame(background = Color(0x1A, 0x1A, 0x2E))
    assertTrue(PaletteScreenSignature.isDistinct(PaletteScreenSignature.ofImage(light), PaletteScreenSignature.ofImage(dark)))
  }

  @Test fun `recolouring only the top bar IS a changed screen`() {
    // The subtlest change a real variant makes: primary applied to a toolbar, ~9% of the frame.
    val before = frame().also { it.fill(0, 0, 320, 56, Color(0x66, 0x50, 0xA4)) }
    val after = frame().also { it.fill(0, 0, 320, 56, Color(0xB8, 0x5C, 0x38)) }
    val distance = PaletteScreenSignature.distance(
      PaletteScreenSignature.ofImage(before),
      PaletteScreenSignature.ofImage(after),
    )
    assertTrue("toolbar recolour only moved the signature by $distance", distance >= PaletteScreenSignature.DISTINCT_THRESHOLD)
  }

  @Test fun `two different curated variants are distinguishable from each other, not just from baseline`() {
    val soft = frame(background = Color(0xFF, 0xD9, 0xE2))
    val cool = frame(background = Color(0xDB, 0xEA, 0xFE))
    assertTrue(PaletteScreenSignature.isDistinct(PaletteScreenSignature.ofImage(soft), PaletteScreenSignature.ofImage(cool)))
  }

  // ── encoding + defensive behaviour ───────────────────────────────────────────────────────────

  @Test fun `PNG bytes decode to the same signature as the image they encode`() {
    val image = frame().also { it.fill(0, 0, 320, 100, Color(0x10, 0xB9, 0x81)) }
    val fromBytes = PaletteScreenSignature.of(png(image))
    assertNotNull(fromBytes)
    assertTrue(PaletteScreenSignature.ofImage(image).contentEquals(fromBytes!!))
  }

  @Test fun `bytes that are not an image yield no signature`() {
    assertNull(PaletteScreenSignature.of(null))
    assertNull(PaletteScreenSignature.of(ByteArray(0)))
    assertNull(PaletteScreenSignature.of("not a png".toByteArray()))
  }

  @Test fun `an un-comparable pair is never called identical`() {
    // "identical" is the verdict that refuses an explore. A missing or malformed frame must never
    // produce it by accident: it must read as maximally different and be handled explicitly.
    val sig = PaletteScreenSignature.ofImage(frame())
    assertEquals(Double.MAX_VALUE, PaletteScreenSignature.distance(sig, null), 0.0)
    assertEquals(Double.MAX_VALUE, PaletteScreenSignature.distance(null, sig), 0.0)
    assertEquals(Double.MAX_VALUE, PaletteScreenSignature.distance(sig, IntArray(3)), 0.0)
    assertEquals(Double.MAX_VALUE, PaletteScreenSignature.distance(IntArray(0), IntArray(0)), 0.0)
  }

  @Test fun `resolution does not change the verdict`() {
    // A 1080x2400 phone and a 320x640 fixture must agree; the sampler is resolution-independent.
    val small = PaletteScreenSignature.ofImage(frame(320, 640, Color(0x1A, 0x1A, 0x2E)))
    val large = PaletteScreenSignature.ofImage(frame(1080, 2400, Color(0x1A, 0x1A, 0x2E)))
    assertEquals(0.0, PaletteScreenSignature.distance(small, large), 0.0001)
  }

  @Test fun `a degenerate frame does not throw`() {
    assertEquals(
      PaletteScreenSignature.GRID * PaletteScreenSignature.GRID * 3,
      PaletteScreenSignature.ofImage(BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB)).size,
    )
  }
}
