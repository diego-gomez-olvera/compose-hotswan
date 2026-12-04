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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/**
 * An [InterpreterInstance] carrier that crossed the ART boundary must be retained only as long as
 * its Proxy is alive.
 *
 * A companion-object `WeakHashMap<Proxy, InterpreterInstance>` side table cannot provide that:
 * `WeakHashMap.Entry` weakly references only its key while its value is an ordinary strong field,
 * and the value (the carrier) strongly references the entry's own key through its cached `artProxy`
 * field, which is written once and never nulled. The key is therefore never weakly reachable, and
 * since a companion object is a GC root, every carrier that ever crossed would be pinned for the
 * process lifetime, plus its `fields` map. `fields` is where an interpreted lambda's captures land
 * (`StackInterpreter`: `receiver.fields[node.name] = value`), so a destroyed `Activity` captured by
 * any Compose callback would stay reachable.
 *
 * Instead, the Proxy's own `InvocationHandler` (a named `ArtProxyHandler`) holds the carrier, and
 * `resolveInstance` reads it back with `Proxy.getInvocationHandler`. Retention then lasts exactly as
 * long as the Proxy is alive, i.e. until the Compose slot table holding it is disposed.
 *
 * Test 1 pins the release; tests 2-4 check that every carrier kind still resolves and that foreign
 * proxies still resolve to null.
 */
class InterpreterInstanceProxyRetentionTest {

  private companion object {
    /** Upper bound on the GC-and-poll loop; keeps the test from ever hanging. */
    const val AWAIT_MS = 1_000L
  }

  /** A synthetic interpreter-resident class implementing exactly [interfaces]. */
  private fun buildClass(internalName: String, interfaces: List<String> = emptyList()): InterpretedClass =
    InterpretedClass(
      ClassNode().apply {
        version = Opcodes.V17
        access = Opcodes.ACC_PUBLIC
        this.name = internalName
        this.superName = "java/lang/Object"
        this.interfaces = interfaces.toMutableList()
      },
    )

  /** Resolves `java/lang/Runnable` so the carrier takes the real Proxy path (not the opaque holder). */
  private fun runnableBridge(): StubArtBridge = object : StubArtBridge() {
    override fun loadArtClass(internalName: String): Class<*> =
      if (internalName == "java/lang/Runnable") {
        Runnable::class.java
      } else {
        throw NotImplementedError("loadArtClass: $internalName")
      }
  }

  private fun interpreterFor(ic: InterpretedClass): StackInterpreter =
    StackInterpreter(ClassTable().also { it.installNew(ic) }, runnableBridge())

  /** Stands in for a destroyed `Activity` captured by a Compose callback. */
  private class FakeDestroyedActivity

  /**
   * Bounded "did it become collectable?" poll. Cannot hang: at most [AWAIT_MS] worth of 10 ms sleeps,
   * then a final verdict the caller turns into a clear assertion failure.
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

  /**
   * Cross a carrier holding [FakeDestroyedActivity] in its `fields` (the interpreted-lambda capture
   * slot) to ART, from a **separate frame** so neither the carrier nor its Proxy survives as a local
   * of the calling test method, and return only a [WeakReference] to the captured object.
   *
   * [alsoInto], when given, additionally parks the crossed Proxy in a caller-owned strong map: the
   * negative control (a live Proxy must keep its carrier, and hence the capture, alive).
   */
  private fun crossDetached(
    interpreter: StackInterpreter,
    ic: InterpretedClass,
    alsoInto: MutableMap<String, Any>? = null,
  ): WeakReference<Any> {
    val captured: Any = FakeDestroyedActivity()
    val carrier = InterpreterInstance(ic)
    carrier.fields["\$activity"] = captured
    val crossed = interpreter.coerceForArtBoundary(carrier)!!
    assertTrue("this test needs the Proxy path, not the InterpreterOpaqueHolder", Proxy.isProxyClass(crossed.javaClass))
    assertSame("sanity: the crossed Proxy must resolve back to this carrier", carrier, InterpreterInstance.resolveInstance(crossed))
    alsoInto?.put("proxy", crossed)
    return WeakReference(captured)
  }

  // ── 1. The carrier dies with its Proxy ───────────────────────────────────────────────────────

  /**
   * Once the Proxy is unreachable (the Compose slot table that held it was disposed), the carrier and
   * everything its `fields` captured must become collectable. A side table holding
   * `value → carrier → artProxy === key` could never expunge the entry.
   */
  @Test
  fun `a carrier and its captures die with the ART Proxy that crossed the boundary`() {
    val ic = buildClass("synth/LeakyLambda", interfaces = listOf("java/lang/Runnable"))
    val interpreter = interpreterFor(ic)

    val captured = crossDetached(interpreter, ic)

    assertTrue(
      "with the Proxy unreachable, the InterpreterInstance (and the Activity its `fields` captured) " +
        "must be collectable — a `WeakHashMap` whose value reaches its own key can never expunge " +
        "(an Activity-retention leak); still reachable after " +
        "${AWAIT_MS}ms + System.gc()",
      awaitCollected(captured),
    )
  }

  /**
   * **Negative control**: same harness, but the crossed Proxy is parked in a live strong map. The
   * capture must still be reachable: retention has to end when the Proxy dies, not before, and if
   * this poll reported "collected" the test above would be vacuous.
   */
  @Test
  fun `negative control - while the Proxy is alive the carrier's captures are retained`() {
    val ic = buildClass("synth/LiveLambda", interfaces = listOf("java/lang/Runnable"))
    val interpreter = interpreterFor(ic)
    val slotTable = ConcurrentHashMap<String, Any>() // stands in for Compose's slot table

    val captured = crossDetached(interpreter, ic, alsoInto = slotTable)

    assertFalse(
      "a live Proxy must keep its carrier — and the captures the interpreter reads out of `fields` — " +
        "alive; and the GC-and-poll harness must be able to report that",
      awaitCollected(captured),
    )
    // Touch the holder after the poll so the JIT cannot treat it as dead and collect the Proxy.
    assertEquals(1, slotTable.size)
    assertSame(
      "the parked Proxy still resolves to the carrier that owns the capture",
      captured.get(),
      InterpreterInstance.resolveInstance(slotTable["proxy"])!!.fields["\$activity"],
    )
  }

  // ── 2-4. Behaviour preservation: every carrier kind still resolves ───────────────────────────

  /**
   * The Proxy leg of [InterpreterInstance.resolveInstance] with no map behind it: the handler is the
   * link, the Proxy is still IS-A its declared interfaces, still cached per carrier, and its
   * `java.lang.Object` methods are still intercepted to identity-based defaults (so a debugger /
   * LeakCanary / log probe never re-enters the interpreter).
   */
  @Test
  fun `a Proxy resolves to its carrier and keeps identity-based Object methods`() {
    val ic = buildClass("synth/IfaceCarrier", interfaces = listOf("java/lang/Runnable"))
    val interpreter = interpreterFor(ic)
    val carrier = InterpreterInstance(ic)

    val crossed = interpreter.coerceForArtBoundary(carrier)!!

    assertTrue(Proxy.isProxyClass(crossed.javaClass))
    assertTrue("the Proxy must IS-A the declared interface", crossed is Runnable)
    assertSame("resolveInstance must unwrap the Proxy to its originating carrier", carrier, InterpreterInstance.resolveInstance(crossed))
    assertSame("the Proxy is built once per carrier and cached", crossed, interpreter.coerceForArtBoundary(carrier))

    // Object methods: identity hashCode, identity equals, and a toString naming the interp class.
    assertEquals(System.identityHashCode(crossed), crossed.hashCode())
    assertEquals(crossed, crossed)
    assertFalse(crossed == Any())
    assertTrue("toString must name the interpreted class", crossed.toString().startsWith("InterpreterInstance<synth/IfaceCarrier>@"))
  }

  /**
   * The non-Proxy carrier kinds resolve by a direct type check on the value and need no side table:
   * the raw-carrier, `InterpreterOpaqueHolder`, `InterpreterContinuationBridge` and
   * `InterpreterRestrictedContinuationBridge` branches all match *before* the Proxy branch is
   * reached.
   *
   * The two continuation-bridge legs are pinned by `ContinuationBridgeArtBoundaryTest` (which builds
   * real bridges over a real completion and asserts `resolveInstance(crossed) === carrier` for both
   * twins), so they are not duplicated here.
   */
  @Test
  fun `the non-Proxy carrier kinds still resolve without any side table`() {
    // (a) the raw carrier itself on the stack.
    val plainIc = buildClass("synth/Plain")
    val plain = InterpreterInstance(plainIc)
    assertSame(plain, InterpreterInstance.resolveInstance(plain))

    // (b) a no-interface carrier → InterpreterOpaqueHolder. StubArtBridge.loadArtClass throws, so
    // the transitive interface set is empty and a Proxy is structurally impossible.
    val opaqueIc = buildClass("synth/HsStar66")
    val opaqueInterpreter = StackInterpreter(ClassTable().also { it.installNew(opaqueIc) }, StubArtBridge())
    val opaqueCarrier = InterpreterInstance(opaqueIc)
    val holder = opaqueInterpreter.coerceForArtBoundary(opaqueCarrier)!!
    assertTrue("a no-interface carrier crosses as an InterpreterOpaqueHolder", holder is InterpreterOpaqueHolder)
    assertSame("the holder must still unwrap to its carrier with the map gone", opaqueCarrier, InterpreterInstance.resolveInstance(holder))
    assertSame("the holder is cached per carrier", holder, opaqueInterpreter.coerceForArtBoundary(opaqueCarrier))

    // …and null / a plain ART object are still "not a carrier".
    assertNull(InterpreterInstance.resolveInstance(null))
    assertNull(InterpreterInstance.resolveInstance("just a String"))
  }

  /**
   * A Proxy that is not one of ours (`InterpreterLambda` / `ProxyFactory` mint their own; so does app
   * code) must resolve to null, which is why `resolveInstance` uses `as?` rather than a cast.
   */
  @Test
  fun `a foreign Proxy resolves to null`() {
    val foreign = Proxy.newProxyInstance(
      Runnable::class.java.classLoader ?: ClassLoader.getSystemClassLoader(),
      arrayOf(Runnable::class.java),
      InvocationHandler { _, _, _ -> null },
    )
    assertNotNull(foreign)
    assertTrue(Proxy.isProxyClass(foreign.javaClass))
    assertNull(
      "a Proxy minted by InterpreterLambda / ProxyFactory / app code is not an interpreter carrier",
      InterpreterInstance.resolveInstance(foreign),
    )
  }
}
