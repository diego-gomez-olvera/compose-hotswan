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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode

/**
 * A newly added top-level `data class` with an `@JvmInline value class` member (for example
 * `data class Badge(label: String, accent: Color, rank: Int = 0)`, where `Color` erases to `J`),
 * constructed at a defaulted-arg call site inside a hot-reloaded `@Composable`, must resolve its
 * constructor helper; a miss throws `interp <init>: … not in methodTable` and the recomposed
 * subtree is dropped.
 *
 * `InlineClassLowering` emits, in addition to the usual masked `$default` constructor
 * `<init>(String,J,I,I,DefaultConstructorMarker)V`, a value-class synthetic `$default` constructor
 * with the bitmask parameter erased: `<init>(String,J,I,DefaultConstructorMarker)V`. A defaulted-arg
 * call site lowers to this no-mask constructor, so the compiler emits three `hotswanInit` helper
 * shapes: primary `(self,String,J,I)`, masked `(self,String,J,I,I,Marker)`, and MARKER_ONLY
 * `(self,String,J,I,Marker)`, each post-`InlineClassLowering`-mangled to `hotswanInit-<hash>`. This
 * test pins the runtime contract: `findDeclaredMethod` resolves each constructor call-site shape to
 * its helper.
 */
class ValueClassDefaultCtorHelperResolutionTest {

  private val owner = "com/example/ArcadeBadge"

  /**
   * The `_INTERP` sibling shape the compiler emits, post-`InlineClassLowering` name+param mangle
   * (value-class `Color` params erased to `J`):
   *  - primary:      `hotswanInit-9LQNqLg(self, String, long, int)`
   *  - masked $def:  `hotswanInit-FNF3uiM(self, String, long, int, int, Marker)`
   *  - MARKER_ONLY:  `hotswanInit-Zz0maskl(self, String, long, int, Marker)`
   */
  private fun fixedSibling(): InterpretedClass {
    fun helper(mangled: String, desc: String) = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
      mangled,
      desc,
      null,
      null,
    )
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = owner
      superName = "java/lang/Object"
      methods.add(helper("hotswanInit-9LQNqLg", "(L$owner;Ljava/lang/String;JI)V"))
      methods.add(
        helper(
          "hotswanInit-FNF3uiM",
          "(L$owner;Ljava/lang/String;JIILkotlin/jvm/internal/DefaultConstructorMarker;)V",
        ),
      )
      methods.add(
        helper(
          "hotswanInit-Zz0maskl",
          "(L$owner;Ljava/lang/String;JILkotlin/jvm/internal/DefaultConstructorMarker;)V",
        ),
      )
    }
    return InterpretedClass(cn).also { it.absentFromArt = false }
  }

  /** The methodTable shape with no MARKER_ONLY helper. */
  private fun preFixSibling(): InterpretedClass {
    val ic = fixedSibling()
    val tbl = HashMap(ic.methodTable)
    tbl.remove("hotswanInit-Zz0maskl(L$owner;Ljava/lang/String;JILkotlin/jvm/internal/DefaultConstructorMarker;)V")
    ic.replaceMethodTable(tbl)
    return ic
  }

  /**
   * Lookup key the runtime builds in `StackInterpreter.invokeWithReceiver`:
   * `CTOR_STATIC_HELPER_NAME + "(L" + owner + ";" + node.desc.removePrefix("(")`.
   */
  private fun runtimeKey(ctorDesc: String) =
    "hotswanInit(L$owner;" + ctorDesc.removePrefix("(")

  @Test fun `primary ctor call site resolves to the mangled primary helper`() {
    val ic = fixedSibling()
    val n = ic.findDeclaredMethod(runtimeKey("(Ljava/lang/String;JI)V"))
    assertNotNull("primary ctor must resolve to hotswanInit-9LQNqLg", n)
    assertSame(ic.methodTable["hotswanInit-9LQNqLg(L$owner;Ljava/lang/String;JI)V"], n)
  }

  @Test fun `masked default-args ctor call site resolves to the masked helper`() {
    val ic = fixedSibling()
    val n = ic.findDeclaredMethod(
      runtimeKey("(Ljava/lang/String;JIILkotlin/jvm/internal/DefaultConstructorMarker;)V"),
    )
    assertNotNull("masked \$default ctor must resolve to hotswanInit-FNF3uiM", n)
    assertSame(
      ic.methodTable[
        "hotswanInit-FNF3uiM(L$owner;Ljava/lang/String;JIILkotlin/jvm/internal/DefaultConstructorMarker;)V",
      ],
      n,
    )
  }

  @Test fun `value-class synthetic no-mask default ctor call site resolves to the MARKER_ONLY helper`() {
    val ic = fixedSibling()
    // The call-site descriptor that throws "not in methodTable" without the MARKER_ONLY helper.
    val n = ic.findDeclaredMethod(
      runtimeKey("(Ljava/lang/String;JILkotlin/jvm/internal/DefaultConstructorMarker;)V"),
    )
    assertNotNull(
      "value-class no-mask \$default ctor MUST resolve to the MARKER_ONLY hotswanInit helper",
      n,
    )
    assertSame(
      ic.methodTable[
        "hotswanInit-Zz0maskl(L$owner;Ljava/lang/String;JILkotlin/jvm/internal/DefaultConstructorMarker;)V",
      ],
      n,
    )
  }

  // ─── End-to-end: the InterpreterInstance carrier path ──
  //
  // A brand-new top-level `data class` the AGP transform never saw is absent
  // from ART, so `NEW` allocates an [InterpreterInstance] carrier. The masked
  // `$default` ctor call site (`HsCtorProbe("x", Color(…))`, `rank` defaulted)
  // is `INVOKESPECIAL <init>(String,J,I,I,DefaultConstructorMarker)V`, which
  // reaches the `receiver is InterpreterInstance` branch. The sibling has no
  // `<init>`, so that branch must redirect to the `hotswanInit-<hash>` helper.
  // This test drives the full NEW + INVOKESPECIAL + GETFIELD bytecode and
  // asserts the carrier is constructed (no throw, field populated by the
  // helper body).

  private fun siblingWithMaskedHelperBody(): InterpretedClass {
    // hotswanInit-FNF3uiM(self, label, accent, rank, $mask, $marker):
    //   self.label = label   (PUTFIELD lands in the carrier's `fields` map)
    val helper = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
      "hotswanInit-FNF3uiM",
      "(L$owner;Ljava/lang/String;JIILkotlin/jvm/internal/DefaultConstructorMarker;)V",
      null,
      null,
    )
    helper.instructions.add(VarInsnNode(Opcodes.ALOAD, 0)) // self
    helper.instructions.add(VarInsnNode(Opcodes.ALOAD, 1)) // label
    helper.instructions.add(
      FieldInsnNode(Opcodes.PUTFIELD, owner, "label", "Ljava/lang/String;"),
    )
    helper.instructions.add(InsnNode(Opcodes.RETURN))
    helper.maxStack = 2
    helper.maxLocals = 8 // self,label,accent(J=2 slots),rank,mask,marker
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = owner
      superName = "java/lang/Object"
      methods.add(helper)
    }
    // absentFromArt=true → `NEW` allocates an InterpreterInstance carrier.
    return InterpretedClass(cn).also { it.absentFromArt = true }
  }

  /**
   * static `build()`:  `NEW owner; DUP; "x"; lconst0; iconst0; iconst0;
   * aconst_null; INVOKESPECIAL owner.<init>(String,J,I,I,Marker)V;
   * GETFIELD label; ARETURN`: exactly the masked `$default` lowering.
   */
  private fun maskedDefaultCtorDriver(): Pair<InterpretedClass, MethodNode> {
    val m = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "build",
      "()Ljava/lang/String;",
      null,
      null,
    )
    m.instructions.add(TypeInsnNode(Opcodes.NEW, owner))
    m.instructions.add(InsnNode(Opcodes.DUP))
    m.instructions.add(LdcInsnNode("HS-CTOR-PROBE-OK"))
    m.instructions.add(InsnNode(Opcodes.LCONST_0)) // accent: Color erased to J
    m.instructions.add(InsnNode(Opcodes.ICONST_0)) // rank
    m.instructions.add(InsnNode(Opcodes.ICONST_0)) // $mask
    m.instructions.add(InsnNode(Opcodes.ACONST_NULL)) // $marker
    m.instructions.add(
      MethodInsnNode(
        Opcodes.INVOKESPECIAL,
        owner,
        "<init>",
        "(Ljava/lang/String;JIILkotlin/jvm/internal/DefaultConstructorMarker;)V",
        false,
      ),
    )
    m.instructions.add(
      FieldInsnNode(Opcodes.GETFIELD, owner, "label", "Ljava/lang/String;"),
    )
    m.instructions.add(InsnNode(Opcodes.ARETURN))
    m.maxStack = 9 // NEW,DUP,String,(J=2),I,I,null at peak (long widens)
    m.maxLocals = 0
    val driver = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "synth/Driver"
      superName = "java/lang/Object"
      methods.add(m)
    }
    return InterpretedClass(driver) to m
  }

  @Test fun `new data-class carrier ctor (masked default) constructs via hotswanInit helper — no 'not in methodTable'`() {
    val sibling = siblingWithMaskedHelperBody()
    val (driverIc, build) = maskedDefaultCtorDriver()
    val ct = ClassTable().also {
      it.installNew(sibling)
      it.installNew(driverIc)
    }
    val interpreter = StackInterpreter(ct, StubArtBridge())

    // Resolves to hotswanInit-FNF3uiM, runs it against the carrier, and
    // returns the helper-set label instead of throwing "not in methodTable".
    val result = interpreter.interpret(driverIc, build, emptyArray())
    assertEquals(
      "carrier must be constructed via the hotswanInit helper (label set by its body)",
      "HS-CTOR-PROBE-OK",
      result,
    )
  }

  @Test fun `without the MARKER_ONLY helper the no-mask call site is unresolvable`() {
    val ic = preFixSibling()
    val n = ic.findDeclaredMethod(
      runtimeKey("(Ljava/lang/String;JILkotlin/jvm/internal/DefaultConstructorMarker;)V"),
    )
    // The runtime key (5 params) matches neither the 4-param primary nor the
    // 6-param masked helper → null → the "not in methodTable" throw.
    assertNull(
      "a sibling without the helper must NOT resolve the no-mask \$default ctor",
      n,
    )
  }
}
