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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Non-interference pin for the producer's diagnosed entry point.
 *
 * `bodyToOpStreamDiagnosed` records why a body bailed. The manifest extension calls it instead of
 * `bodyToOpStream`, and every shipped iOS op-stream comes from that call, so turning diagnosis on must not
 * change a single emitted op.
 *
 * The diagnostic collector is consulted only in `statementsToStream`'s failure branch, so a body where
 * nothing fails cannot reach it. This test checks that instead of assuming it: it runs both entry points over
 * the same `IrSimpleFunction` and asserts structural equality of the results, across a fixture set spanning
 * both outcomes (converting bodies with consts / nested content / locals, and bailing bodies of several
 * distinct causes).
 *
 * Making `statementsToStream` take its diagnostic path unconditionally, or letting the collector
 * rewind/replay affect the emitted stream, turns this red while the exclusion tests stay green.
 */
class ProducerDiagnosisParityTest {

  /**
   * Spans the two outcomes and the interesting middles: bodies that convert with const pools, with nested
   * content sub-streams and with local slots (where a rewind bug would corrupt indices), plus bodies that bail
   * late (after emitting ops), where a naive "keep walking" collector would leave the scope dirty and change
   * what a later statement produces.
   */
  private val fixtures = mapOf(
    "Screen.kt" to """
      package demo

      import androidx.compose.foundation.layout.padding
      import androidx.compose.runtime.Composable
      import androidx.compose.ui.Modifier
      import androidx.compose.ui.unit.dp

      @Composable fun Label(text: String) { }
      @Composable fun Padded(modifier: Modifier) { }
      @Composable fun Badge(n: Int) { }
      @Composable fun Container(content: @Composable () -> Unit) { }
      @Composable inline fun InlineWrapper(content: @Composable () -> Unit) { content() }

      // ── converting shapes
      @Composable fun Empty() { }
      @Composable fun OneLeaf() { Label("a") }
      @Composable fun TwoLeaves() { Label("a"); Badge(7) }
      @Composable fun Forwarded(text: String) { Label(text) }
      @Composable fun Nested() { Container { Label("in"); Badge(1) } }
      @Composable fun InInline() { InlineWrapper { Label("in") } }
      // A capture under a capturing content: the manifest ships the DIAGNOSED stream, so the renumbering pass must
      // run on both entries.
      @Composable fun NestedCapture() {
        val m = Modifier.padding(1.dp)
        Container { Padded(m); val n = Modifier.padding(2.dp); Container { Padded(n) } }
      }

      // ── bailing shapes, each a different cause and several bailing LATE (after ops were emitted),
      //    which is exactly where a collector that failed to rewind would corrupt the survivor.
      fun sideEffect(): Any = Unit  // a plain UNIT fn converts (op-13+op-44); an UNSTABLE `Any` return keeps the NON_COMPOSABLE_CALL bail
      @Composable fun BailsFirst() { sideEffect(); Label("after") }
      @Composable fun BailsLate() { Label("before"); sideEffect() }
      @Composable fun BailsMiddle() { Label("a"); sideEffect(); Badge(2) }
      @Composable fun BailsInNested() { Container { sideEffect() } }
      @Composable fun Mutates(v: Int) { Label("x"); sideEffect() }

      // ── sites that pay memoization slots under a MemoModel (a capturing lambda, a capturing content).
      fun log(s: String) { }
      @Composable fun Clicker(onClick: () -> Unit) { }
      @Composable fun Clicks(p: String) { Label(p); Clicker { log(p) } }
      @Composable fun ClicksInContent(p: String) { Container { Clicker { log(p) } } }
    """.trimIndent(),
  )

  @Test fun `a diagnosed conversion produces the byte-identical stream the production entry produces`() {
    val captured = LinkedHashMap<String, Pair<OpStreamModel?, OpStreamModel?>>()
    val messages = compile(captured)
    assertTrue("compile must succeed: $messages", messages.none { it.startsWith("ERROR") })
    assertTrue("the capture extension must have run", captured.isNotEmpty())

    // Both outcomes must be represented, else the equality below could hold vacuously.
    assertTrue(
      "the fixture must contain CONVERTING bodies\n${captured.keys}",
      captured.values.count { it.first != null } >= 5,
    )
    assertTrue(
      "the fixture must contain BAILING bodies\n${captured.keys}",
      captured.values.count { it.first == null } >= 5,
    )

    for ((name, pair) in captured) {
      val (production, diagnosed) = pair
      assertEquals(
        "`$name`: the diagnosed entry must return the IDENTICAL model — the manifest extension calls it, " +
          "so any divergence here is a divergence in every shipped iOS op-stream",
        production,
        diagnosed,
      )
    }
  }

  @Test fun `with the memo model the two entries still produce the same streams, and the model is paid`() {
    val captured = LinkedHashMap<String, Pair<OpStreamModel?, OpStreamModel?>>()
    val messages = compile(captured, memo = OpStreamProducer.MemoModel(arm = true))
    assertTrue("compile must succeed: $messages", messages.none { it.startsWith("ERROR") })
    for ((name, pair) in captured) {
      assertEquals("`$name` under the memo model", pair.first, pair.second)
    }
    // Positive control: the model reached the conversion, or the equality above held over streams that pay nothing.
    val clicks = captured.getValue("Clicks").first
    assertTrue("Clicks converts and pays its lambda's slots: ${clicks?.ops?.toList()}", clicks != null && 48 in clicks.ops.toList())
  }

  /**
   * The shipped options: the content wrap and the layout keys are on by default and group keys ride with them
   * when asked for, and the manifest ships the diagnosed stream, so both entries must agree under them too.
   */
  @Test fun `with the content wrap and the group keys the two entries still produce the same streams`() {
    for (groupKeys in listOf(false, true)) {
      val captured = LinkedHashMap<String, Pair<OpStreamModel?, OpStreamModel?>>()
      val messages = compile(
        captured,
        memo = OpStreamProducer.MemoModel(arm = true),
        groupKeys = groupKeys,
        wrapContent = true,
        layoutKeys = true,
        inlineWrap = true,
      )
      assertTrue("compile must succeed: $messages", messages.none { it.startsWith("ERROR") })
      for ((name, pair) in captured) {
        assertEquals("`$name` with the content wrap, groupKeys=$groupKeys", pair.first, pair.second)
      }
      // Positive controls: the wraps reached the conversion, or the equality above held over streams that wrap nothing.
      val nested = captured.getValue("Nested").first
      assertTrue("Nested converts and wraps its content: ${nested?.ops?.toList()}", nested != null && 54 in nested.ops.toList())
      val inInline = captured.getValue("InInline").first
      assertTrue(
        "InInline converts and brackets its inline content: ${inInline?.consts}",
        inInline != null && inInline.consts.any { it is Const.Nested && it.stream.ops.firstOrNull() == 27 },
      )
    }
  }

  /**
   * Without strong skipping both entries refuse the same bodies (a capturing lambda in a group the compiled
   * body shares), each with its reason, and still agree on every body they convert.
   */
  @Test fun `without strong skipping the two entries refuse the same bodies`() {
    val captured = LinkedHashMap<String, Pair<OpStreamModel?, OpStreamModel?>>()
    val bails = LinkedHashMap<String, Int>()
    val messages = compile(
      captured,
      bails,
      memo = OpStreamProducer.MemoModel(arm = true),
      wrapContent = true,
      layoutKeys = true,
      inlineWrap = true,
      strongSkipping = false,
    )
    assertTrue("compile must succeed: $messages", messages.none { it.startsWith("ERROR") })
    for ((name, pair) in captured) {
      assertEquals("`$name` without strong skipping", pair.first, pair.second)
      if (pair.first == null) assertTrue("`$name` refused with no reason", bails.getValue(name) >= 1)
    }
    // Positive controls: the root's capturing lambda is refused; the one in a wrapped content (keyed by the
    // interpreted body alone) is not.
    assertEquals("Clicks memoizes at its root: refused", null, captured.getValue("Clicks").first)
    assertTrue("ClicksInContent's lambda sits in a W content: converts", captured.getValue("ClicksInContent").first != null)
  }

  @Test fun `every bailing body yields at least one reason and every converting body yields none`() {
    val captured = LinkedHashMap<String, Pair<OpStreamModel?, OpStreamModel?>>()
    val bails = LinkedHashMap<String, Int>()
    compile(captured, bails)
    for ((name, pair) in captured) {
      if (pair.first == null) {
        assertTrue("`$name` BAILed but recorded no reason — the funnel must be total", bails.getValue(name) >= 1)
      } else {
        assertEquals("`$name` CONVERTED but recorded a reason — a stale note would mislead a reader", 0, bails.getValue(name))
      }
    }
  }

  // ── in-process K2 (FIR) JVM harness: the same shape `OpStreamProducerGoldenTest` uses, with an
  //    extension that runs both producer entry points over the same declaration. ────────────────────────

  private fun compile(
    sink: MutableMap<String, Pair<OpStreamModel?, OpStreamModel?>>,
    bailCounts: MutableMap<String, Int> = LinkedHashMap(),
    memo: OpStreamProducer.MemoModel? = null,
    groupKeys: Boolean = false,
    wrapContent: Boolean = false,
    layoutKeys: Boolean = false,
    inlineWrap: Boolean = false,
    strongSkipping: Boolean = true,
  ): List<String> {
    val workDir = File("build/producer-diagnosis-parity/${System.nanoTime()}").apply { mkdirs() }
    val srcDir = File(workDir, "src").apply { mkdirs() }
    val outDir = File(workDir, "classes").apply { mkdirs() }
    fixtures.forEach { (name, text) -> File(srcDir, name).writeText(text) }

    val messages = mutableListOf<String>()
    val collector = object : MessageCollector {
      override fun clear() {}
      override fun hasErrors(): Boolean = messages.any { it.startsWith("ERROR") }
      override fun report(
        severity: CompilerMessageSeverity,
        message: String,
        location: CompilerMessageSourceLocation?,
      ) {
        messages += "${severity.name}: $message"
      }
    }

    val disposable = Disposer.newDisposable("ProducerDiagnosisParityTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "producer-diagnosis-parity")
        put(JVMConfigurationKeys.OUTPUT_DIRECTORY, outDir)
        put(JVMConfigurationKeys.JVM_TARGET, JvmTarget.JVM_17)
        put(
          CommonConfigurationKeys.LANGUAGE_VERSION_SETTINGS,
          LanguageVersionSettingsImpl(LanguageVersion.LATEST_STABLE, ApiVersion.LATEST_STABLE),
        )
        addJvmClasspathRoots(
          System.getProperty("java.class.path").orEmpty()
            .split(File.pathSeparator).filter { it.isNotBlank() }.map { File(it) }.filter { it.exists() },
        )
        addKotlinSourceRoot(srcDir.absolutePath)
        put(JVMConfigurationKeys.JDK_HOME, File(System.getProperty("java.home")))
        configureJdkClasspathRoots()
      }
      configuration.registerIrExtensionsForTest(
        ParityCaptureExtension(sink, bailCounts, memo, groupKeys, wrapContent, layoutKeys, inlineWrap, strongSkipping),
      )
      compileForTest(configuration, disposable)
      return messages.toList()
    } finally {
      Disposer.dispose(disposable)
    }
  }
}

/**
 * Runs both producer entry points over each top-level function and records `(production, diagnosed)` plus
 * the number of reasons the diagnosed run collected. Order matters: the production entry runs first, so a
 * diagnosed run that mutated shared state would be caught by the second comparison rather than masked by it.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private class ParityCaptureExtension(
  private val sink: MutableMap<String, Pair<OpStreamModel?, OpStreamModel?>>,
  private val bailCounts: MutableMap<String, Int>,
  private val memo: OpStreamProducer.MemoModel? = null,
  private val groupKeys: Boolean = false,
  private val wrapContent: Boolean = false,
  private val layoutKeys: Boolean = false,
  private val inlineWrap: Boolean = false,
  private val strongSkipping: Boolean = true,
) : IrGenerationExtension {
  override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
    for (file in moduleFragment.files) {
      for (decl in file.declarations) {
        if (decl !is IrSimpleFunction) continue
        val name = decl.name.asString()
        val production = OpStreamProducer.bodyToOpStream(decl, memo, groupKeys, wrapContent, layoutKeys, inlineWrap, strongSkipping)
        val diagnosis =
          OpStreamProducer.bodyToOpStreamDiagnosed(decl, memo, groupKeys, wrapContent, layoutKeys, inlineWrap, strongSkipping)
        sink[name] = production to diagnosis.model
        bailCounts[name] = diagnosis.bails.size
      }
    }
  }
}
