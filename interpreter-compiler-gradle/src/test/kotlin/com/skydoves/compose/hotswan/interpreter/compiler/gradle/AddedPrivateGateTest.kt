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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **An added or removed file-private declaration is admitted only when every row that references it is live.**
 *
 * The cases are the gate's own branches plus the one the rule exists for: an overload the addition shadows, whose
 * uncovered caller's text did not move while its call did. That row is unchanged, so it is never live, and the addition
 * must stay offending; admitting it would push nothing for the caller and leave its old call running. Each case states
 * its verdict by hand; nothing is derived from the gate's output.
 */
class AddedPrivateGateTest {

  private val caller = "demo.Home()"
  private val badge = "demo.Badge(kotlin.String)"

  private fun row(key: String, fp: String, covered: Boolean = false, callers: List<String>? = null) =
    ReloadableDecl(key = key, fp = fp, covered = covered, sigFp = if (covered) "sig-$key" else null, callers = callers)

  private fun gate(
    current: List<ReloadableDecl>,
    baseline: Map<String, String>,
    admit: Boolean = true,
    baselineCallers: Map<String, List<String>> = emptyMap(),
    sessionLive: Set<String> = emptySet(),
  ) = fastReloadGate(
    current = current,
    baseline = baseline,
    adapterEligible = current.filter { it.covered }.mapTo(HashSet()) { it.key },
    baselineSignatures = current.filter { it.covered }.associate { it.key to "sig-${it.key}" },
    sessionLive = sessionLive,
    admitPrivate = admit,
    baselineCallers = baselineCallers,
  )

  @Test
  fun `a private composable added with its reloadable caller is admitted`() {
    val g = gate(listOf(row(caller, "new", covered = true), row(badge, "b", callers = listOf(caller))), mapOf(caller to "old"))
    assertTrue(g.offending.toString(), g.allowed)
    assertEquals(listOf(badge), g.admittedPrivate)
    assertEquals("the addition is still reported, for the delta tier", listOf(badge), g.added)
    assertEquals(listOf(caller), g.changedReloadable)
  }

  @Test
  fun `without the switch every addition stays offending, as before`() {
    val g = gate(listOf(row(caller, "new", covered = true), row(badge, "b", callers = listOf(caller))), mapOf(caller to "old"), admit = false)
    assertFalse(g.allowed)
    assertEquals(listOf(badge), g.offending)
    assertEquals(emptyList<String>(), g.admittedPrivate)
  }

  @Test
  fun `an unchanged caller keeps the addition offending (the shadowed overload)`() {
    // `Header` still reads `format(x)`, which now binds the new private overload: its text, and so its row, did not move.
    val header = "demo.Header()"
    val format = "demo.format(kotlin.Int)"
    val g = gate(
      listOf(row(header, "same"), row(format, "f", callers = listOf(header))),
      mapOf(header to "same"),
    )
    assertFalse(g.allowed)
    assertEquals(listOf(format), g.offending)
  }

  @Test
  fun `a caller that is modified but not reloadable keeps it offending`() {
    val g = gate(listOf(row(caller, "new"), row(badge, "b", callers = listOf(caller))), mapOf(caller to "old"))
    assertFalse(g.allowed)
    assertEquals(setOf(caller, badge), g.offending.toSet())
  }

  @Test
  fun `a public addition carries no callers and stays offending`() {
    val g = gate(listOf(row(caller, "new", covered = true), row("demo.Pub()", "p")), mapOf(caller to "old"))
    assertEquals(listOf("demo.Pub()"), g.offending)
  }

  @Test
  fun `a key shared with a row that is not file-private stays offending`() {
    val g = gate(
      listOf(row(caller, "new", covered = true), row(badge, "b1", callers = listOf(caller)), row(badge, "b2")),
      mapOf(caller to "old"),
    )
    assertEquals(listOf(badge), g.offending)
  }

  @Test
  fun `a caller with no row of its own never admits`() {
    val g = gate(listOf(row(caller, "new", covered = true), row(badge, "b", callers = listOf("<no row>"))), mapOf(caller to "old"))
    assertEquals(listOf(badge), g.offending)
  }

  @Test
  fun `a helper added only for another added private stands or falls with it`() {
    val helper = "demo.Dot()"
    val live = gate(
      listOf(row(caller, "new", covered = true), row(badge, "b", callers = listOf(caller)), row(helper, "d", callers = listOf(badge))),
      mapOf(caller to "old"),
    )
    assertTrue(live.offending.toString(), live.allowed)
    assertEquals(listOf(badge, helper).sorted(), live.admittedPrivate)
    val dead = gate(
      listOf(row(caller, "new"), row(badge, "b", callers = listOf(caller)), row(helper, "d", callers = listOf(badge))),
      mapOf(caller to "old"),
    )
    assertEquals(setOf(caller, badge, helper), dead.offending.toSet())
  }

  @Test
  fun `a caller the device already runs at this fingerprint counts as live`() {
    val g = gate(
      listOf(row(caller, "new", covered = true), row(badge, "b", callers = listOf(caller))),
      mapOf(caller to "old"),
      sessionLive = setOf(caller),
    )
    assertTrue(g.offending.toString(), g.allowed)
    assertEquals(listOf(caller), g.withheldBySession)
    assertEquals(listOf(badge), g.admittedPrivate)
  }

  @Test
  fun `a removal is admitted through the callers the baseline recorded, and only through them`() {
    val old = "demo.Old()"
    val current = listOf(row(caller, "new", covered = true))
    val baseline = mapOf(caller to "old", old to "o")
    assertEquals(listOf(old), gate(current, baseline, baselineCallers = mapOf(old to listOf(caller))).admittedPrivate)
    // A shard written without such rows: the removal is unknown, so it stays offending.
    assertEquals(listOf(old), gate(current, baseline).offending)
    // A caller that did not move still names the removed declaration's name, and binds something else now.
    val header = "demo.Header()"
    val g = gate(
      current + row(header, "same"),
      baseline + (header to "same"),
      baselineCallers = mapOf(old to listOf(caller, header)),
    )
    assertEquals(listOf(old), g.offending)
  }

  @Test
  fun `an admitted change does not hide another offending edit`() {
    val g = gate(
      listOf(row(caller, "new", covered = true), row(badge, "b", callers = listOf(caller)), row("demo.Theme", "t2")),
      mapOf(caller to "old", "demo.Theme" to "t1"),
    )
    assertFalse(g.allowed)
    assertEquals(listOf("demo.Theme"), g.offending)
    assertEquals(listOf(badge), g.admittedPrivate)
  }

  @Test
  fun `the baseline keeps each file-private row's callers through a promote, and the diff never reads them as rows`() {
    val decls = listOf(
      row(caller, "h", covered = true),
      row(badge, "b", callers = listOf("demo.Other()", caller)),
      row("demo.Unused()", "u", callers = emptyList()),
      // Two file-private copies of one key: the union of their callers.
      row("demo.Twice", "t1", callers = listOf("a.X()")),
      row("demo.Twice", "t2", callers = listOf("b.Y()")),
      // One copy is not file-private: no row, so its removal stays offending.
      row("demo.Mixed", "m1", callers = listOf("a.X()")),
      row("demo.Mixed", "m2"),
    )
    val rows = EmittedClassFingerprint.parse(EmittedClassFingerprint.serialize(baselineShardRows(decls)))
    assertEquals(
      mapOf(badge to listOf(caller, "demo.Other()"), "demo.Unused()" to emptyList(), "demo.Twice" to listOf("a.X()", "b.Y()")),
      baselineCallers(rows),
    )
    val (fingerprints, _, _) = splitBaselineShard(rows)
    assertEquals(setOf(caller, badge, "demo.Unused()", "demo.Twice", "demo.Mixed"), fingerprints.keys)
  }

  @Test
  fun `a manifest row's callers are read, and a malformed list reads as not file-private`() {
    val json = """{"schemaVersion": 4, "reloadableDecls": [
      {"key": "demo.A()", "fp": "a", "covered": false, "callers": ["demo.B()", "demo.C"]},
      {"key": "demo.D()", "fp": "d", "covered": false, "callers": []},
      {"key": "demo.E()", "fp": "e", "covered": false, "callers": ["demo.B()", 3]},
      {"key": "demo.F()", "fp": "f", "covered": false}
    ]}"""
    assertEquals(
      mapOf("demo.A()" to listOf("demo.B()", "demo.C"), "demo.D()" to emptyList(), "demo.E()" to null, "demo.F()" to null),
      parseReloadableDecls(json).associate { it.key to it.callers },
    )
  }
}
