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
 * A compiled call that writes into its caller's group runs in a group named by the call. Real Compose plugin, the real
 * `callGroups` option. A value composable (`rememberLabel()`) and a non-restartable one open no group of their own, so
 * without the call group their slots sit in the caller's group by position, and a line added above one would make it
 * read another call's slots on the first switch (a crash on the simulator).
 * Pinned here: the stream brackets such a call, and only such a call, in `[LOAD_CONST objectKey, 31, key] … [32]`; the
 * key names the callee and the variable the call initializes, so a line added above leaves it alone; the anchor
 * (kind 7) names the call's own offsets with the stream's key and object key; the switch off opens none.
 */
class OpStreamProducerCallGroupsGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val annotationStub = """
    package com.skydoves.compose.hotswan.reload

    annotation class HotSwanGroupKeys(val anchors: IntArray)
  """.trimIndent()

  private val screen = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.NonRestartableComposable
    import androidx.compose.runtime.ReadOnlyComposable
    import androidx.compose.runtime.currentCompositeKeyHash
    import androidx.compose.runtime.remember

    @Composable fun Leaf(text: String) { }
    @Composable fun rememberLabel(): String = remember { "x" }
    @Composable fun rememberOther(): String = remember { "y" }
    @ReadOnlyComposable @Composable fun themeLabel(): String = "t"
    @NonRestartableComposable @Composable fun Effect(k: Int) { remember(k) { k } }

    @Composable fun Named(p: String) {
      val a = rememberLabel()
      Leaf(a)
    }

    @Composable fun NamedInserted(p: String) {
      val b = rememberOther()
      val a = rememberLabel()
      Leaf(a)
    }

    @Composable fun NamedSameCallee(p: String) {
      val b = rememberLabel()
      val a = rememberLabel()
      Leaf(a)
    }

    @Composable fun Unnamed(p: String) {
      Leaf(rememberLabel())
      Leaf(rememberLabel())
    }

    @Composable fun Effects(p: String) {
      Effect(1)
      Leaf(p)
    }

    @Composable fun ReadOnly(p: String) {
      Leaf(themeLabel())
    }

    @NonRestartableComposable @Composable fun EffectD(k: Int, d: Int = 0) { remember(k, d) { k } }

    @Composable fun OmitHost(p: String) {
      EffectD(1)
    }

    @Composable fun SupplyHost(p: String) {
      EffectD(1, 2)
    }

    @Composable fun ForEachHost(items: List<String>) {
      items.forEach { Leaf(rememberLabel()) }
    }

    @Composable fun valueHost(p: String): String {
      val a = rememberLabel()
      return a
    }

    @Composable fun valuePure(p: String): String {
      return p
    }

    @Composable fun CoveredTwin(p: String) {
      val a = rememberLabel()
      Leaf(a)
    }

    @Composable fun UncoveredTwin(p: String) {
      fun localHelper(): Int = 1
      val a = rememberLabel()
      Leaf(a)
    }

    @Composable fun KeyBox(content: @Composable () -> Unit) { content() }

    @Composable fun TwoLambdas(p: String) {
      KeyBox { Leaf(rememberLabel()) }
      KeyBox { Leaf(rememberLabel()) }
    }

    @Composable fun TwoLambdasInserted(p: String) {
      KeyBox { Leaf(rememberLabel()); Leaf(rememberLabel()) }
      KeyBox { Leaf(rememberLabel()) }
    }

    @Composable fun Leaf2(a: String, b: String) { }

    @Composable fun Reordered(p: String) {
      Leaf2(b = rememberLabel(), a = p)
    }

    @Composable fun ReorderedShifted(p: String) {
      Leaf2(b = rememberOther(), a = p)
      Leaf2(b = rememberLabel(), a = p)
    }

    @Composable fun KeyInt(x: Int) { }

    @Composable fun KeyHash(p: String) {
      KeyInt(currentCompositeKeyHash)
    }

    @NonRestartableComposable @Composable private fun <T : Comparable<T>> GHeader() {
      val s = rememberLabel()
      Leaf(s)
    }

    @Composable fun GHost(p: String) {
      GHeader<String>()
    }

    @Composable fun DeadArm(p: String) {
      if (false) { Leaf(rememberLabel()) }
      Leaf(p)
    }

    interface KeyScope { fun item(content: @Composable () -> Unit) }
    @Composable fun KeyLazy(content: KeyScope.() -> Unit) { }

    // `LazyColumn { item { … } }`: the DSL lambda is no composable, so the stream rebuilds it from its compiled factory.
    @Composable fun LazyHost(p: String) {
      KeyLazy { item { Leaf(p + rememberLabel()) } }
    }

    @Composable fun LocalCaller(p: String) {
      @Composable fun LocalPart() { Leaf(p) }
      LocalPart()
    }
  """.trimIndent()

  private class Compiled(
    val manifest: ComposeSlotShapeOracle.Manifest,
    val anchors: Map<String, List<List<Int>>>,
    val messages: List<String>,
  )

  private fun compiled(folder: String, options: List<String>): Compiled {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder(folder),
      moduleName = "pre-call-groups-$folder",
      sources = mapOf("Screen.kt" to screen, "GroupKeys.kt" to annotationStub),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true", "memoSlots=true", "memoReinitArm=true") + options,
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

  private fun Compiled.stream(name: String): ComposeSlotShapeOracle.OpStreamJson =
    manifest.streams["demo.$name(kotlin.String)".hashCode()] ?: throw AssertionError("demo.$name has no stream")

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

  /**
   * For each op of [stream] that calls [id], in order: the (key, object key) of the innermost group open around it, or
   * null when it runs in no group. A stack, not a look-behind: a call's argument pushes sit between its group and it.
   */
  private fun groupsAround(stream: ComposeSlotShapeOracle.OpStreamJson, id: Int): List<Pair<Int, Int>?> {
    val ops = walked(stream.ops)
    val open = ArrayList<Pair<Int, Int>>()
    val out = ArrayList<Pair<Int, Int>?>()
    for ((j, op) in ops.withIndex()) {
      when {
        op[0] == START_MOVABLE -> {
          val load = ops[j - 1]
          assertEquals("a group's object key is the const loaded right before it: $load", LOAD_CONST, load[0])
          open += op[1] to (stream.const(load[1]) as Number).toInt()
        }
        op[0] == END_MOVABLE -> open.removeAt(open.size - 1)
        op[0] in CALL_OPS && op[1] == id -> out += open.lastOrNull()
      }
    }
    return out
  }

  private val on = listOf("callGroups=true")

  @Test
  fun `a named call keeps its group when a line is added above it`() {
    val c = compiled("named", on)
    val named = groupsAround(c.stream("Named"), LABEL).single()
    val inserted = groupsAround(c.stream("NamedInserted"), LABEL).single()
    val other = groupsAround(c.stream("NamedInserted"), OTHER).single()
    assertTrue("each value call runs in a group: $named $inserted $other", named != null && inserted != null && other != null)
    assertEquals("`a` keeps its group under the added `b`", named, inserted)
    assertNotEquals("`b` gets a group of its own", named!!.first, other!!.first)
    assertEquals("the restartable `Leaf` runs bare", listOf(null), groupsAround(c.stream("Named"), LEAF))
    // The same callee added above: named by its variable, `a` is still `a`; by occurrence it would take `b`'s place.
    val same = groupsAround(c.stream("NamedSameCallee"), LABEL)
    assertEquals("`a`, the second call now: $same", named, same[1])
    assertNotEquals("`b` is not `a`: $same", named.first, same[0]!!.first)
  }

  @Test
  fun `unnamed calls of one callee take their occurrence`() {
    val groups = groupsAround(compiled("unnamed", on).stream("Unnamed"), LABEL)
    assertEquals("two calls, two groups: $groups", 2, groups.filterNotNull().size)
    assertNotEquals("apart: $groups", groups[0]!!.first, groups[1]!!.first)
  }

  @Test
  fun `a non-restartable unit call runs in its group, a read-only one opens none`() {
    val c = compiled("kinds", on)
    assertTrue("Effect runs in a group", groupsAround(c.stream("Effects"), EFFECT).single() != null)
    assertEquals("Leaf does not", listOf(null), groupsAround(c.stream("Effects"), LEAF))
    assertTrue(
      "a read-only callee writes nothing, so nothing is bracketed: ${c.stream("ReadOnly").ops.toList()}",
      walked(c.stream("ReadOnly").ops).none { it[0] == START_MOVABLE },
    )
  }

  @Test
  fun `the anchor names the call's own offsets with the stream's key and object key`() {
    val c = compiled("anchors", on)
    val (key, objectKey) = groupsAround(c.stream("Named"), LABEL).single()!!
    val calls = c.anchors["Named"].orEmpty().filter { it[0] == OpStreamProducer.GROUP_ANCHOR_CALL }
    assertEquals("one call anchor: ${c.anchors["Named"]}", 1, calls.size)
    val (_, start, end, anchoredObject, anchoredKey) = calls.single()
    assertEquals("rememberLabel()", screen.substring(start, end))
    assertEquals(key, anchoredKey)
    assertEquals(objectKey, anchoredObject)
  }

  @Test
  fun `a call in a loop's body runs in its group`() {
    val c = compiled("loop", on)
    val loop = c.manifest.streams["demo.ForEachHost(kotlin.collections.List)".hashCode()]
      ?: throw AssertionError("ForEachHost has no stream: ${c.manifest.streams.keys}")
    val bodies = loop.nestedStreams.filter { b -> walked(b.ops).any { it[0] == 14 && it[1] == LABEL } }
    assertEquals("one loop body calls rememberLabel", 1, bodies.size)
    assertTrue("in its group: ${bodies.single().ops.toList()}", groupsAround(bodies.single(), LABEL).single() != null)
  }

  /**
   * A value composable gets no call group (the post pass keys no value function), so one that calls a compiled slot
   * writer is not converted: a line added above its `rememberLazyListState()` would crash the first switch. One that
   * writes nothing into its caller's group still converts; the switch off converts both.
   */
  @Test
  fun `a value composable calling a slot writer is refused, one that calls none converts`() {
    val c = compiled("value", on)
    assertTrue("refused", c.manifest.streams["demo.valueHost(kotlin.String)".hashCode()] == null)
    assertTrue("for its own reason: ${c.messages}", c.messages.any { "VALUE_CALL_WRITER=1" in it })
    assertTrue("no call anchor: ${c.anchors["valueHost"]}", c.anchors["valueHost"].orEmpty().none { it[0] == OpStreamProducer.GROUP_ANCHOR_CALL })
    assertTrue("a pure value body converts", c.manifest.streams["demo.valuePure(kotlin.String)".hashCode()] != null)
    val off = compiled("value-off", emptyList())
    assertTrue("the switch off converts it as before", off.manifest.streams["demo.valueHost(kotlin.String)".hashCode()] != null)
  }

  /** Every nested stream of [stream], depth first, [stream] itself included. */
  private fun all(stream: ComposeSlotShapeOracle.OpStreamJson): List<ComposeSlotShapeOracle.OpStreamJson> =
    listOf(stream) + stream.nestedStreams.flatMap { all(it) }

  /** The call groups around [id] across [stream] and every stream nested in it, in walk order. */
  private fun deepGroups(stream: ComposeSlotShapeOracle.OpStreamJson, id: Int): List<Pair<Int, Int>?> =
    all(stream).flatMap { groupsAround(it, id) }

  @Test
  fun `a body that does not convert carries its call anchors all the same, named as if it did`() {
    val c = compiled("twins", on)
    assertTrue("the local function stops the conversion", c.manifest.streams["demo.UncoveredTwin(kotlin.String)".hashCode()] == null)
    fun callAnchor(fn: String) = c.anchors[fn].orEmpty().single { it[0] == OpStreamProducer.GROUP_ANCHOR_CALL }
    val covered = callAnchor("CoveredTwin")
    val uncovered = callAnchor("UncoveredTwin")
    assertEquals("rememberLabel()", screen.substring(uncovered[1], uncovered[2]))
    assertEquals("the same name, so a delta across the flip meets the same group", covered.drop(3), uncovered.drop(3))
    assertEquals("and the stream opens it", covered[4], groupsAround(c.stream("CoveredTwin"), LABEL).single()!!.first)
  }

  @Test
  fun `an occurrence counts within its own lambda, so another lambda gaining a call leaves it alone`() {
    val c = compiled("scopes", on)
    val before = deepGroups(c.stream("TwoLambdas"), LABEL)
    val after = deepGroups(c.stream("TwoLambdasInserted"), LABEL)
    assertEquals("two, then three calls: $before $after", listOf(2, 3), listOf(before.size, after.size))
    assertEquals("the second lambda's call keeps its group", before.last(), after.last())
  }

  @Test
  fun `a call held by a compiler temporary is named by its occurrence, not the temporary's number`() {
    val c = compiled("temps", on)
    val alone = deepGroups(c.stream("Reordered"), LABEL).single()
    val shifted = deepGroups(c.stream("ReorderedShifted"), LABEL).single()
    assertTrue("grouped: $alone", alone != null)
    assertEquals("a reorder above renumbers the temporaries, not the name", alone, shifted)
  }

  /**
   * A group-less callee's default runs in its call's group only when omitted, so supplying the argument changes what
   * the group holds. The omission is part of the name: the group is re-created, never re-entered.
   */
  @Test
  fun `supplying a defaulted argument renames the call's group`() {
    val c = compiled("omit", on)
    val omitted = groupsAround(c.stream("OmitHost"), EFFECT_D).single()
    val supplied = groupsAround(c.stream("SupplyHost"), EFFECT_D).single()
    assertTrue("both grouped: $omitted $supplied", omitted != null && supplied != null)
    assertNotEquals(omitted!!.first, supplied!!.first)
  }

  /**
   * A lambda the stream rebuilds from its compiled factory (op-19) runs its compiled body on both sides, so the calls in
   * it open their groups there: the body converts, and the source still anchors them (the
   * `LazyColumn { item { … } }` shape).
   */
  @Test
  fun `a call inside a lambda rebuilt from its compiled factory needs no group in the stream`() {
    val c = compiled("lazy", on)
    val host = c.stream("LazyHost")
    assertTrue("the DSL lambda is rebuilt by op-19: ${host.ops.toList()}", walked(host.ops).any { it[0] == 19 })
    val anchored = c.anchors["LazyHost"].orEmpty().filter { it[0] == OpStreamProducer.GROUP_ANCHOR_CALL }
    assertTrue("the compiled body groups the inner call: $anchored", anchored.any { screen.substring(it[1], it[2]) == "rememberLabel()" })
  }

  @Test
  fun `a runtime property read opens no group`() {
    val c = compiled("hash", on)
    assertTrue("no group: ${c.stream("KeyHash").ops.toList()}", walked(c.stream("KeyHash").ops).none { it[0] == START_MOVABLE })
  }

  @Test
  fun `an inline expansion opens the callee's own groups, named as its compiled body names them`() {
    val c = compiled("expand", on)
    val inHost = deepGroups(c.stream("GHost"), LABEL).single()
    val anchor = c.anchors["GHeader"].orEmpty().single { it[0] == OpStreamProducer.GROUP_ANCHOR_CALL && screen.substring(it[1], it[2]) == "rememberLabel()" }
    assertEquals("the callee's key and object key", anchor[4] to anchor[3], inHost)
  }

  @Test
  fun `a call in an arm the condition never takes is grouped like any other`() {
    val c = compiled("dead", on)
    assertTrue("grouped in its arm", deepGroups(c.stream("DeadArm"), LABEL).single() != null)
  }

  /** Compose restarts no local function (`shouldBeRestartable` refuses `isLocal`), so a call to one writes in place. */
  @Test
  fun `a call to a local composable is named, since Compose restarts no local function`() {
    val c = compiled("local", on)
    val calls = c.anchors["LocalCaller"].orEmpty().filter { it[0] == OpStreamProducer.GROUP_ANCHOR_CALL }
    assertTrue("LocalPart() is anchored: $calls", calls.any { screen.substring(it[1], it[2]) == "LocalPart()" })
  }

  @Test
  fun `layout keys leave a call group's name alone`() {
    val plain = groupsAround(compiled("plain", on).stream("Named"), LABEL).single()
    val salted = groupsAround(compiled("salted", on + "layoutKeys=true").stream("Named"), LABEL).single()
    assertEquals(plain, salted)
  }

  @Test
  fun `the switch off opens no call group and anchors none`() {
    val c = compiled("off", emptyList())
    for ((name, s) in c.manifest.streams) {
      assertTrue("stream $name opens no group: ${s.ops.toList()}", walked(s.ops).none { it[0] == START_MOVABLE })
    }
    assertTrue(
      "no call anchor: ${c.anchors}",
      c.anchors.values.flatten().none { it[0] == OpStreamProducer.GROUP_ANCHOR_CALL },
    )
  }

  private companion object {
    const val LOAD_CONST = 7
    const val START_MOVABLE = 31
    const val END_MOVABLE = 32
    val CALL_OPS = setOf(4, 9, 14)
    val LABEL = "demo.rememberLabel(#fn)".hashCode()
    val OTHER = "demo.rememberOther(#fn)".hashCode()
    val LEAF = "demo.Leaf(kotlin.String)".hashCode()
    val EFFECT = "demo.Effect(kotlin.Int)".hashCode()
    val EFFECT_D = "demo.EffectD(kotlin.Int,kotlin.Int)".hashCode()
  }
}
