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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode

/**
 * Pins `ClassTable.Companion.isStaticContainerClass` and the ART-guard carve-out that
 * shadow-registers DEX-resident top-level Kotlin facade classes (`FooKt`-style "static container"
 * classes) instead of skipping them.
 *
 * Without this carve-out, editing `val BrandPrimary = Color(…)` in a top-level Kotlin file reports a
 * successful reload with no visible change: `ColorKt` is DEX-resident, so the guard would skip
 * registering an InterpretedClass, and the interpreter's `<clinit>` plus `staticFields` overlay (the
 * only mechanism that can surface a new top-level val to interpreted GETSTATIC readers) never fires.
 *
 * Synthetic bytecode keeps these tests hermetic (no kotlinc dependency).
 */
class StaticContainerShadowRegisterTest {

  // ─── isStaticContainerClass predicate ──────────────────────────────────

  @Test fun `facade with only static fields and methods is a static container`() {
    val node = parse(buildFacadeClass())
    assertTrue(
      "FacadeKt (no instance fields, only static methods) should qualify",
      ClassTable.isStaticContainerClass(node),
    )
  }

  @Test fun `facade with only an implicit empty init is still a static container`() {
    // Every public class kotlinc emits has `<init>()V` (super.<init>(); return).
    // The predicate must not reject on this synthetic implicit ctor.
    val node = parse(buildFacadeWithImplicitInit())
    assertTrue(
      "FacadeKt with synthetic <init>()V should qualify",
      ClassTable.isStaticContainerClass(node),
    )
  }

  @Test fun `data class with non-static init is rejected`() {
    // A data class such as `ColorScheme(val bgPrimary: Color = ...)` has a non-static
    // `<init>(...)` taking parameters. Treating it as a static container would create
    // dual identity (interpreted instance vs ART instance), which the ART guard exists
    // to prevent.
    val node = parse(buildDataClassLikeNode())
    assertFalse(
      "Data class with parametric <init> must NOT qualify",
      ClassTable.isStaticContainerClass(node),
    )
  }

  @Test fun `class with instance fields is rejected`() {
    // Even with only static methods, a non-static field means instances exist
    // and have observable state. Reject: only pure static containers qualify.
    val node = parse(buildClassWithInstanceField())
    assertFalse(
      "Class with instance field must NOT qualify",
      ClassTable.isStaticContainerClass(node),
    )
  }

  // ─── isInstanceShadowEligibleClass predicate ───────────────────────────

  @Test fun `data class with parametric init is instance-shadow-eligible`() {
    val node = parse(buildDataClassLikeNode())
    assertTrue(
      "data-class-shaped node should qualify for instance shadow",
      ClassTable.isInstanceShadowEligibleClass(node),
    )
  }

  @Test fun `Kotlin object singleton is NOT instance-shadow-eligible`() {
    // Has an `INSTANCE: Lself;` static field: the dual-identity trap the ART
    // guard exists for. Must stay skipped.
    val node = parse(buildObjectLikeNode())
    assertFalse(
      "Kotlin object must NOT qualify for instance shadow",
      ClassTable.isInstanceShadowEligibleClass(node),
    )
  }

  @Test fun `facade is NOT instance-shadow-eligible (routes through FACADE branch)`() {
    // Facades go through ShadowKind.FACADE; instance eligibility must reject
    // them so the caller's `when` lands on the right branch.
    val node = parse(buildFacadeWithImplicitInit())
    assertFalse(
      "facade must not also qualify as instance shadow",
      ClassTable.isInstanceShadowEligibleClass(node),
    )
  }

  // ─── isStaticContainerClass predicate (continued) ──────────────────────

  @Test fun `class with non-static method beyond implicit init is rejected`() {
    // Mirrors a Kotlin `object`: has `INSTANCE` static field plus non-static
    // getter methods (the receiver is the singleton). Shadow-registering would
    // not capture the singleton's identity. Reject.
    val node = parse(buildObjectLikeNode())
    assertFalse(
      "Object-like class with non-static methods must NOT qualify",
      ClassTable.isStaticContainerClass(node),
    )
  }

  // ─── swap path: the ART guard installs facade classes ──────────────────

  @Test fun `the ART-guard path installs a facade with its clinit change flagged`() {
    // A user edits `Color.kt`:
    //   - ColorKt was never registered in our `classes` map (prior == null).
    //   - artClassProbe returns true (DEX-resident).
    //   - Bytecode has a `<clinit>()V` (top-level val initialisation).
    // The facade qualifies, gets installed, and `staticInitChangedClasses`
    // contains the class name, so downstream forces an
    // `invalidateAllRestartScopes` and interpreted GETSTATIC re-reads new
    // values from the soon-to-run interpreted `<clinit>`.
    val table = ClassTable().apply { setArtClassProbe { _ -> true } }
    val bytes = buildFacadeWithClinit("com/example/ColorKt", "BrandPrimary")
    val delta = table.swapAndCollectComposableKeyDelta(bytes)
    assertTrue(
      "facade <clinit> must be flagged as static-init changed; got ${delta.staticInitChangedClasses}",
      "com/example/ColorKt" in delta.staticInitChangedClasses,
    )
    assertNotNull(
      "facade must be registered in classes map after shadow-install",
      table.findInterpretedClass("com/example/ColorKt"),
    )
  }

  @Test fun `the ART-guard path skips a STATEFUL Kotlin object (instance field - dual-identity trap intact)`() {
    // The case the ART guard exists for: a Kotlin `object` that carries real
    // instance state (a non-static field). Shadow-registering it would re-run
    // `<clinit>` interpreted and produce a second instance whose mutable state
    // diverges across the ART↔interpreted boundary. `isStaticStateObjectClass`
    // rejects it (instance field) and `isInstanceShadowEligibleClass` rejects it
    // (object singleton), so `shadowKind == null` and the register is skipped.
    val table = ClassTable().apply { setArtClassProbe { _ -> true } }
    val bytes = buildStatefulObjectNode()
    val delta = table.swapAndCollectComposableKeyDelta(bytes)
    assertEquals(
      "must not flag changes for a stateful object singleton",
      emptySet<String>(),
      delta.staticInitChangedClasses,
    )
    assertNull(
      "stateful Kotlin object must NOT be registered; the ART guard still fires",
      table.findInterpretedClass("com/example/StatefulObject"),
    )
  }

  @Test fun `a static-state Kotlin object IS shadow-registered (OBJECT) so new getters resolve`() {
    // The crash shape: `object ThemeColors { val Accent = Color(0xFF7A3CFF) }`,
    // an INSTANCE static field, a `<clinit>` that builds INSTANCE then PUTSTATICs
    // each value field, and one trivial `getstatic <Field>; Xreturn` getter per
    // field. Skipped, a reload-added getter would resolve against the stale ART
    // class and throw a fatal NoSuchMethodError. As ShadowKind.OBJECT it is
    // registered (getters resolve in the interpreter), flagged
    // static-init-changed, and its self INSTANCE field stays pinned to ART (no
    // second identity).
    val table = ClassTable().apply { setArtClassProbe { _ -> true } }
    val bytes = buildStaticStateObjectNode("io/example/TimetableThemeColors", "NebulaViolet")
    val delta = table.swapAndCollectComposableKeyDelta(bytes)
    assertNotNull(
      "static-state object must be shadow-registered so its (new) getters resolve",
      table.findInterpretedClass("io/example/TimetableThemeColors"),
    )
    assertTrue(
      "OBJECT shadow must force recompose; got ${delta.staticInitChangedClasses}",
      "io/example/TimetableThemeColors" in delta.staticInitChangedClasses,
    )
    assertEquals(
      "the self INSTANCE field must be pinned to ART (suppressed from the overlay)",
      "INSTANCE",
      table.findInterpretedClass("io/example/TimetableThemeColors")!!.suppressedSelfInstanceField,
    )
  }

  @Test fun `isStaticStateObjectClass accepts the theme-object shape, rejects facade and data class`() {
    assertTrue(
      "value-class-getter theme object must qualify",
      ClassTable.isStaticStateObjectClass(parse(buildStaticStateObjectNode("io/example/Theme", "Accent"))),
    )
    assertFalse(
      "a pure facade has no INSTANCE field → not a static-state OBJECT (routes to FACADE)",
      ClassTable.isStaticStateObjectClass(parse(buildFacadeWithImplicitInit())),
    )
    assertFalse(
      "a data class has a parametric <init> → not a static-state object",
      ClassTable.isStaticStateObjectClass(parse(buildDataClassLikeNode())),
    )
    assertFalse(
      "a stateful object (instance field) must NOT qualify",
      ClassTable.isStaticStateObjectClass(parse(buildStatefulObjectNode())),
    )
  }

  @Test fun `the ART-guard path installs data-class-shaped Object-super instances`() {
    // Data classes with a parametric <init> are shadow-registered as
    // ShadowKind.INSTANCE so StackInterpreter can intercept their `<init>` and
    // run the reloaded body against an Unsafe-allocated instance. The class name
    // must appear in `staticInitChangedClasses` (the signal for "force a
    // whole-tree recompose so callers re-create instances").
    val table = ClassTable().apply { setArtClassProbe { _ -> true } }
    val bytes = buildDataClassLikeNode()
    val delta = table.swapAndCollectComposableKeyDelta(bytes)
    assertTrue(
      "data class must be flagged for recompose; got ${delta.staticInitChangedClasses}",
      "com/example/Holder" in delta.staticInitChangedClasses,
    )
    assertNotNull(
      "data class must be shadow-registered for <init> intercept",
      table.findInterpretedClass("com/example/Holder"),
    )
  }

  @Test fun `subsequent reload of installed facade hits the prior-not-null clinit-diff path`() {
    // After the first reload installs the facade, the second reload should go
    // through the `prior != null` branch of the existing clinit-diff logic
    // (not the ART-guard fall-through). Same class name, same shape, different
    // `<clinit>` body fingerprint → `staticInitChangedClasses` populated by
    // that branch instead.
    val table = ClassTable().apply { setArtClassProbe { _ -> true } }
    table.swapAndCollectComposableKeyDelta(
      buildFacadeWithClinit("com/example/ColorKt", "BrandPrimary"),
    )
    val secondDelta = table.swapAndCollectComposableKeyDelta(
      buildFacadeWithClinit("com/example/ColorKt", "BrandSecondary"),
    )
    assertTrue(
      "second reload's clinit diff must still flag the class; got ${secondDelta.staticInitChangedClasses}",
      "com/example/ColorKt" in secondDelta.staticInitChangedClasses,
    )
  }

  // ─── helpers ───────────────────────────────────────────────────────────

  private fun parse(bytes: ByteArray): ClassNode = ClassNode().also {
    ClassReader(bytes).accept(it, ClassReader.SKIP_FRAMES)
  }

  // ─── the swap must say whether it actually took the bytes ────────────────

  /**
   * `reloadedCount` must not count classes the table refused.
   *
   * A class the ART guard skips (already ART-resolvable, where registering would mint a parallel
   * identity `instanceof` rejects) must report `installed = false`, or the IDE's `reloaded (N)`
   * counts work that did not happen.
   *
   * The discriminating pair below is the whole contract: same table, same probe, two class shapes,
   * opposite verdicts. `installed` is deliberately not derived from the composable key sets: those
   * are composable-centric, and a swapped non-composable helper would then be scored "not applied",
   * putting a false warning on a working reload. Hard-coding `installed = true` on the guard's early
   * return fails the first assertion while the second stays green, so this pins the distinction
   * rather than the constant.
   */
  @Test fun `a class the ART guard skips reports installed=false while an installed facade reports true`() {
    val table = ClassTable().apply { setArtClassProbe { _ -> true } }

    // A stateful `object`: the ART guard refuses it (the dual-identity trap), so nothing was applied.
    val skipped = table.swapAndCollectComposableKeyDelta(buildStatefulObjectNode())
    assertFalse(
      "a class the ART guard refused to register must not be counted as reloaded work",
      skipped.installed,
    )

    // A file facade: the guard shadow-installs it, so this one was applied.
    val installed = table.swapAndCollectComposableKeyDelta(
      buildFacadeWithClinit("com/example/ColorKt", "BrandPrimary"),
    )
    assertTrue("a shadow-installed facade IS reloaded work", installed.installed)
  }

  /**
   * A minimal `FooKt`-shaped facade: public final class, no instance fields, one static field, one
   * static method, and no implicit `<init>` (so the predicate is also tested without the synthetic
   * ctor).
   */
  private fun buildFacadeClass(): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "com/example/FacadeKt", null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "X", "I", null, 42).visitEnd()
    val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "noop", "()V", null, null)
    mv.visitCode()
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** Facade with the synthetic implicit `<init>()V` that kotlinc emits. */
  private fun buildFacadeWithImplicitInit(): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "com/example/FacadeKt", null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "X", "I", null, 1).visitEnd()
    val init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
    init.visitCode()
    init.visitVarInsn(Opcodes.ALOAD, 0)
    init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
    init.visitInsn(Opcodes.RETURN)
    init.visitMaxs(1, 1)
    init.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** Facade with a `<clinit>()V` that PUTSTATICs the named field. */
  private fun buildFacadeWithClinit(internalName: String, fieldName: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, internalName, null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, fieldName, "I", null, null).visitEnd()
    val clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null)
    clinit.visitCode()
    clinit.visitIntInsn(Opcodes.BIPUSH, 42)
    clinit.visitFieldInsn(Opcodes.PUTSTATIC, internalName, fieldName, "I")
    clinit.visitInsn(Opcodes.RETURN)
    clinit.visitMaxs(1, 0)
    clinit.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** Approximates a `data class Holder(val x: Int)`: parametric ctor, non-static. */
  private fun buildDataClassLikeNode(): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "com/example/Holder", null, "java/lang/Object", null)
    // Instance field: this alone is enough to disqualify.
    cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL, "x", "I", null, null).visitEnd()
    // Parametric constructor.
    val init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(I)V", null, null)
    init.visitCode()
    init.visitVarInsn(Opcodes.ALOAD, 0)
    init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
    init.visitVarInsn(Opcodes.ALOAD, 0)
    init.visitVarInsn(Opcodes.ILOAD, 1)
    init.visitFieldInsn(Opcodes.PUTFIELD, "com/example/Holder", "x", "I")
    init.visitInsn(Opcodes.RETURN)
    init.visitMaxs(2, 2)
    init.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** Pure-instance field, no methods. Tests the field-side of the predicate. */
  private fun buildClassWithInstanceField(): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, "com/example/HasField", null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PUBLIC, "y", "I", null, null).visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** A Kotlin `object`-like shape: INSTANCE static field + non-static getter. */
  private fun buildObjectLikeNode(): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "com/example/SingletonObject", null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "INSTANCE", "Lcom/example/SingletonObject;", null, null).visitEnd()
    // Non-static getter: the receiver is the singleton.
    val getX = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "getX", "()I", null, null)
    getX.visitCode()
    getX.visitInsn(Opcodes.ICONST_1)
    getX.visitInsn(Opcodes.IRETURN)
    getX.visitMaxs(1, 1)
    getX.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /**
   * Models the crash shape, a static-state Kotlin `object` (theme-token
   * holder): `INSTANCE: L<self>;` + a `private static final long <field>` + a
   * `<clinit>` that builds INSTANCE (`new self;dup;invokespecial <init>()V;
   * putstatic INSTANCE`) then `ldc2_w; putstatic <field>:J` + a value-class
   * getter whose whole body is `getstatic <field>:J; lreturn` + the synthetic
   * no-op `<init>()V`.
   */
  private fun buildStaticStateObjectNode(internalName: String, fieldName: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, internalName, null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "INSTANCE", "L$internalName;", null, null).visitEnd()
    cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, fieldName, "J", null, null).visitEnd()
    val init = cw.visitMethod(Opcodes.ACC_PRIVATE, "<init>", "()V", null, null)
    init.visitCode()
    init.visitVarInsn(Opcodes.ALOAD, 0)
    init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
    init.visitInsn(Opcodes.RETURN)
    init.visitMaxs(1, 1)
    init.visitEnd()
    val clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null)
    clinit.visitCode()
    clinit.visitTypeInsn(Opcodes.NEW, internalName)
    clinit.visitInsn(Opcodes.DUP)
    clinit.visitMethodInsn(Opcodes.INVOKESPECIAL, internalName, "<init>", "()V", false)
    clinit.visitFieldInsn(Opcodes.PUTSTATIC, internalName, "INSTANCE", "L$internalName;")
    clinit.visitLdcInsn(0xFF7A3CFFL)
    clinit.visitFieldInsn(Opcodes.PUTSTATIC, internalName, fieldName, "J")
    clinit.visitInsn(Opcodes.RETURN)
    clinit.visitMaxs(2, 0)
    clinit.visitEnd()
    // Value-class getter: `getstatic <field>:J; lreturn` (the `-<hash>` suffix
    // is irrelevant; only the body shape is inspected).
    val getter = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "get$fieldName-0d7_KjU", "()J", null, null)
    getter.visitCode()
    getter.visitFieldInsn(Opcodes.GETSTATIC, internalName, fieldName, "J")
    getter.visitInsn(Opcodes.LRETURN)
    getter.visitMaxs(2, 1)
    getter.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /**
   * A Kotlin `object` that carries real instance state (a non-static field):
   * the dual-identity trap. Must stay skipped (neither static-state OBJECT nor
   * instance-shadow-eligible).
   */
  private fun buildStatefulObjectNode(): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "com/example/StatefulObject", null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "INSTANCE", "Lcom/example/StatefulObject;", null, null).visitEnd()
    // Mutable instance state, observable through the singleton receiver.
    cw.visitField(Opcodes.ACC_PRIVATE, "counter", "I", null, null).visitEnd()
    val getC = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "getCounter", "()I", null, null)
    getC.visitCode()
    getC.visitVarInsn(Opcodes.ALOAD, 0)
    getC.visitFieldInsn(Opcodes.GETFIELD, "com/example/StatefulObject", "counter", "I")
    getC.visitInsn(Opcodes.IRETURN)
    getC.visitMaxs(1, 1)
    getC.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }
}
