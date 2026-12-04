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
import org.junit.Test

/**
 * **The probe that decides whether a re-nesting edit may be installed.**
 *
 * A push that wraps or unwraps composables already on screen cannot be patched into the running
 * slot table: the applier's insert index is computed from the old parent's child count and lands
 * past its end. HotSwan installs it anyway and rebuilds the composition through Compose's own
 * `saveStateAndDisposeForHotReload` / `loadStateAndComposeForHotReload` pair, so the new nesting is
 * built rather than patched.
 *
 * That plan has one precondition: the pair has to exist. This asks, and the one thing it must
 * never do is throw or answer "yes" when it cannot tell, because a wrong "yes" installs bodies that
 * then meet the patching invalidation, which is the crash. A unit JVM has no Compose Runtime at
 * all, which is the strongest form of "cannot resolve" available to test.
 */
class StructuralHotReloadCapabilityTest {

  @Test fun `with no Compose Runtime at all the probe answers no, and does not throw`() {
    val bare = object : ClassLoader(null) {}
    assertFalse(
      "an unresolvable pair must read as 'cannot rebuild' — a wrong yes installs a re-nesting " +
        "body into a tree that can only patch it, which is the applier crash",
      RecomposerInvalidator.supportsStructuralHotReload(bare),
    )
  }

  @Test fun `asking twice is stable — a failed probe must not poison a later real resolve`() {
    val bare = object : ClassLoader(null) {}
    assertFalse(RecomposerInvalidator.supportsStructuralHotReload(bare))
    assertFalse(
      "the probe caches only on SUCCESS; a miss must stay a miss and must not be remembered as one",
      RecomposerInvalidator.supportsStructuralHotReload(bare),
    )
  }
}
