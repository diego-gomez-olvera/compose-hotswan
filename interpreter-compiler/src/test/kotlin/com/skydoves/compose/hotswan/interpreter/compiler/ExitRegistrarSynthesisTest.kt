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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The auto-synthesized per-module EXIT registrar. Drives the shipped plugin over real K2 (via
 * [K2PluginCompiler]) and asserts [FirExitRegistrarGenerationExtension] + the injector fill + the manifest:
 *  1. a module with EXIT targets and no hand-declared registrar gets a synthesized `@HotSwanExitRegistrarFn`
 *     zero-arg top-level fun, its body registers the EXIT ids, and its fqName is written to
 *     `exit-registrars.json`;
 *  2. a module with a hand-declared registrar is unchanged (no duplicate synthesis);
 *  3. a module with zero EXIT targets gets no synthesis and no json;
 *  4. flags off produce nothing;
 *  5. the synthesized name is stable across builds and collision-free across modules, in the fixed generated
 *     package with a dot-less name (so the consumer's `parseTopLevelCallableId` round-trips it);
 *  6. the synthesized declaration is cross-module resolvable (metadata-visible): a downstream module resolves
 *     it by the exact fqName the manifest recorded, which is why FIR generation, not IR-only synthesis, is
 *     required.
 */
class ExitRegistrarSynthesisTest {

  @get:Rule val tmp = TemporaryFolder()

  /** Minimal runtime the injector resolves (`HotSwanExitRegistry` + the two markers + `Composer`). */
  private val runtimeSources = mapOf(
    "Runtime.kt" to """
      package com.skydoves.compose.hotswan.reload
      annotation class ComposableThunk
      annotation class HotSwanExitRegistrarFn
    """,
    "Composer.kt" to """
      package androidx.compose.runtime
      interface Composer
    """,
    "Registry.kt" to """
      package com.skydoves.compose.hotswan.reload
      import androidx.compose.runtime.Composer
      object HotSwanExitRegistry {
        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Unit) {}
        fun registerContent(id: Int, invoker: (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit) {}
        fun registerMultiContent(id: Int, invoker: (Array<Any?>, Array<Any?>, Composer, Int) -> Unit) {}
        fun registerScoped2Content(id: Int, invoker: (Array<Any?>, (Any?, Any?, Composer, Int) -> Unit, Composer, Int) -> Unit) {}
      }
    """,
  )

  /** A `@ComposableThunk` EXIT target (no `@Composable`/Compose plugin needed; a manual `Composer` param). */
  private val thunkSource = "Exits.kt" to """
    package demo
    import androidx.compose.runtime.Composer
    import com.skydoves.compose.hotswan.reload.ComposableThunk
    @ComposableThunk
    fun Label(text: String, composer: Composer) {}
  """

  /** A fake `@Composable` (matched by FQN, like the real one) for the blanket discriminator tests. */
  private val composableAnnotationSource = "Composable.kt" to """
    package androidx.compose.runtime
    annotation class Composable
  """

  /** Fake `CompositionLocal` + the two runtime registries the registrar fill resolves by FQN. */
  private val compositionLocalRuntime = mapOf(
    "CompositionLocal.kt" to """
      package androidx.compose.runtime
      abstract class CompositionLocal<T>
      class ProvidableCompositionLocal<T> : CompositionLocal<T>()
    """,
    "CLRegistries.kt" to """
      package com.skydoves.compose.hotswan.reload
      import androidx.compose.runtime.CompositionLocal
      object HotSwanCompositionLocalRegistry {
        fun register(id: Int, local: CompositionLocal<*>) {}
      }
      object HotSwanGetterRegistry {
        fun register(id: Int, getter: (Any?) -> Any?) {}
      }
    """,
  )

  private val generatedPkg = FirExitRegistrarGenerationExtension.GENERATED_PKG.asString()
  private val generatedPkgDir = generatedPkg.replace('.', '/')
  private val generatedPrefix = FirExitRegistrarGenerationExtension.GENERATED_FN_PREFIX

  private fun compile(
    dir: String,
    moduleName: String,
    userSources: Map<String, String>,
    pluginOptions: List<String> = listOf("injectReloadAdapter=true"),
    extraClasspath: List<File> = emptyList(),
  ): K2PluginCompiler.Result =
    K2PluginCompiler.compile(
      workDir = tmp.newFolder(dir),
      moduleName = moduleName,
      sources = runtimeSources + userSources,
      pluginOptions = pluginOptions,
      extraClasspath = extraClasspath,
    )

  /** Concatenated bytecode text of every class the compile emitted under the fixed generated package. */
  private fun generatedFacadeText(r: K2PluginCompiler.Result): String =
    r.emittedClassInternalNames().filter { it.startsWith(generatedPkgDir) }
      .mapNotNull { r.bytesOf(it) }.joinToString("\n") { String(it, Charsets.ISO_8859_1) }

  /** The synthesized registrar fqName the manifest recorded (the generated-package entry), or null. */
  private fun generatedFqName(r: K2PluginCompiler.Result): String? =
    r.exitRegistrarsJson.takeIf { it.exists() }?.readText()?.lines()
      ?.map { it.trim().trim('"', ',', ' ') }
      ?.firstOrNull { it.startsWith("$generatedPkg.") }

  /**
   * True iff [text] (ISO-8859-1 bytecode text) contains the big-endian 4-byte constant-pool encoding of
   * [value]: the id-contract probe. `register(<id>, ...)` bakes the id as a `CONSTANT_Integer`, so its exact
   * bytes must appear in the emitted class.
   */
  private fun containsIntConstant(text: String, value: Int): Boolean {
    val bytes = byteArrayOf(
      (value ushr 24).toByte(),
      (value ushr 16).toByte(),
      (value ushr 8).toByte(),
      value.toByte(),
    )
    return text.contains(String(bytes, Charsets.ISO_8859_1))
  }

  // ── 1. EXIT targets + no hand-declared registrar: synthesize ───────────────────────────────────────────

  @Test fun `module with EXIT targets and no hand-declared registrar gets a synthesized registrar + json`() {
    val r = compile("synth", "ui-components", mapOf(thunkSource))
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)

    // Its fqName was written to exit-registrars.json, in the fixed generated package with the stable prefix.
    val fqName = generatedFqName(r)
    assertNotNull("exit-registrars.json must list a synthesized registrar; json=${r.exitRegistrarsJson.takeIf { it.exists() }?.readText()}", fqName)
    assertTrue("fqName must use the fixed prefix: $fqName", fqName!!.substringAfterLast('.').startsWith(generatedPrefix))

    // The synthesized top-level function exists (a facade class in the fixed generated package) and its body
    // registers the EXIT id: the injector filled it with a HotSwanExitRegistry.register(...) call.
    val facadeText = generatedFacadeText(r)
    assertTrue("the synthesized registrar ${fqName.substringAfterLast('.')} must be present in the generated facade", facadeText.contains(fqName.substringAfterLast('.')))
    assertTrue("the synthesized registrar body must call HotSwanExitRegistry.register", facadeText.contains("register"))
    assertTrue("the synthesized registrar body must reference the registry", facadeText.contains("HotSwanExitRegistry"))
  }

  // ── 2. hand-declared registrar present: no synthesis (no duplicate) ─────────────────────────────────────

  @Test fun `module with a hand-declared registrar is unchanged - no synthesized registrar`() {
    val r = compile(
      "hand",
      "with-hand-registrar",
      mapOf(
        "Exits.kt" to """
          package demo
          import androidx.compose.runtime.Composer
          import com.skydoves.compose.hotswan.reload.ComposableThunk
          import com.skydoves.compose.hotswan.reload.HotSwanExitRegistrarFn
          @ComposableThunk
          fun Label(text: String, composer: Composer) {}
          @HotSwanExitRegistrarFn
          fun registerDemoExits() {}
        """,
      ),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    // No synthesized registrar: nothing emitted under the generated package.
    assertTrue(
      "no class may be emitted under $generatedPkgDir when a hand-declared registrar exists, got ${r.emittedClassInternalNames()}",
      r.emittedClassInternalNames().none { it.startsWith(generatedPkgDir) },
    )
    // The hand-declared registrar is still filled + recorded.
    val text = r.exitRegistrarsJson.readText()
    assertTrue("json must list the hand-declared registrar; json=$text", text.contains("demo.registerDemoExits"))
    assertFalse("json must NOT list a synthesized registrar; json=$text", text.contains(generatedPrefix))
  }

  // ── 3. zero EXIT targets → no synthesis, no json ───────────────────────────────────────────────────────

  @Test fun `module with zero EXIT targets synthesizes nothing and writes no json`() {
    val r = compile("no-thunks", "no-exit-targets", mapOf("Plain.kt" to "package demo\nfun ordinary() {}\n"))
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    assertTrue(
      "no generated registrar for a module with no EXIT targets, got ${r.emittedClassInternalNames()}",
      r.emittedClassInternalNames().none { it.startsWith(generatedPkgDir) },
    )
    assertFalse("no exit-registrars.json when nothing was registered", r.exitRegistrarsJson.exists())
  }

  // ── 4. flags off: nothing synthesized ──────────────────────────────────────────────────────────────────

  @Test fun `flags OFF synthesizes nothing`() {
    val r = compile("flags-off", "flags-off-mod", mapOf(thunkSource), pluginOptions = emptyList())
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    assertTrue(
      "flags OFF: no generated registrar, got ${r.emittedClassInternalNames()}",
      r.emittedClassInternalNames().none { it.startsWith(generatedPkgDir) },
    )
    assertFalse("flags OFF: no exit-registrars.json", r.exitRegistrarsJson.exists())
  }

  // ── 5. stable across builds + collision-free across modules + round-trips through the consumer's parser ─

  @Test fun `synthesized name is stable per module, distinct across modules, and round-trips`() {
    val a1 = generatedFqName(compile("stab-a1", "ui-components", mapOf(thunkSource)))
    val a2 = generatedFqName(compile("stab-a2", "ui-components", mapOf(thunkSource)))
    val b = generatedFqName(compile("stab-b", "core", mapOf(thunkSource)))
    assertNotNull("a synthesized registrar was expected", a1)
    assertEquals("same module ⇒ byte-stable synthesized name across builds", a1, a2)
    assertNotEquals("different modules ⇒ distinct synthesized names (collision-free aggregation)", a1, b)

    // The consumer parses the fqName as package = substringBeforeLast('.'), name = substringAfterLast('.') and
    // resolves a top-level zero-arg overload. Assert that split yields the fixed generated package + a dot-less name.
    assertEquals(generatedPkg, a1!!.substringBeforeLast('.'))
    assertFalse("the callable name must be dot-less (a top-level fun)", a1.substringAfterLast('.').contains('.'))
  }

  // ── 6. the synthesized declaration is cross-module resolvable (metadata-visible) ───────────────────────

  @Test fun `synthesized registrar is metadata-visible cross-module`() {
    val dep = compile("dep", "core", mapOf(thunkSource))
    assertTrue("dep compile must succeed: ${dep.errors}", dep.exitOk)
    val fqName = generatedFqName(dep)
    assertNotNull("dep must have synthesized a registrar", fqName)

    // A downstream module resolves the synthesized fun by exactly the fqName the manifest recorded (which is what
    // the consumer feeds to referenceFunctions). If the declaration were IR-only (metadata-invisible), this
    // reference would not resolve, which is why the declaration is generated at FIR.
    val entry = K2PluginCompiler.compile(
      workDir = tmp.newFolder("entry"),
      moduleName = "app-shared",
      sources = mapOf("Entry.kt" to "package appentry\nfun callDepRegistrar() { $fqName() }\n"),
      pluginOptions = emptyList(),
      extraClasspath = listOf(dep.classesDir),
    )
    assertTrue(
      "the downstream module must resolve the synthesized registrar by fqName (metadata-visible): ${entry.errors}",
      entry.exitOk,
    )
  }

  // ── 7. Blanket EXIT auto-marking: a plain `@Composable` (no `@ComposableThunk`) becomes an EXIT ────────

  @Test fun `blanket mode auto-marks plain composables as EXIT targets - registrar synthesized + filled`() {
    // A lowered-shape `@Composable` (a manual `$composer` param satisfies both the invariant sentinel and the
    // eligibility guard) with no `@ComposableThunk` marker: under `reloadAdapterBlanket` it must still be
    // discovered, the module must FIR-qualify on the `@Composable` annotation alone, and the synthesized
    // registrar must register it under the funKey computed over its source params.
    val r = compile(
      "blanket",
      "blanket-ui",
      mapOf(
        composableAnnotationSource,
        "Screens.kt" to """
          package demo
          import androidx.compose.runtime.Composable
          import androidx.compose.runtime.Composer
          @Composable
          fun CardTag(text: String, `${'$'}composer`: Composer) {}
        """,
      ),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val fqName = generatedFqName(r)
    assertNotNull(
      "blanket: exit-registrars.json must list a synthesized registrar with NO @ComposableThunk present; " +
        "json=${r.exitRegistrarsJson.takeIf { it.exists() }?.readText()}",
      fqName,
    )
    val facadeText = generatedFacadeText(r)
    assertTrue("the registrar body must call HotSwanExitRegistry.register", facadeText.contains("register"))
    assertTrue("the registrar body must reference the registry", facadeText.contains("HotSwanExitRegistry"))
    // The register id must be the same funKey formula (fqName + source-param signature).
    assertTrue(
      "the registrar must bake CardTag's funKey (fqName+sig hash)",
      containsIntConstant(facadeText, "demo.CardTag(kotlin.String)".hashCode()),
    )
  }

  @Test fun `blanket OFF ignores plain composables - marker still required`() {
    val r = compile(
      "blanket-off",
      "blanket-off-ui",
      mapOf(
        composableAnnotationSource,
        "Screens.kt" to """
          package demo
          import androidx.compose.runtime.Composable
          import androidx.compose.runtime.Composer
          @Composable
          fun CardTag(text: String, `${'$'}composer`: Composer) {}
        """,
      ),
      pluginOptions = listOf("injectReloadAdapter=true"), // marker mode, no blanket
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    assertTrue(
      "marker mode: a plain @Composable (no @ComposableThunk) must NOT trigger registrar synthesis, " +
        "got ${r.emittedClassInternalNames()}",
      r.emittedClassInternalNames().none { it.startsWith(generatedPkgDir) },
    )
    assertFalse("marker mode: no exit-registrars.json", r.exitRegistrarsJson.exists())
  }

  // ── 8. `$default` EXIT targets: the defaulted lowered shape is eligible (mask=0, all args supplied) ────

  @Test fun `defaulted lowered composable is registered as an EXIT with default mask zero`() {
    // Simulates the post-Compose-lowering shape of a defaulted leaf (`Text(text, style = ...)`): the synthetic
    // `$changed`/`$default` Int params. The invoker calls the target passing every source arg and
    // `$default = 0` ("nothing omitted").
    val r = compile(
      "defaulted",
      "defaulted-ui",
      mapOf(
        "Exits.kt" to """
          package demo
          import androidx.compose.runtime.Composer
          import com.skydoves.compose.hotswan.reload.ComposableThunk
          @ComposableThunk
          fun Badge(count: Int, `${'$'}composer`: Composer, `${'$'}changed`: Int, `${'$'}default`: Int) {}
        """,
      ),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val fqName = generatedFqName(r)
    assertNotNull(
      "a defaulted target must now be registered (registrar synthesized); " +
        "json=${r.exitRegistrarsJson.takeIf { it.exists() }?.readText()}",
      fqName,
    )
    val facadeText = generatedFacadeText(r)
    assertTrue("the registrar body must reference the registry", facadeText.contains("HotSwanExitRegistry"))
    // funKey is computed over the source params only (`count: Int`); `$composer`/`$changed`/`$default` are
    // excluded by the shared formula.
    assertTrue(
      "the registrar must bake Badge's funKey over source params only",
      containsIntConstant(facadeText, "demo.Badge(kotlin.Int)".hashCode()),
    )
  }

  // ── 8b. runtime `$default` mask from sentinel identity ─────────────────────────────────────────────────

  /** The runtime sentinel `object` (shipped in interpreter-runtime-compose), resolved by FQN. */
  private val defaultOmittedRuntime = mapOf(
    "DefaultOmitted.kt" to """
      package com.skydoves.compose.hotswan.reload
      object HotSwanDefaultOmitted
    """,
  )

  @Test fun `defaulted target with the sentinel on the classpath gets a runtime-masked invoker`() {
    // A hand-lowered defaulted leaf (`suffix` carries a literal default + the synthetic `$default` word). With
    // `HotSwanDefaultOmitted` resolvable, the generated invoker must reference the sentinel (the
    // `args[i] === HotSwanDefaultOmitted` identity check + the runtime mask contribution) instead of the
    // unconditional-cast mask=0 shape.
    val r = compile(
      "masked",
      "masked-ui",
      defaultOmittedRuntime + mapOf(
        "Exits.kt" to """
          package demo
          import androidx.compose.runtime.Composer
          import com.skydoves.compose.hotswan.reload.ComposableThunk
          @ComposableThunk
          fun Tag(text: String, suffix: String = "x", `${'$'}composer`: Composer, `${'$'}changed`: Int, `${'$'}default`: Int) {}
        """,
      ),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val facadeText = generatedFacadeText(r)
    assertTrue("the registrar body must reference the registry", facadeText.contains("HotSwanExitRegistry"))
    assertTrue(
      "the invoker for a defaulted target must reference the HotSwanDefaultOmitted sentinel (runtime mask)",
      facadeText.contains("HotSwanDefaultOmitted"),
    )
    assertTrue(
      "the funKey stays the source-param formula",
      containsIntConstant(facadeText, "demo.Tag(kotlin.String,kotlin.String)".hashCode()),
    )
  }

  @Test fun `defaulted target WITHOUT the sentinel keeps the mask-zero invoker`() {
    // Same target, older runtime (no HotSwanDefaultOmitted on the classpath): graceful fallback. The invoker must
    // not reference the sentinel (mask stays the literal 0, all args required), test 8's baseline shape,
    // compatible with a runtime that predates the sentinel.
    val r = compile(
      "masked-old",
      "masked-old-ui",
      mapOf(
        "Exits.kt" to """
          package demo
          import androidx.compose.runtime.Composer
          import com.skydoves.compose.hotswan.reload.ComposableThunk
          @ComposableThunk
          fun Tag(text: String, suffix: String = "x", `${'$'}composer`: Composer, `${'$'}changed`: Int, `${'$'}default`: Int) {}
        """,
      ),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val facadeText = generatedFacadeText(r)
    assertTrue("the registrar body must reference the registry", facadeText.contains("HotSwanExitRegistry"))
    assertFalse(
      "with no sentinel on the classpath the invoker must stay mask-zero (no HotSwanDefaultOmitted reference)",
      facadeText.contains("HotSwanDefaultOmitted"),
    )
  }

  @Test fun `content thunk with a DEFAULTED content param is ALSO leaf-registered with the runtime mask`() {
    // `Optional(tag, content = {...})`: the producer emits the leaf/stack form (sentinel in the content position)
    // when a call site omits the content, so the injector must register the same funKey in the leaf map too
    // (runtime-masked). The content param is the only defaulted param here, so the sentinel reference can only
    // come from that additional leaf invoker.
    val r = compile(
      "omittable-content",
      "omittable-content-ui",
      defaultOmittedRuntime + mapOf(
        "Exits.kt" to """
          package demo
          import androidx.compose.runtime.Composer
          import com.skydoves.compose.hotswan.reload.ComposableThunk
          @ComposableThunk
          fun Optional(tag: String, content: (Composer, Int) -> Unit = { _, _ -> }, `${'$'}composer`: Composer, `${'$'}changed`: Int, `${'$'}default`: Int) {}
        """,
      ),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val facadeText = generatedFacadeText(r)
    assertTrue(
      "the content thunk must still land in the content map",
      facadeText.contains("registerContent"),
    )
    assertTrue(
      "the ADDITIONAL leaf invoker (omitted-content form) must reference the sentinel",
      facadeText.contains("HotSwanDefaultOmitted"),
    )
    assertTrue(
      "funKey over source params (content lowers to kotlin.Function2 in the signature)",
      containsIntConstant(facadeText, "demo.Optional(kotlin.String,kotlin.Function2)".hashCode()),
    )
  }

  // ── 9. CompositionLocal vals + bounded theme getters are registered by the same fill ───────────────────

  @Test fun `registrar fill also registers compositionLocals and theme getters with the contract ids`() {
    val r = compile(
      "theme",
      "theme-ui",
      compositionLocalRuntime + mapOf(
        thunkSource,
        "Theme.kt" to """
          package demo.theme
          import androidx.compose.runtime.ProvidableCompositionLocal
          class Colors(val primaryText: Long, val secondaryText: Long) {
            val accent: Long get() = primaryText + secondaryText
          }
          val LocalColors: ProvidableCompositionLocal<Colors> = ProvidableCompositionLocal()
        """,
      ),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val facadeText = generatedFacadeText(r)
    assertTrue(
      "the registrar body must call HotSwanCompositionLocalRegistry.register",
      facadeText.contains("HotSwanCompositionLocalRegistry"),
    )
    assertTrue(
      "the registrar body must call HotSwanGetterRegistry.register",
      facadeText.contains("HotSwanGetterRegistry"),
    )
    // id contracts (shared with the producer), probed exactly as written:
    //   compositionLocal id = "<property fqName>".hashCode()
    //   getter id           = "<C fqName>.<propName>".hashCode()
    assertTrue(
      "compositionLocal id must be \"demo.theme.LocalColors\".hashCode()",
      containsIntConstant(facadeText, "demo.theme.LocalColors".hashCode()),
    )
    assertTrue(
      "getter id must be \"demo.theme.Colors.primaryText\".hashCode()",
      containsIntConstant(facadeText, "demo.theme.Colors.primaryText".hashCode()),
    )
    assertTrue(
      "getter id must be \"demo.theme.Colors.secondaryText\".hashCode()",
      containsIntConstant(facadeText, "demo.theme.Colors.secondaryText".hashCode()),
    )
    assertTrue(
      "a COMPUTED public val (no backing field) must also be registered",
      containsIntConstant(facadeText, "demo.theme.Colors.accent".hashCode()),
    )
  }

  @Test fun `absent compositionLocal registries degrade gracefully - no fills, build still green`() {
    // The runtime registries ship separately (hotswan-ios); an older runtime without them must compile clean,
    // with the thunk fill intact and simply no CompositionLocal/getter registrations.
    val r = compile(
      "theme-old-runtime",
      "theme-old-ui",
      mapOf(
        thunkSource,
        "CompositionLocal.kt" to """
          package androidx.compose.runtime
          abstract class CompositionLocal<T>
          class ProvidableCompositionLocal<T> : CompositionLocal<T>()
        """,
        "Theme.kt" to """
          package demo.theme
          import androidx.compose.runtime.ProvidableCompositionLocal
          class Colors(val primaryText: Long)
          val LocalColors: ProvidableCompositionLocal<Colors> = ProvidableCompositionLocal()
        """,
      ),
    )
    assertTrue("compile must succeed on an older runtime (graceful skip): ${r.errors}", r.exitOk)
    val facadeText = generatedFacadeText(r)
    assertTrue("the thunk fill must still be present", facadeText.contains("HotSwanExitRegistry"))
    assertFalse(
      "no CL registration may be emitted when the registry is absent",
      containsIntConstant(facadeText, "demo.theme.LocalColors".hashCode()),
    )
  }

  // ── 10. curated Modifier factories / State getter / composable value EXITs ─────────────────────────────

  /** The two runtime registries the curated fills resolve by FQN (shipped by the runtime). */
  private val curatedRegistries = mapOf(
    "CuratedRegistries.kt" to """
      package com.skydoves.compose.hotswan.reload
      import androidx.compose.runtime.Composer
      object HotSwanFunctionRegistry {
        fun register(id: Int, fn: (Array<Any?>) -> Any?) {}
      }
      object HotSwanValueExitRegistry {
        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Any?) {}
      }
    """,
  )

  /** A shape-faithful slice of the curated compose surface, declared under the real FQNs. */
  private val curatedComposeSurface = mapOf(
    "Ui.kt" to """
      package androidx.compose.ui
      interface Modifier {
        fun then(other: Modifier): Modifier = other
        companion object : Modifier
      }
      class Alignment {
        interface Vertical
        interface Horizontal
        companion object { val Center: Alignment = Alignment() }
      }
    """,
    "Units.kt" to """
      package androidx.compose.ui.unit
      @JvmInline value class Dp(val value: Float)
    """,
    "Graphics.kt" to """
      package androidx.compose.ui.graphics
      interface Shape
      val RectangleShape: Shape = object : Shape {}
      @JvmInline value class Color(val value: Long)
    """,
    "Layout.kt" to """
      package androidx.compose.foundation.layout
      import androidx.compose.ui.Alignment
      import androidx.compose.ui.Modifier
      import androidx.compose.ui.unit.Dp
      class PaddingValues
      fun Modifier.padding(all: Dp): Modifier = this
      fun Modifier.padding(horizontal: Dp = Dp(0f), vertical: Dp = Dp(0f)): Modifier = this
      fun Modifier.padding(start: Dp, top: Dp, end: Dp, bottom: Dp): Modifier = this
      fun Modifier.padding(paddingValues: PaddingValues): Modifier = this
      fun Modifier.fillMaxSize(fraction: Float = 1f): Modifier = this
      fun Modifier.fillMaxWidth(fraction: Float = 1f): Modifier = this
      fun Modifier.fillMaxHeight(fraction: Float = 1f): Modifier = this
      fun Modifier.size(size: Dp): Modifier = this
      fun Modifier.size(width: Dp, height: Dp): Modifier = this
      fun Modifier.width(width: Dp): Modifier = this
      fun Modifier.height(height: Dp): Modifier = this
      fun Modifier.wrapContentSize(align: Alignment = Alignment.Center, unbounded: Boolean = false): Modifier = this
      interface RowScope {
        fun Modifier.weight(weight: Float, fill: Boolean = true): Modifier
        fun Modifier.align(alignment: Alignment.Vertical): Modifier
      }
      interface ColumnScope {
        fun Modifier.weight(weight: Float, fill: Boolean = true): Modifier
        fun Modifier.align(alignment: Alignment.Horizontal): Modifier
      }
      interface BoxScope {
        fun Modifier.align(alignment: Alignment): Modifier
        fun Modifier.matchParentSize(): Modifier
      }
    """,
    "Foundation.kt" to """
      package androidx.compose.foundation
      import androidx.compose.ui.Modifier
      import androidx.compose.ui.graphics.Color
      import androidx.compose.ui.graphics.RectangleShape
      import androidx.compose.ui.graphics.Shape
      fun Modifier.background(color: Color, shape: Shape = RectangleShape): Modifier = this
    """,
    "Draw.kt" to """
      package androidx.compose.ui.draw
      import androidx.compose.ui.Modifier
      import androidx.compose.ui.graphics.Shape
      fun Modifier.clip(shape: Shape): Modifier = this
    """,
    "State.kt" to """
      package androidx.compose.runtime
      interface State<T> { val value: T }
    """,
    "Flow.kt" to """
      package kotlinx.coroutines.flow
      interface StateFlow<T>
    """,
    "Lifecycle.kt" to """
      package androidx.lifecycle
      interface LifecycleOwner
      abstract class Lifecycle { enum class State { STARTED } }
    """,
  )

  /** The two curated value-EXIT targets in their hand-lowered (post-Compose, KN-klib) shape. */
  private val curatedLoweredValueExits = mapOf(
    "LifecycleCompose.kt" to """
      package androidx.lifecycle.compose
      import androidx.compose.runtime.Composer
      import androidx.compose.runtime.State
      import androidx.lifecycle.Lifecycle
      import androidx.lifecycle.LifecycleOwner
      import kotlin.coroutines.CoroutineContext
      import kotlinx.coroutines.flow.StateFlow
      fun <T> StateFlow<T>.collectAsStateWithLifecycle(
        lifecycleOwner: LifecycleOwner,
        minActiveState: Lifecycle.State,
        context: CoroutineContext,
        `${'$'}composer`: Composer,
        `${'$'}changed`: Int,
        `${'$'}default`: Int,
      ): State<T> = error("stub")
    """,
    "SnapshotFlow.kt" to """
      package androidx.compose.runtime
      import kotlin.coroutines.CoroutineContext
      import kotlinx.coroutines.flow.StateFlow
      fun <T> StateFlow<T>.collectAsState(
        context: CoroutineContext,
        `${'$'}composer`: Composer,
        `${'$'}changed`: Int,
        `${'$'}default`: Int,
      ): State<T> = error("stub")
    """,
  )

  /**
   * The `animate*AsState(target)` families in their hand-lowered (post-Compose, KN-klib) shape: a required first
   * `targetValue` param + defaulted trailing (`animationSpec`/`label`/...), the `$composer`/`$changed`/`$default`
   * synthetics. `animateColorAsState` in `androidx.compose.animation`, the rest in `androidx.compose.animation.core`.
   * Each family also carries the deprecated-hidden label-less overload; the resolution must pick the current
   * (non-`@Deprecated`) one (else `singleOrNull` sees two and skips).
   */
  private val animateLoweredExits = mapOf(
    "AnimationCore.kt" to """
      package androidx.compose.animation.core
      import androidx.compose.runtime.Composer
      import androidx.compose.runtime.State
      import androidx.compose.ui.unit.Dp
      interface AnimationSpec<T>
      fun animateFloatAsState(
        targetValue: Float,
        animationSpec: AnimationSpec<Float>,
        visibilityThreshold: Float,
        label: String,
        finishedListener: ((Float) -> Unit)?,
        `${'$'}composer`: Composer,
        `${'$'}changed`: Int,
        `${'$'}default`: Int,
      ): State<Float> = error("stub")
      @Deprecated("old", level = DeprecationLevel.HIDDEN)
      fun animateFloatAsState(
        targetValue: Float,
        animationSpec: AnimationSpec<Float>,
        visibilityThreshold: Float,
        finishedListener: ((Float) -> Unit)?,
        `${'$'}composer`: Composer,
        `${'$'}changed`: Int,
        `${'$'}default`: Int,
      ): State<Float> = error("stub")
      fun animateDpAsState(
        targetValue: Dp,
        animationSpec: AnimationSpec<Dp>,
        label: String,
        finishedListener: ((Dp) -> Unit)?,
        `${'$'}composer`: Composer,
        `${'$'}changed`: Int,
        `${'$'}default`: Int,
      ): State<Dp> = error("stub")
    """,
    "AnimationColor.kt" to """
      package androidx.compose.animation
      import androidx.compose.animation.core.AnimationSpec
      import androidx.compose.runtime.Composer
      import androidx.compose.runtime.State
      import androidx.compose.ui.graphics.Color
      fun animateColorAsState(
        targetValue: Color,
        animationSpec: AnimationSpec<Color>,
        label: String,
        finishedListener: ((Color) -> Unit)?,
        `${'$'}composer`: Composer,
        `${'$'}changed`: Int,
        `${'$'}default`: Int,
      ): State<Color> = error("stub")
      @Deprecated("old", level = DeprecationLevel.HIDDEN)
      fun animateColorAsState(
        targetValue: Color,
        animationSpec: AnimationSpec<Color>,
        finishedListener: ((Color) -> Unit)?,
        `${'$'}composer`: Composer,
        `${'$'}changed`: Int,
        `${'$'}default`: Int,
      ): State<Color> = error("stub")
    """,
  )

  /**
   * The full curated registration table, the exact id-contract strings (no spaces):
   *  - op-13 factories: the producer's `registeredFnId`, the declared signature with the extension receiver first
   *    (`argCount` varies per call site, the id does not); a member (`Modifier.then`) carries its class fq with
   *    the dispatch receiver not in the signature;
   *  - op-14 value EXITs: receiver-only (`composableValueCallOps` bails on any supplied user arg);
   *  - the getter formula for `State.value`; the pinned companion-accessor string.
   * Asserted baked + printed.
   */
  private val curatedIdStrings = listOf(
    "androidx.compose.foundation.layout.padding(androidx.compose.ui.Modifier,androidx.compose.ui.unit.Dp)",
    "androidx.compose.foundation.layout.padding(androidx.compose.ui.Modifier,androidx.compose.ui.unit.Dp,androidx.compose.ui.unit.Dp)",
    "androidx.compose.foundation.layout.padding(androidx.compose.ui.Modifier,androidx.compose.foundation.layout.PaddingValues)",
    "androidx.compose.foundation.layout.fillMaxSize(androidx.compose.ui.Modifier,kotlin.Float)",
    "androidx.compose.foundation.layout.fillMaxWidth(androidx.compose.ui.Modifier,kotlin.Float)",
    "androidx.compose.foundation.layout.fillMaxHeight(androidx.compose.ui.Modifier,kotlin.Float)",
    "androidx.compose.foundation.layout.size(androidx.compose.ui.Modifier,androidx.compose.ui.unit.Dp)",
    "androidx.compose.foundation.layout.size(androidx.compose.ui.Modifier,androidx.compose.ui.unit.Dp,androidx.compose.ui.unit.Dp)",
    "androidx.compose.foundation.layout.width(androidx.compose.ui.Modifier,androidx.compose.ui.unit.Dp)",
    "androidx.compose.foundation.layout.height(androidx.compose.ui.Modifier,androidx.compose.ui.unit.Dp)",
    "androidx.compose.foundation.layout.wrapContentSize(androidx.compose.ui.Modifier,androidx.compose.ui.Alignment,kotlin.Boolean)",
    "androidx.compose.foundation.background(androidx.compose.ui.Modifier,androidx.compose.ui.graphics.Color,androidx.compose.ui.graphics.Shape)",
    "androidx.compose.ui.draw.clip(androidx.compose.ui.Modifier,androidx.compose.ui.graphics.Shape)",
    "androidx.compose.ui.Modifier.then(androidx.compose.ui.Modifier)",
    // Op-18: the curated scope members (member extensions: dispatch = the scope = `args[0]` from the nested
    // stream's params[0], extension = Modifier = `args[1]`), the `this`-scoped Modifier factories a Box/Row/Column
    // content body calls. Id formula: class fq + name, extension type first in the signature.
    "androidx.compose.foundation.layout.RowScope.weight(androidx.compose.ui.Modifier,kotlin.Float,kotlin.Boolean)",
    "androidx.compose.foundation.layout.RowScope.align(androidx.compose.ui.Modifier,androidx.compose.ui.Alignment.Vertical)",
    "androidx.compose.foundation.layout.ColumnScope.weight(androidx.compose.ui.Modifier,kotlin.Float,kotlin.Boolean)",
    "androidx.compose.foundation.layout.ColumnScope.align(androidx.compose.ui.Modifier,androidx.compose.ui.Alignment.Horizontal)",
    "androidx.compose.foundation.layout.BoxScope.align(androidx.compose.ui.Modifier,androidx.compose.ui.Alignment)",
    "androidx.compose.foundation.layout.BoxScope.matchParentSize(androidx.compose.ui.Modifier)",
    "androidx.compose.ui.Modifier.Companion()",
    "androidx.compose.runtime.State.value",
    "androidx.lifecycle.compose.collectAsStateWithLifecycle(kotlinx.coroutines.flow.StateFlow)",
    "androidx.compose.runtime.collectAsState(kotlinx.coroutines.flow.StateFlow)",
  )

  @Test fun `curated modifier factories, state getter and value EXITs registered with contract ids`() {
    val r = compile(
      "curated",
      "curated-ui",
      curatedRegistries + curatedComposeSurface + curatedLoweredValueExits + compositionLocalRuntime + mapOf(thunkSource),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val facadeText = generatedFacadeText(r)
    assertTrue("the registrar must reference HotSwanFunctionRegistry", facadeText.contains("HotSwanFunctionRegistry"))
    assertTrue("the registrar must reference HotSwanValueExitRegistry", facadeText.contains("HotSwanValueExitRegistry"))
    // Every curated id baked as a constant-pool int per the shared formula; the registered list, printed.
    for (s in curatedIdStrings) {
      println("[curated-id] ${"%11d".format(s.hashCode())}  <-  $s")
      assertTrue("curated id must be baked: $s (${s.hashCode()})", containsIntConstant(facadeText, s.hashCode()))
    }
    // Negatives: un-curated shapes must not be registered: the 4-sided padding overload (exact-signature overload
    // discrimination), scoped `RowScope.weight` (deliberately skipped), and supplied-arity id variants (one
    // declared-signature id serves every call arity, no per-arity ids).
    assertFalse(
      "the 4-sided padding overload must NOT be registered",
      containsIntConstant(
        facadeText,
        (
          "androidx.compose.foundation.layout.padding(androidx.compose.ui.Modifier," +
            "androidx.compose.ui.unit.Dp,androidx.compose.ui.unit.Dp,androidx.compose.ui.unit.Dp,androidx.compose.ui.unit.Dp)"
          ).hashCode(),
      ),
    )
    assertFalse(
      "RowScope.weight must be keyed by its SCOPE-class member id, never a top-level-extension form",
      containsIntConstant(facadeText, "androidx.compose.foundation.layout.weight(androidx.compose.ui.Modifier,kotlin.Float)".hashCode()),
    )
    assertFalse(
      "background must NOT get a supplied-arity (color-only) id variant",
      containsIntConstant(
        facadeText,
        "androidx.compose.foundation.background(androidx.compose.ui.Modifier,androidx.compose.ui.graphics.Color)".hashCode(),
      ),
    )
    assertFalse(
      "fillMaxSize must NOT get a receiver-only id variant",
      containsIntConstant(facadeText, "androidx.compose.foundation.layout.fillMaxSize(androidx.compose.ui.Modifier)".hashCode()),
    )
    assertFalse(
      "the op-14 value-EXIT id is RECEIVER-ONLY — no full-declared-signature variant",
      containsIntConstant(
        facadeText,
        (
          "androidx.lifecycle.compose.collectAsStateWithLifecycle(kotlinx.coroutines.flow.StateFlow," +
            "androidx.lifecycle.LifecycleOwner,androidx.lifecycle.Lifecycle.State,kotlin.coroutines.CoroutineContext)"
          ).hashCode(),
      ),
    )
    // The value-EXIT invoker threads a composer: its lowered lambda shape is (args, Composer, changed) -> Any?;
    // assert the exact JVM descriptor (Array + Composer + int returning Object) was emitted. (The leaf EXIT
    // invoker shape returns V and the getter invoker takes no Composer, so this tail is value-EXIT-only.)
    assertTrue(
      "the value-EXIT invoker must thread a composer ((args, Composer, changed) -> Any?)",
      facadeText.contains("[Ljava/lang/Object;Landroidx/compose/runtime/Composer;I)Ljava/lang/Object;"),
    )
    assertTrue("the invoker must CALL the lowered target", facadeText.contains("collectAsStateWithLifecycle"))
  }

  @Test fun `curated registries absent - curated fills skip gracefully and the build stays green`() {
    val r = compile("curated-old", "curated-old-ui", curatedComposeSurface + curatedLoweredValueExits + mapOf(thunkSource))
    assertTrue("compile must succeed on an older runtime (graceful skip): ${r.errors}", r.exitOk)
    val facadeText = generatedFacadeText(r)
    assertTrue("the thunk fill must still be present", facadeText.contains("HotSwanExitRegistry"))
    assertFalse("no HotSwanFunctionRegistry reference may be emitted", facadeText.contains("HotSwanFunctionRegistry"))
    assertFalse("no HotSwanValueExitRegistry reference may be emitted", facadeText.contains("HotSwanValueExitRegistry"))
    assertFalse(
      "no curated factory id may be baked when the registries are absent",
      containsIntConstant(facadeText, "androidx.compose.foundation.layout.padding(androidx.compose.ui.Modifier,androidx.compose.ui.unit.Dp)".hashCode()),
    )
    assertFalse(
      "no State getter id may be baked when HotSwanGetterRegistry is absent",
      containsIntConstant(facadeText, "androidx.compose.runtime.State.value".hashCode()),
    )
  }

  @Test fun `un-lowered value-EXIT target is not registered - the lowered-shape guard`() {
    // The same extension in its unlowered (source-metadata) shape, with no `$composer`. This is what a JVM-jar
    // dependency @Composable resolves to; a call built against it would target a signature that does not exist
    // in the compiled artifact, so the guard must skip the entry (and the build stays green).
    val unlowered = mapOf(
      "LifecycleCompose.kt" to """
        package androidx.lifecycle.compose
        import androidx.compose.runtime.State
        import androidx.lifecycle.Lifecycle
        import androidx.lifecycle.LifecycleOwner
        import kotlin.coroutines.CoroutineContext
        import kotlinx.coroutines.flow.StateFlow
        fun <T> StateFlow<T>.collectAsStateWithLifecycle(
          lifecycleOwner: LifecycleOwner,
          minActiveState: Lifecycle.State,
          context: CoroutineContext,
        ): State<T> = error("stub")
      """,
    )
    val r = compile("curated-unlowered", "curated-unlowered-ui", curatedRegistries + curatedComposeSurface + unlowered + mapOf(thunkSource))
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val facadeText = generatedFacadeText(r)
    assertFalse(
      "an un-lowered target must NOT be registered as a value EXIT",
      containsIntConstant(
        facadeText,
        "androidx.lifecycle.compose.collectAsStateWithLifecycle(kotlinx.coroutines.flow.StateFlow)".hashCode(),
      ),
    )
    // The curated Modifier factories (plain functions, no lowering involved) still register fine.
    assertTrue("the factory fills must be unaffected", facadeText.contains("HotSwanFunctionRegistry"))
    assertTrue(
      "padding(Dp) must still be registered",
      containsIntConstant(facadeText, "androidx.compose.foundation.layout.padding(androidx.compose.ui.Modifier,androidx.compose.ui.unit.Dp)".hashCode()),
    )
  }

  // ── 10b. Compose-MP resource value-EXITs + Res.* accessor auto-registration ────────────────────────────

  /** The lowered (post-Compose) resource value-EXITs, the resource classes, and Painter. */
  private val resourceSurface = mapOf(
    "Painter.kt" to """
      package androidx.compose.ui.graphics.painter
      class Painter
    """,
    "Resources.kt" to """
      package org.jetbrains.compose.resources
      import androidx.compose.runtime.Composer
      import androidx.compose.ui.graphics.painter.Painter
      class StringResource(val key: String)
      class DrawableResource(val key: String)
      // No-formatArgs overloads (the curated shapes) in their hand-LOWERED (post-Compose) shape.
      fun stringResource(resource: StringResource, `${'$'}composer`: Composer, `${'$'}changed`: Int): String = resource.key
      fun painterResource(resource: DrawableResource, `${'$'}composer`: Composer, `${'$'}changed`: Int): Painter = Painter()
      // The vararg-formatArgs overload (a DIFFERENT declaration) — the curated resolution must NOT pick it.
      fun stringResource(resource: StringResource, vararg formatArgs: Any, `${'$'}composer`: Composer, `${'$'}changed`: Int): String = resource.key
    """,
  )

  /**
   * The generated `Res.string`/`Res.drawable` objects + accessors, and a blanket composable body that reads them.
   * The body visitor auto-collects the accessor reads inside the lowered composable.
   */
  private val resourceUsage = mapOf(
    "Res.kt" to """
      package demo.generated.resources
      import org.jetbrains.compose.resources.StringResource
      import org.jetbrains.compose.resources.DrawableResource
      object Res {
        object string
        object drawable
      }
      val Res.string.hello: StringResource get() = StringResource("hello")
      val Res.drawable.logo: DrawableResource get() = DrawableResource("logo")
    """,
    "Screen.kt" to """
      package demo
      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.Composer
      import androidx.compose.ui.graphics.painter.Painter
      import demo.generated.resources.Res
      import demo.generated.resources.hello
      import demo.generated.resources.logo
      import org.jetbrains.compose.resources.stringResource
      import org.jetbrains.compose.resources.painterResource
      @Composable
      fun ResScreen(`${'$'}composer`: Composer): String {
        val s = stringResource(Res.string.hello, `${'$'}composer`, 0)
        val p: Painter = painterResource(Res.drawable.logo, `${'$'}composer`, 0)
        return s
      }
    """,
  )

  @Test fun `resource value EXITs and Res accessor getters register with contract ids`() {
    val r = compile(
      "res",
      "res-ui",
      curatedRegistries + resourceSurface + resourceUsage + compositionLocalRuntime + mapOf(composableAnnotationSource),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val facadeText = generatedFacadeText(r)
    assertTrue("the registrar must reference HotSwanValueExitRegistry", facadeText.contains("HotSwanValueExitRegistry"))
    assertTrue("the registrar must reference HotSwanFunctionRegistry (the accessor zero-arg reads)", facadeText.contains("HotSwanFunctionRegistry"))

    // The two resource value-EXIT ids: receiver-only over the single value param (byte-identical to the producer's
    // `resourceValueCallOps` id). Verbatim contract strings.
    val stringExitId = "org.jetbrains.compose.resources.stringResource(org.jetbrains.compose.resources.StringResource)"
    val painterExitId = "org.jetbrains.compose.resources.painterResource(org.jetbrains.compose.resources.DrawableResource)"
    assertTrue("stringResource value-EXIT id must be baked ($stringExitId)", containsIntConstant(facadeText, stringExitId.hashCode()))
    assertTrue("painterResource value-EXIT id must be baked ($painterExitId)", containsIntConstant(facadeText, painterExitId.hashCode()))

    // The `Res.string.hello` / `Res.drawable.logo` accessor zero-arg ids: `"<receiver object fq>.<name>()"`.
    val resStringId = "demo.generated.resources.Res.string.hello()"
    val resDrawableId = "demo.generated.resources.Res.drawable.logo()"
    assertTrue("Res.string.hello accessor id must be baked ($resStringId)", containsIntConstant(facadeText, resStringId.hashCode()))
    assertTrue("Res.drawable.logo accessor id must be baked ($resDrawableId)", containsIntConstant(facadeText, resDrawableId.hashCode()))

    // The value-EXIT invoker threads a composer ((args, Composer, changed) -> Any?); the resource EXITs use the
    // same `HotSwanValueExitRegistry` invoker descriptor as collectAsState*.
    assertTrue(
      "the resource value-EXIT invoker must thread a composer",
      facadeText.contains("[Ljava/lang/Object;Landroidx/compose/runtime/Composer;I)Ljava/lang/Object;"),
    )
    assertTrue("the invoker must CALL the lowered stringResource target", facadeText.contains("stringResource"))

    // Negative: the full-signature id variants must not appear (op-14 is receiver-only), nor a formatArgs
    // (2-param) variant (the vararg overload is out of scope).
    assertFalse(
      "no full-declared-signature stringResource id (receiver-only contract)",
      containsIntConstant(
        facadeText,
        "org.jetbrains.compose.resources.stringResource(org.jetbrains.compose.resources.StringResource,kotlin.Array)".hashCode(),
      ),
    )
  }

  @Test fun `resource EXITs skip gracefully when the value-exit registry is absent`() {
    // No `HotSwanValueExitRegistry` on the classpath (older runtime): the resource EXITs skip, build green.
    val r = compile(
      "res-old",
      "res-old-ui",
      resourceSurface + resourceUsage + compositionLocalRuntime + mapOf(composableAnnotationSource),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed on an older runtime (graceful skip): ${r.errors}", r.exitOk)
    val facadeText = generatedFacadeText(r)
    assertFalse("no HotSwanValueExitRegistry reference may be emitted", facadeText.contains("HotSwanValueExitRegistry"))
    assertFalse(
      "no resource value-EXIT id may be baked when the registry is absent",
      containsIntConstant(
        facadeText,
        "org.jetbrains.compose.resources.stringResource(org.jetbrains.compose.resources.StringResource)".hashCode(),
      ),
    )
  }

  // ── 10c. arg-forwarding `animate*AsState(target)` value-EXIT registration ──────────────────────────────

  @Test fun `animate AsState families register as arg-carrying value EXITs with the target-typed id`() {
    val r = compile(
      "anim",
      "anim-ui",
      curatedRegistries + curatedComposeSurface + animateLoweredExits + compositionLocalRuntime + mapOf(thunkSource),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val facadeText = generatedFacadeText(r)
    assertTrue("the registrar must reference HotSwanValueExitRegistry", facadeText.contains("HotSwanValueExitRegistry"))

    // The op-14 id includes the supplied value-param (the animation target) type, `"<pkg>.<name>(<targetFq>)"`,
    // byte-identical to the producer's `animateAsStateValueCallOps`. The id being baked at all shows the current
    // (non-@Deprecated) overload resolved: had `singleOrNull` seen the deprecated sibling too, the family would
    // have been skipped (id absent).
    val colorId = "androidx.compose.animation.animateColorAsState(androidx.compose.ui.graphics.Color)"
    val dpId = "androidx.compose.animation.core.animateDpAsState(androidx.compose.ui.unit.Dp)"
    val floatId = "androidx.compose.animation.core.animateFloatAsState(kotlin.Float)"
    assertTrue("animateColorAsState id must be baked ($colorId)", containsIntConstant(facadeText, colorId.hashCode()))
    assertTrue("animateDpAsState id must be baked ($dpId)", containsIntConstant(facadeText, dpId.hashCode()))
    assertTrue("animateFloatAsState id must be baked ($floatId)", containsIntConstant(facadeText, floatId.hashCode()))

    // The arg-carrying invoker threads a composer ((args, Composer, changed) -> Any?), the same
    // HotSwanValueExitRegistry invoker descriptor as the collectAsState and resource EXITs, and calls the lowered target
    // (so the reference is to the klib-stable lowered `$default`-carrying symbol, not a private one).
    assertTrue(
      "the animate value-EXIT invoker must thread a composer",
      facadeText.contains("[Ljava/lang/Object;Landroidx/compose/runtime/Composer;I)Ljava/lang/Object;"),
    )
    assertTrue("the invoker must CALL the lowered animateColorAsState target", facadeText.contains("animateColorAsState"))

    // Negative: the id is not the full declared signature (only the target type rides it): a
    // `(target, animationSpec, label, finishedListener)` id variant must not appear.
    assertFalse(
      "no full-declared-signature animateColorAsState id (only the target type rides the id)",
      containsIntConstant(
        facadeText,
        (
          "androidx.compose.animation.animateColorAsState(androidx.compose.ui.graphics.Color," +
            "androidx.compose.animation.core.AnimationSpec,kotlin.String,kotlin.Function1)"
          ).hashCode(),
      ),
    )
  }

  @Test fun `animate AsState families skip gracefully when the value-exit registry is absent`() {
    // No `HotSwanValueExitRegistry` (older runtime): the animate EXITs skip, build stays green.
    val r = compile(
      "anim-old",
      "anim-old-ui",
      curatedComposeSurface + animateLoweredExits + compositionLocalRuntime + mapOf(thunkSource),
    )
    assertTrue("compile must succeed on an older runtime (graceful skip): ${r.errors}", r.exitOk)
    val facadeText = generatedFacadeText(r)
    assertFalse("no HotSwanValueExitRegistry reference may be emitted", facadeText.contains("HotSwanValueExitRegistry"))
    assertFalse(
      "no animate value-EXIT id may be baked when the registry is absent",
      containsIntConstant(
        facadeText,
        "androidx.compose.animation.animateColorAsState(androidx.compose.ui.graphics.Color)".hashCode(),
      ),
    )
  }

  // ── 11. containing-file identity is per-fragment unique (KN multi-fragment klib collision) ─────────────

  /**
   * The synthesized registrar's containing file must be named after the function (same per-fragment hash), not the
   * K2 default `__GENERATED__CALLABLES__.kt`. With the default, two qualifying source-set fragments of one KMP
   * compile serialize two klib files with an identical (package, fileName) identity and Kotlin/Native codegen
   * emits only one (non-deterministically), leaving `_kfun:...hotSwanGeneratedExitRegistrar_<hash>` undefined at
   * app link / warm-restart dlopen. JVM-observable proxy: the file facade class is derived from the file name, so
   * it must be `HotSwanGeneratedExitRegistrar_<hash>Kt` (per-module unique), never `__GENERATED__CALLABLES__Kt`.
   */
  @Test fun `synthesized registrar file identity carries the per-module hash - facade named after the function`() {
    val a = compile("file-id-a", "ui-components", mapOf(thunkSource))
    val b = compile("file-id-b", "core", mapOf(thunkSource))
    assertTrue("compile must succeed: ${a.errors}", a.exitOk)

    fun facadeOf(r: K2PluginCompiler.Result): String {
      val facades = r.emittedClassInternalNames().filter { it.startsWith(generatedPkgDir) }
      assertEquals("exactly one facade class under the generated package: $facades", 1, facades.size)
      return facades.single().substringAfterLast('/')
    }
    val facadeA = facadeOf(a)
    val facadeB = facadeOf(b)

    // Named after the function (capitalized file facade of `<fnName>.kt`): the hash rides into the file.
    val fnA = generatedFqName(a)!!.substringAfterLast('.')
    assertEquals("facade must derive from the function-named file", fnA.replaceFirstChar { it.uppercaseChar() } + "Kt", facadeA)
    assertFalse("the colliding K2 default file name must NOT be used: $facadeA", facadeA.contains("__GENERATED__CALLABLES__"))
    // Distinct modules give distinct file identities (the KN one-klib multi-fragment guarantee).
    assertNotEquals("file facades must be per-module unique", facadeA, facadeB)
  }

  // ── 12. a multi-content thunk registers through registerMultiContent (op-37) ───────────────────────────

  @Test fun `a two-content thunk registers via registerMultiContent under its funKey`() {
    val r = compile(
      "multi-content",
      "multi-ui",
      mapOf(
        thunkSource,
        "Multi.kt" to """
          package demo
          import androidx.compose.runtime.Composer
          import com.skydoves.compose.hotswan.reload.ComposableThunk
          @ComposableThunk
          fun HeaderBar(
            title: String,
            startContent: (Composer, Int) -> Unit,
            endContent: (Composer, Int) -> Unit,
            composer: Composer,
          ) {}
        """,
      ),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val facadeText = generatedFacadeText(r)
    assertTrue(
      "the registrar body must call registerMultiContent — a multi-content thunk cannot ride the " +
        "single-content slot",
      facadeText.contains("registerMultiContent"),
    )
    assertTrue(
      "the multi registration must key the thunk's funKey (source params incl. both Function2 slots)",
      containsIntConstant(facadeText, "demo.HeaderBar(kotlin.String,kotlin.Function2,kotlin.Function2)".hashCode()),
    )
  }
}
