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

data class SnapshotEntry(
  val id: Int,
  val timestamp: Long,
  val screenshotFile: String,
  val changedFiles: List<String>,
  val diffs: Map<String, String>,
  val classCount: Int,
  val compileTimeMs: Long,
  val fileContents: Map<String, String> = emptyMap(),
  /** Path to the "before" PNG captured just prior to this reload, if any. */
  val beforeScreenshotFile: String = "",
  /**
   * Why [beforeScreenshotFile] is empty: one of [BeforeShotReason], or `""` when the pair is complete.
   * Carried on the entry because a caller reading `/api/snapshots/diff` later needs the reason to decide
   * a next step.
   */
  val beforeSkipReason: String = "",
  /**
   * What timed the "after" screenshot: one of [AfterAnchor], or `""` for a snapshot that is not a reload
   * pair (a bare `/api/screenshot`, or one restored from older metadata). It decides whether
   * `visiblyChanged:false` means "this reload settled and the screen did not move".
   */
  val afterAnchor: String = "",
) {
  /** Cached thumbnail for gallery rendering (not persisted). */
  @Transient var thumbnailCache: BufferedImage? = null

  /** Cached "before" image for the image-diff panel (not persisted, lazy-loaded). */
  @Transient var beforeImageCache: BufferedImage? = null

  /** Cached "after" image for the image-diff panel (not persisted, lazy-loaded). */
  @Transient var afterImageCache: BufferedImage? = null

  /** Cached delta visualization (not persisted, computed on demand). */
  @Transient var deltaImageCache: BufferedImage? = null

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is SnapshotEntry) return false
    return id == other.id
  }

  override fun hashCode(): Int = id
}

interface SnapshotListener {
  fun onSnapshotAdded(entry: SnapshotEntry)
  fun onSnapshotRemoved(entry: SnapshotEntry) {}
  fun onSnapshotsCleared()
  fun onCapturingChanged(capturing: Boolean) {}
}
