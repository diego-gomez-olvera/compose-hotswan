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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [iosBaselineSeedRefusal] must agree with [iosBaselineSeedSource] on every input.
 *
 * The two are separate functions on purpose: the admission's own suite is a frozen oracle, and widening
 * its return type to carry a reason would have rewritten the oracle alongside the thing it tests. The
 * cost of that choice is the risk of drift, so the property `source == null  <=>  refusal != null` is
 * asserted over every shape the admission distinguishes.
 *
 * Why it matters: when the seed does not fire, the session's first structural save reads every
 * declaration as `added`, and the fast leg's time is spent and thrown away before the full leg starts.
 * The refusal message says which condition refused; this test keeps the message true.
 */
class IosBaselineSeedRefusalTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  private fun manifestIn(dir: File, mtime: Long): File =
    File(dir, "op-stream-manifest.json").apply {
      writeText("{}")
      setLastModified(mtime)
    }

  private fun snapshot(manifest: File, written: Long, source: Long?) {
    File(manifest.parentFile, manifest.name + PREBUILD_MANIFEST_SUFFIX)
      .apply {
        writeText("{}")
        setLastModified(written)
      }
    if (source != null) {
      File(manifest.parentFile, manifest.name + PREBUILD_MANIFEST_SUFFIX + PREBUILD_STAMP_SUFFIX)
        .writeText(source.toString())
    }
  }

  /** The whole contract, in one assertion, applied to every case below. */
  private fun assertCoherent(manifest: File, installedAt: Long, expectAdmitted: Boolean) {
    val source = iosBaselineSeedSource(manifest, installedAt)
    val refusal = iosBaselineSeedRefusal(manifest, installedAt)
    assertEquals(
      "the admission itself disagrees with what this case was written to describe",
      expectAdmitted,
      source != null,
    )
    assertEquals(
      "iosBaselineSeedRefusal and iosBaselineSeedSource disagree — one grew a condition the other " +
        "did not. source=$source refusal=$refusal",
      source == null,
      refusal != null,
    )
    if (refusal != null) {
      // A reason nobody can act on is the defect this class exists to prevent, not a fix for it.
      assertTrue("a refusal must say it did not seed: $refusal", refusal.contains("NOT seeded"))
      assertTrue("a refusal must name the clock and the remedy: $refusal", refusal.length > 80)
    }
  }

  /**
   * **The coherence property over the generated state space, not over hand-picked fixtures.**
   * Hand-written cases cover only the branches that exist today; a new branch none of them reaches
   * would leave them all green.
   *
   * So the property is driven over every combination of the inputs the admission distinguishes: the
   * install clock (absent, zero, negative, before, after), the live manifest (absent, older, newer),
   * the snapshot (absent, older, newer), the stamp (absent, unparseable, before, after), the installed-
   * build copy (absent, stamped for this install, stamped for another, unstamped) and the Xcode build's
   * capture (absent, before the install, after it, unstamped). Any future branch is reachable by some
   * cell of that grid unless it keys on something outside these inputs, which is itself worth failing on.
   */
  @Test
  fun `source == null if and only if refusal != null, over the whole generated state space`() {
    val installedAts = listOf(0L, -1L, 2_000_000L)
    val liveMtimes = listOf<Long?>(null, 1_000_000L, 9_000_000L)
    val snapMtimes = listOf<Long?>(null, 1_500_000L, 3_000_000L)
    val stamps = listOf<String?>(null, "not-a-number", "1000000", "5000000")
    val copies = listOf<String?>(null, "this-install", "another-install", "unstamped")
    val xcodeCaptures = listOf<String?>(null, "before-install", "after-install", "unstamped")
    var cells = 0
    var admitted = 0
    for (installedAt in installedAts) {
      for (live in liveMtimes) {
        for (snap in snapMtimes) {
          for (stamp in stamps) {
            for (copy in copies) for (xcode in xcodeCaptures) {
              val dir = tmp.newFolder()
              val manifest = File(dir, "op-stream-manifest.json")
              if (live != null) {
                manifest.apply {
                  writeText("{}")
                  setLastModified(live)
                }
              }
              if (snap != null) {
                File(dir, manifest.name + PREBUILD_MANIFEST_SUFFIX)
                  .apply {
                    writeText("{}")
                    setLastModified(snap)
                  }
              }
              if (stamp != null) {
                File(dir, manifest.name + PREBUILD_MANIFEST_SUFFIX + PREBUILD_STAMP_SUFFIX).writeText(stamp)
              }
              if (copy != null) {
                File(dir, manifest.name + INSTALLED_BUILD_SUFFIX).writeText("{}")
                val copyStamp = when (copy) {
                  "this-install" -> installedAt.toString()
                  "another-install" -> (installedAt + 7).toString()
                  else -> null
                }
                copyStamp?.let {
                  File(dir, manifest.name + INSTALLED_BUILD_SUFFIX + PREBUILD_STAMP_SUFFIX).writeText(it)
                }
              }
              if (xcode != null) {
                File(dir, manifest.name + XCODE_BUILD_SUFFIX).writeText("{}")
                val captured = when (xcode) {
                  "before-install" -> (installedAt - 5).toString()
                  "after-install" -> (installedAt + 5).toString()
                  else -> null
                }
                captured?.let { File(dir, manifest.name + XCODE_BUILD_SUFFIX + PREBUILD_STAMP_SUFFIX).writeText(it) }
              }
              val source = iosBaselineSeedSource(manifest, installedAt)
              val refusal = iosBaselineSeedRefusal(manifest, installedAt)
              assertEquals(
                "disagreement at installedAt=$installedAt live=$live snap=$snap stamp=$stamp copy=$copy xcode=$xcode — " +
                  "one of the two grew a condition the other did not. source=$source refusal=$refusal",
                source == null,
                refusal != null,
              )
              cells++
              if (source != null) admitted++
            }
          }
        }
      }
    }
    // Coverage of the checker itself: a grid that admitted nothing would satisfy the property vacuously
    // by refusing everywhere, and a grid that admitted everything would never exercise a refusal.
    // 3 install clocks x 3 live mtimes x 3 snapshot mtimes x 4 stamps x 4 installed-build copies x 4 Xcode captures.
    // Pinned so shrinking any axis is a visible change rather than a quietly smaller grid.
    assertEquals("the grid must be the size it was written to be", 3 * 3 * 3 * 4 * 4 * 4, cells)
    assertTrue("the grid must contain ADMITTED cells, or the property is vacuous", admitted > 0)
    assertTrue("…and REFUSED cells", admitted < cells)
  }

  private fun installedCopy(manifest: File, stamp: Long?) {
    File(manifest.parentFile, manifest.name + INSTALLED_BUILD_SUFFIX).writeText("{}")
    stamp?.let { File(manifest.parentFile, manifest.name + INSTALLED_BUILD_SUFFIX + PREBUILD_STAMP_SUFFIX).writeText(it.toString()) }
  }

  @Test
  fun `the copy an earlier seed kept for THIS install is admitted once the live manifest and snapshot are not`() {
    val manifest = manifestIn(tmp.newFolder(), mtime = 9_000_000L) // rewritten by a compile after the install
    installedCopy(manifest, stamp = 2_000_000L)
    assertCoherent(manifest, installedAt = 2_000_000L, expectAdmitted = true)
    assertEquals(
      File(manifest.parentFile, manifest.name + INSTALLED_BUILD_SUFFIX),
      iosBaselineSeedSource(manifest, 2_000_000L),
    )
  }

  @Test
  fun `a copy kept for another install, or without its stamp, is refused`() {
    val other = manifestIn(tmp.newFolder(), mtime = 9_000_000L)
    installedCopy(other, stamp = 1_999_999L)
    assertCoherent(other, installedAt = 2_000_000L, expectAdmitted = false)
    val unstamped = manifestIn(tmp.newFolder(), mtime = 9_000_000L)
    installedCopy(unstamped, stamp = null)
    assertCoherent(unstamped, installedAt = 2_000_000L, expectAdmitted = false)
  }

  @Test
  fun `with the installed-build copy switched off the same state refuses`() {
    val manifest = manifestIn(tmp.newFolder(), mtime = 9_000_000L)
    installedCopy(manifest, stamp = 2_000_000L)
    val prior = System.getProperty("hotswan.test.iosInstalledBuildCopy")
    try {
      System.setProperty("hotswan.test.iosInstalledBuildCopy", "false")
      assertCoherent(manifest, installedAt = 2_000_000L, expectAdmitted = false)
    } finally {
      if (prior == null) {
        System.clearProperty("hotswan.test.iosInstalledBuildCopy")
      } else {
        System.setProperty("hotswan.test.iosInstalledBuildCopy", prior)
      }
    }
  }

  @Test
  fun `a manifest older than the install is admitted and has no refusal`() {
    val m = manifestIn(tmp.newFolder(), mtime = 1_000_000L)
    assertCoherent(m, installedAt = 2_000_000L, expectAdmitted = true)
  }

  @Test
  fun `a zero install stamp refuses, and says the stamp could not be read`() {
    val m = manifestIn(tmp.newFolder(), mtime = 1_000_000L)
    assertCoherent(m, installedAt = 0L, expectAdmitted = false)
    assertTrue(iosBaselineSeedRefusal(m, 0L)!!.contains("installed"))
  }

  @Test
  fun `a manifest newer than the install, with no snapshot, refuses`() {
    val m = manifestIn(tmp.newFolder(), mtime = 9_000_000L)
    assertCoherent(m, installedAt = 2_000_000L, expectAdmitted = false)
  }

  @Test
  fun `a snapshot with no stamp file refuses rather than being trusted`() {
    val m = manifestIn(tmp.newFolder(), mtime = 9_000_000L)
    snapshot(m, written = 3_000_000L, source = null)
    assertCoherent(m, installedAt = 2_000_000L, expectAdmitted = false)
  }

  @Test
  fun `a snapshot compiled AFTER the install refuses and names both clocks`() {
    val m = manifestIn(tmp.newFolder(), mtime = 9_000_000L)
    snapshot(m, written = 3_000_000L, source = 5_000_000L)
    assertCoherent(m, installedAt = 2_000_000L, expectAdmitted = false)
    val r = iosBaselineSeedRefusal(m, 2_000_000L)
    assertNotNull("a refused snapshot must produce a reason", r)
    assertTrue("both clocks must appear: $r", r!!.contains("5000000") && r.contains("2000000"))
  }

  @Test
  fun `a snapshot taken BEFORE the install refuses, because the app was reinstalled since`() {
    val m = manifestIn(tmp.newFolder(), mtime = 9_000_000L)
    snapshot(m, written = 1_500_000L, source = 1_000_000L)
    assertCoherent(m, installedAt = 2_000_000L, expectAdmitted = false)
  }

  @Test
  fun `a snapshot inside both bounds is admitted and has no refusal`() {
    val m = manifestIn(tmp.newFolder(), mtime = 9_000_000L)
    snapshot(m, written = 3_000_000L, source = 1_000_000L)
    assertCoherent(m, installedAt = 2_000_000L, expectAdmitted = true)
    assertNull(iosBaselineSeedRefusal(m, 2_000_000L))
  }

  @Test
  fun `an absent manifest with no snapshot refuses`() {
    assertCoherent(File(tmp.newFolder(), "op-stream-manifest.json"), 2_000_000L, expectAdmitted = false)
  }
}
