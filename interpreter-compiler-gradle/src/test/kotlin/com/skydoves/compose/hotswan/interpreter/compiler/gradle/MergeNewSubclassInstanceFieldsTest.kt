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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode

/**
 * `mergeUserCtors`'s carve-out 1 refuses to lift the user `<init>` of a brand-new
 * subclass whose super-init is not `Object.<init>()V` (e.g. `class Sub :
 * AbstractBase(cfg)` calls `INVOKESPECIAL AbstractBase.<init>(LCfg;)V`), because
 * a lifted ctor invoking a non-Object super on the Object-extending `_INTERP`
 * shell would `VerifyError`. Without a separate field lift, the subclass's
 * backing `private val spokes` field would then never reach the registered
 * sibling, `mergeSyntheticAccessors`'s `bodyTouchesMissingField` guard would
 * drop the K2 `access$getSpokes$p` accessor the surviving `spokeCount()` body
 * still `INVOKESTATIC`s, and the DEX-absent new class would fail at runtime with
 * `ClassNotFoundException`.
 *
 * `ClassFileAsmUtils.mergeNewSubclassInstanceFields` lifts such a field
 * independently of the ctor lift (it touches no `<init>`, so carve-out 1's
 * VerifyError protection stays intact), so the downstream accessor lift's field
 * check passes. These tests pin both the field lift and the unblocked accessor
 * lift at the bytecode level.
 */
class MergeNewSubclassInstanceFieldsTest {

  private companion object {
    const val SUB = "com/x/RadialEmitter"
    const val BASE = "com/x/Emitter"

    // Object-shape suite.
    const val OBJ = "com/x/Palette"
    const val IFACE = "com/x/Theme"
  }

  private fun classNode(bytes: ByteArray): ClassNode =
    ClassNode().also { ClassReader(bytes).accept(it, 0) }

  private fun hasField(bytes: ByteArray, name: String): Boolean =
    classNode(bytes).fields.orEmpty().any { it.name == name }

  private fun hasMethod(bytes: ByteArray, name: String, desc: String): Boolean =
    classNode(bytes).methods.any { it.name == name && it.desc == desc }

  /**
   * The original user class `RadialEmitter : Emitter` (post JVM backend):
   *  - `private final int spokes;` instance field (initialized in ctor from a
   *    ctor param, so `copyUserFieldsToSibling` skips it and `mergeUserCtors`
   *    carve-out 1 skips its ctor: never lifted by the rest of the chain).
   *  - `<init>(LCfg;)V` whose super-init is `Emitter.<init>(LCfg;)V` (not
   *    Object: the carve-out-1 trigger).
   *  - the K2 `access$getSpokes$p(LRadialEmitter;)I` synthetic forwarder.
   *  - `spokeCount()I` reading the field via that synthetic.
   */
  private fun originalBytes(): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, SUB, null, BASE, null)
    cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL, "spokes", "I", null, null).visitEnd()

    // ctor: super-init targets Emitter (non-Object) then PUTFIELD spokes.
    val ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Lcom/x/Cfg;)V", null, null)
    ctor.visitCode()
    ctor.visitVarInsn(Opcodes.ALOAD, 0)
    ctor.visitVarInsn(Opcodes.ALOAD, 1)
    ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, BASE, "<init>", "(Lcom/x/Cfg;)V", false)
    ctor.visitVarInsn(Opcodes.ALOAD, 0)
    ctor.visitIntInsn(Opcodes.BIPUSH, 8)
    ctor.visitFieldInsn(Opcodes.PUTFIELD, SUB, "spokes", "I")
    ctor.visitInsn(Opcodes.RETURN)
    ctor.visitMaxs(2, 2)
    ctor.visitEnd()

    // K2 synthetic field accessor.
    val acc = cw.visitMethod(
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_SYNTHETIC,
      "access\$getSpokes\$p",
      "(L$SUB;)I",
      null,
      null,
    )
    acc.visitCode()
    acc.visitVarInsn(Opcodes.ALOAD, 0)
    acc.visitFieldInsn(Opcodes.GETFIELD, SUB, "spokes", "I")
    acc.visitInsn(Opcodes.IRETURN)
    acc.visitMaxs(1, 1)
    acc.visitEnd()

    // spokeCount(): reads the field via the synthetic accessor.
    val sc = cw.visitMethod(Opcodes.ACC_PUBLIC, "spokeCount", "()I", null, null)
    sc.visitCode()
    sc.visitVarInsn(Opcodes.ALOAD, 0)
    sc.visitMethodInsn(Opcodes.INVOKESTATIC, SUB, "access\$getSpokes\$p", "(L$SUB;)I", false)
    sc.visitInsn(Opcodes.IRETURN)
    sc.visitMaxs(1, 1)
    sc.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /**
   * The sibling as it exists right after `mergeUserCtors` (carve-out 1 fired,
   * so no `<init>` and no `spokes` field were lifted): Object-super,
   * interface-less, carrying the renamed `hotswanInit` ctor-helper (which
   * `PUTFIELD`s `spokes`, proving the field is genuinely live) plus the
   * surviving `spokeCount()` body that still `INVOKESTATIC`s the accessor.
   */
  private fun siblingBytes(): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, SUB, null, "java/lang/Object", null)

    val ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
    ctor.visitCode()
    ctor.visitVarInsn(Opcodes.ALOAD, 0)
    ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
    ctor.visitInsn(Opcodes.RETURN)
    ctor.visitMaxs(1, 1)
    ctor.visitEnd()

    // hotswanInit ctor-helper: writes the backing field (field is live here).
    val hi = cw.visitMethod(
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "hotswanInit-abc",
      "(L$SUB;Lcom/x/Cfg;)V",
      null,
      null,
    )
    hi.visitCode()
    hi.visitVarInsn(Opcodes.ALOAD, 0)
    hi.visitIntInsn(Opcodes.BIPUSH, 8)
    hi.visitFieldInsn(Opcodes.PUTFIELD, SUB, "spokes", "I")
    hi.visitInsn(Opcodes.RETURN)
    hi.visitMaxs(2, 2)
    hi.visitEnd()

    // spokeCount(): still INVOKESTATICs the (not-yet-lifted) accessor.
    val sc = cw.visitMethod(Opcodes.ACC_PUBLIC, "spokeCount", "()I", null, null)
    sc.visitCode()
    sc.visitVarInsn(Opcodes.ALOAD, 0)
    sc.visitMethodInsn(Opcodes.INVOKESTATIC, SUB, "access\$getSpokes\$p", "(L$SUB;)I", false)
    sc.visitInsn(Opcodes.IRETURN)
    sc.visitMaxs(1, 1)
    sc.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  @Test fun `lifts a new subclass private instance field carve-out 1 dropped`() {
    val sibling = siblingBytes()
    val original = originalBytes()
    // Precondition: the field is not on the sibling (carve-out 1 collateral).
    assertFalse(hasField(sibling, "spokes"))

    val merged = ClassFileAsmUtils.mergeNewSubclassInstanceFields(sibling, original)

    assertTrue("spokes must be lifted onto the registered sibling", hasField(merged, "spokes"))
    // No `<init>` was added: carve-out 1's VerifyError protection is intact.
    assertFalse(hasMethod(merged, "<init>", "(Lcom/x/Cfg;)V"))
  }

  @Test fun `lifted field unblocks mergeSyntheticAccessors accessor lift`() {
    val original = originalBytes()
    // Before the field lift, the accessor lift is blocked (bodyTouchesMissingField).
    val blocked = ClassFileAsmUtils.mergeSyntheticAccessors(siblingBytes(), original)
    assertFalse(
      "accessor must be DROPPED while spokes is absent",
      hasMethod(blocked, "access\$getSpokes\$p", "(L$SUB;)I"),
    )

    // After the field lift, the same accessor lift now succeeds.
    val withField = ClassFileAsmUtils.mergeNewSubclassInstanceFields(siblingBytes(), original)
    val withAccessor = ClassFileAsmUtils.mergeSyntheticAccessors(withField, original)
    assertTrue(
      "accessor must be lifted once spokes is present",
      hasMethod(withAccessor, "access\$getSpokes\$p", "(L$SUB;)I"),
    )
    assertTrue(hasField(withAccessor, "spokes"))
  }

  @Test fun `does not lift a field no surviving sibling body references`() {
    val original = originalBytes()
    // A sibling that neither references nor writes `spokes` (only a no-arg ctor).
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, SUB, null, "java/lang/Object", null)
    val ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
    ctor.visitCode()
    ctor.visitVarInsn(Opcodes.ALOAD, 0)
    ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
    ctor.visitInsn(Opcodes.RETURN)
    ctor.visitMaxs(1, 1)
    ctor.visitEnd()
    cw.visitEnd()
    val bare = cw.toByteArray()

    val out = ClassFileAsmUtils.mergeNewSubclassInstanceFields(bare, original)
    // Nothing to lift, so identity (no surprise re-encoding for the common case).
    assertArrayEquals(bare, out)
    assertTrue(bare === out)
  }

  @Test fun `does not re-lift a field already on the sibling (idempotent vs ctor-lift)`() {
    val original = originalBytes()
    // Sibling that already declares `spokes` (e.g. mergeUserCtors lifted it for
    // an Object-super ctor). The pass must not duplicate it.
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, SUB, null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL, "spokes", "I", null, null).visitEnd()
    val hi = cw.visitMethod(
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "hotswanInit-x",
      "(L$SUB;)V",
      null,
      null,
    )
    hi.visitCode()
    hi.visitVarInsn(Opcodes.ALOAD, 0)
    hi.visitIntInsn(Opcodes.BIPUSH, 8)
    hi.visitFieldInsn(Opcodes.PUTFIELD, SUB, "spokes", "I")
    hi.visitInsn(Opcodes.RETURN)
    hi.visitMaxs(2, 2)
    hi.visitEnd()
    cw.visitEnd()
    val already = cw.toByteArray()

    val out = ClassFileAsmUtils.mergeNewSubclassInstanceFields(already, original)
    assertArrayEquals(already, out)
    assertTrue(already === out)
    // Exactly one `spokes` field, not duplicated.
    assertTrue(classNode(out).fields.orEmpty().count { it.name == "spokes" } == 1)
  }

  // ── object-shaped originals in the merge pipeline ────────────────────────
  //
  // `ClassFileAsmUtils.mergeSiblingWithOriginal` (the pipeline BytecodeExtractorTask
  // composes) must, for an object-shaped original (static `INSTANCE: L<self>;`):
  //   - keep `mergeStaticInitState` (clinit and static fields lifted: object `val`
  //     putstatics live in `<clinit>`, required for val-edit hot reload),
  //   - skip `mergeUserCtors` (the sibling keeps its trivial shell `<init>` so the
  //     interpreted `<clinit>` re-run mints a side-effect-free carrier; the real
  //     `<init>`/`init{}` can never re-run, a known limitation),
  //   - skip `mergeNewSubclassInstanceFields`,
  //   - keep `mergeSyntheticAccessors` and `restoreUserInterfaces` on.

  /**
   * Object-shaped original `com/x/Palette : Theme` (post JVM backend):
   *  - `public static final INSTANCE: Lcom/x/Palette;` (the object marker)
   *  - `private static final accent: I` (an object `val`, `<clinit>`-initialized)
   *  - `private seed: I` instance field, written by the real `<init>` (models an
   *    `init {}` side effect; must never be lifted onto the sibling)
   *  - `<clinit>`: `new Palette; dup; invokespecial <init>; putstatic INSTANCE;
   *    bipush 7; putstatic accent; return`
   *  - private `<init>()V`: `Object.<init>` + `PUTFIELD seed` (the init{} marker)
   */
  private fun objectOriginalBytes(withInstanceField: Boolean = true): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OBJ, null, "java/lang/Object", arrayOf(IFACE))
    if (withInstanceField) {
      cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "INSTANCE", "L$OBJ;", null, null).visitEnd()
    }
    cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "accent", "I", null, null).visitEnd()
    cw.visitField(Opcodes.ACC_PRIVATE, "seed", "I", null, null).visitEnd()

    val clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null)
    clinit.visitCode()
    if (withInstanceField) {
      clinit.visitTypeInsn(Opcodes.NEW, OBJ)
      clinit.visitInsn(Opcodes.DUP)
      clinit.visitMethodInsn(Opcodes.INVOKESPECIAL, OBJ, "<init>", "()V", false)
      clinit.visitFieldInsn(Opcodes.PUTSTATIC, OBJ, "INSTANCE", "L$OBJ;")
    }
    clinit.visitIntInsn(Opcodes.BIPUSH, 7)
    clinit.visitFieldInsn(Opcodes.PUTSTATIC, OBJ, "accent", "I")
    clinit.visitInsn(Opcodes.RETURN)
    clinit.visitMaxs(2, 0)
    clinit.visitEnd()

    val ctor = cw.visitMethod(Opcodes.ACC_PRIVATE, "<init>", "()V", null, null)
    ctor.visitCode()
    ctor.visitVarInsn(Opcodes.ALOAD, 0)
    ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
    ctor.visitVarInsn(Opcodes.ALOAD, 0)
    ctor.visitIntInsn(Opcodes.BIPUSH, 9)
    ctor.visitFieldInsn(Opcodes.PUTFIELD, OBJ, "seed", "I")
    ctor.visitInsn(Opcodes.RETURN)
    ctor.visitMaxs(2, 1)
    ctor.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** The renamed `_INTERP` sibling shell: Object-super, trivial `<init>()V`, one copied method. */
  private fun objectSiblingBytes(): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OBJ, null, "java/lang/Object", null)
    val ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
    ctor.visitCode()
    ctor.visitVarInsn(Opcodes.ALOAD, 0)
    ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
    ctor.visitInsn(Opcodes.RETURN)
    ctor.visitMaxs(1, 1)
    ctor.visitEnd()
    val m = cw.visitMethod(Opcodes.ACC_PUBLIC, "describe", "()I", null, null)
    m.visitCode()
    m.visitIntInsn(Opcodes.BIPUSH, 1)
    m.visitInsn(Opcodes.IRETURN)
    m.visitMaxs(1, 1)
    m.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  @Test fun `isObjectShaped keys precisely off the static self-INSTANCE field`() {
    assertTrue(ClassFileAsmUtils.isObjectShaped(objectOriginalBytes()))
    assertFalse(
      "same class minus INSTANCE must NOT be object-shaped",
      ClassFileAsmUtils.isObjectShaped(objectOriginalBytes(withInstanceField = false)),
    )
    assertFalse("plain subclass original must NOT be object-shaped", ClassFileAsmUtils.isObjectShaped(originalBytes()))
  }

  @Test fun `object-shaped merge lifts clinit and statics, keeps the shell ctor, restores interfaces`() {
    val merged = ClassFileAsmUtils.mergeSiblingWithOriginal(
      siblingBytes = objectSiblingBytes(),
      originalClassBytes = objectOriginalBytes(),
      originalInterfaces = listOf(IFACE),
    )
    // clinit and static fields lifted (INSTANCE and the object val).
    assertTrue("<clinit> must be lifted", hasMethod(merged, "<clinit>", "()V"))
    assertTrue("INSTANCE static must be lifted", hasField(merged, "INSTANCE"))
    assertTrue("object val static must be lifted", hasField(merged, "accent"))
    // user ctor not merged: the trivial shell `<init>` is retained, so the
    // interpreted `<clinit>` re-run's `new self; invokespecial <init>` mints a
    // side-effect-free carrier and the `init {}` body (PUTFIELD seed) can never re-run.
    val mergedInit = classNode(merged).methods.single { it.name == "<init>" }
    assertTrue(
      "shell <init> must be retained (no PUTFIELD from the object's real ctor)",
      mergedInit.instructions.toArray().none { it is org.objectweb.asm.tree.FieldInsnNode },
    )
    // ...and the init{}-written instance field is not lifted either.
    assertFalse("instance field of the object ctor must NOT be lifted", hasField(merged, "seed"))
    // interfaces restored.
    assertTrue("interfaces must be restored", classNode(merged).interfaces.orEmpty().contains(IFACE))
  }

  @Test fun `non-object twin keeps the user-ctor merge (gate keys off INSTANCE only)`() {
    val merged = ClassFileAsmUtils.mergeSiblingWithOriginal(
      siblingBytes = objectSiblingBytes(),
      originalClassBytes = objectOriginalBytes(withInstanceField = false),
      originalInterfaces = listOf(IFACE),
    )
    // Identical class minus INSTANCE is not object-shaped, so mergeUserCtors runs:
    // the user `<init>()V` overwrites the shell (carve-out 4) and lifts `seed`.
    val mergedInit = classNode(merged).methods.single { it.name == "<init>" }
    assertTrue(
      "user <init> must be merged for the non-object twin (PUTFIELD seed present)",
      mergedInit.instructions.toArray().any {
        it is org.objectweb.asm.tree.FieldInsnNode && it.opcode == Opcodes.PUTFIELD && it.name == "seed"
      },
    )
    assertTrue("seed must be lifted alongside the ctor", hasField(merged, "seed"))
  }

  @Test fun `non-object pipeline parity - mergeSiblingWithOriginal equals the manual composition`() {
    val sibling = siblingBytes()
    val original = originalBytes()
    val manual = ClassFileAsmUtils.restoreUserInterfaces(
      bytes = ClassFileAsmUtils.mergeSyntheticAccessors(
        siblingBytes = ClassFileAsmUtils.mergeNewSubclassInstanceFields(
          siblingBytes = ClassFileAsmUtils.mergeUserCtors(
            siblingBytes = ClassFileAsmUtils.mergeStaticInitState(
              siblingBytes = sibling,
              originalClassBytes = original,
            ),
            originalClassBytes = original,
          ),
          originalClassBytes = original,
        ),
        originalClassBytes = original,
      ),
      interfaces = listOf(IFACE),
    )
    val composed = ClassFileAsmUtils.mergeSiblingWithOriginal(sibling, original, listOf(IFACE))
    assertArrayEquals("non-object pipeline must stay byte-identical to the manual composition", manual, composed)
  }
}
