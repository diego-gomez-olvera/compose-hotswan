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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.AnnotationNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode

/**
 * A pushed body can move the slot cursor inside a callee it never touched; that must route the file
 * to a scoped group replace instead of a patch.
 *
 * Compose lowers `changed`/`changedInstance` to a bare `reader.next()` (no key, no type tag), and a
 * callee skips that read when the caller's `$changed` mask claims to know the parameter. In
 * material3's `Scaffold`:
 *
 * ```
 * 447: iload 13          // $changed, supplied by the caller
 * 449: ldc   805306368   // 0x30000000 = the `content` parameter's field (param index 9)
 * 451: iand
 * 452: ifne  479         // the caller claims to know: skip, and consume no slot
 * 461: invokeinterface Composer.changedInstance   ← otherwise: consume one slot
 * ```
 *
 * Wrapping `content = content` into `content = { pv -> Column { …; content(pv) } }` makes the
 * argument a `rememberComposableLambda` result, which is known-stable, so the caller's `$changed`
 * goes from `48` (content field zero) to `0x30000030` (content field set). The running composition
 * was written with the `changedInstance(content)` slot, the reloaded caller makes `Scaffold` skip
 * it, and every later read in `Scaffold`'s group lands one slot early: the memoised
 * `ScaffoldKt$$ExternalSyntheticLambda0` reaches `rememberComposableLambda`, whose implicit
 * `checkcast ComposableLambdaImpl` throws `ClassCastException`.
 *
 * The other checks cannot see this. [ClassTable.classifySlotWalk] models the pushed method's own
 * cursor, which does not move (the extra `rememberComposableLambda` is a `@Composable` call and emits
 * no `Composer` op in the caller); [ClassTable.groupShape] models nesting, which is unchanged in the
 * caller; [ReloadCrashBackstop.isComposeSlotCastFailure] only catches the cast after the fact, behind
 * a reload that reported success. [ClassTable.requiresGroupReplace] therefore answers from both
 * nesting and callee masks, and either one routes the file to the scoped group replace.
 */
class CalleeSlotCursorShiftTest {

  private companion object {
    const val OWNER = "com/example/WeeklyScreenKt"
    const val COMPOSER = "androidx/compose/runtime/Composer"
    const val CLK = "androidx/compose/runtime/internal/ComposableLambdaKt"

    /**
     * `Scaffold-TvnljyQ`'s shape, reduced to what the guard reads: object args, then the `Composer`,
     * then `$changed` and `$default`. Anything with this tail is a Compose-lowered `@Composable`.
     */
    const val SCAFFOLD_DESC =
      "(Ljava/lang/String;Lkotlin/jvm/functions/Function2;Lkotlin/jvm/functions/Function3;" +
        "L$COMPOSER;II)V"

    /** `$changed` before the edit: the `content` field (bits 28-29) is zero. */
    const val CHANGED_CONTENT_UNKNOWN = 48

    /** …and after: `0x30000030`, the `content` field set to "static, unchanged". */
    const val CHANGED_CONTENT_STATIC = 805306416

    /** The `$default` mask, identical on both sides of the real edit. */
    const val DEFAULT_MASK = 509
  }

  // ── fixtures ───────────────────────────────────────────────────────────────────────────────────

  private fun method(name: String = "WeeklyScreen\$lambda\$0", build: MethodVisitor.() -> Unit): MethodNode {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    cw.visitSource("WeeklyScreen.kt", null)
    val mv = cw.visitMethod(
      Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC,
      name,
      "(Lkotlin/jvm/functions/Function3;L$COMPOSER;I)V",
      null,
      null,
    )
    mv.visitCode()
    mv.build()
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    val node = ClassNode()
    org.objectweb.asm.ClassReader(cw.toByteArray()).accept(node, 0)
    return node.methods.first { it.name == name }
  }

  /** `$composer.startRestartGroup(k)` … `$composer.endRestartGroup()`: one group, both sides. */
  private fun MethodVisitor.restartGroup(body: MethodVisitor.() -> Unit) {
    visitVarInsn(Opcodes.ALOAD, 1)
    visitLdcInsn(12345)
    visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startRestartGroup", "(I)L$COMPOSER;", true)
    visitInsn(Opcodes.POP)
    body()
    visitVarInsn(Opcodes.ALOAD, 1)
    visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endRestartGroup", "()Ljava/lang/Object;", true)
    visitInsn(Opcodes.POP)
  }

  /** One `Scaffold(…, $composer, $changed, $default)` call site. */
  private fun MethodVisitor.scaffoldCall(changed: Int, name: String = "Scaffold-TvnljyQ") {
    visitInsn(Opcodes.ACONST_NULL)
    visitInsn(Opcodes.ACONST_NULL)
    visitInsn(Opcodes.ACONST_NULL)
    visitVarInsn(Opcodes.ALOAD, 1)
    visitLdcInsn(changed)
    visitLdcInsn(DEFAULT_MASK)
    visitMethodInsn(Opcodes.INVOKESTATIC, "androidx/compose/material3/ScaffoldKt", name, SCAFFOLD_DESC, false)
  }

  /**
   * `rememberComposableLambda(key, tracked, block, $composer, $changed)` with a [captures]-long
   * argument push in between. The real `Scaffold` body spends 12 instructions there, more than a
   * short fixed look-back window covers.
   */
  private fun MethodVisitor.rememberComposableLambda(key: Int, captures: Int) {
    visitLdcInsn(key)
    visitInsn(Opcodes.ICONST_1) // `tracked`: the flag that pins the LDC as a group key
    repeat(captures) { visitVarInsn(Opcodes.ALOAD, 0) }
    visitMethodInsn(
      Opcodes.INVOKESTATIC,
      OWNER,
      "mkLambda",
      "(" + "Lkotlin/jvm/functions/Function3;".repeat(captures) + ")Ljava/lang/Object;",
      false,
    )
    visitVarInsn(Opcodes.ALOAD, 1)
    visitIntInsn(Opcodes.BIPUSH, 54)
    visitMethodInsn(
      Opcodes.INVOKESTATIC,
      CLK,
      "rememberComposableLambda",
      "(IZLjava/lang/Object;L$COMPOSER;I)Landroidx/compose/runtime/internal/ComposableLambda;",
      false,
    )
    visitInsn(Opcodes.POP)
  }

  // ── what the call site actually says ───────────────────────────────────────────────────────────

  @Test fun `the changed and default masks are read off a composable call site`() {
    val m = method { restartGroup { scaffoldCall(CHANGED_CONTENT_UNKNOWN) } }
    assertEquals(
      mapOf("androidx/compose/material3/ScaffoldKt.Scaffold-TvnljyQ$SCAFFOLD_DESC" to listOf(listOf(48, 509))),
      ClassTable.composeCallSiteChangedMasks(m),
    )
  }

  @Test fun `a shift count is not a mask - it belongs to the ishr that consumes it`() {
    // The real forwarding shape, lifted from `ScaffoldKt.Scaffold-TvnljyQ` offsets 1119-1141:
    //   ldc 12582912; sipush 896; iload $dirty; bipush 12; ishr; iand; ior; bipush 114; invokestatic
    // `12` is how far to shift the caller's own $dirty, not a parameter field. Recording it would
    // make the fingerprint move whenever an unrelated parameter was added anywhere in the enclosing
    // signature, and every such reload would then pay for a group replace it does not need.
    val m = method {
      restartGroup {
        visitInsn(Opcodes.ACONST_NULL)
        visitInsn(Opcodes.ACONST_NULL)
        visitInsn(Opcodes.ACONST_NULL)
        visitVarInsn(Opcodes.ALOAD, 1)
        visitLdcInsn(12582912)
        visitIntInsn(Opcodes.SIPUSH, 896)
        visitVarInsn(Opcodes.ILOAD, 2)
        visitIntInsn(Opcodes.BIPUSH, 12)
        visitInsn(Opcodes.ISHR)
        visitInsn(Opcodes.IAND)
        visitInsn(Opcodes.IOR)
        visitIntInsn(Opcodes.BIPUSH, 114)
        visitMethodInsn(
          Opcodes.INVOKESTATIC,
          "androidx/compose/material3/ScaffoldKt",
          "Scaffold-TvnljyQ",
          SCAFFOLD_DESC,
          false,
        )
      }
    }
    assertEquals(
      listOf(listOf(12582912, 896, 114)),
      ClassTable.composeCallSiteChangedMasks(m).values.single(),
    )
  }

  @Test fun `an ordinary java call carries no changed mask, so it is not a call site`() {
    val m = method {
      restartGroup {
        visitLdcInsn("hello")
        visitIntInsn(Opcodes.BIPUSH, 48)
        visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/String", "valueOf", "(Ljava/lang/String;I)V", false)
      }
    }
    assertTrue(ClassTable.composeCallSiteChangedMasks(m).isEmpty())
  }

  // ── the crash ──────────────────────────────────────────────────────────────────────────────────

  @Test fun `a content field flipping to static shifts the callee cursor`() {
    val apk = method { restartGroup { scaffoldCall(CHANGED_CONTENT_UNKNOWN) } }
    val push = method {
      restartGroup {
        rememberComposableLambda(-158070877, captures = 4)
        scaffoldCall(CHANGED_CONTENT_STATIC)
      }
    }

    assertEquals(
      "the caller's own group shape is IDENTICAL — this is precisely why the nesting detector " +
        "could not see the defect, and why the mask detector has to exist",
      ClassTable.groupShape(apk),
      ClassTable.groupShape(push),
    )
    assertTrue(
      "48 -> 805306416 flips Scaffold's `content` field (0x30000000) from zero to set, so Scaffold " +
        "stops calling changedInstance(content) and reads every later slot one early",
      ClassTable.shiftsCalleeSlotCursor(apk, push),
    )
    assertTrue(
      "and the unified question must answer REPLACE, since that is what routes the file to the " +
        "scoped group replace instead of the patching invalidation",
      ClassTable.requiresGroupReplace(apk, push),
    )
  }

  // ── the lines that must not be crossed ─────────────────────────────────────────────────────────

  @Test fun `an edit that leaves every mask alone is patched, not replaced`() {
    // A literal swap leaves every mask alone and must stay cheap: a group replace restarts the
    // affected subtree's remember{} state for nothing.
    val apk = method {
      restartGroup {
        visitLdcInsn("app_name")
        visitInsn(Opcodes.POP)
        scaffoldCall(CHANGED_CONTENT_UNKNOWN)
      }
    }
    val push = method {
      restartGroup {
        visitLdcInsn("LITERAL PATCH OK")
        visitInsn(Opcodes.POP)
        scaffoldCall(CHANGED_CONTENT_UNKNOWN)
      }
    }

    assertFalse(ClassTable.shiftsCalleeSlotCursor(apk, push))
    assertFalse(ClassTable.requiresGroupReplace(apk, push))
  }

  @Test fun `adding a sibling call to the same callee is an inserted group, not a shift`() {
    // `{A}` -> `{A, B}`: nothing the running composition executed has vanished, so no slot the APK
    // wrote is read at a different ordinal. Compose's own positional diff inserts around what is
    // there. This is the most common structural edit; flagging it would make the state-losing group
    // replace the default.
    val apk = method { restartGroup { scaffoldCall(CHANGED_CONTENT_UNKNOWN) } }
    val push = method {
      restartGroup {
        scaffoldCall(CHANGED_CONTENT_UNKNOWN)
        scaffoldCall(CHANGED_CONTENT_STATIC)
      }
    }

    assertFalse(ClassTable.shiftsCalleeSlotCursor(apk, push))
  }

  @Test fun `deleting a sibling call is a removed group, not a shift`() {
    val apk = method {
      restartGroup {
        scaffoldCall(CHANGED_CONTENT_UNKNOWN)
        scaffoldCall(CHANGED_CONTENT_STATIC)
      }
    }
    val push = method { restartGroup { scaffoldCall(CHANGED_CONTENT_UNKNOWN) } }

    assertFalse("nothing NEW is passed, so no callee reads a slot it did not write", ClassTable.shiftsCalleeSlotCursor(apk, push))
  }

  @Test fun `a callee only the pushed body calls is never compared`() {
    val apk = method { restartGroup { scaffoldCall(CHANGED_CONTENT_UNKNOWN) } }
    val push = method {
      restartGroup {
        scaffoldCall(CHANGED_CONTENT_UNKNOWN)
        scaffoldCall(CHANGED_CONTENT_STATIC, name = "SomethingElse")
      }
    }
    assertFalse(ClassTable.shiftsCalleeSlotCursor(apk, push))
  }

  // ── the nesting half must be untouched ─────────────────────────────────────────────────────────

  @Test fun `requiresGroupReplace still fires on a re-nesting, and still lets a sibling group land`() {
    fun groups(shape: String) = method {
      // `(` opens a replace group, `)` closes it, so "(())" is a wrap and "()()" two siblings.
      for (c in shape) {
        visitVarInsn(Opcodes.ALOAD, 1)
        if (c == '(') {
          visitLdcInsn(1)
          visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startReplaceGroup", "(I)V", true)
        } else {
          visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endReplaceGroup", "()V", true)
        }
      }
    }
    assertTrue(
      "wrapping on-screen children in a new container re-parents them",
      ClassTable.requiresGroupReplace(groups("()()"), groups("(())")),
    )
    assertFalse(
      "adding a sibling group inserts around what is there and must stay a cheap patch",
      ClassTable.requiresGroupReplace(groups("()"), groups("()()")),
    )
  }

  // ── the keys that make the replace scoped ──────────────────────────────────────────────────────

  @Test fun `a rememberComposableLambda key is collected - it is the form Compose 1_5+ emits`() {
    // `composableLambdaInstance` only ever holds the non-capturing singletons in
    // `ComposableSingletons$…`. Every capturing composable lambda (the kind a wrap edit creates) goes
    // through `rememberComposableLambda`, whose name does not start with "composableLambda". Missing
    // it yields an empty key set for the facade class, which demotes the scoped group replace to the
    // whole-composition rebuild that loses the navigation stack.
    val m = method { restartGroup { rememberComposableLambda(-158070877, captures = 1) } }
    assertEquals(setOf(-158070877), ClassTable.composableLambdaKeysOf(m))
  }

  @Test fun `the key survives a capture list longer than the old eight-instruction window`() {
    // `Scaffold`'s own wrapper spends 12 instructions between the key LDC and the invoke (7 captures
    // plus the indy, the composer and $changed). An eight-instruction look-back gives up before
    // reaching the key and returns nothing at all: a silent miss, not an error.
    val m = method { restartGroup { rememberComposableLambda(-1878788567, captures = 7) } }
    assertEquals(setOf(-1878788567), ClassTable.composableLambdaKeysOf(m))
  }

  @Test fun `two lambdas in one body keep their own keys`() {
    // The backward walk stops at the previous factory call, so one lambda's key can never be
    // attributed to the next, which would bash a live group at random.
    val m = method {
      restartGroup {
        rememberComposableLambda(111, captures = 2)
        rememberComposableLambda(222, captures = 2)
      }
    }
    assertEquals(setOf(111, 222), ClassTable.composableLambdaKeysOf(m))
  }

  // ── end to end, through the two entry points the server calls ──────────────────────────────────

  private fun classBytes(changed: Int, withWrapper: Boolean): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    cw.visitSource("WeeklyScreen.kt", null)
    val mv = cw.visitMethod(
      Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC,
      "WeeklyScreen\$lambda\$0",
      "(Lkotlin/jvm/functions/Function3;L$COMPOSER;I)V",
      null,
      null,
    )
    mv.visitCode()
    mv.restartGroup {
      if (withWrapper) mv.rememberComposableLambda(-158070877, captures = 4)
      mv.scaffoldCall(changed)
    }
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun tableWithApkBaseline(): ClassTable {
    val apk = classBytes(CHANGED_CONTENT_UNKNOWN, withWrapper = false)
    return ClassTable().apply { setBaselineBytesProbe { name -> if (name == OWNER) apk else null } }
  }

  @Test fun `previewRestructuredSourceFile names the file whose caller mask moved`() {
    val table = tableWithApkBaseline()
    assertEquals(
      "the file has to be named, because HotSwanV2Server holds back or replaces per FILE — a class " +
        "of it applying while its facade did not is the half-updated screen this project already paid for",
      "WeeklyScreen.kt",
      table.previewRestructuredSourceFile(OWNER, classBytes(CHANGED_CONTENT_STATIC, withWrapper = true)),
    )
  }

  @Test fun `previewRestructuredGroupKeys returns a key, so the replace stays SCOPED`() {
    val table = tableWithApkBaseline()
    val keys = table.previewRestructuredGroupKeys(OWNER, classBytes(CHANGED_CONTENT_STATIC, withWrapper = true))
    // The caller's own restart group (`12345`, opened by both bodies): the callee's shifted slots
    // live inside it, so replacing it is what rebuilds them. Reading only `@FunctionKeyMeta`, which
    // this body lacks, would fall through to the whole-class scan, whose only key here is the new
    // wrapper lambda's (`-158070877`), a group the running composition does not have yet
    // (`ClassTable.ownGroupKeysOf`).
    assertTrue(
      "an empty set here is not a no-op: HotSwanV2Server falls back to disposing EVERY root " +
        "composition, which can cost the navigation back stack. Keys: $keys",
      keys.contains(12345),
    )
  }

  @Test fun `an unchanged push names no file and needs no replace`() {
    val table = tableWithApkBaseline()
    val same = classBytes(CHANGED_CONTENT_UNKNOWN, withWrapper = false)
    assertNull(table.previewRestructuredSourceFile(OWNER, same))
    assertTrue(table.previewRestructuredGroupKeys(OWNER, same).isEmpty())
  }
  // ── the join: a body whose descriptor moved is still the same group ────────────────────────────
  //
  // `baseline[name + desc]` misses when a Kotlin lambda's captures are reordered: captures are
  // ordered by first use, and wrapping `content = content` into `content = { pv -> … }` moves where
  // `content` is first read:
  //
  //   APK  : WeeklyScreen$lambda$1(Function3, UI_NAV_ITEM, CoroutineScope, DrawerState, Composer, I)
  //   push : WeeklyScreen$lambda$1(UI_NAV_ITEM, CoroutineScope, DrawerState, Function3, Composer, I)
  //            @FunctionKeyMeta(key = 46417396) on both
  //
  // Without a join by group key the pushed body looks brand new, nothing compares it, and the
  // reload reports success with the screen unchanged.

  /** The group key of the `ModalNavigationDrawer` trailing lambda this fixture models. */
  private val LAMBDA1_KEY = 46417396

  private fun lambda1(captureFirst: Boolean, changed: Int, wrapper: Boolean): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    cw.visitSource("WeeklyScreen.kt", null)
    // The capture list, re-ordered exactly as the compiler re-ordered it.
    val desc = if (captureFirst) {
      "(Lkotlin/jvm/functions/Function3;Ljava/lang/String;L$COMPOSER;I)Lkotlin/Unit;"
    } else {
      "(Ljava/lang/String;Lkotlin/jvm/functions/Function3;L$COMPOSER;I)Lkotlin/Unit;"
    }
    val mv = cw.visitMethod(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, "WeeklyScreen\$lambda\$1", desc, null, null)
    // `@FunctionKeyMeta(key = …)`: the identity that does not move.
    mv.visitAnnotation("Landroidx/compose/runtime/internal/FunctionKeyMeta;", false).also {
      it.visit("key", LAMBDA1_KEY)
      it.visitEnd()
    }
    mv.visitCode()
    mv.restartGroup {
      if (wrapper) mv.rememberComposableLambda(-331540157, captures = 4)
      mv.scaffoldCall(changed)
    }
    mv.visitInsn(Opcodes.ARETURN.let { Opcodes.RETURN })
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  @Test fun `a re-ordered capture list still joins to the running body, by group key`() {
    val apk = lambda1(captureFirst = true, changed = CHANGED_CONTENT_UNKNOWN, wrapper = false)
    val push = lambda1(captureFirst = false, changed = CHANGED_CONTENT_STATIC, wrapper = true)
    val table = ClassTable().apply { setBaselineBytesProbe { n -> if (n == OWNER) apk else null } }

    assertEquals(
      "the descriptors differ, so `name + desc` misses; the @FunctionKeyMeta key is what the live " +
        "slot table is indexed by, and it is unchanged",
      "WeeklyScreen.kt",
      table.previewRestructuredSourceFile(OWNER, push),
    )
    assertTrue(
      "and the group that must be replaced has to be named",
      table.previewRestructuredGroupKeys(OWNER, push).contains(LAMBDA1_KEY),
    )
  }

  @Test fun `the key join refuses to guess when the key is not unique`() {
    // A wrong pairing feeds requiresGroupReplace two unrelated bodies and can bash a live group at
    // random, strictly worse than the miss it fixes. Two pushed bodies sharing a key pair with none.
    fun keyed(name: String, key: Int) = MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, name, "()V", null, null).also {
      it.visibleAnnotations = listOf(
        AnnotationNode("Landroidx/compose/runtime/internal/FunctionKeyMeta;").apply { visit("key", key) },
      )
    }
    val cand = keyed("a", 7)
    val twin = keyed("b", 7)
    val running = keyed("r", 7)
    assertNull(
      "the key is on two pushed bodies, so it identifies neither",
      ClassTable.runningCounterpartByKey(cand, listOf(cand, twin), listOf(running)),
    )
    assertEquals(
      "unique on both sides, so it must join",
      running,
      ClassTable.runningCounterpartByKey(cand, listOf(cand), listOf(running, keyed("s", 8))),
    )
  }

  @Test fun `a composable-lambda key wrapped in HotSwan's own literal probe is still found`() {
    // Our compiler plugin rewrites Int literals (composable-lambda keys included) into
    //   ldc "<file>:<offset>"; ldc <value>; invokestatic Interpreter.literalInt
    // so the `tracked` flag sits one call further along than in un-instrumented Compose output.
    // Without stepping over the probe the shape test fails on every HotSwan-built class, and the
    // backward scan could then latch an unrelated `LDC <int>; iconst_0/1` pair and bash a group key
    // the edit never touched.
    val m = method {
      restartGroup {
        visitLdcInsn("WeeklyScreen.kt:2539")
        visitLdcInsn(-331540157)
        visitMethodInsn(
          Opcodes.INVOKESTATIC,
          "com/skydoves/compose/hotswan/interpreter/runtime/Interpreter",
          "literalInt",
          "(Ljava/lang/String;I)I",
          false,
        )
        visitInsn(Opcodes.ICONST_1)
        visitVarInsn(Opcodes.ALOAD, 0)
        visitVarInsn(Opcodes.ALOAD, 1)
        visitIntInsn(Opcodes.BIPUSH, 54)
        visitMethodInsn(
          Opcodes.INVOKESTATIC,
          CLK,
          "rememberComposableLambda",
          "(IZLjava/lang/Object;L$COMPOSER;I)Landroidx/compose/runtime/internal/ComposableLambda;",
          false,
        )
        visitInsn(Opcodes.POP)
      }
    }
    assertEquals(setOf(-331540157), ClassTable.composableLambdaKeysOf(m))
  }
}
