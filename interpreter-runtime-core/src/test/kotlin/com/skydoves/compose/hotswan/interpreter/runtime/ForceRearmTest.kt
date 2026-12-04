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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Compose's `Composer.forceRecomposeScopes()` is one-shot per composer (`if (!forceRecomposeScopes) { ...;
 * forciblyRecompose = true; true } else false`; `forciblyRecompose` self-resets at `endRoot()` while the
 * guard stays sticky). Without a re-arm, only the first reload would force recomposition and every later
 * one would silently degrade the whole-tree force to plain `invalidateAll`.
 *
 * When the public method returns false, `RecomposerInvalidator.forceRecomposeScopes` must re-arm the
 * private `forciblyRecompose` field directly ("REARMED") so every reload keeps first-reload semantics; only
 * a field-resolution failure may report "FAILED".
 */
class ForceRearmTest {

  /** Fake `Composer` whose one-shot guard is already consumed (returns false forever). */
  open class ConsumedComposer {
    @Suppress("unused")
    private var forciblyRecompose: Boolean = false

    @Suppress("unused")
    fun forceRecomposeScopes(): Boolean = false

    fun forciblyRecomposeValue(): Boolean = forciblyRecompose
  }

  /** Fake `Composer` with the guard still available (first call returns true). */
  class FreshComposer {
    @Suppress("unused")
    fun forceRecomposeScopes(): Boolean = true
  }

  /** Consumed guard and no `forciblyRecompose` field anywhere: re-arm must fail loudly. */
  class NoFieldComposer {
    @Suppress("unused")
    fun forceRecomposeScopes(): Boolean = false
  }

  /** Fake `CompositionImpl`-shaped holder exposing the `composer` field. */
  class FakeComposition(@Suppress("unused") @JvmField val composer: Any)

  private fun force(composition: Any): String? {
    val m = RecomposerInvalidator::class.java
      .getDeclaredMethod("forceRecomposeScopes", Any::class.java)
      .apply { isAccessible = true }
    return m.invoke(RecomposerInvalidator, composition) as? String
  }

  @Test
  fun freshGuard_reportsFirst() {
    assertEquals("FIRST", force(FakeComposition(FreshComposer())))
  }

  @Test
  fun consumedGuard_rearmsForciblyRecomposeField() {
    val composer = ConsumedComposer()
    assertEquals("REARMED", force(FakeComposition(composer)))
    assertTrue("private forciblyRecompose must be set true", composer.forciblyRecomposeValue())
  }

  @Test
  fun consumedGuard_fieldOnSuperclass_isResolvedThroughChain() {
    class SubComposer : ConsumedComposer()
    val composer = SubComposer()
    assertEquals("REARMED", force(FakeComposition(composer)))
    assertTrue(composer.forciblyRecomposeValue())
  }

  @Test
  fun consumedGuard_withoutField_reportsFailed() {
    assertEquals("FAILED", force(FakeComposition(NoFieldComposer())))
  }
}
