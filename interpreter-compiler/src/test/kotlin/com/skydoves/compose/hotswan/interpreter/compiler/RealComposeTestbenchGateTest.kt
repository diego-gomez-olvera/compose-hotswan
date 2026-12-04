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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The half of the testbench gate that `:testbench` cannot hold: a real compile, a real adapter and a real
 * install, judged by the same oracles.
 *
 * `:testbench` never loads the hotswan plugin (the harness is the host of a reload, never its subject), so
 * it has no plugin log to read and no adapted body to install. Here the fixture is compiled with both
 * plugins in production pipeline order, its bodies are adapted, the delta entry publishes them, and one
 * body is swapped for another under the subject's own funKey.
 *
 * Three things are asserted that cannot be asserted anywhere else:
 * 1. the compile produced adapted output (the per-adapter plugin log line, per subject);
 * 2. the adapted shell is what composed (`HotSwanBlocks.recorded` is non-empty after composition). "The
 *    adapter was emitted" and "the adapter is what ran" are different claims, and only the second one
 *    licenses the rest of the file;
 * 3. a cross-module top-level `val` resolves across a real module boundary as a facade read, not a folded
 *    constant. Delivering that class is a Gradle task-graph concern no headless host can prove.
 *
 * The oracles then judge three cycles: one that installs nothing (the negative control), one that installs
 * a correct new body, and one that installs a body with identical output but a different composition
 * shape, which on a device surfaces as an unrecoverable start/end group imbalance.
 */
class RealComposeTestbenchGateTest {
  private companion object {
    /** The injector's unstatic-changed kill switch (a private constant there, mirrored here). */
    const val UNSTATIC_PROPERTY = "hotswan.test.unstaticChanged"
  }

  @get:Rule val tmp = TemporaryFolder()

  private val screenContract = "demo.Screen(kotlin.Int)"
  private val screenV2Contract = "demo.ScreenV2(kotlin.Int)"
  private val screenBrokenContract = "demo.ScreenBroken(kotlin.Int)"
  private val screenTrappedContract = "demo.ScreenTrapped(kotlin.Int)"
  private val rowContract = "demo.Row(kotlin.String,kotlin.String)"

  /**
   * The fixture. Its composition host is `:testbench`'s `Harness` and its emitter is `:testbench`'s
   * `Node`, so this string only names fixture-local declarations.
   */
  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.remember
    import com.skydoves.compose.hotswan.reload.HotSwanBlocks
    import com.skydoves.compose.hotswan.testbench.Harness as ComposeHarness
    import com.skydoves.compose.hotswan.testbench.Mark
    import com.skydoves.compose.hotswan.testbench.Node
    import com.skydoves.compose.hotswan.testbench.Work
    import com.skydoves.compose.hotswan.testbench.fixture.fixtureBuildLabel

    object Sink { @JvmField var line: String = "" }

    @Composable fun Row(id: String, label: String) {
      Node("Row", mapOf("id" to id, "label" to label))
    }

    /** A group that emits nothing. Its only job is to be able to appear. */
    @Composable fun Helper() {
      remember { Any() }
    }

    // THE RELOAD SUBJECT. It reads the CROSS-MODULE top-level `val` from the
    // `:testbench` jar, which for this compile is a genuinely separate module on a real classpath.
    //
    // `variant` is not decoration: with the outer `Node(...)` call
    // taking IDENTICAL arguments in both bodies, Compose SKIPS it — a non-capturing `@Composable` lambda
    // is hoisted to a `ComposableSingletons` field and passed with STATIC `${'$'}changed` bits, so the
    // wrapper's skip check never compares the new singleton against the old one and the reloaded content
    // is never invoked. `variant` is what makes this body's own arguments differ. See the test
    // `a body-block swap alone cannot reach content behind an unchanged skippable wrapper`.
    @Composable fun Screen(seed: Int) {
      Sink.line = "v1|" + fixtureBuildLabel + "|" + seed
      Node("Screen", mapOf("build" to fixtureBuildLabel, "variant" to "v1")) {
        Row("a", "Alpha")
        Row("b", "Bravo")
      }
    }

    // The body after a save: same shape, different text. A CORRECT reload.
    @Composable fun ScreenV2(seed: Int) {
      Sink.line = "v2|" + fixtureBuildLabel + "|" + seed
      Node("Screen", mapOf("build" to fixtureBuildLabel, "variant" to "v2")) {
        Row("a", "ALPHA")
        Row("b", "BRAVO")
      }
    }

    // A DELIBERATELY BROKEN body: byte-identical output, DIFFERENT composition shape. A screenshot of
    // this reload is a screenshot of a working one. The extra group sits at the BODY's top level, so it
    // is reached without disturbing the wrapper's arguments.
    @Composable fun ScreenBroken(seed: Int) {
      Sink.line = "v1|" + fixtureBuildLabel + "|" + seed
      Helper()
      Node("Screen", mapOf("build" to fixtureBuildLabel, "variant" to "v1")) {
        Row("a", "Alpha")
        Row("b", "Bravo")
      }
    }

    // The same edit as ScreenV2, but with the change trapped INSIDE the wrapper's content lambda while
    // the wrapper's own arguments stay identical. Nothing about this body can reflect from a block swap.
    @Composable fun ScreenTrapped(seed: Int) {
      Sink.line = "trapped|" + fixtureBuildLabel + "|" + seed
      Node("Screen", mapOf("build" to fixtureBuildLabel, "variant" to "v1")) {
        Row("a", "TRAPPED")
        Row("b", "TRAPPED")
      }
    }

    @Composable fun Root() {
      Node("Root") { Screen(1) }
    }

    // The fixture-side shim over the extracted harness. It hands the ORACLES back as primitives and
    // Strings because the test drives everything reflectively through a child loader — a `Work` cannot
    // cross that boundary, but its verdict can.
    object Harness {
      private val harness = ComposeHarness(render = { Sink.line }) { Root() }
      private var mark: Mark? = null
      private var work: Work? = null

      @JvmField val pumpLog: List<String> = harness.pumpLog

      fun start() {
        harness.start()
      }

      /** Freeze every oracle's "before" reading. */
      fun mark() {
        mark = harness.mark()
      }

      /** Settle, then spend the mark. Returns the pumps spent. */
      fun measure(): Int {
        val pumps = harness.settle()
        work = harness.workSince(mark!!)
        return pumps
      }

      /** A push arriving: the block installed at [from] is published under the subject key [to]. */
      fun crossInstall(from: Int, to: Int) {
        val block = HotSwanBlocks.installed[from] ?: error("nothing installed at " + from)
        HotSwanBlocks.installBlock(to, block)
      }

      fun treeDump(): String = harness.treeDump()
      fun report(): String = work!!.report()
      fun happened(): Boolean = work!!.happened
      fun treeChanges(): List<String> = work!!.tree.changes
      fun groupDelta(): Int = work!!.groups.delta
      fun stateReplaced(): Int = work!!.state.replaced.size
      fun stateRemoved(): Int = work!!.state.removed.size
      fun renderedBefore(): String = work!!.renderedBefore
      fun renderedAfter(): String = work!!.renderedAfter

      /**
       * The subject keys whose ADAPTER SHELL actually ran. `recordComposition` is emitted at the top of
       * every shell, so an empty list means the composition ran the compiled bodies and every claim in
       * this file about a reload would be about nothing.
       */
      fun shellsThatRan(): List<Int> = HotSwanBlocks.recorded.toList()

      fun dispose() {
        harness.dispose()
      }
    }
  """

  private val testbench = RealComposeK2Compiler.testbenchJars()

  /** [unstatic] false compiles with the unstatic kill switch off, in this JVM, for the compile's duration. */
  private fun compile(tag: String, unstatic: Boolean = true): RealComposeK2Compiler.Result {
    val prior = System.getProperty(UNSTATIC_PROPERTY)
    if (!unstatic) System.setProperty(UNSTATIC_PROPERTY, "false")
    try {
      return compileWith(tag)
    } finally {
      if (prior == null) System.clearProperty(UNSTATIC_PROPERTY) else System.setProperty(UNSTATIC_PROPERTY, prior)
    }
  }

  private fun compileWith(tag: String): RealComposeK2Compiler.Result = RealComposeK2Compiler.compile(
    workDir = tmp.newFolder("testbench-gate-$tag"),
    moduleName = "testbenchgate$tag",
    sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to fixture),
    hotswanPluginOptions = listOf(
      "reloadAdapterBlanket=true",
      "deltaInstallDecls=$screenV2Contract;$screenBrokenContract;$screenTrappedContract",
    ),
    // The fixture inlines `remember` from the shipped (JVM-11) Compose runtime.
    jvmTarget = "11",
    extraClasspath = testbench,
  )

  /** The tree the compiled bodies produce. Every cycle below starts from exactly this. */
  private val compiledTree =
    """
    Root
      Screen(build="testbench-fixture", variant="v1")
        Row(id="a", label="Alpha")
        Row(id="b", label="Bravo")
    """.trimIndent()

  // ── Anti-vacuity ─────────────────────────────────────────────────────────────────────────────────

  /**
   * The check that licenses every other assertion in this file.
   *
   * A suite that passes because nothing was instrumented is the worst possible green: drop the plugin
   * option or lose the pipeline order, and every "the reload applied" assertion below keeps passing against
   * a composition that was never adapted. So the adapter is asserted twice, once as emitted (the plugin
   * log) and once as run (the shell's own `recordComposition` call).
   */
  @Test fun `the compile produced adapted output and the adapted shell is what composed`() {
    val r = compile("vacuity")
    assertEquals("compile must succeed: ${r.errors}", emptyList<String>(), r.errors)

    for (name in listOf("Screen", "ScreenV2", "ScreenBroken", "ScreenTrapped", "Row", "Root")) {
      assertTrue(
        "`demo.$name` must be ADAPTED or this whole file proves nothing; adapter lines were:\n" +
          r.pluginLog.filter { "reloadable adapter for" in it }.joinToString("\n"),
        r.pluginLog.any { "generated reloadable adapter for `demo.$name` (funKey=" in it },
      )
    }

    val loader = RealComposeK2Compiler.classLoaderFor(r, extraClasspath = testbench)
    assertEquals(
      "…and the delta entry must publish EVERY carried body. A zero here would make every install " +
        "below a no-op that still reports success.",
      3,
      invokeEntry(r, loader),
    )

    val harness = loader.loadClass("demo.Harness")
    val instance = harness.getField("INSTANCE").get(null)
    harness.getMethod("start").invoke(instance)

    assertEquals(
      "the composition must be the fixture's, not an empty one",
      compiledTree,
      harness.getMethod("treeDump").invoke(instance),
    )
    assertTrue(
      "…and the ADAPTED SHELL must be what ran. `recordComposition` is emitted at the top of every " +
        "shell, so an empty list here means the composition ran the compiled bodies and every " +
        "\"the reload applied\" assertion in this file would be about nothing. shells = " +
        shellsThatRan(harness, instance),
      shellsThatRan(harness, instance).contains(screenContract.hashCode()),
    )
    harness.getMethod("dispose").invoke(instance)
  }

  /**
   * A cross-module top-level `val`, across a real module boundary. The fixture is its own compilation and
   * `:testbench` is a jar on its classpath, so `fixtureBuildLabel` is a genuine cross-module read of a file
   * facade (the `<File>Kt` class a push has to carry).
   *
   * Delivery is a Gradle task-graph concern a headless host cannot prove. What this pins is that the read
   * is real: the facade class exists in the other module, the value comes back through its getter, and it
   * reaches the composed tree.
   */
  @Test fun `a cross-module top-level val is read from the other module's facade and reaches the tree`() {
    val r = compile("crossmodule")
    assertEquals("compile must succeed: ${r.errors}", emptyList<String>(), r.errors)

    assertTrue(
      "arrange: the facade must NOT be part of this compile — that is what makes the read cross-module. " +
        "emitted = ${r.emittedClassInternalNames()}",
      r.emittedClassInternalNames().none { "FixtureTokensKt" in it },
    )

    val loader = RealComposeK2Compiler.classLoaderFor(r, extraClasspath = testbench)
    val facade = loader.loadClass("com.skydoves.compose.hotswan.testbench.fixture.FixtureTokensKt")
    assertEquals(
      "a `val` is read through its getter at run time. A `const val` would be folded into this fixture's " +
        "constant pool, and the caller would keep the old value however the new one arrived — a " +
        "different defect with a different fix.",
      "testbench-fixture",
      facade.getMethod("getFixtureBuildLabel").invoke(null),
    )

    val harness = loader.loadClass("demo.Harness")
    val instance = harness.getField("INSTANCE").get(null)
    harness.getMethod("start").invoke(instance)
    assertEquals(compiledTree, harness.getMethod("treeDump").invoke(instance))
    harness.getMethod("dispose").invoke(instance)
  }

  // ── Negative control ─────────────────────────────────────────────────────────────────────────────

  /**
   * A cycle that pushes nothing must report "no change". The whole adapter machinery is live: the shells
   * run, consult `blockFor`, find nothing installed for the subject and fall through to the compiled body.
   * Every oracle must be silent about that.
   */
  @Test fun `a cycle that installs nothing reports no change`() {
    val r = compile("negative")
    assertEquals("compile must succeed: ${r.errors}", emptyList<String>(), r.errors)
    val loader = RealComposeK2Compiler.classLoaderFor(r, extraClasspath = testbench)
    assertEquals("arrange: the entry must have published every carried body", 3, invokeEntry(r, loader))

    val harness = loader.loadClass("demo.Harness")
    val instance = harness.getField("INSTANCE").get(null)
    harness.getMethod("start").invoke(instance)

    // ...and then nothing is published under the subject's key. The entry above installed `ScreenV2` and
    // `ScreenBroken` under their own keys, which no shell in this composition consults.
    harness.getMethod("mark").invoke(instance)
    val pumps = harness.getMethod("measure").invoke(instance) as Int
    val report = harness.getMethod("report").invoke(instance) as String

    assertEquals("a quiescent composition costs exactly the probe pump. $report", 1, pumps)
    assertFalse("no work may be reported. $report", harness.getMethod("happened").invoke(instance) as Boolean)
    assertEquals(
      "no tree change. $report",
      emptyList<String>(),
      harness.getMethod("treeChanges").invoke(instance),
    )
    assertEquals("no shape change. $report", 0, harness.getMethod("groupDelta").invoke(instance))
    assertEquals("no state replaced. $report", 0, harness.getMethod("stateReplaced").invoke(instance))
    assertEquals("no state removed. $report", 0, harness.getMethod("stateRemoved").invoke(instance))
    assertEquals(compiledTree, harness.getMethod("treeDump").invoke(instance))
    harness.getMethod("dispose").invoke(instance)
  }

  // ── Mutation checks ──────────────────────────────────────────────────────────────────────────────

  /**
   * Mutation 1: a correct new body. The oracles must go from silent to specific, because "something
   * changed" is the verdict a pixel diff already gives.
   */
  @Test fun `installing a new body under the subject key is reported by the oracles, by name`() {
    val r = compile("install")
    assertEquals("compile must succeed: ${r.errors}", emptyList<String>(), r.errors)
    val loader = RealComposeK2Compiler.classLoaderFor(r, extraClasspath = testbench)
    assertEquals("arrange", 3, invokeEntry(r, loader))

    val harness = loader.loadClass("demo.Harness")
    val instance = harness.getField("INSTANCE").get(null)
    harness.getMethod("start").invoke(instance)
    harness.getMethod("mark").invoke(instance)

    crossInstall(harness, instance, from = screenV2Contract.hashCode(), to = screenContract.hashCode())
    harness.getMethod("measure").invoke(instance)
    val report = harness.getMethod("report").invoke(instance) as String

    assertTrue("work must have happened. $report", harness.getMethod("happened").invoke(instance) as Boolean)
    assertEquals(
      "oracle 1 must name what moved, and ONLY what moved. $report",
      listOf(
        "- " + "  Screen(build=\"testbench-fixture\", variant=\"v1\")",
        "- " + "    Row(id=\"a\", label=\"Alpha\")",
        "- " + "    Row(id=\"b\", label=\"Bravo\")",
        "+ " + "  Screen(build=\"testbench-fixture\", variant=\"v2\")",
        "+ " + "    Row(id=\"a\", label=\"ALPHA\")",
        "+ " + "    Row(id=\"b\", label=\"BRAVO\")",
      ),
      harness.getMethod("treeChanges").invoke(instance),
    )
    assertEquals(
      "…and the INSTALLED body is what produced it — `v2` is a string only `ScreenV2` writes, so this " +
        "distinguishes \"the interpreted body ran\" from \"something recomposed\". $report",
      "v2|testbench-fixture|1",
      harness.getMethod("renderedAfter").invoke(instance),
    )
    assertEquals(
      "…and a correct reload keeps the composition's SHAPE. $report",
      0,
      harness.getMethod("groupDelta").invoke(instance),
    )
    harness.getMethod("dispose").invoke(instance)
  }

  /**
   * Mutation 2: a body broken in the way that matters most.
   *
   * `ScreenBroken` renders exactly what `Screen` renders (same rows, same labels, same `Sink.line`), so a
   * pixel diff calls it green. What it changes is the composition's shape, which on a device surfaces as
   * an unrecoverable start/end imbalance under a `ReloadCrashBackstop` line. This catches it without a
   * device.
   */
  @Test fun `installing a body with a different shape is caught even though the screen is identical`() {
    val r = compile("broken")
    assertEquals("compile must succeed: ${r.errors}", emptyList<String>(), r.errors)
    val loader = RealComposeK2Compiler.classLoaderFor(r, extraClasspath = testbench)
    assertEquals("arrange", 3, invokeEntry(r, loader))

    val harness = loader.loadClass("demo.Harness")
    val instance = harness.getField("INSTANCE").get(null)
    harness.getMethod("start").invoke(instance)
    harness.getMethod("mark").invoke(instance)

    crossInstall(harness, instance, from = screenBrokenContract.hashCode(), to = screenContract.hashCode())
    harness.getMethod("measure").invoke(instance)
    val report = harness.getMethod("report").invoke(instance) as String

    assertTrue(
      "arrange: the reload really did run — `happened` is body runs and applier operations, not a flag. " +
        "$report",
      harness.getMethod("happened").invoke(instance) as Boolean,
    )
    assertEquals(
      "PRECONDITION: the screen is byte-identical. Oracle 1 is silent, the rendered frame is " +
        "unchanged, and a pixel diff reports a clean reload. $report",
      emptyList<String>(),
      harness.getMethod("treeChanges").invoke(instance),
    )
    assertEquals(
      "…the rendered frame too.",
      harness.getMethod("renderedBefore").invoke(instance),
      harness.getMethod("renderedAfter").invoke(instance),
    )
    assertTrue(
      "…and oracle 3 catches it anyway: the installed body opens groups the compiled body did not, so " +
        "the group count moved. On a device this surfaces as a crash; here it is a " +
        "positive integer, before anything crashed. $report",
      (harness.getMethod("groupDelta").invoke(instance) as Int) > 0,
    )
    harness.getMethod("dispose").invoke(instance)
  }

  /**
   * The boundary of what a body-block swap alone can reach, with the unstatic rewrite switched off.
   *
   * A non-capturing `@Composable` lambda is hoisted into a `ComposableSingletons` field and passed with
   * static `$changed` bits ("this argument cannot have changed"). The wrapper's skip check then sees
   * an identical `name`, an equal `props` map and a static lambda, calls `skipToGroupEnd()`, and the
   * reloaded content is never invoked, even though the install succeeded and `Work.happened` reads `true`.
   *
   * Two rules follow:
   * 1. `happened` is not a mutation check. A mutation whose effect cannot reach the composition still makes
   *    it `true`; only the tree says whether it landed, which is why the assertions use `treeChanges`.
   * 2. A fixture may not hide its reloaded content behind an unchanged skippable wrapper, or it silently
   *    tests nothing. `Screen`'s `variant` prop exists for this reason.
   *
   * This does not claim the product cannot reload such an edit: a real delta also carries the lambda
   * registrations (`HotSwanLambdaRegistry`) that make the same singleton produce the new behaviour, and
   * `crossInstall` models a block swap only. With the rewrite on, the relocated body claims Static for no
   * argument (`ReloadableAdapterInjector.unstaticChangedArgs`) and the test below pins that the swap reaches
   * the content. This one pins what `-Dhotswan.test.unstaticChanged=false` restores.
   */
  @Test fun `OFF ARM - a body-block swap alone cannot reach content behind an unchanged skippable wrapper`() {
    val r = compile("trapped", unstatic = false)
    assertEquals("compile must succeed: ${r.errors}", emptyList<String>(), r.errors)
    val loader = RealComposeK2Compiler.classLoaderFor(r, extraClasspath = testbench)
    assertEquals("arrange", 3, invokeEntry(r, loader))

    val harness = loader.loadClass("demo.Harness")
    val instance = harness.getField("INSTANCE").get(null)
    harness.getMethod("start").invoke(instance)
    val rowShellsBefore = shellsThatRan(harness, instance).count { it == rowContract.hashCode() }
    harness.getMethod("mark").invoke(instance)

    crossInstall(harness, instance, from = screenTrappedContract.hashCode(), to = screenContract.hashCode())
    harness.getMethod("measure").invoke(instance)
    val report = harness.getMethod("report").invoke(instance) as String

    assertTrue(
      "the install DID run — the interpreted body's own `Sink.line` write says so, independently of " +
        "every oracle. $report",
      (harness.getMethod("renderedAfter").invoke(instance) as String).startsWith("trapped|"),
    )
    assertTrue(
      "…and `Work.happened` reads TRUE, which is exactly the trap: a body ran. $report",
      harness.getMethod("happened").invoke(instance) as Boolean,
    )
    assertEquals(
      "…while the tree did not move one line. An assertion written against `happened` would be a " +
        "green mutation check over a mutation that could never land. $report",
      emptyList<String>(),
      harness.getMethod("treeChanges").invoke(instance),
    )
    assertEquals(
      "…and the reason: `Screen`'s own shell ran again (the install " +
        "reached it) but `Row`'s shell was never re-entered. The wrapper skipped, so its content lambda " +
        "— the new singleton the reloaded body passed — was never invoked. shells = " +
        "${shellsThatRan(harness, instance)}",
      rowShellsBefore,
      shellsThatRan(harness, instance).count { it == rowContract.hashCode() },
    )
    assertTrue(
      "…and `Screen`'s shell DID run again, so this is a wrapper that skipped rather than an install " +
        "that never arrived. shells = ${shellsThatRan(harness, instance)}",
      shellsThatRan(harness, instance).count { it == screenContract.hashCode() } > 1,
    )
    harness.getMethod("dispose").invoke(instance)
  }

  /**
   * With the Static claim gone, the same block swap reaches the content behind the unchanged wrapper. The
   * wrapper compares the new content singleton, re-runs, and `Row`'s shell is entered again, so the tree
   * moves. The OFF arm above is the same fixture compiled without the rewrite.
   */
  @Test fun `ON ARM - a body-block swap reaches content behind an unchanged skippable wrapper`() {
    val r = compile("reached")
    assertEquals("compile must succeed: ${r.errors}", emptyList<String>(), r.errors)
    val loader = RealComposeK2Compiler.classLoaderFor(r, extraClasspath = testbench)
    assertEquals("arrange", 3, invokeEntry(r, loader))

    val harness = loader.loadClass("demo.Harness")
    val instance = harness.getField("INSTANCE").get(null)
    harness.getMethod("start").invoke(instance)
    val rowShellsBefore = shellsThatRan(harness, instance).count { it == rowContract.hashCode() }
    harness.getMethod("mark").invoke(instance)

    crossInstall(harness, instance, from = screenTrappedContract.hashCode(), to = screenContract.hashCode())
    harness.getMethod("measure").invoke(instance)
    val report = harness.getMethod("report").invoke(instance) as String

    assertTrue(
      "the install ran: the interpreted body's own `Sink.line` write says so. $report",
      (harness.getMethod("renderedAfter").invoke(instance) as String).startsWith("trapped|"),
    )
    assertTrue(
      "…and this time the tree moved: the wrapper compared its new content instead of trusting Static. $report",
      (harness.getMethod("treeChanges").invoke(instance) as List<*>).isNotEmpty(),
    )
    assertTrue(
      "…because `Row`'s shell was entered again. shells = ${shellsThatRan(harness, instance)}",
      shellsThatRan(harness, instance).count { it == rowContract.hashCode() } > rowShellsBefore,
    )
    harness.getMethod("dispose").invoke(instance)
  }

  // ── Reflection helpers ──────────────────────────────────────────────────────────────────────────

  private fun crossInstall(harness: Class<*>, instance: Any, from: Int, to: Int) {
    harness.getMethod("crossInstall", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
      .invoke(instance, from, to)
  }

  @Suppress("UNCHECKED_CAST")
  private fun shellsThatRan(harness: Class<*>, instance: Any): List<Int> =
    harness.getMethod("shellsThatRan").invoke(instance) as List<Int>

  /** Invokes the generated delta install entry; returns how many blocks it installed. */
  private fun invokeEntry(r: RealComposeK2Compiler.Result, loader: ClassLoader): Int {
    val internalName = requireNotNull(
      r.emittedClassInternalNames().firstOrNull {
        it.startsWith("com/skydoves/compose/hotswan/reload/delta/")
      },
    ) { "no delta entry class emitted; got ${r.emittedClassInternalNames()}" }
    val entryClass = loader.loadClass(internalName.replace('/', '.'))
    val method = entryClass.getDeclaredMethod("hotswanInstallDeltaV1")
    method.isAccessible = true
    return method.invoke(null) as Int
  }
}
