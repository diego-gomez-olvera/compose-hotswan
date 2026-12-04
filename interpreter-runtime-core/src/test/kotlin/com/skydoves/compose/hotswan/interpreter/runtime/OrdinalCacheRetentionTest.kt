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

import com.skydoves.compose.hotswan.interpreter.runtime.testutil.StubArtBridge
import com.skydoves.compose.hotswan.interpreter.runtime.testutil.SyntheticBytecode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import java.lang.ref.WeakReference

/**
 * The per-[MethodNode] `rememberedValue()` ordinal caches must not retain superseded reload
 * generations (the same class of leak `RecordedCacheValueRetentionTest` pins for the recorder).
 *
 * [StackInterpreter.interpretInner] consults `rememberedValueOrdinalCache` for every interpreted
 * method once cache recording is on (`HotSwanV2Server.start` ->
 * `StackInterpreter.enableCacheRecording`, a one-way session-long flag), and the lookup inserts an
 * entry even when the method has no `remember{}` site. Every reload installs a fresh generation of
 * [MethodNode]s, so with strong keys each reload would pin the entire previous generation (each
 * [MethodNode] plus its `InsnList`, try-catch blocks and annotations) for the life of the process,
 * rooted by the live server thread: `HotSwanV2Server-accept` -> `dispatcher` -> `interpreter` ->
 * these maps.
 *
 * The caches use weak keys (`Collections.synchronizedMap(WeakHashMap())`), the idiom the sibling
 * `nativeHandleCache` / `nativeIncapableMethods` / `interpArrayElementType` caches already use for
 * this key type. An entry is worth keeping exactly while its [MethodNode] is installed in the
 * [ClassTable], which is also when something else holds the key strongly; a superseded generation
 * goes away with the swap that dropped it.
 *
 * These tests cover both halves: the **release** (a dropped generation becomes collectable, with a
 * negative control proving the harness can detect retention at all) and the **cache still caching**
 * (a weak map that never hits would trade the leak for a full instruction scan per interpreted
 * call, visible only as a frame-rate drop).
 *
 * [StackInterpreter] is `internal` and the two caches and their accessors are `private`; the tests
 * live in the same module and package and reach them by reflection, the same way
 * [PerInstanceCacheKeyTest] drives `composerCompositeKeyHash`.
 */
class OrdinalCacheRetentionTest {

  private companion object {
    /** `StackInterpreter.COMPOSER_INTERNAL_NAME` (a private const, so mirrored, not imported). */
    const val COMPOSER: String = "androidx/compose/runtime/Composer"
    const val REMEMBERED_VALUE: String = "rememberedValue"
    const val UPDATE_REMEMBERED_VALUE: String = "updateRememberedValue"

    /** Upper bound on the GC-and-poll loop in [awaitCollected]; keeps the test from ever hanging. */
    const val AWAIT_MS = 1_000L
  }

  private fun interpreter(): StackInterpreter = StackInterpreter(ClassTable(), StubArtBridge())

  // ── Reflective seams into the private cache + its accessors ───────────────────────────────────

  private fun rememberedValueOrdinals(si: StackInterpreter, m: MethodNode): Map<*, *> {
    val fn = StackInterpreter::class.java.getDeclaredMethod("rememberedValueOrdinals", MethodNode::class.java)
    fn.isAccessible = true
    return fn.invoke(si, m) as Map<*, *>
  }

  private fun updateRememberedValueOrdinals(si: StackInterpreter, m: MethodNode): Map<*, *> {
    val fn = StackInterpreter::class.java.getDeclaredMethod("updateRememberedValueOrdinals", MethodNode::class.java)
    fn.isAccessible = true
    return fn.invoke(si, m) as Map<*, *>
  }

  /**
   * Live entry count of one of the two caches. `WeakHashMap.size()` expunges cleared keys first, so
   * this reports what is genuinely still retained, which is the whole point of the assertion.
   */
  private fun cacheSize(si: StackInterpreter, field: String): Int {
    val f = StackInterpreter::class.java.getDeclaredField(field)
    f.isAccessible = true
    return (f.get(si) as Map<*, *>).size
  }

  // ── Synthetic methods that look like compiler output ──────────────────────────────────────────

  /**
   * A method body with [sites] `Composer.rememberedValue()` calls: the only shape the ordinal maps
   * key off. Built through [SyntheticBytecode] so the [MethodNode] is a real one (the class's own
   * [ClassNode] holds it too, exactly like an installed reload generation).
   */
  private fun composableLike(sites: Int): Pair<InterpretedClass, MethodNode> =
    SyntheticBytecode.method(maxStack = 2, maxLocals = 1) {
      repeat(sites) {
        raw(MethodInsnNode(Opcodes.INVOKEINTERFACE, COMPOSER, REMEMBERED_VALUE, "()Ljava/lang/Object;", true))
        pop()
      }
      raw(MethodInsnNode(Opcodes.INVOKEINTERFACE, COMPOSER, UPDATE_REMEMBERED_VALUE, "(Ljava/lang/Object;)V", true))
      vreturn()
    }

  /**
   * Populate the caches for one reload generation from a **separate frame**, handing back only a
   * [WeakReference] to its [MethodNode]: no local slot, expression-stack temporary or returned
   * ordinal map of the calling test method can then keep the generation alive when we force a GC.
   * (A JVM frame keeps its locals reachable until it returns: the classic false negative of
   * reachability tests, and the reason [RecordedCacheValueRetentionTest] does the same.)
   *
   * [alsoInto], when given, additionally parks the very same [MethodNode] in a caller-owned strong
   * list: the negative control that proves [awaitCollected] can actually *detect* retention.
   */
  private fun interpretOneGenerationDetached(
    si: StackInterpreter,
    alsoInto: MutableList<MethodNode>? = null,
  ): WeakReference<MethodNode> {
    val generation = composableLike(sites = 2)
    rememberedValueOrdinals(si, generation.second)
    updateRememberedValueOrdinals(si, generation.second)
    alsoInto?.add(generation.second)
    return WeakReference(generation.second)
  }

  /**
   * Bounded "did it become collectable?" poll. Cannot hang: at most [timeoutMs] worth of 10 ms
   * sleeps, then a final verdict the caller turns into a clear assertion failure.
   */
  private fun awaitCollected(ref: WeakReference<*>, timeoutMs: Long = AWAIT_MS): Boolean {
    val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
    while (System.nanoTime() < deadlineNanos) {
      if (ref.get() == null) return true
      System.gc()
      Thread.sleep(10L)
    }
    return ref.get() == null
  }

  // ── The release ───────────────────────────────────────────────────────────────────────────────

  /**
   * While a method is installed the cache legitimately holds it, and once the reload that
   * superseded it drops the last strong reference the whole generation must become collectable.
   * Nothing else ever removes an entry (no clear, no eviction), so only the weak key releases it.
   */
  @Test
  fun `a superseded method generation is released for collection`() {
    val si = interpreter()
    val superseded = interpretOneGenerationDetached(si)

    assertTrue(
      "the cache must actually hold the generation, else this test proves nothing",
      cacheSize(si, "rememberedValueOrdinalCache") >= 1,
    )

    assertTrue(
      "a MethodNode the reload superseded must become collectable — with strong keys each reload " +
        "pinned the whole previous generation of bytecode for the process lifetime (an " +
        "Activity-retention leak); it is still reachable ${AWAIT_MS}ms + " +
        "System.gc() after the last strong reference went away",
      awaitCollected(superseded),
    )
    assertEquals(
      "the entry must be gone from the ordinal cache once its MethodNode is collected",
      0,
      cacheSize(si, "rememberedValueOrdinalCache"),
    )
    assertEquals(
      "…and from the updateRememberedValue cache, which had the identical shape",
      0,
      cacheSize(si, "updateRememberedValueOrdinalCache"),
    )
  }

  /**
   * **Negative control.** Same detached population, same GC-and-poll harness, but the [MethodNode]
   * is also parked in a plain strong list that is still live (and still read) after the poll. The
   * poll must report "not collected"; otherwise the release assertion above would be vacuously
   * green.
   */
  @Test
  fun `negative control - the same harness reports a still-installed method as NOT collected`() {
    val stillInstalled = mutableListOf<MethodNode>()
    val si = interpreter()
    val held = interpretOneGenerationDetached(si, alsoInto = stillInstalled)

    assertFalse(
      "the GC-and-poll harness must NOT report a strongly-held MethodNode as collected — otherwise " +
        "the retention assertions in this class prove nothing",
      awaitCollected(held),
    )
    assertEquals(
      "a still-installed method must KEEP its cached ordinals — weak keys must not degrade into a " +
        "cache that drops live entries",
      1,
      cacheSize(si, "rememberedValueOrdinalCache"),
    )
    // Read the holder after the poll: an unread local can be treated as dead by the JIT's liveness
    // analysis and its referent collected, which would make this control silently pointless.
    assertEquals("the control list must still hold the method", 1, stillInstalled.size)
    assertSame(held.get(), stillInstalled[0])
  }

  /**
   * The leak stated as the user sees it: a restyling session is N reloads, and only the newest
   * generation is installed. Retention must converge to that one, not to N.
   */
  @Test
  fun `many reload generations converge to the one still installed`() {
    val si = interpreter()
    val installed = mutableListOf<MethodNode>()
    repeat(8) { interpretOneGenerationDetached(si) }
    interpretOneGenerationDetached(si, alsoInto = installed)

    // Force the 8 superseded generations out; the 9th is still strongly held by `installed`.
    val deadline = System.nanoTime() + AWAIT_MS * 1_000_000L
    while (System.nanoTime() < deadline && cacheSize(si, "rememberedValueOrdinalCache") > 1) {
      System.gc()
      Thread.sleep(10L)
    }

    assertEquals(
      "9 reload generations must not pin 9 generations of bytecode — only the installed one survives",
      1,
      cacheSize(si, "rememberedValueOrdinalCache"),
    )
    assertEquals("the installed generation is the survivor", 1, installed.size)
  }

  // ── The cache still caches ────────────────────────────────────────────────────────────────────

  /**
   * A weak map that never *hits* would trade the leak for a full instruction scan on every
   * interpreted call ([StackInterpreter.interpretInner] asks once per method invocation, and the
   * `rememberedValue`/`updateRememberedValue` interception asks again per site). Identity of the
   * returned map is the honest proof of a hit: `composerCallSiteOrdinals` builds a fresh `HashMap`
   * every time it runs.
   */
  @Test
  fun `ordinals are cached per method and returned in instruction order`() {
    val si = interpreter()
    val (_, method) = composableLike(sites = 3)

    val first = rememberedValueOrdinals(si, method)
    val second = rememberedValueOrdinals(si, method)

    assertSame("the second lookup must be a cache HIT, not a recomputation", first, second)
    assertEquals("one entry per rememberedValue() site", 3, first.size)
    assertEquals(
      "ordinals are 0-based in static instruction order",
      listOf(0, 1, 2),
      first.values.map { it as Int }.sorted(),
    )
    assertEquals("the updateRememberedValue site is counted separately", 1, updateRememberedValueOrdinals(si, method).size)
    assertEquals("both caches hold exactly this one method", 1, cacheSize(si, "rememberedValueOrdinalCache"))
    assertEquals(1, cacheSize(si, "updateRememberedValueOrdinalCache"))
  }

  /**
   * Two generations of the *same* source method are two distinct [MethodNode]s (a reload re-parses
   * the class), so they must not share a cache entry: the ordinal maps are keyed by node identity
   * and their values hold that node's own `MethodInsnNode`s.
   */
  @Test
  fun `a reloaded generation gets its own entry, not the superseded one's`() {
    val si = interpreter()
    val (_, before) = composableLike(sites = 1)
    val (_, after) = composableLike(sites = 2)

    val beforeOrdinals = rememberedValueOrdinals(si, before)
    val afterOrdinals = rememberedValueOrdinals(si, after)

    assertEquals("the pre-reload generation keeps its own shape", 1, beforeOrdinals.size)
    assertEquals("the post-reload generation is scanned fresh", 2, afterOrdinals.size)
    assertEquals(2, cacheSize(si, "rememberedValueOrdinalCache"))
  }
}
