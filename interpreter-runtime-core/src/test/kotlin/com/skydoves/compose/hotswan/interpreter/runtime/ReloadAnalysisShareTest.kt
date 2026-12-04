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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode
import java.net.ServerSocket
import java.util.Base64

/**
 * **One reload request analyses each pushed class once** (`ClassTable.beginReloadAnalysis`).
 *
 * The server previews a push up to three times before it writes anything (declined methods, methods that
 * revert to the installed build, re-nesting) and then swaps it; unshared, each pass runs `admitMethod`'s
 * slot-walk analysis for every method again. These pin that the request shares that work and that sharing changes no
 * decision: for every answer `admitMethod` can give (install, a decline that keeps the installed build's
 * body, one that keeps the session's, a group replace, a repaired body) and for a push whose group keys the
 * swap puts back, the same requests with the analysis off reply, log and install exactly the same.
 */
class ReloadAnalysisShareTest {

  private companion object {
    const val OWNER = "com/example/ScreenKt"
    const val COMPOSER = "androidx/compose/runtime/Composer"
    const val FUNCTION_KEY_META = "Landroidx/compose/runtime/internal/FunctionKeyMeta;"
    const val SCREEN = "Screen(Landroidx/compose/runtime/Composer;I)V"
    const val CARD = "Card(Landroidx/compose/runtime/Composer;I)V"
    const val NESTED = "com/example/ScreenKt\$Screen\$1"

    /** The declined-lambda shapes, as `DeclinedLambdaAtomicityTest` builds them. */
    const val APP = "com/example/AppKt"
    const val APP_DESC = "(Ljava/lang/String;L$COMPOSER;I)V"
    const val PANEL = "SavedItemsPanel$APP_DESC"
    const val PANEL_LAMBDA = "com/example/AppKt\$SavedItemsPanel\$1"
    const val SIBLING_LAMBDA = "com/example/AppKt\$RouteListPanel\$1"

    /** `SlotWalkReconciliationTest`'s probe, the shape the swap repairs. */
    const val PROBE = "com/example/ProbeKt"
  }

  private object InlineMainThread : MainThreadExecutor {
    override fun post(action: () -> Unit) = Unit
    override fun postDelayed(delayMs: Long, action: () -> Unit) = Unit
  }

  private val logLines = mutableListOf<String>()
  private val originalSink = HotLog.sink

  @Before fun setUp() {
    HotLog.sink = HotLog.Sink { _, _, msg, _ -> synchronized(logLines) { logLines += msg } }
  }

  @After fun tearDown() {
    HotLog.sink = originalSink
    System.clearProperty("hotswan.shareReloadAnalysis")
    System.clearProperty("hotswan.keepGroupKeys")
  }

  // ── fixtures ────────────────────────────────────────────────────────────────────────────────────

  /**
   * Two restartable composables, each opening a replace group (key + 1 + [replaceKeyShift]) around a literal.
   * [paddingStrings] adds a method holding that many distinct 60,000-character constants, to make the class
   * as large as a test needs.
   */
  private fun screen(literal: Int, replaceKeyShift: Int = 0, paddingStrings: Int = 0, name: String = OWNER): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, null, "java/lang/Object", null)
    if (paddingStrings > 0) {
      cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "padding", "()V", null, null).apply {
        visitCode()
        repeat(paddingStrings) { i ->
          visitLdcInsn(i.toString().padEnd(60_000, 'x'))
          visitInsn(Opcodes.POP)
        }
        visitInsn(Opcodes.RETURN)
        visitMaxs(0, 0)
        visitEnd()
      }
    }
    for ((name, key) in listOf("Screen" to 11_111, "Card" to 22_222)) {
      cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, name, "(L$COMPOSER;I)V", null, null).apply {
        visitAnnotation(FUNCTION_KEY_META, false).apply {
          visit("key", key)
          visitEnd()
        }
        visitCode()
        visitVarInsn(Opcodes.ALOAD, 0)
        visitLdcInsn(key)
        visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startRestartGroup", "(I)L$COMPOSER;", true)
        visitVarInsn(Opcodes.ASTORE, 0)
        visitVarInsn(Opcodes.ALOAD, 0)
        visitLdcInsn(key + 1 + replaceKeyShift)
        visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startReplaceGroup", "(I)V", true)
        visitLdcInsn(literal)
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
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** A class compiled out of `Screen`'s body: its EnclosingMethod makes the server preview the closure. */
  private fun nested(name: String = NESTED, outer: String = OWNER): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V11, Opcodes.ACC_FINAL, name, null, "java/lang/Object", null)
    cw.visitOuterClass(outer, "Screen", "(L$COMPOSER;I)V")
    cw.visitMethod(Opcodes.ACC_PUBLIC, "invoke", "()V", null, null).apply {
      visitCode()
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  /**
   * `AppKt` with two restart-group composables. [skewed] gives `SavedItemsPanel` an extra `$changed`
   * comparison that displaces the `remember {}` slot (refused, or replaced by key when the class names a
   * [sourceFile]); [appended] gives it a second `remember {}` after the first, which is prefix-safe, so it
   * applies, and from then on the session's body owns the method's slots.
   */
  private fun app(literal: String, skewed: Boolean = false, appended: Boolean = false, sourceFile: String? = null): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, APP, null, "java/lang/Object", null)
    if (sourceFile != null) cw.visitSource(sourceFile, null)
    for ((name, key) in listOf("SavedItemsPanel" to 111, "RouteListPanel" to 222)) {
      val edited = name == "SavedItemsPanel"
      val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, name, APP_DESC, null, null)
      mv.visitAnnotation(FUNCTION_KEY_META, false).apply {
        visit("key", key)
        visitEnd()
      }
      mv.visitCode()
      mv.visitVarInsn(Opcodes.ALOAD, 1)
      mv.visitLdcInsn(key)
      mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startRestartGroup", "(I)L$COMPOSER;", true)
      mv.visitVarInsn(Opcodes.ASTORE, 1)
      for (call in if (edited && skewed) listOf("changedInstance", "changed") else listOf("changedInstance")) {
        val skip = Label()
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, call, "(Ljava/lang/Object;)Z", true)
        mv.visitJumpInsn(Opcodes.IFEQ, skip)
        mv.visitLabel(skip)
      }
      repeat(if (edited && appended) 2 else 1) {
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "rememberedValue", "()Ljava/lang/Object;", true)
        mv.visitInsn(Opcodes.POP)
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitInsn(Opcodes.ACONST_NULL)
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "updateRememberedValue", "(Ljava/lang/Object;)V", true)
      }
      mv.visitLdcInsn("$name:$literal")
      mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/example/TextKt", "Text", "(Ljava/lang/String;)V", false)
      mv.visitVarInsn(Opcodes.ALOAD, 1)
      mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endRestartGroup", "()Ljava/lang/Object;", true)
      mv.visitInsn(Opcodes.POP)
      mv.visitInsn(Opcodes.RETURN)
      mv.visitMaxs(0, 0)
      mv.visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** A lambda class compiled out of `AppKt.<outerMethod>`. */
  private fun appLambda(name: String, outerMethod: String, literal: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, null, "java/lang/Object", null)
    cw.visitOuterClass(APP, outerMethod, APP_DESC)
    cw.visitMethod(Opcodes.ACC_PUBLIC, "invoke", "()Ljava/lang/Object;", null, null).apply {
      visitCode()
      visitLdcInsn(literal)
      visitInsn(Opcodes.ARETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  /**
   * `probe(Object, Composer, int): Boolean`: open the group, compare the parameter, read a slot. With
   * [shortCircuit] the comparison sits behind the incremental compile's `$dirty` short circuit, which skips
   * a cursor advance the installed body always makes; the swap repairs that body.
   */
  private fun probe(literal: String, shortCircuit: Boolean = false): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, PROBE, null, "java/lang/Object", null)
    val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "probe", "(Ljava/lang/Object;L$COMPOSER;I)Z", null, null)
    mv.visitAnnotation(FUNCTION_KEY_META, false).apply {
      visit("key", 4242)
      visitEnd()
    }
    mv.visitCode()
    mv.visitInsn(Opcodes.ICONST_0)
    mv.visitVarInsn(Opcodes.ISTORE, 3)
    mv.visitVarInsn(Opcodes.ALOAD, 1)
    mv.visitLdcInsn(4242)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startRestartGroup", "(I)L$COMPOSER;", true)
    mv.visitVarInsn(Opcodes.ASTORE, 1)
    if (shortCircuit) {
      // ($dirty and 0b1110 == 0b0100) || (($dirty and 0b1000) != 0 && changedInstance(p))
      val lTrue = Label()
      val lFalse = Label()
      val lEnd = Label()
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
    } else {
      mv.visitVarInsn(Opcodes.ALOAD, 1)
      mv.visitVarInsn(Opcodes.ALOAD, 0)
      mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "changedInstance", "(Ljava/lang/Object;)Z", true)
    }
    mv.visitVarInsn(Opcodes.ISTORE, 3)
    mv.visitVarInsn(Opcodes.ALOAD, 1)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "rememberedValue", "()Ljava/lang/Object;", true)
    mv.visitInsn(Opcodes.POP)
    mv.visitLdcInsn(literal)
    mv.visitInsn(Opcodes.POP)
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

  // ── running requests ────────────────────────────────────────────────────────────────────────────

  private fun server(table: ClassTable) = HotSwanV2Server(
    InterpreterDispatcher(table, StubArtBridge()),
    javaClass.classLoader!!,
    basePort = ServerSocket(0).use { it.localPort },
    mainThread = InlineMainThread,
  )

  private fun request(classes: Map<String, ByteArray>) = Messages.InterpreterReloadRequest(
    buildId = "b1",
    compilerPluginVersion = "test",
    interpClasses = classes.mapValues { Base64.getEncoder().encodeToString(it.value) },
  )

  private fun reload(apk: ByteArray, pushed: ByteArray, extra: Map<String, ByteArray> = emptyMap()): ClassTable {
    val table = ClassTable().apply {
      setArtClassProbe { _ -> false }
      setBaselineBytesProbe { n -> if (n == OWNER) apk else null }
      installNewFromBytecode(apk)
    }
    val reply = server(table).handleReload(request(mapOf(OWNER to pushed) + extra))
    assertTrue("the reload applies: $reply", reply is Messages.InterpreterReloadResponse.Ok)
    return table
  }

  /** What a sequence of requests decided, plus the analysis's own report, which only the shared arm has. */
  private class Outcome(val replies: List<Any>, val log: List<String>, val bodies: Map<String, String>, val analysis: List<String>) {
    val decided: Triple<List<Any>, List<String>, Map<String, String>> get() = Triple(replies, log, bodies)
  }

  /**
   * Runs [requests] through one server against an installed build of [apk] and returns every reply, every
   * line logged and every body the table ends up holding. The first request is normally the installed build
   * itself, which registers its classes the way the device's first push does.
   */
  private fun outcome(share: Boolean, apk: Map<String, ByteArray>, vararg requests: Map<String, ByteArray>): Outcome {
    System.setProperty("hotswan.shareReloadAnalysis", share.toString())
    synchronized(logLines) { logLines.clear() }
    val table = ClassTable().apply {
      setArtClassProbe { _ -> false }
      setBaselineBytesProbe { n -> apk[n] }
    }
    val server = server(table)
    val replies = requests.map { classes ->
      when (val reply = server.handleReload(request(classes))) {
        // Per server instance, so never equal between two arms.
        is Messages.InterpreterReloadResponse.Ok -> reply.copy(imageId = null, processSessionId = "")
        else -> reply
      }
    }
    val lines = synchronized(logLines) { logLines.toList() }
    val names = (apk.keys + requests.flatMap { it.keys }).toSortedSet()
    return Outcome(
      replies,
      lines.filterNot { it.startsWith("reload analysis:") },
      names.associateWith { bodiesOf(table, it) },
      lines.filter { it.startsWith("reload analysis:") },
    )
  }

  /** Every method the table holds for [name], instruction by instruction, or `<absent>`. */
  private fun bodiesOf(table: ClassTable, name: String): String {
    val cls = table.findInterpretedClass(name) ?: return "<absent>"
    return cls.methodTable.toSortedMap().entries.joinToString("\n\n") { (key, m) ->
      val insns = m.instructions.toArray()
      val labels = insns.filterIsInstance<LabelNode>().withIndex().associate { (i, l) -> l to "L$i" }
      key + "\n" + insns.joinToString("\n") { i ->
        when (i) {
          is LabelNode -> labels.getValue(i)
          is LdcInsnNode -> "${i.opcode} ${i.cst}"
          is MethodInsnNode -> "${i.opcode} ${i.owner}.${i.name}${i.desc}"
          is FieldInsnNode -> "${i.opcode} ${i.owner}.${i.name}:${i.desc}"
          is VarInsnNode -> "${i.opcode} ${i.`var`}"
          is IntInsnNode -> "${i.opcode} ${i.operand}"
          is JumpInsnNode -> "${i.opcode} ${labels[i.label]}"
          is TypeInsnNode -> "${i.opcode} ${i.desc}"
          else -> "${i.opcode}"
        }
      }
    }
  }

  private fun analysisLine() = synchronized(logLines) { logLines.filter { it.startsWith("reload analysis:") } }

  private fun counts(line: String): Pair<Int, Int> =
    Regex("(\\d+) admission\\(s\\) computed").find(line)!!.groupValues[1].toInt() to
      Regex("computed, (\\d+) reused").find(line)!!.groupValues[1].toInt()

  private fun parsesReused(line: String): Int = Regex("(\\d+) preview parse\\(s\\) reused").find(line)!!.groupValues[1].toInt()

  private fun reused(o: Outcome): Int = o.analysis.sumOf { counts(it).second }

  private fun installedLiteral(table: ClassTable, method: String): Int =
    table.findInterpretedClass(OWNER)!!.methodTable.getValue(method).instructions.toArray()
      .filterIsInstance<LdcInsnNode>().mapNotNull { it.cst as? Int }
      .first { it != 11_111 && it != 11_112 && it != 22_222 && it != 22_223 }

  // ── what is shared ──────────────────────────────────────────────────────────────────────────────

  @Test
  fun `the re-nesting preview and the swap share one admission per method`() {
    System.setProperty("hotswan.shareReloadAnalysis", "true")
    val table = reload(screen(1), screen(2))
    // One class, no nested class (so no closure previews): the re-nesting preview computes each of the two
    // admissions and the swap reuses them.
    val line = analysisLine().single()
    assertEquals(line, 2 to 2, counts(line))
    assertEquals(2, installedLiteral(table, SCREEN))
    assertEquals(2, installedLiteral(table, CARD))
  }

  @Test
  fun `a push with a nested class shares the admissions across all four passes`() {
    System.setProperty("hotswan.shareReloadAnalysis", "true")
    val table = reload(screen(1), screen(2), extra = mapOf(NESTED to nested()))
    // `Screen` and `Card` are computed once by the declined-closure preview and reused by the retained-
    // baseline preview, the re-nesting preview and the swap (2 x 3). The nested `invoke` opens no group, so it
    // is answered without comparing anything and never kept.
    val line = analysisLine().single()
    assertEquals(line, 2 to 6, counts(line))
    // The owner's parse serves the retained-baseline and the re-nesting previews; the swap parses its own.
    assertEquals(line, 2, parsesReused(line))
    assertEquals(2, installedLiteral(table, SCREEN))
  }

  @Test
  fun `a push past the parse budget is parsed again by each preview and decided the same`() {
    System.setProperty("hotswan.shareReloadAnalysis", "true")
    // 9 x 60,000 characters: past the 512 KB the previews may keep parsed.
    val apk = screen(1, paddingStrings = 9)
    val pushed = screen(2, paddingStrings = 9)
    assertTrue(pushed.size > 512 * 1024)
    val table = reload(apk, pushed, extra = mapOf(NESTED to nested()))
    val line = analysisLine().single()
    assertEquals(line, 0, parsesReused(line))
    assertTrue("the answers are still shared: $line", counts(line).second > 0)
    assertEquals(2, installedLiteral(table, SCREEN))
  }

  @Test
  fun `the parse budget counts every class kept, not each class alone`() {
    System.setProperty("hotswan.shareReloadAnalysis", "true")
    // Three owners of ~180 KB (3 x 60,000 characters): any two fit in 512 KB, all three do not.
    val owners = (1..3).map { "com/example/Owner${it}Kt" }
    val apk = owners.associateWith { screen(1, paddingStrings = 3, name = it) }
    val push = LinkedHashMap<String, ByteArray>()
    for (o in owners) {
      push[o] = screen(2, paddingStrings = 3, name = o)
      push["$o\$Screen\$1"] = nested("$o\$Screen\$1", o)
    }
    val sizes = owners.map { push.getValue(it).size }
    assertTrue("$sizes", sizes.take(2).sum() <= 512 * 1024 && sizes.sum() > 512 * 1024)
    val table = ClassTable().apply {
      setArtClassProbe { _ -> false }
      setBaselineBytesProbe { n -> apk[n] }
    }
    assertTrue(server(table).handleReload(request(push)) is Messages.InterpreterReloadResponse.Ok)
    // The first two owners serve the retained-baseline and the re-nesting previews from their kept parse; the
    // third is past the budget and parsed again by each.
    val line = analysisLine().single()
    assertEquals(line, 4, parsesReused(line))
  }

  @Test
  fun `a method table is never replaced by itself`() {
    // The analysis recognises a changed class by its table's identity; a table put back as itself would not read as
    // changed, so the table refuses it.
    val cls = ClassTable().installNewFromBytecode(screen(1))
    val current = cls.methodTable as MutableMap<String, org.objectweb.asm.tree.MethodNode>
    val refused = runCatching { cls.replaceMethodTable(current) }.exceptionOrNull()
    assertTrue("$refused", refused is IllegalStateException)
    cls.replaceMethodTable(HashMap(current))
  }

  @Test
  fun `switched off, nothing is shared and the same bodies are installed`() {
    System.setProperty("hotswan.shareReloadAnalysis", "false")
    val table = reload(screen(1), screen(2))
    assertEquals(emptyList<String>(), analysisLine())
    assertEquals(2, installedLiteral(table, SCREEN))
    assertEquals(2, installedLiteral(table, CARD))
  }

  // ── what sharing must never change ──────────────────────────────────────────────────────────────

  @Test
  fun `a decline that keeps the installed build's body withholds the same lambda either way`() {
    val apk = mapOf(APP to app("apk"))
    val edit = linkedMapOf(
      APP to app("edited", skewed = true),
      PANEL_LAMBDA to appLambda(PANEL_LAMBDA, "SavedItemsPanel", "new-child"),
      SIBLING_LAMBDA to appLambda(SIBLING_LAMBDA, "RouteListPanel", "new-sibling"),
    )
    val on = outcome(share = true, apk, apk, edit)
    val off = outcome(share = false, apk, apk, edit)
    assertEquals(off.decided, on.decided)
    assertTrue(on.log.joinToString("\n"), on.log.any { "SavedItemsPanel: DECLINED" in it && "retained=apk" in it })
    assertEquals("<absent>", on.bodies[PANEL_LAMBDA])
    assertTrue("the decision was shared: ${on.analysis}", reused(on) > 0)
  }

  @Test
  fun `a decline that rolls its lambda back to the installed build does so either way`() {
    val apk = mapOf(APP to app("apk"), PANEL_LAMBDA to appLambda(PANEL_LAMBDA, "SavedItemsPanel", "apk-child"))
    val v2 = mapOf(APP to app("v2"), PANEL_LAMBDA to appLambda(PANEL_LAMBDA, "SavedItemsPanel", "v2-child"))
    val v3 = mapOf(APP to app("v3", skewed = true), PANEL_LAMBDA to appLambda(PANEL_LAMBDA, "SavedItemsPanel", "v3-child"))
    val on = outcome(share = true, apk, apk, v2, v3)
    val off = outcome(share = false, apk, apk, v2, v3)
    assertEquals(off.decided, on.decided)
    assertTrue(on.log.joinToString("\n"), on.log.any { "reverted to the installed build's body" in it })
    assertTrue(on.bodies.getValue(PANEL_LAMBDA), "apk-child" in on.bodies.getValue(PANEL_LAMBDA))
    assertTrue("the decision was shared: ${on.analysis}", reused(on) > 0)
  }

  @Test
  fun `a decline that keeps the session's body keeps its lambda either way`() {
    val apk = mapOf(APP to app("apk"), PANEL_LAMBDA to appLambda(PANEL_LAMBDA, "SavedItemsPanel", "apk-child"))
    val v2 = mapOf(APP to app("v2", appended = true), PANEL_LAMBDA to appLambda(PANEL_LAMBDA, "SavedItemsPanel", "v2-child"))
    val v3 = mapOf(
      APP to app("v3", skewed = true, appended = true),
      PANEL_LAMBDA to appLambda(PANEL_LAMBDA, "SavedItemsPanel", "v3-child"),
    )
    val on = outcome(share = true, apk, apk, v2, v3)
    val off = outcome(share = false, apk, apk, v2, v3)
    assertEquals(off.decided, on.decided)
    assertTrue(on.log.joinToString("\n"), on.log.any { "SavedItemsPanel: DECLINED" in it && "retained=session" in it })
    assertTrue(on.bodies.getValue(PANEL_LAMBDA), "v2-child" in on.bodies.getValue(PANEL_LAMBDA))
    assertTrue("the decision was shared: ${on.analysis}", reused(on) > 0)
  }

  @Test
  fun `a group replace names the same keys and installs the same body either way`() {
    // Table-level: this suite has no Compose runtime, so the server would hold a re-shaping file back
    // instead of swapping it. The calls are the server's, in its order.
    fun run(share: Boolean): List<Any> {
      System.setProperty("hotswan.shareReloadAnalysis", share.toString())
      val apk = app("apk", sourceFile = "App.kt")
      val table = ClassTable().apply {
        setArtClassProbe { _ -> false }
        setBaselineBytesProbe { n -> if (n == APP) apk else null }
        installNewFromBytecode(apk)
      }
      table.swapAndCollectComposableKeyDelta(app("v2", appended = true, sourceFile = "App.kt"))
      val pushed = app("v3", skewed = true, appended = true, sourceFile = "App.kt")
      table.beginReloadAnalysis()
      val file = table.previewRestructuredSourceFile(APP, pushed)
      val keys = table.previewRestructuredGroupKeys(APP, pushed)
      val delta = table.swapAndCollectComposableKeyDelta(pushed)
      val line = table.endReloadAnalysis()
      // The re-nesting preview stops at the first group replace (`SavedItemsPanel`), the key preview reuses it
      // and computes `RouteListPanel`, and the swap reuses both.
      if (share) assertEquals(line, 2 to 3, counts(line!!))
      return listOf(file.toString(), keys, delta, bodiesOf(table, APP))
    }
    val off = run(share = false)
    val on = run(share = true)
    assertEquals(off, on)
    assertEquals("App.kt", on[0])
    assertTrue("the swap replaces the group: ${on[2]}", (on[2] as ClassTable.ComposableKeyDelta).groupReplaceKeys.isNotEmpty())
  }

  @Test
  fun `a repaired body is built again by the swap, from the node it installs`() {
    val apk = mapOf(PROBE to probe("apk"))
    val edit = mapOf(PROBE to probe("edited", shortCircuit = true))
    val on = outcome(share = true, apk, apk, edit)
    val off = outcome(share = false, apk, apk, edit)
    assertEquals(off.decided, on.decided)
    assertTrue(on.log.joinToString("\n"), on.log.any { "probe: RECONCILED" in it })
    // The re-nesting preview asks once, and the swap asks again rather than reuse it: a repaired body is
    // built from the node it was asked about, and only the swap's node is installed. Today the two are
    // equal, because the swap rewrites a node only where its bodies differ in constants alone, which never
    // needs a repair; the count is what keeps a reuse from slipping in unseen.
    assertEquals(on.analysis.toString(), 2 to 0, counts(on.analysis.last()))
  }

  @Test
  fun `a push whose group keys the swap puts back installs the same body either way`() {
    System.setProperty("hotswan.keepGroupKeys", "true")
    val apk = mapOf(OWNER to screen(1))
    // A longer literal moves the replace group's key (+31), as Compose's offset-derived keys do.
    val edit = mapOf(OWNER to screen(22, replaceKeyShift = 31))
    val on = outcome(share = true, apk, apk, edit)
    val off = outcome(share = false, apk, apk, edit)
    assertEquals(off.decided, on.decided)
    assertTrue(on.log.joinToString("\n"), on.log.count { "kept 1 Compose group key(s)" in it } == 2)
    assertTrue("the decision was shared: ${on.analysis}", reused(on) > 0)
  }

  @Test
  fun `an answer about bodies the class no longer runs is never used`() {
    // The preview decides against the session's body; a revert then puts the installed build's body back
    // before the swap. The server never reverts a class it is about to swap (only withheld classes revert),
    // so this is the table changing under the analysis by a path that does not tell the analysis.
    fun run(share: Boolean): Pair<String, ClassTable.ComposableKeyDelta> {
      System.setProperty("hotswan.shareReloadAnalysis", share.toString())
      val apk = app("apk")
      val table = ClassTable().apply {
        setArtClassProbe { _ -> false }
        setBaselineBytesProbe { n -> if (n == APP) apk else null }
        installNewFromBytecode(apk)
      }
      table.swapAndCollectComposableKeyDelta(app("v2", appended = true))
      val pushed = app("v3", skewed = true, appended = true)
      table.beginReloadAnalysis()
      // Against the session's body, the preview keeps that body.
      assertEquals(setOf(PANEL), table.previewDeclinedMethods(APP, pushed).keys)
      assertEquals(emptySet<String>(), table.previewMethodsRetainingBaseline(APP, pushed))
      assertTrue(table.revertToBaseline(APP))
      val delta = table.swapAndCollectComposableKeyDelta(pushed)
      table.endReloadAnalysis()
      return bodiesOf(table, APP) to delta
    }
    val off = run(share = false)
    val on = run(share = true)
    assertEquals(off, on)
    assertFalse("the session's body, which the revert removed, is not put back: ${on.first}", "SavedItemsPanel:v2" in on.first)
  }
}
