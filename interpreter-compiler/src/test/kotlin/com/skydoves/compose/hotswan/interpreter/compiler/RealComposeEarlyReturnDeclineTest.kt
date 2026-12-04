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
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Early-returning composables, pinned against the real Compose lowering ([RealComposeK2Compiler]) and against a
 * real headless composition.
 *
 * ### The hazard
 *
 * A guard clause (`if (items.isEmpty()) { Empty(); return }`) is ordinary Compose. Compose lowers the `return` to
 * the end calls of every scope it leaves, then the `return`: the restart close
 * `$composer.endRestartGroup()?.updateScope { ... }`, the trace end, and the end of any group the exit sits in (a
 * replace group around a branch that emits, a `key`'s movable group). [ReloadableAdapterInjector] relocates that
 * region into its baseline lambda and emits `fn`'s own close after the invoke, so:
 *
 *  - keeping the exit's close closes the group twice: `ArrayIndexOutOfBoundsException` out of recompose;
 *  - dropping the whole exit deletes the guard branch, and the shipped body loses its guard with no reload
 *    involved: [`the guard clause must still run`];
 *  - dropping the exit's end block wholesale leaves the branch's own group open: on `GuardedKeyed` and
 *    `GuardedEmits`, a crash on the first flip.
 *
 * The rewrite keeps every group end on each exit but the restart close and the trace end, so the one close after
 * the invoke is the only one on every path. An exit from inside inline content ends its groups through
 * `endToMarker` to a marker captured before the relocated region, which nothing relocates, so it stays native
 * under [AdapterSkipReasonCode.EARLY_RETURN_GROUP_EXIT] in both arms. `-Dhotswan.test.earlyReturnAdmission=false`
 * declines every early return (the OFF arm).
 */
class RealComposeEarlyReturnDeclineTest {
  private companion object {
    /** `ReloadableAdapterInjector`'s early-return admission override (a private constant there, mirrored here). */
    const val EARLY_RETURN_ADMISSION_PROPERTY = "hotswan.test.earlyReturnAdmission"
  }

  @get:Rule val tmp = TemporaryFolder()

  private val fileName = "Screen.kt"

  private val fixture = """
    package demo

    import androidx.compose.runtime.Applier
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composition
    import androidx.compose.runtime.ControlledComposition
    import androidx.compose.runtime.Recomposer
    import androidx.compose.runtime.currentComposer
    import androidx.compose.runtime.tooling.CompositionData
    import kotlin.coroutines.EmptyCoroutineContext

    // A stable `toString` so the rendered sequence can be pinned as a literal.
    object Mod { override fun toString(): String = "M" }
    object Sink { @JvmField val log: ArrayList<String> = ArrayList() }

    // The everyday search-results shape: a guard clause, no defaults at all.
    @Composable fun Guarded(items: List<String>) {
      if (items.isEmpty()) { Sink.log.add("EMPTY"); return }
      Sink.log.add("FULL:" + items.size)
    }

    // The same guard clause PLUS a purely static default. It must not be filed under
    // SLOT_WRITING_DEFAULT: `= Mod` writes no slot whatsoever.
    @Composable fun GuardedDefaulted(items: List<String>, m: Mod = Mod) {
      if (items.isEmpty()) { Sink.log.add("EMPTY2" + m); return }
      Sink.log.add("FULL2:" + items.size)
    }

    // CONTROL: same body, expressed WITHOUT an early return. Compose emits one exit cleanup, so this one
    // must keep the adapter shell — otherwise the gate would have disabled adaptation wholesale.
    @Composable fun Unguarded(items: List<String>) {
      if (items.isEmpty()) Sink.log.add("EMPTY3") else Sink.log.add("FULL3:" + items.size)
    }

    // A guard that reads STATE, so flipping it recomposes this composable through its OWN restart scope,
    // the scope the early exit registers with the close the rewrite removes.
    @Composable fun GuardedReads(flag: androidx.compose.runtime.State<Boolean>) {
      if (flag.value) { Sink.log.add("EARLY"); return }
      Sink.log.add("NORMAL")
    }

    // The two slotted-defaults relocation paths, each with a guard clause: a `@Composable`-valued default
    // opens a `startDefaults()` group, and `= remember { … }` writes a slot without one.
    val LocalTag = androidx.compose.runtime.staticCompositionLocalOf { "T" }
    @Composable fun GuardedSlotted(items: List<String>, tag: String = LocalTag.current) {
      if (items.isEmpty()) { Sink.log.add("EMPTY4" + tag); return }
      Sink.log.add("FULL4:" + items.size + tag)
    }
    class Box(val v: String)
    @Composable fun GuardedRemembered(items: List<String>, box: Box = androidx.compose.runtime.remember { Box("R") }) {
      if (items.isEmpty()) { Sink.log.add("EMPTY5" + box.v); return }
      Sink.log.add("FULL5:" + items.size + box.v)
    }

    // Exits that leave a group of their OWN on the way out, from inside an inline composable's content and
    // from inside `key`: Compose ends those groups at the exit too, and only the restart group's close may go.
    @Composable inline fun Wrap(content: @Composable () -> Unit) { Sink.log.add("<"); content(); Sink.log.add(">") }
    @Composable fun GuardedInline(flag: androidx.compose.runtime.State<Boolean>) {
      Wrap {
        if (flag.value) { Sink.log.add("IN-EARLY"); return }
        Sink.log.add("IN-NORMAL")
      }
      Sink.log.add("AFTER")
    }
    // The same inline-content exit on a NON-skippable body, whose marker local lands INSIDE the relocated region.
    @androidx.compose.runtime.NonSkippableComposable
    @Composable fun GuardedInlineNS(flag: androidx.compose.runtime.State<Boolean>) {
      Wrap {
        if (flag.value) { Sink.log.add("NS-EARLY"); return }
        Sink.log.add("NS-NORMAL")
      }
      Sink.log.add("NS-AFTER")
    }

    // The everyday guard: emit something, then return.
    @Composable fun Child(tag: String) { Sink.log.add(tag) }
    @Composable fun GuardedEmits(items: List<String>) {
      if (items.isEmpty()) { Child("E6"); return }
      Child("F6:" + items.size)
    }

    // CONTROL for `GuardedInline`: the same inline content with no early return.
    @Composable fun UnguardedInline(flag: androidx.compose.runtime.State<Boolean>) {
      Wrap {
        if (flag.value) Sink.log.add("IN-EARLY") else Sink.log.add("IN-NORMAL")
      }
      Sink.log.add("AFTER")
    }
    @Composable fun GuardedKeyed(flag: androidx.compose.runtime.State<Boolean>) {
      androidx.compose.runtime.key(1) {
        if (flag.value) { Sink.log.add("K-EARLY"); return }
        Sink.log.add("K-NORMAL")
      }
      Sink.log.add("K-AFTER")
    }

    @Composable fun Root() {
      Guarded(emptyList())
      Guarded(listOf("a"))
      GuardedDefaulted(emptyList())
      GuardedDefaulted(listOf("a", "b"))
      Unguarded(emptyList())
      Unguarded(listOf("a", "b", "c"))
    }

    class UnitApplier : Applier<Unit> {
      override val current: Unit get() = Unit
      override fun down(node: Unit) {}
      override fun up() {}
      override fun insertTopDown(index: Int, instance: Unit) {}
      override fun insertBottomUp(index: Int, instance: Unit) {}
      override fun remove(index: Int, count: Int) {}
      override fun move(from: Int, to: Int, count: Int) {}
      override fun clear() {}
    }

    // A headless REAL-Compose composition, in the FIXTURE because only the fixture compiles against the
    // real `androidx.compose.runtime`; the test drives it reflectively through the child class loader.
    // One slot table, the guard flipped both ways: a second close on either path corrupts it.
    object Flip {
      fun run() {
        Sink.log.clear()
        val items = androidx.compose.runtime.mutableStateOf(emptyList<String>())
        val flag = androidx.compose.runtime.mutableStateOf(true)
        val c = Composition(UnitApplier(), Recomposer(EmptyCoroutineContext)) as ControlledComposition
        c.setContent {
          Guarded(items.value)
          GuardedReads(flag)
        }
        val steps = listOf(listOf("x") to false, emptyList<String>() to true, listOf("a", "b") to false)
        for ((nextItems, nextFlag) in steps) {
          items.value = nextItems
          flag.value = nextFlag
          // Commit the writes, then recompose every scope: without a running Recomposer nothing records the
          // modification, and `invalidateAll` also invalidates `GuardedReads`'s own scope, the one under test.
          androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
          c.invalidateAll()
          if (c.recompose()) c.applyChanges()
        }
        c.dispose()
      }
    }

    // The shapes above in one slot table, each guard flipped both ways.
    object Shapes {
      fun run() {
        Sink.log.clear()
        val items = androidx.compose.runtime.mutableStateOf(emptyList<String>())
        val flag = androidx.compose.runtime.mutableStateOf(true)
        val c = Composition(UnitApplier(), Recomposer(EmptyCoroutineContext)) as ControlledComposition
        c.setContent {
          GuardedSlotted(items.value)
          GuardedRemembered(items.value)
          GuardedInline(flag)
          GuardedKeyed(flag)
          GuardedEmits(items.value)
          GuardedInlineNS(flag)
        }
        val steps = listOf(listOf("x") to false, emptyList<String>() to true, listOf("a", "b") to false)
        for ((nextItems, nextFlag) in steps) {
          items.value = nextItems
          flag.value = nextFlag
          androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
          c.invalidateAll()
          if (c.recompose()) c.applyChanges()
        }
        c.dispose()
      }
    }

    object Harness {
      @JvmField var data: CompositionData? = null

      fun run() {
        Sink.log.clear()
        val c = Composition(UnitApplier(), Recomposer(EmptyCoroutineContext)) as ControlledComposition
        c.setContent {
          data = currentComposer.compositionData
          Root()
        }
        c.dispose()
      }
    }
  """

  /** Compile [fixture] with the adapter pass on or off. */
  private fun compile(tag: String, hotswan: Boolean, earlyReturnAdmission: Boolean? = null): RealComposeK2Compiler.Result {
    // The compile runs in this JVM, so the adapter's system-property override applies for exactly its duration.
    val prior = System.getProperty(EARLY_RETURN_ADMISSION_PROPERTY)
    earlyReturnAdmission?.let { System.setProperty(EARLY_RETURN_ADMISSION_PROPERTY, it.toString()) }
    return try {
      compileWithPlugin(tag, hotswan)
    } finally {
      if (prior == null) System.clearProperty(EARLY_RETURN_ADMISSION_PROPERTY) else System.setProperty(EARLY_RETURN_ADMISSION_PROPERTY, prior)
    }
  }

  private fun compileWithPlugin(tag: String, hotswan: Boolean): RealComposeK2Compiler.Result {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("earlyreturn-$tag"),
      moduleName = "earlyreturn$tag",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (fileName to fixture),
      hotswanPluginOptions = if (hotswan) listOf("reloadAdapterBlanket=true") else emptyList(),
      jvmTarget = "11",
    )
    assertTrue("$tag compile must succeed: ${r.errors}", r.exitOk)
    return r
  }

  /** `Sink.log` after one settled composition of `Root()` in [r]'s own child class loader. */
  private fun render(r: RealComposeK2Compiler.Result, harnessClass: String = "demo.Harness"): List<String> {
    val loader = RealComposeK2Compiler.classLoaderFor(r)
    val harness = loader.loadClass(harnessClass)
    harness.getMethod("run").invoke(harness.getField("INSTANCE").get(null))
    val sink = loader.loadClass("demo.Sink")
    @Suppress("UNCHECKED_CAST")
    return (sink.getField("log").get(sink.getField("INSTANCE").get(null)) as ArrayList<String>).toList()
  }

  @Test fun `the guard clause must still run`() {
    val plain = compile("off", hotswan = false)
    val adapted = compile("on", hotswan = true)

    // Anti-vacuity: the adapter pass must actually have run on this fixture, or "renders the same" is the
    // trivially-true statement that two hotswan-free compiles agree.
    assertTrue(
      "the adapter pass must have adapted SOMETHING here (`Root`/`Unguarded`), or this test compares two " +
        "un-adapted builds. Plugin log was:\n" + adapted.pluginLog.joinToString("\n"),
      adapted.pluginLog.any { "generated reloadable adapter for `demo.Unguarded`" in it },
    )
    // ...and the early-returning composables are adapted too, so the render below exercises the rewritten exits
    // rather than a native body.
    for (subject in listOf("Guarded", "GuardedDefaulted")) {
      assertTrue(
        "`demo.$subject` must be ADAPTED now. Plugin log was:\n" + adapted.pluginLog.joinToString("\n"),
        adapted.pluginLog.any { "generated reloadable adapter for `demo.$subject`" in it },
      )
    }

    assertEquals(
      "an adapted build must render EXACTLY what the hotswan-free build renders. Before the early-return " +
        "decline, `Guarded(emptyList())` rendered `FULL:0` here instead of `EMPTY`: the baseline " +
        "extraction had deleted the whole guard-clause branch, so the SHIPPED body lost it — no reload " +
        "involved.",
      plainRenderExpectation,
      render(adapted),
    )
    // ...and the control build really does produce that sequence (a hand-written literal that silently drifted
    // from Compose would make the assertion above meaningless).
    assertEquals(
      "the hotswan-free build must render the pinned control sequence",
      plainRenderExpectation,
      render(plain),
    )
  }

  /**
   * Pinned as a literal, never by re-reading the fixture: this is the sequence the guard clauses produce, and a
   * test that derived it from the same machinery it protects could not fail.
   */
  private val plainRenderExpectation = listOf(
    "EMPTY",
    "FULL:1",
    "EMPTY2M",
    "FULL2:2",
    "EMPTY3",
    "FULL3:3",
  )

  @Test fun `OFF ARM - an early-returning composable declines under its own census code and is left byte-identical`() {
    val adapted = compile("census", hotswan = true, earlyReturnAdmission = false)
    val plain = compile("censusoff", hotswan = false)

    // ── Premise. The gate exists because Compose emits a second `endRestartGroup` inside the region the adapter
    //    relocates. If that ever stops being true the gate is redundant, not wrong: fail loudly.
    val bClass = requireNotNull(plain.bytesOf("demo/ScreenKt")) { "no demo/ScreenKt in control output" }
    for (subject in listOf("Guarded", "GuardedDefaulted")) {
      val closes = callsOf(composableMethodOf(bClass, subject)).count { it.endsWith(".endRestartGroup") }
      assertEquals(
        "PREMISE: `$subject`'s native lowering must carry TWO `endRestartGroup` closes (the early exit's " +
          "and the function's) — that second one, inside the relocated region, is the whole hazard",
        2,
        closes,
      )
    }
    assertEquals(
      "PREMISE: the CONTROL `Unguarded` must carry exactly ONE close, or it is not a control",
      1,
      callsOf(composableMethodOf(bClass, "Unguarded")).count { it.endsWith(".endRestartGroup") },
    )

    // ── (1) Decline, named in the exclusions sidecar, so the iOS pre-gate routes the edit to the warm-restart path.
    val exclusions = File(adapted.moduleBuildDir, AdapterSubjectsManifestWriter.EXCLUSIONS_RELATIVE_PATH)
      .takeIf { it.exists() }?.readText() ?: ""
    val reasons = exclusionReasonsIn(exclusions)
    for (subject in listOf("Guarded", "GuardedDefaulted")) {
      assertEquals(
        "`demo.$subject` must be recorded under EARLY_RETURN_GROUP_EXIT — a decline the sidecar does not " +
          "name is a silent one, and naming it SLOT_WRITING_DEFAULT (wrong for `GuardedDefaulted`, whose " +
          "`= Mod` default writes no slot at all) sends the next reader after the wrong wall:\n" +
          exclusions,
        "EARLY_RETURN_GROUP_EXIT",
        reasons["demo.$subject"],
      )
    }

    // ── (2) "Left native" in its strongest form: the whole instruction stream equals the hotswan-free one.
    val aClass = requireNotNull(adapted.bytesOf("demo/ScreenKt")) { "no demo/ScreenKt in adapted output" }
    for (subject in listOf("Guarded", "GuardedDefaulted")) {
      val calls = callsOf(composableMethodOf(aClass, subject))
      assertTrue(
        "`$subject` must carry NO adapter shell (no blockFor / recordComposition); calls = $calls",
        calls.none { it.endsWith(".blockFor") || it.endsWith(".recordComposition") },
      )
      assertEquals(
        "`$subject`: with the early-return decline, the hotswan-compiled method's call stream must equal " +
          "the hotswan-free Compose lowering's",
        callsOf(composableMethodOf(bClass, subject)),
        calls,
      )
    }

    // ── (3) Anti-over-decline. The same body without the early return must keep the shell.
    assertTrue(
      "`demo.Unguarded` has one exit cleanup and must still be adapted — otherwise this gate would have " +
        "disabled adaptation for ordinary bodies. Plugin log was:\n" + adapted.pluginLog.joinToString("\n"),
      adapted.pluginLog.any { "generated reloadable adapter for `demo.Unguarded`" in it },
    )
    assertTrue(
      "`demo.Unguarded` must carry the adapter shell",
      callsOf(composableMethodOf(aClass, "Unguarded")).any { it.endsWith(".blockFor") },
    )
  }

  @Test fun `ON ARM - an early-returning composable is adapted, with one group close on every path`() {
    val adapted = compile("a3shape", hotswan = true)
    val aClass = requireNotNull(adapted.bytesOf("demo/ScreenKt")) { "no demo/ScreenKt in adapted output" }
    for (subject in listOf("Guarded", "GuardedDefaulted")) {
      val calls = callsOf(composableMethodOf(aClass, subject))
      assertTrue("`$subject` must carry the adapter shell; calls = $calls", calls.any { it.endsWith(".blockFor") })
      // The early exit's close lives in the relocated region, i.e. in the baseline lambda, not in the shell: a count
      // over the shell alone stays green with the rewrite disabled. So count every method the subject's body can
      // land in, and refuse to pass unless the relocated body was actually found.
      val methods = subjectMethods(adapted, subject)
      assertTrue(
        "`$subject`: the relocated body must be found in a method other than the shell, or this count sees " +
          "nothing; found ${methods.keys}",
        methods.size >= 2,
      )
      // ...and the guard itself must survive: with the rewrite off, the trace-marker strip deletes the whole guard
      // branch (and its close with it), so a close count alone reads 1 over a body that lost its early return.
      assertTrue(
        "`$subject`'s guard clause (`items.isEmpty()`) must survive in the adapted body; per method = " +
          methods.mapValues { (_, c) -> c.count { it.endsWith("java/util/List.isEmpty") } },
        methods.values.any { c -> c.any { it.endsWith("java/util/List.isEmpty") } },
      )
      assertEquals(
        "`$subject` must close its restart group exactly ONCE across the shell and its relocated body: the early " +
          "exit's own close was the double-close hazard, and the splice's close after the invoke is the one that " +
          "remains; per method = ${methods.mapValues { (_, c) -> c.count { it.endsWith(".endRestartGroup") } }}",
        1,
        methods.values.sumOf { c -> c.count { it.endsWith(".endRestartGroup") } },
      )
    }
    val exclusions = File(adapted.moduleBuildDir, AdapterSubjectsManifestWriter.EXCLUSIONS_RELATIVE_PATH)
      .takeIf { it.exists() }?.readText() ?: ""
    val reasons = exclusionReasonsIn(exclusions)
    for (subject in listOf("Guarded", "GuardedDefaulted")) {
      assertEquals("`demo.$subject` must no longer be excluded:\n$exclusions", null, reasons["demo.$subject"])
    }
  }

  @Test fun `ON ARM - the guard flips both ways in one slot table, through the parent and through its own scope`() {
    val plain = compile("flipoff", hotswan = false)
    val adapted = compile("flipon", hotswan = true)
    // Pinned as a literal (never derived from the machinery under test): the initial composition, then three
    // recompositions. `GuardedReads` re-runs only through its own restart scope, which the early exit registers with
    // the close the rewrite removes; a scope lost on that path would leave it stale.
    val expected = listOf("EMPTY", "EARLY", "FULL:1", "NORMAL", "EMPTY", "EARLY", "FULL:2", "NORMAL")
    assertEquals("the hotswan-free build must render the pinned sequence", expected, render(plain, "demo.Flip"))
    assertEquals(
      "the adapted build must render the same sequence, with no slot-table error on any of the flips",
      expected,
      render(adapted, "demo.Flip"),
    )
  }

  @Test fun `ON ARM - every relocation path and exit shape flips both ways, and inline-content exits decline by name`() {
    val plain = compile("shapesoff", hotswan = false)
    val adapted = compile("shapeson", hotswan = true)
    val subjects = listOf("GuardedSlotted", "GuardedRemembered", "GuardedKeyed", "GuardedEmits")
    val bClass = requireNotNull(plain.bytesOf("demo/ScreenKt")) { "no demo/ScreenKt in control output" }
    // Premise: `key` really does end a group of its own on the exit path, beside the restart close, or the
    // `GuardedKeyed` row does not exercise that.
    val keyedCalls = callsOf(composableMethodOf(bClass, "GuardedKeyed"))
    assertTrue(
      "PREMISE: `GuardedKeyed`'s native lowering must end its `key` group on both paths; calls = $keyedCalls",
      keyedCalls.count { it.endsWith(".endMovableGroup") } >= 2,
    )
    // An exit from inline content ends its groups through `endToMarker` to a marker captured before the relocated
    // region, which the rewrite does not model: it must decline under its own code, not by accident, on a
    // skippable and on a non-skippable body. The control shows inline content itself adapts.
    for (s in listOf("GuardedInline", "GuardedInlineNS")) {
      val inlineCalls = callsOf(composableMethodOf(bClass, s))
      assertTrue(
        "PREMISE: `$s`'s exit must end its inline group through `endToMarker`; calls = $inlineCalls",
        inlineCalls.any { it.endsWith(".endToMarker") },
      )
    }
    assertTrue(
      "the control `UnguardedInline` must be adapted",
      adapted.pluginLog.any { "generated reloadable adapter for `demo.UnguardedInline`" in it },
    )
    val exclusions = File(adapted.moduleBuildDir, AdapterSubjectsManifestWriter.EXCLUSIONS_RELATIVE_PATH)
      .takeIf { it.exists() }?.readText() ?: ""
    for (s in listOf("GuardedInline", "GuardedInlineNS")) {
      assertEquals(
        "`demo.$s` must be declined under EARLY_RETURN_GROUP_EXIT:\n$exclusions",
        "EARLY_RETURN_GROUP_EXIT",
        exclusionReasonsIn(exclusions)["demo.$s"],
      )
    }
    for (subject in subjects) {
      assertTrue(
        "`demo.$subject` must be ADAPTED, or its row proves nothing about its path. Plugin log was:\n" +
          adapted.pluginLog.joinToString("\n"),
        adapted.pluginLog.any { "generated reloadable adapter for `demo.$subject`" in it },
      )
      val methods = subjectMethods(adapted, subject)
      assertEquals(
        "`$subject` must close its restart group exactly ONCE across the shell and its relocated body; per " +
          "method = ${methods.mapValues { (_, c) -> c.count { it.endsWith(".endRestartGroup") } }}",
        1,
        methods.values.sumOf { c -> c.count { it.endsWith(".endRestartGroup") } },
      )
    }
    // Pinned as a literal: the initial composition, then three recompositions with both guards flipped.
    val expected = listOf(
      "EMPTY4T", "EMPTY5R", "<", "IN-EARLY", "K-EARLY", "E6", "<", "NS-EARLY",
      "FULL4:1T", "FULL5:1R", "<", "IN-NORMAL", ">", "AFTER", "K-NORMAL", "K-AFTER", "F6:1", "<", "NS-NORMAL", ">", "NS-AFTER",
      "EMPTY4T", "EMPTY5R", "<", "IN-EARLY", "K-EARLY", "E6", "<", "NS-EARLY",
      "FULL4:2T", "FULL5:2R", "<", "IN-NORMAL", ">", "AFTER", "K-NORMAL", "K-AFTER", "F6:2", "<", "NS-NORMAL", ">", "NS-AFTER",
    )
    assertEquals("the hotswan-free build must render the pinned sequence", expected, render(plain, "demo.Shapes"))
    assertEquals(
      "the adapted build must render the same sequence, with no slot-table error on any of the flips",
      expected,
      render(adapted, "demo.Shapes"),
    )
  }

  /** `fqName` to `reason` for every record in an `op-stream-adapter-exclusions.json` payload. */
  private fun exclusionReasonsIn(json: String): Map<String, String> =
    Regex("\"fqName\": \"([^\"]+)\",\\s*\\n\\s*\"reason\": \"([^\"]+)\"")
      .findAll(json).associate { it.groupValues[1] to it.groupValues[2] }

  /** The one non-synthetic Compose-lowered method named [name] (its descriptor carries a `Composer`). */
  private fun composableMethodOf(classBytes: ByteArray, name: String): MethodNode {
    val node = ClassNode()
    ClassReader(classBytes).accept(node, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    return node.methods.single { it.name == name && "Landroidx/compose/runtime/Composer;" in it.desc }
  }

  /**
   * Every method `demo.<subject>`'s body can land in: the shell `ScreenKt.<subject>` and anything emitted for its
   * lambdas (`ScreenKt$<subject>$...` classes, `ScreenKt.<subject>$...` methods). Keyed `owner.name` to its calls.
   */
  private fun subjectMethods(r: RealComposeK2Compiler.Result, subject: String): Map<String, List<String>> {
    val out = LinkedHashMap<String, List<String>>()
    for (internal in r.emittedClassInternalNames()) {
      val ownClass = internal.startsWith("demo/ScreenKt\$$subject\$")
      if (internal != "demo/ScreenKt" && !ownClass) continue
      val node = ClassNode()
      ClassReader(requireNotNull(r.bytesOf(internal))).accept(node, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
      for (m in node.methods) {
        val mine = ownClass || m.name == subject || m.name.startsWith("$subject\$")
        if (mine && (m.name != subject || "Landroidx/compose/runtime/Composer;" in m.desc)) out["$internal.${m.name}${m.desc}"] = callsOf(m)
      }
    }
    return out
  }

  /** `owner.name` for every call [m] makes, in instruction order. */
  private fun callsOf(m: MethodNode): List<String> =
    m.instructions.filterIsInstance<MethodInsnNode>().map { "${it.owner}.${it.name}" }
}
