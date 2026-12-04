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
package com.skydoves.compose.hotswan.interpreter.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Which reloads may skip the whole-tree pass ([HotSwanV2Server.codeTokenIneligibility]).
 *
 * A code-token reload re-runs only the scopes that executed a changed composable. Every shape below changes
 * something a token cannot reach, so each must keep the whole-tree pass; the table is one row per shape, set
 * equality over the reasons so a shape cannot fall out of scope unnoticed.
 */
class CodeTokenEligibilityTest {

  private fun reason(
    available: Boolean = true,
    switchedOn: Boolean = true,
    nativeInterpreter: Boolean = false,
    structural: Boolean = false,
    staticInitChanged: Boolean = false,
    declined: Boolean = false,
    revertedToInstalled: Boolean = false,
    cacheReinit: Boolean = false,
    removedClasses: Boolean = false,
    firstInterpreted: Boolean = false,
    nonComposableChanged: Boolean = false,
    removedMethods: Boolean = false,
    superTypesChanged: Boolean = false,
    overlaysWithoutLiteralSeam: Boolean = false,
    changedMethods: Int = 1,
  ) = HotSwanV2Server.codeTokenIneligibility(
    available, switchedOn, nativeInterpreter, structural, staticInitChanged, declined, revertedToInstalled, cacheReinit,
    removedClasses, firstInterpreted, nonComposableChanged, removedMethods, superTypesChanged,
    overlaysWithoutLiteralSeam, changedMethods,
  )

  @Test
  fun `only a reload whose whole effect is changed method bodies takes the tokens`() {
    assertNull(reason())
    assertNull(reason(changedMethods = 40))
  }

  @Test
  fun `every other shape names its own reason`() {
    val rows = mapOf(
      "no-snapshot-seam" to reason(available = false),
      "code-tokens-off" to reason(switchedOn = false),
      "native-interpreter" to reason(nativeInterpreter = true),
      "structural" to reason(structural = true),
      "clinit-changed" to reason(staticInitChanged = true),
      "declined" to reason(declined = true),
      "reverted-to-installed" to reason(revertedToInstalled = true),
      "remember-init" to reason(cacheReinit = true),
      "removed-class" to reason(removedClasses = true),
      "first-interpreted" to reason(firstInterpreted = true),
      "non-composable-changed" to reason(nonComposableChanged = true),
      "removed-method" to reason(removedMethods = true),
      "supertype-changed" to reason(superTypesChanged = true),
      "literal-overlay-dropped" to reason(overlaysWithoutLiteralSeam = true),
      "no-changed-code" to reason(changedMethods = 0),
    )
    rows.forEach { (expected, actual) -> assertEquals(expected, actual) }
    assertEquals(15, rows.values.toSet().size)
  }

  @Test
  fun `the switch defaults ON on a desktop JVM too, and false switches it off`() {
    val saved = System.getProperty("hotswan.codeTokens")
    try {
      System.clearProperty("hotswan.codeTokens")
      assertEquals(true, HotSwanV2Server.codeTokensEnabled())
      System.setProperty("hotswan.codeTokens", "false")
      assertFalse(HotSwanV2Server.codeTokensEnabled())
    } finally {
      if (saved == null) System.clearProperty("hotswan.codeTokens") else System.setProperty("hotswan.codeTokens", saved)
    }
  }
}
