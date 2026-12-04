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

import com.skydoves.compose.hotswan.HotSwanSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * **The invariant `/api/snapshots/diff` reads, and the persistence that keeps it true across a
 * restart.**
 *
 * One rule, stated once here and relied on everywhere else: *an empty `beforeScreenshotFile` always
 * has a reason next to it, and a non-empty one never does.* Without it the diff endpoint is back to
 * answering "Snapshot N has no before/after image pair": a dead end for a caller that has no way to
 * find out which of the two clocks failed.
 */
class SnapshotPairMetadataTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun managerOver(dir: File): Pair<SnapshotManager, HotSwanSettings> {
    val settings = HotSwanSettings()
    settings.timelineScreenshotDir = dir.absolutePath
    return SnapshotManager(settings) to settings
  }

  private fun image(size: Int = 512) =
    byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(size)

  @Test fun `a refused before is filed with its reason and no image`() {
    val (manager, _) = managerOver(tmp.newFolder("refused"))
    val entry = manager.addSnapshot(
      screenshotBytes = image(),
      changedFiles = listOf("/src/Screen.kt"),
      diffs = emptyMap(),
      classCount = 1,
      compileTimeMs = 0L,
      beforeScreenshotBytes = null,
      beforeSkipReason = BeforeShotReason.RACE_LOST,
      afterAnchor = AfterAnchor.SETTLED,
    )
    assertNotNull(entry)
    assertEquals("", entry!!.beforeScreenshotFile)
    assertEquals(BeforeShotReason.RACE_LOST, entry.beforeSkipReason)
    assertEquals(AfterAnchor.SETTLED, entry.afterAnchor)
  }

  @Test fun `a paired before CLEARS the reason — the two can never both be set`() {
    // The caller passes the disposition it computed; if bytes arrive anyway, the bytes win and the
    // reason must go. A snapshot carrying both would make the diff endpoint's guard and its
    // explanation disagree about the same row.
    val (manager, _) = managerOver(tmp.newFolder("paired"))
    val entry = manager.addSnapshot(
      screenshotBytes = image(),
      changedFiles = emptyList(),
      diffs = emptyMap(),
      classCount = 0,
      compileTimeMs = 0L,
      beforeScreenshotBytes = image(),
      beforeSkipReason = BeforeShotReason.RACE_LOST,
      afterAnchor = AfterAnchor.NOT_QUIESCENT,
    )
    assertNotNull(entry)
    assertTrue(entry!!.beforeScreenshotFile.isNotEmpty())
    assertEquals(BeforeShotReason.NONE, entry.beforeSkipReason)
    assertTrue(File(entry.beforeScreenshotFile).exists())
  }

  @Test fun `both fields survive a write-read round trip through on-disk metadata`() {
    // The Snapshot tab restores from disk on open, and an agent may ask for a delta long after the
    // reload. A reason that lived only in memory would leave a restored snapshot back at the dead end.
    val dir = tmp.newFolder("restored")
    val (manager, settings) = managerOver(dir)
    manager.addSnapshot(
      screenshotBytes = image(),
      changedFiles = emptyList(),
      diffs = emptyMap(),
      classCount = 0,
      compileTimeMs = 0L,
      beforeSkipReason = BeforeShotReason.SAMPLE_INSTANT_UNKNOWN,
      afterAnchor = AfterAnchor.RELOAD_RETURNED,
    )

    val restored = SnapshotManager(settings).also { it.loadFromDisk() }.getSnapshots()
    assertEquals(1, restored.size)
    assertEquals(BeforeShotReason.SAMPLE_INSTANT_UNKNOWN, restored[0].beforeSkipReason)
    assertEquals(AfterAnchor.RELOAD_RETURNED, restored[0].afterAnchor)
  }

  @Test fun `metadata written before these fields existed restores as UNRECORDED, not as a reason`() {
    // Older `.json` files simply have no such keys. Defaulting to `""` is what lets the diff endpoint
    // say "not measured" instead of putting one of the named diagnoses on a snapshot nobody diagnosed.
    val dir = tmp.newFolder("legacy")
    val json = File(dir, "hotswan_001_120000.json")
    json.writeText(
      """
      {
        "id": 1,
        "timestamp": 1700000000000,
        "screenshotFile": "${File(dir, "hotswan_001_120000.png").absolutePath}",
        "beforeScreenshotFile": "",
        "classCount": 0,
        "compileTimeMs": 0,
        "changedFiles": [],
        "diffs": {
        },
        "fileContents": {
        }
      }
      """.trimIndent(),
    )
    val settings = HotSwanSettings()
    settings.timelineScreenshotDir = dir.absolutePath

    val restored = SnapshotManager(settings).also { it.loadFromDisk() }.getSnapshots()
    assertEquals(1, restored.size)
    assertEquals("", restored[0].beforeSkipReason)
    assertEquals("", restored[0].afterAnchor)
  }

  @Test fun `default construction stays backward compatible for every existing call site`() {
    // `addSnapshot` is called positionally elsewhere in the plugin; the two new parameters are last
    // and defaulted, so a snapshot that is not a reload pair reports honestly empty rather than
    // inheriting some other row's verdict.
    val (manager, _) = managerOver(tmp.newFolder("defaults"))
    val entry = manager.addSnapshot(image(), emptyList(), emptyMap(), 0, 0L)
    assertNotNull(entry)
    assertEquals("", entry!!.beforeSkipReason)
    assertEquals("", entry.afterAnchor)
  }
}
