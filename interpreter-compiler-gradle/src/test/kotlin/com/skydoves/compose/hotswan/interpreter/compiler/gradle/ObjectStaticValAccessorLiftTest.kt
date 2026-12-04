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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.asm.ClassFileAsmUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode

/**
 * A `val` edit inside an instrumented `object` must reach its readers.
 *
 * `mergeStaticInitState` lifts `<clinit>`, the statics it writes and their accessors onto the pushed
 * class. An object's `val` getter is an instance method (unlike a file facade's static getter), so it
 * must be lifted too; otherwise the interpreted `INVOKEVIRTUAL X.getY()` misses the overlay, falls
 * through to ART's native getter and reads the stale static while the reload reports success.
 *
 * The fixture follows real `javap -p -c` output: the getter is `public final` with body
 * `getstatic <f>; freturn` and no `aload_0`. The value-class mangle (`-D9Ej5fM`) is kept because `Dp`
 * properties look like this, and a `-` in a method name must survive the `'$'`/`'<'` filters.
 */
class ObjectStaticValAccessorLiftTest {

  private companion object {
    const val OBJ = "com/x/AvatarDefaults"
    const val SELF_DESC = "L$OBJ;"

    /** A `val borderThickness = 1.5.dp` getter, exactly as the JVM backend mangles it. */
    const val GET_THICKNESS = "getBorderThickness-D9Ej5fM"

    /** A `val shape = RoundedCornerShape(...)` getter: reference-typed, no mangle. */
    const val GET_SHAPE = "getShape"
    const val SHAPE_DESC = "()Ljava/lang/Object;"

    /** A `var tint` getter/setter pair: the mutable shape that must stay behind. */
    const val GET_TINT = "getTint"
    const val SET_TINT = "setTint"
  }

  private fun classNode(bytes: ByteArray): ClassNode =
    ClassNode().also { ClassReader(bytes).accept(it, 0) }

  private fun hasMethod(bytes: ByteArray, name: String, desc: String): Boolean =
    classNode(bytes).methods.any { it.name == name && it.desc == desc }

  private fun hasField(bytes: ByteArray, name: String): Boolean =
    classNode(bytes).fields.orEmpty().any { it.name == name }

  /**
   * The original `object AvatarDefaults` post-JVM-backend and post-dispatch-rewrite:
   * `INSTANCE`, two `private static final` `val` fields, one non-final `var` field, a `<clinit>`
   * that `PUTSTATIC`s all four, the trivial instance getters, a `var` setter, and one
   * `@Composable` accessor that is already a dispatch stub on the sibling.
   */
  private fun originalBytes(): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OBJ, null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "INSTANCE", SELF_DESC, null, null)
      .visitEnd()
    cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "borderThickness", "F", null, null)
      .visitEnd()
    cw.visitField(
      Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
      "shape",
      "Ljava/lang/Object;",
      null,
      null,
    ).visitEnd()
    // `var tint`: static but not final.
    cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, "tint", "I", null, null).visitEnd()

    // <clinit>: builds INSTANCE then putstatics each field. This is what a `val` edit changes.
    val ci = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null)
    ci.visitCode()
    ci.visitTypeInsn(Opcodes.NEW, OBJ)
    ci.visitInsn(Opcodes.DUP)
    ci.visitMethodInsn(Opcodes.INVOKESPECIAL, OBJ, "<init>", "()V", false)
    ci.visitFieldInsn(Opcodes.PUTSTATIC, OBJ, "INSTANCE", SELF_DESC)
    ci.visitLdcInsn(1.5f)
    ci.visitFieldInsn(Opcodes.PUTSTATIC, OBJ, "borderThickness", "F")
    ci.visitInsn(Opcodes.ACONST_NULL)
    ci.visitFieldInsn(Opcodes.PUTSTATIC, OBJ, "shape", "Ljava/lang/Object;")
    ci.visitInsn(Opcodes.ICONST_0)
    ci.visitFieldInsn(Opcodes.PUTSTATIC, OBJ, "tint", "I")
    ci.visitInsn(Opcodes.RETURN)
    ci.visitMaxs(2, 0)
    ci.visitEnd()

    val ctor = cw.visitMethod(Opcodes.ACC_PRIVATE, "<init>", "()V", null, null)
    ctor.visitCode()
    ctor.visitVarInsn(Opcodes.ALOAD, 0)
    ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
    ctor.visitInsn(Opcodes.RETURN)
    ctor.visitMaxs(1, 1)
    ctor.visitEnd()

    // The trivial `val` getters: `getstatic <f>; Xreturn`, no `aload_0`, as javap shows them.
    fun trivialGetter(name: String, desc: String, field: String, fieldDesc: String, ret: Int) {
      val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, desc, null, null)
      mv.visitCode()
      mv.visitFieldInsn(Opcodes.GETSTATIC, OBJ, field, fieldDesc)
      mv.visitInsn(ret)
      mv.visitMaxs(1, 1)
      mv.visitEnd()
    }
    trivialGetter(GET_THICKNESS, "()F", "borderThickness", "F", Opcodes.FRETURN)
    trivialGetter(GET_SHAPE, SHAPE_DESC, "shape", "Ljava/lang/Object;", Opcodes.ARETURN)
    trivialGetter(GET_TINT, "()I", "tint", "I", Opcodes.IRETURN)

    // The `var` setter: `aload_0; iload_1; putstatic; return`.
    val set = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, SET_TINT, "(I)V", null, null)
    set.visitCode()
    set.visitVarInsn(Opcodes.ALOAD, 0)
    set.visitVarInsn(Opcodes.ILOAD, 1)
    set.visitFieldInsn(Opcodes.PUTSTATIC, OBJ, "tint", "I")
    set.visitInsn(Opcodes.RETURN)
    set.visitMaxs(2, 2)
    set.visitEnd()

    // A non-trivial instance getter that happens to read a lifted field but also calls out.
    val comp = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "getDerived", "()F", null, null)
    comp.visitCode()
    comp.visitFieldInsn(Opcodes.GETSTATIC, OBJ, "borderThickness", "F")
    comp.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Math", "abs", "(F)F", false)
    comp.visitInsn(Opcodes.FRETURN)
    comp.visitMaxs(1, 1)
    comp.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /**
   * The sibling: carries only the `@Composable` accessor, which is what made the object
   * instrumented in the first place. It has no `<clinit>`, no fields and no `val` getters, which is
   * why the merge has to supply them.
   */
  private fun siblingBytes(): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OBJ, null, "java/lang/Object", null)
    val ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
    ctor.visitCode()
    ctor.visitVarInsn(Opcodes.ALOAD, 0)
    ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
    ctor.visitInsn(Opcodes.RETURN)
    ctor.visitMaxs(1, 1)
    ctor.visitEnd()
    val mv = cw.visitMethod(
      Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL,
      "getInitialsStyle",
      "(Landroidx/compose/runtime/Composer;I)Ljava/lang/Object;",
      null,
      null,
    )
    mv.visitCode()
    mv.visitInsn(Opcodes.ACONST_NULL)
    mv.visitInsn(Opcodes.ARETURN)
    mv.visitMaxs(1, 3)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun merged(): ByteArray =
    ClassFileAsmUtils.mergeStaticInitState(siblingBytes(), originalBytes())

  @Test
  fun `an object's immutable static val getters are lifted onto the pushed class`() {
    val out = merged()
    // Without these the interpreted read falls through to ART's native getter and silently serves
    // the install-time value.
    assertTrue(
      "getBorderThickness must be lifted — a reader-less overlay is the silent no-op",
      hasMethod(out, GET_THICKNESS, "()F"),
    )
    assertTrue("getShape must be lifted", hasMethod(out, GET_SHAPE, SHAPE_DESC))
    // The state they read has to come with them, or the lifted body NoSuchFieldErrors.
    assertTrue(hasField(out, "borderThickness"))
    assertTrue(hasField(out, "shape"))
    assertTrue("<clinit> is what computes the NEW value", hasMethod(out, "<clinit>", "()V"))
  }

  @Test
  fun `a lifted getter reads the overlay's own field, so a clinit swap is observable`() {
    val out = classNode(merged())
    val getter = out.methods.first { it.name == GET_THICKNESS }
    val reads = getter.instructions.toArray()
      .filterIsInstance<org.objectweb.asm.tree.FieldInsnNode>()
    assertEquals("the lifted body must be a single static read", 1, reads.size)
    assertEquals(Opcodes.GETSTATIC, reads[0].opcode)
    // Post-rename the sibling is `OBJ`, so this resolves in-class against the lifted field, which
    // `<clinit>` re-initialises on swap.
    assertEquals(OBJ, reads[0].owner)
    assertEquals("borderThickness", reads[0].name)
  }

  @Test
  fun `a var's accessors are both left behind`() {
    val out = merged()
    // The setter would give interpreted writes an overlay home while native writes still land on
    // ART; lifting only the getter would split the brain. Neither is lifted, so neither happens.
    assertFalse("a var setter must never be lifted", hasMethod(out, SET_TINT, "(I)V"))
    assertFalse(
      "a var getter must not be lifted either — reads would diverge from writes",
      hasMethod(out, GET_TINT, "()I"),
    )
  }

  @Test
  fun `a non-trivial instance getter is not lifted`() {
    assertFalse(
      "an accessor that calls out is not a static-state read; lifting it would change semantics",
      hasMethod(merged(), "getDerived", "()F"),
    )
  }

  @Test
  fun `the Composable accessor is neither duplicated nor disturbed`() {
    val out = classNode(merged())
    val composables = out.methods.filter { it.name == "getInitialsStyle" }
    // A duplicate method is a hard class-format failure, and a collaterally lifted, un-stubbed
    // @Composable fails the verify gate.
    assertEquals("exactly one, from the sibling", 1, composables.size)
    assertTrue(
      "no @Composable-shaped method may be lifted off the original",
      out.methods.none { it.desc.contains("Landroidx/compose/runtime/Composer;") && it.name != "getInitialsStyle" },
    )
  }

  @Test
  fun `the compositionLocal carve-out still refuses the whole class`() {
    // Identity-sensitive statics must keep ART as their single home; the new instance-accessor
    // branch must not create a second door into a class the carve-out already closed.
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OBJ, null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "INSTANCE", SELF_DESC, null, null)
      .visitEnd()
    cw.visitField(
      Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
      "local",
      "Ljava/lang/Object;",
      null,
      null,
    ).visitEnd()
    val ci = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null)
    ci.visitCode()
    ci.visitInsn(Opcodes.ACONST_NULL)
    ci.visitMethodInsn(
      Opcodes.INVOKESTATIC,
      "androidx/compose/runtime/CompositionLocalKt",
      "compositionLocalOf\$default",
      "(Ljava/lang/Object;)Ljava/lang/Object;",
      false,
    )
    ci.visitFieldInsn(Opcodes.PUTSTATIC, OBJ, "local", "Ljava/lang/Object;")
    ci.visitInsn(Opcodes.RETURN)
    ci.visitMaxs(2, 0)
    ci.visitEnd()
    val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "getLocal", "()Ljava/lang/Object;", null, null)
    mv.visitCode()
    mv.visitFieldInsn(Opcodes.GETSTATIC, OBJ, "local", "Ljava/lang/Object;")
    mv.visitInsn(Opcodes.ARETURN)
    mv.visitMaxs(1, 1)
    mv.visitEnd()
    cw.visitEnd()

    val out = ClassFileAsmUtils.mergeStaticInitState(siblingBytes(), cw.toByteArray())
    assertFalse("carve-out: nothing at all is lifted", hasMethod(out, "getLocal", "()Ljava/lang/Object;"))
    assertFalse(hasField(out, "local"))
    assertFalse(hasMethod(out, "<clinit>", "()V"))
  }
}
