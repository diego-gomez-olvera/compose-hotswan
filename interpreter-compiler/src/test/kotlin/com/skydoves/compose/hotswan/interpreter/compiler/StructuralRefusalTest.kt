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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Refusal records for the emit filter's own skips.
 *
 * `ClassSplitter`'s emit filter refuses the user's `exclude(...)`/`@HotPathArt`, the framework-entry
 * family, framework-packaged classes, nested/local classes and interfaces/enums/objects. Each of those is
 * unreloadable, and without a record the refusal manifest would read `count: 0`, the same bytes a
 * genuinely clean file produces.
 *
 * These tests drive the real compiler in-process and pin both directions, because pinning only one is how
 * this feature turns into a nag:
 *  - the four `reportedToUser` gates produce a named record;
 *  - the four silent ones still produce nothing, which is the `+ only` contract.
 *
 * The reasoning behind that split is on [SkipReasonCode]: the silent gates fire often and light up files
 * that carry live `@Composable`s, while the reported gates are rare and point at something the user can act
 * on.
 */
class StructuralRefusalTest {

  @get:Rule val tmp = TemporaryFolder()

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """.trimIndent()

  /** A separately-compiled stand-in for a real framework entry point. */
  private fun androidStubs(dirName: String): File {
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder(dirName),
      sources = mapOf(
        "Android.kt" to """
          package android.app
          open class Application { open fun onCreate() {} }
        """.trimIndent(),
      ),
      dispatchRewriteEnabled = false,
    )
    check(r.success) { "precompile failed: ${r.messages}" }
    return r.classesDir
  }

  private fun rowsFor(r: InProcessKotlinCompiler.Result, fileName: String): List<String>? =
    r.refusalManifests().entries.firstOrNull { it.key.endsWith("/$fileName") }?.value

  // ── The gates that report ────────────────────────────────────────────────

  @Test
  fun `@HotPathArt on a FUNCTION keeps that function native, and leaves its siblings alone`() {
    // The annotation declares `@Target(CLASS, FUNCTION)`, so it must also be read on a method. Otherwise
    // putting it on a method compiles, says nothing, and does nothing: a documented escape hatch that
    // silently no-ops, which is worse than not having one, because the user believes the method is off
    // the interpreted path and debugs everything except the reason.
    //
    // Both directions are pinned deliberately. Only asserting the annotated method is native would pass
    // just as well if the whole class had been excluded, a much bigger and unintended behaviour change.
    val sink = mutableListOf<SkipRecord>()
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder("hotpath-fn"),
      sources = mapOf(
        "Interpreter.kt" to interpreterStub,
        // `@HotPathArt` normally arrives from the published runtime module; the stub above does not carry
        // it, so declare it here with the real FQN. That also exercises the cross-module path the production
        // check is written for: the annotation is compared by FQN string because symbol identity does not
        // survive a module boundary.
        "HotPathArt.kt" to """
          package com.skydoves.compose.hotswan.interpreter.runtime
          @Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
          @Retention(AnnotationRetention.BINARY)
          annotation class HotPathArt
        """.trimIndent(),
        "HotPathFn.kt" to """
          package demo.hot
          import com.skydoves.compose.hotswan.interpreter.runtime.HotPathArt
          class Renderer {
            @HotPathArt
            fun drawHot(): Int = 42
            fun drawCold(): Int = 7
          }
        """.trimIndent(),
      ),
      skipSink = sink,
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)

    val sibling = r.bytesOf("demo/hot/Renderer_INTERP")
    assertNotNull("the class itself must still be split — only the one method opts out", sibling)
    val text = String(sibling!!, Charsets.ISO_8859_1)
    assertFalse("the @HotPathArt method must NOT be copied to the sibling", text.contains("drawHot"))
    assertTrue("its unannotated sibling method must still be copied", text.contains("drawCold"))
  }

  @Test
  fun `a class the build excludes is named, with the cause attributed to the build script`() {
    val sink = mutableListOf<SkipRecord>()
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder("excluded"),
      sources = mapOf(
        "Interpreter.kt" to interpreterStub,
        "HotPath.kt" to """
          package demo.hot
          class Renderer {
            fun draw(): Int = 42
          }
        """.trimIndent(),
      ),
      skipSink = sink,
      excludePatterns = listOf("demo.hot.**"),
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    // The class really is left native: the exclusion is honoured, not merely reported.
    assertNull("an excluded class must get no sibling", r.bytesOf("demo/hot/Renderer_INTERP"))

    val rec = sink.singleOrNull { it.reasonCode == SkipReasonCode.EXCLUDED_BY_CONFIG }
    assertNotNull("the exclusion must be RECORDED, not silent: $sink", rec)
    assertEquals("demo.hot.Renderer", rec!!.fqClassName)

    val rows = rowsFor(r, "HotPath.kt")
    assertNotNull("HotPath.kt must have a manifest", rows)
    assertEquals("exactly one refusal row: $rows", 1, rows!!.size)
    assertTrue("the row must carry the stable code: $rows", rows[0].contains("EXCLUDED_BY_CONFIG"))
    // The phrase must point at the user's own build, not at a HotSwan limitation, otherwise the user goes
    // hunting for a bug in HotSwan instead of at their `exclude(...)` line.
    val why = rows[0].split("\t").last()
    assertTrue("the phrase must attribute the cause to the build: '$why'", why.contains("your build"))
  }

  @Test
  fun `an excluded FILE FACADE is named, because that is the top-level Composable path itself`() {
    val sink = mutableListOf<SkipRecord>()
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder("excluded-facade"),
      sources = mapOf(
        "Interpreter.kt" to interpreterStub,
        "Screen.kt" to """
          package demo.ui
          fun render(): String = "hello"
          fun tint(): Int = 7
        """.trimIndent(),
      ),
      skipSink = sink,
      excludePatterns = listOf("demo.ui.**"),
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    assertNull("an excluded facade must get no sibling", r.bytesOf("demo/ui/ScreenKt_INTERP"))

    val rec = sink.singleOrNull { it.reasonCode == SkipReasonCode.EXCLUDED_FILE_FACADE }
    assertNotNull("the facade exclusion must be RECORDED: $sink", rec)
    assertEquals("demo.ui.ScreenKt", rec!!.fqClassName)
    assertTrue(
      "the record must be attributed to the SOURCE file so the IDE can find it",
      rec.sourceFile.orEmpty().endsWith("Screen.kt"),
    )

    val rows = rowsFor(r, "Screen.kt")!!
    assertEquals("exactly one refusal row: $rows", 1, rows.size)
    val why = rows[0].split("\t").last()
    // This is the only refusal in the whole set that kills the primary hot-reload path, so the phrase has
    // to say that explicitly rather than name a class the user did not write ("ScreenKt").
    assertTrue("the phrase must name the consequence: '$why'", why.contains("top-level functions"))
    assertTrue("the phrase must mention @Composable: '$why'", why.contains("@Composable"))
  }

  @Test
  fun `an Application subclass is named — it was the framework-entry family's silent skip`() {
    val stubs = androidStubs("android-stubs")
    val sink = mutableListOf<SkipRecord>()
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder("app-subclass"),
      sources = mapOf(
        "Interpreter.kt" to interpreterStub,
        "DemoApp.kt" to """
          package demo
          class DemoApp : android.app.Application() {
            override fun onCreate() { super.onCreate() }
            fun theme(): Int = 3
          }
        """.trimIndent(),
      ),
      skipSink = sink,
      extraClasspath = listOf(stubs),
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    assertNull("a framework-entry subclass must still get no sibling", r.bytesOf("demo/DemoApp_INTERP"))

    val rec = sink.singleOrNull { it.reasonCode == SkipReasonCode.FRAMEWORK_ENTRY_SUBCLASS }
    assertNotNull("the framework-entry skip must be RECORDED: $sink", rec)
    assertEquals("demo.DemoApp", rec!!.fqClassName)
    val why = rowsFor(r, "DemoApp.kt")!!.single().split("\t").last()
    assertTrue("the phrase must explain the ordering: '$why'", why.contains("before HotSwan starts"))
  }

  @Test
  fun `a class in a framework-prefixed package is named — it never even became a candidate`() {
    val stubs = androidStubs("android-stubs-fp")
    val sink = mutableListOf<SkipRecord>()
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder("framework-package"),
      sources = mapOf(
        "Interpreter.kt" to interpreterStub,
        // (a) a file with both a class and a top-level function.
        "Shim.kt" to """
          package androidx.demoshim
          class Shim {
            fun value(): Int = 11
          }
          fun topLevelHelper(): Int = 12
        """.trimIndent(),
        // (b) a file with no top-level function: the facade branch cannot see it, so only the
        //     `collectUserClasses` recording site can.
        "ClassOnly.kt" to """
          package androidx.demoshim2
          class ClassOnly {
            fun value(): Int = 13
          }
        """.trimIndent(),
        // (c) a framework-packaged class that is also a framework-entry subclass. Two reported gates are
        //     true at once and the more actionable one must win: "rename your package" would not make an
        //     `Application` reloadable.
        "ShimApp.kt" to """
          package androidx.demoshim3
          class ShimApp : android.app.Application() {
            override fun onCreate() { super.onCreate() }
          }
        """.trimIndent(),
      ),
      skipSink = sink,
      extraClasspath = listOf(stubs),
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    assertNull("a framework-packaged class must get no sibling", r.bytesOf("androidx/demoshim/Shim_INTERP"))

    val recs = sink.filter { it.reasonCode == SkipReasonCode.FRAMEWORK_PACKAGE_PREFIX }
    assertTrue(
      "a user class in a framework-prefixed package is TOTALLY unreloadable and would otherwise be " +
        "invisible even to `skippedByFilter` — it must be recorded: $sink",
      recs.isNotEmpty(),
    )
    // Exactly one row per file, not one per declaration. `Shim` (a class) and `ShimKt` (the facade carrying
    // `topLevelHelper`) are both refused by this gate and share a file, but the verdict is a property of the
    // compilation unit, and a per-declaration key would put an unbounded, unchanging line on every file of a
    // vendor-packaged module. See `ClassSplitter.ineligibilityKey`.
    assertEquals(
      "one row per FILE: the facade for Shim.kt (it wins the key because " +
        "rewriteUserClassBodies runs first) and the class for ClassOnly.kt: $recs",
      listOf("androidx.demoshim.ShimKt", "androidx.demoshim2.ClassOnly"),
      recs.map { it.fqClassName }.sorted(),
    )
    assertEquals(1, rowsFor(r, "Shim.kt")!!.size)
    assertEquals("a class-only file is reachable ONLY from collectUserClasses", 1, rowsFor(r, "ClassOnly.kt")!!.size)

    // (c) Attribution across two reported gates.
    val app = sink.single { it.fqClassName == "androidx.demoshim3.ShimApp" }
    assertEquals(
      "a framework-packaged Application must be told the useful thing, not 'rename your package'",
      SkipReasonCode.FRAMEWORK_ENTRY_SUBCLASS,
      app.reasonCode,
    )
  }

  // ── The gates that must stay silent: the `+ only` contract ────────────────

  @Test
  fun `a file of nested classes, interfaces, enums and value classes records NOTHING`() {
    val sink = mutableListOf<SkipRecord>()
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder("silent-gates"),
      sources = mapOf(
        "Interpreter.kt" to interpreterStub,
        "UiState.kt" to """
          package demo
          sealed interface UiState {
            data object Loading : UiState
            data class Error(val message: String) : UiState
          }
          interface Navigator { fun go(route: String) }
          enum class Tab { HOME, SETTINGS }
          annotation class ThemePreviews
          @JvmInline value class SessionId(val raw: String)
          class Outer {
            class Nested { fun n(): Int = 1 }
            inner class Inner { fun i(): Int = 2 }
          }
          fun makeLocal(): Any {
            class Local { fun l(): Int = 3 }
            return Local()
          }
          class PositiveControl { fun body(): Int = 7 }
        """.trimIndent(),
      ),
      skipSink = sink,
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)

    // ── Positive control, first ─────────────────────────────────────────────
    // Without this the assertions below are unfalsifiable: they would also pass on a harness that emitted
    // no siblings at all. `PositiveControl` shares the file and the compile, and it does get one.
    assertNotNull(
      "the harness must be capable of emitting a sibling for this fixture",
      r.bytesOf("demo/PositiveControl_INTERP"),
    )

    // Every refused declaration really is refused. The sibling of a nested class would be
    // `demo/Nested_INTERP`, not `demo/Outer$Nested_INTERP`: `buildInterpShell` names it `<simpleName>_INTERP`
    // and reparents it to the file. Asserting the dotted form would be unfalsifiable.
    val emitted = r.emittedClassInternalNames()
    val siblings = emitted.filter { it.endsWith("_INTERP") }
    assertEquals(
      "the file facade and the positive control are the ONLY siblings this file may " +
        "produce; everything else is refused by a silent gate: $siblings",
      listOf("demo/PositiveControl_INTERP", "demo/UiStateKt_INTERP"),
      siblings.sorted(),
    )

    // ...and not one of them is recorded. These gates fire on many classes in real apps; naming them would
    // put a warning line on files holding ordinary sealed UI-state hierarchies like this one on every
    // healthy edit.
    assertTrue("the structural gates must stay silent: $sink", sink.isEmpty())

    val rows = rowsFor(r, "UiState.kt")
    assertNotNull("the file must still get a manifest — silence is a PROOF, not an absence", rows)
    assertTrue("the manifest must be EMPTY: $rows", rows!!.isEmpty())
  }

  @Test
  fun `a Composable-shaped file with a sealed hierarchy stays clean, so a healthy reload says nothing`() {
    // A common real-app co-location: a top-level function that does hot-reload, sharing a file with
    // declarations the emit filter refuses.
    val sink = mutableListOf<SkipRecord>()
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder("healthy-file"),
      sources = mapOf(
        "Interpreter.kt" to interpreterStub,
        "HomeScreen.kt" to """
          package demo
          sealed interface HomeUiState {
            data object Loading : HomeUiState
          }
          fun HomeScreen(state: HomeUiState): String = "home"
        """.trimIndent(),
      ),
      skipSink = sink,
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    // The healthy path is genuinely live: the facade sibling exists.
    assertNotNull("the top-level function must be siblinged", r.bytesOf("demo/HomeScreenKt_INTERP"))
    assertTrue("a healthy file must record nothing: $sink", sink.isEmpty())
    assertEquals("the manifest must stay empty", emptyList<String>(), rowsFor(r, "HomeScreen.kt"))
  }

  @Test
  fun `an exclusion names ONLY what removing the exclusion would actually bring back`() {
    // Guards against a false accusation such as
    //   w: SKIPPED com.example.ui.ComposableSingletons$MainKt (EXCLUDED_BY_CONFIG)
    // A reported gate claims "you could have hot-reloaded this, remove the pattern". That is only true of a
    // declaration that would otherwise have got a sibling, so the test compiles the same sources twice and
    // derives the expected set from what the unexcluded build actually emitted. Nothing here is hand-asserted.
    val sources = mapOf(
      "Interpreter.kt" to interpreterStub,
      "Mixed.kt" to """
        package demo.hot
        class Kept { fun a(): Int = 1 }
        interface Marker
        enum class Kind { A, B }
        class Holder { class Nested { fun n(): Int = 2 } }
      """.trimIndent(),
    )

    // (1) The counterfactual: no exclusion at all. What really gets a sibling?
    val free = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder("mixed-free"),
      sources = sources,
    )
    assertTrue("counterfactual compile must succeed: ${free.messages}", free.success)
    val reloadable = free.emittedClassInternalNames()
      .filter { it.endsWith("_INTERP") && !it.endsWith("Kt_INTERP") }
      .map { it.removeSuffix("_INTERP").replace('/', '.') }
      .toSet()
    // `Holder` has no members of its own and an `Any` super, so its sibling would carry nothing and
    // `emitInterpSiblings` drops it: it is not something the exclusion cost the user. `Marker`/`Kind` are
    // refused by silent gates. Only `Kept` survives.
    assertEquals("the counterfactual must be discriminating", setOf("demo.hot.Kept"), reloadable)

    // (2) The real run, with the exclusion.
    val sink = mutableListOf<SkipRecord>()
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder("excluded-mixed"),
      sources = sources,
      skipSink = sink,
      excludePatterns = listOf("demo.hot.**"),
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    val named = sink.filter { it.reasonCode == SkipReasonCode.EXCLUDED_BY_CONFIG }
      .map { it.fqClassName }.toSet()
    assertEquals(
      "the accusation set must equal the set the exclusion actually costs: $sink",
      reloadable,
      named,
    )
  }

  // The `$`-name half of that guard (`ClassSplitter.recordIneligibility` refusing to name a carrier such as
  // Compose's `ComposableSingletons$<File>Kt`) has no unit test here on purpose: the in-process harness has no
  // Compose plugin, so it cannot produce that carrier (and unlike `Holder` above, the carrier does have
  // members, so the emptiness guard would not catch it). A hand-built `SkipRecord` asserting on its own input
  // would be a tautology. With `exclude("...ui.**")` on a real app, the guard turns a
  // `SKIPPED ...ui.ComposableSingletons$MainKt (EXCLUDED_BY_CONFIG)` row into only the `MainKt` facade row.

  // ── The gate itself ──────────────────────────────────────────────────────

  @Test
  fun `the silent set is exactly the four pinned gates, and every reported one renders a phrase`() {
    // The `+ only` decision lives on the enum, not in a comment, so it is assertable: a new code that forgets
    // to answer cannot compile, and one that answers `true` has to earn a phrase a user can act on.
    val reported = SkipReasonCode.entries.filter { it.reportedToUser }
    val silent = SkipReasonCode.entries.filterNot { it.reportedToUser }
    assertTrue("there must BE reported codes", reported.isNotEmpty())
    assertEquals(
      "the silent set is pinned; changing it needs a deliberate review of every reason code",
      setOf(
        SkipReasonCode.NESTED_OR_LOCAL_CLASS,
        SkipReasonCode.UNSUPPORTED_CLASS_KIND,
        SkipReasonCode.VALUE_CLASS,
        SkipReasonCode.SYNTHETIC_ORIGIN,
      ),
      silent.toSet(),
    )
    for (code in reported) {
      val refusal = SkipManifest.refusalOf(
        SkipRecord("demo.Foo", code, "d", "/x/Foo.kt", "demo.Base", "filter", null),
      )
      assertTrue("$code must render a phrase", refusal.why.length > 10)
      // A phrase is shown to a human in a JLabel; compiler-internal vocabulary does not belong in it (the
      // same rule as for `SkipRecord.detail`).
      for (jargon in listOf("IrClass", "_INTERP", "sibling", "IrFile", "kotlinc")) {
        assertFalse("$code's phrase leaks '$jargon': ${refusal.why}", refusal.why.contains(jargon))
      }
    }
  }
}
