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
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Handle
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.LineNumberNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TryCatchBlockNode
import org.objectweb.asm.tree.VarInsnNode

/**
 * **The code-token change set ([ClassTable.ComposableKeyDelta.codeChangedMethods]).**
 *
 * The code-token reload re-runs only the scopes that executed a method in this set, so a change it
 * misses is a stale screen under a reload that reports success. Each test names one shape of edit and
 * the one answer that is right for it; the oracle is the edit itself, never the table's own output.
 */
class CodeChangeSetTest {

  private companion object {
    const val OWNER = "com/example/CardKt"
    const val COMPOSER = "androidx/compose/runtime/Composer"
    const val CARD = "Card(Ljava/lang/String;Landroidx/compose/runtime/Composer;I)V"
    const val CARD_LAMBDA = "Card\$lambda\$0()Ljava/lang/String;"
    const val HELPER = "helper()I"
    const val GROUP_KEY = 1_234_567
    val CONCAT = Handle(
      Opcodes.H_INVOKESTATIC,
      "java/lang/invoke/StringConcatFactory",
      "makeConcatWithConstants",
      "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;" +
        "Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;",
      false,
    )
  }

  /**
   * A file facade with one keyed `@Composable` (`Card`), one keyless lambda body, one plain helper and a
   * `<clinit>`. Every parameter is one thing a user edit can move.
   */
  private fun card(
    literal: String = "title",
    template: String = "Hello \u0001",
    sourceInfo: String = "C(Card)12@345L6:Card.kt#abc",
    line: Int = 12,
    lambdaBody: String = "lambda",
    helperValue: Int = 1,
    clinitValue: Int = 7,
    trace: String = "com.example.Card (Card.kt:12)",
    extraMethod: Boolean = false,
    interfaces: Array<String>? = null,
  ): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", interfaces)
    cw.visitSource("Card.kt", null)
    cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "X", "I", null, null).visitEnd()
    cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null).apply {
      visitCode()
      visitLdcInsn(clinitValue)
      visitFieldInsn(Opcodes.PUTSTATIC, OWNER, "X", "I")
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "Card", CARD.removePrefix("Card"), null, null).apply {
      visitAnnotation("Landroidx/compose/runtime/internal/FunctionKeyMeta;", false).apply {
        visit("key", GROUP_KEY)
        visitEnd()
      }
      visitCode()
      val start = Label()
      visitLabel(start)
      visitLineNumber(line, start)
      visitVarInsn(Opcodes.ALOAD, 1)
      visitLdcInsn(GROUP_KEY)
      visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startRestartGroup", "(I)L$COMPOSER;", true)
      visitVarInsn(Opcodes.ASTORE, 1)
      visitVarInsn(Opcodes.ALOAD, 1)
      visitLdcInsn(sourceInfo)
      visitMethodInsn(
        Opcodes.INVOKESTATIC,
        "androidx/compose/runtime/ComposerKt",
        "sourceInformation",
        "(L$COMPOSER;Ljava/lang/String;)V",
        false,
      )
      visitLdcInsn(GROUP_KEY)
      visitInsn(Opcodes.ICONST_M1)
      visitInsn(Opcodes.ICONST_M1)
      visitLdcInsn(trace)
      visitMethodInsn(
        Opcodes.INVOKESTATIC,
        "androidx/compose/runtime/ComposerKt",
        "traceEventStart",
        "(IIILjava/lang/String;)V",
        false,
      )
      visitLdcInsn(literal)
      visitInsn(Opcodes.POP)
      visitVarInsn(Opcodes.ALOAD, 0)
      visitInvokeDynamicInsn("makeConcatWithConstants", "(Ljava/lang/String;)Ljava/lang/String;", CONCAT, template)
      visitInsn(Opcodes.POP)
      visitVarInsn(Opcodes.ALOAD, 1)
      visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endRestartGroup", "()Ljava/lang/Object;", true)
      visitInsn(Opcodes.POP)
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitMethod(
      Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC or Opcodes.ACC_SYNTHETIC,
      "Card\$lambda\$0",
      "()Ljava/lang/String;",
      null,
      null,
    ).apply {
      visitCode()
      visitLdcInsn(lambdaBody)
      visitInsn(Opcodes.ARETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "helper", "()I", null, null).apply {
      visitCode()
      visitLdcInsn(helperValue)
      visitInsn(Opcodes.IRETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    if (extraMethod) {
      cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "extra", "()V", null, null).apply {
        visitCode()
        visitInsn(Opcodes.RETURN)
        visitMaxs(0, 0)
        visitEnd()
      }
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun swap(installed: ByteArray, pushed: ByteArray): ClassTable.ComposableKeyDelta {
    val table = ClassTable().apply {
      setArtClassProbe { _ -> false }
      setBaselineBytesProbe { n -> if (n == OWNER) installed else null }
      installNewFromBytecode(installed)
    }
    return table.swapAndCollectComposableKeyDelta(pushed)
  }

  @Test
  fun `a push of the bytes the app already runs changes no code`() {
    assertEquals(emptySet<String>(), swap(card(), card()).codeChangedMethods)
  }

  @Test
  fun `a keyed body edit names that method and none of its siblings`() {
    assertEquals(setOf(CARD), swap(card(), card(literal = "subtitle")).codeChangedMethods)
  }

  @Test
  fun `a keyless lambda body and a plain helper are named too`() {
    assertEquals(setOf(CARD_LAMBDA), swap(card(), card(lambdaBody = "edited")).codeChangedMethods)
    assertEquals(setOf(HELPER), swap(card(), card(helperValue = 2)).codeChangedMethods)
  }

  @Test
  fun `a string template's text is a body edit to the fingerprint and to the exact comparison`() {
    val delta = swap(card(), card(template = "Hi \u0001"))
    // A template's text lives in the invokedynamic's bootstrap arguments, not its name, descriptor or bootstrap
    // method. A fingerprint that skips them reports "every keyed body same" for an edited template and nothing
    // reloads, so the fingerprint hashes the String and number bootstrap arguments ([ClassTable.bootstrapConstants]).
    assertEquals(listOf(GROUP_KEY), delta.bodyChangedKeys)
    assertEquals(setOf(CARD), delta.codeChangedMethods)
  }

  @Test
  fun `a sourceInformation offset or a line number moving is not a code change`() {
    val shifted = swap(card(), card(sourceInfo = "C(Card)14@402L6:Card.kt#abc"))
    // The fingerprint is exact and calls this an edit; every composable below an edit gets one.
    assertEquals(listOf(GROUP_KEY), shifted.bodyChangedKeys)
    assertEquals(emptySet<String>(), shifted.codeChangedMethods)
    assertEquals(emptySet<String>(), swap(card(), card(line = 40)).codeChangedMethods)
  }

  @Test
  fun `a traceEventStart line moving is not a code change`() {
    assertEquals(emptySet<String>(), swap(card(), card(trace = "com.example.Card (Card.kt:40)")).codeChangedMethods)
  }

  @Test
  fun `added and removed methods and new supertypes are reported, for the whole-tree pass they need`() {
    val added = swap(card(), card(extraMethod = true))
    assertEquals(setOf("extra()V"), added.codeAddedMethods)
    assertEquals(emptySet<String>(), added.codeRemovedMethods)
    val removed = swap(card(extraMethod = true), card())
    assertEquals(setOf("extra()V"), removed.codeRemovedMethods)
    assertEquals(emptySet<String>(), removed.codeAddedMethods)
    assertFalse(swap(card(), card(literal = "x")).superTypesChanged)
    assertTrue(swap(card(), card(interfaces = arrayOf("java/io/Serializable"))).superTypesChanged)
  }

  @Test
  fun `a static initializer edit is left out, for the whole-tree pass it triggers`() {
    val delta = swap(card(), card(clinitValue = 8))
    assertEquals(emptySet<String>(), delta.codeChangedMethods)
    assertEquals(setOf(OWNER), delta.staticInitChangedClasses)
  }

  @Test
  fun `a class that ran from the install-time DEX until this push is reported as first interpreted`() {
    val table = ClassTable().apply {
      setArtClassProbe { true }
      setBaselineBytesProbe { null }
    }
    val delta = table.swapAndCollectComposableKeyDelta(card(literal = "edited"))
    assertTrue(delta.installed)
    assertTrue(delta.firstInterpreted)
    assertFalse(swap(card(), card(literal = "edited")).firstInterpreted)
  }

  // ── sameCode, against the shapes a hash or a heuristic gets wrong ────────────────────────────

  private fun method(vararg insns: org.objectweb.asm.tree.AbstractInsnNode): MethodNode =
    MethodNode(Opcodes.ACC_STATIC, "m", "()V", null, null).apply { insns.forEach { instructions.add(it) } }

  @Test
  fun `two constants with one hashCode are different code`() {
    assertEquals("Aa".hashCode(), "BB".hashCode())
    assertFalse(ClassTable.sameCode(method(LdcInsnNode("Aa"), InsnNode(Opcodes.POP)), method(LdcInsnNode("BB"), InsnNode(Opcodes.POP))))
  }

  @Test
  fun `a user string is never masked as sourceInformation`() {
    // `sourceInformationMarkerEnd` takes no String: the string before it is the user's.
    fun body(text: String) = method(
      LdcInsnNode(text),
      MethodInsnNode(
        Opcodes.INVOKESTATIC,
        "androidx/compose/runtime/ComposerKt",
        "sourceInformationMarkerEnd",
        "(Landroidx/compose/runtime/Composer;)V",
        false,
      ),
    )
    assertFalse(ClassTable.sameCode(body("Hello"), body("Bye")))
  }

  @Test
  fun `a changed catch type or jump target is different code, a moved line number is not`() {
    fun guarded(type: String): MethodNode {
      val start = LabelNode()
      val end = LabelNode()
      val handler = LabelNode()
      return method(start, InsnNode(Opcodes.NOP), end, InsnNode(Opcodes.RETURN), handler, InsnNode(Opcodes.ATHROW))
        .apply { tryCatchBlocks.add(TryCatchBlockNode(start, end, handler, type)) }
    }
    assertTrue(ClassTable.sameCode(guarded("java/io/IOException"), guarded("java/io/IOException")))
    assertFalse(ClassTable.sameCode(guarded("java/io/IOException"), guarded("java/lang/Exception")))

    fun jumping(toFirst: Boolean): MethodNode {
      val a = LabelNode()
      val b = LabelNode()
      return method(VarInsnNode(Opcodes.ILOAD, 0), JumpInsnNode(Opcodes.IFEQ, if (toFirst) a else b), a, InsnNode(Opcodes.NOP), b, InsnNode(Opcodes.RETURN))
    }
    assertFalse(ClassTable.sameCode(jumping(true), jumping(false)))

    fun lined(line: Int): MethodNode {
      val l = LabelNode()
      return method(l, LineNumberNode(line, l), InsnNode(Opcodes.RETURN))
    }
    assertTrue(ClassTable.sameCode(lined(3), lined(30)))
  }

  @Test
  fun `a method key splits at the descriptor's parenthesis, even when the name has one`() {
    assertEquals(CodeKey(OWNER, "Card", "(I)V"), CodeKey.of(OWNER, "Card(I)V"))
    assertEquals(CodeKey(OWNER, "test (case)", "()V"), CodeKey.of(OWNER, "test (case)()V"))
  }
}
