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

/**
 * **The per-file decomposition must be lossless, and the gate must still refuse a narrowed compile.**
 *
 * The Kotlin/Native compile costs `f(module size)`, not `f(edit size)`: Kotlin/Native has no incremental
 * klib compilation, so the only variable is the unit handed to the compiler, and a one-file unit against
 * the module's own klib is several times faster than the whole module.
 *
 * What blocks it is this gate. `current` is the whole module's manifest, so a narrowed compile makes it
 * a subset and every uncompiled declaration reads as `removed`. This class is the safety net:
 *
 *  1. **Equivalence**: grouping by `source` and re-merging must not change a single gate outcome. If it
 *     does, no per-file artifact can ever stand in for the module blob.
 *  2. **The failure mode, pinned deliberately**: a narrowed `current` must still be refused by the gate.
 *     That refusal is correct until the gate can tell "deleted" from "not recompiled", and pinning it means
 *     whoever makes a narrowed compile pass does it on purpose, and this test tells them which rule they
 *     changed.
 *
 * The polarity inverts from the literal path. `LiteralKeyManifest`'s rule is "if the hash does not match
 * you know nothing, so fail open", because there open means attempt the patch. Here the safe behaviour
 * for an unaccounted declaration is to refuse. A `null` source is not permission.
 */
class IosPerFileDecompositionTest {

  private val fileA = "/m/src/commonMain/kotlin/A.kt"
  private val fileB = "/m/src/commonMain/kotlin/B.kt"
  private val generated = "/m/build/generated/compose/R.kt"

  private fun decl(key: String, fp: String, src: String, covered: Boolean = true) =
    ReloadableDecl(key = key, fp = fp, covered = covered, sigFp = "sig-$key", source = src)

  /** The whole module, as one compile produces it today. */
  private val wholeModule = listOf(
    decl("demo.Home()", "h2", fileA),
    decl("demo.Row()", "r1", fileA),
    decl("demo.Other()", "o1", fileB),
    decl("demo.Res", "g1", generated, covered = false),
  )

  private val baseline = mapOf(
    "demo.Home()" to "h1", // the edit
    "demo.Row()" to "r1",
    "demo.Other()" to "o1",
    "demo.Res" to "g1",
  )
  private val eligible = setOf("demo.Home()", "demo.Row()", "demo.Other()")
  private val sigs = wholeModule.associate { it.key to "sig-${it.key}" }

  private fun gate(current: List<ReloadableDecl>) = fastReloadGate(
    current = current,
    baseline = baseline,
    adapterEligible = eligible,
    baselineSignatures = sigs,
  )

  @Test
  fun `grouping by source and re-merging changes no gate outcome`() {
    val byFile = wholeModule.groupBy { it.source }
    assertEquals("every decl must attribute to a file, or the split is lossy", 3, byFile.size)

    // The order a directory listing returns files in is unspecified, so the re-merge must not depend
    // on it. Sorted by path is the deterministic fold a per-file reader would use.
    val remerged = byFile.toSortedMap(compareBy { it ?: "" }).values.flatten()

    val whole = gate(wholeModule)
    val split = gate(remerged)
    assertEquals(whole.allowed, split.allowed)
    assertEquals(whole.offending.toSet(), split.offending.toSet())
    assertEquals(whole.changedReloadable.toSet(), split.changedReloadable.toSet())
    assertEquals(whole.added.toSet(), split.added.toSet())
    assertEquals(whole.removed.toSet(), split.removed.toSet())
  }

  @Test
  fun `the whole-module gate allows a covered body edit, which is the control`() {
    val g = gate(wholeModule)
    assertTrue("a covered, adapter-eligible body edit with a stable signature must pass: ${g.offending}", g.allowed)
    assertEquals(listOf("demo.Home()"), g.changedReloadable)
  }

  @Test
  fun `a NARROWED compile is refused, and every uncompiled decl reads as removed`() {
    // Exactly what a one-file compile unit would produce: only the edited file's declarations.
    val narrowed = wholeModule.filter { it.source == fileA }

    val g = gate(narrowed)
    assertTrue("the gate must refuse it — this refusal is correct, not a bug", !g.allowed)
    assertEquals(
      "every declaration outside the compiled file reads as REMOVED, because `current` is assumed to " +
        "be the whole module. Until the gate can tell a deletion from a file that was not recompiled, " +
        "this refusal is CORRECT and must not be relaxed.",
      setOf("demo.Other()", "demo.Res"),
      g.removed.toSet(),
    )
  }

  @Test
  fun `a genuine deletion and a narrowed compile are INDISTINGUISHABLE to today's gate`() {
    // The reason a per-file manifest with a per-file source fingerprint is required, stated as a test:
    // these two inputs differ in intent and are byte-identical in what the gate sees.
    val narrowed = wholeModule.filter { it.source == fileA }
    val genuinelyDeleted = wholeModule.filter { it.key !in setOf("demo.Other()", "demo.Res") }

    assertEquals(
      "same `current`, so the gate cannot tell them apart — the distinction has to come from a " +
        "per-file freshness fact the gate does not have yet",
      gate(narrowed).removed.toSet(),
      gate(genuinelyDeleted).removed.toSet(),
    )
  }

  @Test
  fun `a decl with no source still participates, and absence is not permission`() {
    // Manifests written without the `source` field carry null. They must keep working: grouped under one
    // null bucket, never dropped, and never treated as freshly proven.
    val legacy = wholeModule.map { it.copy(source = null) }
    val g = gate(legacy)
    assertEquals(gate(wholeModule).allowed, g.allowed)
    assertEquals(gate(wholeModule).offending.toSet(), g.offending.toSet())
    assertEquals(1, legacy.groupBy { it.source }.size)
  }
}
