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

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.MethodInsnNode

/**
 * A push that differs from the running body only in constants keeps the running body's group keys
 * ([ClassTable.keepGroupKeys]).
 *
 * The Compose compiler derives a group's key from its source start and end offsets, so lengthening a
 * literal moves the key of every group around and after it, and Compose then disposes those groups with
 * every slot under them. The fixture is a facade whose `Item` opens an outer replace group (the always-grouped crossinline item
 * body), a source-information marker and an inner group, plus a HotSwan literal and a Compose call with
 * its `$changed` / `$default`; [keyed] is a `key(x) { }` block, the movable group whose data key sits
 * between its key and the call. A real length change also moves the source strings and the literal key,
 * so the edits here move them too. The oracle is the push's own constants, never the table's output.
 */
class GroupKeyKeepTest {

  private companion object {
    const val OWNER = "com/example/ListKt"
    const val COMPOSER = "androidx/compose/runtime/Composer"
    const val ITEM = "Item(Landroidx/compose/runtime/Composer;I)V"
    const val HEADER = "Header(Landroidx/compose/runtime/Composer;I)V"
    const val ROW = "Row(Landroidx/compose/runtime/Composer;I)V"
    const val FOO_DESC = "(ILandroidx/compose/runtime/Composer;II)V"
    const val LITERAL_OWNER = "com/skydoves/compose/hotswan/interpreter/runtime/Interpreter"
    const val OUTER = 100_001
    const val INNER = 200_002
    const val MARKER = 300_003
    const val HEADER_KEY = 400_004
    const val ROW_KEY = 500_005
    const val ROW_GROUP = 600_006
    const val KEYED = "Keyed(Ljava/lang/Object;ZLandroidx/compose/runtime/Composer;I)V"
    const val MOVABLE = 700_007
  }

  /** What a `key(…)` block passes as its data key, each as the compiler emits it. */
  private enum class DataKey {
    /** `key(item.id)`: a property chain. */
    CHAIN,

    /** `key(5)`, and HotSwan's own call-site keys: a boxed constant. */
    BOXED,

    /** `key(item, 5)`: Compose joins the keys with `Composer.joinKey`. */
    JOINED,

    /** `key(session.title)` with a Java getter: kotlinc `dup`s the value to check it is not null. */
    PLATFORM,

    /** `key(run { val n = 5; n * 2L })`: an inlined block stores the user's constant; the key is a boxed long. */
    STORED,

    /** `key(if (flag) 5 else 60)`: the branches join before the value is boxed. */
    BRANCH,
  }

  @Before fun setUp() {
    System.setProperty("hotswan.keepGroupKeys", "true")
  }

  @After fun tearDown() {
    System.clearProperty("hotswan.keepGroupKeys")
  }

  private fun MethodVisitor.pushInt(v: Int) = when (v) {
    in -1..5 -> visitInsn(Opcodes.ICONST_0 + v)
    in Byte.MIN_VALUE..Byte.MAX_VALUE -> visitIntInsn(Opcodes.BIPUSH, v)
    in Short.MIN_VALUE..Short.MAX_VALUE -> visitIntInsn(Opcodes.SIPUSH, v)
    else -> visitLdcInsn(v)
  }

  /** The facade; each parameter is what the compiler would emit for one version of the source text. */
  private fun list(
    padding: Int = 8,
    outer: Int = OUTER,
    inner: Int = INNER,
    marker: Int = MARKER,
    header: Int = HEADER_KEY,
    rowGroup: Int = ROW_GROUP,
    sourceInfo: String = "C(Item)12@345L6:List.kt#abc",
    literalKey: String = "List.kt:345",
    fooArg: Int = 0,
    fooChanged: Int = 0,
    fooDefault: Int = 1,
    threshold: Int? = null,
    longThreshold: Long? = null,
    extraCall: Boolean = false,
    innerKeyFromLocal: Boolean = false,
    mask: Int = 6,
  ): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "Item", ITEM.removePrefix("Item"), null, null).apply {
      visitCode()
      visitVarInsn(Opcodes.ALOAD, 0)
      visitLdcInsn(outer)
      visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startReplaceGroup", "(I)V", true)
      visitVarInsn(Opcodes.ALOAD, 0)
      visitLdcInsn(marker)
      visitLdcInsn(sourceInfo)
      visitMethodInsn(
        Opcodes.INVOKESTATIC,
        "androidx/compose/runtime/ComposerKt",
        "sourceInformationMarkerStart",
        "(L$COMPOSER;ILjava/lang/String;)V",
        false,
      )
      // A HotSwan-wrapped literal: `Interpreter.literalInt("List.kt:345", 8)`.
      visitLdcInsn(literalKey)
      pushInt(padding)
      visitMethodInsn(Opcodes.INVOKESTATIC, LITERAL_OWNER, "literalInt", "(Ljava/lang/String;I)I", false)
      visitInsn(Opcodes.POP)
      // What Compose emits to test its `$changed` mask: `$changed and 6`.
      visitVarInsn(Opcodes.ILOAD, 1)
      pushInt(mask)
      visitInsn(Opcodes.IAND)
      visitInsn(Opcodes.POP)
      if (threshold != null) {
        // A user's `if ($changed > threshold)`.
        val skip = Label()
        visitVarInsn(Opcodes.ILOAD, 1)
        pushInt(threshold)
        visitJumpInsn(Opcodes.IF_ICMPLE, skip)
        visitInsn(Opcodes.NOP)
        visitLabel(skip)
      }
      if (longThreshold != null) {
        visitInsn(Opcodes.LCONST_1)
        visitLdcInsn(longThreshold)
        visitInsn(Opcodes.LCMP)
        visitInsn(Opcodes.POP)
      }
      // A Compose call: `Foo(count = fooArg, $composer, $changed, $default)`.
      pushInt(fooArg)
      visitVarInsn(Opcodes.ALOAD, 0)
      pushInt(fooChanged)
      pushInt(fooDefault)
      visitMethodInsn(Opcodes.INVOKESTATIC, OWNER, "Foo", FOO_DESC, false)
      visitVarInsn(Opcodes.ALOAD, 0)
      if (innerKeyFromLocal) visitVarInsn(Opcodes.ILOAD, 1) else visitLdcInsn(inner)
      visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startReplaceGroup", "(I)V", true)
      visitVarInsn(Opcodes.ALOAD, 0)
      visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endReplaceGroup", "()V", true)
      if (extraCall) {
        visitMethodInsn(Opcodes.INVOKESTATIC, OWNER, "helper", "()I", false)
        visitInsn(Opcodes.POP)
      }
      visitVarInsn(Opcodes.ALOAD, 0)
      visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endReplaceGroup", "()V", true)
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    // A sibling the edit does not touch, whose only change is a key that moved with the file's text.
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "Header", HEADER.removePrefix("Header"), null, null).apply {
      visitCode()
      visitVarInsn(Opcodes.ALOAD, 0)
      visitLdcInsn(header)
      visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startReplaceGroup", "(I)V", true)
      visitVarInsn(Opcodes.ALOAD, 0)
      visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endReplaceGroup", "()V", true)
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    // A restartable composable, so the slot-walk admission check runs on a body whose keys were kept.
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "Row", ROW.removePrefix("Row"), null, null).apply {
      visitAnnotation("Landroidx/compose/runtime/internal/FunctionKeyMeta;", false).apply {
        visit("key", ROW_KEY)
        visitEnd()
      }
      visitCode()
      visitVarInsn(Opcodes.ALOAD, 0)
      visitLdcInsn(ROW_KEY)
      visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startRestartGroup", "(I)L$COMPOSER;", true)
      visitVarInsn(Opcodes.ASTORE, 0)
      visitVarInsn(Opcodes.ALOAD, 0)
      visitLdcInsn(rowGroup)
      visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startReplaceGroup", "(I)V", true)
      visitLdcInsn(literalKey + "#row")
      pushInt(padding)
      visitMethodInsn(Opcodes.INVOKESTATIC, LITERAL_OWNER, "literalInt", "(Ljava/lang/String;I)I", false)
      visitInsn(Opcodes.POP)
      visitVarInsn(Opcodes.ALOAD, 0)
      visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endReplaceGroup", "()V", true)
      visitVarInsn(Opcodes.ALOAD, 0)
      visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endRestartGroup", "()Landroidx/compose/runtime/ScopeUpdateScope;", true)
      visitInsn(Opcodes.POP)
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "Foo", FOO_DESC, null, null).apply {
      visitCode()
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "helper", "()I", null, null).apply {
      visitCode()
      visitInsn(Opcodes.ICONST_1)
      visitInsn(Opcodes.IRETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** A facade whose `Keyed(item, flag)` is `key(<dataKey>) { <literal> }`; [data] is the data key's constant. */
  private fun keyed(dataKey: DataKey, movable: Int = MOVABLE, data: Int = 5, padding: Int = 208): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "Keyed", KEYED.removePrefix("Keyed"), null, null).apply {
      visitCode()
      visitVarInsn(Opcodes.ALOAD, 2)
      visitLdcInsn(movable)
      fun boxed() = visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
      when (dataKey) {
        DataKey.CHAIN -> {
          visitVarInsn(Opcodes.ALOAD, 0)
          visitTypeInsn(Opcodes.CHECKCAST, "com/example/Session")
          visitMethodInsn(Opcodes.INVOKEVIRTUAL, "com/example/Session", "getId", "()Ljava/lang/String;", false)
        }
        DataKey.BOXED -> {
          pushInt(data)
          boxed()
        }
        DataKey.JOINED -> {
          visitVarInsn(Opcodes.ALOAD, 2)
          visitVarInsn(Opcodes.ALOAD, 0)
          pushInt(data)
          boxed()
          visitMethodInsn(
            Opcodes.INVOKEINTERFACE,
            COMPOSER,
            "joinKey",
            "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
            true,
          )
        }
        DataKey.PLATFORM -> {
          visitVarInsn(Opcodes.ALOAD, 0)
          visitTypeInsn(Opcodes.CHECKCAST, "com/example/JavaSession")
          visitMethodInsn(Opcodes.INVOKEVIRTUAL, "com/example/JavaSession", "getTitle", "()Ljava/lang/String;", false)
          visitInsn(Opcodes.DUP)
          visitLdcInsn("getTitle(...)")
          visitMethodInsn(
            Opcodes.INVOKESTATIC,
            "kotlin/jvm/internal/Intrinsics",
            "checkNotNullExpressionValue",
            "(Ljava/lang/Object;Ljava/lang/String;)V",
            false,
          )
        }
        DataKey.STORED -> {
          pushInt(data)
          visitVarInsn(Opcodes.ISTORE, 4)
          visitVarInsn(Opcodes.ILOAD, 4)
          visitInsn(Opcodes.I2L)
          visitLdcInsn(2L)
          visitInsn(Opcodes.LMUL)
          visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false)
        }
        DataKey.BRANCH -> {
          val other = Label()
          val join = Label()
          visitVarInsn(Opcodes.ILOAD, 1)
          visitJumpInsn(Opcodes.IFEQ, other)
          pushInt(data)
          visitJumpInsn(Opcodes.GOTO, join)
          visitLabel(other)
          pushInt(60)
          visitLabel(join)
          boxed()
        }
      }
      visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startMovableGroup", "(ILjava/lang/Object;)V", true)
      visitLdcInsn("List.kt:400")
      pushInt(padding)
      visitMethodInsn(Opcodes.INVOKESTATIC, LITERAL_OWNER, "literalInt", "(Ljava/lang/String;I)I", false)
      visitInsn(Opcodes.POP)
      visitVarInsn(Opcodes.ALOAD, 2)
      visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endMovableGroup", "()V", true)
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun installed(apk: ByteArray): ClassTable = ClassTable().apply {
    setArtClassProbe { _ -> false }
    setBaselineBytesProbe { n -> if (n == OWNER) apk else null }
    installNewFromBytecode(apk)
  }

  private class Swapped(val table: ClassTable, val delta: ClassTable.ComposableKeyDelta)

  private fun swap(installed: ByteArray, pushed: ByteArray): Swapped {
    val table = installed(installed)
    return Swapped(table, table.swapAndCollectComposableKeyDelta(pushed))
  }

  private fun method(table: ClassTable, key: String) = table.findInterpretedClass(OWNER)!!.methodTable.getValue(key)

  private fun realBefore(insn: AbstractInsnNode): AbstractInsnNode {
    var p = insn.previous
    while (p.opcode < 0) p = p.previous
    return p
  }

  private fun intOf(insn: AbstractInsnNode): Int? = when {
    insn.opcode in Opcodes.ICONST_M1..Opcodes.ICONST_5 -> insn.opcode - Opcodes.ICONST_0
    insn is org.objectweb.asm.tree.IntInsnNode -> insn.operand
    insn is org.objectweb.asm.tree.LdcInsnNode -> insn.cst as? Int
    else -> null
  }

  /** The keys the installed method now opens its replace groups and marker with, in order (-1: not a constant). */
  private fun keysOf(table: ClassTable, key: String): List<Int> =
    method(table, key).instructions.toArray().filterIsInstance<MethodInsnNode>()
      .filter { it.name == "startReplaceGroup" || it.name == "sourceInformationMarkerStart" }
      .map { call ->
        var p = realBefore(call)
        if (call.name == "sourceInformationMarkerStart") p = realBefore(p)
        intOf(p) ?: -1
      }

  private fun keysOf(s: Swapped, key: String) = keysOf(s.table, key)

  /** The literal the installed `Item` passes to `literalInt`. */
  private fun paddingOf(s: Swapped): Int {
    val call = method(s.table, ITEM).instructions.toArray().filterIsInstance<MethodInsnNode>().first { it.name == "literalInt" }
    return intOf(realBefore(call))!!
  }

  /** Every int constant the installed `Keyed` pushes, in order. */
  private fun intsOfKeyed(s: Swapped): List<Int> = method(s.table, KEYED).instructions.toArray().mapNotNull { intOf(it) }

  /** The key the installed `Keyed` opens its movable group with: the fixture's only constant near [MOVABLE]. */
  private fun movableKeyOf(s: Swapped): Int = intsOfKeyed(s).single { it in MOVABLE..MOVABLE + 1_000 }

  /** The data key's constants in the installed `Keyed` (the fixture keeps them below 100). */
  private fun dataOf(s: Swapped): List<Int> = intsOfKeyed(s).filter { it in 0..99 }

  /** The literal the installed `Keyed` passes to `literalInt` (the fixture keeps it in the 200s). */
  private fun keyedPaddingOf(s: Swapped): Int = intsOfKeyed(s).single { it in 200..299 }

  @Test
  fun `a longer literal keeps the running body's keys and still applies the literal`() {
    // `8.dp` to `20.dp`, as the compiler emits it: the outer group and the marker contain the edit (end
    // moved), the inner group starts after it (start and end moved), and the source string and HotSwan's
    // literal key moved too.
    val s = swap(
      list(),
      list(
        padding = 20,
        outer = OUTER + 31,
        marker = MARKER + 1,
        inner = INNER + 992,
        sourceInfo = "C(Item)12@345L7:List.kt#abc",
        literalKey = "List.kt:346",
      ),
    )
    assertEquals(listOf(OUTER, MARKER, INNER), keysOf(s, ITEM))
    assertEquals("the edit itself still lands", 20, paddingOf(s))
  }

  @Test
  fun `a different push kind for the same constant is still a constant`() {
    val s = swap(list(), list(padding = 300, outer = OUTER + 62))
    assertEquals(listOf(OUTER, MARKER, INNER), keysOf(s, ITEM))
    assertEquals(300, paddingOf(s))
  }

  @Test
  fun `a body that changed more than constants keeps the compiler's keys`() {
    val s = swap(list(), list(outer = OUTER + 31, extraCall = true))
    assertEquals(listOf(OUTER + 31, MARKER, INNER), keysOf(s, ITEM))
  }

  @Test
  fun `a call that turns a default argument into an explicit one keeps the compiler's keys`() {
    // `Foo()` to `Foo(count = 3)`: the placeholder, `$changed` and `$default` all change, and with them
    // the `changed` calls the callee makes inside the group whose key would be kept.
    val s = swap(list(), list(outer = OUTER + 31, fooArg = 3, fooChanged = 6, fooDefault = 0))
    assertEquals(listOf(OUTER + 31, MARKER, INNER), keysOf(s, ITEM))
  }

  @Test
  fun `a call whose argument value changes under the same masks keeps the running keys`() {
    val s = swap(
      list(fooArg = 3, fooChanged = 6, fooDefault = 0),
      list(outer = OUTER + 31, fooArg = 30, fooChanged = 6, fooDefault = 0),
    )
    assertEquals(listOf(OUTER, MARKER, INNER), keysOf(s, ITEM))
  }

  @Test
  fun `a constant that feeds a mask test or a comparison keeps the compiler's keys`() {
    // A different `$changed` mask can run a different set of `changed` calls inside the kept group.
    assertEquals(listOf(OUTER + 31, MARKER, INNER), keysOf(swap(list(), list(outer = OUTER + 31, mask = 14)), ITEM))
    // A user's `if (x > 8)` to `20`, and the same with a `long`.
    assertEquals(
      listOf(OUTER + 31, MARKER, INNER),
      keysOf(swap(list(threshold = 8), list(outer = OUTER + 31, threshold = 20)), ITEM),
    )
    assertEquals(
      listOf(OUTER + 31, MARKER, INNER),
      keysOf(swap(list(longThreshold = 8L), list(outer = OUTER + 31, longThreshold = 20L)), ITEM),
    )
  }

  @Test
  fun `a key loaded from a local is left alone, and the constant keys beside it are kept`() {
    // A local load where the running body pushed a constant is a different shape: nothing is kept.
    val s = swap(list(), list(outer = OUTER + 31, innerKeyFromLocal = true))
    assertEquals(listOf(OUTER + 31, MARKER, -1), keysOf(s, ITEM))
    // Both load it: the bodies match, the constant keys are kept, the loaded one is not touched.
    val t = swap(list(innerKeyFromLocal = true), list(outer = OUTER + 31, innerKeyFromLocal = true))
    assertEquals(listOf(OUTER, MARKER, -1), keysOf(t, ITEM))
  }

  @Test
  fun `a same-length edit changes nothing it did not already`() {
    val s = swap(list(), list(padding = 9))
    assertEquals(listOf(OUTER, MARKER, INNER), keysOf(s, ITEM))
    assertEquals(9, paddingOf(s))
  }

  @Test
  fun `a second push compares against the session body and keeps the same keys`() {
    val table = installed(list())
    table.swapAndCollectComposableKeyDelta(list(padding = 20, outer = OUTER + 31, inner = INNER + 992))
    // The compiler's keys for the third text, against a running body whose keys were kept from the first.
    table.swapAndCollectComposableKeyDelta(list(padding = 300, outer = OUTER + 62, inner = INNER + 1984))
    assertEquals(listOf(OUTER, MARKER, INNER), keysOf(table, ITEM))
  }

  @Test
  fun `a restartable composable passes admission with its kept keys and its edit applied`() {
    val s = swap(list(), list(padding = 20, rowGroup = ROW_GROUP + 31, literalKey = "List.kt:346"))
    assertEquals(listOf(ROW_GROUP), keysOf(s, ROW))
    assertTrue("the literal moved, so Row is still a code change: ${s.delta.codeChangedMethods}", ROW in s.delta.codeChangedMethods)
  }

  @Test
  fun `a sibling whose only change was a moved key is no longer a code change`() {
    val s = swap(list(), list(padding = 20, outer = OUTER + 31, header = HEADER_KEY + 1))
    assertEquals(listOf(HEADER_KEY), keysOf(s, HEADER))
    // `Item` still changed (its literal), `Header` did not: the code tokens re-run only what runs differently.
    assertTrue(ITEM in s.delta.codeChangedMethods)
    assertTrue(HEADER !in s.delta.codeChangedMethods)
  }

  @Test
  fun `switched off, the compiler's keys are installed as pushed`() {
    System.setProperty("hotswan.keepGroupKeys", "false")
    val s = swap(list(), list(padding = 20, outer = OUTER + 31, marker = MARKER + 1, inner = INNER + 992))
    assertEquals(listOf(OUTER + 31, MARKER + 1, INNER + 992), keysOf(s, ITEM))
    assertTrue(ITEM in s.delta.codeChangedMethods)
  }

  @Test
  fun `on a desktop JVM it is on unless switched off`() {
    System.clearProperty("hotswan.keepGroupKeys")
    assertEquals(listOf(OUTER, MARKER, INNER), keysOf(swap(list(), list(padding = 20, outer = OUTER + 31)), ITEM))
    System.setProperty("hotswan.keepGroupKeys", "false")
    assertEquals(listOf(OUTER + 31, MARKER, INNER), keysOf(swap(list(), list(padding = 20, outer = OUTER + 31)), ITEM))
  }

  @Test
  fun `a key block keeps its running key over a data key read from a property chain`() {
    // `key(item.id) { … }` with `8.dp` to `20.dp` inside: the block's end moved, and with it its key.
    val s = swap(keyed(DataKey.CHAIN), keyed(DataKey.CHAIN, movable = MOVABLE + 31, padding = 220))
    assertEquals(MOVABLE, movableKeyOf(s))
    assertEquals("the edit itself still lands", 220, keyedPaddingOf(s))
  }

  @Test
  fun `a boxed data key that changed is applied, and only the group key beside it is kept`() {
    // `key(5)` to `key(7)` along with a moved block key. Two instructions back from the call is the data
    // key's constant, so only a walk over the data key tells the two apart.
    val s = swap(keyed(DataKey.BOXED), keyed(DataKey.BOXED, movable = MOVABLE + 31, data = 7))
    assertEquals(MOVABLE, movableKeyOf(s))
    assertEquals(listOf(7), dataOf(s))
  }

  @Test
  fun `a joined data key is walked over too`() {
    // `aload $composer; <a>; <b>; invokeinterface joinKey` between the group key and the call.
    val s = swap(keyed(DataKey.JOINED), keyed(DataKey.JOINED, movable = MOVABLE + 31, data = 7))
    assertEquals(MOVABLE, movableKeyOf(s))
    assertEquals(listOf(7), dataOf(s))
  }

  @Test
  fun `a data key checked for null in place is walked over too`() {
    // `dup; ldc; invokestatic checkNotNullExpressionValue` between the group key and the call.
    val s = swap(keyed(DataKey.PLATFORM), keyed(DataKey.PLATFORM, movable = MOVABLE + 31, padding = 220))
    assertEquals(MOVABLE, movableKeyOf(s))
    assertEquals(220, keyedPaddingOf(s))
  }

  @Test
  fun `a constant the data key stores first is the user's edit, not the group key`() {
    // `val n = 5` to `7` inside the key, with the block's key moved: a walk that miscounts the store lands on
    // the user's constant and puts the old one back.
    val s = swap(keyed(DataKey.STORED), keyed(DataKey.STORED, movable = MOVABLE + 31, data = 7))
    assertEquals(MOVABLE, movableKeyOf(s))
    assertEquals(listOf(7), dataOf(s))
  }

  @Test
  fun `a data key picked by a branch keeps the compiler's key and the edited value`() {
    // The value is boxed after the branches join, so a walk that went on past the `goto` would take the
    // first branch's constant for the group key and put the old one back.
    val s = swap(keyed(DataKey.BRANCH), keyed(DataKey.BRANCH, movable = MOVABLE + 31, data = 7))
    assertEquals(MOVABLE + 31, movableKeyOf(s))
    assertEquals(listOf(7, 60), dataOf(s))
  }
}
