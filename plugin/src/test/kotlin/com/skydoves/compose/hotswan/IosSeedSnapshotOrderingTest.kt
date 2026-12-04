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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The session prewarm must not destroy the seed witness before anyone can read it.
 *
 * The reload task admits a snapshot only when `sourceMillis <= appInstalledAt <= writtenMillis`. The
 * prewarm compiles at session start, which rewrites the manifest, so unless the prewarm snapshots
 * first, the first save can only copy output newer than the installed image, which the first clock
 * refuses every session (and the seed logs neither a success nor a refusal, because it is never
 * offered a candidate it could take).
 */
class IosSeedSnapshotOrderingTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun gen(module: String): File =
    File(tmp.root, "$module/build/generated/hotswan-v2").apply { mkdirs() }

  private fun manifest(dir: File, body: String, mtime: Long) {
    File(dir, "op-stream-manifest.json").apply { writeText(body); setLastModified(mtime) }
  }

  private fun snapshotOf(dir: File) = File(dir, "op-stream-manifest.json.prebuild")
  private fun stampOf(dir: File) = File(dir, "op-stream-manifest.json.prebuild.stamp")

  private val installedAt = 1_000_000L

  @Test fun `the prewarm captures the pre-compile manifest, so the compile cannot erase it`() {
    val dir = gen("app/shared")
    manifest(dir, """{"build":{"token":"FROM-THE-XCODE-BUILD"}}""", installedAt - 5_000)

    // 1. Session start: the prewarm snapshots first.
    assertEquals(1, snapshotIosManifestsBeforePrewarm(tmp.root))
    val stampAfterPrewarmSnapshot = stampOf(dir).readText().trim().toLong()
    assertTrue("the witness must predate the install", stampAfterPrewarmSnapshot <= installedAt)

    // 2. …then the prewarm's compile rewrites the manifest with something newer than the install.
    manifest(dir, """{"build":{"token":"FROM-THE-PREWARM"}}""", installedAt + 60_000)

    // 3. First save: the per-save path must not replace the witness with that.
    assertTrue(writePreBuildManifestSnapshot(dir, replaceExisting = false))
    assertEquals(
      "the pre-compile witness must survive the first save",
      stampAfterPrewarmSnapshot,
      stampOf(dir).readText().trim().toLong(),
    )
    assertTrue(snapshotOf(dir).readText().contains("FROM-THE-XCODE-BUILD"))
  }

  @Test fun `WITHOUT the prewarm snapshot the witness is the prewarm's own output`() {
    val dir = gen("app/shared")
    manifest(dir, """{"build":{"token":"FROM-THE-XCODE-BUILD"}}""", installedAt - 5_000)
    // Without the prewarm snapshot: nothing snapshots at prewarm time, the compile lands, and the first save copies
    // whatever is left. `sourceMillis` is then newer than the install ⇒ the task's first clock refuses.
    manifest(dir, """{"build":{"token":"FROM-THE-PREWARM"}}""", installedAt + 60_000)
    assertTrue(writePreBuildManifestSnapshot(dir, replaceExisting = true))
    val stamp = stampOf(dir).readText().trim().toLong()
    assertTrue("this is exactly what the task refuses", stamp > installedAt)
    assertNotEquals(stamp, installedAt - 5_000)
  }

  @Test fun `every compiled module is snapshotted, not only the one the prewarm compiles`() {
    val a = gen("app/shared")
    val b = gen("app/ui-components")
    manifest(a, "{}", installedAt - 1_000)
    manifest(b, "{}", installedAt - 1_000)
    // A module HotSwan never compiled has no manifest and is not a seedable population member.
    gen("app/no-manifest")
    assertEquals(2, snapshotIosManifestsBeforePrewarm(tmp.root))
    assertTrue(snapshotOf(a).isFile)
    assertTrue(snapshotOf(b).isFile)
  }

  @Test fun `a half-written snapshot is never offered — the stamp is the last write`() {
    val dir = gen("app/shared")
    manifest(dir, "{}", installedAt - 1_000)
    assertTrue(writePreBuildManifestSnapshot(dir))
    // A snapshot with no stamp must not count as "a seed is on offer": the task refuses it, so reporting
    // one would keep a phase 1 that is certain to fail.
    stampOf(dir).delete()
    manifest(dir, """{"newer":true}""", installedAt + 60_000)
    assertTrue(writePreBuildManifestSnapshot(dir, replaceExisting = false))
    assertTrue("a stamp-less snapshot must be replaced, not preserved", stampOf(dir).isFile)
  }

  @Test fun `no manifest at all means no seed on offer`() {
    val dir = gen("app/shared")
    assertEquals(false, writePreBuildManifestSnapshot(dir, replaceExisting = false))
    assertEquals(0, snapshotIosManifestsBeforePrewarm(tmp.root))
  }
}
