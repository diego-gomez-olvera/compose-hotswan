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
package com.skydoves.compose.hotswan

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A seed the reload task will refuse must not buy a phase 1.
 *
 * When the manifest a snapshot would copy is newer than the app image the simulator is running, the
 * reload task refuses the snapshot, correctly. Offering it in the pre-gate would keep phase 1 and pay
 * for a full fast-leg compile only to discover the refusal afterwards instead of before.
 *
 * The third answer is the safety property. `null` means nothing readable could prove anything, and in
 * that case the gate must not guess a user out of their fast path. Only a proven `false` skips.
 */
class IosSeedAdmissibilityTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  private fun gen(): File = tmp.newFolder()

  private fun manifest(dir: File, mtime: Long) =
    File(dir, MANIFEST_FILE_NAME).apply { writeText("{}"); setLastModified(mtime) }

  private fun snapshot(dir: File, written: Long, source: Long?) {
    File(dir, PREBUILD_MANIFEST_FILE_NAME).apply { writeText("{}"); setLastModified(written) }
    if (source != null) File(dir, PREBUILD_STAMP_FILE_NAME).writeText(source.toString())
  }

  @Test
  fun `a live manifest older than the install is admissible with no snapshot needed`() {
    val d = gen(); manifest(d, 1_000_000L)
    assertEquals(true, iosSeedSnapshotAdmissible(d, 2_000_000L))
  }

  @Test
  fun `a manifest newer than the install, with no snapshot, is PROVABLY refused`() {
    // This must be a proven `false`, not unknown: seedOffered goes on to write a snapshot from this
    // same too-new manifest, which the reload task then refuses.
    val d = gen(); manifest(d, 9_000_000L)
    assertEquals(false, iosSeedSnapshotAdmissible(d, 2_000_000L))
  }

  @Test
  fun `a MISSING live manifest with no snapshot is unknown - absent evidence proves nothing`() {
    assertNull(iosSeedSnapshotAdmissible(gen(), 2_000_000L))
  }

  @Test
  fun `a snapshot whose SOURCE postdates the install is provably refused`() {
    val d = gen(); manifest(d, 9_000_000L); snapshot(d, written = 3_000_000L, source = 5_000_000L)
    assertEquals(false, iosSeedSnapshotAdmissible(d, 2_000_000L))
  }

  @Test
  fun `a snapshot taken BEFORE the install is provably refused - the app was reinstalled since`() {
    val d = gen(); manifest(d, 9_000_000L); snapshot(d, written = 1_500_000L, source = 1_000_000L)
    assertEquals(false, iosSeedSnapshotAdmissible(d, 2_000_000L))
  }

  @Test
  fun `a snapshot inside both bounds is admissible`() {
    val d = gen(); manifest(d, 9_000_000L); snapshot(d, written = 3_000_000L, source = 1_000_000L)
    assertEquals(true, iosSeedSnapshotAdmissible(d, 2_000_000L))
  }

  @Test
  fun `no install stamp means UNKNOWN, never refused - an unproven guess costs a fast path`() {
    val d = gen(); manifest(d, 9_000_000L); snapshot(d, written = 3_000_000L, source = 5_000_000L)
    assertNull("without a clock nothing is provable", iosSeedSnapshotAdmissible(d, null))
    assertNull("zero is not a clock reading", iosSeedSnapshotAdmissible(d, 0L))
  }

  @Test
  fun `a snapshot with no stamp file is unknown, not refused`() {
    val d = gen(); manifest(d, 9_000_000L); snapshot(d, written = 3_000_000L, source = null)
    assertNull(iosSeedSnapshotAdmissible(d, 2_000_000L))
  }
}
