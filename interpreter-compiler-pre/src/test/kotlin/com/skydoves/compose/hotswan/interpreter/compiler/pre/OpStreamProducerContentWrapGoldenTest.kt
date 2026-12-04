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

import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Every content a callee does not inline is built as a `ComposableLambdaImpl`. Real Compose plugin, the real
 * `wrapContent` option. A compiled caller hands such a callee a lambda whose invoke opens a group of its own; a bare
 * interpreted one would run in the callee's group, among the callee's own slots. The expectations are formulas
 * independent of the stream: a content the compiled body does not share is keyed `"HotSwanContent|<callee>|<slot>"`, one
 * it shares (anchored, under group keys) `"HotSwanContent|<callee>|<occurrence>|<slot>"`, its `tracked` is whether it
 * reads an outer value, and a content an inline callee takes (its param not `noinline`) stays bare.
 */
class OpStreamProducerContentWrapGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val annotationStub = """
    package com.skydoves.compose.hotswan.reload

    annotation class HotSwanGroupKeys(val anchors: IntArray)
  """.trimIndent()

  private val screen = """
    package demo

    import androidx.compose.runtime.Composable

    fun log(s: String) { }
    @Composable fun Sink(onEvent: () -> Unit) { }
    @Composable fun Leaf(text: String) { }
    @Composable fun Box1(content: @Composable () -> Unit) { content() }
    @Composable inline fun InlineBox(content: @Composable () -> Unit) { content() }
    @Composable inline fun NoinlineBox(noinline content: @Composable () -> Unit) { Box1(content) }
    class Scope2
    @Composable fun Row2(content: @Composable Scope2.() -> Unit) { Scope2().content() }
    @Composable fun Anim2(content: @Composable Scope2.(String) -> Unit) { Scope2().content("i") }
    @Composable fun Two(a: @Composable () -> Unit, b: @Composable Scope2.() -> Unit) { a(); Scope2().b() }

    @Composable fun Content(p: String) {
      Box1 { Leaf(p) }
      Box1 { Leaf("free") }
      InlineBox { Leaf(p) }
      NoinlineBox { Leaf(p) }
      Row2 { Leaf(p) }
      Anim2 { s -> Leaf(s) }
      Two({ Leaf(p) }, { Leaf("b") })
    }

    @Suppress("NOTHING_TO_INLINE")
    @Composable private inline fun Helper(p: String) {
      InlineBox { Leaf(p) }
      Box1 { Leaf(p) }
    }
    @Composable fun Expands(p: String) { Helper(p) }

    @Composable fun LoopLast(p: String, items: List<String>) {
      Box1 {
        Leaf(p)
        for (s in items) Leaf(s)
      }
    }

    @Composable fun ScopedPays(p: String) { Row2 { Sink { log(p) } } }

    @Composable fun ExpandsFirst(p: String) {
      Helper(p)
      Box1 { Leaf(p) }
    }
  """.trimIndent()

  private class Compiled(val manifest: ComposeSlotShapeOracle.Manifest, val anchors: Map<String, List<List<Int>>>)

  private fun compiled(folder: String, options: List<String>, source: String = screen): Compiled {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder(folder),
      moduleName = "pre-wrap-$folder",
      sources = mapOf("Screen.kt" to source, "GroupKeys.kt" to annotationStub),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true") + options,
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val anchors = HashMap<String, List<List<Int>>>()
    r.classesDir.walkTopDown().filter { it.isFile && it.name == "ScreenKt.class" }.forEach { f ->
      val c = ClassNode().also { ClassReader(f.readBytes()).accept(it, 0) }
      for (m in c.methods) {
        val a = m.visibleAnnotations.orEmpty().firstOrNull { "HotSwanGroupKeys" in it.desc } ?: continue

        @Suppress("UNCHECKED_CAST")
        anchors[m.name] = (a.values[a.values.indexOf("anchors") + 1] as List<Int>).chunked(OpStreamProducer.GROUP_ANCHOR_WIDTH)
      }
    }
    return Compiled(ComposeSlotShapeOracle.parseManifest(r.opStreamManifest), anchors)
  }

  private fun Compiled.stream(name: String, params: String): ComposeSlotShapeOracle.OpStreamJson =
    manifest.streams["demo.$name($params)".hashCode()] ?: throw AssertionError("demo.$name has no stream")

  /** [ops] walked by width, so an operand that happens to equal an opcode is never read as one. */
  private fun walked(ops: IntArray): List<List<Int>> {
    val out = ArrayList<List<Int>>()
    var i = 0
    while (i < ops.size) {
      val w = OpStreamProducer.opWidth(ops, i) ?: throw AssertionError("op ${ops[i]} at $i has no width")
      out += ops.slice(i until i + w)
      i += w
    }
    return out
  }

  private val contentOps = setOf(6, 18, 37, 38, 39, 40)

  /** Per content op of [ops], in order: `[op, callee id]` and the `[key, tracked]` of each op-54 right before it. */
  private fun contentCalls(ops: IntArray): List<Pair<List<Int>, List<List<Int>>>> {
    val w = walked(ops)
    return w.indices.filter { w[it][0] in contentOps }.map { at ->
      var k = at
      while (k > 0 && w[k - 1][0] == 54) k--
      listOf(w[at][0], w[at][1]) to w.subList(k, at).map { listOf(it[1], it[2]) }
    }
  }

  private fun funKey(sig: String) = "demo.$sig".hashCode()

  /** An unanchored content's key: its callee and slot, nothing else. */
  private fun key(callee: Int, slot: Int = 0) = "HotSwanContent|$callee|$slot".hashCode()

  private val box1 = funKey("Box1(kotlin.Function2)")
  private val inlineBox = funKey("InlineBox(kotlin.Function2)")
  private val noinlineBox = funKey("NoinlineBox(kotlin.Function2)")
  private val row2 = funKey("Row2(kotlin.Function3)")
  private val anim2 = funKey("Anim2(kotlin.Function4)")
  private val two = funKey("Two(kotlin.Function2,kotlin.Function3)")

  private val wrap = listOf("wrapContent=true")
  private val keyed = listOf("memoSlots=true", "memoReinitArm=true", "groupKeys=true")

  @Test
  fun `every content a callee does not inline is wrapped, keyed by its callee and slot and tracked when it captures`() {
    val m = compiled("wrap", wrap)
    assertEquals(
      listOf(
        // Two calls of one callee share a key: each content's group opens inside its own call's group.
        listOf(6, box1) to listOf(listOf(key(box1), 1)),
        listOf(6, box1) to listOf(listOf(key(box1), 0)),
        // An inline callee splices its content into the caller: no lambda, compiled or interpreted.
        listOf(6, inlineBox) to emptyList(),
        // A `noinline` one is a real lambda, which Compose memoizes like any other.
        listOf(6, noinlineBox) to listOf(listOf(key(noinlineBox), 1)),
        listOf(18, row2) to listOf(listOf(key(row2), 1)),
        // Its binder is its own parameter, not a capture.
        listOf(40, anim2) to listOf(listOf(key(anim2), 0)),
        listOf(37, two) to listOf(listOf(key(two, 0), 1), listOf(key(two, 1), 0)),
      ),
      contentCalls(m.stream("Content", "kotlin.String").ops),
    )
    assertEquals("wrapping alone anchors nothing: no key is the compiled body's", emptyMap<String, Any>(), m.anchors)
  }

  @Test
  fun `the kill switch leaves every content bare`() {
    val m = compiled("bare", emptyList())
    assertTrue(contentCalls(m.stream("Content", "kotlin.String").ops).all { it.second.isEmpty() })
  }

  @Test
  fun `an inline callee's content stays bare inside an op-20 expansion, where no memo model names it`() {
    // Without the memo model the conversion collects no inline lambdas at all, and an op-20 expansion converts a body
    // the collection never walked, so only the call itself can say its callee inlines the content.
    val m = compiled("expanded", wrap)
    val outer = m.stream("Expands", "kotlin.String")
    assertTrue("the fixture reaches op-20: ${outer.ops.toList()}", walked(outer.ops).any { it[0] == 20 })
    val expanded = outer.nestedStreams.single { s -> walked(s.ops).any { it[0] in contentOps } }
    assertEquals(
      listOf(listOf(6, inlineBox) to emptyList(), listOf(6, box1) to listOf(listOf(key(box1), 1))),
      contentCalls(expanded.ops),
    )
  }

  @Test
  fun `wrapping moves no anchor and anchors nothing more`() {
    val keyedOnly = compiled("keyed", keyed)
    val both = compiled("keyed-wrap", keyed + wrap)
    assertTrue("the positive control: the keyed build anchors contents", keyedOnly.anchors["Content"].orEmpty().isNotEmpty())
    assertEquals(keyedOnly.anchors, both.anchors)
    // Every content an inline callee does not take is wrapped, anchored or not.
    val calls = contentCalls(both.stream("Content", "kotlin.String").ops)
    assertEquals(listOf(1, 1, 0, 1, 1, 1, 2), calls.map { it.second.size })
  }

  @Test
  fun `an unanchored key does not move when another content of its callee comes or goes`() {
    // An occurrence in the key would re-key, and so reset, every later content of a callee whenever an earlier one
    // anywhere in the body was added or removed, where the bare content it replaced kept its state.
    fun lastKey(source: String): List<Int> {
      val m = compiled("stable-${source.hashCode().toUInt()}", wrap, source)
      return contentCalls(m.stream("Stable", "kotlin.String,kotlin.Boolean").ops).last().second.single()
    }
    val header = """
      package demo

      import androidx.compose.runtime.Composable

      @Composable fun Leaf(text: String) { }
      @Composable fun Box1(content: @Composable () -> Unit) { content() }
    """.trimIndent()
    val v1 = header + "\n@Composable fun Stable(p: String, f: Boolean) { if (f) { Box1 { Leaf(p) } }; Box1 { Leaf(\"k\") } }\n"
    val v2 = header + "\n@Composable fun Stable(p: String, f: Boolean) { Box1 { Leaf(\"k\") } }\n"
    val before = lastKey(v1)
    assertEquals(listOf(key(box1), 0), before)
    assertEquals(before, lastKey(v2))
  }

  @Test
  fun `an op-20 expansion before an anchored content moves no anchor`() {
    // The expansion's contents must not take occurrences of their callee, or they would shift the anchored key after
    // them away from the one the compiled body was given without the wrap.
    val keyedOnly = compiled("expands-keyed", keyed)
    val both = compiled("expands-keyed-wrap", keyed + wrap)
    assertTrue(
      "the positive control: the anchored content after the expansion",
      keyedOnly.anchors["ExpandsFirst"].orEmpty().size == 1,
    )
    assertEquals(keyedOnly.anchors["ExpandsFirst"], both.anchors["ExpandsFirst"])
  }

  @Test
  fun `a loop last in a wrapped content opens no group, as in the compiled lambda body`() {
    fun loopKey(m: Compiled): Int {
      val content = m.stream("LoopLast", "kotlin.String,kotlin.collections.List").nestedStreams.single().ops
      return walked(content).single { it[0] == 30 }[1]
    }
    assertEquals(OpStreamProducer.LOOP_GROUP_NONE, loopKey(compiled("loop-wrap", wrap)))
    // Bare, it runs in the callee's group, where the callee's own groups may follow (measured): the group is kept.
    assertTrue(loopKey(compiled("loop-bare", emptyList())) != OpStreamProducer.LOOP_GROUP_NONE)
  }

  @Test
  fun `a wrapped content the compiled body does not share pays no memoization slots`() {
    // Its group is re-created on the first switch, so no compiled interior has to be matched; paying would only add the
    // value-class refusals the memo model has.
    fun pays(m: Compiled) = walked(m.stream("ScopedPays", "kotlin.String").nestedStreams.single().ops).any { it[0] == 48 }
    val m = compiled("scoped-pays", keyed + wrap)
    assertTrue(
      "the scoped content is wrapped",
      contentCalls(m.stream("ScopedPays", "kotlin.String").ops).single().second.isNotEmpty(),
    )
    assertTrue("not anchored, so it pays nothing", !pays(m))
  }
}
