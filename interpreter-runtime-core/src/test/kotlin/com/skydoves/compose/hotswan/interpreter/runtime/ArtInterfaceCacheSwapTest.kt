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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.util.concurrent.Callable

/**
 * A carrier class whose interfaces a swap changed crosses the ART boundary with its new ones.
 *
 * An interpreter-resident instance reaches ART code as a `java.lang.reflect.Proxy` declared over the ART interfaces
 * its class satisfies, which [StackInterpreter] caches per [InterpretedClass]. A swap keeps the [InterpretedClass]
 * and replaces its shape, so the cache has to follow it. Renumbered lambda classes are the realistic shape: an
 * effect inserted above shifts every `$N` suffix after it, and `Screen$1` can go from a `Function1` to a
 * `Function2`. `Runnable` and `Callable` stand in for the two here.
 */
class ArtInterfaceCacheSwapTest {

  private companion object {
    const val NAME = "synth/Screen\$1"
  }

  private fun carrier(iface: String, name: String = NAME, superName: String = "java/lang/Object"): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    val interfaces = if (iface.isEmpty()) null else arrayOf(iface)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, name, null, superName, interfaces)
    cw.visitEnd()
    return cw.toByteArray()
  }

  private val bridge = object : StubArtBridge() {
    override fun loadArtClass(internalName: String): Class<*> = when (internalName) {
      "java/lang/Runnable" -> Runnable::class.java
      "java/util/concurrent/Callable" -> Callable::class.java
      else -> throw NotImplementedError("loadArtClass: $internalName")
    }
  }

  @Test
  fun `a swap that changed the class's interfaces changes what its new instances cross as`() {
    val table = ClassTable().apply {
      setArtClassProbe { _ -> false }
      installNewFromBytecode(carrier("java/lang/Runnable"))
    }
    val interpreter = StackInterpreter(table, bridge)
    val before = interpreter.coerceForArtBoundary(InterpreterInstance(table.findInterpretedClass(NAME)!!))
    assertTrue("installed as a Runnable: $before", before is Runnable)

    table.swapAndCollectComposableKeyDelta(carrier("java/util/concurrent/Callable"))
    // The swap itself took the new shape; what is checked below is only what the boundary makes of it.
    assertEquals(listOf("java/util/concurrent/Callable"), table.findInterpretedClass(NAME)!!.interfaces)
    val after = interpreter.coerceForArtBoundary(InterpreterInstance(table.findInterpretedClass(NAME)!!))
    assertTrue("a new instance after the swap is a Callable", after is Callable<*>)
    assertFalse("and no longer a Runnable", after is Runnable)
  }

  @Test
  fun `a swap of an interpreter-resident superclass changes what its subclass crosses as`() {
    // The subclass declares nothing; what it satisfies comes from a super that the push edited.
    val base = "synth/Base"
    val sub = "synth/Sub"
    val table = ClassTable().apply {
      setArtClassProbe { _ -> false }
      installNewFromBytecode(carrier("java/lang/Runnable", name = base))
      installNewFromBytecode(carrier("", name = sub, superName = base))
    }
    val interpreter = StackInterpreter(table, bridge)
    val before = interpreter.coerceForArtBoundary(InterpreterInstance(table.findInterpretedClass(sub)!!))
    assertTrue("inherits Runnable: $before", before is Runnable)

    table.swapAndCollectComposableKeyDelta(carrier("java/util/concurrent/Callable", name = base))
    val after = interpreter.coerceForArtBoundary(InterpreterInstance(table.findInterpretedClass(sub)!!))
    assertTrue("inherits Callable after the super's swap", after is Callable<*>)
    assertFalse("and no longer Runnable", after is Runnable)
  }

  @Test
  fun `an unchanged class keeps answering from the cache`() {
    val table = ClassTable().apply {
      setArtClassProbe { _ -> false }
      installNewFromBytecode(carrier("java/lang/Runnable"))
    }
    val loads = ArrayList<String>()
    val counting = object : StubArtBridge() {
      override fun loadArtClass(internalName: String): Class<*> {
        loads += internalName
        return bridge.loadArtClass(internalName)
      }
    }
    val interpreter = StackInterpreter(table, counting)
    val ic = table.findInterpretedClass(NAME)!!
    interpreter.coerceForArtBoundary(InterpreterInstance(ic))
    interpreter.coerceForArtBoundary(InterpreterInstance(ic))
    // Each crossing also asks whether the class is a coroutine; only the interface set is cached.
    assertEquals("the interface is resolved once for two instances: $loads", 1, loads.count { it == "java/lang/Runnable" })
  }
}
