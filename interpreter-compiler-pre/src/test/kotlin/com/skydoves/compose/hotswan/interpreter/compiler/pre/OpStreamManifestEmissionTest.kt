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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Gate for [OpStreamManifestExtension] and [OpStreamManifestWriter]. Compiles the same fixture shapes as
 * [OpStreamProducerGoldenTest] at the pre-Compose-lowering vantage and drives the real manifest pass
 * (registered exactly as [InterpreterPreCompilerPluginRegistrar] does when `emitOpStreamManifest=true`):
 *  - [manifestOn_writesEntriesForConvertibleComposables_bailsAbsent]: the manifest file is written to the
 *    module build output with a `funKey → op-stream` entry for every convertible `@Composable`
 *    (Label/Badge/Container/…), each funKey matching the runtime `hotswanFunKey`; unsupported bodies
 *    (if/loop/foreign-call/…) bail and are absent.
 *  - [manifestOff_notRegistered_writesNothing]: with the pass not registered (flag default off) no
 *    manifest file is written.
 */
class OpStreamManifestEmissionTest {

  // Opcodes: the exact ints `Interpreter.kt` (Kotlin/Native) assigns (mirrors the golden test).
  private val OP_REMEMBER_STATE = 1
  private val OP_INVOKE_COMPOSABLE = 4
  private val OP_INVOKE_COMPOSABLE_CONTENT = 6

  // Callee ids: `"<fqName>(<sig>)".hashCode()`, byte-identical to the runtime LABEL_ID/BADGE_ID/CONTAINER_ID.
  private val LABEL_ID = "com.skydoves.compose.hotswan.reload.Label(kotlin.String)".hashCode()
  private val BADGE_ID = "com.skydoves.compose.hotswan.reload.Badge(kotlin.Int,kotlin.Boolean)".hashCode()
  private val CONTAINER_ID = "com.skydoves.compose.hotswan.reload.Container(kotlin.Function2)".hashCode()

  // funKeys of the host composables themselves (the manifest keys): same formula, no source value params
  // except the bail hosts.
  private val LABEL_HOST_KEY = "com.skydoves.compose.hotswan.reload.LabelHost()".hashCode()
  private val REMEMBER_THEN_LABEL_HOST_KEY = "com.skydoves.compose.hotswan.reload.RememberThenLabelHost()".hashCode()
  private val BADGE_HOST_KEY = "com.skydoves.compose.hotswan.reload.BadgeHost()".hashCode()
  private val CONTAINER_HOST_KEY = "com.skydoves.compose.hotswan.reload.ContainerHost()".hashCode()
  private val LABEL_THEN_BADGE_HOST_KEY = "com.skydoves.compose.hotswan.reload.LabelThenBadgeHost()".hashCode()
  private val BAIL_IF_ELSE_KEY = "com.skydoves.compose.hotswan.reload.BailIfElse(kotlin.Boolean)".hashCode()
  private val BAIL_FOREIGN_CALL_KEY = "com.skydoves.compose.hotswan.reload.BailForeignCall()".hashCode()

  private val fixtures = mapOf(
    "Fixtures.kt" to """
      package com.skydoves.compose.hotswan.reload

      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.remember
      import androidx.compose.runtime.mutableStateOf

      @Composable fun Label(text: String) { }
      @Composable fun Badge(count: Int, loud: Boolean) { }
      @Composable fun Container(content: @Composable () -> Unit) { content() }

      fun plainHelper(): Any = Unit  // a plain Unit helper CONVERTS (op-13+op-44); an unstable `Any` return keeps the bail hosts bailing
      class Sink { var text: String = "" }

      // ── CONVERTIBLE (appear in the manifest) ──
      @Composable fun LabelHost() { Label("Hi from Label") }
      @Composable fun RememberThenLabelHost() { remember { mutableStateOf(0) }; Label("x") }
      @Composable fun BadgeHost() { Badge(5, true) }
      @Composable fun ContainerHost() { Container { Label("Nested") } }
      @Composable fun LabelThenBadgeHost() { Label("Hi"); Badge(5, true) }

      // ── BAIL (→ null; ABSENT from the manifest) ──
      // A composable `if` itself CONVERTS (op-29); an `if` whose ARM is unsupported still
      // bails the WHOLE body — that is what this fixture pins.
      @Composable fun BailIfElse(cond: Boolean) { if (cond) plainHelper() else Label("b") }
      @Composable fun BailLoop() { for (i in 0 until 3) Label("x") }
      @Composable fun BailForeignCall() { plainHelper() }
    """.trimIndent(),
  )

  @Test
  fun manifestOn_writesEntriesForConvertibleComposables_bailsAbsent() {
    val workDir = freshWorkDir("on")
    val outDir = File(workDir, "build/classes").apply { mkdirs() } // anchor output under a unique build/ dir
    val (ok, messages) = compile(workDir, outDir, registerManifest = true)
    assertTrue("compile failed: $messages", ok)

    val manifest = OpStreamManifestWriter.outputFileFor(null, outDir)!!
    assertTrue("manifest file must be written to the build output at $manifest", manifest.isFile)
    val text = manifest.readText()

    // Every convertible @Composable is present, keyed by its runtime funKey.
    for (key in listOf(
      LABEL_HOST_KEY,
      REMEMBER_THEN_LABEL_HOST_KEY,
      BADGE_HOST_KEY,
      CONTAINER_HOST_KEY,
      LABEL_THEN_BADGE_HOST_KEY,
    )) {
      assertTrue("manifest must contain funKey $key\n$text", text.contains("\"funKey\": $key"))
    }

    // The op-streams are written faithfully (spot-check the three shapes the golden test validates):
    //  LabelHost  → [INVOKE, LABEL_ID, 1, 0], consts [S("Hi from Label")]
    assertTrue(
      "LabelHost op-stream must be faithful\n$text",
      text.contains("\"ops\": [$OP_INVOKE_COMPOSABLE, $LABEL_ID, 1, 0]") &&
        text.contains("{\"type\": \"S\", \"value\": \"Hi from Label\"}"),
    )
    //  BadgeHost  → [INVOKE, BADGE_ID, 2, 0, 1], consts [I(5), B(true)]
    assertTrue(
      "BadgeHost op-stream must be faithful\n$text",
      text.contains("\"ops\": [$OP_INVOKE_COMPOSABLE, $BADGE_ID, 2, 0, 1]") &&
        text.contains("{\"type\": \"I\", \"value\": 5}") &&
        text.contains("{\"type\": \"B\", \"value\": true}"),
    )
    //  RememberThenLabelHost → [REMEMBER_STATE, 0, INVOKE, LABEL_ID, 1, 0]
    assertTrue(
      "RememberThenLabelHost op-stream must be faithful\n$text",
      text.contains("\"ops\": [$OP_REMEMBER_STATE, 0, $OP_INVOKE_COMPOSABLE, $LABEL_ID, 1, 0]"),
    )
    //  ContainerHost → [INVOKE_CONTENT, CONTAINER_ID, 0] + nested [INVOKE, LABEL_ID, 1, 0]
    assertTrue(
      "ContainerHost nested op-stream must be faithful\n$text",
      text.contains("\"ops\": [$OP_INVOKE_COMPOSABLE_CONTENT, $CONTAINER_ID, 0]") &&
        text.contains("\"type\": \"NESTED\"") &&
        text.contains("\"ops\": [$OP_INVOKE_COMPOSABLE, $LABEL_ID, 1, 0]"),
    )

    // Unsupported bodies bail, so their funKeys are absent (never a wrong entry).
    for (key in listOf(BAIL_IF_ELSE_KEY, BAIL_FOREIGN_CALL_KEY)) {
      assertFalse("bailed composable funKey $key must be ABSENT\n$text", text.contains("\"funKey\": $key"))
    }
  }

  @Test
  fun render_valueClassConst_emitsVcJsonWithFullRangeLong() {
    // A produced `Color(0xFF1B1F3B)` arg → `Const.ValueClass(VC_COLOR=1, bits=0xFF1B1F3B)` renders to the
    // manifest "VC" const with `bits` a plain decimal Long (4279967547, > Int range). The Gradle MiniJson
    // reader parses integer tokens via `toLong()`, so this survives the round-trip with no narrowing.
    val json = OpStreamManifestWriter.render(
      mapOf(
        42 to OpStreamModel(
          intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 2, 0, 1),
          listOf(Const.S("x"), Const.ValueClass(kindTag = 1, payloadBits = 0xFF1B1F3B)),
          0,
        ),
      ),
    )
    assertTrue(
      "VC const must render as {type:VC,kind,bits} with a plain decimal Long\n$json",
      json.contains("{\"type\": \"VC\", \"kind\": 1, \"bits\": 4279967547}"),
    )
  }

  @Test
  fun manifestOff_notRegistered_writesNothing() {
    val workDir = freshWorkDir("off")
    val outDir = File(workDir, "build/classes").apply { mkdirs() }
    val (ok, messages) = compile(workDir, outDir, registerManifest = false)
    assertTrue("compile failed: $messages", ok)

    val manifest = OpStreamManifestWriter.outputFileFor(null, outDir)!!
    assertFalse("no manifest may be written when the pass is not registered (flag default OFF)", manifest.exists())
  }

  @Test
  fun outputFileFor_resolvesFromSourcePath_whenOutputDirNull() {
    // Kotlin/Native compile (the iOS reload leg): `JVMConfigurationKeys.OUTPUT_DIRECTORY` is null, so the
    // manifest must anchor off the IR source path (`…/<module>/src/<sourceSet>/…/X.kt`) → `<module>/build/…`.
    // Without that anchor the manifest is never written on Kotlin/Native and the iOS reload silently falls
    // back to the framework-copy (warm-restart) path.
    val srcFile = "/work/app/shared/src/iosMain/kotlin/demo/HotSwanDemo.kt"
    assertEquals(
      File(File("/work/app/shared", "build"), OpStreamManifestWriter.RELATIVE_PATH),
      OpStreamManifestWriter.outputFileFor(srcFile, outputDirectory = null),
    )
  }

  @Test
  fun sidecarBuildDir_takesBothSidecars_andTheModuleBuildGetsNeither() {
    // The resident one-file compile compiles the module's real files, because a promoted symbol's name hashes
    // the source path; its one-file view of the module has to land elsewhere or it overwrites the module's own.
    val control = freshWorkDir("sidecar-control")
    val (okControl, controlMessages) = compileWith(
      control,
      File(control, "build/classes").apply { mkdirs() },
      fixtures,
      registerManifest = true,
      manifestOutputDirectory = null,
    )
    assertTrue("compile failed: $controlMessages", okControl)
    assertTrue(
      "positive control: without the option the source anchor writes the module's own manifest",
      File(control, "build/" + OpStreamManifestWriter.RELATIVE_PATH).isFile,
    )

    val workDir = freshWorkDir("sidecar")
    val scratch = File(workDir, "resident-scratch")
    val (ok, messages) = compileWith(
      workDir,
      File(workDir, "build/classes").apply { mkdirs() },
      fixtures,
      registerManifest = true,
      manifestOutputDirectory = null,
      sidecarBuildDir = scratch,
    )
    assertTrue("compile failed: $messages", ok)
    assertTrue(File(scratch, OpStreamManifestWriter.RELATIVE_PATH).isFile)
    assertTrue("the fixtures bail, so exclusions exist", File(scratch, ProducerExclusionsWriter.RELATIVE_PATH).isFile)
    assertFalse(File(workDir, "build/" + OpStreamManifestWriter.RELATIVE_PATH).exists())
    assertFalse(File(workDir, "build/" + ProducerExclusionsWriter.RELATIVE_PATH).exists())
  }

  @Test
  fun outputFileFor_nullWhenNeitherAnchorAvailable() {
    // Neither a source path nor a class-output dir → nowhere to anchor → null (caller skips the write).
    assertNull(OpStreamManifestWriter.outputFileFor(null, null))
    assertNull(OpStreamManifestWriter.outputFileFor("", null))
  }

  // ─────────────────────────────────────────────────────────────────────────────
  //  `reloadableDecls[]` silent-stale gate fingerprints.
  // ─────────────────────────────────────────────────────────────────────────────

  private val gateFixture = mapOf(
    "Gate.kt" to """
      package demo

      import androidx.compose.runtime.Composable

      @Composable fun Leaf(text: String) { }

      // CONVERTED (covered=true) — a leaf @Composable call with a literal arg.
      @Composable fun Home() { Leaf("hello") }

      // BAILed (covered=false) — the `if` itself converts (op-29), but an arm holding a foreign
      // (non-@Composable) call bails the WHOLE body, which is the uncovered case this gate fixture needs.
      @Composable fun Bail(cond: Boolean) { if (cond) helper() else Leaf("a") }

      // Non-composable helper + a top-level val (covered=false; source-span fingerprinted).
      fun helper(): Any = Unit  // a plain Unit helper CONVERTS (op-13+op-44); unstable `Any` keeps these bail fixtures bailing
      val Seed: Int = 7
    """.trimIndent(),
  )

  @Test
  fun reloadableDecls_convertedComposableFingerprintIsStableAcrossIdenticalCompiles() {
    val a = reloadableDecls(manifestFor("stable-a", gateFixture))
    val b = reloadableDecls(manifestFor("stable-b", gateFixture))
    val home = "demo.Home()"
    assertTrue("Home must be a covered composable", a[home]?.second == true)
    assertEquals("identical source → identical Home fingerprint", a[home]?.first, b[home]?.first)
    // The whole decl set (keys + fps + covered) is reproducible.
    assertEquals(a, b)
  }

  @Test
  fun reloadableDecls_convertedComposable_bodyLiteralEdit_movesFingerprint() {
    val v1 = reloadableDecls(manifestFor("edit-v1", gateFixture))
    val edited = gateFixture.mapValues { (_, v) -> v.replace("""Leaf("hello")""", """Leaf("world")""") }
    val v2 = reloadableDecls(manifestFor("edit-v2", edited))
    val home = "demo.Home()"
    assertTrue(v1[home]?.second == true && v2[home]?.second == true)
    assertTrue("a body-literal edit must move the covered composable fingerprint", v1[home]?.first != v2[home]?.first)
  }

  @Test
  fun reloadableDecls_bailedComposable_isRecordedUncovered_andItsBodyEditMovesFingerprint() {
    val v1 = reloadableDecls(manifestFor("bail-v1", gateFixture))
    val bail = "demo.Bail(kotlin.Boolean)"
    assertTrue("a BAILed composable must appear in reloadableDecls", bail in v1)
    assertEquals("a BAILed composable is NOT carried by the fast path", false, v1[bail]?.second)
    // Editing the bailed body must move its (source-span) fingerprint so the gate can catch the edit.
    val edited = gateFixture.mapValues { (_, v) -> v.replace("""Leaf("a")""", """Leaf("c")""") }
    val v2 = reloadableDecls(manifestFor("bail-v2", edited))
    assertTrue("editing a BAILed body must move its fingerprint", v1[bail]?.first != v2[bail]?.first)
  }

  @Test
  fun reloadableDecls_nonComposableHelperAndVal_areRecordedUncovered() {
    val decls = reloadableDecls(manifestFor("helperval", gateFixture))
    assertEquals("a plain helper fn is uncovered", false, decls["demo.helper()"]?.second)
    assertTrue("a plain helper fn must be recorded", "demo.helper()" in decls)
    assertEquals("a top-level val is uncovered", false, decls["demo.Seed"]?.second)
    assertTrue("a top-level val must be recorded", "demo.Seed" in decls)
  }

  @Test
  fun reloadableDecls_coveredComposable_formattingOnlyEdit_doesNotMoveFingerprint() {
    val v1 = reloadableDecls(manifestFor("fmt-v1", gateFixture))
    // A comment + whitespace inside Home's body: the op-stream (Leaf("hello")) is unchanged, so the covered
    // composable's fingerprint (its canonical op-stream JSON) must not move.
    val edited = gateFixture.mapValues { (_, v) ->
      v.replace(
        """@Composable fun Home() { Leaf("hello") }""",
        "@Composable fun Home() {\n        // just a comment\n        Leaf(\"hello\")\n      }",
      )
    }
    val v2 = reloadableDecls(manifestFor("fmt-v2", edited))
    val home = "demo.Home()"
    assertEquals("a formatting/comment-only edit must NOT move a covered fingerprint", v1[home]?.first, v2[home]?.first)
  }

  @Test
  fun schemaV2_roundTrips_reloadableDeclsPresent_composablesUnchanged() {
    val text = manifestFor("v2-roundtrip", gateFixture)
    assertTrue("schemaVersion must be 4", text.contains("\"schemaVersion\": 4"))
    assertTrue("reloadableDecls array must be present", text.contains("\"reloadableDecls\": ["))
    // composables[] is still populated (Home/Leaf are converted) and keyed by funKey.
    val homeFunKey = "demo.Home()".hashCode()
    assertTrue("composables[] must still carry the converted Home op-stream", text.contains("\"funKey\": $homeFunKey"))
    // The gate view round-trips: Home covered, Bail/helper/val uncovered.
    val decls = reloadableDecls(text)
    assertEquals(true, decls["demo.Home()"]?.second)
    assertEquals(false, decls["demo.Bail(kotlin.Boolean)"]?.second)
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // A compile where every body bails must still write a fresh manifest (the silent-stale guard): the output
  // anchor comes from any module file, never from "a composable converted".
  // ─────────────────────────────────────────────────────────────────────────────

  // Every body bails: Wall's body is a foreign (non-@Composable) call; Home's single call carries a Char
  // literal, which has no Const encoding (one un-encodable literal makes the last covered body bail). No
  // empty-body `@Composable` exit stubs here: an empty body converts to an empty op-stream (covered), which
  // would break the count=0 premise.
  private val allBailFixture = mapOf(
    "AllBail.kt" to """
      package demo

      import androidx.compose.runtime.Composable

      @Composable fun Wall(c: Char) { helper() }
      @Composable fun Home() { Wall('x') }
      fun helper(): Any = Unit  // a plain Unit helper CONVERTS (op-13+op-44); unstable `Any` keeps these bail fixtures bailing
      val Seed: Int = 7
    """.trimIndent(),
  )

  @Test
  fun manifestOn_allBodiesBail_stillWritesFreshManifest_countZero_fullReloadableDecls() {
    val workDir = freshWorkDir("all-bail")
    // Kotlin/Native-shaped: no class-output anchor (null outputDirectory on the extension), so the module-file
    // source anchor alone must resolve the write. Anchoring on the first converted composable's file would
    // write nothing here (nothing converts) and leave a stale manifest behind.
    val outDir = File(workDir, "build/classes").apply { mkdirs() }
    val (ok, messages) = compileWith(workDir, outDir, allBailFixture, registerManifest = true, manifestOutputDirectory = null)
    assertTrue("compile failed: $messages", ok)

    val manifest = OpStreamManifestWriter.outputFileFor(File(workDir, "src/AllBail.kt").absolutePath, null)!!
    assertTrue("an ALL-BAIL compile must still write the manifest at $manifest", manifest.isFile)
    val text = manifest.readText()
    assertTrue("covered count must be 0\n$text", text.contains("\"count\": 0"))
    assertTrue("composables[] must be empty\n$text", text.contains("\"composables\": []"))

    // The full reloadableDecls gate view is present (every top-level declaration, all uncovered), so the
    // consumer sees "nothing is carried by the fast path" instead of the previous build's manifest.
    val decls = reloadableDecls(text)
    assertEquals(false, decls["demo.Home()"]?.second)
    assertEquals(false, decls["demo.Wall(kotlin.Char)"]?.second)
    assertEquals(false, decls["demo.helper()"]?.second)
    assertEquals(false, decls["demo.Seed"]?.second)
    assertEquals("all four top-level declarations are fingerprinted", 4, decls.size)
  }

  @Test
  fun manifestOn_editThatBailsEveryBody_overwritesStaleCoveredManifest() {
    // Silent stale, end to end: the first compile has one covered composable; the edit adds a Char-literal
    // call that bails it, so the covered count drops to 0. The edited compile must overwrite the manifest
    // (same module, same anchor) or the fast gate would diff against the previous covered stream, see "no
    // changed covered decls", push the stale stream, and report green while the edit never landed.
    val workDir = freshWorkDir("stale-overwrite")
    val outDir = File(workDir, "build/classes").apply { mkdirs() }
    val v1 = mapOf(
      "Stale.kt" to """
        package demo

        import androidx.compose.runtime.Composable

        @Composable fun Wall(text: String) { helper() }
        @Composable fun CharSink(c: Char) { helper() }
        @Composable fun Home() { Wall("x") }
        fun helper(): Any = Unit  // a plain Unit helper CONVERTS (op-13+op-44); unstable `Any` keeps these bail fixtures bailing
      """.trimIndent(),
    )
    val (ok1, messages1) = compileWith(workDir, outDir, v1, registerManifest = true, manifestOutputDirectory = null)
    assertTrue("v1 compile failed: $messages1", ok1)
    val manifest = OpStreamManifestWriter.outputFileFor(File(workDir, "src/Stale.kt").absolutePath, null)!!
    val v1Text = manifest.readText()
    assertTrue("v1 must carry the covered Home stream\n$v1Text", v1Text.contains("\"count\": 1"))
    assertEquals(true, reloadableDecls(v1Text)["demo.Home()"]?.second)

    // The edit makes the last covered body bail (a Char-literal arg has no Const encoding).
    val v2 = v1.mapValues { (_, s) -> s.replace("""Wall("x")""", """Wall("x"); CharSink('y')""") }
    val (ok2, messages2) = compileWith(workDir, outDir, v2, registerManifest = true, manifestOutputDirectory = null)
    assertTrue("v2 compile failed: $messages2", ok2)
    val v2Text = manifest.readText()
    assertTrue("v2 must OVERWRITE the stale manifest with count 0\n$v2Text", v2Text.contains("\"count\": 0"))
    assertTrue("v2 composables[] must be empty\n$v2Text", v2Text.contains("\"composables\": []"))
    assertEquals(
      "Home must be re-recorded UNCOVERED so the gate forces the safe fallback",
      false,
      reloadableDecls(v2Text)["demo.Home()"]?.second,
    )
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // The covered fingerprint must span the signature (defaults included), not just the body.
  //
  // The op-stream is produced from the body, and a value parameter's default is materialised at the call
  // site, so a fingerprint over the op-stream alone does not move when `pad: Int = 8` becomes `16`: the gate
  // would report `0 update(s)` over a screen still showing the old default. (Android's fingerprint hashes
  // the whole `.class`.)
  // ─────────────────────────────────────────────────────────────────────────────

  private val defaultsFixture = mapOf(
    "Defaults.kt" to """
      package demo

      import androidx.compose.runtime.Composable

      @Composable fun Leaf(text: String) { }

      // A covered composable whose only interesting surface is a STATIC default.
      @Composable fun Padded(pad: Int = 8) { Leaf("hi") }
    """.trimIndent(),
  )

  @Test
  fun coveredFingerprint_movesWhenOnlyAParameterDefaultIsEdited() {
    val padded = "demo.Padded(kotlin.Int)"
    val v1 = reloadableDecls(manifestFor("default-v1", defaultsFixture))
    val edited = defaultsFixture.mapValues { (_, v) -> v.replace("pad: Int = 8", "pad: Int = 16") }
    val v2 = reloadableDecls(manifestFor("default-v2", edited))
    assertEquals("Padded must be a COVERED composable in both compiles", true, v1[padded]?.second)
    assertEquals(true, v2[padded]?.second)
    assertTrue(
      "a default-only edit MUST move the covered fingerprint — otherwise the gate sees `nothing changed` " +
        "and the push reports `reloaded instantly (0 update(s))` over the old default",
      v1[padded]?.first != v2[padded]?.first,
    )
  }

  @Test
  fun coveredFingerprint_staysPutForAWhitespaceOrCommentOnlyBodyEdit_evenWithADefaultedParam() {
    // The other half: folding the signature span in must not cost the body's formatting-neutrality, or every
    // comment edit would become a warm restart.
    val padded = "demo.Padded(kotlin.Int)"
    val v1 = reloadableDecls(manifestFor("default-fmt-v1", defaultsFixture))
    val edited = defaultsFixture.mapValues { (_, v) ->
      v.replace(
        """@Composable fun Padded(pad: Int = 8) { Leaf("hi") }""",
        "@Composable fun Padded(pad: Int = 8) {\n        // a comment, and nothing else\n        Leaf(\"hi\")\n      }",
      )
    }
    val v2 = reloadableDecls(manifestFor("default-fmt-v2", edited))
    assertEquals(
      "a comment/whitespace-only BODY edit must NOT move a covered fingerprint",
      v1[padded]?.first,
      v2[padded]?.first,
    )
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // …and the separate signature digest (`sigFp`, schema v4), which makes the fix above safe.
  //
  // Folding the signature into `fp` makes a default-only edit visible, but as an ordinary `modified`: the
  // gate would classify it `changedReloadable` and push the op-stream. The op-stream is the body, and the
  // adapter lifts the default initialiser into the compiled shell, so that push would change nothing while
  // reporting `1 update(s)`. `sigFp` is what lets the gate tell the two halves apart.
  // ─────────────────────────────────────────────────────────────────────────────

  @Test
  fun coveredComposable_carriesASeparateSignatureFingerprint() {
    val padded = "demo.Padded(kotlin.Int)"
    val text = manifestFor("sig-present", defaultsFixture)
    assertEquals("Padded must be covered", true, reloadableDecls(text)[padded]?.second)
    val sigs = signatureFps(text)
    assertTrue(
      "a COVERED composable must carry its signature digest as its OWN field — without it the gate can " +
        "only see THAT the declaration moved, never that the moving half is the one a socket push " +
        "cannot carry\n$text",
      sigs[padded] != null,
    )
    assertTrue(
      "sigFp must be a distinct digest, not a copy of fp",
      sigs[padded] != reloadableDecls(text)[padded]?.first,
    )
  }

  @Test
  fun signatureFingerprint_movesWhenAParameterDefaultIsEdited() {
    val padded = "demo.Padded(kotlin.Int)"
    val v1 = manifestFor("sig-default-v1", defaultsFixture)
    val edited = defaultsFixture.mapValues { (_, v) -> v.replace("pad: Int = 8", "pad: Int = 16") }
    val v2 = manifestFor("sig-default-v2", edited)
    assertTrue(
      "a default-only edit MUST move sigFp — this is the signal the gate turns into an honest refusal " +
        "instead of a green push of a body that cannot carry the default",
      signatureFps(v1)[padded] != signatureFps(v2)[padded],
    )
  }

  @Test
  fun signatureFingerprint_holdsForABodyOnlyEdit_whileFpMoves() {
    // The control, and the property that keeps the fast path alive: a body edit moves `fp` (so the gate
    // sees the change) but must not move `sigFp` (so the gate still classifies it socket-reloadable).
    // If this fails, every edit becomes a warm restart.
    val padded = "demo.Padded(kotlin.Int)"
    val v1 = manifestFor("sig-body-v1", defaultsFixture)
    val edited = defaultsFixture.mapValues { (_, v) -> v.replace("""Leaf("hi")""", """Leaf("yo")""") }
    val v2 = manifestFor("sig-body-v2", edited)
    assertTrue("a body edit must move fp", reloadableDecls(v1)[padded]?.first != reloadableDecls(v2)[padded]?.first)
    assertEquals(
      "a body-only edit must NOT move sigFp",
      signatureFps(v1)[padded],
      signatureFps(v2)[padded],
    )
  }

  @Test
  fun uncoveredDecls_carryNoSignatureFingerprint() {
    // An uncovered decl's `fp` is already its whole source span and any move makes it offending outright,
    // so a signature digest would be dead weight with its own absent-semantics to get wrong.
    val text = manifestFor("sig-uncovered", gateFixture)
    val sigs = signatureFps(text)
    for (key in listOf("demo.Bail(kotlin.Boolean)", "demo.helper()", "demo.Seed")) {
      assertTrue("$key is uncovered and must carry no sigFp", key !in sigs)
    }
    assertTrue("the covered demo.Home() must still carry one", "demo.Home()" in sigs)
  }

  @Test
  fun schemaVersionIsFour_andCoveredRowsCarrySigFp() {
    val text = manifestFor("v4-roundtrip", gateFixture)
    assertTrue("schemaVersion must be 4\n$text", text.contains("\"schemaVersion\": 4"))
    assertTrue("a covered row must render sigFp\n$text", text.contains("\"covered\": true, \"sigFp\": \""))
    // Asserts what the rule means (an uncovered row carries no `sigFp`) rather than anchoring on the row's
    // closing brace, so an additive optional field such as `source` does not fail it, while dropping
    // `sigFp`'s covered-only rule still turns it red.
    val uncoveredRows = Regex("""\{"key": "[^"]*", "fp": "[0-9a-f]+", "covered": false[^}]*}""")
      .findAll(text).map { it.value }.toList()
    assertTrue("there must BE an uncovered row to check\n$text", uncoveredRows.isNotEmpty())
    for (row in uncoveredRows) {
      assertTrue("an uncovered row must carry no sigFp: $row", !row.contains("sigFp"))
    }
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // The build-provenance stamp. Without it, a manifest half an hour old is indistinguishable from one written
  // a second ago, and the reload gate could green-light a push for an edit that was never compiled.
  // ─────────────────────────────────────────────────────────────────────────────

  @Test
  fun stamp_isWritten_andItsTokenIsExactlyWhatAConsumerRecomputesFromTheSourcesOnDisk() {
    val text = manifestFor("stamp-ok", gateFixture)
    assertTrue("the manifest must carry a build stamp\n$text", text.contains("\"build\": {"))
    assertTrue(
      "a complete walk must be status ok\n$text",
      text.contains("\"status\": \"${OpStreamManifestWriter.STAMP_STATUS_OK}\""),
    )
    val sources = stampSources(text)
    assertTrue("the stamp must name at least one source file\n$text", sources.isNotEmpty())
    // Every recorded digest is that file's current content …
    for (source in sources) {
      assertEquals(
        "the stamp records the bytes the compile read for ${source.path}",
        OpStreamManifestWriter.sha256Hex(File(source.path).readBytes()),
        source.fp,
      )
    }
    // … and the token is exactly the digest the consumer mirrors. The expected value is derived from the
    // user's files, not from anything stored next to the manifest, so a stale file cannot forge it.
    assertEquals(
      "the token must be recomputable from (module, status, sources)",
      stampField(text, "token"),
      OpStreamManifestWriter.stampToken(
        stampField(text, "module"),
        OpStreamManifestWriter.STAMP_STATUS_OK,
        sources,
      ),
    )
  }

  @Test
  fun stamp_stopsVerifying_theMomentASourceIsEditedAfterTheCompile() {
    val workDir = freshWorkDir("stamp-drift")
    val outDir = File(workDir, "build/classes").apply { mkdirs() }
    val (ok, messages) = compileWith(workDir, outDir, gateFixture, registerManifest = true)
    assertTrue("compile failed: $messages", ok)
    val text = OpStreamManifestWriter.outputFileFor(null, outDir)!!.readText()
    val recorded = stampSources(text)
    val module = stampField(text, "module")
    assertEquals(stampField(text, "token"), OpStreamManifestWriter.stampToken(module, "ok", recorded))

    // The user edits and nothing recompiles (an old manifest while fast pushes run). Re-deriving the token
    // from disk must now diverge.
    File(recorded.first().path).appendText("\n// an edit that was never compiled\n")
    val fromDisk = recorded.map {
      ManifestStampSource(it.path, OpStreamManifestWriter.sha256Hex(File(it.path).readBytes()))
    }
    assertTrue(
      "an edit that was never compiled MUST break the stamp — that refusal is the whole mechanism",
      OpStreamManifestWriter.stampToken(module, "ok", fromDisk) != stampField(text, "token"),
    )
  }

  @Test
  fun aFailedManifestWrite_deletesThePreviousBuildsManifest_andReportsIt() {
    // A swallowed Throwable must not leave the previous build's manifest on disk: "absent" is a state the
    // reload task can detect and refuse on, "stale" is not.
    val workDir = freshWorkDir("write-fail")
    val outDir = File(workDir, "build/classes").apply { mkdirs() }
    val target = OpStreamManifestWriter.outputFileFor(null, outDir)!!
    target.parentFile.mkdirs()
    target.writeText("""{"schemaVersion": 3, "count": 99, "composables": [], "reloadableDecls": []}""")
    target.setWritable(false, false)
    if (target.canWrite()) return // running as root (or a filesystem without permissions): trick unavailable

    val (ok, messages) = compileWith(workDir, outDir, gateFixture, registerManifest = true)
    assertTrue("a manifest failure must NEVER break the user's compile: $messages", ok)
    assertFalse(
      "the previous build's manifest must not survive a failed write — it would answer for this compile",
      target.exists(),
    )
    assertTrue(
      "the failure must be reported, not swallowed: $messages",
      messages.any {
        it.startsWith("STRONG_WARNING") && it.contains("op-stream manifest could not be produced")
      },
    )
  }

  /** The `build.sources[]` rows read back out of a rendered manifest. */
  private fun stampSources(manifestText: String): List<ManifestStampSource> =
    Regex("""\{"path": "([^"]*)", "fp": "([0-9a-f]+)"}""")
      .findAll(manifestText)
      .map { ManifestStampSource(it.groupValues[1], it.groupValues[2]) }
      .toList()

  /** A scalar `build.<name>` string field. */
  private fun stampField(manifestText: String, name: String): String =
    Regex(""""$name": "([^"]*)"""").find(manifestText)?.groupValues?.get(1)
      ?: error("no build.$name in the manifest")

  /** Compile [sources] with the manifest pass ON and return the written manifest JSON text. */
  private fun manifestFor(name: String, sources: Map<String, String>): String {
    val workDir = freshWorkDir(name)
    val outDir = File(workDir, "build/classes").apply { mkdirs() }
    val (ok, messages) = compileWith(workDir, outDir, sources, registerManifest = true)
    assertTrue("compile failed: $messages", ok)
    val manifest = OpStreamManifestWriter.outputFileFor(null, outDir)!!
    assertTrue("manifest file must be written at $manifest", manifest.isFile)
    return manifest.readText()
  }

  /**
   * One parsed `reloadableDecls[]` row. `sigFp` is optional in the JSON (covered rows only, schema v4), so
   * it is matched by an optional group and is null when the row omits it.
   */
  private val declRowRegex =
    // Tolerant of fields after `covered`/`sigFp` on purpose: these tests pin what a decl means (its key,
    // fingerprint and coverage), not the row's trailing shape, so an additive schema field must not empty
    // every parse.
    Regex("""\{"key": "([^"]*)", "fp": "([0-9a-f]+)", "covered": (true|false)(?:, "sigFp": "([0-9a-f]+)")?[^}]*}""")

  /** Extract `reloadableDecls[]` from a manifest → `key → (fp, covered)`. Keys contain no `"`, so `[^"]*` is safe. */
  private fun reloadableDecls(manifestText: String): Map<String, Pair<String, Boolean>> =
    declRowRegex.findAll(manifestText)
      .associate { m -> m.groupValues[1] to (m.groupValues[2] to (m.groupValues[3] == "true")) }

  /** Extract `reloadableDecls[]` from a manifest → `key → sigFp` (absent rows omitted entirely). */
  private fun signatureFps(manifestText: String): Map<String, String> =
    declRowRegex.findAll(manifestText)
      .mapNotNull { m -> m.groupValues[4].takeIf { it.isNotEmpty() }?.let { m.groupValues[1] to it } }
      .toMap()

  // ─────────────────────────────────────────────────────────────────────────────
  // In-process K2 (FIR) JVM compiler. Mirrors OpStreamProducerGoldenTest, but registers the real
  // OpStreamManifestExtension (when `registerManifest`) so the pass writes the manifest to `outDir`'s build.
  // ─────────────────────────────────────────────────────────────────────────────
  private fun compile(workDir: File, outDir: File, registerManifest: Boolean): Pair<Boolean, List<String>> =
    compileWith(workDir, outDir, fixtures, registerManifest)

  private fun compileWith(
    workDir: File,
    outDir: File,
    sources: Map<String, String>,
    registerManifest: Boolean,
    // The extension's JVM class-output anchor. Defaults to [outDir]; pass null to simulate the
    // Kotlin/Native leg (no class-output dir), forcing the module-file source anchor.
    manifestOutputDirectory: File? = outDir,
    sidecarBuildDir: File? = null,
  ): Pair<Boolean, List<String>> {
    val srcDir = File(workDir, "src").apply { mkdirs() }
    sources.forEach { (name, text) -> File(srcDir, name).writeText(text) }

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

    val disposable = Disposer.newDisposable("OpStreamManifestEmissionTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-manifest-test-module")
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
      if (registerManifest) {
        configuration.registerIrExtensionsForTest(
          OpStreamManifestExtension(manifestOutputDirectory, sidecarBuildDir, messageCollector = collector),
        )
      }
      val ok = compileForTest(configuration, disposable)
      return ok to messages.toList()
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
    File("build/op-stream-manifest-test/$name-${System.nanoTime()}").apply {
      deleteRecursively()
      mkdirs()
    }
}
