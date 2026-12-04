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
@file:OptIn(org.jetbrains.kotlin.K1Deprecation::class)

package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.config.addKotlinSourceRoot
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.cli.jvm.config.addJvmClasspathRoots
import org.jetbrains.kotlin.cli.jvm.config.configureJdkClasspathRoots
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.ApiVersion
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.JVMConfigurationKeys
import org.jetbrains.kotlin.config.JvmTarget
import org.jetbrains.kotlin.config.LanguageVersion
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Golden tests for the cross-module `@Composable` theme accessor.
 *
 * `MaterialTheme.colorScheme`, `MaterialTheme.typography` and similar design-system accessors are a
 * `@Composable` property getter on an `object` living in another Gradle module. Nearly every real screen reads
 * its theme, so declining these keeps iOS op-stream coverage near zero for any app with a design system in a
 * separate module.
 *
 * [OpStreamProducer]'s `inlinedCurrentLocalId` reads the accessor's IR body and collapses
 * `get() = LocalX.current` to one `OP_CONSUME_COMPOSITION_LOCAL`. A cross-module accessor has no body to read;
 * see `composestubs/ExternalThemeStubs.kt` for the mechanism and why it is target-independent.
 *
 * The fixture is trustworthy because `ExternalTheme` lives in `composestubs/`, which Gradle compiles into the
 * test classpath, so the in-process compiler resolves it as a bodyless lazy accessor: the real consumer-build
 * condition. Other producer goldens declare their `object TestTheme` inside the compiled snippet, so their
 * accessor has a readable body and cannot express this shape.
 *
 * `composableSingletonGetterOps`, the `@Composable` twin of `singletonValReadOps`, emits a zero-arg op-14
 * value exit `[OP_INVOKE_COMPOSABLE_VALUE, hash("<owner>.<name>()"), 0]` whose registrar half
 * (`ComposableThunkInjector.autoComposableGetterExitEntry`, pinned by `ComposableGetterExitRegistrationTest`)
 * invokes the real accessor with the block's live composer. No body is needed, nothing is baked, and an
 * unregistered id install-rejects rather than silently rendering a stale value.
 *
 * Reverting only `composableSingletonGetterOps` (or its two call sites in `stackablePushOps`/`argSource`)
 * turns every positive here `null`. The negatives and the same-module control do not depend on it.
 */
class OpStreamProducerCrossModuleThemeGoldenTest {

  // ── Opcodes: the exact runtime ints (drift in either half breaks these goldens).
  private val OP_LOAD_PARAM = 8
  private val OP_INVOKE_COMPOSABLE_STACK = 9
  private val OP_CONSUME_COMPOSITION_LOCAL = 10
  private val OP_INVOKE_GETTER = 11
  private val OP_INVOKE_COMPOSABLE_VALUE = 14

  // ── The id contract, re-derived here from the verbatim strings (the registrar half derives the same ints
  //    from the same declarations, as in every other golden in this module).
  private val THEME_COLORS_EXIT_ID = "com.skydoves.compose.hotswan.extstubs.ExternalTheme.colors()".hashCode()
  private val THEME_TYPOGRAPHY_EXIT_ID =
    "com.skydoves.compose.hotswan.extstubs.ExternalTheme.typography()".hashCode()

  /** The top-level `@Composable val` branch: the id is owned by the package, not by an object. */
  private val TOP_LEVEL_ACCENT_EXIT_ID = "com.skydoves.compose.hotswan.reload.sameModuleAccent()".hashCode()

  // ── The op-11 hop ids for the member reads off the exit's result (`"<class fq>.<prop>"`).
  private val EXT_COLORS_PRIMARY_ID = "com.skydoves.compose.hotswan.extstubs.ExtColors.primary".hashCode()
  private val EXT_COLORS_ACCENT_ID = "com.skydoves.compose.hotswan.extstubs.ExtColors.accent".hashCode()
  private val EXT_TYPOGRAPHY_H1_ID = "com.skydoves.compose.hotswan.extstubs.ExtTypography.h1".hashCode()

  // ── Exit-target ids: the `"<fqName>(<sig>)".hashCode()` formula.
  private val STYLE_SINK_ID =
    "com.skydoves.compose.hotswan.reload.StyleSink(com.skydoves.compose.hotswan.extstubs.ExtStyle)".hashCode()
  private val COLORS_SINK_ID =
    "com.skydoves.compose.hotswan.reload.ColorsSink(com.skydoves.compose.hotswan.extstubs.ExtColors)".hashCode()

  // ── The same-module control's op-10 local id (`"<local val property fqName>".hashCode()`).
  private val LOCAL_SAME_MODULE_COLORS_ID = "com.skydoves.compose.hotswan.reload.LocalSameModuleColors".hashCode()

  private val fixtures = mapOf(
    "CrossModuleThemeFixtures.kt" to """
      package com.skydoves.compose.hotswan.reload

      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.staticCompositionLocalOf
      import com.skydoves.compose.hotswan.extstubs.ExtColors
      import com.skydoves.compose.hotswan.extstubs.ExtStyle
      import com.skydoves.compose.hotswan.extstubs.ExternalNotASingletonTheme
      import com.skydoves.compose.hotswan.extstubs.ExternalTheme
      import com.skydoves.compose.hotswan.extstubs.externalAccent
      import com.skydoves.compose.hotswan.extstubs.externalThemedColors

      @Composable fun StyleSink(s: ExtStyle) { }
      @Composable fun ColorsSink(c: ExtColors) { }

      // ── POSITIVE — the real-world shapes ──
      // (1) The whole token object as an EXIT argument: the accessor alone, argCount 0.
      @Composable fun ThemeObjectHost() { ColorsSink(ExternalTheme.colors) }
      // (2) THE end-to-end shape — `MaterialTheme.colorScheme.primary` / `AppTheme.colors.primaryText`:
      //     the op-14 accessor EXIT then an op-11 member hop off its result. Covering the accessor without
      //     the hop would leave the composable declined, so this is the assertion that matters.
      @Composable fun ThemeMemberHopHost() { StyleSink(ExternalTheme.colors.primary) }
      // (3) A second accessor on the same object, proving the id is per-PROPERTY not per-object.
      @Composable fun ThemeTypographyHopHost() { StyleSink(ExternalTheme.typography.h1) }
      // (4) The read bound to a local first (`val c = MaterialTheme.colorScheme; … c.accent`).
      @Composable fun ThemeStoredLocalHost() {
        val c = ExternalTheme.colors
        StyleSink(c.accent)
      }
      // (5) Two theme reads in ONE body — each an independent zero-arg EXIT, no arg-stack interference.
      @Composable fun TwoThemeReadsHost() {
        StyleSink(ExternalTheme.colors.accent)
        StyleSink(ExternalTheme.typography.h1)
      }
      // (6) A TOP-LEVEL `@Composable val` — the OTHER admitted container, whose id is owned by the PACKAGE
      //     rather than an object, and whose read pushes NO receiver at all. Its body is deliberately NOT a
      //     bare `.current` read, so `inlinedCurrentLocalId` declines and this branch is what serves it.
      //     Declared same-module so the branch is pinned on a fixture this file owns; the cross-module
      //     shape (`BailCrossModuleTopLevelVal`) converts the same way, as on the real iOS leg (app-level
      //     `Shapes`/`Typography`/font vals).
      val sameModuleAccent: ExtStyle
        @Composable get() = LocalSameModuleColors.current.accent
      @Composable fun TopLevelThemeValHost() { StyleSink(sameModuleAccent) }

      // ── The SAME-MODULE CONTROL — must stay byte-identical on the op-10 CL-inline path ──
      // The accessor's body IS readable here, so `inlinedCurrentLocalId` still wins and collapses the read to
      // a single composition-local consume. If the accessor EXIT displaced it, the cheaper op-10 encoding (and
      // every existing golden that pins it) would silently change.
      val LocalSameModuleColors = staticCompositionLocalOf { ExtColors(ExtStyle("a"), ExtStyle("b")) }
      object SameModuleTheme {
        val colors: ExtColors
          @Composable get() = LocalSameModuleColors.current
      }
      @Composable fun SameModuleThemeHost() { StyleSink(SameModuleTheme.colors.primary) }

      // ── Pinned NEGATIVES — each mirrors a registrar-side admission guard ──
      // (a) a `@Composable` getter on a plain CLASS: the receiver is not a discarded-safe singleton.
      @Composable fun BailNonSingletonTheme(t: ExternalNotASingletonTheme) { StyleSink(t.colors.primary) }
      // (b) an EXTENSION `@Composable val`: an extension receiver is not the zero-arg op-14 contract.
      @Composable fun BailExtensionThemeGetter(s: String) { StyleSink(s.externalThemedColors.primary) }
      // (c) a param forwarded straight through must still take the plain param path (no accessor involved) —
      //     the guard that the accessor EXIT did not widen anything it should not have.
      @Composable fun PlainParamHost(s: ExtStyle) { StyleSink(s) }
      // (d) a CROSS-MODULE TOP-LEVEL `@Composable val`: its accessor keeps its package-fragment parent at
      //     IR-extension time, as in a KN klib, so it converts under its package-owned id; see
      //     `ExternalThemeStubs.externalAccent`.
      @Composable fun BailCrossModuleTopLevelVal() { StyleSink(externalAccent) }
    """.trimIndent(),
  )

  /**
   * A cross-module `@Composable` theme accessor converts, and the member hop off its result converts with it.
   */
  @Test
  fun crossModuleThemeAccessor_convertsAsZeroArgValueExit_andTheMemberHopRidesOnIt() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("z2-theme"))
    assertTrue("compile failed: $messages", ok)

    // { ColorsSink(ExternalTheme.colors) }: the accessor alone, argCount 0, nothing pushed for it.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_COMPOSABLE_VALUE,
          THEME_COLORS_EXIT_ID,
          0,
          OP_INVOKE_COMPOSABLE_STACK,
          COLORS_SINK_ID,
          1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("ThemeObjectHost"),
    )

    // { StyleSink(ExternalTheme.colors.primary) }: the end-to-end shape. The op-14 exit pushes the token
    // object; the op-11 hop pops it and pushes the member. Both halves re-execute live on each recompose.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_COMPOSABLE_VALUE,
          THEME_COLORS_EXIT_ID,
          0,
          OP_INVOKE_GETTER,
          EXT_COLORS_PRIMARY_ID,
          OP_INVOKE_COMPOSABLE_STACK,
          STYLE_SINK_ID,
          1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("ThemeMemberHopHost"),
    )

    // The id is per property: `typography` gets its own exit id and its own token class's hop id.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_COMPOSABLE_VALUE,
          THEME_TYPOGRAPHY_EXIT_ID,
          0,
          OP_INVOKE_GETTER,
          EXT_TYPOGRAPHY_H1_ID,
          OP_INVOKE_COMPOSABLE_STACK,
          STYLE_SINK_ID,
          1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("ThemeTypographyHopHost"),
    )
  }

  /**
   * The top-level `@Composable val` container: the branch whose id is owned by the package rather than an
   * object, and whose read pushes no receiver. Such accessors typically construct their value rather than
   * alias a `CompositionLocal`, so `inlinedCurrentLocalId` cannot serve them either.
   *
   * The cross-module variant (`BailCrossModuleTopLevelVal`) converts the same way. Under the K1 harness these
   * tests were first written against, a classpath accessor came re-parented under its JVM file facade and both
   * halves declined it; on K2, which consumers run, the file-facade re-parenting happens in a JVM lowering after
   * the IR extensions, so the extension sees the package fragment a KN klib has.
   */
  @Test
  fun topLevelComposableVal_convertsUnderThePackageOwnedId() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("z2-top-level"))
    assertTrue("compile failed: $messages", ok)

    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_COMPOSABLE_VALUE,
          TOP_LEVEL_ACCENT_EXIT_ID,
          0,
          OP_INVOKE_COMPOSABLE_STACK,
          STYLE_SINK_ID,
          1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("TopLevelThemeValHost"),
    )

    // The cross-module counterpart, under its own package-owned id. The registrar's mirror gate is the same
    // `IrPackageFragment` test, so the id it emits is one the registrar registers.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_COMPOSABLE_VALUE,
          "com.skydoves.compose.hotswan.extstubs.externalAccent()".hashCode(),
          0,
          OP_INVOKE_COMPOSABLE_STACK,
          STYLE_SINK_ID,
          1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("BailCrossModuleTopLevelVal"),
    )
  }

  /** The accessor also flows through the local-slot path and repeats cleanly inside one body. */
  @Test
  fun crossModuleThemeAccessor_flowsThroughStoredLocals_andRepeats() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("z2-theme-locals"))
    assertTrue("compile failed: $messages", ok)

    // { val c = ExternalTheme.colors; StyleSink(c.accent) }: exit → STORE_LOCAL 0 → LOAD_LOCAL 0 → hop.
    val stored = produced.getValue("ThemeStoredLocalHost")
    assertNotNull("the stored-local theme read must convert", stored)
    assertEquals(
      "the stored local must be seeded by the zero-arg accessor EXIT; ops were ${stored!!.ops.toList()}",
      listOf(OP_INVOKE_COMPOSABLE_VALUE, THEME_COLORS_EXIT_ID, 0),
      stored.ops.take(3),
    )
    assertTrue(
      "the member read off the local must be an op-11 hop; ops were ${stored.ops.toList()}",
      stored.ops.toList().windowed(2).contains(listOf(OP_INVOKE_GETTER, EXT_COLORS_ACCENT_ID)),
    )

    // Two independent reads in one body, each argCount 0, so neither disturbs the other's stack balance.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_COMPOSABLE_VALUE, THEME_COLORS_EXIT_ID, 0,
          OP_INVOKE_GETTER, EXT_COLORS_ACCENT_ID,
          OP_INVOKE_COMPOSABLE_STACK, STYLE_SINK_ID, 1,
          OP_INVOKE_COMPOSABLE_VALUE, THEME_TYPOGRAPHY_EXIT_ID, 0,
          OP_INVOKE_GETTER, EXT_TYPOGRAPHY_H1_ID,
          OP_INVOKE_COMPOSABLE_STACK, STYLE_SINK_ID, 1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("TwoThemeReadsHost"),
    )
  }

  /**
   * The same-module accessor must keep taking the cheaper op-10 CompositionLocal-inline path. The getter
   * exit is placed after `stackedChainOps` in both resolvers so this stays byte-identical; a reordering that
   * let it win here would silently re-encode every same-module theme read.
   */
  @Test
  fun sameModuleThemeAccessor_stillInlinesToTheCompositionLocalConsume() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("z2-same-module"))
    assertTrue("compile failed: $messages", ok)

    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_CONSUME_COMPOSITION_LOCAL,
          LOCAL_SAME_MODULE_COLORS_ID,
          OP_INVOKE_GETTER,
          EXT_COLORS_PRIMARY_ID,
          OP_INVOKE_COMPOSABLE_STACK,
          STYLE_SINK_ID,
          1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("SameModuleThemeHost"),
    )
  }

  /** The admission guards, each mirroring a registrar-side one: a divergence would be an install-reject. */
  @Test
  fun negatives_nonSingletonReceiverAndExtensionAccessorStayDeclined() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("z2-negatives"))
    assertTrue("compile failed: $messages", ok)

    assertNull(
      "a `@Composable` getter on a plain class is not a discarded-safe singleton read — it must BAIL",
      produced.getValue("BailNonSingletonTheme"),
    )
    assertNull(
      "an EXTENSION `@Composable val` does not match the zero-arg op-14 contract — it must BAIL",
      produced.getValue("BailExtensionThemeGetter"),
    )
    // …and the getter exit widened nothing else: a plain forwarded param still takes the plain param path.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, STYLE_SINK_ID, 1),
        emptyList(),
        1,
      ),
      produced.getValue("PlainParamHost"),
    )
  }

  /**
   * The mechanism, asserted directly rather than inferred from the goldens above: the cross-module accessor
   * arrives with no IR body, while the same-module one has one. If a future Kotlin deserializes accessor
   * bodies, `inlinedCurrentLocalId` would serve this shape again and the getter exit would become dead
   * weight; this test would then say so.
   */
  @Test
  fun theCrossModuleAccessorHasNoIrBody_whileTheSameModuleOneDoes() {
    val bodies = LinkedHashMap<String, Boolean>()
    val (ok, messages, _) = compileAndProduce(freshWorkDir("accessor-body-probe"), bodies)
    assertTrue("compile failed: $messages", ok)

    assertEquals(
      "the CROSS-module theme accessor must have no IR body — that absence IS what the accessor EXIT covers",
      false,
      bodies["com.skydoves.compose.hotswan.extstubs.ExternalTheme.<get-colors>"],
    )
    assertEquals(
      "sanity: the SAME-module accessor must still have one (else the control above proves nothing)",
      true,
      bodies["com.skydoves.compose.hotswan.reload.SameModuleTheme.<get-colors>"],
    )
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // In-process K2 (FIR) JVM compiler: the same scaffold as the other producer goldens.
  // ─────────────────────────────────────────────────────────────────────────────
  private data class Compiled(
    val success: Boolean,
    val messages: List<String>,
    val produced: Map<String, OpStreamModel?>,
  )

  private fun compileAndProduce(
    workDir: File,
    bodyPresenceSink: MutableMap<String, Boolean>? = null,
  ): Compiled {
    val srcDir = File(workDir, "src").apply { mkdirs() }
    val outDir = File(workDir, "classes").apply { mkdirs() }
    fixtures.forEach { (name, text) -> File(srcDir, name).writeText(text) }

    val messages = mutableListOf<String>()
    val collector = object : MessageCollector {
      override fun clear() {}
      override fun hasErrors(): Boolean = messages.any { it.startsWith("ERROR:") }
      override fun report(
        severity: CompilerMessageSeverity,
        message: String,
        location: CompilerMessageSourceLocation?,
      ) {
        messages += "${severity.name}: $message"
      }
    }

    val produced = LinkedHashMap<String, OpStreamModel?>()
    val disposable = Disposer.newDisposable("OpStreamProducerCrossModuleThemeGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-producer-z2-test-module")
        put(JVMConfigurationKeys.OUTPUT_DIRECTORY, outDir)
        put(JVMConfigurationKeys.JVM_TARGET, JvmTarget.JVM_17)
        put(
          CommonConfigurationKeys.LANGUAGE_VERSION_SETTINGS,
          LanguageVersionSettingsImpl(LanguageVersion.LATEST_STABLE, ApiVersion.LATEST_STABLE),
        )
        addJvmClasspathRoots(hostClasspath())
        addKotlinSourceRoot(srcDir.absolutePath)
        put(JVMConfigurationKeys.JDK_HOME, File(System.getProperty("java.home")))
        configureJdkClasspathRoots()
      }
      configuration.registerIrExtensionsForTest(
        Z2ProducerCaptureExtension(produced, bodyPresenceSink),
      )
      val ok = compileForTest(configuration, disposable)
      return Compiled(ok, messages.toList(), produced.toMap())
    } finally {
      Disposer.dispose(disposable)
    }
  }

  private fun hostClasspath(): List<File> =
    System.getProperty("java.class.path").orEmpty()
      .split(File.pathSeparator)
      .filter { it.isNotBlank() }
      .map { File(it) }
      .filter { it.exists() }

  private fun freshWorkDir(name: String): File =
    File("build/op-stream-producer-test/$name-${System.nanoTime()}").apply {
      deleteRecursively()
      mkdirs()
    }
}

/**
 * Read-only extension: runs the producer over every top-level function and records name → model (or null).
 * When [bodyPresence] is supplied it also resolves the two theme objects and records, per accessor fqName,
 * whether its IR body is present (the direct mechanism probe).
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private class Z2ProducerCaptureExtension(
  private val sink: MutableMap<String, OpStreamModel?>,
  private val bodyPresence: MutableMap<String, Boolean>?,
) : IrGenerationExtension {
  override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
    if (bodyPresence != null) {
      val owners = listOf(
        "com.skydoves.compose.hotswan.extstubs" to "ExternalTheme",
        "com.skydoves.compose.hotswan.reload" to "SameModuleTheme",
      )
      for ((pkg, simpleName) in owners) {
        val cls = pluginContext.referenceClass(ClassId(FqName(pkg), Name.identifier(simpleName))) ?: continue
        val prop = cls.owner.declarations.filterIsInstance<IrProperty>()
          .firstOrNull { it.name.asString() == "colors" } ?: continue
        val getter = prop.getter ?: continue
        bodyPresence["$pkg.$simpleName.<get-colors>"] = getter.body != null
      }
    }
    for (file in moduleFragment.files) {
      for (decl in file.declarations) {
        if (decl is IrSimpleFunction) {
          sink[decl.name.asString()] = OpStreamProducer.bodyToOpStream(decl)
        }
      }
    }
  }
}
