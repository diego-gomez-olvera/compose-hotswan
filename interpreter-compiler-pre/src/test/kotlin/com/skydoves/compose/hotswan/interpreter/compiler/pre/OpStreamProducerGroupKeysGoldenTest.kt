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
 * The producer keys the groups it re-opens and names them for the compiled body. Real Compose plugin, the real
 * `groupKeys` option. Each converted body carries `@HotSwanGroupKeys` (read back off the bytecode, where the
 * fixture's stub keeps it: no main plugin runs here to consume it): an anchor per keyed element, whose offsets name
 * the source element and whose key is the one the stream opens that group with.
 *
 * The expectations are the formulas (independent of the stream): a content lambda is
 * `"HotSwanContent|<callee funKey>|<occurrence>|<slot>"`, an arm `"HotSwanIf|<ordinal>|then/else"`, a loop
 * `"HotSwanLoop|<ordinal>"`, a `key()` group `"HotSwanKeyed|<ordinal>"`, a local lambda `"HotSwanLambda|<ordinal>"`,
 * each mixed with its group's own-slot layout. Every group of the main fixture writes no slot of its own, so each
 * key is [empty] of its ordinal key; what the layout changes is pinned as relations, not as numbers, below.
 */
class OpStreamProducerGroupKeysGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val annotationStub = """
    package com.skydoves.compose.hotswan.reload

    annotation class HotSwanGroupKeys(val anchors: IntArray)
  """.trimIndent()

  private val screen = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.key

    @Composable fun Leaf(text: String) { }
    @Composable fun Box1(content: @Composable () -> Unit) { content() }
    @Composable inline fun InlineBox(content: @Composable () -> Unit) { content() }
    class Scope2
    @Composable fun Row2(content: @Composable Scope2.() -> Unit) { Scope2().content() }

    @Composable fun Content(p: String) {
      Box1 { Leaf(p) }
      Box1 { Leaf("free") }
      Box1 { Leaf(p + p) }
      InlineBox { Leaf(p) }
      Row2 { Leaf(p) }
    }
    @Composable fun Arms(p: String, on: Boolean) {
      if (on) { Leaf("a") } else { Leaf("b") }
      if (on) { Leaf(p) }
      Leaf("after")
    }
    @Composable fun Chain(p: String, n: Int) {
      when (n) { 1 -> Leaf("x"); 2 -> Leaf("y"); else -> Leaf("z") }
    }
    @Composable fun Loops(p: String, items: List<String>) {
      for (s in items) Leaf(s)
      Leaf("after")
      for (s in items) Leaf(s)
    }
    @Composable fun Keyed(p: String, n: Int) {
      key(n) { Leaf(p) }
    }
    @Composable fun LocalLambda(p: String) {
      val c = @Composable { Leaf(p) }
      c()
      val free = @Composable { Leaf("free") }
      free()
    }
  """.trimIndent()

  private class Compiled(val manifest: ComposeSlotShapeOracle.Manifest, val anchors: Map<String, List<List<Int>>>)

  private fun compiled(folder: String, options: List<String>, source: String = screen): Compiled {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder(folder),
      moduleName = "pre-group-keys-$folder",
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
        val ints = (a.values[a.values.indexOf("anchors") + 1] as List<Int>)
        anchors[m.name] = ints.chunked(OpStreamProducer.GROUP_ANCHOR_WIDTH)
      }
    }
    return Compiled(ComposeSlotShapeOracle.parseManifest(r.opStreamManifest), anchors)
  }

  private fun Compiled.stream(name: String, params: String): ComposeSlotShapeOracle.OpStreamJson =
    manifest.streams["demo.$name($params)".hashCode()] ?: throw AssertionError("demo.$name has no stream")

  /** [kind, snippet at the anchor's offsets, index, key] per anchor of [fn]. */
  private fun Compiled.named(fn: String): List<List<Any>> =
    anchors[fn].orEmpty().map { (kind, start, end, index, key) -> listOf(kind, screen.substring(start, end), index, key) }

  /** Every key a stream opens a keyed group with, by anchor kind, over [s] and its nested streams. */
  private fun keysOpened(s: ComposeSlotShapeOracle.OpStreamJson, out: MutableSet<Pair<Int, Int>> = HashSet()): Set<Pair<Int, Int>> {
    val ops = s.ops
    var i = 0
    while (i < ops.size) {
      when (ops[i]) {
        29 -> {
          out += OpStreamProducer.GROUP_ANCHOR_ARM to ops[i + 1]
          out += OpStreamProducer.GROUP_ANCHOR_ARM to ops[i + 3]
        }
        30, 49 -> if (ops[i + 1] != OpStreamProducer.LOOP_GROUP_NONE) out += OpStreamProducer.GROUP_ANCHOR_LOOP to ops[i + 1]
        31 -> out += OpStreamProducer.GROUP_ANCHOR_MOVABLE to ops[i + 1]
        53 -> out += OpStreamProducer.GROUP_ANCHOR_LAMBDA to ops[i + 4]
        54 -> out += OpStreamProducer.GROUP_ANCHOR_LAMBDA to ops[i + 1]
      }
      i += OpStreamProducer.opWidth(ops, i) ?: throw AssertionError("op ${ops[i]} at $i has no width")
    }
    s.nestedStreams.forEach { keysOpened(it, out) }
    return out
  }

  /** What opting into group keys ships: the content wrap is on by default. */
  private val keyed = listOf("memoSlots=true", "memoReinitArm=true", "groupKeys=true", "wrapContent=true")

  /** Group keys under the content wrap's kill switch, where an unanchored content stays the bare function. */
  private val keyedBare = keyed - "wrapContent=true"
  private val box1 = "demo.Box1(kotlin.Function2)".hashCode()
  private val row2 = "demo.Row2(kotlin.Function3)".hashCode()

  /** An ordinal key mixed with an empty own-slot layout: `31 * key + hash([])`, `hash([])` being 1. */
  private fun empty(ordinalKey: Int) = 31 * ordinalKey + 1
  private fun content(occurrence: Int) = empty("HotSwanContent|$box1|$occurrence|0".hashCode())

  /** A wrapped content the compiled body does not share: its callee and slot, mixed with its (empty) layout. */
  private fun unanchored(callee: Int) = empty("HotSwanContent|$callee|0".hashCode())
  private fun arm(ordinal: Int, then: Boolean) = empty(("HotSwanIf|$ordinal|" + if (then) "then" else "else").hashCode())

  @Test
  fun `each keyed group is anchored to its source element under the key the stream opens it with`() {
    val m = compiled("keyed", keyed)
    val (lambda, armK, loop, movable) = listOf(
      OpStreamProducer.GROUP_ANCHOR_LAMBDA,
      OpStreamProducer.GROUP_ANCHOR_ARM,
      OpStreamProducer.GROUP_ANCHOR_LOOP,
      OpStreamProducer.GROUP_ANCHOR_MOVABLE,
    )
    assertEquals(
      "a capturing arity-0 content is anchored under its callee occurrence (the free one takes one too, wrapped but " +
        "not anchored); an inlined, a capture-free and a scoped one are not anchored",
      listOf(listOf(lambda, "{ Leaf(p) }", 0, content(0)), listOf(lambda, "{ Leaf(p + p) }", 0, content(2))),
      m.named("Content"),
    )
    val ifElse = "if (on) { Leaf(\"a\") } else { Leaf(\"b\") }"
    assertEquals(
      "both arms of each `if`, the synthesized else of the one-armed one at index 1",
      listOf(
        listOf(armK, ifElse, 0, arm(0, true)),
        listOf(armK, ifElse, 1, arm(0, false)),
        listOf(armK, "if (on) { Leaf(p) }", 0, arm(1, true)),
        listOf(armK, "if (on) { Leaf(p) }", 1, arm(1, false)),
      ),
      m.named("Arms"),
    )
    assertEquals(
      "a three-arm `when` folds past its first arm, so only that arm is anchored",
      listOf(listOf(armK, "when (n) { 1 -> Leaf(\"x\"); 2 -> Leaf(\"y\"); else -> Leaf(\"z\") }", 0, arm(0, true))),
      m.named("Chain"),
    )
    assertEquals(
      "the realized loop group only: the last loop has no sibling after it and opens none",
      listOf(listOf(loop, "for (s in items) Leaf(s)", 0, empty("HotSwanLoop|0".hashCode()))),
      m.named("Loops"),
    )
    assertEquals(listOf(listOf(movable, "key(n) { Leaf(p) }", 0, empty("HotSwanKeyed|0".hashCode()))), m.named("Keyed"))
    assertEquals(
      "the capturing local lambda only: a capture-free one is hoisted",
      listOf(listOf(lambda, "{ Leaf(p) }", 0, empty("HotSwanLambda|0".hashCode()))),
      m.named("LocalLambda"),
    )
  }

  @Test
  fun `the anchors name exactly the keyed groups each stream opens`() {
    val m = compiled("parity", keyed)
    val bodies = mapOf(
      "Content" to "kotlin.String",
      "Arms" to "kotlin.String,kotlin.Boolean",
      "Chain" to "kotlin.String,kotlin.Int",
      "Loops" to "kotlin.String,kotlin.collections.List",
      "Keyed" to "kotlin.String,kotlin.Int",
      "LocalLambda" to "kotlin.String",
    )
    for ((fn, params) in bodies) {
      val anchored = m.anchors[fn].orEmpty().map { it[0] to it[4] }.toSet()
      val opened = keysOpened(m.stream(fn, params))
      // A multi-arm `when` opens keys past its first arm that nothing compiled matches: those alone are not anchored.
      val unanchorable = when (fn) {
        "Chain" -> opened.filter { it.first == OpStreamProducer.GROUP_ANCHOR_ARM && it.second != arm(0, true) }.toSet()
        // The capture-free local lambda's op-53 key: it is hoisted, so nothing compiled shares its group.
        "LocalLambda" -> setOf(OpStreamProducer.GROUP_ANCHOR_LAMBDA to empty("HotSwanLambda|1".hashCode()))
        // The contents the wrap keys for itself: the capture-free and the scoped one. The inlined one opens nothing.
        "Content" -> setOf(
          OpStreamProducer.GROUP_ANCHOR_LAMBDA to unanchored(box1),
          OpStreamProducer.GROUP_ANCHOR_LAMBDA to unanchored(row2),
        )
        else -> emptySet()
      }
      assertEquals(fn, opened - unanchorable, anchored)
    }
  }

  @Test
  fun `a keyed content carries its key and Compose's tracked flag right before the op that builds it`() {
    val m = compiled("ops", keyed)
    val ops = m.stream("Content", "kotlin.String").ops.toList()
    val keyOps = ops.indices.filter { ops[it] == 54 }.map { listOf(ops[it + 1], ops[it + 2], ops[it + 3]) }
    // [key, tracked]: every content the callee does not inline is keyed, an anchored one under its occurrence, and
    // Compose tracks a capturing one (`rememberComposableLambda`).
    assertEquals(
      listOf(listOf(content(0), 1), listOf(unanchored(box1), 0), listOf(content(2), 1), listOf(unanchored(row2), 1)),
      keyOps.map { it.take(2) },
    )
    assertTrue("a content op follows each key: $ops", keyOps.all { it[2] in setOf(6, 18, 37, 38, 39, 40) })
    assertEquals("the content op names its callee", listOf(box1, box1, box1, row2), keyOps.map { k -> ops[ops.indexOf(k[0]) + 3] })
  }

  @Test
  fun `a keyed content's body pays its memoization slots, an unkeyed one's does not`() {
    val source = """
      package demo

      import androidx.compose.runtime.Composable

      fun log(s: String) { }
      @Composable fun Sink(onEvent: () -> Unit) { }
      @Composable fun Box1(content: @Composable () -> Unit) { content() }
      @Composable fun Pays(p: String) { Box1 { Sink { log(p) } } }
    """.trimIndent()
    fun runsIn(options: List<String>): List<Int> {
      val r = RealComposePreK2Compiler.compile(
        workDir = tmp.newFolder("pays-${options.size}"),
        moduleName = "pre-group-keys-pays-${options.size}",
        sources = mapOf("Screen.kt" to source, "GroupKeys.kt" to annotationStub),
        prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true") + options,
        jvmTargetOverride = "11",
      )
      assertTrue("compile must succeed: ${r.errors}", r.exitOk)
      val s = ComposeSlotShapeOracle.parseManifest(r.opStreamManifest).streams["demo.Pays(kotlin.String)".hashCode()]
        ?: throw AssertionError("no stream")
      return s.nestedStreams.single().ops.toList()
    }
    assertTrue("keyed: the content's own lambda pays its arm", 48 in runsIn(keyed))
    assertTrue("unkeyed: nothing inside pays", 48 !in runsIn(listOf("memoSlots=true", "memoReinitArm=true")))
  }

  @Test
  fun `a loop last in a keyed content opens no group, as in the compiled lambda body, and keeps one in a bare content`() {
    val source = """
      package demo

      import androidx.compose.runtime.Composable

      @Composable fun Leaf(text: String) { }
      @Composable fun Box1(content: @Composable () -> Unit) { content() }
      @Composable fun LoopLast(p: String, items: List<String>) {
        Box1 {
          Leaf(p)
          for (s in items) Leaf(s)
        }
      }
    """.trimIndent()
    fun loopKeyIn(folder: String, options: List<String>): Int {
      val r = RealComposePreK2Compiler.compile(
        workDir = tmp.newFolder(folder),
        moduleName = "pre-group-keys-$folder",
        sources = mapOf("Screen.kt" to source, "GroupKeys.kt" to annotationStub),
        prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true") + options,
        jvmTargetOverride = "11",
      )
      assertTrue("compile must succeed: ${r.errors}", r.exitOk)
      val body = ComposeSlotShapeOracle.parseManifest(r.opStreamManifest)
        .streams["demo.LoopLast(kotlin.String,kotlin.collections.List)".hashCode()] ?: throw AssertionError("no stream")
      val content = body.nestedStreams.single().ops
      return content[content.indexOf(30) + 1]
    }
    // Keyed, the content runs in its own lambda group, where nothing follows the loop: Compose realizes no group.
    assertEquals(OpStreamProducer.LOOP_GROUP_NONE, loopKeyIn("loop-keyed", keyed))
    // Bare, it runs straight in the callee's group, where the callee's own groups may follow: kept.
    assertTrue(loopKeyIn("loop-bare", listOf("memoSlots=true", "memoReinitArm=true")) != OpStreamProducer.LOOP_GROUP_NONE)
  }

  @Test
  fun `an inline-expanded callee's groups are not anchored on the caller`() {
    val source = """
      package demo

      import androidx.compose.runtime.Composable

      @Composable fun Leaf(text: String) { }
      @Suppress("NOTHING_TO_INLINE")
      @Composable private inline fun PrivInline(on: Boolean) { if (on) { Leaf("x") } }
      @Composable fun CallsPriv(p: String, on: Boolean) {
        PrivInline(on)
        if (on) { Leaf(p) }
      }
    """.trimIndent()
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("inline-expanded"),
      moduleName = "pre-group-keys-inline-expanded",
      sources = mapOf("Screen.kt" to source, "GroupKeys.kt" to annotationStub),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true") + keyed,
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val ops = ComposeSlotShapeOracle.parseManifest(r.opStreamManifest)
      .streams["demo.CallsPriv(kotlin.String,kotlin.Boolean)".hashCode()]?.ops ?: throw AssertionError("no stream")
    assertTrue("the fixture reaches op-20: $ops", 20 in ops.toList())
    val anchors = HashMap<String, List<List<Int>>>()
    r.classesDir.walkTopDown().filter { it.isFile && it.name == "ScreenKt.class" }.forEach { f ->
      val c = ClassNode().also { ClassReader(f.readBytes()).accept(it, 0) }
      for (m in c.methods) {
        val a = m.visibleAnnotations.orEmpty().firstOrNull { "HotSwanGroupKeys" in it.desc } ?: continue
        @Suppress("UNCHECKED_CAST")
        anchors[m.name] = (a.values[a.values.indexOf("anchors") + 1] as List<Int>).chunked(OpStreamProducer.GROUP_ANCHOR_WIDTH)
      }
    }
    // The caller's own `if` only: the callee's belongs to the callee's lowered body, whose keys are its own.
    assertEquals(
      listOf("if (on) { Leaf(p) }", "if (on) { Leaf(p) }"),
      anchors["CallsPriv"].orEmpty().map { (_, start, end) -> source.substring(start, end) },
    )
  }

  private val layouts = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.key
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember

    @Composable fun Leaf(text: String) { }
    @Composable fun label(): String = "l"
    @Composable fun other(): String = "o"
    @Composable fun Two(a: @Composable () -> Unit, b: @Composable () -> Unit) { a(); b() }

    @Composable fun Base(on: Boolean) { if (on) { Leaf("a") } }
    @Composable fun ValueEdit(on: Boolean) { if (on) { Leaf("b") } }
    @Composable fun MoreLeaf(on: Boolean) { if (on) { Leaf("a"); Leaf("c") } }
    @Composable fun AddsRemember(on: Boolean) { if (on) { val s = remember { mutableStateOf(0) }; Leaf("a") } }
    @Composable fun AddsValueCall(on: Boolean) { if (on) { Leaf(label()) } }
    @Composable fun OtherValueCall(on: Boolean) { if (on) { Leaf(other()) } }
    @Composable fun KeyedRemember(p: String, on: Boolean) { if (on) { val n = remember(p) { p.length }; Leaf("a") } }

    @Suppress("NOTHING_TO_INLINE")
    @Composable private inline fun PrivRemember() { val s = remember { mutableStateOf(0) }; Leaf("r") }
    @Suppress("NOTHING_TO_INLINE")
    @Composable private inline fun PrivPlain() { Leaf("q") }
    @Composable fun ExpandsSlots(on: Boolean) { if (on) { PrivRemember() } }
    @Composable fun ExpandsNothing(on: Boolean) { if (on) { PrivPlain() } }

    @Composable fun Partial(p: String) { Two({ Leaf(p) }, { repeat(2) { Leaf("r") } }) }

    fun log(s: String) { }
    @Composable fun Sink(onEvent: () -> Unit) { }
    @Composable fun Box1(content: @Composable () -> Unit) { content() }
    @Composable fun MemoArm(p: String, on: Boolean) { if (on) { Sink { log(p) } } }
    @Composable fun PlainArm(p: String, on: Boolean) { if (on) { Leaf(p) } }
    @Composable fun LoopRemember(on: Boolean) { if (on) { repeat(2) { val s = remember { mutableStateOf(0) }; Leaf("x") } } }
    @Composable fun LoopPlain(on: Boolean) { if (on) { repeat(2) { Leaf("x") } } }
    @Composable fun KeyRemember(p: String, n: Int) { key(n) { val s = remember { mutableStateOf(0) }; Leaf(p) } }
    @Composable fun KeyPlain(p: String, n: Int) { key(n) { Leaf(p) } }
    @Composable fun ContentRemember(p: String) { Box1 { val s = remember { mutableStateOf(0) }; Leaf(p) } }
    @Composable fun ContentPlain(p: String) { Box1 { Leaf(p) } }
    @Composable fun LambdaRemember(p: String) { val c = @Composable { val s = remember { mutableStateOf(0) }; Leaf(p) }; c() }
    @Composable fun LambdaPlain(p: String) { val c = @Composable { Leaf(p) }; c() }
    @Composable fun ValueIfCall(on: Boolean, flag: Boolean) { if (on) { Leaf(if (flag) label() else "b") } }
    @Composable fun ValueArm(on: Boolean): Int {
      if (on) { Leaf("v") }
      return 1
    }
    @Composable inline fun InlineIf(on: Boolean, content: @Composable () -> Unit) { if (on) { content() } }
  """.trimIndent()

  /** The op-29 of [fn]'s stream: `[thenKey, elseKey]`. */
  private fun Compiled.armKeys(fn: String, params: String): List<Int> {
    val ops = stream(fn, params).ops
    val at = ops.indexOf(29).also { assertTrue("$fn opens a composable `if`: ${ops.toList()}", it >= 0) }
    return listOf(ops[at + 1], ops[at + 3])
  }

  @Test
  fun `a group's key follows its own-slot layout and nothing else`() {
    val m = compiled("layouts", keyed, layouts)
    val base = m.armKeys("Base", "kotlin.Boolean")
    assertEquals("a value edit inside the arm keeps its key", base, m.armKeys("ValueEdit", "kotlin.Boolean"))
    assertEquals("an added restartable call opens its own group: kept", base, m.armKeys("MoreLeaf", "kotlin.Boolean"))
    val remembers = m.armKeys("AddsRemember", "kotlin.Boolean")
    assertTrue("an added `remember` is a slot of the arm's own: re-keyed", remembers[0] != base[0])
    val valueCall = m.armKeys("AddsValueCall", "kotlin.Boolean")
    assertTrue("a value composable writes into the arm's group: re-keyed", valueCall[0] != base[0])
    assertTrue(
      "and which one it is decides what it writes",
      m.armKeys("OtherValueCall", "kotlin.Boolean")[0] != valueCall[0],
    )
    assertEquals(
      "the synthesized else writes nothing in every variant",
      setOf(base[1]),
      setOf(remembers[1], valueCall[1], m.armKeys("MoreLeaf", "kotlin.Boolean")[1]),
    )
  }

  /** Every key of kind [kind] the stream of [fn] opens (its own and its nested streams'). */
  private fun Compiled.keysOf(fn: String, params: String, kind: Int): Set<Int> =
    keysOpened(stream(fn, params)).filter { it.first == kind }.map { it.second }.toSet()

  @Test
  fun `every kind of own slot and every kind of keyed group moves the key`() {
    val m = compiled("layout-kinds", keyed, layouts)
    val arm = OpStreamProducer.GROUP_ANCHOR_ARM
    fun differ(what: String, a: Set<Int>, b: Set<Int>) = assertTrue("$what: $a vs $b", a.isNotEmpty() && b.isNotEmpty() && a != b)
    differ(
      "memoization slots in an arm",
      m.keysOf("MemoArm", "kotlin.String,kotlin.Boolean", arm),
      m.keysOf("PlainArm", "kotlin.String,kotlin.Boolean", arm),
    )
    differ(
      "a `remember` in an ungrouped loop runs in the arm's own group",
      m.keysOf("LoopRemember", "kotlin.Boolean", arm),
      m.keysOf("LoopPlain", "kotlin.Boolean", arm),
    )
    differ(
      "a `key()` group",
      m.keysOf("KeyRemember", "kotlin.String,kotlin.Int", OpStreamProducer.GROUP_ANCHOR_MOVABLE),
      m.keysOf("KeyPlain", "kotlin.String,kotlin.Int", OpStreamProducer.GROUP_ANCHOR_MOVABLE),
    )
    differ(
      "a content's group",
      m.keysOf("ContentRemember", "kotlin.String", OpStreamProducer.GROUP_ANCHOR_LAMBDA),
      m.keysOf("ContentPlain", "kotlin.String", OpStreamProducer.GROUP_ANCHOR_LAMBDA),
    )
    differ(
      "a local lambda's group",
      m.keysOf("LambdaRemember", "kotlin.String", OpStreamProducer.GROUP_ANCHOR_LAMBDA),
      m.keysOf("LambdaPlain", "kotlin.String", OpStreamProducer.GROUP_ANCHOR_LAMBDA),
    )
  }

  @Test
  fun `a value conditional that calls a composable leaves its frame unanchored`() {
    val m = compiled("value-if", keyed, layouts)
    val body = m.stream("ValueIfCall", "kotlin.Boolean,kotlin.Boolean")
    val then = body.nestedStreams.firstOrNull { 22 in it.ops.toList() }
    assertTrue("the fixture puts a value conditional in the arm: ${body.ops.toList()}", then != null)
    val keys = m.armKeys("ValueIfCall", "kotlin.Boolean,kotlin.Boolean")
    // Compose groups a conditional arm that calls a composable, the interpreter runs it in this frame.
    assertEquals(setOf(keys[1]), m.anchors["ValueIfCall"].orEmpty().map { it[4] }.toSet())
  }

  @Test
  fun `only a group the model knows exactly is anchored`() {
    val m = compiled("exact", keyed, layouts)
    fun anchoredKeys(fn: String) = m.anchors[fn].orEmpty().map { it[4] }.toSet()
    for ((fn, params) in listOf("AddsRemember" to "kotlin.Boolean", "AddsValueCall" to "kotlin.Boolean")) {
      assertEquals("$fn: a `remember` and a value call are modelled one to one", m.armKeys(fn, params).toSet(), anchoredKeys(fn))
    }
    val keyedRemember = m.armKeys("KeyedRemember", "kotlin.String,kotlin.Boolean")
    assertEquals(
      "a keyed `remember` (one holder slot where Compose writes changed + cache) leaves its arm unanchored, the else kept",
      setOf(keyedRemember[1]),
      anchoredKeys("KeyedRemember"),
    )
    assertTrue("its key still follows the layout", keyedRemember[0] != m.armKeys("Base", "kotlin.Boolean")[0])
    val slots = m.armKeys("ExpandsSlots", "kotlin.Boolean")
    val expands = m.stream("ExpandsSlots", "kotlin.Boolean")
    assertTrue("the fixture expands the private callee in the arm", expands.nestedStreams.any { 20 in it.ops.toList() })
    assertEquals(
      "an op-20 expansion that writes slots is the callee's group compiled, this frame's interpreted: unanchored",
      setOf(slots[1]),
      anchoredKeys("ExpandsSlots"),
    )
    assertEquals(
      "one that writes nothing leaves the frame exact",
      m.armKeys("ExpandsNothing", "kotlin.Boolean").toSet(),
      anchoredKeys("ExpandsNothing"),
    )
  }

  @Test
  fun `a multi-content keying one slot marks the others bare, one key op per lambda built`() {
    // The bare marker's own mechanism, under the wrap's kill switch; with the wrap on the other slot is wrapped (below).
    val m = compiled("partial", keyedBare, layouts)
    val ops = m.stream("Partial", "kotlin.String").ops
    // Walked by width, so an operand that happens to equal 54 or 37 is never read as an op.
    val walked = ArrayList<List<Int>>()
    var i = 0
    while (i < ops.size) {
      val w = OpStreamProducer.opWidth(ops, i) ?: throw AssertionError("op ${ops[i]} at $i has no width")
      walked += ops.slice(i until i + w)
      i += w
    }
    val at = walked.indexOfFirst { it[0] == 37 }.also { assertTrue("op-37: ${ops.toList()}", it >= 0) }
    assertEquals(
      "one key op per lambda built, right before the op: the capturing slot keyed and tracked, the capture-free one bare",
      listOf(54, 54, -1),
      listOf(walked[at - 2][0], walked[at - 1][0], walked[at - 1][2]),
    )
    assertEquals(1, walked[at - 2][2])
    assertTrue("nothing else keys it: ${ops.toList()}", walked.count { it[0] == 54 } == 2)
    // The bare slot runs in the callee's group, where the callee's own groups may follow: its last loop keeps one.
    val bare = m.manifest.streams["demo.Partial(kotlin.String)".hashCode()]!!.nestedStreams.single { 49 in it.ops.toList() }
    assertTrue("the bare content's loop is grouped: ${bare.ops.toList()}", bare.ops[bare.ops.indexOf(49) + 1] != OpStreamProducer.LOOP_GROUP_NONE)

    // With the wrap on, the capture-free slot takes a real key (untracked) instead of the marker, and its loop, now last
    // in a group of its own, opens none, as in the compiled lambda body.
    val wrapped = compiled("partial-wrap", keyed, layouts)
    val wOps = wrapped.stream("Partial", "kotlin.String").ops
    val wWalked = ArrayList<List<Int>>()
    var j = 0
    while (j < wOps.size) {
      val w = OpStreamProducer.opWidth(wOps, j) ?: throw AssertionError("op ${wOps[j]} at $j has no width")
      wWalked += wOps.slice(j until j + w)
      j += w
    }
    val wAt = wWalked.indexOfFirst { it[0] == 37 }
    assertEquals(listOf(listOf(54, 1), listOf(54, 0)), listOf(wWalked[wAt - 2], wWalked[wAt - 1]).map { listOf(it[0], it[2]) })
    val loopBody = wrapped.manifest.streams["demo.Partial(kotlin.String)".hashCode()]!!.nestedStreams.single { 49 in it.ops.toList() }
    assertEquals(OpStreamProducer.LOOP_GROUP_NONE, loopBody.ops[loopBody.ops.indexOf(49) + 1])
  }

  @Test
  fun `a value composable is never anchored`() {
    val m = compiled("value-fn", keyed, layouts)
    // The body converts and opens its arm (the positive control), yet shares no key: the adapter leaves a value body in
    // place, unarmed, so its memo slots are not the model's.
    val ops = m.stream("ValueArm", "kotlin.Boolean").ops.toList()
    assertTrue("the value body converts with its `if`: $ops", 29 in ops)
    assertEquals(null, m.anchors["ValueArm"])
  }

  @Test
  fun `an inline function is never anchored`() {
    val m = compiled("inline-fn", keyed, layouts)
    assertEquals(null, m.anchors["InlineIf"])
  }

  @Test
  fun `without the option, the memo model or the adapter's arm, nothing is keyed or anchored`() {
    for (options in listOf(
      listOf("memoSlots=true", "memoReinitArm=true"),
      listOf("groupKeys=true"),
      listOf("memoSlots=true", "memoReinitArm=false", "groupKeys=true"),
    )) {
      val m = compiled("off-${options.joinToString("-").hashCode().toUInt()}", options)
      assertEquals(options.toString(), emptyMap<String, List<List<Int>>>(), m.anchors)
      assertTrue(options.toString(), 54 !in m.stream("Content", "kotlin.String").ops.toList())
    }
  }
}
