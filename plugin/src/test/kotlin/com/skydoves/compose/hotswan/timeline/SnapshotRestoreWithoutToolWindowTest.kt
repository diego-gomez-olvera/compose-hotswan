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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A session that never opens the tool window must still see the snapshots that are on disk.
 *
 * An agent driving the HTTP bridge opens no tool window. If only `ScreenshotTimelinePanel`'s `init`
 * called `loadFromDisk`, `/api/snapshots` would answer `[]` with metadata sitting on disk, and `nextId`
 * would restart at 1 so new snapshots collide with ids already written.
 *
 * One trap, which section 2 below is about: [SnapshotManager.loadFromDisk] opens with
 * `snapshots.clear()`, so a read path may only restore while memory is empty. Restoring over a live
 * session would delete what this run recorded.
 */
class SnapshotRestoreWithoutToolWindowTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun settingsOver(dir: File) = HotSwanSettings().apply { timelineScreenshotDir = dir.absolutePath }

  private fun png(size: Int = 256) =
    byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(size)

  /** Write `count` snapshots through a first manager, exactly as a tool-window session would. */
  private fun seed(settings: HotSwanSettings, count: Int): List<Int> {
    val writer = SnapshotManager(settings)
    return (1..count).map { i ->
      writer.addSnapshot(png(), listOf("Screen$i.kt"), emptyMap(), i, 0L)!!.id
    }
  }

  // ── 1. restoring without the tool window ──

  @Test
  fun `getSnapshots restores from disk without anyone opening the tool window`() {
    val dir = tmp.newFolder()
    val settings = settingsOver(dir)
    val seeded = seed(settings, 3)

    // A fresh manager is what a session that never built the panel holds.
    val restored = SnapshotManager(settings).getSnapshots()

    assertEquals("the bridge answered [] while $seeded were on disk", 3, restored.size)
    assertEquals(seeded, restored.map { it.id })
  }

  @Test
  fun `a snapshot added after the restore does not reuse an id already on disk`() {
    val dir = tmp.newFolder()
    val settings = settingsOver(dir)
    val seeded = seed(settings, 2)

    val fresh = SnapshotManager(settings)
    fresh.getSnapshots()
    val added = fresh.addSnapshot(png(), listOf("New.kt"), emptyMap(), 1, 0L)!!

    assertTrue("id ${added.id} collides with $seeded", added.id !in seeded)
    assertEquals(3, fresh.getSnapshots().size)
  }

  @Test
  fun `the decision history is restored on the same terms`() {
    val dir = tmp.newFolder()
    val settings = settingsOver(dir)
    val ids = seed(settings, 2)
    SnapshotManager(settings).also { it.getSnapshots() }.selectVariant(ids[0], "picked the first")

    assertEquals(1, SnapshotManager(settings).getDecisionHistory().size)
  }

  // ── 2. it must not re-read once memory is authoritative ──

  @Test
  fun `a live session's own snapshot is never discarded by a later read`() {
    val dir = tmp.newFolder()
    val settings = settingsOver(dir)
    seed(settings, 1)

    val live = SnapshotManager(settings)
    live.getSnapshots()                                   // restores the seeded one
    val mine = live.addSnapshot(png(), listOf("Live.kt"), emptyMap(), 9, 0L)!!

    // `loadFromDisk` opens with `snapshots.clear()`. If a read path delegated to it blindly, this
    // second read would wipe the entry just recorded.
    val after = live.getSnapshots()
    assertTrue("the live snapshot was dropped by a read", after.any { it.id == mine.id })
    assertEquals(2, after.size)
  }

  @Test
  fun `clear is not undone by the next read`() {
    val dir = tmp.newFolder()
    val settings = settingsOver(dir)
    seed(settings, 2)

    val m = SnapshotManager(settings)
    m.getSnapshots()
    m.clear()

    assertEquals("cleared snapshots came back", 0, m.getSnapshots().size)
  }

  // ── 3. the states a directory can legitimately be in ──

  @Test
  fun `an unconfigured directory is not an error and does not give up permanently`() {
    val settings = HotSwanSettings()                      // no directory at all
    val m = SnapshotManager(settings)
    assertEquals(0, m.getSnapshots().size)

    // The user picks a directory later in the same session, which must still be picked up.
    val dir = tmp.newFolder()
    seed(settingsOver(dir), 1)
    settings.timelineScreenshotDir = dir.absolutePath
    assertEquals("a directory chosen mid-session was ignored", 1, m.getSnapshots().size)
  }

  @Test
  fun `an empty directory reads as empty rather than throwing`() {
    assertEquals(0, SnapshotManager(settingsOver(tmp.newFolder())).getSnapshots().size)
  }
}
