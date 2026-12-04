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
package com.skydoves.compose.hotswan.timeline

import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

object DiffCapture {

  fun captureDiffs(changedFiles: List<String>, basePath: String): Map<String, String> {
    val diffs = mutableMapOf<String, String>()
    for (file in changedFiles) {
      diffs[file] = captureSingleDiff(file, basePath)
    }
    return diffs
  }

  private fun captureSingleDiff(filePath: String, basePath: String): String {
    return try {
      val process = ProcessBuilder("git", "diff", "HEAD", "--", filePath)
        .directory(File(basePath))
        .redirectErrorStream(true)
        .start()
      val output = process.inputStream.bufferedReader().readText()
      val completed = process.waitFor(5, TimeUnit.SECONDS)
      if (!completed) {
        process.destroyForcibly()
        "(diff timed out)"
      } else if (output.isBlank()) {
        "(no diff available)"
      } else {
        output
      }
    } catch (_: Exception) {
      "(diff unavailable)"
    }
  }

  // ── Image diff ─────────────────────────────────────────────────────────
  // Per-channel absolute difference, threshold-gated. Used by the Snapshot
  // tab's image-diff sub-panel to highlight regions that changed between the
  // pre-reload and post-reload device screenshots.

  /** Sum-of-abs-channel threshold (8 per channel × 3 channels). */
  const val DIFF_THRESHOLD = 24

  /**
   * Compute a delta visualization image where pixels that changed beyond
   * [DIFF_THRESHOLD] are highlighted (green = brighter in after, red = darker
   * in after) on a desaturated, dimmed copy of the after image. Unchanged
   * pixels pass through as the desaturated after for context.
   *
   * Returns null if dimensions don't match (skip diff when device rotated /
   * resolution changed mid-reload).
   */
  fun computeImageDelta(before: BufferedImage, after: BufferedImage): BufferedImage? {
    if (before.width != after.width || before.height != after.height) return null
    val w = after.width
    val h = after.height
    val out = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)

    val beforePixels = IntArray(w * h)
    val afterPixels = IntArray(w * h)
    before.getRGB(0, 0, w, h, beforePixels, 0, w)
    after.getRGB(0, 0, w, h, afterPixels, 0, w)
    val outPixels = IntArray(w * h)

    for (i in 0 until w * h) {
      val b = beforePixels[i]
      val a = afterPixels[i]
      val br = (b shr 16) and 0xFF
      val bg = (b shr 8) and 0xFF
      val bb = b and 0xFF
      val ar = (a shr 16) and 0xFF
      val ag = (a shr 8) and 0xFF
      val ab = a and 0xFF

      val delta = abs(ar - br) + abs(ag - bg) + abs(ab - bb)

      if (delta > DIFF_THRESHOLD) {
        // Determine direction: did after get brighter (additive) or darker (removed)?
        val afterLum = ar + ag + ab
        val beforeLum = br + bg + bb
        outPixels[i] = if (afterLum >= beforeLum) {
          // Brighter / new content: green tint
          (0xFF shl 24) or (0x33 shl 16) or (0xCC shl 8) or 0x33
        } else {
          // Darker / removed content: red tint
          (0xFF shl 24) or (0xCC shl 16) or (0x33 shl 8) or 0x33
        }
      } else {
        // Unchanged: desaturated, dimmed after-pixel for context
        val gray = (ar * 0.299 + ag * 0.587 + ab * 0.114).toInt()
        val dimmed = (gray * 0.55).toInt().coerceIn(0, 255)
        outPixels[i] = (0xFF shl 24) or (dimmed shl 16) or (dimmed shl 8) or dimmed
      }
    }
    out.setRGB(0, 0, w, h, outPixels, 0, w)
    return out
  }

  /** Cheap stats helper for tooltip / status line. */
  fun computeImageDeltaStats(before: BufferedImage, after: BufferedImage): DeltaStats? {
    if (before.width != after.width || before.height != after.height) return null
    val w = min(before.width, after.width)
    val h = min(before.height, after.height)
    val beforePixels = IntArray(w * h)
    val afterPixels = IntArray(w * h)
    before.getRGB(0, 0, w, h, beforePixels, 0, w)
    after.getRGB(0, 0, w, h, afterPixels, 0, w)
    var changed = 0
    var maxDelta = 0
    for (i in 0 until w * h) {
      val b = beforePixels[i]
      val a = afterPixels[i]
      val d = abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) +
        abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) +
        abs((a and 0xFF) - (b and 0xFF))
      if (d > DIFF_THRESHOLD) changed++
      if (d > maxDelta) maxDelta = d
    }
    val total = w * h
    return DeltaStats(
      changedPixels = changed,
      totalPixels = total,
      maxChannelDelta = maxDelta,
      changedPercent = if (total == 0) 0.0 else (changed * 100.0 / total),
    )
  }

  data class DeltaStats(
    val changedPixels: Int,
    val totalPixels: Int,
    val maxChannelDelta: Int,
    val changedPercent: Double,
  ) {
    @Suppress("unused") fun summary(): String =
      "%.2f%% (%d/%d px, max Δ=%d)".format(changedPercent, changedPixels, totalPixels, max(0, maxChannelDelta))
  }
}
