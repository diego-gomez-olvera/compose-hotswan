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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A scoped group replace carries the saved state of the groups it replaces.
 *
 * Adding an effect above a form can replace the group the form sits in; without a carry, text the user typed and
 * a selected tab (both `rememberSaveable`) start over, and `rememberScrollState` / `rememberLazyListState`
 * positions reset. The capture before a reload's bash must run for the scoped replace too, not only skip every
 * structural reload (a gate meant for the whole-composition rebuild, which captures across its own dispose). The
 * device switch `debug.hotswan.scopedSaveableCarry` toggles the carry; this pins when the capture runs.
 */
class ScopedReplaceSavedStateCarryTest {

  @Test fun `a replace of a live group carries the saved state`() {
    assertTrue(HotSwanV2Server.carriesSavedStateAcrossScopedReplace(liveGroupReplaced = true, enabled = true))
  }

  @Test fun `a replace that reached no live group carries nothing, since nothing is re-created`() {
    assertFalse(HotSwanV2Server.carriesSavedStateAcrossScopedReplace(liveGroupReplaced = false, enabled = true))
  }

  @Test fun `the switch turns the carry off`() {
    assertFalse(HotSwanV2Server.carriesSavedStateAcrossScopedReplace(liveGroupReplaced = true, enabled = false))
    val before = System.getProperty("hotswan.scopedSaveableCarry")
    try {
      System.clearProperty("hotswan.scopedSaveableCarry")
      assertTrue("on unless turned off", HotSwanV2Server.scopedSaveableCarryEnabled())
      System.setProperty("hotswan.scopedSaveableCarry", "false")
      assertFalse(HotSwanV2Server.scopedSaveableCarryEnabled())
    } finally {
      if (before == null) System.clearProperty("hotswan.scopedSaveableCarry") else System.setProperty("hotswan.scopedSaveableCarry", before)
    }
  }
}
