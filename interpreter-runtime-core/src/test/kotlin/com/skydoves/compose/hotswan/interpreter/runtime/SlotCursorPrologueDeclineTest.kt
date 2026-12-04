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
import com.skydoves.compose.hotswan.protocol.Messages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode

/**
 * A method whose slot walk cannot be proven compatible with the APK is declined by name.
 *
 * `Composer.changed(Any?)` and `changedInstance(Any?)` consume a slot (Compose's `LinkComposer.kt`:
 * `if (nextSlot() != value) { updateValue(value); true }`). Kotlin's incremental compilation of an
 * unchanged file can fall back to the runtime-`$stable` shape and emit one extra parameter
 * comparison beside what a whole-module compile produces from identical source. When the APK wrote
 * slot *N* and the pushed body consumes one slot fewer, `rememberedValue()` returns the wrong slot,
 * the `CHECKCAST` throws, Compose drops the root composition and the recomposer stays `Inactive`,
 * so every later edit is ignored too.
 *
 * The rule is prologue-only, which keeps it additive: a compile-mode skew differs only inside the
 * `$changed` prologue, while a source edit that genuinely changes the slot walk (a new `remember{}`,
 * child composable or provider) changes the tail and is never declined by this rule.
 *
 * Two comparand rules come with it:
 *  1. the diff is against the APK baseline (`setBaselineBytesProbe`), not the previous push;
 *     otherwise reload 2 of the same file compares incremental with incremental and misses the
 *     divergence (`reload 2 is still declined`, below);
 *  2. guardedness and consumption are modelled explicitly, because `composeStructureFingerprint`
 *     drops every jump and excludes `changed*` by design, so "one more slot consumed" is invisible
 *     to the structural gate.
 */
class SlotCursorPrologueDeclineTest {

  private companion object {
    const val OWNER = "com/example/ForYouScreenKt"

    /** Short names for the two decline causes (see [ClassTable.DeclineRemedy]). */
    val SKEW = ClassTable.DeclineRemedy.COMPILE_MODE_SKEW
    val SHAPE = ClassTable.DeclineRemedy.SLOT_SHAPE_CHANGE
    const val COMPOSER = "androidx/compose/runtime/Composer"
    const val FUNCTION_KEY_META = "Landroidx/compose/runtime/internal/FunctionKeyMeta;"
    const val KEY = 424242
  }

  // ── fixtures ────────────────────────────────────────────────────────────────────────────────────

  /**
   * One restart-group `@Composable`, built the way the Compose compiler builds one:
   * `startRestartGroup`, then the `$changed` parameter-comparison prologue, then the body, whose
   * `remember{}` is the `rememberedValue()`/`updateRememberedValue()` pair that reads the slot the
   * prologue moved past.
   */
  private fun screen(
    prologue: List<String> = listOf("changedInstance"),
    literal: String = "hello",
    extraChildCall: String? = null,
    extraRemember: Boolean = false,
  ): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    val mv = cw.visitMethod(
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "TopicSelection",
      "(Ljava/lang/String;L$COMPOSER;I)V",
      null,
      null,
    )
    mv.visitAnnotation(FUNCTION_KEY_META, false).apply {
      visit("key", KEY)
      visitEnd()
    }
    mv.visitCode()
    mv.visitVarInsn(Opcodes.ALOAD, 1)
    mv.visitLdcInsn(KEY)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startRestartGroup", "(I)L$COMPOSER;", true)
    mv.visitVarInsn(Opcodes.ASTORE, 1)
    for (call in prologue) {
      val skip = Label()
      mv.visitVarInsn(Opcodes.ALOAD, 1)
      mv.visitVarInsn(Opcodes.ALOAD, 0)
      mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, call, "(Ljava/lang/Object;)Z", true)
      mv.visitJumpInsn(Opcodes.IFEQ, skip)
      mv.visitLabel(skip)
    }
    // ── the tail: what actually reads the slot table ──
    repeat(if (extraRemember) 2 else 1) {
      mv.visitVarInsn(Opcodes.ALOAD, 1)
      mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "rememberedValue", "()Ljava/lang/Object;", true)
      mv.visitInsn(Opcodes.POP)
      mv.visitVarInsn(Opcodes.ALOAD, 1)
      mv.visitInsn(Opcodes.ACONST_NULL)
      mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "updateRememberedValue", "(Ljava/lang/Object;)V", true)
    }
    mv.visitLdcInsn(literal)
    mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/example/TextKt", "Text", "(Ljava/lang/String;)V", false)
    if (extraChildCall != null) {
      mv.visitVarInsn(Opcodes.ALOAD, 1)
      mv.visitLdcInsn(7)
      mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startReplaceGroup", "(I)V", true)
    }
    mv.visitVarInsn(Opcodes.ALOAD, 1)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endRestartGroup", "()Ljava/lang/Object;", true)
    mv.visitInsn(Opcodes.POP)
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** A table whose APK baseline is [apk]: the production wiring, minus Android. */
  private fun tableWithApk(apk: ByteArray?): ClassTable = ClassTable().apply {
    setArtClassProbe { _ -> false }
    if (apk != null) setBaselineBytesProbe { name -> if (name == OWNER) apk else null }
  }

  private fun literalOf(m: MethodNode): String? {
    val it = m.instructions.iterator()
    while (it.hasNext()) {
      val insn = it.next()
      if (insn is org.objectweb.asm.tree.LdcInsnNode && insn.cst is String) return insn.cst as String
    }
    return null
  }

  private fun methodOf(table: ClassTable): MethodNode? =
    table.findInterpretedClass(OWNER)?.findDeclaredMethod("TopicSelection(Ljava/lang/String;L$COMPOSER;I)V")

  private fun parse(bytes: ByteArray): MethodNode {
    val node = ClassNode()
    org.objectweb.asm.ClassReader(bytes).accept(node, 0)
    return node.methods.first { it.name == "TopicSelection" }
  }

  // ── the seam that matters: the real swap ────────────────────────────────────────────────────────

  @Test
  fun `a prologue-only skew against the APK is DECLINED, named, and keeps the APK body`() {
    val apk = screen(prologue = listOf("changedInstance"), literal = "apk-text")
    val table = tableWithApk(apk)
    table.swapAndCollectComposableKeyDelta(apk)
    // the incremental reload build: one extra parameter comparison, and it carries the user's edit
    val pushed = screen(prologue = listOf("changedInstance", "changed"), literal = "edited-text")

    val delta = table.swapAndCollectComposableKeyDelta(pushed)

    assertEquals(listOf("$OWNER.TopicSelection"), delta.declinedMethods.map { it.method })
    assertTrue("a declined method may not be reported as applied work", delta.structuralKeys.isEmpty())
    assertTrue(delta.bodyChangedKeys.isEmpty())
    // The load-bearing assertion: the table kept the APK body, which is slot-identical by
    // construction. Asserting only on `declinedMethods` would pass with the desync installed.
    val installed = methodOf(table)
    assertNotNull(installed)
    assertEquals("the APK body must still be the one that runs", "apk-text", literalOf(installed!!))
  }

  /**
   * A declined push may not be claimed as "held", or the pusher stops offering it.
   *
   * The held-class query lets the pusher skip every class the process reports holding at the
   * offered digest. A decline keeps the APK's body for that method, so the process is not running
   * the pushed bytes, and recording them would make every later push skip the class on a claim that
   * was never true. A missing guard has no other visible symptom, which is why it needs this test.
   */
  @Test
  fun `a declined push is never claimed as held, so the pusher keeps offering it`() {
    val apk = screen(prologue = listOf("changedInstance"), literal = "apk-text")
    val table = tableWithApk(apk)
    table.swapAndCollectComposableKeyDelta(apk)
    assertEquals(
      "the baseline push installed cleanly, so the process does hold those bytes",
      sha256(apk),
      table.heldClassDigest(OWNER),
    )

    val pushed = screen(prologue = listOf("changedInstance", "changed"), literal = "edited-text")
    val delta = table.swapAndCollectComposableKeyDelta(pushed)

    assertTrue("fixture check: this push must decline", delta.declinedMethods.isNotEmpty())
    assertNotEquals(
      "a declined body is not what the process runs — claiming it would silence the re-send",
      sha256(pushed),
      table.heldClassDigest(OWNER),
    )
    assertNull(
      // A decline generally leaves a mixed body: the retained body for the declined method and the
      // pushed body for every other method, byte-for-byte neither artefact. Reporting the APK digest
      // would let a reverted file be skipped as already held, so the process reports `null` ("cannot
      // speak for this class"), and an unknown class is never skipped. See
      // `ClassTable.declinedBodyClasses`.
      "a declined class holds neither artefact whole, so the process must not speak for it at all",
      table.heldClassDigest(OWNER),
    )
  }

  private fun sha256(bytes: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

  @Test
  fun `reload 2 is still declined — the comparand is the APK, not the previous push`() {
    // `ClassTable` diffs against `classes[name]`, which `applyShapeAndMethodTable` overwrites on
    // reload 1. Diffing `prior` would make this second push incremental-vs-incremental ⇒ equal ⇒
    // silently applied, with the desync still there and zero signal anywhere.
    val apk = screen(prologue = listOf("changedInstance"), literal = "apk-text")
    val table = tableWithApk(apk)
    table.swapAndCollectComposableKeyDelta(apk)
    table.swapAndCollectComposableKeyDelta(screen(prologue = listOf("changedInstance", "changed"), literal = "edit-1"))

    val second = table.swapAndCollectComposableKeyDelta(
      screen(prologue = listOf("changedInstance", "changed"), literal = "edit-2"),
    )

    assertEquals(listOf("$OWNER.TopicSelection"), second.declinedMethods.map { it.method })
    assertEquals("still the APK body after two divergent pushes", "apk-text", literalOf(methodOf(table)!!))
  }

  // ── the no-regression half: what must never be declined ─────────────────────────────────────────

  @Test
  fun `a body-only edit compiled in the SAME mode is applied, exactly as before`() {
    val apk = screen(prologue = listOf("changedInstance"), literal = "apk-text")
    val table = tableWithApk(apk)
    table.swapAndCollectComposableKeyDelta(apk)

    val delta = table.swapAndCollectComposableKeyDelta(
      screen(prologue = listOf("changedInstance"), literal = "edited-text"),
    )

    assertTrue("an ordinary push must decline nothing", delta.declinedMethods.isEmpty())
    assertEquals(listOf(KEY), delta.bodyChangedKeys)
    assertEquals("edited-text", literalOf(methodOf(table)!!))
  }

  @Test
  fun `a REAL slot-shape change (an added remember) is applied, not declined`() {
    // A user edit that genuinely changes the slot walk changes the tail, which the prologue rule
    // does not match, so it is applied. Declining it would withhold a real edit.
    val apk = screen(prologue = listOf("changedInstance"), literal = "apk-text")
    val table = tableWithApk(apk)
    table.swapAndCollectComposableKeyDelta(apk)

    val delta = table.swapAndCollectComposableKeyDelta(
      screen(prologue = listOf("changedInstance"), literal = "apk-text", extraRemember = true),
    )

    assertTrue("a real slot-shape change must never be declined", delta.declinedMethods.isEmpty())
    assertEquals(listOf(KEY), delta.structuralKeys)
  }

  /**
   * A moved tail does not make an extra prologue `changed` harmless.
   *
   * The extra `changed` is a data slot of the restart group itself, inserted ahead of a memoised
   * lambda such as a `LaunchedEffect` block: `Composer.changed(value)` writes the boxed argument
   * into the slot that lambda lives in, and the next `rememberedValue()` hands it back as a
   * `ClassCastException` on every recomposition. Layer 3 already declines that harm when both walks
   * have the same length (`SlotWalkVerdict.Divergent`, [ClassTable.alignSlotWalkToBaseline]); a
   * length difference is declined for the same reason, per method, so every other method in the
   * push still lands.
   *
   * The counterweight (a structural edit that moves only child groups, which Compose re-keys
   * positionally and which never moves a data slot) is asserted below and in
   * [DataSlotWalkDivergenceDeclineTest].
   */
  @Test
  fun `a prologue skew is declined even when a child group ALSO moved - the tail moving does not make it safe`() {
    val apk = screen(prologue = listOf("changedInstance"), literal = "apk-text")
    val table = tableWithApk(apk)
    table.swapAndCollectComposableKeyDelta(apk)

    val delta = table.swapAndCollectComposableKeyDelta(
      screen(prologue = listOf("changedInstance", "changed"), literal = "apk-text", extraChildCall = "Spacer"),
    )

    assertEquals(
      "the extra prologue `changed` displaces the remember{} slot the APK wrote — decline it",
      listOf("$OWNER.TopicSelection"),
      delta.declinedMethods.map { it.method },
    )
    assertEquals("and the APK body is what stays installed", "apk-text", literalOf(methodOf(table)!!))
  }

  @Test
  fun `a structural edit that moves ONLY a child group is applied, not declined`() {
    // The anti-over-decline half of the rule above, and the single most common structural edit
    // there is (`if (cond) { Child() }`). A child group lives in its own data range and Compose's
    // `Pending` re-keys it positionally, so the parent's own slot cursor never moves.
    val apk = screen(prologue = listOf("changedInstance"), literal = "apk-text")
    val table = tableWithApk(apk)
    table.swapAndCollectComposableKeyDelta(apk)

    val delta = table.swapAndCollectComposableKeyDelta(
      screen(prologue = listOf("changedInstance"), literal = "edited", extraChildCall = "Spacer"),
    )

    assertTrue("a child-group-only edit must never be declined", delta.declinedMethods.isEmpty())
    assertEquals(listOf(KEY), delta.structuralKeys)
    assertEquals("and the edit really landed", "edited", literalOf(methodOf(table)!!))
  }

  @Test
  fun `with no baseline probe wired the check is inert and the push behaves exactly as before`() {
    // Desktop, tests, and any host without a baseline source. An unwired probe must never refuse.
    val table = tableWithApk(null)
    table.swapAndCollectComposableKeyDelta(screen(prologue = listOf("changedInstance"), literal = "apk-text"))

    val delta = table.swapAndCollectComposableKeyDelta(
      screen(prologue = listOf("changedInstance", "changed"), literal = "edited-text"),
    )

    assertTrue(delta.declinedMethods.isEmpty())
    assertEquals("edited-text", literalOf(methodOf(table)!!))
  }

  @Test
  fun `a brand-new class absent from the APK is never declined`() {
    val table = ClassTable().apply {
      setArtClassProbe { _ -> false }
      setBaselineBytesProbe { _ -> null } // wired, but this class is not in the baseline
    }
    val delta = table.swapAndCollectComposableKeyDelta(screen(prologue = listOf("changedInstance", "changed")))
    assertTrue(delta.declinedMethods.isEmpty())
  }

  // ── the pure rules ──────────────────────────────────────────────────────────────────────────────

  @Test
  fun `slotCursorCallSequence records the cursor-moving calls in order, owner-guarded`() {
    val seq = ClassTable.slotCursorCallSequence(parse(screen(prologue = listOf("changedInstance", "changed"))))
    assertEquals(
      listOf("startRestartGroup", "changedInstance", "changed", "rememberedValue", "updateRememberedValue"),
      seq,
    )
    // `endRestartGroup` reads no slot and must not be in it; nor may a same-named user call.
    assertFalse("endRestartGroup is not cursor-moving", seq.contains("endRestartGroup"))
  }

  @Test
  fun `isParamPrologueSkewOnly fires ONLY on a prologue difference with an equal tail`() {
    val base = listOf("startRestartGroup", "changedInstance", "rememberedValue")
    assertTrue(
      "one extra parameter comparison, same tail — this is the compile-mode skew",
      ClassTable.isParamPrologueSkewOnly(base, listOf("startRestartGroup", "changedInstance", "changed", "rememberedValue")),
    )
    assertTrue(
      "…and in the other direction too: a full-compiled push onto an incrementally built APK",
      ClassTable.isParamPrologueSkewOnly(listOf("startRestartGroup", "changedInstance", "changed", "rememberedValue"), base),
    )
    assertFalse("identical shapes are not a skew", ClassTable.isParamPrologueSkewOnly(base, base))
    assertFalse(
      "a TAIL difference is a real shape change and must be applied",
      ClassTable.isParamPrologueSkewOnly(base, listOf("startRestartGroup", "changedInstance", "rememberedValue", "rememberedValue")),
    )
    assertFalse(
      "a tail difference does not become benign just because the prologue also moved",
      ClassTable.isParamPrologueSkewOnly(
        base,
        listOf("startRestartGroup", "changedInstance", "changed", "rememberedValue", "startReplaceGroup"),
      ),
    )
    assertFalse(
      "no restart group ⇒ no prologue ⇒ nothing here is attributable to the compile mode",
      ClassTable.isParamPrologueSkewOnly(listOf("rememberedValue"), listOf("changed", "rememberedValue")),
    )
  }

  @Test
  fun `appendDeclinedMethods is byte-identical when nothing was declined, and names them when it was`() {
    // `hostJvm` is stated explicitly at every call below: the parameter has no default so this pin
    // cannot drift onto one platform unnoticed (a host JVM answers `true`). Both platforms are
    // exercised here; the device's exact sentence is pinned byte-for-byte in
    // `RefusedClassNotCountedTest`.
    val existing = "skipped 2 R-referencing class(es)"
    for (hostJvm in booleanArrayOf(false, true)) {
      assertSame(
        "hostJvm=$hostJvm: an ordinary push must carry the pre-existing message unchanged — this is " +
          "the no-regression proof, and it holds on both platforms",
        existing,
        HotSwanV2Server.appendDeclinedMethods(existing, emptyMap(), hostJvm),
      )
      assertEquals("", HotSwanV2Server.appendDeclinedMethods("", emptyMap(), hostJvm))

      val one = HotSwanV2Server.appendDeclinedMethods("", mapOf("com/x/AKt.TopicSelection" to SKEW), hostJvm)
      assertTrue("names the method: $one", one.contains("com/x/AKt.TopicSelection"))
      assertTrue("says it was NOT applied: $one", one.contains("NOT applied"))
      assertTrue("names the remedy that is known to work: $one", one.contains("build/kotlin"))

      val both = HotSwanV2Server.appendDeclinedMethods(existing, mapOf("b" to SKEW, "a" to SKEW), hostJvm)
      assertTrue("the R-class skip is not dropped: $both", both.contains(existing))
      // The refusal leads: the R-class skip can list hundreds of ride-along classes, and the one
      // sentence saying "your edit is not live" must not be what a truncating reader drops.
      assertTrue("the refusal leads: $both", both.startsWith("hotswan: 2 method(s) NOT applied"))
      assertTrue("deterministic order: $both", both.contains("a, b"))
    }
    assertTrue(
      "the device path still names the APK",
      HotSwanV2Server.appendDeclinedMethods("", mapOf("com/x/AKt.F" to SKEW), false).contains("installed APK"),
    )
  }

  /**
   * The printed remedy is the one the runtime computed, and it terminates.
   *
   * For [ClassTable.DeclineRemedy.SLOT_SHAPE_CHANGE] a non-incremental module rebuild does not help:
   * deleting `<module>/build/kotlin`, or the module's whole `build` directory, reproduces the same
   * decline, so prescribing it would loop forever. The remedy must travel with the verdict.
   */
  @Test
  fun `a slot-shape decline is never told to rebuild the module, and a mixed batch says both`() {
    for (hostJvm in booleanArrayOf(false, true)) {
      val shape = HotSwanV2Server.appendDeclinedMethods("", mapOf("com/x/AKt.F" to SHAPE), hostJvm)
      assertTrue("names the method: $shape", shape.contains("com/x/AKt.F"))
      assertFalse(
        "hostJvm=$hostJvm: this cause is NOT a compile-mode skew and no module rebuild clears it — " +
          "prescribing one would loop forever: $shape",
        shape.contains("build/kotlin"),
      )
      assertFalse(
        "hostJvm=$hostJvm: nor is it the incremental-vs-full story, which the guard never " +
          "established for this cause: $shape",
        shape.contains("compiled incrementally"),
      )
      assertTrue(
        "hostJvm=$hostJvm: it must say the thing that actually terminates: $shape",
        shape.contains(if (hostJvm) "Rebuild and relaunch" else "Rebuild and reinstall"),
      )

      // A batch may decline for both causes at once. Averaging them into one sentence would be
      // untrue for one half, so each cause names its own methods and its own remedy.
      val mixed = HotSwanV2Server.appendDeclinedMethods(
        "",
        mapOf("com/x/AKt.Shaped" to SHAPE, "com/x/AKt.Skewed" to SKEW),
        hostJvm,
      )
      assertTrue("skew half kept its remedy: $mixed", mixed.contains("build/kotlin"))
      assertTrue(
        "shape half kept its own: $mixed",
        mixed.contains(if (hostJvm) "Rebuild and relaunch" else "Rebuild and reinstall"),
      )
      assertTrue("each cause names only its own method: $mixed", mixed.contains("NOT applied — com/x/AKt.Shaped."))
      assertTrue(mixed.contains("NOT applied — com/x/AKt.Skewed."))
    }
  }

  /** Lambda classes withheld with a declined owner are reported, and only then. */
  @Test
  fun `withheld lambda classes are reported, and a push that withholds none says nothing about them`() {
    val silent = HotSwanV2Server.appendDeclinedMethods("", mapOf("com/x/AKt.F" to SKEW), false, 0)
    assertFalse("no withholding, no sentence: $silent", silent.contains("nested lambda class"))
    val loud = HotSwanV2Server.appendDeclinedMethods("", mapOf("com/x/AKt.F" to SKEW), false, 3)
    assertTrue("counts them: $loud", loud.contains("3 nested lambda class(es)"))
    assertTrue("and says why: $loud", loud.contains("one compilation"))
  }

  /**
   * The `appendDeclinedMethods` wiring, end to end, on both platforms.
   *
   * The pure-builder pins above are handed `hostJvm`, so they cannot notice the server failing to
   * forward it, and the end-to-end case in `RefusedClassNotCountedTest` declines no method, so
   * `appendDeclinedMethods` short-circuits on `declined.isEmpty()` before reading the flag. This is
   * the only test that drives a real decline all the way to `Ok.message`, once per platform.
   */
  @Test
  fun `a declined method reaches Ok-message in the wording of the platform the server was told it is`() {
    for (hostJvm in booleanArrayOf(false, true)) {
      ReloadCrashBackstop.resetForTest()
      val apk = screen(prologue = listOf("changedInstance"), literal = "apk-text")
      val table = tableWithApk(apk)
      table.swapAndCollectComposableKeyDelta(apk)
      val pushed = screen(prologue = listOf("changedInstance", "changed"), literal = "edited-text")

      val ok = HotSwanV2Server(
        InterpreterDispatcher(table, StubArtBridge()),
        javaClass.classLoader!!,
        basePort = 0,
        portScanRange = 1,
        mainThread = object : MainThreadExecutor {
          override fun post(action: () -> Unit) = Unit
          override fun postDelayed(delayMs: Long, action: () -> Unit) = Unit
        },
        hostJvm = hostJvm,
      ).handleReload(
        Messages.InterpreterReloadRequest(
          buildId = "hotswan-gradle-test",
          compilerPluginVersion = "test",
          interpClasses = mapOf(OWNER to java.util.Base64.getEncoder().encodeToString(pushed)),
        ),
      ) as Messages.InterpreterReloadResponse.Ok

      assertTrue(
        "hostJvm=$hostJvm: the decline must reach the user at all. Got: '${ok.message}'",
        ok.message.contains("NOT applied") && ok.message.contains("$OWNER.TopicSelection"),
      )
      // This fixture's divergence is caught by layer 4 (an extra parameter comparison displaces the
      // `remember{}` slot the APK wrote), so its cause is a slot-shape change, not a compile-mode
      // skew; that is the common case. Deleting `<module>/build/kotlin` cannot fix a slot shape, so
      // that remedy must not be printed.
      assertFalse(
        "hostJvm=$hostJvm: the non-terminating remedy must not reach the user for this cause. " +
          "Got: '${ok.message}'",
        ok.message.contains("build/kotlin"),
      )
      assertFalse(
        "hostJvm=$hostJvm: nor the cause the guard never established here. Got: '${ok.message}'",
        ok.message.contains("compiled incrementally"),
      )
      if (hostJvm) {
        assertFalse("a desktop app is not built from an APK: '${ok.message}'", ok.message.contains("APK"))
        assertTrue("…it is the running app: '${ok.message}'", ok.message.contains("running app"))
      } else {
        assertTrue(
          "a server told it is a device must say APK — if this fails while the pure-builder pins " +
            "pass, the server stopped forwarding `hostJvm`. Got: '${ok.message}'",
          ok.message.contains("installed APK"),
        )
        assertFalse("…and never the desktop noun: '${ok.message}'", ok.message.contains("running app"))
      }
    }
  }
}
