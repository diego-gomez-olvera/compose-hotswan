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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks on [RecomposerInvalidator.drainPendingMeasureAndLayout], what the literal fast path runs after its
 * drain instead of a whole-tree forced remeasure.
 *
 * The contract is: drain what Compose scheduled, force nothing. Forcing `forceRequest = true` on every node
 * remeasures nodes Compose had not marked dirty, which blocks the main thread on every patch without
 * changing pixels, so no test here demands it.
 *
 * The `literalMap` copy-on-write guard at the bottom is an unrelated state-preservation check.
 */
class PendingLayoutDrainTest {

  /** Minimal `Owner` stand-in: `measureAndLayout(Boolean)`, the shape Compose UI's frame calls. */
  class FakeOwner {
    @JvmField var calls = 0

    @JvmField var sendPointerUpdate: Boolean? = null

    @Suppress("unused")
    fun measureAndLayout(sendPointerUpdate: Boolean) {
      this.sendPointerUpdate = sendPointerUpdate
      calls++
    }
  }

  /** An Owner that only exposes the no-arg shape (a non-Android platform Owner). */
  class NoArgOwner {
    @JvmField var calls = 0

    @Suppress("unused")
    fun measureAndLayout() {
      calls++
    }
  }

  /** An Owner whose pass throws: one bad window must not take the settle down with it. */
  class ThrowingOwner {
    @Suppress("unused")
    fun measureAndLayout(sendPointerUpdate: Boolean): Unit =
      throw IllegalStateException("performMeasureAndLayout called during measure layout $sendPointerUpdate")
  }

  /** A `LayoutNode` stand-in exposing the Kotlin-internal-mangled `getOwner$ui()`. */
  class FakeNode(private val owner: Any?) {
    @Suppress("unused", "FunctionName")
    fun `getOwner$ui`(): Any? = owner
  }

  /** A node with no owner accessor at all (a detached or placeholder node). */
  class OwnerlessNode

  private fun drain(vararg nodes: Any?): Int {
    val m = RecomposerInvalidator::class.java
      .getDeclaredMethod("drainOwnersOf", List::class.java)
      .apply { isAccessible = true }
    return m.invoke(RecomposerInvalidator, nodes.toList()) as Int
  }

  private fun resolveOwner(node: Any): Any? {
    val m = RecomposerInvalidator::class.java
      .getDeclaredMethod("resolveOwner", Any::class.java)
      .apply { isAccessible = true }
    return m.invoke(RecomposerInvalidator, node)
  }

  @Test
  fun `the Owner is asked to finish its pending pass — and told NOT to resend a pointer event`() {
    val owner = FakeOwner()
    assertEquals(1, drain(FakeNode(owner)))
    assertEquals("exactly one pass per Owner", 1, owner.calls)
    // `sendPointerUpdate = true` exists for a layout driven by a real input event. A reload is not
    // one, and synthesising a motion event as a side effect of saving a file is not this pass's
    // business.
    assertEquals(false, owner.sendPointerUpdate)
  }

  @Test
  fun `MANY compositions, ONE window — the pass runs once, not once per composition`() {
    // Every subcomposition of a window (each SubcomposeLayout / LazyLayout item is its own
    // CompositionImpl) reports the same AndroidComposeView. The pending-work queue is the Owner's, so a
    // pass per composition would repeat identical whole-window passes.
    val owner = FakeOwner()
    assertEquals(1, drain(FakeNode(owner), FakeNode(owner), FakeNode(owner), FakeNode(owner)))
    assertEquals(1, owner.calls)
  }

  @Test
  fun `two real windows are both drained`() {
    val a = FakeOwner()
    val b = FakeOwner()
    assertEquals(2, drain(FakeNode(a), FakeNode(b), FakeNode(a)))
    assertEquals(1, a.calls)
    assertEquals(1, b.calls)
  }

  @Test
  fun `an Owner exposing only the no-arg shape is still drained`() {
    val owner = NoArgOwner()
    assertEquals(1, drain(FakeNode(owner)))
    assertEquals(1, owner.calls)
  }

  @Test
  fun `one window throwing does not stop the next, and is not counted as drained`() {
    val healthy = FakeOwner()
    assertEquals("only the healthy window counts", 1, drain(FakeNode(ThrowingOwner()), FakeNode(healthy)))
    assertEquals("…and it really ran", 1, healthy.calls)
  }

  @Test
  fun `a detached node contributes no Owner and no pass`() {
    assertNull(resolveOwner(OwnerlessNode()))
    assertEquals(0, drain(OwnerlessNode(), FakeNode(null), null))
  }

  /**
   * State-preservation guard: the literal-patch path updates `literalMap` and must not touch
   * recompose-scope keys or slot tables. `applyLiteralPatch` is a pure copy-on-write merge; assert the
   * patched value is readable via the compiler-emitted `literalXxx` accessor and the merge count is honest.
   */
  @Test
  fun literalPatch_updatesLiteralMap_withoutAlteringRecomposeScopeKeys() {
    val key = "test:pendingLayoutDrain:dp"
    // Default returned when the key is absent (no patch yet).
    assertEquals(6f, Interpreter.literalFloat(key, 6f))

    val applied = Interpreter.applyLiteralPatch(mapOf(key to 24f))
    assertEquals("exactly one literal merged", 1, applied)
    // The compiler-emitted accessor now reads the patched value.
    assertEquals(24f, Interpreter.literalFloat(key, 6f))
    // An unrelated default key is untouched (copy-on-write, no scope-key mutation).
    assertEquals(99f, Interpreter.literalFloat("test:unrelated:absent", 99f))
    assertTrue("hasLiteralPatches reflects the merged map", Interpreter.hasLiteralPatches)
  }
}
