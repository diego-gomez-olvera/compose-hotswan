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
package com.skydoves.compose.hotswan.cli

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPOutputStream

class ScreenTest {

  private val tree = UiTree.parse(
    """
    {"nodeCount":6,"nodes":[
      {"id":1,"parentId":-1,"text":"","contentDescription":"","testTag":"","role":"","bounds":[0,0,1080,2400],"actions":[]},
      {"id":2,"parentId":1,"text":"","contentDescription":"","testTag":"save_button","role":"Button","bounds":[40,100,400,200],"actions":["OnClick"]},
      {"id":3,"parentId":2,"text":"Save","contentDescription":"","testTag":"","role":"","bounds":[60,120,380,180],"actions":[]},
      {"id":4,"parentId":1,"text":"Save draft","contentDescription":"","testTag":"","role":"","bounds":[40,300,400,400],"actions":["OnClick"]},
      {"id":5,"parentId":1,"text":"","contentDescription":"Settings","testTag":"","role":"","bounds":[900,100,1000,200],"actions":["OnClick"]},
      {"id":6,"parentId":1,"text":"","contentDescription":"","testTag":"","role":"","bounds":[0,500,1080,2400],"actions":["ScrollBy","ScrollToIndex"]}
    ],"timestamp":1,"available":true}
    """.trimIndent(),
  )

  @Test
  fun exactMatchHidesWeakerTiers() {
    val match = Matcher.find(tree, Selector.parse("Save"))
    assertEquals("exact text", match.tier)
    assertEquals(listOf(3), match.nodes.map { it.id })
  }

  @Test
  fun containsIsTheLastTierAndDescriptionsMatch() {
    assertEquals(listOf(3, 4), Matcher.find(tree, Selector.parse("sav")).nodes.map { it.id })
    assertEquals(listOf(5), Matcher.find(tree, Selector.parse("settings")).nodes.map { it.id })
    assertEquals(listOf(2), Matcher.find(tree, Selector.parse("tag=save_button")).nodes.map { it.id })
    assertEquals(listOf(4), Matcher.find(tree, Selector.parse("#4")).nodes.map { it.id })
    assertTrue(Matcher.find(tree, Selector.parse("Nope")).nodes.isEmpty())
  }

  @Test
  fun aLabelTapsItsClickableAncestor() {
    val label = tree.node(3)!!
    assertEquals(2, tree.actionTarget(label, "OnClick")?.id)
    assertNull(tree.actionTarget(label, "SetText"))
  }

  @Test
  fun outlineFoldsEmptyWrappersAndNamesActions() {
    val outline = tree.outline()
    assertTrue(outline, outline.contains("#2 Button tag=save_button [click]"))
    assertTrue(outline, outline.contains("  #3 \"Save\""))
    assertTrue(outline, outline.contains("#6 [scroll,scroll-to]"))
    assertFalse("the empty root is folded", outline.lines().any { it.trim().startsWith("#1") })
  }

  @Test
  fun unavailableTreeKeepsTheReason() {
    val t = UiTree.parse("""{"nodeCount":0,"nodes":[],"timestamp":1,"available":false,"reason":"no Activity is resumed"}""")
    assertFalse(t.available)
    assertEquals("no Activity is resumed", t.reason)
  }

  @Test
  fun textDiffIsAMultiset() {
    val d = TextDiff.of(listOf("A", "B", "B"), listOf("A", "B", "C"))
    assertEquals(listOf("C"), d.added)
    assertEquals(listOf("B"), d.removed)
    assertFalse(TextDiff.of(listOf("x"), listOf("x")).changed)
  }

  // ── Images ────────────────────────────────────────────────────────────────────

  private fun solid(w: Int, h: Int, color: Int) = Img(w, h, IntArray(w * h) { color })

  private fun paint(img: Img, x0: Int, y0: Int, x1: Int, y1: Int, color: Int): Img {
    val px = img.argb.copyOf()
    for (y in y0 until y1) for (x in x0 until x1) px[y * img.width + x] = color
    return Img(img.width, img.height, px)
  }

  @Test
  fun identicalImagesHaveNoChange() {
    val a = solid(64, 64, 0xFF101010.toInt())
    val d = ImageDiff.diff(a, a)
    assertFalse(d.changed)
    assertEquals("0%", d.percentText())
  }

  @Test
  fun aChangedBlockIsOneRegion() {
    val a = solid(128, 128, 0xFF000000.toInt())
    val b = paint(a, 20, 30, 60, 50, 0xFFFFFFFF.toInt())
    val d = ImageDiff.diff(a, b)
    assertTrue(d.changed)
    assertEquals(1, d.regions.size)
    val box = d.regions.single()
    assertTrue(box.toString(), box.left <= 20 && box.top <= 30 && box.right >= 60 && box.bottom >= 50)
    assertEquals(40 * 20, d.changedPixels)
  }

  @Test
  fun animatedCellsFromTheBeforeShotsAreIgnored() {
    val base = solid(128, 128, 0xFF000000.toInt())
    // A blinking dot moved between two shots of the untouched screen.
    val twinkle = paint(base, 100, 100, 106, 106, 0xFFFFFFFF.toInt())
    val noise = ImageDiff.noiseCells(base, twinkle)
    assertNotNull(noise)
    val after = paint(twinkle, 0, 0, 40, 20, 0xFF00FF00.toInt())
    val d = ImageDiff.diff(base, after, noise = noise)
    assertEquals(1, d.regions.size)
    assertTrue(d.regions.single().top < 32)
    assertTrue(d.noisyCells > 0)
  }

  @Test
  fun loneSpecksBesideARealChangeAreDropped() {
    val a = solid(160, 160, 0xFF000000.toInt())
    var b = paint(a, 0, 0, 48, 32, 0xFFFFFFFF.toInt())
    b = paint(b, 130, 130, 138, 138, 0xFFFFFFFF.toInt())
    val d = ImageDiff.diff(a, b)
    assertEquals(1, d.regions.size)
    assertEquals(48 * 32, d.changedPixels)
  }

  @Test
  fun aChangeThatIsOnlyOneCellIsKept() {
    val a = solid(160, 160, 0xFF000000.toInt())
    val b = paint(a, 130, 130, 138, 138, 0xFFFFFFFF.toInt())
    assertTrue(ImageDiff.diff(a, b).changed)
  }

  @Test
  fun sizeChangeIsReportedNotDiffed() {
    val d = ImageDiff.diff(solid(10, 10, 0), solid(10, 12, 0))
    assertTrue(d.sizeMismatch && d.changed)
  }

  @Test
  fun rawScreencapDecodesWithAndWithoutColourSpace() {
    for (headerSize in listOf(12, 16)) {
      val bytes = rawScreencap(2, 1, headerSize, byteArrayOf(10, 20, 30, -1, 40, 50, 60, -1))
      val img = Img.fromRawScreencap(bytes)!!
      assertEquals(2, img.width)
      assertEquals(0xFF0A141E.toInt(), img.argb[0])
      assertEquals(0xFF28323C.toInt(), img.argb[1])
    }
    assertNull(Img.fromRawScreencap(ByteArray(4)))
  }

  @Test
  fun aMultiDisplayWarningBeforeThePixelsIsSkipped() {
    val warning = "[Warning] Multiple displays were found, but no display id was specified!\nSee dumpsys.\n".toByteArray()
    val img = Img.fromRawScreencap(warning + rawScreencap(1, 1, 16, byteArrayOf(9, 8, 7, -1)))!!
    assertEquals(0xFF090807.toInt(), img.argb[0])
  }

  @Test
  fun theWindowExtentComesFromTheRoots() {
    assertEquals(1080 to 2400, tree.extent())
    val landscape = UiTree.parse("""{"nodes":[{"id":1,"parentId":-1,"bounds":[0,0,2400,1080],"actions":[]},{"id":2,"parentId":1,"text":"Right","bounds":[2000,100,2300,200],"actions":[]}],"available":true}""")
    assertTrue(UiTree.onScreen(landscape.node(2)!!, landscape.extent()!!))
  }

  @Test
  fun gzippedScreencapDecodes() {
    val raw = rawScreencap(1, 1, 16, byteArrayOf(1, 2, 3, -1))
    val gz = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(raw) } }.toByteArray()
    assertEquals(0xFF010203.toInt(), Img.fromGzippedRawScreencap(gz)!!.argb[0])
    assertNull(Img.fromGzippedRawScreencap(raw))
  }

  private fun rawScreencap(w: Int, h: Int, headerSize: Int, pixels: ByteArray): ByteArray {
    val buf = ByteBuffer.allocate(headerSize + pixels.size).order(ByteOrder.LITTLE_ENDIAN)
    buf.putInt(w).putInt(h).putInt(1)
    if (headerSize == 16) buf.putInt(0)
    buf.put(pixels)
    return buf.array()
  }
}
