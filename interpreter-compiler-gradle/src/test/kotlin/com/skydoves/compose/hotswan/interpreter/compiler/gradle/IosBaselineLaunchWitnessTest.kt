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

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * **The baseline shard is trusted only within the launch its promote delivered into.** A cold launch purges
 * every delivery, so a FULL-promoted shard is witnessed by the container marker's mtime at promote time, and a
 * seeded one (`-`, the installed build) by nothing a relaunch can move. The task-level half is
 * `IosResolvedGraphModuleSetTest.aRelaunchDropsTheShardAFullPromotedInTheLaunchBefore`; the scenario half is
 * `TriggerTruthTest`'s `relaunch-after-full`.
 */
class IosBaselineLaunchWitnessTest {

  private val digest = "d1"
  private var prior: String? = null

  /** What the witness decides is tested with it explicitly on (it is also the default; see `baselineLaunchWitnessed`). */
  @Before fun witnessOn() {
    prior = System.getProperty(WITNESS)
    System.setProperty(WITNESS, "true")
  }

  @After fun restore() {
    if (prior == null) System.clearProperty(WITNESS) else System.setProperty(WITNESS, prior)
  }

  @Test
  fun `the witness is ON unless turned off, and OFF trusts a relaunch`() {
    System.clearProperty(WITNESS)
    val relaunched = mergeLaunchRecord(null, "SIM-A", digest, 1_000L)
    assertFalse("the default drops a shard from another launch", baselineLaunchWitnessed(relaunched, "SIM-A", digest, 2_000L))
    System.setProperty(WITNESS, "false")
    assertTrue("the OFF arm trusts a shard from another launch", baselineLaunchWitnessed(relaunched, "SIM-A", digest, 2_000L))
  }

  @Test
  fun `the record names the launch per simulator, and a seed records none`() {
    val a = mergeLaunchRecord(null, "SIM-A", digest, launchStamp = 1_000L)
    assertEquals("SIM-A\td1\t1000\n", a)
    assertEquals("a seed delivers nothing", "SIM-A\td1\t-\n", mergeLaunchRecord(null, "SIM-A", digest, launchStamp = null))
    assertEquals("no container marker is recorded as 0", "SIM-A\td1\t0\n", mergeLaunchRecord(null, "SIM-A", digest, 0L))
    val both = mergeLaunchRecord(a, "SIM-B", "d2", launchStamp = 7_000L)
    assertEquals("a sibling's record is kept verbatim, sorted", "SIM-A\td1\t1000\nSIM-B\td2\t7000\n", both)
    assertEquals(
      "a re-promote replaces only its own simulator's record",
      "SIM-A\td3\t2000\nSIM-B\td2\t7000\n",
      mergeLaunchRecord(both, "SIM-A", "d3", launchStamp = 2_000L),
    )
  }

  @Test
  fun `a FULL-promoted shard is witnessed exactly within its launch`() {
    val record = mergeLaunchRecord(null, "SIM-A", digest, launchStamp = 1_000L)
    assertTrue("same launch", baselineLaunchWitnessed(record, "SIM-A", digest, currentLaunchStamp = 1_000L))
    assertFalse("relaunched", baselineLaunchWitnessed(record, "SIM-A", digest, currentLaunchStamp = 2_000L))
    assertFalse("the marker is gone (the app is down or mid-launch)", baselineLaunchWitnessed(record, "SIM-A", digest, 0L))
  }

  @Test
  fun `a seed is witnessed in every launch, and no container marker at either end abstains`() {
    assertTrue(baselineLaunchWitnessed(mergeLaunchRecord(null, "SIM-A", digest, null), "SIM-A", digest, 5_000L))
    val containerless = mergeLaunchRecord(null, "SIM-A", digest, launchStamp = 0L)
    assertTrue("no marker when promoted, none now: nothing to compare", baselineLaunchWitnessed(containerless, "SIM-A", digest, 0L))
    assertFalse("a container appeared since: another launch", baselineLaunchWitnessed(containerless, "SIM-A", digest, 5_000L))
  }

  @Test
  fun `no record, or a record for other content, is not a witness`() {
    assertFalse("no sidecar: a promote that recorded no launch", baselineLaunchWitnessed(null, "SIM-A", digest, 1_000L))
    val sibling = mergeLaunchRecord(null, "SIM-B", digest, 1_000L)
    assertFalse("no record for THIS simulator", baselineLaunchWitnessed(sibling, "SIM-A", digest, 1_000L))
    val stale = mergeLaunchRecord(null, "SIM-A", "d0", 1_000L)
    assertFalse("a record for different shard content", baselineLaunchWitnessed(stale, "SIM-A", digest, 1_000L))
    assertFalse("a malformed record", baselineLaunchWitnessed("SIM-A\tno-launch-field\n", "SIM-A", "no-launch-field", 1_000L))
  }

  @Test
  fun `no simulator keys nothing`() {
    assertTrue(baselineLaunchWitnessed(null, null, digest, 0L))
  }

  @Test
  fun `the gate's trust asks for the witness exactly when a keyed record is its basis`() {
    val record = mergeContainerRecord(null, "SIM-A", "CONTAINER-A", digest)
    val seed = mergeLaunchRecord(null, "SIM-A", digest, null)
    val full = mergeLaunchRecord(null, "SIM-A", digest, 1_000L)
    fun trusted(sidecar: String?, launch: String?, now: Long = 1_000L) =
      baselineTrustedForRunningApp(sidecar, launch, "SIM-A", "CONTAINER-A", digest, now)
    assertTrue("a seeded shard", trusted(record, seed, now = 9_000L))
    assertTrue("a FULL-promoted shard in its own launch", trusted(record, full))
    assertFalse("the same shard after a relaunch", trusted(record, full, now = 2_000L))
    assertFalse("a keyed record with no launch record is an older promote: one full leg heals it", trusted(record, null))
    assertTrue("no sidecar at all: the legacy shape keeps the trust it had", trusted(null, null))
    assertTrue("a legacy bare line names no promote either", trusted("CONTAINER-A\n", null))
    assertFalse(
      "the container half still decides first: a record for another install is dropped whatever the launch",
      baselineTrustedForRunningApp(mergeContainerRecord(null, "SIM-A", "CONTAINER-OLD", digest), seed, "SIM-A", "CONTAINER-A", digest, 1_000L),
    )
  }

  @Test
  fun `a relaunch is named once, and only when a launch is what failed`() {
    val full = mergeLaunchRecord(null, "SIM-A", digest, 1_000L)
    assertTrue(launchedSinceRecord(full, "SIM-A", digest))
    assertFalse("a seed has no launch to lose", launchedSinceRecord(mergeLaunchRecord(null, "SIM-A", digest, null), "SIM-A", digest))
    assertFalse("no record: an older promote heals silently", launchedSinceRecord(null, "SIM-A", digest))
    assertFalse("other content is not a relaunch", launchedSinceRecord(full, "SIM-A", "d9"))
    assertNull(iosBaselineRelaunchNote(emptyList()))
    val note = requireNotNull(iosBaselineRelaunchNote(sortedSetOf("shared", "ui-components")))
    assertTrue(note, "relaunched" in note && "shared, ui-components" in note && "full leg" in note)
  }

  /** The launch-record claim reads the same record whatever the witness switch says, so it is tested at the default. */
  @Test
  fun `a launch record proves the running app only as a seed or within its own launch`() {
    System.clearProperty(WITNESS)
    val seed = mergeLaunchRecord(null, "SIM-A", digest, null)
    val full = mergeLaunchRecord(null, "SIM-A", digest, 1_000L)
    assertTrue("a seed: every launch starts from the installed build", launchRecordProves(seed, "SIM-A", digest, 9_000L))
    assertTrue("a FULL, same launch", launchRecordProves(full, "SIM-A", digest, 1_000L))
    assertFalse("a FULL, relaunched", launchRecordProves(full, "SIM-A", digest, 2_000L))
    assertFalse("no record", launchRecordProves(null, "SIM-A", digest, 1_000L))
    assertFalse("another simulator's record", launchRecordProves(full, "SIM-B", digest, 1_000L))
    assertFalse("a record for other content", launchRecordProves(full, "SIM-A", "d9", 1_000L))
  }

  @Test
  fun `a zero-update's note says whether it is proven, and never that updates were installed`() {
    val proven = iosZeroUpdateNote(proven = true)
    val unproven = iosZeroUpdateNote(proven = false)
    assertTrue(proven, "already shows this source" in proven)
    assertTrue(unproven, "not proven" in unproven && "not applied" in unproven)
    for (note in listOf(proven, unproven)) assertFalse(note, "were installed" in note)
  }

  private companion object {
    const val WITNESS = "hotswan.test.iosBaselineLaunchWitness"
  }
}
