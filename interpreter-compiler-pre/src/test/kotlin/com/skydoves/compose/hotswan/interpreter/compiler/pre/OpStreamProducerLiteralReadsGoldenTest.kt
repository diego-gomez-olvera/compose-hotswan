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
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * An interpreted body reads each literal of its own file that the literal wrap keys through the patch overlay.
 *
 * With `literalReads` the producer emits `[55, key, default, kind]` where it pushed a constant, under the wrap's own key
 * `"<file name>:<start offset>"` behind the interpreted namespace `i:`, so a literal patch reaches an instant-installed
 * body. A literal of another file stays a constant (its offsets are into a text the IDE may not hold) and is a key the
 * stream reads blind. Without the option the stream is unchanged.
 *
 * The oracle is the fixture's own text: each expected key is the offset of that literal in the source, found by
 * `indexOf`, never read back from the stream under test. The exclusions are the wrap's: 0 and 1, literals under a
 * `remember`-like call or in an effect's block, and a body's own parameter defaults (the compiled shell reads those).
 */
class OpStreamProducerLiteralReadsGoldenTest {

  private val screen = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.LaunchedEffect
    import androidx.compose.runtime.remember
    import androidx.compose.ui.graphics.Color
    import androidx.compose.ui.unit.Dp
    import androidx.compose.ui.unit.TextUnit
    import androidx.compose.ui.unit.dp
    import androidx.compose.ui.unit.sp

    @Composable fun Leaf(text: String, n: Int) { }
    @Composable fun Tint(c: Color, d: Dp, s: TextUnit) { }

    @Composable fun Plain() { Leaf("Hello", 42) }
    @Composable fun ValueClasses() { Tint(Color(0xFF112233), 16.dp, 14.sp) }
    @Composable fun Skips() { Leaf("Skip", 1) }
    @Composable fun Remembered() { val n = remember { 77 }; Leaf("Kept", n) }
    @Composable fun FromTheme() { Tint(Brand, Gap, Body) }
    val Local = Color(0xFF889900)
    @Composable fun FromLocal() { Tint(Local, Gap, Body) }
    fun note(s: String, n: Int) { }
    @Composable fun Effected() { LaunchedEffect("EffectKey") { note("InBlock", 8080) }; Leaf("AfterEffect", 3131) }
  """.trimIndent()

  // The same body as `Plain`, two lines further down its file: every key moves, nothing the body does.
  private val shifted = """
    package demo

    import androidx.compose.runtime.Composable

    // one line that moves every offset below it

    @Composable fun Shifted() { Leaf("Hello", 42) }
  """.trimIndent()

  private val theme = """
    package demo

    import androidx.compose.ui.graphics.Color
    import androidx.compose.ui.unit.dp
    import androidx.compose.ui.unit.sp

    val Brand = Color(0xFF445566)
    val Gap = 12.dp
    val Body = 13.sp
  """.trimIndent()

  // This module's Compose stubs have no effects, and the real runtime is not on this classpath: the producer knows an
  // effect by its name and package only, which this stand-in gives it.
  private val effects = """
    package androidx.compose.runtime

    @Composable fun LaunchedEffect(key1: Any?, block: suspend () -> Unit) { }
  """.trimIndent()

  private val fixtures = mapOf("Screen.kt" to screen, "Theme.kt" to theme, "Shifted.kt" to shifted, "Effects.kt" to effects)

  private fun key(file: String, literal: String): String {
    val text = fixtures.getValue(file)
    val at = text.indexOf(literal)
    assertTrue("fixture must hold `$literal` once", at >= 0 && text.indexOf(literal, at + 1) < 0)
    return "$file:$at"
  }

  /** [key] as the stream carries it, in the interpreted namespace. */
  private fun ikey(file: String, literal: String): String = "i:" + key(file, literal)

  private class Produced(
    val on: OpStreamModel?,
    val off: OpStreamModel?,
    val keys: Set<String>,
    val own: List<String>,
    val foreign: Set<String>,
  )

  private val produced: Map<String, Produced> by lazy { compileAndProduce() }

  /** Each `[55, keyIdx, defaultIdx, kind]` in [model]'s top-level ops, as (key, default, kind). */
  private fun literalReads(model: OpStreamModel): List<Triple<String, Const, Int>> {
    val out = ArrayList<Triple<String, Const, Int>>()
    var i = 0
    while (i < model.ops.size) {
      val width = OpStreamProducer.opWidth(model.ops, i) ?: error("unknown op ${model.ops[i]} at $i")
      if (model.ops[i] == 55) {
        out += Triple((model.consts[model.ops[i + 1]] as Const.S).value, model.consts[model.ops[i + 2]], model.ops[i + 3])
      }
      i += width
    }
    return out
  }

  @Test
  fun `a literal argument is read through the overlay under the wrap's key`() {
    val p = produced.getValue("Plain")
    val on = assertNotNull("Plain converts with literal reads", p.on).let { p.on!! }
    assertEquals(
      listOf(
        Triple(ikey("Screen.kt", "\"Hello\""), Const.S("Hello") as Const, 0),
        Triple(ikey("Screen.kt", "42"), Const.I(42) as Const, 0),
      ),
      literalReads(on),
    )
    assertEquals(setOf(key("Screen.kt", "\"Hello\""), key("Screen.kt", "42")), p.keys)
    assertEquals(p.keys, OpStreamProducer.literalReadKeysOf(on))
    assertEquals("both are the body's own", p.keys.sorted(), p.own)
  }

  @Test
  fun `a value-class literal is read as its payload and rebuilt by kind`() {
    val on = produced.getValue("ValueClasses").on
    assertNotNull("ValueClasses converts with literal reads", on)
    assertEquals(
      listOf(
        Triple(ikey("Screen.kt", "0xFF112233"), Const.L(0xFF112233) as Const, 1),
        Triple(ikey("Screen.kt", "16"), Const.I(16) as Const, 2),
        Triple(ikey("Screen.kt", "14"), Const.I(14) as Const, 3),
      ),
      literalReads(on!!),
    )
  }

  @Test
  fun `the wrap's exclusions stay constants and are not keys`() {
    val skips = produced.getValue("Skips")
    assertEquals(listOf(ikey("Screen.kt", "\"Skip\"")), literalReads(skips.on!!).map { it.first })
    assertEquals("1 is never wrapped", setOf(key("Screen.kt", "\"Skip\"")), skips.keys)
    val remembered = produced.getValue("Remembered")
    assertFalse("a literal under remember is not a key", key("Screen.kt", "77") in remembered.keys)
    remembered.on?.let { on -> assertFalse("nor read through the overlay", literalReads(on).any { it.first.endsWith(":${screen.indexOf("77")}") }) }
  }

  /**
   * The wrap leaves an effect's block alone (it runs once per launch), so the producer must not key it either; an
   * installed stream reading it through the overlay would count a patch to it as applied while the effect kept the old
   * block. The effect's key is read every composition and stays a key.
   */
  @Test
  fun `an effect's block is not keyed, its key is`() {
    assertEquals(
      setOf(key("Screen.kt", "\"EffectKey\""), key("Screen.kt", "\"AfterEffect\""), key("Screen.kt", "3131")),
      produced.getValue("Effected").keys,
    )
  }

  @Test
  fun `a top-level constant val of another file stays a constant, and its file is named by path`() {
    val p = produced.getValue("FromTheme")
    assertNotNull("FromTheme converts with literal reads", p.on)
    assertEquals("no read of another file's literal", emptyList<Triple<String, Const, Int>>(), literalReads(p.on!!))
    assertEquals("no key of it either: its offsets are into a text the IDE may not hold", emptySet<String>(), p.keys)
    assertEquals(emptySet<String>(), OpStreamProducer.literalReadKeysOf(p.on))
    assertEquals("by path, since two files can share the name a key carries", 1, p.foreign.size)
    assertTrue(p.foreign.single(), p.foreign.single().endsWith("/src/Theme.kt"))
  }

  @Test
  fun `a top-level constant val of the same file is read under its declaration's key`() {
    val p = produced.getValue("FromLocal")
    assertNotNull("FromLocal converts with literal reads", p.on)
    assertEquals(
      listOf(Triple(ikey("Screen.kt", "0xFF889900"), Const.L(0xFF889900) as Const, 1)),
      literalReads(p.on!!),
    )
    assertEquals(setOf(key("Screen.kt", "0xFF889900")), p.keys)
    assertEquals("the val's literal is outside the body, where compiled code reads it", emptyList<String>(), p.own)
    assertTrue("Gap and Body are Theme.kt's", p.foreign.single().endsWith("/src/Theme.kt"))
    assertEquals("a body reading only its own file names no other", emptySet<String>(), produced.getValue("Plain").foreign)
  }

  @Test
  fun `a fingerprint does not move when only the offsets of the body move`() {
    val plain = produced.getValue("Plain").on!!
    val moved = produced.getValue("Shifted").on!!
    assertFalse(
      "control: the raw models differ, by their keys",
      OpStreamManifestWriter.canonicalModelJson(plain) == OpStreamManifestWriter.canonicalModelJson(moved),
    )
    assertEquals(
      OpStreamManifestWriter.coveredDeclFingerprintSource(plain, ""),
      OpStreamManifestWriter.coveredDeclFingerprintSource(moved, ""),
    )
  }

  @Test
  fun `without the option every stream is the one produced before`() {
    for ((name, p) in produced) {
      val off = p.off ?: continue
      var i = 0
      while (i < off.ops.size) {
        assertFalse("$name reads no literal without the option", off.ops[i] == 55)
        i += OpStreamProducer.opWidth(off.ops, i) ?: error("unknown op in $name")
      }
    }
  }

  // ─── In-process K2 (FIR) JVM compiler: the harness of OpStreamProducerAnimateAsStateGoldenTest.
  private fun compileAndProduce(): Map<String, Produced> {
    val workDir = File("build/op-stream-producer-test/literal-reads-${System.nanoTime()}").apply {
      deleteRecursively()
      mkdirs()
    }
    val srcDir = File(workDir, "src").apply { mkdirs() }
    val outDir = File(workDir, "classes").apply { mkdirs() }
    fixtures.forEach { (name, text) -> File(srcDir, name).writeText(text) }
    val messages = mutableListOf<String>()
    val collector = object : MessageCollector {
      override fun clear() {}
      override fun hasErrors(): Boolean = messages.any { it.startsWith("ERROR:") }
      override fun report(severity: CompilerMessageSeverity, message: String, location: CompilerMessageSourceLocation?) {
        messages += "${severity.name}: $message"
      }
    }
    val sink = LinkedHashMap<String, Produced>()
    val disposable = Disposer.newDisposable("OpStreamProducerLiteralReadsGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-producer-literal-reads-test-module")
        put(JVMConfigurationKeys.OUTPUT_DIRECTORY, outDir)
        put(JVMConfigurationKeys.JVM_TARGET, JvmTarget.JVM_17)
        put(
          CommonConfigurationKeys.LANGUAGE_VERSION_SETTINGS,
          LanguageVersionSettingsImpl(LanguageVersion.LATEST_STABLE, ApiVersion.LATEST_STABLE),
        )
        addJvmClasspathRoots(
          System.getProperty("java.class.path").orEmpty().split(File.pathSeparator)
            .filter { it.isNotBlank() }.map { File(it) }.filter { it.exists() },
        )
        addKotlinSourceRoot(srcDir.absolutePath)
        put(JVMConfigurationKeys.JDK_HOME, File(System.getProperty("java.home")))
        configureJdkClasspathRoots()
      }
      configuration.registerIrExtensionsForTest(LiteralReadsCaptureExtension(sink))
      val ok = compileForTest(configuration, disposable)
      // `ok` alone is not enough: a compile can return true over an unresolved reference, and no test then runs.
      assertTrue("fixture compiles: $messages", ok && !collector.hasErrors())
      return sink
    } finally {
      Disposer.dispose(disposable)
    }
  }

  /** Runs the producer over every top-level function but Theme.kt's and the stand-in's, with and without literal reads. */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private class LiteralReadsCaptureExtension(private val sink: MutableMap<String, Produced>) : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
      for (file in moduleFragment.files) {
        if (file.fileEntry.name.endsWith("Theme.kt") || file.fileEntry.name.endsWith("Effects.kt")) continue
        for (decl in file.declarations) {
          if (decl !is IrSimpleFunction) continue
          val on = OpStreamProducer.bodyToOpStream(decl, literalReads = true)
          val index = OpStreamProducer.literalKeyIndex(decl)
          sink[decl.name.asString()] = Produced(
            on = on,
            off = OpStreamProducer.bodyToOpStream(decl),
            keys = index.allKeys.toSet(),
            own = on?.let { OpStreamProducer.ownLiteralKeysOf(decl, OpStreamProducer.literalReadKeysOf(it)) }.orEmpty(),
            foreign = index.foreignPaths.toSet(),
          )
        }
      }
    }
  }
}
