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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Which sites pay Compose's lambda-memoization slots, and in what order. The expectations are the adapted lowering
 * as measured on a simulator: a capturing plain lambda at a non-inline callee pays the arm and a slot per capture in
 * first-use order before it is built, then the cache, which the stream fills with the lambda it just built
 * (`[48, 1, 0]` right after the push); a capture-free one pays nothing; a capturing content lambda at a non-inline
 * callee pays one `ComposableLambdaImpl` and no arm. Which frames pay is the producer's own rule
 * (`BodyScope.memoSlots`): the body, its branches and an inline callee's content share the compiled body's groups;
 * a non-inline callee's content does not. Real Compose plugin, through the real `memoSlots`/`memoReinitArm` options.
 */
class OpStreamProducerMemoSlotGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val screen = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.DontMemoize
    import androidx.compose.runtime.derivedStateOf
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember

    fun log(s: String) { }

    @Composable fun Leaf(text: String) { }
    @Composable fun Sink(onEvent: () -> Unit) { Leaf("s") }
    @Composable fun Sink2(onA: () -> Unit, onB: () -> Unit) { Leaf("s2") }
    @Composable fun Box1(content: @Composable () -> Unit) { content() }
    @Composable fun ContentFirst(content: @Composable () -> Unit, onEvent: () -> Unit) { content() }
    @Composable inline fun InlineBox(content: @Composable () -> Unit) { content() }

    @Composable fun LocalThenParam(p: String) {
      val local = remember { mutableStateOf("a") }
      Sink { log(local.value + p) }
    }
    @Composable fun ParamThenLocal(p: String) {
      val local = remember { mutableStateOf("a") }
      Sink { log(p + local.value) }
    }
    @Composable fun CaptureFree(p: String) { Leaf(p); Sink { log("x") } }
    @Composable fun NotMemoized(p: String) { Leaf(p); Sink(@DontMemoize { log(p) }) }
    @Composable fun TwoLambdas(p: String) {
      val n = remember { mutableStateOf(1) }
      Sink2(onA = { log(p) }, onB = { log("" + n.value) })
    }
    @Composable fun ContentCaptures(p: String) { Box1 { Sink { log(p) } } }
    @Composable fun ContentFree(p: String) { Leaf(p); Box1 { Leaf("x") } }
    @Composable fun ContentBeforeValue(p: String) { ContentFirst(content = { Leaf(p) }, onEvent = { log(p) }) }
    @Composable fun InlineContent(p: String) { InlineBox { Sink { log(p) } } }
    @Composable fun Branch(p: String, on: Boolean) { if (on) { Sink { log(p) } } }
    @Composable fun RememberCalculation(p: String) {
      val big = remember { derivedStateOf { p.length > 3 } }
      Leaf("" + big.value)
    }
    @Composable fun RememberLambda(p: String) {
      val f = remember { { log("r") } }
      Sink(f)
    }
    @JvmInline value class Px(val v: Float)
    @JvmInline value class Tint(val packed: ULong)
    @JvmInline value class Name(val s: String)
    fun logPx(d: Px?) { }
    fun logAny(a: Any?) { }
    @Composable fun PxCapture(p: String, size: Px) { Sink { logPx(size) } }
    @Composable fun NullablePxCapture(p: String, size: Px?) { Sink { logPx(size) } }
    @Composable fun TintCapture(p: String, tint: Tint) { Sink { logAny(tint) } }
    @Composable fun NameCapture(p: String, name: Name) { Sink { logAny(name) } }
  """

  /** The last compile's producer exclusions, for the cases whose outcome is a refusal. */
  private var exclusions: String = ""

  private fun compiled(folder: String, options: List<String>): ComposeSlotShapeOracle.Manifest {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder(folder),
      moduleName = "pre-memo-slots-$folder",
      sources = mapOf("Screen.kt" to screen),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true") + options,
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    exclusions = r.producerExclusions.readText()
    return ComposeSlotShapeOracle.parseManifest(r.opStreamManifest)
  }

  private fun ComposeSlotShapeOracle.Manifest.stream(
    name: String,
    params: String = "kotlin.String",
  ): ComposeSlotShapeOracle.OpStreamJson =
    streams["demo.$name($params)".hashCode()] ?: throw AssertionError("demo.$name has no stream")

  /** Every op-48 run of [s] and of every stream nested in it, depth first. */
  private fun allRuns(s: ComposeSlotShapeOracle.OpStreamJson): List<List<Int>> =
    memoRuns(s.ops) + s.nestedStreams.flatMap { allRuns(it) }

  /** Each opcode of [ops] with its start, walked by the producer's own widths. */
  private fun opsOf(ops: IntArray): List<Pair<Int, Int>> {
    val out = ArrayList<Pair<Int, Int>>()
    var i = 0
    while (i < ops.size) {
      out += ops[i] to i
      i += OpStreamProducer.opWidth(ops, i) ?: throw AssertionError("op ${ops[i]} at $i has no width")
    }
    return out
  }

  /** The descriptors of every op-48 in [ops], in order. */
  private fun memoRuns(ops: IntArray): List<List<Int>> =
    opsOf(ops).filter { it.first == 48 }.map { (_, at) -> ops.copyOfRange(at + 2, at + 2 + ops[at + 1]).toList() }

  /**
   * The descriptors of the op-48 right before (or, [after], right after) the last lambda op of [ops] (a body's
   * `remember` factory comes first), or null when that lambda op pays nothing there.
   */
  private fun memoAround(ops: IntArray, after: Boolean = false): List<Int>? {
    val all = opsOf(ops)
    val k = all.indexOfLast { it.first in LAMBDA_OPS }
    assertTrue("a lambda op is in ${ops.toList()}", k >= 0)
    return all.getOrNull(if (after) k + 1 else k - 1)?.takeIf { it.first == 48 }
      ?.let { (_, at) -> ops.copyOfRange(at + 2, at + 2 + ops[at + 1]).toList() }
  }

  @Test
  fun `a capturing lambda pays the arm, its captures in first-use order, then the cache`() {
    val m = compiled("armed", listOf("memoSlots=true", "memoReinitArm=true"))
    // The pushes are the local then the param, so the local is the deeper of the two.
    assertEquals(listOf(ARM, 1, 0), memoAround(m.stream("LocalThenParam").ops))
    assertEquals(listOf(ARM, 1, 0), memoAround(m.stream("ParamThenLocal").ops))
    assertEquals("the cache holds the lambda just built", listOf(0), memoAround(m.stream("LocalThenParam").ops, after = true))
    val lt = m.stream("LocalThenParam").ops.toList()
    val pl = m.stream("ParamThenLocal").ops.toList()

    // The two pushes right before the op-48, whatever slot the local took.
    fun pushesBefore48(ops: List<Int>) = ops.indexOf(48).let { listOf(ops[it - 4], ops[it - 2]) }
    assertEquals("LocalThenParam pushes the local, then the param: $lt", listOf(16, 8), pushesBefore48(lt))
    assertEquals("ParamThenLocal pushes the param, then the local: $pl", listOf(8, 16), pushesBefore48(pl))
    assertEquals("a capture-free lambda pays nothing", emptyList<List<Int>>(), memoRuns(m.stream("CaptureFree").ops))
    assertEquals("nor does a @DontMemoize one, which Compose leaves alone", emptyList<List<Int>>(), memoRuns(m.stream("NotMemoized").ops))
    assertEquals(
      "two lambda arguments pay their runs each, in argument order",
      listOf(listOf(ARM, 0), listOf(0), listOf(ARM, 0), listOf(0)),
      memoRuns(m.stream("TwoLambdas").ops),
    )
    assertEquals(
      "a remember calculation is inlined, and a lambda inside it is not in a composable frame",
      emptyList<List<Int>>(),
      allRuns(m.stream("RememberCalculation")),
    )
  }

  @Test
  fun `a remembered lambda pays the arm, a value-class capture pays its unboxed primitive, else it is refused`() {
    val m = compiled("remember-and-boxes", listOf("memoSlots=true", "memoReinitArm=true"))
    val ops = m.stream("RememberLambda").ops.toList()
    val at = ops.indexOf(34)
    assertTrue("RememberLambda binds its remember through op-34: $ops", at >= 3)
    assertEquals("the arm right before op-34, ahead of its cache slot: $ops", listOf(48, 1, ARM), ops.subList(at - 3, at))
    assertEquals(
      "a non-null value class is compared as its underlying Float: the slot is a Float zero",
      listOf(listOf(ARM, UNBOXED_FLOAT), listOf(0)),
      allRuns(m.stream("PxCapture", "kotlin.String,demo.Px")),
    )
    assertEquals(
      "through ULong to Long, as Compose unboxes Color",
      listOf(listOf(ARM, UNBOXED_LONG), listOf(0)),
      allRuns(m.stream("TintCapture", "kotlin.String,demo.Tint")),
    )
    assertEquals(
      "an unboxed String's slot type is not a zero the interpreter can mint for every value class: refused",
      null,
      m.streams["demo.NameCapture(kotlin.String,demo.Name)".hashCode()],
    )
    val record = Regex("\\{[^{}]*\"fqName\": \"demo.NameCapture\"[^{}]*").find(exclusions)?.value
    assertTrue("the refusal is named, not a producer crash: $record", record != null && "not a primitive" in record)
    assertEquals(
      "a nullable one is compared as its box, which the stack holds",
      listOf(listOf(ARM, 0), listOf(0)),
      allRuns(m.stream("NullablePxCapture", "kotlin.String,demo.Px")),
    )
    val unarmed = compiled("remember-unarmed", listOf("memoSlots=true", "memoReinitArm=false"))
    assertTrue("no arm without the adapter's", 48 !in unarmed.stream("RememberLambda").ops.toList())
  }

  @Test
  fun `a content lambda pays ComposableLambdaImpl at its own argument place, and only a shared frame pays inside`() {
    val m = compiled("content", listOf("memoSlots=true", "memoReinitArm=true"))
    val captures = m.stream("ContentCaptures")
    assertEquals(listOf(listOf(COMPOSABLE)), memoRuns(captures.ops))
    assertEquals(
      "a non-inline callee's content does not share the compiled body's groups: nothing inside pays",
      emptyList<List<Int>>(),
      captures.nestedStreams.flatMap { allRuns(it) },
    )
    assertEquals("a capture-free content is a singleton", emptyList<List<Int>>(), memoRuns(m.stream("ContentFree").ops))
    assertEquals(
      "a content declared before a value argument is memoized before it",
      listOf(listOf(COMPOSABLE), listOf(ARM, 0), listOf(0)),
      memoRuns(m.stream("ContentBeforeValue").ops),
    )
    val inline = m.stream("InlineContent")
    assertEquals("an inlined content is not memoized", emptyList<List<Int>>(), memoRuns(inline.ops))
    assertEquals(
      "an inline callee's content is the body's frame: its lambda pays",
      listOf(listOf(ARM, 0), listOf(0)),
      inline.nestedStreams.flatMap { allRuns(it) },
    )
    assertEquals(
      "a branch is the body's frame: its lambda pays",
      listOf(listOf(ARM, 0), listOf(0)),
      allRuns(m.stream("Branch", "kotlin.String,kotlin.Boolean")),
    )
  }

  @Test
  fun `without the arm the runs carry no arm, and without the model nothing is paid`() {
    val unarmed = compiled("unarmed", listOf("memoSlots=true", "memoReinitArm=false"))
    assertEquals(listOf(1, 0), memoAround(unarmed.stream("LocalThenParam").ops))
    assertEquals(listOf(0), memoAround(unarmed.stream("LocalThenParam").ops, after = true))
    val off = compiled("off", emptyList())
    for (name in listOf("LocalThenParam", "TwoLambdas", "ContentCaptures", "ContentBeforeValue", "InlineContent")) {
      assertEquals("$name pays nothing without the model", emptyList<List<Int>>(), allRuns(off.stream(name)))
    }
    assertEquals(emptyList<List<Int>>(), allRuns(off.stream("Branch", "kotlin.String,kotlin.Boolean")))
  }

  private companion object {
    const val ARM = -3
    const val COMPOSABLE = -2
    const val UNBOXED_LONG = -5
    const val UNBOXED_FLOAT = -6
    val LAMBDA_OPS = setOf(19, 42, 46, 47)
  }
}
