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

import java.awt.image.BufferedImage
import javax.imageio.ImageIO

/**
 * Reduces a device screenshot to a coarse colour signature so Palette can answer whether a variant
 * changed the screen.
 *
 * Palette drives the source-rewrite and hot-reload pipeline (theme colours are file-scope properties that
 * the literal fast path cannot patch), and that pipeline reports on a file, while Palette's claim is about
 * the screen. Two variants whose screenshots are indistinguishable are not two variants, whatever the
 * pipeline reported.
 *
 * PNG bytes are never equal twice on a live device (clock digits, battery icon, cursor blink), so byte
 * equality would call every variant changed. The signature is the mean R/G/B of each cell of a
 * [GRID]×[GRID] grid, sampled on a fixed [SAMPLES_PER_AXIS]×[SAMPLES_PER_AXIS] lattice per cell, so cost is
 * independent of resolution. A status-bar clock change moves the mean by < 0.1; a palette swap moves it by
 * tens. [DISTINCT_THRESHOLD] sits an order of magnitude clear of both.
 */
internal object PaletteScreenSignature {

  /** Cells per axis. 8×8 = 64 cells × 3 channels = a 192-element signature. */
  const val GRID: Int = 8

  /** Sample points per axis within each cell. 8×8 = 64 samples/cell, 4096 reads per frame. */
  const val SAMPLES_PER_AXIS: Int = 8

  /**
   * Mean per-channel absolute difference (0..255) at or above which two frames are different screens.
   *
   * One changed clock digit is about 0.03% of a phone screen inside a single cell, contributing < 0.1 even
   * if that cell flips black to white. A palette swap recolouring a third of the frame by 60 units
   * contributes about 20. 3.0 sits far from both rather than being tuned to one device.
   */
  const val DISTINCT_THRESHOLD: Double = 3.0

  /** Signature of PNG/JPEG bytes, or null when the bytes are not a decodable image. */
  fun of(imageBytes: ByteArray?): IntArray? {
    if (imageBytes == null || imageBytes.isEmpty()) return null
    val image = runCatching { ImageIO.read(imageBytes.inputStream()) }.getOrNull() ?: return null
    return ofImage(image)
  }

  fun ofImage(image: BufferedImage): IntArray {
    val out = IntArray(GRID * GRID * 3)
    val width = image.width
    val height = image.height
    if (width <= 0 || height <= 0) return out
    for (gy in 0 until GRID) {
      for (gx in 0 until GRID) {
        var r = 0L
        var g = 0L
        var b = 0L
        var n = 0
        for (sy in 0 until SAMPLES_PER_AXIS) {
          for (sx in 0 until SAMPLES_PER_AXIS) {
            val fx = (gx + (sx + 0.5) / SAMPLES_PER_AXIS) / GRID
            val fy = (gy + (sy + 0.5) / SAMPLES_PER_AXIS) / GRID
            val x = (fx * width).toInt().coerceIn(0, width - 1)
            val y = (fy * height).toInt().coerceIn(0, height - 1)
            val rgb = image.getRGB(x, y)
            r += (rgb ushr 16) and 0xFF
            g += (rgb ushr 8) and 0xFF
            b += rgb and 0xFF
            n++
          }
        }
        val i = (gy * GRID + gx) * 3
        out[i] = (r / n).toInt()
        out[i + 1] = (g / n).toInt()
        out[i + 2] = (b / n).toInt()
      }
    }
    return out
  }

  /**
   * Mean per-channel absolute difference between two signatures.
   *
   * Returns [Double.MAX_VALUE] for mismatched or empty signatures: an un-comparable pair must never read as
   * "identical", the verdict Palette refuses to report success over.
   */
  fun distance(a: IntArray?, b: IntArray?): Double {
    if (a == null || b == null) return Double.MAX_VALUE
    if (a.isEmpty() || a.size != b.size) return Double.MAX_VALUE
    var sum = 0L
    for (i in a.indices) sum += kotlin.math.abs(a[i] - b[i]).toLong()
    return sum.toDouble() / a.size
  }

  /** True when the two frames differ by at least [DISTINCT_THRESHOLD]. */
  fun isDistinct(a: IntArray?, b: IntArray?): Boolean = distance(a, b) >= DISTINCT_THRESHOLD
}
