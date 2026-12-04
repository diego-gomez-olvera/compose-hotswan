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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode

/**
 * The `Composer` the fixtures call. It has to be top level: production's owner guard is
 * `owner == "androidx/compose/runtime/Composer" || owner.endsWith("/Composer")`, and a nested
 * interface's internal name ends `…$Composer`, which the guard correctly rejects, so a nested
 * fixture would silently produce an empty slot walk and every assertion below would pass vacuously.
 * Being a plain JVM interface, it also lets the fixtures actually run.
 */
interface Composer {
  fun startRestartGroup(key: Int): Composer
  fun startMovableGroup(key: Int, data: Any?)
  fun changed(value: Any?): Boolean
  fun changedInstance(value: Any?): Boolean
  fun rememberedValue(): Any?
  fun endRestartGroup(): Any?
}

/**
 * A pushed body whose `$dirty` short circuit skips a slot advance the installed build always made is
 * repaired and applied, instead of being refused.
 *
 * Full and incremental compiles of the same source can emit two different shapes, and a flat list
 * of `Composer` slot-cursor calls sees the wrong one:
 *
 *  * Shape P, the `$changed` parameter prologue. Full compile: `changedInstance(p)`. Incremental:
 *    `if (($changed and 0b1000) != 0) changedInstance(p) else changed(p)`. The two arms are mutually
 *    exclusive, so exactly one runs and the cursor advances once, as in the full compile. The flat
 *    list counts two calls and reports a difference that does not exist.
 *  * Shape M, a `remember{}` / `Composer.cache` key in the body. Full compile: `changedInstance(p)`,
 *    unconditional. Incremental: `%dirty and 0b1110 == 0b0100 || (%dirty and 0b1000 != 0 &&
 *    %composer.changedInstance(p))`, a short circuit that skips the call, and with it the slot
 *    advance, on the `$dirty` fast path. The flat list sees the same call in the same place and
 *    reports nothing, yet this is the desync that takes the composition down.
 *
 * [ClassTable.slotWalk] models the walk instead: per step, can control get from the previous cursor
 * site to the next one without advancing here? A diamond folds back into the single advance it is; a
 * short circuit shows up as an advance the installed build made and the push does not. Where that is
 * the only disagreement, the skip edges are routed through a copy of the same call whose result is
 * discarded: the boolean the pushed body computes is untouched, and the cursor now advances on those
 * paths too, exactly as the installed body advanced it.
 *
 * The rewrite is applied to a copy and re-analysed: the repaired walk must match the installed
 * build's step for step, or the repair is discarded and the method is declined by name. The
 * executable tests below run all three bodies (APK, push, repaired) on a real JVM against a counting
 * `Composer`, over every `$dirty` polarity, and require the repaired body to return the push's
 * boolean and make the APK's number of cursor advances.
 */
class SlotWalkReconciliationTest {

  /** Counts cursor advances the way a real `SlotReader` would: one per slot-consuming call. */
  private class CountingComposer : Composer {
    var advances = 0
    override fun startRestartGroup(key: Int): Composer = this.also { advances++ }
    override fun startMovableGroup(key: Int, data: Any?) { advances++ }
    override fun changed(value: Any?): Boolean = true.also { advances++ }
    override fun changedInstance(value: Any?): Boolean = true.also { advances++ }
    override fun rememberedValue(): Any? = null.also { advances++ }
    override fun endRestartGroup(): Any? = null
  }

  private companion object {
    const val OWNER = "com/example/ProbeKt"
    val COMPOSER: String = Composer::class.java.name.replace('.', '/')
    const val DESC = "(Ljava/lang/Object;L__C__;I)Z"
    const val KEY = 4242

    /** Every `$dirty` polarity the short circuit branches on, plus a couple of neighbours. */
    val DIRTY_VALUES = listOf(0, 2, 4, 6, 8, 10, 12, 14, 0b1010, 0b0100 or 0b1000, 256, 256 or 8, 256 or 4)
  }

  private fun desc() = DESC.replace("__C__", COMPOSER)

  // ── fixtures ───────────────────────────────────────────────────────────────────────────────────

  /**
   * `probe(Object p, Composer c, int dirty): Boolean`, built the way the Compose compiler builds a
   * restart-group composable: open the group, decide `invalid`, then read a slot.
   *
   * @param shortCircuit emit the incremental compile's `$dirty` short circuit around the parameter
   *   comparison (shape M) instead of the full compile's unconditional call.
   * @param stabilityDiamond emit the incremental compile's stability either/or (shape P): one arm
   *   `changed`, the other `changedInstance`, on the same argument.
   * @param literal the constant this body carries, standing in for the user's edit.
   * @param skipPath reproduce Compose's own `if (shouldExecute(…)) … else skipToGroupEnd()`: the
   *   whole body, compared site included, sits under a branch that can bypass it entirely. This is
   *   the shape that makes an entry-anchored guardedness test useless, and the only fixture here that
   *   can tell the two anchors apart.
   */
  private fun probeClass(
    shortCircuit: Boolean = false,
    stabilityDiamond: Boolean = false,
    literal: String = "base",
    extraRememberedValue: Boolean = false,
    skipPath: Boolean = false,
  ): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "probe", desc(), null, null)
    mv.visitAnnotation("Landroidx/compose/runtime/internal/FunctionKeyMeta;", false).apply {
      visit("key", KEY)
      visitEnd()
    }
    mv.visitCode()
    mv.visitInsn(Opcodes.ICONST_0)
    mv.visitVarInsn(Opcodes.ISTORE, 3)
    mv.visitVarInsn(Opcodes.ALOAD, 1)
    mv.visitLdcInsn(KEY)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startRestartGroup", "(I)L$COMPOSER;", true)
    mv.visitVarInsn(Opcodes.ASTORE, 1)
    val lSkipped = Label()
    if (skipPath) {
      // `if (!shouldExecute) skipToGroupEnd()`: every cursor call below is bypassable from entry.
      mv.visitVarInsn(Opcodes.ILOAD, 2)
      mv.visitIntInsn(Opcodes.SIPUSH, 256)
      mv.visitInsn(Opcodes.IAND)
      mv.visitJumpInsn(Opcodes.IFNE, lSkipped)
      // …and one cursor call inside the body, which is what anchors the compared site locally.
      mv.visitVarInsn(Opcodes.ALOAD, 1)
      mv.visitLdcInsn(7)
      mv.visitInsn(Opcodes.ACONST_NULL)
      mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startMovableGroup", "(ILjava/lang/Object;)V", true)
    }

    val lTrue = Label()
    val lFalse = Label()
    val lEnd = Label()
    when {
      stabilityDiamond -> {
        // if (($dirty and 0b1000) != 0) changedInstance(p) else changed(p)
        val lInstance = Label()
        val lJoin = Label()
        mv.visitVarInsn(Opcodes.ILOAD, 2)
        mv.visitIntInsn(Opcodes.BIPUSH, 8)
        mv.visitInsn(Opcodes.IAND)
        mv.visitJumpInsn(Opcodes.IFNE, lInstance)
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "changed", "(Ljava/lang/Object;)Z", true)
        mv.visitJumpInsn(Opcodes.GOTO, lJoin)
        mv.visitLabel(lInstance)
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "changedInstance", "(Ljava/lang/Object;)Z", true)
        mv.visitLabel(lJoin)
        mv.visitVarInsn(Opcodes.ISTORE, 3)
      }
      shortCircuit -> {
        // ($dirty and 0b1110 == 0b0100) || (($dirty and 0b1000) != 0 && changedInstance(p))
        mv.visitVarInsn(Opcodes.ILOAD, 2)
        mv.visitIntInsn(Opcodes.BIPUSH, 14)
        mv.visitInsn(Opcodes.IAND)
        mv.visitInsn(Opcodes.ICONST_4)
        mv.visitJumpInsn(Opcodes.IF_ICMPEQ, lTrue)
        mv.visitVarInsn(Opcodes.ILOAD, 2)
        mv.visitIntInsn(Opcodes.BIPUSH, 8)
        mv.visitInsn(Opcodes.IAND)
        mv.visitJumpInsn(Opcodes.IFEQ, lFalse)
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "changedInstance", "(Ljava/lang/Object;)Z", true)
        mv.visitJumpInsn(Opcodes.IFEQ, lFalse)
        mv.visitLabel(lTrue)
        mv.visitInsn(Opcodes.ICONST_1)
        mv.visitJumpInsn(Opcodes.GOTO, lEnd)
        mv.visitLabel(lFalse)
        mv.visitInsn(Opcodes.ICONST_0)
        mv.visitLabel(lEnd)
        mv.visitVarInsn(Opcodes.ISTORE, 3)
      }
      else -> {
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "changedInstance", "(Ljava/lang/Object;)Z", true)
        mv.visitVarInsn(Opcodes.ISTORE, 3)
      }
    }
    repeat(if (extraRememberedValue) 2 else 1) {
      mv.visitVarInsn(Opcodes.ALOAD, 1)
      mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "rememberedValue", "()Ljava/lang/Object;", true)
      mv.visitInsn(Opcodes.POP)
    }
    mv.visitLdcInsn(literal)
    mv.visitInsn(Opcodes.POP)
    if (skipPath) mv.visitLabel(lSkipped)
    mv.visitVarInsn(Opcodes.ALOAD, 1)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endRestartGroup", "()Ljava/lang/Object;", true)
    mv.visitInsn(Opcodes.POP)
    mv.visitVarInsn(Opcodes.ILOAD, 3)
    mv.visitInsn(Opcodes.IRETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun parse(bytes: ByteArray): MethodNode {
    val node = ClassNode()
    org.objectweb.asm.ClassReader(bytes).accept(node, 0)
    return node.methods.first { it.name == "probe" }
  }

  /** Re-emit [m] as a loadable class. `getCommonSuperClass` is pinned so nothing has to be loaded. */
  private fun classOf(m: MethodNode): ByteArray {
    val cn = ClassNode()
    cn.version = Opcodes.V11
    cn.access = Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL
    cn.name = OWNER
    cn.superName = "java/lang/Object"
    cn.methods = listOf(m)
    val cw = object : ClassWriter(COMPUTE_MAXS or COMPUTE_FRAMES) {
      override fun getCommonSuperClass(type1: String, type2: String) = "java/lang/Object"
    }
    cn.accept(cw)
    return cw.toByteArray()
  }

  private class Loader : ClassLoader(SlotWalkReconciliationTest::class.java.classLoader) {
    fun define(name: String, bytes: ByteArray): Class<*> = defineClass(name, bytes, 0, bytes.size)
  }

  /** Run [m] for every `$dirty` polarity; return (result, cursor advances) per value. */
  private fun run(m: MethodNode): List<Pair<Boolean, Int>> {
    val cls = Loader().define(OWNER.replace('/', '.'), classOf(m))
    val fn = cls.getDeclaredMethod("probe", Any::class.java, Composer::class.java, Int::class.java)
    return DIRTY_VALUES.map { d ->
      val c = CountingComposer()
      val r = fn.invoke(null, Any(), c, d) as Boolean
      r to c.advances
    }
  }

  private fun align(apk: ByteArray, push: ByteArray) =
    ClassTable.alignSlotWalkToBaseline(parse(apk), parse(push))

  private fun walkOf(m: MethodNode) =
    ClassTable.slotWalk(m)!!.map { (if (it.unconditional) "" else "?") + it.names.sorted().joinToString("|") }

  // ── The repair ─────────────────────────────────────────────────────────────────────────────────

  @Test
  fun `THE POINT - a dirty short circuit is repaired, keeps the push's boolean, and makes the APK's advances`() {
    val apk = probeClass()
    val push = probeClass(shortCircuit = true, literal = "edited")
    val verdict = align(apk, push)
    assertTrue("SHAPE M must reconcile, not decline: $verdict", verdict is ClassTable.Companion.SlotWalkVerdict.Reconciled)
    val fixed = (verdict as ClassTable.Companion.SlotWalkVerdict.Reconciled).method
    assertEquals("one short-circuited site", 1, verdict.fixedSites)

    val apkRun = run(parse(apk))
    val pushRun = run(parse(push))
    val fixedRun = run(fixed)

    // The push genuinely under-advances; otherwise this whole fixture proves nothing.
    assertTrue(
      "the fixture must reproduce the defect: $pushRun vs $apkRun",
      pushRun.map { it.second } != apkRun.map { it.second },
    )
    assertEquals("the repaired body advances the cursor exactly as the APK does", apkRun.map { it.second }, fixedRun.map { it.second })
    assertEquals("the repaired body computes exactly what the PUSH computed", pushRun.map { it.first }, fixedRun.map { it.first })
  }

  @Test
  fun `THE POINT - the repaired body carries the user's edit`() {
    val verdict = align(probeClass(literal = "base"), probeClass(shortCircuit = true, literal = "edited"))
    val fixed = (verdict as ClassTable.Companion.SlotWalkVerdict.Reconciled).method
    val literals = fixed.instructions.toArray()
      .filterIsInstance<org.objectweb.asm.tree.LdcInsnNode>()
      .mapNotNull { it.cst as? String }
    assertTrue("the repair must not lose the edit: $literals", "edited" in literals)
    assertFalse("and must not resurrect the APK's constant", "base" in literals)
  }

  @Test
  fun `THE POINT - the repaired walk matches the APK step for step`() {
    val apk = probeClass()
    val push = probeClass(shortCircuit = true)
    assertEquals(listOf("startRestartGroup", "changedInstance", "rememberedValue"), walkOf(parse(apk)))
    assertEquals(listOf("startRestartGroup", "?changedInstance", "rememberedValue"), walkOf(parse(push)))
    val fixed = (align(apk, push) as ClassTable.Companion.SlotWalkVerdict.Reconciled).method
    assertEquals(walkOf(parse(apk)), walkOf(fixed))
  }

  @Test
  fun `THE POINT - a short circuit is still found inside Compose's own skippable body`() {
    // Every cursor call here is bypassable from method entry, because Compose's own
    // `if (shouldExecute(…)) … else skipToGroupEnd()` can skip the whole body. With guardedness
    // anchored at entry every site reads as conditional on both sides and no divergence is found.
    // Anchored at the previous cursor site (`startMovableGroup`, inside the body), the same site
    // reads unconditional in the APK and guarded in the push, which is the truth.
    val apk = probeClass(skipPath = true)
    val push = probeClass(skipPath = true, shortCircuit = true, literal = "edited")
    assertEquals(
      // `?startMovableGroup`: the group start is bypassable, because it sits under the skip
      // branch and its own anchor is `startRestartGroup`, before it. That is true of both compile
      // modes, so it compares equal; the point is the next step, which does not.
      listOf("startRestartGroup", "?startMovableGroup", "changedInstance", "rememberedValue"),
      walkOf(parse(apk)),
    )
    assertEquals(
      listOf("startRestartGroup", "?startMovableGroup", "?changedInstance", "rememberedValue"),
      walkOf(parse(push)),
    )
    val verdict = align(apk, push)
    assertTrue("a skippable body must not hide the short circuit: $verdict", verdict is ClassTable.Companion.SlotWalkVerdict.Reconciled)
    val fixed = (verdict as ClassTable.Companion.SlotWalkVerdict.Reconciled).method
    val apkRun = run(parse(apk))
    assertTrue("the fixture must reproduce the defect", run(parse(push)).map { it.second } != apkRun.map { it.second })
    assertEquals(apkRun.map { it.second }, run(fixed).map { it.second })
    assertEquals(run(parse(push)).map { it.first }, run(fixed).map { it.first })
    assertEquals("and the skip path itself must be unharmed", walkOf(parse(apk)), walkOf(fixed))
  }

  // ── Shape P: the difference that is not one ────────────────────────────────────────────────────

  @Test
  fun `a stability either-or is APPLIED, not declined - exactly one arm advances the cursor`() {
    val apk = probeClass()
    val push = probeClass(stabilityDiamond = true, literal = "edited")
    // The flat prologue rule sees a difference and would refuse this method…
    assertTrue(
      "the flat rule must be the thing being improved on",
      ClassTable.isParamPrologueSkewOnly(
        ClassTable.slotCursorCallSequence(parse(apk)),
        ClassTable.slotCursorCallSequence(parse(push)),
      ),
    )
    // …and the walk shows there is nothing to refuse: one step, unconditional, either name.
    assertEquals(listOf("startRestartGroup", "changed|changedInstance", "rememberedValue"), walkOf(parse(push)))
    assertEquals(ClassTable.Companion.SlotWalkVerdict.Aligned, align(apk, push))
    val apkRun = run(parse(apk))
    val pushRun = run(parse(push))
    assertEquals("and the two really do advance the cursor identically", apkRun.map { it.second }, pushRun.map { it.second })
  }

  // ── the refusals that must survive ─────────────────────────────────────────────────────────────

  @Test
  fun `a push that advances MORE than the APK is declined, never repaired`() {
    // APK short-circuited, push unconditional: the push would consume a slot the APK did not.
    val verdict = align(probeClass(shortCircuit = true), probeClass())
    assertTrue("must decline: $verdict", verdict is ClassTable.Companion.SlotWalkVerdict.Divergent)
    assertTrue(
      (verdict as ClassTable.Companion.SlotWalkVerdict.Divergent).detail,
      verdict.detail.contains("consume a slot the APK did not"),
    )
  }

  @Test
  fun `a genuinely different walk is NOT comparable, so layers 1+2 keep deciding it`() {
    val verdict = align(probeClass(), probeClass(extraRememberedValue = true))
    assertEquals(ClassTable.Companion.SlotWalkVerdict.NotComparable, verdict)
  }

  @Test
  fun `an ordinary same-mode edit is Aligned - nothing is declined and nothing is rewritten`() {
    assertEquals(
      ClassTable.Companion.SlotWalkVerdict.Aligned,
      align(probeClass(literal = "base"), probeClass(literal = "edited")),
    )
  }

  // ── the real swap, end to end through ClassTable ───────────────────────────────────────────────

  private fun tableWithApk(apk: ByteArray) = ClassTable().apply {
    setArtClassProbe { _ -> false }
    setBaselineBytesProbe { name -> if (name == OWNER) apk else null }
  }

  private fun installed(t: ClassTable): MethodNode? =
    t.findInterpretedClass(OWNER)?.findDeclaredMethod("probe${desc()}")

  @Test
  fun `THE POINT - the swap installs the REPAIRED body and declines nothing`() {
    val apk = probeClass()
    val table = tableWithApk(apk)
    table.installNewFromBytecode(apk)
    val delta = table.swapAndCollectComposableKeyDelta(probeClass(shortCircuit = true, literal = "edited"))
    assertEquals(
      "nothing may be refused once it can be repaired",
      emptyList<String>(),
      delta.declinedMethods.map { it.method },
    )
    assertEquals(listOf("$OWNER.probe"), delta.reconciledMethods)
    val m = assertNotNull(installed(table)).let { installed(table)!! }
    assertEquals("the installed body walks the APK's walk", walkOf(parse(apk)), walkOf(m))
    assertEquals("…and carries the edit", apkAdvances(apk), run(m).map { it.second })
  }

  private fun apkAdvances(apk: ByteArray) = run(parse(apk)).map { it.second }

  @Test
  fun `an unrepairable divergence still keeps the APK body and is still named`() {
    // APK short-circuited, push unconditional: the direction the walk refuses.
    val apk = probeClass(shortCircuit = true, literal = "base")
    val table = tableWithApk(apk)
    table.installNewFromBytecode(apk)
    val delta = table.swapAndCollectComposableKeyDelta(probeClass(literal = "edited"))
    assertEquals(listOf("$OWNER.probe"), delta.declinedMethods.map { it.method })
    assertEquals(emptyList<String>(), delta.reconciledMethods)
    val literals = installed(table)!!.instructions.toArray()
      .filterIsInstance<org.objectweb.asm.tree.LdcInsnNode>().mapNotNull { it.cst as? String }
    assertTrue("the APK body is what stays installed: $literals", "base" in literals)
  }

  @Test
  fun `reload 2 of the same file is still repaired - the comparand is the APK, not the previous push`() {
    val apk = probeClass()
    val table = tableWithApk(apk)
    table.installNewFromBytecode(apk)
    table.swapAndCollectComposableKeyDelta(probeClass(shortCircuit = true, literal = "e1"))
    val second = table.swapAndCollectComposableKeyDelta(probeClass(shortCircuit = true, literal = "e2"))
    assertEquals(listOf("$OWNER.probe"), second.reconciledMethods)
    assertEquals(apkAdvances(apk), run(installed(table)!!).map { it.second })
  }

  @Test
  fun `with no APK probe wired the analysis is inert - desktop and tests behave exactly as before`() {
    val table = ClassTable().apply { setArtClassProbe { _ -> false } }
    table.installNewFromBytecode(probeClass())
    val delta = table.swapAndCollectComposableKeyDelta(probeClass(shortCircuit = true, literal = "edited"))
    assertEquals(emptyList<String>(), delta.declinedMethods.map { it.method })
    assertEquals(emptyList<String>(), delta.reconciledMethods)
  }
}
