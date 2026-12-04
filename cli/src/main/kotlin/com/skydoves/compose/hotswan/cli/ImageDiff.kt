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

import java.awt.BasicStroke
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.BitSet
import javax.imageio.ImageIO

/** An ARGB image held as plain ints, so diffing never goes through `BufferedImage.getRGB` per pixel. */
internal class Img(val width: Int, val height: Int, val argb: IntArray) {
  init {
    require(argb.size == width * height) { "pixel buffer is ${argb.size}, expected ${width * height}" }
  }

  fun toBufferedImage(): BufferedImage = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).also {
    it.setRGB(0, 0, width, height, argb, 0, width)
  }

  companion object {

    /**
     * Decodes `adb exec-out screencap` (no `-p`): a little-endian header of width, height, pixel format,
     * plus a colour-space word since Android 9, followed by RGBA_8888 pixels. Skipping the device-side
     * PNG encode is what makes the raw form faster. `null` for any other layout.
     */
    fun fromRawScreencap(bytes: ByteArray): Img? = decodeRawAt(bytes, 0) ?: decodeAfterWarning(bytes)

    /**
     * A multi-display device makes `screencap` print a warning to stdout before the pixels when no display
     * is named. The header then starts right after one of the warning's line breaks.
     */
    private fun decodeAfterWarning(bytes: ByteArray): Img? {
      val limit = minOf(bytes.size, 2_048)
      for (i in 0 until limit) {
        if (bytes[i] == '\n'.code.toByte()) decodeRawAt(bytes, i + 1)?.let { return it }
      }
      return null
    }

    private fun decodeRawAt(bytes: ByteArray, offset: Int): Img? {
      if (bytes.size - offset < 12) return null
      val header = ByteBuffer.wrap(bytes, offset, 12).order(ByteOrder.LITTLE_ENDIAN)
      val w = header.int
      val h = header.int
      val format = header.int
      if (w <= 0 || h <= 0 || w > 10_000 || h > 10_000) return null
      val pixelBytes = w.toLong() * h * 4
      val headerSize = (bytes.size - offset - pixelBytes).toInt()
      // 1 = RGBA_8888, 2 = RGBX_8888; both are four bytes per pixel in R, G, B, A order.
      if ((format != 1 && format != 2) || (headerSize != 12 && headerSize != 16)) return null
      val out = IntArray(w * h)
      var p = offset + headerSize
      for (i in out.indices) {
        val r = bytes[p].toInt() and 0xFF
        val g = bytes[p + 1].toInt() and 0xFF
        val b = bytes[p + 2].toInt() and 0xFF
        out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        p += 4
      }
      return Img(w, h, out)
    }

    /** [fromRawScreencap] of a gzip stream (`screencap | gzip -1`, a quarter of the bytes over adb). */
    fun fromGzippedRawScreencap(bytes: ByteArray): Img? = runCatching {
      if (bytes.size < 18 || bytes[0] != 0x1f.toByte() || bytes[1] != 0x8b.toByte()) return null
      fromRawScreencap(java.util.zip.GZIPInputStream(ByteArrayInputStream(bytes), 1 shl 16).readBytes())
    }.getOrNull()

    fun fromPng(bytes: ByteArray): Img? = runCatching {
      // Skip a multi-display warning printed before the PNG signature.
      val start = (0..minOf(bytes.size - 8, 2_048)).firstOrNull { i ->
        bytes[i] == 0x89.toByte() && bytes[i + 1] == 'P'.code.toByte() && bytes[i + 2] == 'N'.code.toByte() && bytes[i + 3] == 'G'.code.toByte()
      } ?: 0
      val image = ImageIO.read(ByteArrayInputStream(bytes, start, bytes.size - start)) ?: return null
      fromBufferedImage(image)
    }.getOrNull()

    fun fromBufferedImage(image: BufferedImage): Img {
      val w = image.width
      val h = image.height
      val px = image.getRGB(0, 0, w, h, null, 0, w)
      return Img(w, h, px)
    }
  }
}

internal data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
  val width: Int get() = right - left
  val height: Int get() = bottom - top
  override fun toString(): String = "${width}x$height at ($left,$top)"
}

internal class DiffResult(
  val changedPixels: Int,
  val comparedPixels: Int,
  /** Connected changed areas, largest first. */
  val regions: List<Box>,
  /** Pixels counted as changed (inside kept regions), for the overlay. */
  val mask: BitSet,
  /** Cells left out because they moved on their own between two before-shots (animation, a clock). */
  val noisyCells: Int,
  val sizeMismatch: Boolean,
) {
  val box: Box? get() = regions.takeIf { it.isNotEmpty() }?.let { r -> Box(r.minOf { it.left }, r.minOf { it.top }, r.maxOf { it.right }, r.maxOf { it.bottom }) }
  val ratio: Double get() = if (comparedPixels == 0) 0.0 else changedPixels.toDouble() / comparedPixels
  val changed: Boolean get() = sizeMismatch || regions.isNotEmpty()

  /** `4.13%`, with a floor so a few changed pixels never print as `0.00%`. */
  fun percentText(): String = when {
    changedPixels == 0 -> "0%"
    ratio < 0.0001 -> "<0.01%"
    else -> String.format(java.util.Locale.ROOT, "%.2f%%", ratio * 100)
  }

  /** The same result without [dropped] regions (system UI the caller recognised). */
  fun without(dropped: List<Box>, width: Int): DiffResult {
    if (dropped.isEmpty()) return this
    val kept = regions - dropped.toSet()
    val mask2 = BitSet()
    var count = 0
    var i = mask.nextSetBit(0)
    while (i >= 0) {
      val x = i % width
      val y = i / width
      if (kept.any { x >= it.left && x < it.right && y >= it.top && y < it.bottom }) {
        mask2.set(i)
        count++
      }
      i = mask.nextSetBit(i + 1)
    }
    return DiffResult(count, comparedPixels, kept, mask2, noisyCells, sizeMismatch)
  }
}

internal object ImageDiff {
  /** Side of the square cells changes are grouped into; a cell is the unit of "something changed here". */
  const val CELL: Int = 16

  /** A cell counts as changed when at least this many of its pixels moved; lone flickering pixels do not. */
  private const val MIN_PIXELS_PER_CELL = 6

  /**
   * The regions that changed between [before] and [after]. Pixels whose strongest channel moved by more
   * than [threshold] (of 255) are grouped into [CELL]-sized cells; cells in [noise] (see [noiseCells]) are
   * ignored, and the remaining changed cells are joined into connected regions.
   */
  fun diff(before: Img, after: Img, threshold: Int = 24, noise: BitSet? = null): DiffResult {
    if (before.width != after.width || before.height != after.height) {
      return DiffResult(0, 0, emptyList(), BitSet(), 0, sizeMismatch = true)
    }
    val w = before.width
    val h = before.height
    val cols = (w + CELL - 1) / CELL
    val rows = (h + CELL - 1) / CELL
    val perCell = IntArray(cols * rows)
    val pixelMask = changedPixels(before, after, threshold, perCell, cols)
    val changedCells = BitSet(cols * rows)
    var noisy = 0
    for (c in perCell.indices) {
      if (perCell[c] < MIN_PIXELS_PER_CELL) continue
      if (noise != null && noise.get(c)) {
        noisy++
        continue
      }
      changedCells.set(c)
    }
    val sized = regions(changedCells, cols, rows, w, h)
    // Lone changed cells next to a real change are almost always animation the before-shots did not catch
    // (a twinkling background); a change that is nothing but lone cells is kept, since it may be a tiny icon.
    val specks = if (sized.any { it.second > 1 }) sized.filter { it.second == 1 } else emptyList()
    val regions = (sized - specks.toSet()).map { it.first }
    for ((box, _) in specks) {
      changedCells.clear((box.top / CELL) * cols + box.left / CELL)
    }
    val mask = BitSet()
    var count = 0
    var i = pixelMask.nextSetBit(0)
    while (i >= 0) {
      val cell = (i / w / CELL) * cols + (i % w) / CELL
      if (changedCells.get(cell)) {
        mask.set(i)
        count++
      }
      i = pixelMask.nextSetBit(i + 1)
    }
    return DiffResult(count, w * h, regions, mask, noisy + specks.size, sizeMismatch = false)
  }

  /**
   * Cells that changed between two shots of the same, untouched screen, grown by one cell: what moves on its
   * own (an animation, a blinking caret, a ticking clock). Subtracted from a before/after diff so motion that
   * has nothing to do with the edit is not reported as the edit.
   */
  fun noiseCells(first: Img, second: Img, threshold: Int = 24): BitSet? {
    if (first.width != second.width || first.height != second.height) return null
    val cols = (first.width + CELL - 1) / CELL
    val rows = (first.height + CELL - 1) / CELL
    val perCell = IntArray(cols * rows)
    changedPixels(first, second, threshold, perCell, cols)
    val grown = BitSet(cols * rows)
    for (c in perCell.indices) {
      if (perCell[c] < 2) continue
      val cx = c % cols
      val cy = c / cols
      for (dy in -1..1) for (dx in -1..1) {
        val nx = cx + dx
        val ny = cy + dy
        if (nx in 0 until cols && ny in 0 until rows) grown.set(ny * cols + nx)
      }
    }
    return grown
  }

  private fun changedPixels(a: Img, b: Img, threshold: Int, perCell: IntArray, cols: Int): BitSet {
    val w = a.width
    val mask = BitSet()
    val pa = a.argb
    val pb = b.argb
    for (y in 0 until a.height) {
      val row = y * w
      val cellRow = (y / CELL) * cols
      for (x in 0 until w) {
        val i = row + x
        val p = pa[i]
        val q = pb[i]
        if (p == q) continue
        val dr = kotlin.math.abs(((p shr 16) and 0xFF) - ((q shr 16) and 0xFF))
        val dg = kotlin.math.abs(((p shr 8) and 0xFF) - ((q shr 8) and 0xFF))
        val db = kotlin.math.abs((p and 0xFF) - (q and 0xFF))
        if (maxOf(dr, dg, db) > threshold) {
          mask.set(i)
          perCell[cellRow + x / CELL]++
        }
      }
    }
    return mask
  }

  /** 8-connected components of [cells], as pixel boxes clipped to the image with their cell counts, largest first. */
  private fun regions(cells: BitSet, cols: Int, rows: Int, w: Int, h: Int): List<Pair<Box, Int>> {
    val seen = BitSet(cols * rows)
    val out = ArrayList<Pair<Box, Int>>()
    var start = cells.nextSetBit(0)
    val stack = ArrayDeque<Int>()
    while (start >= 0) {
      if (!seen.get(start)) {
        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var maxX = -1
        var maxY = -1
        var size = 0
        stack.addLast(start)
        seen.set(start)
        while (stack.isNotEmpty()) {
          val c = stack.removeLast()
          size++
          val cx = c % cols
          val cy = c / cols
          minX = minOf(minX, cx)
          maxX = maxOf(maxX, cx)
          minY = minOf(minY, cy)
          maxY = maxOf(maxY, cy)
          for (dy in -1..1) for (dx in -1..1) {
            val nx = cx + dx
            val ny = cy + dy
            if (nx !in 0 until cols || ny !in 0 until rows) continue
            val n = ny * cols + nx
            if (cells.get(n) && !seen.get(n)) {
              seen.set(n)
              stack.addLast(n)
            }
          }
        }
        val box = Box(minX * CELL, minY * CELL, minOf(w, (maxX + 1) * CELL), minOf(h, (maxY + 1) * CELL))
        out += box to size
      }
      start = cells.nextSetBit(start + 1)
    }
    return out.sortedByDescending { it.second }
  }

  /** Scales [image] down so it is at most [maxWidth] wide; `0` keeps it. */
  fun scaled(image: BufferedImage, maxWidth: Int): BufferedImage {
    if (maxWidth <= 0 || image.width <= maxWidth) return image
    val h = (image.height.toLong() * maxWidth / image.width).toInt().coerceAtLeast(1)
    return resize(image, maxWidth, h)
  }

  private fun resize(image: BufferedImage, w: Int, h: Int): BufferedImage {
    val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
    val g = out.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
    g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
    g.drawImage(image, 0, 0, w, h, null)
    g.dispose()
    return out
  }

  /** The after image, dimmed, with changed pixels in red and the changed box outlined. */
  fun overlay(after: Img, diff: DiffResult): BufferedImage {
    val px = IntArray(after.argb.size)
    for (i in px.indices) {
      val c = after.argb[i]
      px[i] = if (diff.mask.get(i)) {
        0xFFFF2D2D.toInt()
      } else {
        val r = ((c shr 16) and 0xFF) / 3 + 150
        val g = ((c shr 8) and 0xFF) / 3 + 150
        val b = (c and 0xFF) / 3 + 150
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
      }
    }
    val image = Img(after.width, after.height, px).toBufferedImage()
    diff.box?.let { box ->
      val g = image.createGraphics()
      g.color = Color(0xFF2D2D)
      g.stroke = BasicStroke(maxOf(3f, after.width / 240f))
      g.drawRect(box.left, box.top, box.width, box.height)
      g.dispose()
    }
    return image
  }

  /** Before, after and the overlay side by side, each panel at most [panelWidth] wide. */
  fun composite(before: Img, after: Img, diff: DiffResult, panelWidth: Int): BufferedImage {
    val panels = listOf(before.toBufferedImage(), after.toBufferedImage(), overlay(after, diff))
      .map { scaled(it, panelWidth) }
    val gap = 12
    val w = panels.sumOf { it.width } + gap * (panels.size - 1)
    val h = panels.maxOf { it.height }
    val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
    val g = out.createGraphics()
    g.color = Color(0x202124)
    g.fillRect(0, 0, w, h)
    var x = 0
    for (p in panels) {
      g.drawImage(p, x, 0, null)
      x += p.width + gap
    }
    g.dispose()
    return out
  }

  /**
   * The changed region, before and after, side by side and enlarged. A one-word text edit is a few
   * hundred pixels on a full screenshot; this is the crop that makes it legible.
   */
  fun zoom(before: Img, after: Img, box: Box, maxWidth: Int = 1200, maxHeight: Int = 700): BufferedImage {
    val pad = maxOf(48, before.width / 16)
    val left = (box.left - pad).coerceAtLeast(0)
    val top = (box.top - pad).coerceAtLeast(0)
    val right = (box.right + pad).coerceAtMost(before.width)
    val bottom = (box.bottom + pad).coerceAtMost(before.height)
    val cw = right - left
    val ch = bottom - top
    val crops = listOf(before, after).map { it.toBufferedImage().getSubimage(left, top, cw, ch) }
    val gap = 12
    val scale = minOf(3.0, (maxWidth - gap).toDouble() / (cw * 2), maxHeight.toDouble() / ch).coerceAtLeast(0.05)
    val sw = (cw * scale).toInt().coerceAtLeast(1)
    val sh = (ch * scale).toInt().coerceAtLeast(1)
    val out = BufferedImage(sw * 2 + gap, sh, BufferedImage.TYPE_INT_RGB)
    val g = out.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
    g.color = Color(0x202124)
    g.fillRect(0, 0, out.width, out.height)
    g.drawImage(crops[0], 0, 0, sw, sh, null)
    g.drawImage(crops[1], sw + gap, 0, sw, sh, null)
    g.dispose()
    return out
  }

  fun writePng(image: BufferedImage, file: File) {
    file.parentFile?.mkdirs()
    ImageIO.write(image, "png", file)
  }
}
