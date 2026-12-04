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
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * Contract tests for [RFieldRefScanner], which guards the hot-reload pipeline against the
 * new-resource crash chain (see its KDoc for the symptom path). These tests pin three invariants:
 *
 *   1. AAPT-shaped owners (last segment `R$<lower>`) get matched on `GETSTATIC` ops.
 *   2. Non-R owners (user classes, Kotlin stdlib, etc.) are never reported, no matter how many
 *      GETSTATIC ops the class has.
 *   3. The `isRClassOwner` predicate is strict: `MyR$Inner` (a developer class shaped like R) is
 *      not mistaken for an AAPT resource ID class.
 *
 * The bytecode is synthetic, as in [SyntheticBytecode], so the suite needs no external compile step
 * (no `assembleDebugAndroidTest`, no kotlinc on the side). ASM [ClassWriter] in COMPUTE_MAXS mode is
 * sufficient: the scanner does not verify the class, it only walks its instructions.
 */
class RFieldRefScannerTest {

  // ─── owner-pattern predicate ────────────────────────────────────────────

  @Test fun `isRClassOwner matches all AAPT resource types`() {
    // Every AAPT-generated `R$` resource type, including the less common ones.
    for (type in AAPT_TYPES) {
      val owner = "com/example/R\$$type"
      assertTrue("$owner should match", RFieldRefScanner.isRClassOwner(owner))
    }
  }

  @Test fun `isRClassOwner rejects parent R without a resource-type suffix`() {
    // Bare `R` is the parent class AAPT2 generates: its only members are the
    // nested `R$*` types (no real fields), so `GETSTATIC R.foo` is never
    // emitted by kotlinc against an Android resource ID. Allowing it through
    // would mean false-positives against any developer class named `R`.
    assertFalse(RFieldRefScanner.isRClassOwner("com/example/R"))
  }

  @Test fun `isRClassOwner rejects developer-named classes that resemble R$`() {
    // `MyR$Foo`, `RetryR$Companion`, etc.: the last segment is not exactly `R$<x>`.
    assertFalse(RFieldRefScanner.isRClassOwner("com/example/MyR\$Foo"))
    assertFalse(RFieldRefScanner.isRClassOwner("com/example/Retry\$Companion"))
  }

  @Test fun `isRClassOwner rejects R with non-lowercase suffix`() {
    // AAPT type names are always lowercase identifiers. `R$Companion`, `R$1`
    // (anonymous nest), `R$WhenMappings` etc. are not resource ID classes:
    // they're developer-side inner classes nested under a class literally
    // named `R`. We don't want to flag those.
    assertFalse(RFieldRefScanner.isRClassOwner("com/example/R\$Companion"))
    assertFalse(RFieldRefScanner.isRClassOwner("com/example/R\$1"))
    assertFalse(RFieldRefScanner.isRClassOwner("com/example/R\$WhenMappings"))
  }

  @Test fun `isRClassOwner rejects classes with no package`() {
    // Edge case: a bare class name with no slash. Still must end in `R$<lower>`
    // to qualify (defaults to matching by last segment, which is the whole
    // name when there's no slash).
    assertTrue(RFieldRefScanner.isRClassOwner("R\$string"))
    assertFalse(RFieldRefScanner.isRClassOwner("Foo"))
  }

  // ─── single-R reference ─────────────────────────────────────────────────

  @Test fun `scan finds single R$string GETSTATIC reference`() {
    val bytes = classWithGetStatic(
      owner = "com/example/R\$string",
      name = "hello",
      desc = "I",
    )
    val refs = RFieldRefScanner.scan(bytes)
    assertEquals(1, refs.size)
    assertEquals("com/example/R\$string", refs[0].owner)
    assertEquals("hello", refs[0].name)
    assertEquals("I", refs[0].desc)
  }

  @Test fun `scan finds R$drawable and R$color in the same method`() {
    val bytes = classWithGetStatics(
      "com/example/R\$drawable" to ("ic_launcher" to "I"),
      "com/example/R\$color" to ("primary" to "I"),
    )
    val refs = RFieldRefScanner.scan(bytes)
    assertEquals(2, refs.size)
    val byName = refs.associateBy { "${it.owner}.${it.name}" }
    assertTrue(
      "ic_launcher expected; got $byName",
      byName.containsKey("com/example/R\$drawable.ic_launcher"),
    )
    assertTrue(
      "primary expected; got $byName",
      byName.containsKey("com/example/R\$color.primary"),
    )
  }

  @Test fun `scan handles R$styleable int array fields`() {
    // `R$styleable` is the one resource-type class where AAPT emits array
    // fields (`public static final int[] Foo = {…}`). The descriptor is
    // `[I`, not `I`. We still must catch it.
    val bytes = classWithGetStatic(
      owner = "com/example/R\$styleable",
      name = "MyView",
      desc = "[I",
    )
    val refs = RFieldRefScanner.scan(bytes)
    assertEquals(1, refs.size)
    assertEquals("[I", refs[0].desc)
  }

  // ─── deduplication + order ──────────────────────────────────────────────

  @Test fun `scan dedupes the same field referenced multiple times`() {
    // Same `(owner, name, desc)` referenced from two different sites in the
    // same method should appear once.
    val bytes = classWithGetStatics(
      "com/example/R\$string" to ("hello" to "I"),
      "com/example/R\$string" to ("hello" to "I"),
    )
    val refs = RFieldRefScanner.scan(bytes)
    assertEquals(1, refs.size)
  }

  @Test fun `scan preserves first-encounter order`() {
    val bytes = classWithGetStatics(
      "com/example/R\$string" to ("alpha" to "I"),
      "com/example/R\$color" to ("beta" to "I"),
      "com/example/R\$string" to ("gamma" to "I"),
    )
    val refs = RFieldRefScanner.scan(bytes)
    assertEquals(3, refs.size)
    assertEquals("alpha", refs[0].name)
    assertEquals("beta", refs[1].name)
    assertEquals("gamma", refs[2].name)
  }

  // ─── exclusions ─────────────────────────────────────────────────────────

  @Test fun `scan ignores non-R GETSTATIC references`() {
    // `kotlin/Unit.INSTANCE` GETSTATIC is on every recompose path. We must
    // not flag it: pre-flight only cares about resources.
    val bytes = classWithGetStatic(
      owner = "kotlin/Unit",
      name = "INSTANCE",
      desc = "Lkotlin/Unit;",
    )
    assertEquals(0, RFieldRefScanner.scan(bytes).size)
  }

  @Test fun `scan ignores GETFIELD even on an R dollar owner`() {
    // AAPT generates `public static final`: there's no instance-state path
    // and verifier rejects GETFIELD against a static field. We narrow to
    // GETSTATIC anyway in case some obfuscator pass rewrites the access.
    val bytes = classWithFieldInsn(
      opcode = Opcodes.GETFIELD,
      owner = "com/example/R\$string",
      name = "hello",
      desc = "I",
    )
    assertEquals(0, RFieldRefScanner.scan(bytes).size)
  }

  @Test fun `scan handles a class with zero GETSTATIC instructions`() {
    val bytes = emptyMethodClass()
    assertEquals(0, RFieldRefScanner.scan(bytes).size)
  }

  // ─── error tolerance ────────────────────────────────────────────────────

  @Test fun `scan returns empty on malformed input rather than throwing`() {
    // Caller upstream validates class shape via peekClassName; this is just
    // an extra paranoia layer so a malformed payload (truncated, wrong
    // header) doesn't escape the scanner as an unchecked exception into the
    // reload handler.
    val refs = RFieldRefScanner.scan(byteArrayOf(0x00, 0x01, 0x02, 0x03))
    assertTrue(refs.isEmpty())
  }

  // ─── helpers ────────────────────────────────────────────────────────────

  private fun classWithGetStatic(owner: String, name: String, desc: String): ByteArray =
    classWithFieldInsn(Opcodes.GETSTATIC, owner, name, desc)

  private fun classWithFieldInsn(
    opcode: Int,
    owner: String,
    name: String,
    desc: String,
  ): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, "com/example/Holder", null, "java/lang/Object", null)
    val mv: MethodVisitor = cw.visitMethod(
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "use",
      "()V",
      null,
      null,
    )
    mv.visitCode()
    mv.visitFieldInsn(opcode, owner, name, desc)
    if (opcode == Opcodes.GETFIELD) {
      // Verifier needs the GETFIELD source on the stack; push and pop a fake
      // null to keep frame-compute happy. The scanner doesn't verify, but
      // ClassWriter's COMPUTE_FRAMES does.
      mv.visitInsn(Opcodes.POP)
    } else {
      // GETSTATIC pushes the field value; pop it.
      mv.visitInsn(Opcodes.POP)
    }
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(1, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun classWithGetStatics(
    vararg refs: Pair<String, Pair<String, String>>,
  ): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, "com/example/Holder", null, "java/lang/Object", null)
    val mv = cw.visitMethod(
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "use",
      "()V",
      null,
      null,
    )
    mv.visitCode()
    for ((owner, fieldDesc) in refs) {
      val (name, desc) = fieldDesc
      mv.visitFieldInsn(Opcodes.GETSTATIC, owner, name, desc)
      mv.visitInsn(if (desc == "J" || desc == "D") Opcodes.POP2 else Opcodes.POP)
    }
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(2, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun emptyMethodClass(): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, "com/example/Empty", null, "java/lang/Object", null)
    val mv = cw.visitMethod(
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "noop",
      "()V",
      null,
      null,
    )
    mv.visitCode()
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  private companion object {
    /**
     * Every AAPT-generated resource type. List taken from the AAPT2
     * `ResourceType` enum source. Excludes the few that AAPT collapses
     * (`raw` vs `raws`); only canonical R$* class suffixes are listed.
     */
    val AAPT_TYPES = listOf(
      "anim", "animator", "array", "attr", "bool", "color", "dimen",
      "drawable", "font", "fraction", "id", "integer", "interpolator",
      "layout", "menu", "mipmap", "navigation", "plurals", "raw",
      "string", "style", "styleable", "transition", "xml",
    )
  }
}
