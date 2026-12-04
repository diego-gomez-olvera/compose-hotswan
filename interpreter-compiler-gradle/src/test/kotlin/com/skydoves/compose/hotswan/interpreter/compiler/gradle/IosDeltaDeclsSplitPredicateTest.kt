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
import org.junit.Test

/**
 * The delta-decls predicate and the delta-witness predicate must be able to disagree.
 *
 * A structural save runs phase 1 (`…Fast`) then phase 2 (the full leg) over identical sources. If both
 * compiler-plugin options were gated on the fast-task-name predicate, the legs would get different
 * arguments and Gradle would correctly recompile, paying the compile twice for one edit.
 *
 * Widening [iosDeltaAutoDerivationRequested] itself does not work: that predicate also gates registration
 * of `HotSwanIosDeltaWitnessTask`, so widening it makes leg 2 take a fresh witness from leg 1's
 * post-compile manifest; the derivation then finds nothing changed, emits no options, and the arguments
 * differ again. Keeping the witness fast-only leaves `.deltawitness` holding leg 1's pre-edit copy, so
 * leg 2 derives the identical set.
 */
class IosDeltaDeclsSplitPredicateTest {

  private val fast = "hotswanReloadIosSimulatorArm64Fast"
  private val full = "hotswanReloadIosSimulatorArm64"

  /** `requested task` × `reuseFastCompile` → `witness?` to `decls?`. Asserted as a whole table. */
  private fun row(task: String, reuse: Boolean): Pair<Boolean, Boolean> =
    iosDeltaAutoDerivationRequested(listOf(task), fast) to
      iosDeltaDeclsRequested(listOf(task), fast, reuse)

  @Test
  fun `the four cases, as a frozen table`() {
    // Asserted as one map so a case falling out of scope cannot pass silently, which membership would.
    assertEquals(
      mapOf(
        // phase 1: takes the witness and derives.
        ":app:shared:$fast" to (true to true),
        // phase 2: must not take a witness (that would empty the set) but must derive, so its
        // arguments match leg 1's and Gradle reuses leg 1's klib.
        ":app:shared:$full+reuse" to (false to true),
        // a bare CLI full reload, and the phase-1-direct leg the pre-gate routes to: no leg-1 klib to
        // reuse, so neither.
        ":app:shared:$full" to (false to false),
        // anything else in the build is untouched: this is what keeps a dev-only install entry out of
        // a shipping klib.
        ":app:shared:embedAndSignAppleFrameworkForXcode" to (false to false),
      ),
      mapOf(
        ":app:shared:$fast" to row(":app:shared:$fast", reuse = false),
        ":app:shared:$full+reuse" to row(":app:shared:$full", reuse = true),
        ":app:shared:$full" to row(":app:shared:$full", reuse = false),
        ":app:shared:embedAndSignAppleFrameworkForXcode" to
          row(":app:shared:embedAndSignAppleFrameworkForXcode", reuse = false),
      ),
    )
  }

  @Test
  fun `reuseFastCompile alone is enough, so phase 2 never depends on its own task name`() {
    assertEquals(true, iosDeltaDeclsRequested(emptyList(), fast, reuseFastCompile = true))
  }

  @Test
  fun `a hyphenated module path still matches - the trap this file already paid for`() {
    // Truncating at the first hyphen would cut `:app:ui-components:…` to `:app:ui` and switch the
    // derivation off for every project in the build.
    assertEquals(true, iosDeltaDeclsRequested(listOf(":app:ui-components:$fast"), fast, false))
    assertEquals(true, iosDeltaAutoDerivationRequested(listOf(":app:ui-components:$fast"), fast))
  }

  @Test
  fun `the full task name is not matched by prefix, so a CLI full run stays unchanged`() {
    // `full` is a strict prefix of `fast`; matching is on whole names.
    assertEquals(false, iosDeltaDeclsRequested(listOf(":app:shared:${full}Something"), fast, false))
  }
}
