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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * An edited effect block runs after an instant reload. Compose keeps a `LaunchedEffect` whose keys did not change,
 * block and all, so an instant reload that edited only the block would leave the old one running. With
 * `effectGroups`, each effect call runs in a call group on both bodies named by its keys and block (a hash of their
 * IR): an edited block names a new group, Compose replaces it, and the old effect is forgotten while the new one
 * starts.
 * Real Compose plugin and runtime, and the real `LaunchedEffect`/`DisposableEffect` (the call-group golden's stand-in
 * is a same-source function, so it cannot see whether the real callee is grouped).
 */
class OpStreamProducerEffectGroupsGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val annotationStub = """
    package com.skydoves.compose.hotswan.reload

    annotation class HotSwanGroupKeys(val anchors: IntArray)
  """.trimIndent()

  private val screen = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.DisposableEffect
    import androidx.compose.runtime.LaunchedEffect

    fun log(s: String) { }
    @Composable fun Leaf(text: String) { }

    @Composable fun Original(p: String) {
      LaunchedEffect(Unit) { log("v1") }
      Leaf(p)
    }

    @Composable fun Edited(p: String) {
      LaunchedEffect(Unit) { log("v2") }
      Leaf(p)
    }

    @Composable fun Shifted(p: String) {
      Leaf("a line added above")
      LaunchedEffect(Unit) { log("v1") }
      Leaf(p)
    }

    @Composable fun Reformatted(p: String) {
      LaunchedEffect(Unit) {
        log( "v1" ) // a comment and new whitespace, the same code
      }
      Leaf(p)
    }

    @Composable fun Pair(p: String) {
      LaunchedEffect(Unit) { log("a") }
      LaunchedEffect(Unit) { log("b") }
    }

    @Composable fun PairInserted(p: String) {
      LaunchedEffect(Unit) { log("z") }
      LaunchedEffect(Unit) { log("a") }
      LaunchedEffect(Unit) { log("b") }
    }

    @Composable fun Keyed(p: String) {
      LaunchedEffect("sort") { log("top") }
      LaunchedEffect("filter") { log("top") }
    }

    @Composable fun KeyedInserted(p: String) {
      LaunchedEffect("both") { log("top") }
      LaunchedEffect("sort") { log("top") }
      LaunchedEffect("filter") { log("top") }
    }

    @Composable fun Disposing(p: String) {
      DisposableEffect(p) { log("d1"); onDispose { log("d1 off") } }
    }

    @Composable fun valueWithEffect(p: String): String {
      LaunchedEffect(Unit) { log("w") }
      return p
    }
  """.trimIndent()

  private class Compiled(
    val manifest: ComposeSlotShapeOracle.Manifest,
    val anchors: Map<String, List<List<Int>>>,
  )

  private fun compiled(folder: String, options: List<String>): Compiled {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder(folder),
      moduleName = "pre-effect-groups-$folder",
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
    return Compiled(ComposeSlotShapeOracle.parseManifest(r.opStreamManifest), anchors)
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

  /** For each op of [stream] that calls [id]: the (key, object key) of the innermost group open around it, or null. */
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

  private val on = listOf("callGroups=true", "effectGroups=true")

  @Test
  fun `an edited block names a new group, a line added above or a reformat does not`() {
    val c = compiled("on", on)
    val original = groupsAround(c.stream("Original"), LAUNCHED).single()
    val edited = groupsAround(c.stream("Edited"), LAUNCHED).single()
    assertNotNull("the real LaunchedEffect runs in a group", original)
    assertNotEquals("the edited block names another group", original!!.first, edited!!.first)
    assertNotEquals("…under another object key too", original.second, edited.second)
    assertEquals("a line added above moves nothing", original, groupsAround(c.stream("Shifted"), LAUNCHED).single())
    assertEquals("nor do whitespace and a comment", original, groupsAround(c.stream("Reformatted"), LAUNCHED).single())
  }

  /** An effect added above two others leaves theirs alone: named by place, both would have been renamed and restarted. */
  @Test
  fun `an effect added beside another leaves the other's group alone`() {
    val c = compiled("pair", on)
    val pair = groupsAround(c.stream("Pair"), LAUNCHED)
    val inserted = groupsAround(c.stream("PairInserted"), LAUNCHED)
    assertEquals("two effects, two groups: $pair", 2, pair.filterNotNull().toSet().size)
    assertEquals("the added one is new, the two others keep theirs", pair, inserted.drop(1))
  }

  /**
   * Two effects running the same block under different keys. Named by their block alone, they would be told apart by
   * place, and an effect added above them would rename and restart both.
   */
  @Test
  fun `an effect added above two with the same block leaves theirs alone`() {
    val c = compiled("keyed", on)
    val keyed = groupsAround(c.stream("Keyed"), LAUNCHED)
    val inserted = groupsAround(c.stream("KeyedInserted"), LAUNCHED)
    assertEquals("two effects, two groups: $keyed", 2, keyed.filterNotNull().toSet().size)
    assertEquals("the added one is new, the two others keep theirs", keyed, inserted.drop(1))
  }

  /**
   * A resident save compiles one file against the installed klib, where another file's declarations are a library's.
   * An effect naming an object of another file must render it the same way in both builds (not
   * `CLASS IR_EXTERNAL_DECLARATION_STUB OBJECT` in one and `CLASS OBJECT` in the other), or its group takes another
   * name and the unchanged effect restarts on the first resident save. Here the same file compiles once with the
   * object's file as source and once against it as compiled classes.
   */
  @Test
  fun `an effect naming another file's object keeps its name when that file is a library`() {
    val navigation = """
      package demo

      sealed interface Screen {
        data object Home : Screen
        data object Settings : Screen
      }
    """.trimIndent()
    val probe = """
      package demo

      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.LaunchedEffect

      fun log(s: String) { }

      @Composable fun Probe(p: String) {
        LaunchedEffect(Screen.Settings) { log("probe " + Screen.Home) }
      }
    """.trimIndent()
    fun probeGroup(folder: String, sources: Map<String, String>, library: List<java.io.File>): Pair<Int, Int>? {
      val r = RealComposePreK2Compiler.compile(
        workDir = tmp.newFolder(folder),
        moduleName = "pre-effect-groups-$folder",
        sources = sources + ("GroupKeys.kt" to annotationStub),
        prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true", "memoSlots=true", "memoReinitArm=true") + on,
        jvmTargetOverride = "11",
        extraClasspath = library,
      )
      assertTrue("compile must succeed: ${r.errors}", r.exitOk)
      val stream = ComposeSlotShapeOracle.parseManifest(r.opStreamManifest).streams["demo.Probe(kotlin.String)".hashCode()]
        ?: throw AssertionError("demo.Probe has no stream")
      return groupsAround(stream, LAUNCHED).single()
    }
    val lib = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("navigation-lib"),
      moduleName = "pre-effect-groups-navigation",
      sources = mapOf("Navigation.kt" to navigation),
      prePluginOptions = listOf("enabled=false"),
      jvmTargetOverride = "11",
    )
    assertTrue("the library must compile: ${lib.errors}", lib.exitOk)
    val whole = probeGroup("probe-whole", mapOf("Probe.kt" to probe, "Navigation.kt" to navigation), emptyList())
    val unit = probeGroup("probe-unit", mapOf("Probe.kt" to probe), listOf(lib.classesDir))
    assertNotNull("the effect runs in a group", whole)
    assertEquals("the same group whether the object is source or a library", whole, unit)
  }

  @Test
  fun `the compiled body is anchored under the stream's key and object key`() {
    val c = compiled("anchors", on)
    val (key, objectKey) = groupsAround(c.stream("Original"), LAUNCHED).single()!!
    val calls = c.anchors["Original"].orEmpty().filter { it[0] == OpStreamProducer.GROUP_ANCHOR_CALL }
    assertEquals("one call anchor: ${c.anchors["Original"]}", 1, calls.size)
    val (_, start, end, anchoredObject, anchoredKey) = calls.single()
    assertEquals("""LaunchedEffect(Unit) { log("v1") }""", screen.substring(start, end))
    assertEquals(key, anchoredKey)
    assertEquals(objectKey, anchoredObject)
  }

  @Test
  fun `a DisposableEffect is grouped the same way`() {
    val c = compiled("disposable", on)
    assertNotNull(groupsAround(c.stream("Disposing"), DISPOSABLE).single())
  }

  @Test
  fun `a value composable with an effect converts exactly as before`() {
    val before = compiled("value-off", listOf("callGroups=true")).manifest.streams[VALUE_WITH_EFFECT]
    val after = compiled("value-on", on).manifest.streams[VALUE_WITH_EFFECT]
    assertEquals("same coverage", before != null, after != null)
    assertEquals("same stream", before?.ops?.toList(), after?.ops?.toList())
  }

  @Test
  fun `with the switch off the effect runs in no group, the defect`() {
    val c = compiled("off", listOf("callGroups=true"))
    assertEquals(listOf(null), groupsAround(c.stream("Original"), LAUNCHED))
    assertTrue(c.anchors["Original"].orEmpty().none { it[0] == OpStreamProducer.GROUP_ANCHOR_CALL })
  }

  private companion object {
    const val LOAD_CONST = 7
    const val START_MOVABLE = 31
    const val END_MOVABLE = 32
    val CALL_OPS = setOf(4, 9, 14)
    val LAUNCHED = "androidx.compose.runtime.LaunchedEffect(kotlin.Any,kotlin.coroutines.SuspendFunction1)".hashCode()
    val DISPOSABLE = "androidx.compose.runtime.DisposableEffect(kotlin.Any,kotlin.Function1)".hashCode()
    val VALUE_WITH_EFFECT = "demo.valueWithEffect(kotlin.String)".hashCode()
  }
}
