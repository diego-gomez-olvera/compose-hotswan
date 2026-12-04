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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode

/**
 * A pushed body that shifts one of the current group's own data slots is declined (or rebuilt), and
 * a body that only moves child groups still lands.
 *
 * A body that memoises a `LaunchedEffect` lambda ends in
 * `changed…(key) · rememberedValue() · CHECKCAST Function2`. If the push inserts one extra
 * `Composer.changed(...)`, a data slot of the restart group itself, ahead of that
 * `rememberedValue()`, then against a slot table the installed build wrote, `changed(Int)` boxes its
 * argument into the slot holding the memoised lambda and `rememberedValue()` returns an `Integer`
 * where a `Function2` must be: a `ClassCastException` at the interpreted CHECKCAST.
 * [ClassTable.alignSlotWalkToBaseline] must report that pair as `Divergent`, not `NotComparable`:
 * the only fallback, [ClassTable.isParamPrologueSkewOnly], requires equal tails and so can never
 * fire on a tail divergence.
 *
 * Declining too much is the worse bug, so the guards below matter as much as the decline: a body
 * that only adds a child group, and a body that only appends data slots after everything the
 * installed build wrote, must both still land. `SlotReader` bounds a group's own slot cursor to that
 * group's data range and restores it in `endGroup()`, so child groups never move it, and slots read
 * past the range yield `Composer.Empty`, which is exactly what a first composition sees.
 */
class DataSlotWalkDivergenceDeclineTest {

  private companion object {
    const val OWNER = "com/example/ScreenKt"
    const val COMPOSER = "androidx/compose/runtime/Composer"
    const val SCREEN_DESC = "(Ljava/lang/String;Landroidx/compose/runtime/Composer;I)V"
    const val GROUP_KEY = 334518463
    const val FLAG = "hotswan.declineKeepsRunning"
    const val SLOT_FLAG = "hotswan.callerSlotAccounting"
  }

  /**
   * One restart-group `@Composable`. [dataSlots] is the group's own data-slot walk in body order:
   * `"changed"` / `"changedInstance"` for a `$changed` comparison, `"remember"` for the
   * `rememberedValue()` + `updateRememberedValue()` pair a `remember{}` lowers to,
   * `"composableLambda"` for a `ComposableLambdaKt.rememberComposableLambda(...)` call. [childGroups]
   * is how many `startReplaceGroup`/`endReplaceGroup` children the body opens after them.
   *
   * `"composableLambda"` is a data slot of this group even though no `Composer` method appears in
   * this body: `rememberComposableLambda` is `@Composable` and opens no group of its own (its body is
   * `sourceInformationMarkerStart · rememberedValue · [new ComposableLambdaImpl ·
   * updateRememberedValue] · CHECKCAST ComposableLambdaImpl · sourceInformationMarkerEnd`). Those
   * calls run on the caller's composer, inside the caller's current group, so the call consumes one
   * of this group's positional data slots.
   */
  private fun screen(dataSlots: List<String>, childGroups: Int = 0): MethodNode {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "Screen", "(Ljava/lang/String;L$COMPOSER;I)V", null, null)
    mv.visitCode()
    mv.visitVarInsn(Opcodes.ALOAD, 1)
    mv.visitLdcInsn(42)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startRestartGroup", "(I)L$COMPOSER;", true)
    mv.visitVarInsn(Opcodes.ASTORE, 1)
    for (slot in dataSlots) {
      if (slot == "composableLambda") {
        mv.visitLdcInsn(777)
        mv.visitInsn(Opcodes.ICONST_1)
        mv.visitInsn(Opcodes.ACONST_NULL)
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitIntInsn(Opcodes.BIPUSH, 54)
        mv.visitMethodInsn(
          Opcodes.INVOKESTATIC,
          "androidx/compose/runtime/internal/ComposableLambdaKt",
          "rememberComposableLambda",
          "(IZLjava/lang/Object;L$COMPOSER;I)Landroidx/compose/runtime/internal/ComposableLambda;",
          false,
        )
        mv.visitInsn(Opcodes.POP)
      } else if (slot.startsWith("call|")) {
        // `call|<owner>|<name>|<desc>`: an arbitrary INVOKESTATIC, arguments synthesised from the
        // descriptor so a fixture can name any [ClassTable.CALLER_SLOT_CONSUMERS] key verbatim.
        val (_, owner, name, desc) = slot.split('|')
        var k = 1
        while (k < desc.indexOf(')')) {
          when (desc[k]) {
            'L' -> {
              val end = desc.indexOf(';', k)
              val type = desc.substring(k + 1, end)
              if (type == COMPOSER) mv.visitVarInsn(Opcodes.ALOAD, 1) else mv.visitInsn(Opcodes.ACONST_NULL)
              k = end + 1
            }
            '[' -> {
              mv.visitInsn(Opcodes.ACONST_NULL)
              k++
              while (desc[k] == '[') k++
              if (desc[k] == 'L') k = desc.indexOf(';', k) + 1 else k++
            }
            else -> {
              mv.visitInsn(Opcodes.ICONST_0)
              k++
            }
          }
        }
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, name, desc, false)
        if (desc.substringAfter(')') != "V") mv.visitInsn(Opcodes.POP)
      } else if (slot.startsWith("launchedEffect") || slot.startsWith("disposableEffect")) {
        // `LaunchedEffect(key…, block, $composer, $changed)`: N key params, then the block. Both
        // families open no group, so they consume `N + 1` of this group's slots.
        val launched = slot.startsWith("launchedEffect")
        val keys = slot.last().digitToInt()
        repeat(keys + 1) { mv.visitInsn(Opcodes.ACONST_NULL) }
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitIntInsn(Opcodes.BIPUSH, 6)
        mv.visitMethodInsn(
          Opcodes.INVOKESTATIC,
          "androidx/compose/runtime/EffectsKt",
          if (launched) "LaunchedEffect" else "DisposableEffect",
          "(" + "Ljava/lang/Object;".repeat(keys) +
            (if (launched) "Lkotlin/jvm/functions/Function2;" else "Lkotlin/jvm/functions/Function1;") +
            "L$COMPOSER;I)V",
          false,
        )
      } else if (slot == "remember") {
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "rememberedValue", "()Ljava/lang/Object;", true)
        mv.visitInsn(Opcodes.POP)
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitInsn(Opcodes.ACONST_NULL)
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "updateRememberedValue", "(Ljava/lang/Object;)V", true)
      } else {
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, slot, "(Ljava/lang/Object;)Z", true)
        mv.visitInsn(Opcodes.POP)
      }
    }
    repeat(childGroups) { i ->
      mv.visitVarInsn(Opcodes.ALOAD, 1)
      mv.visitLdcInsn(100 + i)
      mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startReplaceGroup", "(I)V", true)
      mv.visitVarInsn(Opcodes.ALOAD, 1)
      mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endReplaceGroup", "()V", true)
    }
    mv.visitVarInsn(Opcodes.ALOAD, 1)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endRestartGroup", "()Ljava/lang/Object;", true)
    mv.visitInsn(Opcodes.POP)
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    val node = ClassNode()
    org.objectweb.asm.ClassReader(cw.toByteArray()).accept(node, 0)
    return node.methods.first { it.name == "Screen" }
  }

  private fun align(apk: MethodNode, push: MethodNode) = ClassTable.alignSlotWalkToBaseline(apk, push)

  // ── A displaced data slot is declined ──────────────────────────────────────────────────────────

  @Test
  fun `the DeepLinkEffect shape - an extra changed ahead of the remember is DECLINED, not waved through`() {
    // The push inserts one `changed` data slot before the memoised-lambda slot the APK wrote.
    val apk = screen(listOf("changedInstance", "changedInstance", "remember"))
    val push = screen(listOf("changedInstance", "changedInstance", "changed", "remember"), childGroups = 1)

    val verdict = align(apk, push)

    assertTrue(
      "a proven displaced data slot must DECLINE — reporting it as NotComparable hands it to the " +
        "prologue rule, which by construction cannot fire on a tail divergence, and the body is " +
        "installed: $verdict",
      verdict is ClassTable.Companion.SlotWalkVerdict.Divergent,
    )
    val detail = (verdict as ClassTable.Companion.SlotWalkVerdict.Divergent).detail
    assertTrue(detail, detail.contains("data-slot walk diverges"))
    assertTrue("the offending ordinal must be named: $detail", detail.contains("slot 2"))
    assertTrue("and the two callers at that ordinal: $detail", detail.contains("rememberedValue") && detail.contains("changed"))
  }

  @Test
  fun `a removed data slot ahead of the remember is DECLINED too - the shift is symmetric`() {
    val apk = screen(listOf("changedInstance", "changed", "remember"))
    val push = screen(listOf("changedInstance", "remember"))

    assertTrue(
      "dropping a slot shifts every later read down by one, exactly as adding one shifts them up",
      align(apk, push) is ClassTable.Companion.SlotWalkVerdict.Divergent,
    )
  }

  // ── A memoised effect displacing a rememberComposableLambda slot ──────────────────────────────
  //
  // Compose memoises an effect's suspend lambda in the enclosing body:
  //
  //     rememberedValue() · [new <suspend lambda>; updateRememberedValue] · CHECKCAST Function2
  //       · EffectsKt.LaunchedEffect(Object, Function2, Composer, int)
  //
  // so adding `LaunchedEffect(Unit) { … }` inserts one data slot into the enclosing group. Whether
  // that is safe depends on what already occupied that group's next slot:
  //
  //   A  screen body            APK [changed, changedInstance, changed, RCL]
  //                             push[changed, changedInstance, changed, REMEMBER, RCL]   displaced
  //   B  theme content lambda   APK [RCL]          push[REMEMBER, RCL]                   displaced
  //   C  innermost content      APK []             push[REMEMBER]                        appended
  //
  // (`RCL` = `rememberComposableLambda`, the memo slot for a trailing `content` lambda; in C the only
  // thing after the insert is a restartable composable that opens its own group and consumes no slot
  // of its parent.) A and B read the `ComposableLambdaImpl` the APK wrote, which implements
  // `Function2`, so the CHECKCAST passes and the wrong object reaches `LaunchedEffect`. It fails later
  // on a coroutine dispatcher with no composition frame on the stack
  // (`StandaloneCoroutine cannot be cast to Composer`), so nothing catches it during the reload.
  //
  // The displaced call is `ComposableLambdaKt.rememberComposableLambda`, not a `Composer` method.
  // Counting only [ClassTable.DATA_SLOT_CALLS] would make the APK's walk a prefix of the push's,
  // [ClassTable.firstDataSlotMismatch] would answer -1, and the divergent body would be installed,
  // which is why the walk also counts [ClassTable.CALLER_SLOT_CONSUMERS].

  @Test
  fun `position A - a memoised effect inserted ahead of a rememberComposableLambda is DECLINED`() {
    val apk = screen(listOf("changed", "changedInstance", "changed", "composableLambda"))
    val push = screen(listOf("changed", "changedInstance", "changed", "remember", "composableLambda"))

    val verdict = align(apk, push)
    assertTrue(
      "rememberComposableLambda opens no group of its own, so it consumes one of THIS group's " +
        "positional data slots. Inserting a remember ahead of it displaces it, and the pushed " +
        "body's own rememberedValue() then reads the ComposableLambdaImpl the APK wrote — which " +
        "passes CHECKCAST Function2 and reaches LaunchedEffect as its suspend block: $verdict",
      verdict is ClassTable.Companion.SlotWalkVerdict.Divergent,
    )
  }

  @Test
  fun `position B - the same displacement one nesting level down is DECLINED too`() {
    val apk = screen(listOf("composableLambda"))
    val push = screen(listOf("remember", "composableLambda"))

    assertTrue(
      "the enclosing group being a content lambda rather than the composable itself changes " +
        "nothing — the displaced slot is still rememberComposableLambda's",
      align(apk, push) is ClassTable.Companion.SlotWalkVerdict.Divergent,
    )
  }

  @Test
  fun `position C - the same effect with nothing after it is an APPEND and must still land`() {
    // The guard-rail direction: the composable after the insert opens its own restart group, so the
    // content lambda's group has no data slot of its own for the insert to displace. Declining this
    // would break an edit that is safe.
    val apk = screen(emptyList())
    val push = screen(listOf("remember"))

    assertTrue(
      "an appended memo slot reads past the group's data range, where SlotReader yields " +
        "Composer.Empty and the factory simply runs",
      align(apk, push) !is ClassTable.Companion.SlotWalkVerdict.Divergent,
    )
  }

  // ── …and the edit must land, not merely stop crashing ─────────────────────────────────────────
  //
  // Detection alone converts the crash into a refusal that leaves the user's edit inert.
  // [ClassTable.admitMethod]'s `Divergent` arm routes to `RebuildGroup`, and its proofs hold for
  // both displaced positions:
  //   A  the body carries `@FunctionKeyMeta(key=K)` and opens `startRestartGroup(K)` itself
  //      → `opensGroupWithKey`, shape 1.
  //   B  the content lambda carries `@FunctionKeyMeta(key=K)` and opens nothing, and its caller
  //      passes the same constant to `rememberComposableLambda(K, …)`, so a `ComposableLambdaImpl`
  //      opens the group for it → shape 2.
  // So the group is disposed and re-inserted, the new body composes with `inserting == true` and
  // writes its own slots, and the effect the user just typed actually runs.

  @Test
  fun `position A - the displaced body is REBUILT, so the effect the user typed runs`() {
    val apk = screenClass(listOf("changedInstance", "composableLambda"), "apk")
    val push = screenClass(listOf("changedInstance", "remember", "composableLambda"), "effect")
    val t = table(apk)

    val delta = t.swapAndCollectComposableKeyDelta(push)

    assertEquals(
      "declining would stop the crash and leave the effect unreachable — not the bar",
      emptyList<String>(),
      delta.declinedMethods.map { it.method },
    )
    assertEquals("the user's edit is what runs", "effect", running(t))
    assertTrue(
      "…against a group Compose rebuilds, so the displaced slot is gone by construction",
      GROUP_KEY in delta.groupReplaceKeys,
    )
  }

  /**
   * A baseline read that failed (an out-of-memory parse during a large first push, an asset read
   * error) leaves the check inert for that read only. Caching the failure as "no methods" would
   * disable the refusal for the rest of the process, because [ClassTable.previewDeclinedMethods]
   * returns nothing for a class with no baseline methods.
   */
  @Test
  fun `a baseline read that failed once is read again, so the refusal comes back`() {
    val apk = apkBytes(opensOwnGroup = false)
    var readFails = true
    val t = ClassTable().apply {
      setArtClassProbe { _ -> false }
      setBaselineBytesProbe { n ->
        when {
          n != OWNER -> null
          readFails -> throw OutOfMemoryError("transient")
          else -> apk
        }
      }
      installNewFromBytecode(apk)
    }
    val push = effectBytes(opensOwnGroup = false)

    assertEquals("a failed read leaves the check inert", emptyMap<String, ClassTable.DeclineRemedy>(), t.previewDeclinedMethods(OWNER, push))
    readFails = false
    assertEquals(
      "the read is tried again, so the body that would run against slots it does not fit is refused again",
      setOf("Screen$SCREEN_DESC"),
      t.previewDeclinedMethods(OWNER, push).keys,
    )
  }

  @Test
  fun `FLAG OFF installs the body as is - not rebuilt, and no key bashed`() {
    // Kill-switch control: with the flag off the walk counts only `Composer` calls, the insert reads
    // as a harmless append, and the body installs against slots it does not fit. With it on, the
    // same pair is rebuilt. Position C is an append under either accounting (next test).
    System.setProperty(SLOT_FLAG, "false")
    val apk = screenClass(listOf("changedInstance", "composableLambda"), "apk")
    val push = screenClass(listOf("changedInstance", "remember", "composableLambda"), "effect")
    val t = table(apk)

    val delta = t.swapAndCollectComposableKeyDelta(push)

    assertEquals("switched off: the divergence is invisible", emptyList<String>(), delta.declinedMethods.map { it.method })
    assertEquals("switched off: patched into the APK's slot layout", "effect", running(t))
    assertFalse(
      "switched off: no group is replaced, which is exactly why the stale slot is still there to be read",
      GROUP_KEY in delta.groupReplaceKeys,
    )
  }

  @Test
  fun `position C is byte-identical under both flag states - the change is a no-op where it must be`() {
    val apk = screenClass(listOf("changedInstance"), "apk")
    val push = screenClass(listOf("changedInstance", "remember"), "effect")

    System.setProperty(SLOT_FLAG, "true")
    val on = table(apk).let { it.swapAndCollectComposableKeyDelta(push) to running(it) }
    System.setProperty(SLOT_FLAG, "false")
    val off = table(apk).let { it.swapAndCollectComposableKeyDelta(push) to running(it) }

    assertEquals("C installs under both", "effect", on.second)
    assertEquals("C installs under both", "effect", off.second)
    assertEquals("C declines under neither", on.first.declinedMethods.size, off.first.declinedMethods.size)
    assertEquals(
      "and C bashes no key under either — an append needs no rebuild",
      GROUP_KEY in off.first.groupReplaceKeys,
      GROUP_KEY in on.first.groupReplaceKeys,
    )
    assertFalse("specifically: no rebuild", GROUP_KEY in on.first.groupReplaceKeys)
  }

  // ── the LaunchedEffect / DisposableEffect entries carry their own weight ───────────────────────
  //
  // `LaunchedEffect` consumes two caller slots of its own (`changed(key1)` then
  // `remember { LaunchedEffectImpl(…) }`), one more per extra key. Adding a key is therefore a
  // displacement that nothing in the caller's own bytecode reveals: the call site is one
  // `INVOKESTATIC` either way.

  @Test
  fun `adding a key to a LaunchedEffect displaces everything after it in the group`() {
    val apk = screen(listOf("launchedEffect1", "composableLambda"))
    val push = screen(listOf("launchedEffect2", "composableLambda"))

    assertTrue(
      "one extra `changed(key2)` inside LaunchedEffect shifts the composable-lambda slot by one, " +
        "and the call site looks identical",
      align(apk, push) is ClassTable.Companion.SlotWalkVerdict.Divergent,
    )
  }

  @Test
  fun `a DisposableEffect inserted ahead of a composable lambda is caught the same way`() {
    val apk = screen(listOf("composableLambda"))
    val push = screen(listOf("disposableEffect1", "composableLambda"))

    assertTrue(
      "DisposableEffect has the same groupless shape as LaunchedEffect and the same 2-slot cost",
      align(apk, push) is ClassTable.Companion.SlotWalkVerdict.Divergent,
    )
  }

  // ── every shipped consumer earns its row ──────────────────────────────────────────────────────
  //
  // One case per [ClassTable.CALLER_SLOT_CONSUMERS] entry, so deleting any single row of that map
  // turns a test red rather than quietly reopening the hole for that one callee. The shape is the
  // minimal one that depends on the entry existing: the APK's group ends with the consumer's slot,
  // the push inserts a `remember{}` in front of it. Counted, the push reads the consumer's slot at
  // ordinal 0 and diverges; uncounted, the APK walk is empty and the insert reads as a safe append.
  //
  // The descriptors are written out in full on purpose: they are the map's keys, and a key that
  // drifts from the artifact (a multifile facade renamed to its part class, an overload's signature
  // changed) is a dead entry that no other test would notice.
  private val shippedConsumers: List<Pair<String, String>> = listOf(
    "androidx/compose/runtime/internal/ComposableLambdaKt|rememberComposableLambda" to
      "(IZLjava/lang/Object;L$COMPOSER;I)Landroidx/compose/runtime/internal/ComposableLambda;",
    "androidx/compose/runtime/internal/ComposableLambdaN_jvmKt|rememberComposableLambdaN" to
      "(IZILjava/lang/Object;L$COMPOSER;I)Landroidx/compose/runtime/internal/ComposableLambdaN;",
    "androidx/compose/runtime/EffectsKt|LaunchedEffect" to
      "(Ljava/lang/Object;Lkotlin/jvm/functions/Function2;L$COMPOSER;I)V",
    "androidx/compose/runtime/EffectsKt|LaunchedEffect" to
      "(Ljava/lang/Object;Ljava/lang/Object;Lkotlin/jvm/functions/Function2;L$COMPOSER;I)V",
    "androidx/compose/runtime/EffectsKt|LaunchedEffect" to
      "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Lkotlin/jvm/functions/Function2;L$COMPOSER;I)V",
    "androidx/compose/runtime/EffectsKt|LaunchedEffect" to
      "([Ljava/lang/Object;Lkotlin/jvm/functions/Function2;L$COMPOSER;I)V",
    "androidx/compose/runtime/EffectsKt|DisposableEffect" to
      "(Ljava/lang/Object;Lkotlin/jvm/functions/Function1;L$COMPOSER;I)V",
    "androidx/compose/runtime/EffectsKt|DisposableEffect" to
      "(Ljava/lang/Object;Ljava/lang/Object;Lkotlin/jvm/functions/Function1;L$COMPOSER;I)V",
    "androidx/compose/runtime/EffectsKt|DisposableEffect" to
      "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Lkotlin/jvm/functions/Function1;L$COMPOSER;I)V",
    "androidx/compose/runtime/EffectsKt|DisposableEffect" to
      "([Ljava/lang/Object;Lkotlin/jvm/functions/Function1;L$COMPOSER;I)V",
    "androidx/compose/runtime/SnapshotStateKt|rememberUpdatedState" to
      "(Ljava/lang/Object;L$COMPOSER;I)Landroidx/compose/runtime/State;",
  )

  @Test
  fun `each shipped caller-slot consumer is counted - one case per map entry`() {
    val missed = shippedConsumers.filterNot { (ownerName, desc) ->
      val call = "call|$ownerName|$desc"
      val apk = screen(listOf(call))
      val push = screen(listOf("remember", call))
      align(apk, push) is ClassTable.Companion.SlotWalkVerdict.Divergent
    }
    assertEquals(
      "these callees consume a slot of the CALLER's group but the walk does not count them, so a " +
        "remember{} inserted in front of one reads their slot and passes an unchecked cast",
      emptyList<Pair<String, String>>(),
      missed,
    )
  }

  @Test
  fun `an inline composable is NOT in the map - its slots are already visible and would double-count`() {
    // `remember` and `rememberCoroutineScope` are `inline`, so they leave no INVOKESTATIC behind:
    // the caller's own bytecode carries their `rememberedValue` directly. Counting them here as well would shift the walk twice for one slot. This pins the
    // absence, because an absence is exactly what no other test can see.
    val call = "call|androidx/compose/runtime/ComposablesKt|remember|" +
      "(Lkotlin/jvm/functions/Function0;L$COMPOSER;I)Ljava/lang/Object;"
    val apk = screen(listOf(call))
    val push = screen(listOf("remember", call))

    assertTrue(
      "if `remember` is ever added to the map, its inline expansion is counted twice",
      align(apk, push) !is ClassTable.Companion.SlotWalkVerdict.Divergent,
    )
  }

  // ── the two lines that must not be crossed ─────────────────────────────────────────────────────

  @Test
  fun `adding a CHILD GROUP moves no data slot, so the edit still lands`() {
    // `if (cond) { Child() }` is the single most common structural edit there is. A child group lives
    // in its own data range and Compose's `Pending` re-keys it positionally; the parent's own slot
    // cursor never moves. Declining this would break ordinary hot reload.
    val apk = screen(listOf("changedInstance", "remember"))
    val push = screen(listOf("changedInstance", "remember"), childGroups = 3)

    val verdict = align(apk, push)
    assertTrue(
      "a child-group-only difference must never be a data-slot decline: $verdict",
      verdict !is ClassTable.Companion.SlotWalkVerdict.Divergent,
    )
    assertEquals(ClassTable.Companion.SlotWalkVerdict.NotComparable, verdict)
  }

  @Test
  fun `APPENDING data slots after everything the APK wrote still lands - the reads past the range are Empty`() {
    val apk = screen(listOf("changedInstance", "remember"))
    val push = screen(listOf("changedInstance", "remember", "changedInstance", "remember"))

    assertTrue(
      "an appended remember{} reads past the group's data range, where SlotReader yields " +
        "Composer.Empty and the factory simply runs — the same thing a first composition does",
      align(apk, push) !is ClassTable.Companion.SlotWalkVerdict.Divergent,
    )
  }

  @Test
  fun `an identical data-slot walk is still Aligned`() {
    val apk = screen(listOf("changedInstance", "changedInstance", "remember"))
    val push = screen(listOf("changedInstance", "changedInstance", "remember"))

    assertEquals(ClassTable.Companion.SlotWalkVerdict.Aligned, align(apk, push))
  }

  // ── Re-nesting groups that are already on screen ──────────────────────────────────────────────
  //
  // Wrapping existing children in a new parent cannot be patched in place:
  //
  //     Column(m) { Text(a); Text(b) }   ->   Column(m) { Column(inner) { Text(a); Text(b) } }
  //
  // The children hang off a node the running composition never had, so the applier computes their
  // insert index from the old parent's child count and lands past its end
  // (`ArrayIndexOutOfBoundsException` in `LayoutNode.insertAt`, node tree half-applied). `Column` is
  // inline and wrapping leaves the method's node profile unchanged, and a flat balanced-parens shape
  // still matches as a subsequence because every child merely moved a level deeper. Recording the
  // depth each group opens at is what makes the wrap visible.

  @Test fun `adding a sibling group keeps every opening depth, so it stays applied`() {
    // running: one group, three children.   pushed: the same, plus a fourth child.
    val running = listOf(0, 1, 1, 1)
    val pushed = listOf(0, 1, 1, 1, 1)
    assertTrue(
      "an ordinary structural edit adds groups around the existing ones — it patches in fine",
      ClassTable.Companion.isGroupShapeSupersequence(running, pushed),
    )
  }

  @Test fun `WRAPPING pushes the existing children a level deeper, and that is caught`() {
    // A reduced wrap: children at depth 1 are now at depth 2.
    val running = listOf(0, 1, 1, 1, 1, 2, 2, 1, 1)
    val pushed = listOf(0, 1, 2, 2, 2, 2, 2, 2, 1, 1)
    assertFalse(
      "children that moved to a deeper parent must be caught — the applier cannot re-parent them, so this reload has to rebuild",
      ClassTable.Companion.isGroupShapeSupersequence(running, pushed),
    )
  }

  @Test fun `the FLAT parens model would have missed exactly this - depth is what separates them`() {
    // Same two bodies as the test above, as balanced-parens strings. A greedy subsequence match on
    // these succeeds, so a flat model cannot detect the wrap.
    val runningFlat = "(()()()(()())()())"
    val pushedFlat = "((()()()()()()())()())"
    var i = 0
    for (c in pushedFlat) if (i < runningFlat.length && runningFlat[i] == c) i++
    assertEquals(
      "the flat shapes DO match as a subsequence — recording this so the dead model is not retried",
      runningFlat.length,
      i,
    )
  }

  @Test fun `an unchanged body is trivially its own supersequence`() {
    val same = listOf(0, 1, 1, 2)
    assertTrue(ClassTable.Companion.isGroupShapeSupersequence(same, same))
    assertTrue("an empty baseline can never be violated", ClassTable.Companion.isGroupShapeSupersequence(emptyList(), same))
  }

  @Test fun `UNWRAPPING is caught too — the children come back up a level`() {
    val running = listOf(0, 1, 2, 2)
    val pushed = listOf(0, 1, 1)
    assertFalse(ClassTable.Companion.isGroupShapeSupersequence(running, pushed))
  }

  // ── Who owns the live slots ────────────────────────────────────────────────────────────────────
  //
  // The guard compares a pushed body against the body that wrote the composition's slots. That is
  // the installed build only until the first applied reload of the method; from then on it is the
  // session's body. Refusing a divergent push at that point would reinstate the installed body
  // against slots a session body wrote, the exact swap the refusal exists to prevent (a
  // `ClassCastException` inside `rememberComposableLambda`). The fixtures below model three rows:
  // a fresh app, a wrap edit that lands as a pure append, then an effect insert. The flag-off tests
  // pin the kill-switch behaviour.

  private val savedFlag: String? = System.getProperty(FLAG)
  private val savedSlotFlag: String? = System.getProperty(SLOT_FLAG)

  @After
  fun restoreFlag() {
    if (savedFlag == null) System.clearProperty(FLAG) else System.setProperty(FLAG, savedFlag)
    if (savedSlotFlag == null) System.clearProperty(SLOT_FLAG) else System.setProperty(SLOT_FLAG, savedSlotFlag)
  }

  /**
   * A whole class carrying one keyed `@Composable` whose own data-slot walk is [dataSlots] and whose
   * body carries [literal] so the installed copy can be identified. [sourceFile] false drops the
   * `SourceFile` attribute, which is what `HotSwanV2Server` keys a group replace off.
   */
  private fun screenClass(
    dataSlots: List<String>,
    literal: String,
    sourceFile: Boolean = true,
    /**
     * false ⇒ the body opens its group under a different constant, so its `@FunctionKeyMeta` key
     * names no group this class creates. That is the `@NonRestartableComposable` shape, where the
     * body's data slots live in its caller's group and bashing its key would replace nothing.
     */
    opensOwnGroup: Boolean = true,
  ): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    if (sourceFile) cw.visitSource("IntroDialog.kt", null)
    val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "Screen", SCREEN_DESC, null, null)
    mv.visitAnnotation("Landroidx/compose/runtime/internal/FunctionKeyMeta;", false).apply {
      visit("key", GROUP_KEY)
      visitEnd()
    }
    mv.visitCode()
    mv.visitVarInsn(Opcodes.ALOAD, 1)
    mv.visitLdcInsn(if (opensOwnGroup) GROUP_KEY else GROUP_KEY + 1)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startRestartGroup", "(I)L$COMPOSER;", true)
    mv.visitVarInsn(Opcodes.ASTORE, 1)
    for (slot in dataSlots) {
      if (slot == "composableLambda") {
        mv.visitLdcInsn(777)
        mv.visitInsn(Opcodes.ICONST_1)
        mv.visitInsn(Opcodes.ACONST_NULL)
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitIntInsn(Opcodes.BIPUSH, 54)
        mv.visitMethodInsn(
          Opcodes.INVOKESTATIC,
          "androidx/compose/runtime/internal/ComposableLambdaKt",
          "rememberComposableLambda",
          "(IZLjava/lang/Object;L$COMPOSER;I)Landroidx/compose/runtime/internal/ComposableLambda;",
          false,
        )
        mv.visitInsn(Opcodes.POP)
      } else if (slot == "remember") {
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "rememberedValue", "()Ljava/lang/Object;", true)
        mv.visitInsn(Opcodes.POP)
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitInsn(Opcodes.ACONST_NULL)
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "updateRememberedValue", "(Ljava/lang/Object;)V", true)
      } else {
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, slot, "(Ljava/lang/Object;)Z", true)
        mv.visitInsn(Opcodes.POP)
      }
    }
    mv.visitLdcInsn(literal)
    mv.visitInsn(Opcodes.POP)
    mv.visitVarInsn(Opcodes.ALOAD, 1)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endRestartGroup", "()Ljava/lang/Object;", true)
    mv.visitInsn(Opcodes.POP)
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** The installed build. */
  private fun apkBytes(sourceFile: Boolean = true, opensOwnGroup: Boolean = true) =
    screenClass(listOf("changedInstance", "remember"), "apk", sourceFile, opensOwnGroup)

  /** The wrap edit: a pure append, so the guard lands it and the live slots become its. */
  private fun wrapBytes(sourceFile: Boolean = true, opensOwnGroup: Boolean = true) =
    screenClass(
      listOf("changedInstance", "remember", "changedInstance", "remember"),
      "wrap",
      sourceFile,
      opensOwnGroup,
    )

  /** The LaunchedEffect insert: a data slot appears ahead of the APK's first, so slot 0 diverges. */
  private fun effectBytes(sourceFile: Boolean = true, opensOwnGroup: Boolean = true) =
    screenClass(listOf("remember", "changedInstance", "remember"), "effect", sourceFile, opensOwnGroup)

  private fun table(apk: ByteArray) = ClassTable().apply {
    setArtClassProbe { _ -> false }
    setBaselineBytesProbe { n -> if (n == OWNER) apk else null }
    installNewFromBytecode(apk)
  }

  /** Which body the process would actually run for `Screen`: "apk" / "wrap" / "effect". */
  private fun running(t: ClassTable): String? =
    t.findInterpretedClass(OWNER)?.findDeclaredMethod("Screen$SCREEN_DESC")
      ?.instructions?.toArray()
      ?.filterIsInstance<org.objectweb.asm.tree.LdcInsnNode>()
      ?.mapNotNull { it.cst as? String }
      ?.firstOrNull()

  // ── Row 1: the fresh app. ──────────────────────────────────────────────────────────────────────

  /**
   * Even on a fresh app, where the installed build really does own the live slots, a divergent body
   * is not refused. Refusing keeps the root's installed body, so a rewrite that moved its content
   * into new helpers would install those helpers and never call them: a green reply with the user's
   * edit inert. Replacing the group works no matter who wrote the old slots: the group is disposed
   * and re-inserted, so the new body composes with `inserting == true` and writes its own. The
   * refusing behaviour stays behind the kill switch (see the flag tests below).
   */
  @Test
  fun `ROW 1 - a fresh app does not refuse either - the group is replaced so the new body builds its own slots`() {
    val t = table(apkBytes())

    val delta = t.swapAndCollectComposableKeyDelta(effectBytes())

    assertEquals(
      "a refusal here would leave a whole-screen rewrite inert behind a green reply",
      emptyList<String>(),
      delta.declinedMethods.map { it.method },
    )
    assertEquals("the user's edit is what runs", "effect", running(t))
    assertTrue("…and its group is replaced, not patched", GROUP_KEY in delta.groupReplaceKeys)
    assertEquals(
      "the preview agrees, so nothing is withheld",
      emptyMap<String, ClassTable.DeclineRemedy>(),
      t.previewDeclinedMethods(OWNER, effectBytes()),
    )
  }

  @Test
  fun `a key that names no group this class ever opens is still REFUSED - bashing it would replace nothing`() {
    // The `@NonRestartableComposable` shape: a body carrying `@FunctionKeyMeta` that opens no group
    // of its own, so its data slots live in its caller's group. `invalidateGroupsWithKey` would find
    // nothing to dispose, the divergent body would be patched into the caller's existing layout, and
    // the reload would crash instead of refusing. The rebuild route is proven before it is
    // taken, and this is the proof failing.
    val t = table(apkBytes(opensOwnGroup = false))

    val delta = t.swapAndCollectComposableKeyDelta(effectBytes(opensOwnGroup = false))

    assertEquals(listOf("$OWNER.Screen"), delta.declinedMethods.map { it.method })
    assertEquals(emptySet<Int>(), delta.groupReplaceKeys)
    assertEquals("the body that wrote the live slots keeps running", "apk", running(t))
    assertEquals(
      "…and because that body is the installed build's, its nested classes go back with it",
      setOf("Screen$SCREEN_DESC"),
      t.previewMethodsRetainingBaseline(OWNER, effectBytes(opensOwnGroup = false)),
    )
  }

  // ── Row 2: the wrap lands, and the live slots stop being the APK's. ────────────────────────────

  @Test
  fun `ROW 2 - the wrap edit lands, so from here the body this session applied owns the slots`() {
    val t = table(apkBytes())

    val delta = t.swapAndCollectComposableKeyDelta(wrapBytes())

    assertEquals(emptyList<String>(), delta.declinedMethods.map { it.method })
    assertEquals("wrap", running(t))
  }

  // ── Row 3: an effect edit after the wrap landed. ───────────────────────────────────────────────

  @Test
  fun `ROW 3 - after the wrap landed, the effect edit is NOT declined - it installs and REPLACES the group`() {
    val t = table(apkBytes())
    t.swapAndCollectComposableKeyDelta(wrapBytes())
    assertEquals("fixture check: the wrap owns the live slots", "wrap", running(t))

    val delta = t.swapAndCollectComposableKeyDelta(effectBytes())

    assertEquals(
      "refusing here would install the APK body against slots the WRAP body wrote — the CCE. " +
        "Nothing may be declined once the live slots are not the installed build's.",
      emptyList<String>(),
      delta.declinedMethods.map { it.method },
    )
    assertEquals("the user's edit must be what runs", "effect", running(t))
    assertTrue(
      "and the group must be REPLACED, not patched — otherwise the new body is run against the " +
        "wrap's slot layout and nothing has been fixed: ${delta.groupReplaceKeys}",
      GROUP_KEY in delta.groupReplaceKeys,
    )
    assertEquals(
      "the preview must reach the identical verdict — it decides withholding before anything mutates",
      emptyMap<String, ClassTable.DeclineRemedy>(),
      table(apkBytes()).also { it.swapAndCollectComposableKeyDelta(wrapBytes()) }
        .previewDeclinedMethods(OWNER, effectBytes()),
    )
    assertTrue(
      "…and must expose the same key to replace, from the pre-mutation side",
      GROUP_KEY in table(apkBytes()).also { it.swapAndCollectComposableKeyDelta(wrapBytes()) }
        .previewRestructuredGroupKeys(OWNER, effectBytes()),
    )
    assertNotNull(
      "…and must name the source file, which is what the server keys the rebuild off",
      table(apkBytes()).also { it.swapAndCollectComposableKeyDelta(wrapBytes()) }
        .previewRestructuredSourceFile(OWNER, effectBytes()),
    )
  }

  // ── The floor: a session body owns the slots but the group cannot be replaced. ─────────────────

  @Test
  fun `with no SourceFile the group replace is not expressible, so the SESSION body is retained - never the APK's`() {
    val t = table(apkBytes(sourceFile = false))
    t.swapAndCollectComposableKeyDelta(wrapBytes(sourceFile = false))

    val delta = t.swapAndCollectComposableKeyDelta(effectBytes(sourceFile = false))

    assertEquals("this one IS declined — there is no key channel to rebuild through", listOf("$OWNER.Screen"), delta.declinedMethods.map { it.method })
    assertEquals(
      "but it keeps the body that WROTE the live slots. Reinstating the APK's is the crash.",
      "wrap",
      running(t),
    )
    assertEquals(
      "and its nested classes must NOT be reverted to the installed build, since the parent was not",
      emptySet<String>(),
      t.previewMethodsRetainingBaseline(OWNER, effectBytes(sourceFile = false)),
    )
  }

  // ── The kill switch. ───────────────────────────────────────────────────────────────────────────

  @Test
  fun `FLAG OFF compares against the APK and always declines - APK body kept`() {
    System.setProperty(FLAG, "false")
    val t = table(apkBytes())
    t.swapAndCollectComposableKeyDelta(wrapBytes())
    assertEquals("wrap", running(t))

    val delta = t.swapAndCollectComposableKeyDelta(effectBytes())

    assertEquals(listOf("$OWNER.Screen"), delta.declinedMethods.map { it.method })
    assertEquals(emptySet<Int>(), delta.groupReplaceKeys)
    assertEquals("switched off, the APK body is kept verbatim", "apk", running(t))
  }

  @Test
  fun `FLAG OFF declines on a FRESH app too, and ON lands the edit`() {
    System.setProperty(FLAG, "false")
    val off = table(apkBytes()).let {
      it.swapAndCollectComposableKeyDelta(effectBytes())
      running(it)
    }
    System.setProperty(FLAG, "true")
    val on = table(apkBytes()).let {
      it.swapAndCollectComposableKeyDelta(effectBytes())
      running(it)
    }
    assertEquals("OFF refuses and keeps the installed build's body", "apk", off)
    assertEquals("ON lands the edit", "effect", on)
  }

  // ── The held-class digest must not vouch for a partly retained class. ──────────────────────────

  @Test
  fun `after a decline the class holds neither artefact whole, so heldClassDigest answers null`() {
    val t = table(apkBytes(sourceFile = false))
    t.swapAndCollectComposableKeyDelta(wrapBytes(sourceFile = false))
    assertNotNull("fixture check: a clean push is speakable for", t.heldClassDigest(OWNER))

    t.swapAndCollectComposableKeyDelta(effectBytes(sourceFile = false))

    assertNull(
      "reporting the wrap push's digest would let the pusher skip the re-send that repairs this " +
        "class — the class holds the retained body for Screen and the effect push for everything else",
      t.heldClassDigest(OWNER),
    )
  }

  @Test
  fun `after a decline the install-time digest does not speak for the class either`() {
    val t = table(apkBytes(sourceFile = false))
    t.setInstallDigestProbe { "aa".repeat(32) }
    t.swapAndCollectComposableKeyDelta(wrapBytes(sourceFile = false))
    t.swapAndCollectComposableKeyDelta(effectBytes(sourceFile = false))

    assertNull(t.heldOrInstalledDigest(OWNER))
  }

  @Test
  fun `a later clean push makes the class speakable for again`() {
    val t = table(apkBytes(sourceFile = false))
    t.swapAndCollectComposableKeyDelta(wrapBytes(sourceFile = false))
    t.swapAndCollectComposableKeyDelta(effectBytes(sourceFile = false))
    assertNull(t.heldClassDigest(OWNER))

    t.swapAndCollectComposableKeyDelta(wrapBytes(sourceFile = false))

    assertNotNull("the class is whole again", t.heldClassDigest(OWNER))
  }
}
