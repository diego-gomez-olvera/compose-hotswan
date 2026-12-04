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
import java.io.File

/**
 * Adapter-exclusion diagnosability: [ReloadableAdapterInjector] records a stable
 * [AdapterSkipReasonCode] for every `@Composable` it declines, the candidate filter keeps the
 * report free of noise (non-`@Composable`s, Compose-lowered synthetics and, in marker mode,
 * un-annotated composables are never reported), and the report lands in the machine-readable
 * `op-stream-adapter-exclusions.json` sidecar.
 *
 * Driven through [K2PluginCompiler] (the real K2 frontend running the shipped plugin via its
 * ServiceLoader registrar) over hand-lowered Compose fixtures (an explicit `$composer: Composer`
 * parameter, as in [ExitRegistrarSynthesisTest]), so no Compose Compiler Plugin is needed on the
 * test classpath. Hand-lowering only reaches the decline paths that fire before the restart-group
 * envelope is parsed; the deeper paths (`COMPOSABLE_DEFAULT_GROUP`, `BASELINE_FOREIGN_CAPTURE`,
 * ...) are not reachable from these fixtures.
 */
class AdapterExclusionCensusTest {

  @get:Rule val tmp = TemporaryFolder()

  /** `$composer`: the parameter name Compose's IR phase uses (the plugin-ordering check keys on it). */
  private val cmp = "`\$composer`"

  /**
   * The markers and EXIT registries the sibling `ComposableThunkInjector` fills. Both runtime
   * shapes below need them, because the same `reloadAdapterBlanket` / `injectReloadAdapter` flag
   * activates that injector too (its FIR-synthesized registrar fails codegen if
   * `HotSwanExitRegistry` is missing). Same stub set as [ExitRegistrarSynthesisTest].
   */
  private val exitRuntime = mapOf(
    "Composer.kt" to """
      package androidx.compose.runtime
      interface Composer
      annotation class Composable
      abstract class CompositionLocal<T>
      class ProvidableCompositionLocal<T> : CompositionLocal<T>()
    """,
    "Markers.kt" to """
      package com.skydoves.compose.hotswan.reload
      annotation class Reloadable
      annotation class ComposableThunk
      annotation class HotSwanExitRegistrarFn
    """,
    "Registry.kt" to """
      package com.skydoves.compose.hotswan.reload
      import androidx.compose.runtime.Composer
      import androidx.compose.runtime.CompositionLocal
      object HotSwanExitRegistry {
        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Unit) {}
        fun registerContent(id: Int, invoker: (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit) {}
      }
      object HotSwanCompositionLocalRegistry {
        fun register(id: Int, local: CompositionLocal<*>) {}
      }
      object HotSwanGetterRegistry {
        fun register(id: Int, getter: (Any?) -> Any?) {}
      }
    """,
  )

  /**
   * The adapter runtime the injector resolves. All four symbols must be present or
   * `ReloadableAdapterInjector.available` is false and the pass no-ops entirely (which
   * [runtime absent yields a diagnostic sidecar] pins).
   */
  private val m1Runtime = exitRuntime + mapOf(
    "HotSwanBlocks.kt" to """
      package com.skydoves.compose.hotswan.reload
      object HotSwanBlocks {
        fun blockFor(key: Int, baseline: Any): Any = baseline
      }
    """,
    "ComposableLambda.kt" to """
      package androidx.compose.runtime.internal
      import androidx.compose.runtime.Composer
      class ComposableLambda(val key: Int) {
        fun invoke(c: Composer, changed: Int): Any? = null
        fun invoke(p1: Any?, c: Composer, changed: Int): Any? = null
      }
      fun composableLambda(composer: Composer, key: Int, tracked: Boolean, block: Any): ComposableLambda =
        ComposableLambda(key)
    """,
  )

  /** No `HotSwanBlocks` / `ComposableLambda`: `ReloadableAdapterInjector.available` is false. */
  private val composeOnlyRuntime = exitRuntime

  private fun compile(
    dir: String,
    userSources: Map<String, String>,
    runtime: Map<String, String> = m1Runtime,
    pluginOptions: List<String> = listOf("reloadAdapterBlanket=true"),
  ): K2PluginCompiler.Result {
    val r = K2PluginCompiler.compile(
      workDir = tmp.newFolder(dir),
      moduleName = "census-$dir",
      sources = runtime + userSources,
      pluginOptions = pluginOptions,
    )
    assertTrue("compile failed:\n" + r.messages.joinToString("\n"), r.exitOk)
    return r
  }

  /** The exclusion sidecar the injector wrote for [r] (anchored off `<workDir>/src` → `<workDir>/build`). */
  private fun exclusionsJson(r: K2PluginCompiler.Result): String {
    val f = File(r.moduleBuildDir, AdapterSubjectsManifestWriter.EXCLUSIONS_RELATIVE_PATH)
    assertTrue("exclusion sidecar not written at ${f.absolutePath}", f.isFile)
    return f.readText()
  }

  /** `fqName -> reason` scraped from the sidecar (deliberately naive: the schema is flat and stable). */
  private fun reasonsByFqName(json: String): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    val fq = Regex("\"fqName\": \"([^\"]*)\"")
    val reason = Regex("\"reason\": \"([^\"]*)\"")
    for (block in json.substringAfter("\"excluded\"").split("    {")) {
      val n = fq.find(block)?.groupValues?.get(1) ?: continue
      val c = reason.find(block)?.groupValues?.get(1) ?: continue
      out[n] = c
    }
    return out
  }

  /**
   * `fqName -> callers` scraped from the sidecar, same deliberately naive read as
   * [reasonsByFqName].
   *
   * An iOS delta that carries a caller whose group shape changed, above a callee excluded for
   * `EARLY_RETURN_GROUP_EXIT`, installs and then crashes the app. The host refuses that
   * combination, and `callers` is the only call-graph edge it has for it, recorded where the
   * adapter pass already knows it.
   */
  private fun callersByFqName(json: String): Map<String, List<String>> {
    val out = LinkedHashMap<String, List<String>>()
    val fq = Regex("\"fqName\": \"([^\"]*)\"")
    val callers = Regex("\"callers\": \\[([^\\]]*)\\]")
    for (block in json.substringAfter("\"excluded\"").split("    {")) {
      val n = fq.find(block)?.groupValues?.get(1) ?: continue
      val raw = callers.find(block)?.groupValues?.get(1) ?: continue
      out[n] = Regex("\"([^\"]+)\"").findAll(raw).map { it.groupValues[1] }.toList()
    }
    return out
  }

  /**
   * An excluded body records who calls it. Without `callers` the host holds the carried set, the
   * adapted set and the exclusion reason, but no edge between them to refuse a crashing delta on.
   */
  @Test fun `an excluded body records its callers`() {
    val r = compile(
      "callers",
      mapOf(
        "Subjects.kt" to """
          package demo
          import androidx.compose.runtime.Composable
          import androidx.compose.runtime.Composer

          // Excluded: returnType != Unit. Two composables call it.
          @Composable fun Excluded($cmp: Composer): Int = 1

          // The call sits INSIDE A LAMBDA, which is the shape every real Compose call site has. A walk
          // that recorded the enclosing LAMBDA (`…<anonymous>`) would record a name no manifest
          // declaration key can ever equal, so the router's intersection would be empty by
          // construction on every project. The caller must be the enclosing declaration.
          @Composable fun CallerOne($cmp: Composer) { run { val a = Excluded($cmp) } }
          @Composable fun CallerTwo($cmp: Composer) { run { val b = Excluded($cmp) } }
        """,
      ),
    )
    val json = exclusionsJson(r)
    val callers = callersByFqName(json)
    assertTrue(
      "the exclusion sidecar records no `callers` for demo.Excluded — the host has no edge to refuse " +
        "on. Sidecar was:\n$json",
      callers.containsKey("demo.Excluded"),
    )
    assertEquals(
      "demo.Excluded must list both of its callers — got ${callers["demo.Excluded"]}",
      // The subject key form: `()` because the fixture's only parameter is the synthetic
      // `$composer`, which the key excludes exactly as it does for a real screen's
      // `(kotlin.Function1,…)`.
      listOf("demo.CallerOne()", "demo.CallerTwo()"),
      callers["demo.Excluded"]?.sorted(),
    )
    // ...and the shape is the contract, not just the count. The call sits inside a lambda, as every
    // real Compose call site does, and the router compares callers against manifest declaration
    // keys, so recording the enclosing lambda (an `<anonymous>` segment) would never match one.
    assertTrue(
      "a caller must be a DECLARATION key, never a lambda — got ${callers["demo.Excluded"]}",
      callers["demo.Excluded"]?.none { it.contains("<anonymous>") } == true,
    )
    // ...and it must be the subject key, which carries a parameter signature: manifest keys carry
    // one, so a bare fq-name never matches.
    assertTrue(
      "a caller must carry its signature, not be a bare fq-name — got ${callers["demo.Excluded"]}",
      callers["demo.Excluded"]?.all { it.contains("(") } == true,
    )
  }

  /**
   * The file-local promotion set is written to a sidecar, not only counted in a log line, so the
   * host can diff it against a baseline as it does `fp`. The set separates a delta that lands from
   * one that crashes the app: deleting a call that passes `@Composable` lambda arguments changes
   * it, a literal edit does not.
   *
   * Lives in this file because the adapter runtime fixture and the `compile` helper are here; the
   * subject is the promotion pass rather than the exclusion report.
   */
  @Test fun `the file-local promotion set is emitted as a sidecar`() {
    val r = compile(
      "promotionset",
      mapOf(
        "Subjects.kt" to """
          package demo
          import androidx.compose.runtime.Composable
          import androidx.compose.runtime.Composer

          private fun helper(): Int = 7

          @Composable fun Host($cmp: Composer) { val v = helper() }
        """,
      ),
      pluginOptions = listOf("reloadAdapterBlanket=true", "promoteFileLocalRefs=true"),
    )
    val f = File(r.moduleBuildDir, AdapterSubjectsManifestWriter.PROMOTION_RELATIVE_PATH)
    assertTrue(
      "no promotion sidecar at ${f.absolutePath} — the host cannot diff a set it is never given " +
        "(so it cannot tell which promoted declarations a delta may reference)",
      f.isFile,
    )
    assertTrue(
      "the promotion sidecar must name the declarations it promoted — was:\n" + f.readText(),
      f.readText().contains("\"promoted\""),
    )
  }

  @Test fun `the promotion render without attribution is byte for byte what it was`() {
    // A refused promotion carries no attribution, and every reader scrapes `promoted`; both shapes are pinned.
    assertEquals(
      "{\n  \"schemaVersion\": 1,\n  \"refused\": false,\n  \"collision\": null,\n  \"count\": 2,\n" +
        "  \"promoted\": [\n    \"a\",\n    \"b\"\n  ]\n}\n",
      AdapterSubjectsManifestWriter.renderPromotion(listOf("b", "a"), null),
    )
    assertEquals(
      "{\n  \"schemaVersion\": 1,\n  \"refused\": true,\n  \"collision\": \"x\",\n  \"count\": 0,\n" +
        "  \"promoted\": []\n}\n",
      AdapterSubjectsManifestWriter.renderPromotion(null, "x"),
    )
    assertEquals(
      "{\n  \"schemaVersion\": 1,\n  \"refused\": false,\n  \"collision\": null,\n  \"count\": 0,\n" +
        "  \"promoted\": [],\n  \"bySource\": {}\n}\n",
      AdapterSubjectsManifestWriter.renderPromotion(emptyList(), null, emptyMap()),
    )
  }

  /**
   * The resident one-file compile compiles the module's real files (a promoted symbol's name hashes
   * the source path), so its one-file view of every sidecar must land in the directory it names,
   * never over the module's own. Driven through the CLI option, so the processor and the registrar
   * are covered too.
   */
  @Test fun `sidecarBuildDir takes every adapter sidecar and the module build gets none`() {
    val sources = mapOf(
      "Subjects.kt" to """
        package demo
        import androidx.compose.runtime.Composable
        import androidx.compose.runtime.Composer

        private fun helper(): Int = 7

        @Composable fun Host($cmp: Composer) { val v = helper() }
        @Composable fun NonUnit($cmp: Composer): Int = 1
      """,
    )
    val options = listOf("reloadAdapterBlanket=true", "promoteFileLocalRefs=true")
    val sidecars = listOf(
      AdapterSubjectsManifestWriter.RELATIVE_PATH,
      AdapterSubjectsManifestWriter.EXCLUSIONS_RELATIVE_PATH,
      AdapterSubjectsManifestWriter.PROMOTION_RELATIVE_PATH,
      ExitRegistrarManifestWriter.RELATIVE_PATH,
    )
    val control = compile("sidecar-control", sources, pluginOptions = options)
    for (path in sidecars) {
      assertTrue("positive control: $path is written without the option", File(control.moduleBuildDir, path).isFile)
    }

    val scratch = tmp.newFolder("resident-scratch")
    val r = compile("sidecar", sources, pluginOptions = options + "sidecarBuildDir=${scratch.absolutePath}")
    for (path in sidecars) {
      assertTrue("$path is written under the override", File(scratch, path).isFile)
      assertFalse("$path must not reach the module build", File(r.moduleBuildDir, path).exists())
    }
  }

  private fun intField(json: String, name: String): Int =
    Regex("\"$name\": (-?\\d+)").find(json)!!.groupValues[1].toInt()

  // ── 1. Every decline path a hand-lowered fixture can reach is recorded with the right code ────────────

  @Test fun `each decline path records its stable reason code`() {
    val r = compile(
      "codes",
      mapOf(
        "Subjects.kt" to """
          package demo
          import androidx.compose.runtime.Composable
          import androidx.compose.runtime.Composer
          import com.skydoves.compose.hotswan.reload.ComposableThunk
          import com.skydoves.compose.hotswan.reload.HotSwanBlocks

          // returnType != Unit — the ComposableLambda.invoke ABI has no return channel.
          @Composable fun NonUnit($cmp: Composer): Int = 1

          // no IrBlockBody at all (K2 wraps a Unit-returning EXPRESSION body into a block, so an
          // abstract member — body == null — is the reachable shape).
          interface Api { @Composable fun Abstract($cmp: Composer) }

          // a member of an ANONYMOUS object: `fqNameWhenAvailable` renders a `<no name provided>` segment,
          // so two such literals in one file would share a funKey. It stays refused although NAMED members
          // and extension/context receivers are admitted: those admissions widen the SIGNATURE, and a
          // signature widening cannot make a NAME unique. An extension composable would be adapted, so
          // this is the shape that keeps the refusal covered.
          val anon = object { @Composable fun Member($cmp: Composer) {} }

          // no Composer parameter at all ⇒ not Compose-lowered.
          @Composable fun NoComposerParam() {}

          // block-bodied + composer param, but hand-lowered ⇒ no `val ${'$'}composer` local.
          @Composable fun NoComposerLocal($cmp: Composer) { println("hi") }

          // already carries adapter runtime in its body.
          @Composable fun HasAdapterRuntime($cmp: Composer) { HotSwanBlocks.blockFor(1, "b") }

          // an EXIT thunk target, owned by the thunk injector.
          @ComposableThunk @Composable fun ThunkTarget($cmp: Composer) {}
        """,
      ),
    )
    val reasons = reasonsByFqName(exclusionsJson(r))
    assertEquals("NON_UNIT_RETURN", reasons["demo.NonUnit"])
    assertEquals("NO_BLOCK_BODY", reasons["demo.Api.Abstract"])
    assertEquals(
      "a member of an anonymous object must still decline RECEIVER_CAPTURE — reasons were $reasons",
      "RECEIVER_CAPTURE",
      reasons.entries.firstOrNull { "Member" in it.key }?.value,
    )
    assertEquals("NOT_COMPOSE_LOWERED", reasons["demo.NoComposerParam"])
    assertEquals("NO_COMPOSER_LOCAL", reasons["demo.NoComposerLocal"])
    assertEquals("BODY_HAS_ADAPTER_RUNTIME", reasons["demo.HasAdapterRuntime"])
    assertEquals("EXIT_THUNK_TARGET", reasons["demo.ThunkTarget"])
  }

  /**
   * The `BODY_HAS_ADAPTER_RUNTIME` exclusion keys only off HotSwan's own `HotSwanBlocks.blockFor`,
   * never off Compose's `composableLambda` / `rememberComposableLambda`: Compose's lowering emits
   * those for every non-inline `@Composable` lambda argument, so matching them would exclude
   * ordinary UI code. Both directions are pinned: a `blockFor` body declines, a
   * `composableLambda`-only body does not.
   */
  @Test fun `only blockFor marks a hand-written adapter, not Compose's composableLambda`() {
    val r = compile(
      "adapter-runtime-narrowing",
      mapOf(
        "Shapes.kt" to """
          package demo
          import androidx.compose.runtime.Composable
          import androidx.compose.runtime.Composer
          import androidx.compose.runtime.internal.composableLambda
          import com.skydoves.compose.hotswan.reload.HotSwanBlocks

          // A HAND-WRITTEN HotSwan adapter — `blockFor` is the registry hook. MUST still be excluded.
          @Composable fun HandWritten($cmp: Composer) { HotSwanBlocks.blockFor(1, "b") }

          // What Compose's OWN lowering emits for a non-inline @Composable lambda argument. This is
          // ordinary UI code (`Theme { … }`, `Scaffold(topBar = { … })`) — it must NOT be excluded for
          // BODY_HAS_ADAPTER_RUNTIME. (Hand-lowered, so it declines later on NO_COMPOSER_LOCAL instead —
          // the point is the REASON, i.e. that it got PAST the proto guard.)
          @Composable fun ComposeLoweredLambdaArg($cmp: Composer) {
            composableLambda($cmp, 42, true, "block")
          }

          // Both together: `blockFor` still wins — a real adapter that also has lambda args stays excluded.
          @Composable fun HandWrittenWithLambdaArg($cmp: Composer) {
            composableLambda($cmp, 43, true, HotSwanBlocks.blockFor(2, "b"))
          }
        """,
      ),
    )
    val reasons = reasonsByFqName(exclusionsJson(r))
    assertEquals("BODY_HAS_ADAPTER_RUNTIME", reasons["demo.HandWritten"])
    assertEquals("BODY_HAS_ADAPTER_RUNTIME", reasons["demo.HandWrittenWithLambdaArg"])
    assertEquals(
      "Compose's own composableLambda lowering is NOT a hand-written HotSwan adapter — it must get past " +
        "the proto guard and be judged on the real eligibility invariants",
      "NO_COMPOSER_LOCAL",
      reasons["demo.ComposeLoweredLambdaArg"],
    )
  }

  // ── 2. The candidate filter: no spam ─────────────────────────────────────────────────────────────────

  @Test fun `non-Composable functions and lowered synthetics are never reported`() {
    val r = compile(
      "candidates",
      mapOf(
        "Noise.kt" to """
          package demo
          import androidx.compose.runtime.Composable
          import androidx.compose.runtime.Composer

          fun plainTopLevel(): Int = 1
          class Regular { fun member() {} ; val prop: Int get() = 2 }
          fun higherOrder(): () -> Unit = { println("lifted lambda") }

          // one real candidate so the census is non-empty and the sidecar is written.
          @Composable fun RealCandidate($cmp: Composer) { println("x") }
        """,
      ),
    )
    val json = exclusionsJson(r)
    val reasons = reasonsByFqName(json)
    assertEquals("the only candidate must be the @Composable", setOf("demo.RealCandidate"), reasons.keys)
    assertEquals(1, intField(json, "candidates"))
    assertFalse("a non-@Composable leaked into the census", json.contains("plainTopLevel"))
    assertFalse("a plain member leaked into the census", json.contains("Regular.member"))
    assertFalse("a lifted lambda leaked into the census", json.contains("higherOrder"))
  }

  @Test fun `marker mode does not report un-annotated composables`() {
    val sources = mapOf(
      "Marked.kt" to """
        package demo
        import androidx.compose.runtime.Composable
        import androidx.compose.runtime.Composer
        import com.skydoves.compose.hotswan.reload.Reloadable

        @Reloadable @Composable fun Marked($cmp: Composer) { println("x") }
        @Composable fun Unmarked($cmp: Composer) { println("y") }
      """,
    )
    val marker = compile("marker", sources, pluginOptions = listOf("injectReloadAdapter=true"))
    val markerJson = exclusionsJson(marker)
    assertEquals(
      "marker mode targets ONLY @Reloadable — an un-annotated composable is not a miss",
      setOf("demo.Marked"),
      reasonsByFqName(markerJson).keys,
    )
    assertEquals(1, intField(markerJson, "candidates"))
    assertTrue(markerJson.contains("\"mode\": \"marker\""))

    // ...and blanket mode does target both (the same sources, one flag apart).
    val blanketJson = exclusionsJson(compile("blanket", sources))
    assertEquals(setOf("demo.Marked", "demo.Unmarked"), reasonsByFqName(blanketJson).keys)
    assertEquals(2, intField(blanketJson, "candidates"))
    assertTrue(blanketJson.contains("\"mode\": \"blanket\""))
  }

  // ── 3. Summary counters + the "why zero adapters" answer ─────────────────────────────────────────────

  @Test fun `sidecar carries the histogram and the candidate accounting`() {
    val json = exclusionsJson(
      compile(
        "histogram",
        mapOf(
          "Many.kt" to """
            package demo
            import androidx.compose.runtime.Composable
            import androidx.compose.runtime.Composer
            @Composable fun A($cmp: Composer): Int = 1
            @Composable fun B($cmp: Composer): String = "s"
            @Composable fun C($cmp: Composer) { println("c") }
          """,
        ),
      ),
    )
    assertEquals(3, intField(json, "candidates"))
    assertEquals(3, intField(json, "count"))
    assertEquals(0, intField(json, "adapted"))
    assertEquals(2, Regex("\"NON_UNIT_RETURN\": (\\d+)").find(json)!!.groupValues[1].toInt())
    assertTrue(json.contains("\"adapterRuntimeAvailable\": true"))
  }

  @Test fun `runtime absent yields a diagnostic sidecar instead of silence`() {
    val json = exclusionsJson(
      compile(
        "no-runtime",
        mapOf(
          "One.kt" to """
            package demo
            import androidx.compose.runtime.Composable
            import androidx.compose.runtime.Composer
            @Composable fun Screen($cmp: Composer) { println("x") }
          """,
        ),
        runtime = composeOnlyRuntime,
      ),
    )
    // The cause is module-wide, so there are no per-composable records, but the sidecar still names
    // it and accounts for the composables that would otherwise have been candidates.
    assertTrue("must state the reload runtime was absent", json.contains("\"adapterRuntimeAvailable\": false"))
    assertEquals(0, intField(json, "adapted"))
    assertEquals(1, intField(json, "candidates"))
    assertEquals(0, intField(json, "count"))
  }

  /**
   * The absent-runtime warning must name which symbols are missing: the sidecar's boolean says only
   * that something is, and four symbols from two different artifacts gate this pass.
   */
  @Test fun `runtime absent names every missing symbol in the warning`() {
    val r = compile(
      "no-runtime-named",
      mapOf(
        "One.kt" to """
          package demo
          import androidx.compose.runtime.Composable
          import androidx.compose.runtime.Composer
          @Composable fun Screen($cmp: Composer) { println("x") }
        """,
      ),
      runtime = composeOnlyRuntime,
    )
    val line = r.messages.single { it.contains("reloadable adapters:") }
    assertTrue("must still say the runtime is absent: $line", line.contains("reload runtime ABSENT"))
    for (fq in listOf(
      "com.skydoves.compose.hotswan.reload.HotSwanBlocks",
      "com.skydoves.compose.hotswan.reload.HotSwanBlocks.blockFor",
      "androidx.compose.runtime.internal.composableLambda",
      "androidx.compose.runtime.internal.ComposableLambda",
    )) {
      assertTrue("must name the missing `$fq`: $line", line.contains(fq))
    }
  }

  /**
   * A runtime that declares `HotSwanBlocks` under a package this compiler does not look up
   * (`…hotswan.m0` instead of `…hotswan.reload`) is complete, just under the wrong name. The
   * warning must name the HotSwan symbols it could not find and must not implicate Compose's, which
   * resolved; blaming them would send the reader after a dependency that is already on the
   * classpath.
   */
  @Test fun `a pre-rename runtime package is reported as the HotSwan symbols only`() {
    val preRename = m1Runtime + mapOf(
      "HotSwanBlocks.kt" to """
        package com.skydoves.compose.hotswan.m0
        object HotSwanBlocks {
          fun blockFor(key: Int, baseline: Any): Any = baseline
        }
      """,
    )
    val r = compile(
      "pre-rename-pkg",
      mapOf(
        "One.kt" to """
          package demo
          import androidx.compose.runtime.Composable
          import androidx.compose.runtime.Composer
          @Composable fun Screen($cmp: Composer) { println("x") }
        """,
      ),
      runtime = preRename,
    )
    val line = r.messages.single { it.contains("reloadable adapters:") }
    assertTrue("the pass must still no-op: $line", line.contains("reload runtime ABSENT"))
    assertTrue(
      "must name the HotSwan class under the name this compiler looks up: $line",
      line.contains("com.skydoves.compose.hotswan.reload.HotSwanBlocks"),
    )
    assertFalse(
      "Compose's symbols resolved — naming them would misdirect the next reader: $line",
      line.contains("androidx.compose.runtime.internal"),
    )
  }

  // ── 4. Pure renderer: the published schema shape ─────────────────────────────────────────────────────

  @Test fun `renderExclusions emits the documented schema deterministically`() {
    val records = listOf(
      AdapterExclusionRecord("z.Zed()", "z.Zed", AdapterSkipReasonCode.NON_UNIT_RETURN, "d1", "/a/Z.kt"),
      AdapterExclusionRecord(null, "a.Ace", AdapterSkipReasonCode.NO_FQ_NAME, "quote \" and \\", null),
      AdapterExclusionRecord("m.Mid()", "m.Mid", AdapterSkipReasonCode.NON_UNIT_RETURN, "d3", "/a/M.kt"),
    )
    val json = AdapterSubjectsManifestWriter.renderExclusions(records, 10, 7, blanket = true, runtimeAvailable = true)
    // Deterministic: sorted by fqName ⇒ a.Ace, m.Mid, z.Zed.
    assertTrue(json.indexOf("a.Ace") < json.indexOf("m.Mid"))
    assertTrue(json.indexOf("m.Mid") < json.indexOf("z.Zed"))
    // Histogram is most-blocking-first and counts only the records given.
    assertTrue(json.contains("\"NON_UNIT_RETURN\": 2"))
    assertTrue(json.indexOf("\"NON_UNIT_RETURN\"") < json.indexOf("\"NO_FQ_NAME\""))
    assertTrue(json.contains("\"key\": null"))
    assertTrue(json.contains("\"sourceFile\": null"))
    assertTrue("JSON strings must be escaped", json.contains("""quote \" and \\"""))
    assertEquals(json, AdapterSubjectsManifestWriter.renderExclusions(records, 10, 7, true, true))
    // ...and de-duplication is applied.
    val dup = AdapterSubjectsManifestWriter.renderExclusions(records + records, 10, 7, true, true)
    assertTrue(dup.contains("\"count\": 3"))
  }

  @Test fun `renderExclusions handles the empty census`() {
    val json = AdapterSubjectsManifestWriter.renderExclusions(emptyList(), 5, 5, blanket = false, runtimeAvailable = true)
    assertTrue(json.contains("\"count\": 0"))
    assertTrue(json.contains("\"reasonHistogram\": {}"))
    assertTrue(json.contains("\"excluded\": []"))
    assertTrue(json.contains("\"mode\": \"marker\""))
  }

  // ── 5. The subjects manifest keeps its bare-array format (other readers parse it) ────────────────────

  @Test fun `subjects manifest stays a bare JSON array next to the exclusion sidecar`() {
    val r = compile(
      "siblings",
      mapOf(
        "One.kt" to """
          package demo
          import androidx.compose.runtime.Composable
          import androidx.compose.runtime.Composer
          @Composable fun Screen($cmp: Composer): Int = 1
        """,
      ),
    )
    val subjects = File(r.moduleBuildDir, AdapterSubjectsManifestWriter.RELATIVE_PATH)
    assertTrue("subjects manifest missing", subjects.isFile)
    assertTrue(
      "the subjects manifest MUST stay a bare array — both the device gate and the IDE pre-gate parse it " +
        "that way; the exclusions live in the sibling file",
      subjects.readText().trim().startsWith("[") && subjects.readText().trim().endsWith("]"),
    )
    assertFalse("exclusions must NOT be inlined", subjects.readText().contains("excluded"))
    val exclusions = File(r.moduleBuildDir, AdapterSubjectsManifestWriter.EXCLUSIONS_RELATIVE_PATH)
    assertEquals("the two sidecars must be siblings", subjects.parentFile, exclusions.parentFile)
  }

  // ── 6. Sidecar anchoring: a stale sidecar must not survive a build ───────────────────────────────────

  @Test fun `a generated source path cannot anchor the module build dir`() {
    // A KMP module's `moduleFragment.files` often starts with a generated source like these, and on
    // Kotlin/Native the secondary `outputDirectory` anchor is null. Anchoring on such a file
    // resolves to null, skips the best-effort write, and leaves the previous build's sidecars on
    // disk reporting counts for a build that no longer matches them.
    assertFalse(
      AdapterSubjectsManifestWriter.canAnchorModuleBuildDir(
        "/w/app/composeApp/build/generated/ksp/iosSimulatorArm64/iosSimulatorArm64Main/kotlin/A.kt",
      ),
    )
    assertFalse(
      AdapterSubjectsManifestWriter.canAnchorModuleBuildDir(
        "/w/app/composeApp/build/generated/buildkonfig/commonMain/BuildKonfig.kt",
      ),
    )
    assertFalse(AdapterSubjectsManifestWriter.canAnchorModuleBuildDir(null))
    assertFalse(AdapterSubjectsManifestWriter.canAnchorModuleBuildDir(""))
    assertFalse(AdapterSubjectsManifestWriter.canAnchorModuleBuildDir("   "))
    // No `src` ancestor at all.
    assertFalse(AdapterSubjectsManifestWriter.canAnchorModuleBuildDir("/w/app/A.kt"))
  }

  @Test fun `a real src-rooted source path anchors the module build dir`() {
    assertTrue(
      AdapterSubjectsManifestWriter.canAnchorModuleBuildDir(
        "/w/app/composeApp/src/commonMain/kotlin/com/x/Home.kt",
      ),
    )
    assertTrue(
      AdapterSubjectsManifestWriter.canAnchorModuleBuildDir(
        "/w/app/composeApp/src/iosMain/kotlin/com/x/Main.kt",
      ),
    )
    // The anchor and the resolver must agree: whenever `canAnchor` is true, resolution is non-null.
    val p = "/w/app/composeApp/src/commonMain/kotlin/com/x/Home.kt"
    assertTrue(AdapterSubjectsManifestWriter.canAnchorModuleBuildDir(p))
    assertEquals(
      File("/w/app/composeApp/build", AdapterSubjectsManifestWriter.RELATIVE_PATH),
      AdapterSubjectsManifestWriter.outputFileFor(p, null),
    )
  }

  /**
   * `tryTransform` enforces `@Composable` itself, before any shape logic. The visitor calls it for
   * every `IrSimpleFunction` and `isAdapterCandidate` is only a reporting gate, so without this
   * check `fun f(c: Composer): T` would be claimed as a value composable on its signature alone.
   * Pinned on the order of the checks in the source, since that order is the property.
   */
  @Test
  fun `the Composable contract is enforced before any shape decision`() {
    val src = injectorSource()
    val body = src.substringAfter("private fun tryTransform(fn: IrSimpleFunction): Boolean {")
    val guardAt = body.indexOf("classFqName == COMPOSABLE_FQN }) return false")
    val valueAt = body.indexOf("return tryTransformValue(")
    val unitAt = body.indexOf("AdapterSkipReasonCode.NO_BLOCK_BODY")
    assertTrue("tryTransform must check @Composable itself, not lean on the reporting gate", guardAt > 0)
    assertTrue("…before routing a non-Unit return to the value adapter", valueAt > guardAt)
    assertTrue("…and before any Unit-shape decision", unitAt > guardAt)
  }

  /**
   * The `RECEIVER_CAPTURE` KDoc in `SkipRecord.kt` and `RECEIVER_KEY_ADMISSION_ENABLED` must agree
   * about extension receivers. That KDoc is what a reader consults to understand a decline, and
   * nothing else couples it to the flag: if the flag is turned off, the KDoc must say so, and this
   * fails until it does.
   */
  @Test
  fun `the RECEIVER_CAPTURE doc agrees with the receiver-key admission flag`() {
    val injector = injectorSource()
    val admits = Regex("""RECEIVER_KEY_ADMISSION_ENABLED\s*:\s*Boolean\s*=\s*(true|false)""")
      .find(injector)?.groupValues?.get(1)
      ?: error("RECEIVER_KEY_ADMISSION_ENABLED not found — this test's premise is gone, not satisfied")

    val doc = skipRecordSource()
      .substringAfter("A `@Composable` whose receiver the adapter cannot serve")
      // Anchored on the arm's prefix, deliberately without the closing paren, so a new constructor
      // argument does not break it. `substringBefore` returns everything on a miss, which the
      // length check below catches.
      .substringBefore("RECEIVER_CAPTURE(\"RECEIVER_CAPTURE\"")
    assertTrue("could not isolate the RECEIVER_CAPTURE KDoc", doc.length in 200..8000)

    // Keyed on a sentence that states the current behaviour, so the KDoc must contain it exactly
    // while the flag is on and must not while it is off.
    val saysAdmitted = "Extension and context receivers are admitted" in doc
    if (admits == "true") {
      assertTrue(
        "extension/context receivers ARE admitted (RECEIVER_KEY_ADMISSION_ENABLED=true), so the KDoc a " +
          "reader consults to understand a RECEIVER_CAPTURE decline must say so",
        saysAdmitted,
      )
    } else {
      assertFalse(
        "the admission is OFF, so the KDoc must not still claim extension receivers are admitted",
        saysAdmitted,
      )
    }
  }

  private fun skipRecordSource(): String {
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (prefix in listOf("src/main/kotlin", "interpreter-compiler/src/main/kotlin")) {
        java.io.File(dir, "$prefix/com/skydoves/compose/hotswan/interpreter/compiler/SkipRecord.kt")
          .takeIf { it.isFile }?.let { return it.readText() }
      }
      dir = dir.parentFile
    }
    error("SkipRecord.kt not found from ${System.getProperty("user.dir")}")
  }

  private fun injectorSource(): String {
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (prefix in listOf("src/main/kotlin", "interpreter-compiler/src/main/kotlin")) {
        java.io.File(
          dir,
          "$prefix/com/skydoves/compose/hotswan/interpreter/compiler/ReloadableAdapterInjector.kt",
        ).takeIf { it.isFile }?.let { return it.readText() }
      }
      dir = dir.parentFile
    }
    error("ReloadableAdapterInjector.kt not found from ${System.getProperty("user.dir")}")
  }
}
