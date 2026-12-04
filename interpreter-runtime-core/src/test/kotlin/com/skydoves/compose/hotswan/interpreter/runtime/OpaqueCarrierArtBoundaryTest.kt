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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import java.lang.reflect.Proxy

/**
 * ART-boundary value representation for a no-interface concrete carrier.
 *
 * A brand-new user `data class` added via hot reload (no interface anywhere in its super-chain) becomes an
 * interpreter-resident [InterpreterInstance]. When an interpreted method passes it into a native ART method
 * (the `Collection.add` / `Map.put` / `List.set` native-container-store family, e.g.
 * `remember { List(n){ Star(...) } }`), [StackInterpreter.coerceForArtBoundary] cannot build a
 * `java.lang.reflect.Proxy`, which structurally needs at least one interface.
 *
 * Such a carrier crosses as an [InterpreterOpaqueHolder] (a real ART object, stored and retrieved opaquely
 * by native code) and round-trips back into interpreted code via [InterpreterInstance.resolveInstance] to
 * the same carrier. Interface-typed carriers keep the Proxy path unchanged.
 */
class OpaqueCarrierArtBoundaryTest {

  /** A synthetic interpreter-resident class with `superName=java/lang/Object` and the
   *  given (possibly empty) interface list; no methods needed for the boundary test. */
  private fun buildClass(internalName: String, interfaces: List<String> = emptyList()): InterpretedClass {
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      this.name = internalName
      this.superName = "java/lang/Object"
      this.interfaces = interfaces.toMutableList()
    }
    return InterpretedClass(cn)
  }

  // ─── 1. no-interface carrier: opaque holder, no throw, round-trips ──────────

  @Test fun `no-interface concrete carrier crosses ART boundary as a holder (no throw) and round-trips`() {
    // StubArtBridge.loadArtClass throws, so transitiveArtInterfacesOf is empty for this class, exactly
    // like a brand-new interpreter-only `data class HsStar66(...)`.
    val ic = buildClass("synth/HsStar66")
    val classTable = ClassTable().also { it.installNew(ic) }
    val interpreter = StackInterpreter(classTable, StubArtBridge())
    val carrier = InterpreterInstance(ic)

    // The native-container-store escape (`ArrayList.add(carrier)`).
    val crossed = interpreter.coerceForArtBoundary(carrier)

    assertNotNull("a no-interface carrier must still cross the boundary", crossed)
    assertFalse(
      "a no-interface carrier must NOT become a java.lang.reflect.Proxy (impossible — needs ≥1 iface)",
      Proxy.isProxyClass(crossed!!.javaClass),
    )
    assertTrue(
      "a no-interface carrier crosses as an InterpreterOpaqueHolder",
      crossed is InterpreterOpaqueHolder,
    )

    // Native code only ever stores/retrieves/equals/hashCode/toString the holder.
    val container = java.util.ArrayList<Any?>()
    container.add(crossed) // the native-container-store callee; must not throw
    val retrieved = container[0]
    assertSame("native container must hand back the very same holder", crossed, retrieved)
    assertEquals("identity hashCode is stable", crossed.hashCode(), retrieved.hashCode())
    assertEquals("holder equals only itself", crossed, retrieved)
    assertEquals("toString is the carrier's internal name", "synth/HsStar66", crossed.toString())

    // Round-trip back into interpreted code (the `forEach { it.field }` INVOKEVIRTUAL on the carrier
    // path): resolveInstance recovers the same carrier.
    val unwrapped = InterpreterInstance.resolveInstance(retrieved)
    assertSame(
      "resolveInstance must unwrap the holder back to the originating carrier",
      carrier,
      unwrapped,
    )

    // Cached per instance, like the Proxy `artProxy` field.
    val crossedAgain = interpreter.coerceForArtBoundary(carrier)
    assertSame("the holder is built once per instance and cached", crossed, crossedAgain)
  }

  // ─── 2. interface-typed carrier: Proxy path is unchanged ───────────────────

  @Test fun `interface-typed carrier still crosses ART boundary as a java reflect Proxy`() {
    // A bridge that resolves `java/lang/Runnable` to the real ART interface so
    // transitiveArtInterfacesOf is non-empty (the existing Proxy path).
    val bridge = object : StubArtBridge() {
      override fun loadArtClass(internalName: String): Class<*> =
        if (internalName == "java/lang/Runnable") {
          Runnable::class.java
        } else {
          throw NotImplementedError("loadArtClass: $internalName")
        }
    }
    val ic = buildClass("synth/IfaceCarrier", interfaces = listOf("java/lang/Runnable"))
    val classTable = ClassTable().also { it.installNew(ic) }
    val interpreter = StackInterpreter(classTable, bridge)
    val carrier = InterpreterInstance(ic)

    val crossed = interpreter.coerceForArtBoundary(carrier)

    assertNotNull(crossed)
    assertTrue(
      "an interface-typed carrier must still become a java.lang.reflect.Proxy",
      Proxy.isProxyClass(crossed!!.javaClass),
    )
    assertFalse(
      "the Proxy path must NOT regress to the opaque holder",
      crossed is InterpreterOpaqueHolder,
    )
    assertTrue("the Proxy must IS-A the declared interface", crossed is Runnable)

    // The Proxy path's reverse-map round-trip is also intact.
    val unwrapped = InterpreterInstance.resolveInstance(crossed)
    assertSame("the Proxy still round-trips to its originating carrier", carrier, unwrapped)
  }
}
