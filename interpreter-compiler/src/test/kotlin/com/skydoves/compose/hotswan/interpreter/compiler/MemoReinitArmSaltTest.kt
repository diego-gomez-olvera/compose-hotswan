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
package com.skydoves.compose.hotswan.interpreter.compiler

import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.tree.AbstractInsnNode
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.InsnNode
import org.jetbrains.org.objectweb.asm.tree.IntInsnNode
import org.jetbrains.org.objectweb.asm.tree.LdcInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.jetbrains.org.objectweb.asm.tree.VarInsnNode
import org.jetbrains.org.objectweb.asm.tree.analysis.Analyzer
import org.jetbrains.org.objectweb.asm.tree.analysis.SourceInterpreter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Every memo re-init salt is odd. An interpreted body pays the arm slot with the runtime's even
 * `MEMO_ARM_INTERPRETED`, and that is safe only because no salt can equal it: a revert to the compiled body must
 * find its arm changed and re-memoize. Read off the real output (real Compose plugin, ASM): the constant each
 * `Composer.changed(Int)` arm is called with, across bodies whose dump hashes land on both parities.
 */
class MemoReinitArmSaltTest {

  @get:Rule val tmp = TemporaryFolder()

  private val source = """
    package demo

    import androidx.compose.runtime.Composable

    fun log(s: String) { }

    @Composable fun Sink(onEvent: () -> Unit) { }

    // Bodies that differ in shape, not in one character: a salt is a String hash of the body's dump, and dumps a
    // single digit apart hash an arithmetic progression with an even step, so they would all share one parity and
    // a salt left even could pass unseen.
    @Composable fun A1(p: String) { Sink { log(p) } }
    @Composable fun A2(p: String) { Sink { log(p + p) } }
    @Composable fun A3(p: String) { Sink { log("x" + p) } }
    @Composable fun A4(p: String) { Sink { log(p.length.toString()) } }
    @Composable fun A5(p: String) { Sink { log(p); log(p) } }
    @Composable fun A6(p: String) { Sink { log(p.uppercase()) } }
    @Composable fun A7(p: String) { Sink { if (p.isEmpty()) log("e") else log(p) } }
    @Composable fun A8(p: String) { Sink { log(p.reversed()) } }
  """

  private fun intBefore(insn: AbstractInsnNode): Int? {
    var p: AbstractInsnNode? = insn.previous
    while (p != null && p.opcode < 0) p = p.previous // labels, line numbers, frames
    return when {
      p is IntInsnNode && (p.opcode == Opcodes.BIPUSH || p.opcode == Opcodes.SIPUSH) -> p.operand
      p is LdcInsnNode && p.cst is Int -> p.cst as Int
      p is InsnNode && p.opcode in Opcodes.ICONST_M1..Opcodes.ICONST_5 -> p.opcode - Opcodes.ICONST_0
      else -> null
    }
  }

  @Test fun `every arm the adapter emits is called with an odd salt`() {
    val app = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("memo-arm-salt"),
      moduleName = "memo-arm-salt",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to source),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true", "promoteFileLocalRefs=true"),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)
    val salts = app.emittedClassInternalNames().mapNotNull { n -> app.bytesOf(n)?.let { ClassNode().also { c -> ClassReader(it).accept(c, 0) } } }
      .flatMap { it.methods }
      .flatMap { m ->
        m.instructions.filter {
          it is MethodInsnNode && it.name == "changed" && it.desc == "(I)Z" && it.owner == "androidx/compose/runtime/Composer"
        }.mapNotNull { intBefore(it) }
      }
    // Positive control: eight adapted bodies, each with one memoized lambda, so eight arms.
    assertEquals("one arm per adapted lambda cache site: $salts", 8, salts.size)
    assertTrue("every salt is odd: $salts", salts.all { it % 2 != 0 })
    assertTrue("the salts are per body, not one constant: $salts", salts.toSet().size > 1)
  }

  /**
   * The producer pays an arm ahead of a plain `remember` whose calculation returns a lambda, on the reading that
   * Compose makes that `remember` a `Composer.cache` of a lambda and the adapter arms it. Checked here rather than
   * assumed: the body's only cache site is the `remember` (the lambda inside a calculation is not memoized).
   */
  @Test fun `a remember whose calculation is a lambda is armed like a memoized lambda`() {
    val app = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("memo-arm-remember"),
      moduleName = "memo-arm-remember",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (
        "Screen.kt" to """
          package demo

          import androidx.compose.runtime.Composable
          import androidx.compose.runtime.remember

          fun log(s: String) { }

          @Composable fun Sink(onEvent: () -> Unit) { }
          @Composable fun RememberedLambda(p: String) {
            val f = remember { { log("r") } }
            Sink(f)
          }
          @Composable fun RememberedValue(p: String) {
            val n = remember { p.length }
            Sink(onEvent = NoOp)
          }
          // Compose leaves a @DontMemoize lambda unmemoized, so there is no cache for the adapter to arm (the producer
          // pays nothing for it either).
          @Composable fun NotMemoized(p: String) {
            Sink(@androidx.compose.runtime.DontMemoize { log(p) })
          }
          val NoOp: () -> Unit = { }
        """
        ),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true", "promoteFileLocalRefs=true"),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)
    val arms = app.emittedClassInternalNames().mapNotNull { n -> app.bytesOf(n)?.let { ClassNode().also { c -> ClassReader(it).accept(c, 0) } } }
      .flatMap { it.methods }
      .flatMap { m ->
        m.instructions.filter {
          it is MethodInsnNode && it.name == "changed" && it.desc == "(I)Z" && it.owner == "androidx/compose/runtime/Composer"
        }.mapNotNull { intBefore(it) }
      }
    assertEquals(
      "the remembered lambda is armed; the remembered value and the @DontMemoize lambda are not: $arms",
      1,
      arms.size,
    )
  }

  /**
   * A memoized lambda inside a content lambda is armed exactly when that content is built inside the adapted
   * baseline: a capturing content is `rememberComposableLambda`'d in the baseline and the adapter arms its interior; a
   * capture-free one is hoisted, body and all, into `ComposableSingletons`, which the adapter never walks. The producer
   * pays the arm inside a keyed content frame on this reading, so it is checked here.
   */
  @Test fun `a lambda inside a capturing content is armed, inside a hoisted content it is not`() {
    val app = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("memo-arm-content"),
      moduleName = "memo-arm-content",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (
        "Screen.kt" to """
          package demo

          import androidx.compose.runtime.Composable
          import androidx.compose.runtime.mutableStateOf
          import androidx.compose.runtime.remember

          fun log(s: String) { }

          @Composable fun Sink(onEvent: () -> Unit) { }
          @Composable fun Box1(content: @Composable () -> Unit) { content() }
          @Composable fun Capturing(p: String) { Box1 { Sink { log(p) } } }
          @Composable fun Hoisted(p: String) {
            Box1 {
              val s = remember { mutableStateOf(0) }
              Sink { log(s.value.toString()) }
            }
          }
        """
        ),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true", "promoteFileLocalRefs=true"),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)
    val armsByClass = app.emittedClassInternalNames().mapNotNull { n -> app.bytesOf(n)?.let { ClassNode().also { c -> ClassReader(it).accept(c, 0) } } }
      .associate { c ->
        c.name to c.methods.sumOf { m ->
          m.instructions.count {
            it is MethodInsnNode && it.name == "changed" && it.desc == "(I)Z" && it.owner == "androidx/compose/runtime/Composer" &&
              (intBefore(it) ?: 0) % 2 != 0
          }
        }
      }.filterValues { it > 0 }
    assertEquals("the capturing content's lambda only: $armsByClass", mapOf("demo/ScreenKt" to 1), armsByClass)
    // Positive control: the hoisted content does memoize its lambda, unarmed: its body writes two caches, `s`'s
    // `remember` and the lambda's (a stable remembered `s` is static to Compose, so the lambda's key list is empty).
    val hoistedCaches = app.emittedClassInternalNames().filter { "ComposableSingletons" in it }
      .mapNotNull { n -> app.bytesOf(n)?.let { ClassNode().also { c -> ClassReader(it).accept(c, 0) } } }
      .sumOf { c ->
        c.methods.sumOf { m ->
          m.instructions.count { it is MethodInsnNode && it.name == "updateRememberedValue" && it.owner == "androidx/compose/runtime/Composer" }
        }
      }
    assertEquals("the hoisted body caches `s` and the lambda", 2, hoistedCaches)
  }

  private val captureMatrix = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.getValue
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember

    fun log(s: Any?) { }
    object Obj
    class Plain(val v: Int)
    @JvmInline value class Px(val v: Float)

    @Composable fun Sink(onEvent: () -> Unit) { }
    @Composable fun <T> Read(v: T): T = v
    // Compared by Compose itself.
    @Composable fun RememberedAny(p: String) { val s = remember { Any() }; Sink { log(s) } }
    @Composable fun KeyedRemember(p: String) { val s = remember(p) { Any() }; Sink { log(s) } }
    @Composable fun Alias(p: String) { val s = p; Sink { log(s) } }
    @Composable fun Built(p: String) { val s = Plain(p.length); Sink { log(s) } }
    @Composable fun FromComposable(p: String) { val s = Read(p); Sink { log(s) } }
    @Composable fun Param(p: String) { Sink { log(p) } }
    // Static to Compose, so it elides the key.
    @Composable fun RememberedState(p: String) { val s = remember { mutableStateOf(0) }; Sink { log(s) } }
    @Composable fun Delegate(p: String) { val s by remember { mutableStateOf(0) }; Sink { log(s) } }
    @Composable fun Const(p: String) { val s = "c"; Sink { log(s) } }
    @Composable fun Object(p: String) { val s = Obj; Sink { log(s) } }
    @Composable fun ConstInt(p: String) { val n = 5; Sink { log(n) } }
    // Mixed, in both first-use orders.
    @Composable fun ParamThenStatic(p: String) { val n = 5; Sink { log(p + n) } }
    @Composable fun StaticThenParam(p: String) { val n = 5; Sink { log("" + n + p) } }
    // A value class Compose compares unboxed (`changed(F)`), static or not.
    @Composable fun ValueClass(p: String) { val d = Px(1f); Sink { log(d) } }
    @Composable fun ValueClassParam(p: String, d: Px) { Sink { log(d) } }
    // A user's own remember of a lambda: its keys are the user's, whatever the lambda captures.
    @Composable fun UserRemember(p: String) { val f = remember { { log(p) } }; Sink(f) }
    @Composable fun UserRememberKeyed(p: String) { val n = 5; val f = remember(p) { { log(p + n) } }; Sink(f) }
  """

  /** Per adapted body, the `changed*` probes of its memo site in order: `arm`, or the kind of value compared. */
  private fun memoKeys(app: RealComposeK2Compiler.Result): Map<String, List<String>> {
    val out = HashMap<String, List<String>>()
    for (n in app.emittedClassInternalNames()) {
      val c = app.bytesOf(n)?.let { ClassNode().also { cn -> ClassReader(it).accept(cn, 0) } } ?: continue
      for (m in c.methods) {
        if (!m.name.endsWith("\$lambda\$0") || m.name.startsWith("hotSwan")) continue
        val calls = m.instructions.filterIsInstance<MethodInsnNode>()
          .filter { it.owner == "androidx/compose/runtime/Composer" && it.name.startsWith("changed") }
        if (calls.isEmpty()) continue
        val frames = Analyzer(SourceInterpreter()).analyze(c.name, m)
        // A value-class parameter mangles the name (`ValueClassParam_L_vCsgs$lambda$0`).
        out[m.name.takeWhile { it.isLetter() }] = calls.map { call ->
          val frame = frames[m.instructions.indexOf(call)]!!
          val producer = frame.getStack(frame.stackSize - 1).insns.singleOrNull()
          when {
            call.desc == "(I)Z" && (producer is LdcInsnNode || producer is IntInsnNode) -> "arm"
            call.desc == "(I)Z" -> "int"
            call.desc == "(F)Z" -> "float"
            call.name == "changedInstance" -> "instance"
            else -> "ref"
          }
        }
      }
    }
    return out
  }

  private fun compileMatrix(folder: String, options: List<String>) = RealComposeK2Compiler.compile(
    workDir = tmp.newFolder(folder),
    moduleName = folder,
    sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to captureMatrix),
    hotswanPluginOptions = listOf("reloadAdapterBlanket=true", "promoteFileLocalRefs=true") + options,
    jvmTarget = "11",
  ).also { assertTrue("compile must succeed: ${it.messages}", it.exitOk) }

  /**
   * Every memoized lambda is keyed by each of its captures, once, in first-use order. The op-stream producer pays
   * exactly that, so the compiled run must be exactly that, whatever Compose proved static.
   */
  @Test fun `every memoized lambda is keyed by each capture once, in first-use order`() {
    val app = compileMatrix("memo-every-capture", emptyList())
    val keys = memoKeys(app)
    val expected = mapOf(
      "RememberedAny" to listOf("arm", "instance"),
      "KeyedRemember" to listOf("ref", "arm", "instance"), // the `remember(p)` key comes first, outside the site
      "Alias" to listOf("arm", "ref"),
      "Built" to listOf("arm", "ref"),
      "FromComposable" to listOf("arm", "ref"),
      "Param" to listOf("arm", "ref"),
      "RememberedState" to listOf("arm", "ref"),
      "Delegate" to listOf("arm", "ref"),
      "Const" to listOf("arm", "ref"),
      "Object" to listOf("arm", "ref"),
      "ConstInt" to listOf("arm", "int"),
      "ParamThenStatic" to listOf("arm", "ref", "int"),
      "StaticThenParam" to listOf("arm", "int", "ref"),
      "ValueClass" to listOf("arm", "float"),
      "ValueClassParam" to listOf("arm", "float"),
      "UserRemember" to listOf("arm"),
      "UserRememberKeyed" to listOf("arm", "ref"),
    )
    assertEquals(expected, keys.filterKeys { it in expected })
  }

  /**
   * A `by remember` delegate declared inside a memoized lambda's own tree (in an `item {}` of a lazy list's content)
   * is that lambda's own local, not one of its captures. Counted as one, it would put a `changed(r$delegate)` key on
   * the content lambda's memo site, a read of the delegate before its declaration, and both backends would refuse the
   * module: the JVM with "No mapping for symbol", Kotlin/Native (the iOS framework link) with "A use of uninitialized
   * variable". The event lambda inside the same `item {}` does capture it and stays keyed on it.
   */
  @Test fun `a delegate declared inside a memoized lambda is not one of its captures`() {
    val app = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("memo-own-delegate"),
      moduleName = "memo-own-delegate",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (
        "Screen.kt" to """
          package demo

          import androidx.compose.runtime.Composable
          import androidx.compose.runtime.getValue
          import androidx.compose.runtime.mutableStateOf
          import androidx.compose.runtime.remember
          import androidx.compose.runtime.setValue

          class ListScope { fun item(content: @Composable () -> Unit) { } }
          @Composable fun List1(content: ListScope.() -> Unit) { }
          @Composable fun Box1(content: @Composable () -> Unit) { content() }
          @Composable fun Sink(onEvent: () -> Unit) { }

          @Composable fun Detail(p: String) {
            List1 {
              item {
                Box1 {
                  var r by remember { mutableStateOf<String?>(null) }
                  Sink { r = p }
                }
              }
            }
          }
        """
        ),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true", "promoteFileLocalRefs=true"),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${app.errors}", app.exitOk)
    // The content lambda's memo site, in the adapted baseline: the arm and `p`, nothing declared inside the lambda.
    assertEquals(listOf("arm", "ref"), memoKeys(app)["Detail"])
    // Positive control: the event lambda's site compares the delegate, in the method that declares it.
    val delegateKeyed = app.emittedClassInternalNames().mapNotNull { n -> app.bytesOf(n)?.let { ClassNode().also { c -> ClassReader(it).accept(c, 0) } } }
      .flatMap { c -> c.methods.map { c to it } }
      .filter { (c, m) ->
        val frames = Analyzer(SourceInterpreter()).analyze(c.name, m)
        m.instructions.filterIsInstance<MethodInsnNode>()
          .filter { it.owner == "androidx/compose/runtime/Composer" && it.name.startsWith("changed") }
          .any { call ->
            val frame = frames[m.instructions.indexOf(call)]!!
            val load = frame.getStack(frame.stackSize - 1).insns.singleOrNull() as? VarInsnNode
            m.localVariables.orEmpty().any { lv -> lv.index == load?.`var` && lv.name == "r${'$'}delegate" }
          }
      }
      .map { (c, m) -> "${c.name}.${m.name}" }
    assertTrue("the event lambda keeps its key on the delegate: $delegateKeyed", delegateKeyed.isNotEmpty())
  }

  /** The A/B's off arm: Compose's own key lists, the static captures elided. */
  @Test fun `with the switch off Compose's elisions stand`() {
    val keys = memoKeys(compileMatrix("memo-every-capture-off", listOf("memoEveryCapture=false")))
    assertEquals(listOf("arm"), keys["RememberedState"])
    assertEquals(listOf("arm"), keys["Const"])
    assertEquals(listOf("arm", "ref"), keys["ParamThenStatic"])
    assertEquals(listOf("arm", "ref"), keys["Param"])
  }

  /**
   * The producer refuses a paying lambda that captures a non-null value class, on the reading that Compose compares
   * such a capture by its unboxed value (`unboxValueIfInline`), so the compiled slot holds a `Float` where the value
   * stack holds the box. Checked here: the adapted body's memo predicate for a `Px` parameter is `changed(F)Z`, and
   * for a nullable one it is an object compare.
   */
  @Test fun `a value-class capture is compared by its unboxed value, a nullable one by its box`() {
    val app = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("memo-value-class"),
      moduleName = "memo-value-class",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (
        "Screen.kt" to """
          package demo

          import androidx.compose.runtime.Composable

          @JvmInline value class Px(val v: Float)
          @JvmInline value class Tint(val packed: ULong)
          fun logPx(d: Px?) { }
          fun logAny(a: Any?) { }

          @Composable fun Sink(onEvent: () -> Unit) { }
          @Composable fun Boxed(p: String, size: Px?) { Sink { logPx(size) } }
          @Composable fun Unboxed(p: String, size: Px) { Sink { logPx(size) } }
          @Composable fun Tinted(p: String, tint: Tint) { Sink { logAny(tint) } }
        """
        ),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true", "promoteFileLocalRefs=true"),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)
    val methods = app.emittedClassInternalNames().mapNotNull { n -> app.bytesOf(n)?.let { ClassNode().also { c -> ClassReader(it).accept(c, 0) } } }
      .flatMap { it.methods }

    // The adapted baseline is the method holding the arm; its other `changed` calls are the memo predicate's.
    fun predicateCalls(name: String): List<String> = methods
      .filter { m -> m.name.startsWith(name) || m.name.contains("$name$") }
      .filter { m -> m.instructions.any { it is MethodInsnNode && it.name == "changed" && it.desc == "(I)Z" } }
      .flatMap { m ->
        m.instructions.filterIsInstance<MethodInsnNode>()
          .filter { it.owner == "androidx/compose/runtime/Composer" && it.name.startsWith("changed") && it.desc != "(I)Z" }
          .map { it.name + it.desc }
      }
    val unboxed = predicateCalls("Unboxed")
    val boxed = predicateCalls("Boxed")
    assertTrue("the non-null capture is compared as a Float: $unboxed", unboxed.isNotEmpty() && unboxed.all { it == "changed(F)Z" })
    assertTrue("the nullable one as an object: $boxed", boxed.isNotEmpty() && boxed.none { it == "changed(F)Z" })
    // Unboxing recurses: a value class over `ULong` (Color's shape) is compared as the `Long` under the `ULong`.
    val tinted = predicateCalls("Tinted")
    assertTrue("the ULong-backed capture is compared as a Long: $tinted", tinted.isNotEmpty() && tinted.all { it == "changed(J)Z" })
  }
}
