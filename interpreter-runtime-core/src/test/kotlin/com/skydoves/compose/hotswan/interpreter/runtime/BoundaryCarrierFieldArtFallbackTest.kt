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
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode

// GETFIELD on a boundary carrier must fall back to the genuine ART value.
//
// Model:
//   var tagline by remember { mutableStateOf("...") }   // the user edits the string
//   LaunchedEffect(tagline) { Toast.makeText(context, tagline, ...) }
//
// The LaunchedEffect trailing lambda is a kotlinc-emitted SuspendLambda inner class, an interpreter-resident
// carrier. When it escapes to native LaunchedEffectImpl it crosses the ART boundary as a Proxy /
// InterpreterOpaqueHolder, and Compose's keyed-restart machinery reads the carrier's captured state/key fields
// back via GETFIELD. Such a captured or synthetic field is not necessarily in the carrier's interpreter fields
// map, yet it has a genuine value on the ART side.
//
// getField unwraps the carrier via resolveInstance(raw) ?: raw, so the receiver is an InterpreterInstance. If a
// field absent from its map returned the null type-default instead of reaching artBridge.getInstanceField, the
// key would read back null, composer.changed would see "unchanged", and the effect would never restart (a silent
// freeze, no crash).
class BoundaryCarrierFieldArtFallbackTest {

  private val artSideKey = "tagline=NEW-AFTER-RELOAD"

  private inner class CapturingBridge : StubArtBridge() {
    override fun getInstanceField(
      ownerInternalName: String,
      receiver: Any,
      name: String,
      descriptor: String,
    ): Any? = if (name == FIELD) artSideKey else null
  }

  private fun carrierClass(): InterpretedClass {
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "com/x/ExampleDetails_LaunchedEffect_1"
      superName = "java/lang/Object"
    }
    return InterpretedClass(cn)
  }

  private fun readCapturedFieldBody(carrierOwner: String): Pair<InterpretedClass, MethodNode> {
    val m = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "test",
      "(Ljava/lang/Object;)Ljava/lang/Object;",
      null,
      null,
    )
    m.maxStack = 2
    m.maxLocals = 1
    val list = InsnList()
    list.add(VarInsnNode(Opcodes.ALOAD, 0))
    list.add(FieldInsnNode(Opcodes.GETFIELD, carrierOwner, FIELD, "Ljava/lang/String;"))
    list.add(InsnNode(Opcodes.ARETURN))
    m.instructions = list
    m.tryCatchBlocks = mutableListOf()
    val host = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "com/x/ExampleDetailsKt"
      superName = "java/lang/Object"
      methods.add(m)
    }
    return InterpretedClass(host) to m
  }

  @Test
  fun boundaryCarrierFieldResolvesGenuineArtValue() {
    val carrierIc = carrierClass()
    val ct = ClassTable()
    ct.installNew(carrierIc)
    val si = StackInterpreter(ct, CapturingBridge())

    val carrier = InterpreterInstance(carrierIc)
    val boundaryValue: Any = carrier.toArtProxy({ emptyList<Class<*>>() }) { _, _, _ -> null }
    assertEquals("precondition: captured field absent from interp map", true, carrier.fields.isEmpty())
    assertEquals(
      "precondition: the boundary value unwraps to the carrier",
      carrier,
      InterpreterInstance.resolveInstance(boundaryValue),
    )

    val (host, method) = readCapturedFieldBody(carrierIc.internalName)
    ct.installNew(host)
    val result = si.interpret(host, method, arrayOf(boundaryValue))

    // The captured key reads back as the genuine ART value, so composer.changed(tagline) observes the change and
    // the LaunchedEffect re-launches. Null here is the silent freeze.
    assertEquals(
      "GETFIELD on a boundary carrier must resolve the genuine ART captured " +
        "value (not the null type-default) so LaunchedEffect(key) restarts",
      artSideKey,
      result,
    )
  }

  @Test
  fun interpreterWrittenCarrierFieldStillReadsFromInterpMap() {
    val carrierIc = carrierClass()
    val ct = ClassTable()
    ct.installNew(carrierIc)
    val si = StackInterpreter(ct, CapturingBridge())

    val carrier = InterpreterInstance(carrierIc)
    carrier.fields[FIELD] = "interp-written-value"
    val boundaryValue: Any = carrier.toArtProxy({ emptyList<Class<*>>() }) { _, _, _ -> null }

    val (host, method) = readCapturedFieldBody(carrierIc.internalName)
    ct.installNew(host)
    val result = si.interpret(host, method, arrayOf(boundaryValue))

    assertEquals(
      "an interpreter-written carrier field still resolves from the interp map",
      "interp-written-value",
      result,
    )
  }

  companion object {
    private const val FIELD = "captured_tagline"
  }
}
