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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Trigger-truth scenarios, the Gradle half: scenarios over the real baseline-trust and declaration-gate
 * deciders, judged by TI-2 (APPLIED only if the device runs the source) against a model of the simulator.
 *
 * The scenarios and their expected status live in `testdata/trigger-scenarios.tsv`, shared with the IDE plugin's
 * half. This class runs exactly the rows whose module is [MODULE] and asserts each one's status: a `violates`
 * row whose fix lands starts to hold, turns this test red, and must be flipped in the table in the same change.
 */
class TriggerTruthTest {

  /**
   * What the simulator runs, per declaration: `key -> body`. A cold launch purges every delivered framework and
   * delta (`HotSwanColdLaunch`), so a relaunch without a reinstall returns the app to the installed build.
   */
  private class Device(installed: Map<String, String>) {
    /** The build on the simulator: what every launch starts from. */
    val installed = installed.toMap()
    val running = installed.toMutableMap()

    /** The app's launch (the container marker's mtime): a relaunch moves it, a FULL does not. */
    var launch = 1_000L

    fun fullDelivery(source: Map<String, String>) {
      running.clear()
      running.putAll(source)
    }

    fun relaunch() {
      running.clear()
      running.putAll(installed)
      launch += 1_000L
    }

    fun push(bodies: Map<String, String>) = running.putAll(bodies)
  }

  /** TI-2: every declaration the host has claimed APPLIED must match the source on the device. */
  private fun ti2Violations(device: Device, source: Map<String, String>, claimed: Set<String>): List<String> =
    claimed.filter { device.running[it] != source[it] }
      .map { "$it: device runs ${device.running[it]}, source is ${source[it]}, the host claimed it applied" }

  private fun decls(source: Map<String, String>) =
    source.map { (key, body) -> ReloadableDecl(key, "fp:$body", covered = true, sigFp = "sig:$key") }

  /**
   * One FULL (X edited) promotes the baseline; then, optionally, the app is relaunched without a reinstall;
   * then a covered body edit to Y goes through the real trust check and the real gate.
   */
  private fun fullThenBodyEdit(relaunch: Boolean, installedCopyKept: Boolean = true): List<String> {
    val x = "demo.X()"
    val y = "demo.Y()"
    val device = Device(installed = mapOf(x to "x0", y to "y0"))
    val afterFull = mapOf(x to "x1", y to "y0")
    device.fullDelivery(afterFull)
    // The promote's own writers: the shard, the container record, and the launch it delivered into.
    val shard = EmittedClassFingerprint.serialize(baselineShardRows(decls(afterFull)))
    val digest = baselineShardDigest(shard)
    val record = mergeContainerRecord(null, UDID, CONTAINER, digest)
    val launchRecord = mergeLaunchRecord(null, UDID, digest, launchStamp = device.launch)
    val claimed = linkedSetOf(x)
    if (relaunch) device.relaunch()

    val source = mapOf(x to "x1", y to "y1")
    // The gate's own trust. An untrusted shard is first re-seeded from the installed build (the session's first
    // seed kept the copy it proved), and with no copy it contributes no baseline, as in the gate.
    val trusted = baselineTrustedForRunningApp(record, launchRecord, UDID, CONTAINER, digest, device.launch)
    val rows = when {
      trusted -> EmittedClassFingerprint.parse(shard)
      installedCopyKept -> baselineShardRows(decls(device.installed))
      else -> emptyMap()
    }
    val (fingerprints, signatures, _) = splitBaselineShard(rows)
    val gate = fastReloadGate(
      current = decls(source),
      baseline = fingerprints,
      adapterEligible = setOf(x, y),
      baselineSignatures = signatures,
    )
    if (gate.allowed) {
      device.push(gate.changedReloadable.associateWith { source.getValue(it) })
      claimed += gate.changedReloadable
    } else {
      // A refused fast leg is followed by the full one (phase 2), which delivers every change.
      device.fullDelivery(source)
      claimed += source.keys
    }
    return ti2Violations(device, source, claimed)
  }

  private val scenarios: Map<String, () -> List<String>> = mapOf(
    "relaunch-after-full" to { fullThenBodyEdit(relaunch = true) },
    "body-edit-same-launch" to { fullThenBodyEdit(relaunch = false) },
  )

  @Test
  fun `this half runs exactly the scenarios the shared table assigns to it`() {
    assertEquals(TriggerScenarioTable.rows(MODULE).map { it.id }.toSet(), scenarios.keys)
  }

  @Test
  fun `every scenario's invariant status matches the table at HEAD`() {
    val rows = TriggerScenarioTable.rows(MODULE)
    // No `violates` row is required: this half's last one is fixed. That it can still go red is proven by the
    // OFF-arm test below, which must see the stale APPLIED claim through the same scenario.
    assertTrue("the table assigns this half no control", rows.any { it.statusAtHead == "holds" })
    val mismatches = rows.mapNotNull { row ->
      val violations = scenarios.getValue(row.id)()
      val observed = if (violations.isEmpty()) "holds" else "violates"
      when {
        observed == row.statusAtHead -> null
        observed == "holds" ->
          "${row.id} (${row.failureClass}) now HOLDS, so its fix (${row.clears}) landed: flip status_at_head to " +
            "`holds` in testdata/trigger-scenarios.tsv in the same commit"
        else -> "${row.id} (${row.failureClass}) VIOLATES: ${violations.joinToString("; ")}"
      }
    }
    assertTrue(mismatches.joinToString("\n"), mismatches.isEmpty())
  }

  /**
   * **The default, with the launch witness.** `relaunch-after-full` holds: the relaunch drops the promoted shard,
   * the seed re-seeds the installed build, and the gate pushes what the relaunch reverted.
   */
  @Test
  fun `ON ARM - with the launch witness, relaunch-after-full holds by re-seeding`() {
    withWitness { assertEquals(emptyList<String>(), fullThenBodyEdit(relaunch = true)) }
  }

  /**
   * **The positive control this half keeps now that no row violates.** With the witness off, the same scenario must
   * see a claim of APPLIED over a declaration the relaunch reverted. If it cannot, the scenario is blind, and every
   * `holds` above means nothing.
   */
  @Test
  fun `OFF ARM - without the launch witness, relaunch-after-full violates, so this half can go red`() {
    withWitness("false") {
      val violations = fullThenBodyEdit(relaunch = true)
      assertTrue("the stale APPLIED claim over the reverted declaration must be seen: $violations", violations.any { "demo.X()" in it && "claimed it applied" in it })
    }
  }

  /** …and with no copy kept for this install, through the full leg the refused fast leg is followed by. */
  @Test
  fun `ON ARM - with no kept copy, relaunch-after-full holds through the full leg`() {
    withWitness { assertEquals(emptyList<String>(), fullThenBodyEdit(relaunch = true, installedCopyKept = false)) }
  }

  private fun withWitness(value: String = "true", block: () -> Unit) {
    val prior = System.getProperty(WITNESS_PROPERTY)
    try {
      System.setProperty(WITNESS_PROPERTY, value)
      block()
    } finally {
      if (prior == null) System.clearProperty(WITNESS_PROPERTY) else System.setProperty(WITNESS_PROPERTY, prior)
    }
  }

  private companion object {
    /** `iosBaselineLaunchWitnessEnabled`'s property, mirrored. */
    const val WITNESS_PROPERTY = "hotswan.test.iosBaselineLaunchWitness"
    const val MODULE = "interpreter-compiler-gradle"
    const val UDID = "SIM-0001"
    const val CONTAINER = "CONTAINER-0001"
  }
}

/** The shared trigger-scenario table, found by walking up from the test's working directory. */
internal object TriggerScenarioTable {
  data class Row(val id: String, val failureClass: String, val module: String, val clears: String, val statusAtHead: String)

  private val all: List<Row> by lazy {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var table: File? = null
    while (dir != null && table == null) {
      table = File(dir, "testdata/trigger-scenarios.tsv").takeIf { it.isFile }
      dir = dir.parentFile
    }
    val lines = (table ?: error("testdata/trigger-scenarios.tsv not found above ${System.getProperty("user.dir")}"))
      .readLines().filter { it.isNotBlank() && !it.startsWith("#") }
    check(lines.first().startsWith("id\tclass\tmodule\tclears\tstatus_at_head")) { "unexpected scenario table header: ${lines.first()}" }
    lines.drop(1).map { line ->
      val c = line.split('\t')
      check(c.size >= 5) { "malformed scenario row: $line" }
      check(c[4] == "holds" || c[4] == "violates") { "status_at_head must be holds|violates: $line" }
      Row(c[0], c[1], c[2], c[3], c[4])
    }
  }

  fun rows(module: String): List<Row> = all.filter { it.module == module }
}
