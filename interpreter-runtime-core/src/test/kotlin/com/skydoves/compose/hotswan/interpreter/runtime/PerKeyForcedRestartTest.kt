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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The per-key walk must replicate Compose's live-edit `findEffectiveRecomposeScope` semantics (minus the
 * slot-destroying `bashGroup`):
 *
 *  - a matched scope gets `forcedRecompose = true` so its body re-executes instead of skipping;
 *  - a `used` matched scope is invalidated directly;
 *  - a never-`used` matched scope (`invalidate()` returns IGNORED because `block == null && anchor == null`)
 *    escalates to the nearest `used` ancestor, setting `forcedRecompose` on every not-used intermediate so the
 *    ancestor's re-execution reaches it.
 *
 * Many scopes in a real tree are never used, so without this a never-used scope's edit cannot reflect once the
 * one-shot whole-tree force is consumed.
 */
class PerKeyForcedRestartTest {

  /** Fake `RecomposeScope`-shaped slot. Visibility mirrors RecomposeScopeImpl's public members. */
  open class FakeScope(private val used: Boolean, private val result: String = "SCHEDULED") {
    var forcedRecompose: Boolean = false
      private set
    var invalidated: Int = 0
      private set

    @Suppress("unused")
    fun getUsed(): Boolean = used

    @Suppress("unused")
    fun setForcedRecompose(value: Boolean) {
      forcedRecompose = value
    }

    @Suppress("unused")
    fun invalidateForResult(@Suppress("UNUSED_PARAMETER") value: Any?): Any {
      invalidated += 1
      return result
    }
  }

  /** Legacy scope without setForcedRecompose/getUsed: only the Unit `invalidate()`. */
  class LegacyScope {
    var invalidated: Int = 0
      private set

    @Suppress("unused")
    fun invalidate() {
      invalidated += 1
    }
  }

  /** Fake `CompositionGroup`-shaped node. */
  class FakeGroup(
    private val key: Any?,
    private val data: List<Any?> = emptyList(),
    private val children: List<Any?> = emptyList(),
  ) {
    @Suppress("unused")
    fun getKey(): Any? = key

    @Suppress("unused")
    fun getData(): Iterable<Any?> = data

    @Suppress("unused")
    fun getCompositionGroups(): Iterable<Any?> = children
  }

  /** Root `CompositionData`-shaped node (groups only). */
  class FakeRoot(private val children: List<Any?>) {
    @Suppress("unused")
    fun getCompositionGroups(): Iterable<Any?> = children
  }

  private fun walk(root: Any, keys: Set<Int>, scopeClass: Class<*>?): List<Pair<Int, String>> {
    val out = ArrayList<Pair<Int, String>>()
    val m = SlotPreservation::class.java.getDeclaredMethod(
      "walkGroupsForScopeInvalidation",
      Any::class.java,
      Set::class.java,
      Class::class.java,
      Int::class.javaPrimitiveType,
      ArrayList::class.java,
      Function2::class.java,
    ).apply { isAccessible = true }
    val cb: (Int, String) -> Unit = { k, r -> out += k to r }
    m.invoke(SlotPreservation, root, keys, scopeClass, 64, ArrayList<Any>(), cb)
    return out
  }

  @Test
  fun usedScope_isForcedAndInvalidatedDirectly() {
    val scope = FakeScope(used = true)
    val root = FakeRoot(listOf(FakeGroup(key = 42, data = listOf(scope))))
    val results = walk(root, setOf(42), FakeScope::class.java)
    assertEquals(listOf(42 to "SCHEDULED"), results)
    assertTrue("matched scope must get forcedRecompose", scope.forcedRecompose)
    assertEquals(1, scope.invalidated)
  }

  @Test
  fun neverUsedScope_escalatesToNearestUsedAncestor_forcingIntermediates() {
    val matched = FakeScope(used = false, result = "IGNORED")
    val midScope = FakeScope(used = false, result = "IGNORED")
    val usedAncestor = FakeScope(used = true, result = "SCHEDULED")
    val leaf = FakeGroup(key = 7, data = listOf(matched))
    val mid = FakeGroup(key = 2, data = listOf(midScope), children = listOf(leaf))
    val top = FakeGroup(key = 1, data = listOf(usedAncestor), children = listOf(mid))
    val results = walk(FakeRoot(listOf(top)), setOf(7), FakeScope::class.java)

    assertEquals(listOf(7 to "SCHEDULED@ancestor"), results)
    assertTrue("matched never-used scope must get forcedRecompose", matched.forcedRecompose)
    assertTrue("not-used intermediate must get forcedRecompose", midScope.forcedRecompose)
    assertFalse("used ancestor must NOT get forcedRecompose", usedAncestor.forcedRecompose)
    assertEquals("used ancestor is the one invalidated", 1, usedAncestor.invalidated)
    assertEquals("matched scope itself is not invalidated (IGNORED avoided)", 0, matched.invalidated)
    assertEquals(0, midScope.invalidated)
  }

  @Test
  fun neverUsedScope_noUsedAncestor_fallsBackToDirectInvalidate() {
    val matched = FakeScope(used = false, result = "IGNORED")
    val root = FakeRoot(listOf(FakeGroup(key = 9, data = listOf(matched))))
    val results = walk(root, setOf(9), FakeScope::class.java)
    assertEquals(listOf(9 to "IGNORED@no-used-ancestor"), results)
    assertTrue(matched.forcedRecompose)
    assertEquals(1, matched.invalidated)
  }

  @Test
  fun legacyScope_withoutForcedRecomposeMembers_degradesToPlainInvalidate() {
    val scope = LegacyScope()
    val root = FakeRoot(listOf(FakeGroup(key = 5, data = listOf(scope))))
    val results = walk(root, setOf(5), LegacyScope::class.java)
    assertEquals(listOf(5 to "UNKNOWN"), results)
    assertEquals(1, scope.invalidated)
  }
}
