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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * An inline callee's content is bracketed by a group keyed by its own-slot layout, on both bodies.
 * Real Compose plugin, the real `inlineWrap` option. Compose opens no group around an inline content without an early
 * return, so its slots would sit in whatever group the inline callee ran it in, and an edit that moved them would be
 * read one off. The expectations are formulas independent of the stream: the wrapper's key is
 * `"HotSwanInline|<callee>|<slot>"` mixed with the content's layout (no occurrence: a wrapper is the only child of the
 * group its callee runs the content in), and its anchor (kind 5) names the content lambda's own offsets, which the post
 * pass wraps in the same group; a key the model cannot promise goes to the compiled body unshared.
 */
class OpStreamProducerInlineWrapGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val annotationStub = """
    package com.skydoves.compose.hotswan.reload

    annotation class HotSwanGroupKeys(val anchors: IntArray)
  """.trimIndent()

  private val screen = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember

    @Composable fun Leaf(text: String) { }
    @Composable fun Box1(content: @Composable () -> Unit) { content() }
    @Composable inline fun InlineBox(content: @Composable () -> Unit) { content() }
    class Scope2
    @Composable inline fun ScopedInline(content: @Composable Scope2.() -> Unit) { Scope2().content() }
    @Composable inline fun NoinlineBox(noinline content: @Composable () -> Unit) { Box1(content) }
    @Composable inline fun CrossBox(crossinline content: @Composable () -> Unit) { content() }
    @Composable inline fun TwoInline(a: @Composable () -> Unit, b: @Composable () -> Unit) { a(); b() }
    @Composable fun label(): String = "l"

    @Composable fun Wraps(p: String) {
      InlineBox { Leaf(p) }
      ScopedInline { Leaf("s") }
      Box1 { Leaf(p) }
      NoinlineBox { Leaf(p) }
      InlineBox { Leaf("second") }
    }
    @Composable fun EarlyReturn(p: String, on: Boolean) {
      InlineBox {
        Leaf(p)
        if (on) return@InlineBox
        Leaf("tail")
      }
    }
    @Composable fun Base(p: String) { InlineBox { Leaf(p) } }
    @Composable fun ValueEdit(p: String) { InlineBox { Leaf("x") } }
    @Composable fun AddsRemember(p: String) { InlineBox { val s = remember { mutableStateOf(0) }; Leaf(p) } }

    @Suppress("NOTHING_TO_INLINE")
    @Composable private inline fun Helper(p: String) { InlineBox { Leaf(p) } }
    @Composable fun Expands(p: String) { Helper(p) }

    @Composable fun Cross(p: String) { CrossBox { Leaf(p) } }
    @Composable fun Two(p: String) { TwoInline({ Leaf(p) }, { Leaf("b") }) }
    @Composable fun Before(p: String) {
      Box1 { Leaf("a") }
      InlineBox { val s = remember { mutableStateOf(0) }; Leaf(p) }
    }
    @Composable fun After(p: String) {
      Box1 { InlineBox { Leaf("n") }; Leaf("a") }
      InlineBox { val s = remember { mutableStateOf(0) }; Leaf(p) }
    }
    @Composable fun Inexact(p: String, f: Boolean) { InlineBox { val t = if (f) label() else "x"; Leaf(t) } }
    @Composable fun Arm(p: String, on: Boolean) { if (on) { val s = remember { mutableStateOf(0) }; Leaf(p) } }

    fun keyLog(s: String) { }
    class Holder(var x: Int)
    @Composable fun Sink(onEvent: () -> Unit) { }
    // A capturing lambda at the root (a group both bodies share by construction), inside a wrapped inline
    // content (re-created on the first switch without strong skipping), and inside an arm (keyed by the interpreted
    // body alone once group keys are off).
    @Composable fun RootMemo(p: String, h: Holder) { Sink { keyLog(p + h) }; Leaf(p) }
    @Composable fun WrappedMemo(p: String, h: Holder) { InlineBox { Sink { keyLog(p + h) }; Leaf(p) } }
    @Composable fun ArmMemo(p: String, h: Holder, on: Boolean) { if (on) { Sink { keyLog(p + h) }; Leaf(p) } }
    // A composable content's cache at the root: Compose writes it whatever its captures' stability.
    @Composable fun ContentCache(p: String) { Box1 { Leaf(p) } }
  """.trimIndent()

  private class Compiled(
    val manifest: ComposeSlotShapeOracle.Manifest,
    val anchors: Map<String, List<List<Int>>>,
    val messages: List<String>,
  )

  private fun compiled(folder: String, options: List<String>, composeOptions: List<String> = emptyList()): Compiled {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder(folder),
      moduleName = "pre-inline-wrap-$folder",
      sources = mapOf("Screen.kt" to screen, "GroupKeys.kt" to annotationStub),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true") + options,
      composePluginOptions = composeOptions,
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
    return Compiled(ComposeSlotShapeOracle.parseManifest(r.opStreamManifest), anchors, r.messages)
  }

  /** Every stream's ops, nested streams included, by funKey: what the interpreted body runs. */
  private fun Compiled.canon(): Map<Int, String> = manifest.streams.mapValues { it.value.canon() }

  private fun ComposeSlotShapeOracle.OpStreamJson.canon(): String =
    ops.joinToString(",") + nestedStreams.joinToString("") { "[" + it.canon() + "]" }

  private fun Compiled.stream(name: String, params: String): ComposeSlotShapeOracle.OpStreamJson =
    manifest.streams["demo.$name($params)".hashCode()] ?: throw AssertionError("demo.$name has no stream")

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

  /** Per content stream of [s], in order (op-37 by slot): its callee id and the wrapper key it opens with, or null. */
  private fun wrappers(s: ComposeSlotShapeOracle.OpStreamJson): List<Pair<Int, Int?>> =
    walked(s.ops).flatMap { op ->
      when (op[0]) {
        6, 18, 38, 39, 40 -> listOf(op[1] to op[2])
        37 -> (0 until op[2]).map { k -> op[1] to op[4 + 2 * k] }.filter { it.second >= 0 }
        else -> emptyList()
      }
    }.map { (callee, constIndex) ->
      val content = s.nestedAt(constIndex)
      val first = walked(content.ops).firstOrNull()
      val last = walked(content.ops).lastOrNull()
      val key = if (first?.get(0) == 27) first[1] else null
      if (key != null) assertEquals("a wrapper closes at its content's end: ${content.ops.toList()}", listOf(28), last)
      callee to key
    }

  private fun ComposeSlotShapeOracle.OpStreamJson.nestedAt(constIndex: Int): ComposeSlotShapeOracle.OpStreamJson =
    nested(constIndex) ?: throw AssertionError("const $constIndex is not a nested stream")

  private fun funKey(sig: String) = "demo.$sig".hashCode()

  /** A wrapper's key: its callee-and-slot base mixed with an empty own-slot layout, `31 * base + hash([])`. */
  private fun empty(callee: Int, slot: Int = 0) = 31 * "HotSwanInline|$callee|$slot".hashCode() + 1

  private val box1 = funKey("Box1(kotlin.Function2)")
  private val inlineBox = funKey("InlineBox(kotlin.Function2)")
  private val scopedInline = funKey("ScopedInline(kotlin.Function3)")
  private val noinlineBox = funKey("NoinlineBox(kotlin.Function2)")
  private val crossBox = funKey("CrossBox(kotlin.Function2)")
  private val twoInline = funKey("TwoInline(kotlin.Function2,kotlin.Function2)")

  private val wrap = listOf("memoSlots=true", "memoReinitArm=true", "inlineWrap=true")

  @Test
  fun `every inline content is wrapped under a layout key and anchored on its lambda`() {
    val m = compiled("wrap", wrap)
    assertEquals(
      listOf(
        inlineBox to empty(inlineBox),
        scopedInline to empty(scopedInline),
        // A non-inline callee opens a lambda group of its own; a `noinline` content is such a lambda too.
        box1 to null,
        noinlineBox to null,
        // The same callee, slot and (empty) layout: the same key, each wrapper alone in its own node's group.
        inlineBox to empty(inlineBox),
      ),
      wrappers(m.stream("Wraps", "kotlin.String")),
    )
    val anchored = m.anchors["Wraps"].orEmpty().map { (kind, start, end, _, key) -> listOf(kind, key, screen.substring(start, end)) }
    assertEquals(
      listOf(
        listOf(OpStreamProducer.GROUP_ANCHOR_INLINE, empty(inlineBox), "{ Leaf(p) }"),
        listOf(OpStreamProducer.GROUP_ANCHOR_INLINE, empty(scopedInline), "{ Leaf(\"s\") }"),
        listOf(OpStreamProducer.GROUP_ANCHOR_INLINE, empty(inlineBox), "{ Leaf(\"second\") }"),
      ),
      anchored,
    )
  }

  @Test
  fun `a crossinline content and each inline slot of a multi-content call are wrapped too`() {
    val m = compiled("cross-multi", wrap)
    // Compose groups a crossinline content itself; the post pass gives that group the key instead of adding one.
    assertEquals(listOf(crossBox to empty(crossBox)), wrappers(m.stream("Cross", "kotlin.String")))
    assertEquals(
      listOf(twoInline to empty(twoInline, 0), twoInline to empty(twoInline, 1)),
      wrappers(m.stream("Two", "kotlin.String")),
    )
  }

  @Test
  fun `a wrapper's key does not move when another content of its callee comes or goes`() {
    // An occurrence count in the key would re-key, and reset, the later content whenever an earlier one of the same
    // callee anywhere in the body (here, nested in another content) came or went.
    val m = compiled("stable", wrap)
    assertEquals(
      wrappers(m.stream("Before", "kotlin.String")).last(),
      wrappers(m.stream("After", "kotlin.String")).last(),
    )
  }

  @Test
  fun `a wrapper the model cannot promise is handed on unshared`() {
    // A value `if` arm that calls a composable writes into this frame in a way the model does not know exactly, so the
    // key is not shared; the compiled lambda still opens a wrapper (under a key the post pass derives from the one the
    // anchor carries, the interpreted key), so both bodies hold the same groups.
    val m = compiled("inexact", wrap)
    val key = wrappers(m.stream("Inexact", "kotlin.String,kotlin.Boolean")).single().second!!
    val anchored = m.anchors["Inexact"].orEmpty().single()
    assertEquals(OpStreamProducer.GROUP_ANCHOR_INLINE_UNSHARED, anchored[0])
    assertEquals(key, anchored[4])
  }

  @Test
  fun `a content Compose groups itself for an early return stays bare on both sides`() {
    val m = compiled("early", wrap)
    assertEquals(listOf(inlineBox to null), wrappers(m.stream("EarlyReturn", "kotlin.String,kotlin.Boolean")))
    assertEquals(null, m.anchors["EarlyReturn"])
  }

  @Test
  fun `the wrapper key follows the content's own-slot layout and nothing else`() {
    val m = compiled("layout", wrap)
    fun key(fn: String) = wrappers(m.stream(fn, "kotlin.String")).single().second
    assertEquals("a value edit keeps the key", key("Base"), key("ValueEdit"))
    assertNotEquals("an inserted `remember` moves it", key("Base"), key("AddsRemember"))
  }

  @Test
  fun `the kill switch and a missing arm leave every inline content bare`() {
    for (options in listOf(
      listOf("memoSlots=true", "memoReinitArm=true"),
      listOf("memoSlots=true", "memoReinitArm=false", "inlineWrap=true"),
      listOf("inlineWrap=true"),
    )) {
      val m = compiled("off-${options.joinToString("-").hashCode().toUInt()}", options)
      assertTrue(options.toString(), wrappers(m.stream("Wraps", "kotlin.String")).all { it.second == null })
      assertEquals(options.toString(), emptyMap<String, List<List<Int>>>(), m.anchors)
    }
  }

  @Test
  fun `with strong skipping off no key is shared with the compiled body`() {
    // With strong skipping off, Compose memoizes a lambda only when its captures are stable, which the model cannot tell, so
    // none of its layouts can be promised. The interpreted wrappers stay (they key interpreted to interpreted reloads)
    // and are handed on unshared: the compiled lambdas open theirs under keys the stream never uses, so both bodies still
    // hold the same groups.
    val keyed = wrap + "groupKeys=true"
    val wrapped = listOf(empty(inlineBox), empty(scopedInline), empty(inlineBox))
    val plainOn = compiled("skipping-plain-on", wrap).canon()
    val plainOff = compiled("skipping-plain-off", wrap, listOf("featureFlag=-StrongSkipping")).canon()
    for ((folder, composeOptions, on) in listOf(
      Triple("default", emptyList(), true),
      Triple("flag-on", listOf("featureFlag=StrongSkipping"), true),
      Triple("flag-off", listOf("featureFlag=-StrongSkipping"), false),
      Triple("legacy-off", listOf("strongSkipping=false"), false),
      // Compose reads its flags in order, the last one standing, either way round.
      Triple("off-then-on", listOf("featureFlag=-StrongSkipping", "featureFlag=+StrongSkipping"), true),
      Triple("on-then-off", listOf("featureFlag=+StrongSkipping", "featureFlag=-StrongSkipping"), false),
    )) {
      val m = compiled("skipping-$folder", keyed, composeOptions)
      val inline = setOf(inlineBox, scopedInline)
      assertEquals(folder, wrapped, wrappers(m.stream("Wraps", "kotlin.String")).filter { it.first in inline }.map { it.second })
      val inlineKinds = setOf(OpStreamProducer.GROUP_ANCHOR_INLINE, OpStreamProducer.GROUP_ANCHOR_INLINE_UNSHARED)
      val (inlineAnchors, groupAnchors) = m.anchors.values.flatten().partition { it[0] in inlineKinds }
      val kind = if (on) OpStreamProducer.GROUP_ANCHOR_INLINE else OpStreamProducer.GROUP_ANCHOR_INLINE_UNSHARED
      assertEquals(folder, wrapped.map { listOf(kind, it) }, m.anchors["Wraps"].orEmpty().filter { it in inlineAnchors }.map { listOf(it[0], it[4]) })
      // Off, every anchor of every function is an unshared wrapper: nothing else reaches the compiled body.
      if (!on) assertEquals(folder, setOf(OpStreamProducer.GROUP_ANCHOR_INLINE_UNSHARED), m.anchors.values.flatten().map { it[0] }.toSet())
      // The group keys' own anchors (the arm, the non-inline contents) are shared or absent, never handed on unshared.
      assertEquals(folder, on, groupAnchors.isNotEmpty())
      assertTrue(folder, m.anchors["Arm"].orEmpty().all { it[0] == OpStreamProducer.GROUP_ANCHOR_ARM } && (m.anchors["Arm"] != null) == on)
      // Off, the streams are the ones without group keys: kept on with their anchors cut, they would still key a
      // content by its occurrence, which resets it whenever an earlier content of its callee comes or goes.
      if (on) assertNotEquals(folder, plainOn, m.canon()) else assertEquals(folder, plainOff, m.canon())
      val notes = m.messages.filter { "strong skipping" in it }
      if (on) {
        assertEquals(folder, emptyList<String>(), notes)
      } else {
        assertTrue("$folder: $notes", notes.single().startsWith("WARNING: [HotSwan v2] strong skipping is off in this module"))
      }
    }
  }

  @Test
  fun `with strong skipping off a body memoizing a lambda in a shared group is left to the compiled path`() {
    // The root group is shared by construction, and so is an inline content without a wrapper,
    // so there the model's memo slots (paid for every capturing lambda) meet a compiled body that, without strong
    // skipping, paid none for an unstable capture: the first switch reads the compiled slots one off (SIGSEGV).
    val memo = listOf(
      "RootMemo" to "kotlin.String,demo.Holder",
      "WrappedMemo" to "kotlin.String,demo.Holder",
      "ArmMemo" to "kotlin.String,demo.Holder,kotlin.Boolean",
      "ContentCache" to "kotlin.String",
    )
    fun covered(m: Compiled) = memo.filter { (name, params) -> m.manifest.streams.containsKey(funKey("$name($params)")) }.map { it.first }
    fun coverageLine(m: Compiled) = m.messages.single { "op-stream coverage:" in it }
    val on = compiled("refuse-on", wrap)
    assertEquals("strong skipping on: all convert", listOf("RootMemo", "WrappedMemo", "ArmMemo", "ContentCache"), covered(on))
    assertTrue(coverageLine(on), "STRONG_SKIPPING_MEMO" !in coverageLine(on))
    val off = compiled("refuse-off", wrap, listOf("featureFlag=-StrongSkipping"))
    // The wrapped content and the arm are keyed by the interpreted body alone, so both are re-created, never misread.
    assertEquals("off: only the root one is refused", listOf("WrappedMemo", "ArmMemo", "ContentCache"), covered(off))
    assertTrue("refused for its own reason: ${coverageLine(off)}", "STRONG_SKIPPING_MEMO=1" in coverageLine(off))
    // Without the wrapper the content runs in its callee's group, shared by construction: refused too.
    val bare = compiled("refuse-bare", listOf("memoSlots=true", "memoReinitArm=true"), listOf("featureFlag=-StrongSkipping"))
    assertEquals("off, no wrapper: the content one is refused as well", listOf("ArmMemo", "ContentCache"), covered(bare))
    assertTrue(coverageLine(bare), "STRONG_SKIPPING_MEMO=2" in coverageLine(bare))
  }

  @Test
  fun `an inline content inside an op-20 expansion stays bare`() {
    // The expansion's elements live in the callee's own lowered body, which this function's anchors cannot reach.
    val m = compiled("expanded", wrap)
    val outer = m.stream("Expands", "kotlin.String")
    val expansion = walked(outer.ops).single { it[0] == 20 }
    assertEquals(listOf(inlineBox to null), wrappers(outer.nestedAt(expansion[1])))
    assertEquals(null, m.anchors["Expands"])
  }
}
