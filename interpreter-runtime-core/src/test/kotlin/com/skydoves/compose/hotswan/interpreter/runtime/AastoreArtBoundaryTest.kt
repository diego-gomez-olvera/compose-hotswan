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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import java.lang.reflect.Proxy

/**
 * `aastore` into a typed array is an ART boundary.
 *
 * Every other crossing (arguments, fields, returns) converts an [InterpreterInstance] into something ART can
 * hold, and `aastore` must too. `Object[]` covariance hides the problem: an interpreter-owned array accepts
 * anything, so a missing conversion is invisible until the destination happens to be typed. Then ART's own
 * per-store element check fires and nothing in the interpreter can talk it out of it:
 *
 * ```
 * java.lang.ArrayStoreException: ...InterpreterInstance cannot be stored in an array of type
 *   kotlinx.coroutines.flow.Flow[]        at StackInterpreter.step(StackInterpreter.kt:1491)
 * ```
 *
 * The common shape is a `combine(flowA, flowB) { ... }` call, whose vararg array is `Flow[]`; failing it stops
 * the app before its first frame.
 */
class AastoreArtBoundaryTest {

  /** Resolves real interfaces, as the device classloader does. The [StubArtBridge] throws, which
   *  would leave every carrier interface-less and hide what this test is about. */
  private open class ForNameArtBridge : StubArtBridge() {
    override fun loadArtClass(internalName: String): Class<*> =
      Class.forName(internalName.replace('/', '.'))
  }

  private fun carrierClass(internalName: String, interfaces: List<String>): InterpretedClass =
    InterpretedClass(
      ClassNode().apply {
        version = Opcodes.V17
        access = Opcodes.ACC_PUBLIC
        this.name = internalName
        this.superName = "java/lang/Object"
        this.interfaces = interfaces.toMutableList()
      },
    )

  /** `arr[0] = carrier; return arr`: the exact three-opcode shape kotlinc emits for a vararg. */
  private fun storeIntoArray(arr: Array<*>, value: Any?): Any? = SyntheticBytecode.runMethod(
    maxStack = 3,
    maxLocals = 2,
    returnDesc = "Ljava/lang/Object;",
    paramDescs = listOf("Ljava/lang/Object;", "Ljava/lang/Object;"),
    args = arrayOf(arr, value),
    bridge = ForNameArtBridge(),
  ) {
    aload(0)
    iconst(0)
    aload(1)
    aastore()
    aload(0)
    areturn()
  }

  @Test fun `a carrier stored into a TYPED array crosses as something the array accepts`() {
    val ic = carrierClass("synth/HsFlowCarrier", listOf("java/lang/Runnable"))
    val dest = arrayOfNulls<Runnable>(1)

    storeIntoArray(dest, InterpreterInstance(ic))

    val stored = dest[0]
    assertNotNull("the store must not be dropped — a null element reads as an empty vararg", stored)
    assertTrue(
      "ART checks the element type on every aastore; the value has to BE a Runnable by then",
      stored is Runnable,
    )
    assertTrue("an interface carrier crosses as a Proxy", Proxy.isProxyClass(stored!!.javaClass))
  }

  @Test fun `an Object array still receives the carrier ITSELF — no coercion where none is needed`() {
    // The interpreter's own arrays must stay carriers: coercing here would hand interpreted code a proxy where it
    // expects its own instance, and identity is load-bearing (remember{} slots, `===` checks). The coercion is
    // gated on the destination rejecting the value for exactly this reason.
    val ic = carrierClass("synth/HsPlainCarrier", listOf("java/lang/Runnable"))
    val carrier = InterpreterInstance(ic)
    val dest = arrayOfNulls<Any>(1)

    storeIntoArray(dest, carrier)

    assertSame("an Object[] accepts the carrier, so it must be stored untouched", carrier, dest[0])
    assertFalse(Proxy.isProxyClass(dest[0]!!.javaClass))
  }

  @Test fun `an ordinary value is unaffected in both array shapes`() {
    val typed = arrayOfNulls<String>(1)
    storeIntoArray(typed, "hello")
    assertSame("hello", typed[0])

    val objects = arrayOfNulls<Any>(1)
    storeIntoArray(objects, 42)
    assertSame(42, objects[0])
  }
}
