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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Golden tests for branch-arm outer captures: they share the frame's capture registry (sibling of
 * [OpStreamProducerCapturedContentGoldenTest]).
 *
 * The [argSource]/`stackablePushOps` outer-capture routes fire inside a conditional arm too
 * (`Container { if (c) Sink(outerLocal) }`), and the arm runs in the same frame as its enclosing content
 * body. If each arm minted its `OP_LOAD_PARAM (params.size + k)` index in its own, discarded capture
 * registry:
 *  - with the content body holding its own straight-line capture, the arm's index would collide with the
 *    parent's capture slot (validator-accepted under the widened `valueParamCount + capCount` bound) and
 *    the arm would render the wrong outer local's value, silently;
 *  - with zero parent captures the content would emit plain op-6 and the arm's index would fall out of
 *    bounds, a whole-stream install-reject.
 *
 * What these pin (exact ops, so the wrong-render scenario is structurally impossible):
 *  1. the two-capture shape: straight-line capture (idx 0) + a different arm capture (idx 1); the capture
 *     pushes are `[16 slot0, 16 slot1]`, capCount 2, and the arm loads `OP_LOAD_PARAM 2`
 *     (= enclosingParams.size 1 + the parent registry's index 1 for that slot), never the colliding 1;
 *  2. the zero-parent-capture shape converts through op-38 (the arm capture alone creates the content
 *     capture; capCount 1) instead of emitting op-6 + an out-of-bounds arm load;
 *  3. the same-slot dedup: an arm re-reading the straight-line-captured local shares its index (capCount
 *     stays 1);
 *  4. the value-branch twin (`Sink(if (c) outer.p else 0)` inside content) rides the same shared
 *     registry through `branchValueStream`.
 */
class OpStreamProducerBranchArmCaptureGoldenTest {

  // ── Opcodes: the exact runtime-contract ints.
  private val OP_LOAD_CONST = 7
  private val OP_LOAD_PARAM = 8
  private val OP_INVOKE_COMPOSABLE_STACK = 9
  private val OP_LOAD_LOCAL = 16
  private val OP_IF_VALUE = 22
  private val OP_IF = 29
  private val OP_CONTENT_CAPTURED = 38

  private val SINK_PALETTE_ID = "demo.SinkPalette(demo.Palette)".hashCode()

  private val fixtures = mapOf(
    "BranchArmCapture.kt" to """
      package demo

      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.remember

      class Palette(val tone: Int)
      @Composable fun SinkPalette(p: Palette) { }
      @Composable fun SinkInt(v: Int) { }
      @Composable fun Container(content: @Composable () -> Unit) { content() }

      // (1) a straight-line capture PLUS a different outer local read inside the arm — the collision
      //     shape: an arm minting from a discarded registry would take index 1 (= the parent's `first`
      //     capture), so the arm would render `first` where the source reads `second`.
      @Composable fun ArmSecondCaptureHost(flag: Boolean) {
        val first = remember { Palette(1) }
        val second = remember { Palette(2) }
        Container {
          SinkPalette(first)
          if (flag) { SinkPalette(second) }
        }
      }

      // (2) ZERO parent captures — emitted as op-6 (an empty registry), the content would leave the
      //     arm's load outside the frame bound → whole-stream install-reject.
      @Composable fun ArmOnlyCaptureHost(flag: Boolean) {
        val palette = remember { Palette(3) }
        Container {
          if (flag) { SinkPalette(palette) }
        }
      }

      // (3) the arm re-reads the SAME outer local the straight line captured — dedup must share the slot.
      @Composable fun ArmSharedSlotHost(flag: Boolean) {
        val palette = remember { Palette(4) }
        Container {
          SinkPalette(palette)
          if (flag) { SinkPalette(palette) }
        }
      }

      // (4) the VALUE-branch twin: the arm of a value-`if` reads the outer local (via a getter hop).
      @Composable fun ValueArmCaptureHost(flag: Boolean) {
        val palette = remember { Palette(5) }
        Container {
          SinkInt(if (flag) palette.tone else 0)
        }
      }
    """.trimIndent(),
  )

  private val compiled: Compiled by lazy {
    compileAndProduce(freshWorkDir("branch-arm-capture")).also {
      val errors = it.messages.filter { m -> m.startsWith("ERROR:") }
      assertTrue("compile had errors: $errors", errors.isEmpty())
      assertTrue("compile failed: ${it.messages}", it.success)
    }
  }
  private val produced: Map<String, OpStreamModel?> get() = compiled.produced

  // ── traversal helpers ────────────────────────────────────────────────────────────────────────────────

  /** The host stream's op-38 tail: `[…capture pushes…, 38, id, nestedIdx, capCount]` closes the body. */
  private class CapturedContentSite(
    val capturePushes: List<Int>,
    val nested: OpStreamModel,
    val capCount: Int,
  )

  /** Decode the trailing op-38 site of [host] (these fixtures end on the `Container { … }` statement). */
  private fun capturedContentTail(name: String, host: OpStreamModel): CapturedContentSite {
    val ops = host.ops
    assertTrue("$name: stream too short to end in an op-38 site: ${ops.toList()}", ops.size >= 4)
    assertEquals(
      "$name must emit the CAPTURED content variant (op-38) as its final statement — op-6 here means " +
        "the frame's capture registry never saw the arm's capture (the discarded-registry bug); " +
        "ops: ${ops.toList()}",
      OP_CONTENT_CAPTURED,
      ops[ops.size - 4],
    )
    val capCount = ops[ops.size - 1]
    val nestedIdx = ops[ops.size - 2]
    assertTrue("$name: capCount $capCount must be positive", capCount > 0)
    val pushes = (0 until 2 * capCount).map { ops[ops.size - 4 - 2 * capCount + it] }
    val nested = (host.consts[nestedIdx] as Const.Nested).stream
    return CapturedContentSite(pushes, nested, capCount)
  }

  /** The nested sub-stream models of the first op-29 in [stream], as (then, else). */
  private fun composableIfArms(name: String, stream: OpStreamModel): Pair<OpStreamModel, OpStreamModel> {
    var i = 0
    while (i < stream.ops.size && stream.ops[i] != OP_IF) i++
    assertTrue("$name: no OP_IF in the content stream: ${stream.ops.toList()}", i < stream.ops.size)
    val thenModel = (stream.consts[stream.ops[i + 2]] as Const.Nested).stream
    val elseModel = (stream.consts[stream.ops[i + 4]] as Const.Nested).stream
    return thenModel to elseModel
  }

  // ── (1) the collision shape ──────────────────────────────────────────────────────────────────────────

  @Test
  fun armCaptureLandsInTheParentRegistry_indexPastTheStraightLineCapture() {
    val host = produced.getValue("ArmSecondCaptureHost")
    assertNotNull("ArmSecondCaptureHost must convert", host)
    assertEquals("host arity is [flag] only", 1, host!!.valueParamCount)
    val site = capturedContentTail("ArmSecondCaptureHost", host)

    // Both outer slots ride: `first` (straight-line) then `second` (arm-allocated); the arm's capture
    // flowed through the shared registry into the content call site's pushes. The concrete slot numbers
    // are allocator detail (each `remember` binding burns a temp slot too); the pins are the shape (two
    // distinct slot loads in first-use order) and the arm-side indices below.
    assertEquals("capCount must count the arm's capture too", 2, site.capCount)
    assertEquals("two [16, slot] pushes", 4, site.capturePushes.size)
    assertEquals(OP_LOAD_LOCAL, site.capturePushes[0])
    assertEquals(OP_LOAD_LOCAL, site.capturePushes[2])
    assertTrue(
      "the two pushed slots must be DISTINCT outer locals (first, second): ${site.capturePushes}",
      site.capturePushes[1] != site.capturePushes[3],
    )
    // The content stream addresses params [flag] + caps [first, second] → widened count 3.
    assertEquals(
      "the content stream's valueParamCount must span params + BOTH captures",
      3,
      site.nested.valueParamCount,
    )

    // The straight-line read loads capture 0 at index 1 (= params.size 1 + 0)…
    val contentOps = site.nested.ops.toList()
    assertEquals(
      "the straight-line `SinkPalette(first)` must open the content stream as [8 1, 9 id 1]",
      listOf(OP_LOAD_PARAM, 1, OP_INVOKE_COMPOSABLE_STACK, SINK_PALETTE_ID, 1),
      contentOps.take(5),
    )
    // …and the arm loads capture 1 at index 2, the parent registry's index for `second`'s slot. An index of
    // 1 here would pass the validator (widened bound) and the runtime would resolve it to `first`: a silent
    // wrong render.
    val (thenArm, _) = composableIfArms("ArmSecondCaptureHost", site.nested)
    assertEquals(
      "the arm's read of `second` must load OP_LOAD_PARAM 2 — enclosingParams.size (1) + the PARENT " +
        "registry's capture index (1) for that slot; a discarded registry's index 1 would collide with `first`",
      listOf(OP_LOAD_PARAM, 2, OP_INVOKE_COMPOSABLE_STACK, SINK_PALETTE_ID, 1),
      thenArm.ops.toList(),
    )
  }

  // ── (2) the zero-parent-capture shape ────────────────────────────────────────────────────────────────

  @Test
  fun armOnlyCapture_createsTheContentCapture_insteadOfRejecting() {
    val host = produced.getValue("ArmOnlyCaptureHost")
    assertNotNull("ArmOnlyCaptureHost must convert", host)
    val site = capturedContentTail("ArmOnlyCaptureHost", host!!)

    assertEquals("capCount 1 — created by the arm", 1, site.capCount)
    assertEquals("one [16, slot] push — the ARM-allocated capture alone", 2, site.capturePushes.size)
    assertEquals(OP_LOAD_LOCAL, site.capturePushes[0])
    assertEquals("params [flag] + 1 capture", 2, site.nested.valueParamCount)

    val (thenArm, elseArm) = composableIfArms("ArmOnlyCaptureHost", site.nested)
    assertEquals(
      "the arm must load the capture at index 1 (params.size 1 + capture 0) — as op-6 this stream would " +
        "carry an out-of-frame load and be install-rejected on device",
      listOf(OP_LOAD_PARAM, 1, OP_INVOKE_COMPOSABLE_STACK, SINK_PALETTE_ID, 1),
      thenArm.ops.toList(),
    )
    assertEquals("the one-armed if's else stream stays empty", 0, elseArm.ops.size)
  }

  // ── (3) same-slot dedup across the straight line and the arm ─────────────────────────────────────────

  @Test
  fun armReReadingTheStraightLineCapture_sharesItsIndex() {
    val host = produced.getValue("ArmSharedSlotHost")
    assertNotNull("ArmSharedSlotHost must convert", host)
    val site = capturedContentTail("ArmSharedSlotHost", host!!)

    assertEquals("ONE shared capture (dedup by slot)", 1, site.capCount)
    assertEquals("one [16, slot] push", 2, site.capturePushes.size)
    assertEquals(OP_LOAD_LOCAL, site.capturePushes[0])

    val contentOps = site.nested.ops.toList()
    assertEquals(
      "the straight-line read loads index 1",
      listOf(OP_LOAD_PARAM, 1, OP_INVOKE_COMPOSABLE_STACK, SINK_PALETTE_ID, 1),
      contentOps.take(5),
    )
    val (thenArm, _) = composableIfArms("ArmSharedSlotHost", site.nested)
    assertEquals(
      "the arm's re-read of the SAME slot must resolve to the SAME index 1 through the shared registry",
      listOf(OP_LOAD_PARAM, 1, OP_INVOKE_COMPOSABLE_STACK, SINK_PALETTE_ID, 1),
      thenArm.ops.toList(),
    )
  }

  // ── (4) the value-branch twin (branchValueStream shares the registry too) ────────────────────────────

  @Test
  fun valueBranchArmCapture_ridesTheSharedRegistry() {
    val host = produced.getValue("ValueArmCaptureHost")
    assertNotNull("ValueArmCaptureHost must convert", host)
    val site = capturedContentTail("ValueArmCaptureHost", host!!)

    assertEquals(1, site.capCount)
    assertEquals("one [16, slot] push — the value-arm's capture", 2, site.capturePushes.size)
    assertEquals(OP_LOAD_LOCAL, site.capturePushes[0])

    // Locate the value-if and its then sub-stream: the arm reads `palette.tone` off the captured extra
    // param, so its receiver load must be OP_LOAD_PARAM 1 (params.size 1 + capture 0).
    val ops = site.nested.ops
    var i = 0
    while (i < ops.size && ops[i] != OP_IF_VALUE) i++
    assertTrue("no OP_IF_VALUE in the content stream: ${ops.toList()}", i < ops.size)
    val thenArm = (site.nested.consts[ops[i + 1]] as Const.Nested).stream
    assertEquals(
      "the value arm's receiver must be the captured extra-param load [8, 1]",
      listOf(OP_LOAD_PARAM, 1),
      thenArm.ops.toList().take(2),
    )
    val elseArm = (site.nested.consts[ops[i + 2]] as Const.Nested).stream
    assertEquals(
      "the else arm pushes the 0 literal",
      OP_LOAD_CONST,
      elseArm.ops.toList().first(),
    )
  }

  // ─── In-process K2 (FIR) JVM compiler: the same self-contained harness as the sibling goldens.
  private data class Compiled(
    val success: Boolean,
    val messages: List<String>,
    val produced: Map<String, OpStreamModel?>,
  )

  private fun compileAndProduce(workDir: File): Compiled {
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
    val disposable = Disposer.newDisposable("OpStreamProducerBranchArmCaptureGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-producer-branch-arm-capture-test-module")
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
      configuration.registerIrExtensionsForTest(BranchArmCaptureExtension(produced))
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

/** Read-only extension: runs the producer over every top-level function and records name → model (or null). */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private class BranchArmCaptureExtension(
  private val sink: MutableMap<String, OpStreamModel?>,
) : IrGenerationExtension {
  override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
    for (file in moduleFragment.files) {
      for (decl in file.declarations) {
        if (decl is IrSimpleFunction) {
          sink[decl.name.asString()] = OpStreamProducer.bodyToOpStream(decl)
        }
      }
    }
  }
}
