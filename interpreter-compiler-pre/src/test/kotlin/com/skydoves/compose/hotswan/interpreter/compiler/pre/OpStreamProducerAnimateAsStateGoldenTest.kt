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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **Golden for the arg-forwarding `animate*AsState(target)` value exit.** It lets `by
 * animate*AsState(if (sel) A else B)` (a common conditional) convert: the target is pushed via the existing
 * value ops (const / bare Float / value-if) and forwarded as `args[0]` into op-14
 * ([OP_INVOKE_COMPOSABLE_VALUE]), the arg-carrying value exit, whose registered invoker fills `args[0]` into
 * the animation target and masks the trailing defaulted `animationSpec`/`label`/… params. Same in-process K2
 * harness as [OpStreamProducerRegisteredCallGoldenTest] (no Compose plugin: the pre-lowering vantage); the stubs
 * (`composestubs/ComposeAnimationStubs.kt` + `ComposeAnimationColorStubs.kt`) mirror the real
 * compose-animation declarations (fq names + declared param types + the deprecated-hidden sibling), so the
 * pinned ids are the real-world contract ints. Pins:
 *  - the `by`-delegate `val c by animateColorAsState(if (b) A else B)`: value-if target →
 *    `[…, OP_INVOKE_COMPOSABLE_VALUE, id, 1, OP_STORE_LOCAL, slot]`, and each read hops
 *    `[OP_LOAD_LOCAL, slot, OP_INVOKE_GETTER, hash("androidx.compose.runtime.State.value")]`;
 *  - a bare-Float family (`animateFloatAsState(if (b) 1f else 0.5f)`), a Dp family;
 *  - the op-14 id is `"<pkg>.<name>(<targetParamFq>)".hashCode()` (the single supplied value-param type),
 *    byte-identical to the registrar's [ComposableThunkInjector] `ANIMATE_AS_STATE_EXITS`;
 *  - a supplied `animationSpec` converts under the 2-arg id, while a supplied `label` bails (the
 *    all-masked invoker would drop it).
 */
class OpStreamProducerAnimateAsStateGoldenTest {

  // ── Opcodes: the exact ints the runtime contract assigns (hard-coded so a drift in either half is caught).
  private val OP_LOAD_CONST = 7
  private val OP_LOAD_PARAM = 8
  private val OP_INVOKE_COMPOSABLE_STACK = 9
  private val OP_INVOKE_GETTER = 11
  private val OP_INVOKE_COMPOSABLE_VALUE = 14
  private val OP_STORE_LOCAL = 15
  private val OP_LOAD_LOCAL = 16
  private val OP_IF_VALUE = 22
  private val OP_MAKE_LAMBDA = 19

  // ── op-14 ids: the registrar half's contract string `"<pkg>.<name>(<targetFq>)"`. The stubs declare the
  //    real fq names + target types, so these are the real-world ints the runtime registrar
  //    (`ANIMATE_AS_STATE_EXITS`) must key.
  private val ANIM_COLOR_ID =
    "androidx.compose.animation.animateColorAsState(androidx.compose.ui.graphics.Color)".hashCode()
  private val ANIM_FLOAT_ID = "androidx.compose.animation.core.animateFloatAsState(kotlin.Float)".hashCode()
  private val ANIM_DP_ID =
    "androidx.compose.animation.core.animateDpAsState(androidx.compose.ui.unit.Dp)".hashCode()
  private val STATE_VALUE_GETTER_ID = "androidx.compose.runtime.State.value".hashCode()

  // ── Exit-target ids (the sink composables the produced State.value flows into): the standard fqName(sig) hash.
  private val UI_FLOAT_ID = "com.skydoves.compose.hotswan.reload.UiFloat(kotlin.Float)".hashCode()
  private val UI_COLOR_ID =
    "com.skydoves.compose.hotswan.reload.UiColor(androidx.compose.ui.graphics.Color)".hashCode()
  private val UI_DP_ID = "com.skydoves.compose.hotswan.reload.UiDp(androidx.compose.ui.unit.Dp)".hashCode()

  // ── Value-class const vocabulary (VC_DP = 2, VC_COLOR = 1). bits: Dp = floatToRawIntBits; Color = ARGB Long.
  private fun dpBits(f: Float): Long = java.lang.Float.floatToRawIntBits(f).toLong()

  private val fixtures = mapOf(
    "AnimateFixtures.kt" to """
      package com.skydoves.compose.hotswan.reload

      import androidx.compose.animation.animateColorAsState
      import androidx.compose.animation.core.animateDpAsState
      import androidx.compose.animation.core.animateFloatAsState
      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.getValue
      import androidx.compose.ui.graphics.Color
      import androidx.compose.ui.unit.Dp
      import androidx.compose.ui.unit.dp

      // EXIT targets — the composables the produced State.value reads flow into.
      @Composable fun UiFloat(v: Float) { }
      @Composable fun UiColor(c: Color) { }
      @Composable fun UiDp(d: Dp) { }

      // ── animate*AsState positive — the `by animate*AsState(if …)` delegate shape (the dominant real-world one) ──

      // bare-Float branches: [LOAD_PARAM enabled, IF_VALUE t e, 14 floatId 1, STORE 0] + read hop into UiFloat.
      @Composable fun AlphaByFloat(enabled: Boolean) {
        val alpha by animateFloatAsState(if (enabled) 1f else 0.5f)
        UiFloat(alpha)
      }

      // Color branches (const Colors): the value-if target → 14 colorId 1, stored, read into UiColor.
      @Composable fun BgByColor(winner: Boolean) {
        val bg by animateColorAsState(if (winner) Color(0xFF112233) else Color(0xFF445566))
        UiColor(bg)
      }

      // Dp branches: [LOAD_PARAM active, IF_VALUE t e, 14 dpId 1, STORE 0] + read hop into UiDp.
      @Composable fun PadByDp(active: Boolean) {
        val pad by animateDpAsState(if (active) 6.dp else 0.dp)
        UiDp(pad)
      }

      // A non-delegate INLINE `.value` read: animateFloatAsState(...).value fed straight to UiFloat. The whole
      // animate call is a stackable value-EXIT; `.value` is a State.getter hop (op-11) on its result.
      @Composable fun InlineFloatValue(on: Boolean) {
        UiFloat(animateFloatAsState(if (on) 1f else 0f).value)
      }

      // ── a lambda op-47 cannot carry (it sets a property of its receiver) reading the delegate: op-19, capturing
      //    the delegate's slot, which the injector rebinds to `State.value` (Button's `graphicsLayer { this.alpha = … }`) ──
      class LayerStub { var alpha: Float = 1f }
      @Composable fun LayerHost(block: LayerStub.() -> Unit) { }
      @Composable fun AlphaSetByLayer(enabled: Boolean) {
        val alpha by animateFloatAsState(if (enabled) 1f else 0.5f)
        LayerHost { this.alpha = alpha }
      }
      // The control: the same lambda with a constant captures nothing.
      @Composable fun ConstSetByLayer() {
        LayerHost { this.alpha = 0.5f }
      }

      // ── animate*AsState BAILs (documented spec/label limit) ──
      // a SUPPLIED animationSpec (a custom spec) → the all-masked invoker would DROP it → BAIL (whole body null).
      @Composable fun BailSuppliedSpec(winner: Boolean) {
        val bg by animateColorAsState(
          if (winner) Color(0xFF112233) else Color(0xFF445566),
          androidx.compose.animation.core.tween(),
        )
        UiColor(bg)
      }
      // a SUPPLIED label → BAIL for the same reason.
      @Composable fun BailSuppliedLabel(on: Boolean) {
        val a by animateFloatAsState(if (on) 1f else 0f, label = "x")
        UiFloat(a)
      }
    """.trimIndent(),
  )

  // Compile the fixtures once for the whole class (a single KotlinCoreEnvironment per test class: creating
  // several in one fork intermittently trips an IntelliJ-core/kotlinx-coroutines classpath conflict in
  // `createForProduction`, unrelated to the code under test). All @Test methods assert against this map.
  private val compiled: Compiled by lazy {
    printContractIds()
    compileAndProduce(freshWorkDir("animate")).also {
      // Gate on the message stream too, so a stub/fixture error surfaces here, not as a confusing empty
      // produced map.
      val errors = it.messages.filter { m -> m.startsWith("ERROR:") }
      assertTrue("compile had errors: $errors", errors.isEmpty())
      assertTrue("compile failed: ${it.messages}", it.success)
    }
  }
  private val produced: Map<String, OpStreamModel?> get() = compiled.produced

  /**
   * A lambda the plain grammar cannot carry (it sets its receiver's property) that reads the `by` delegate:
   * the delegate's slot is the capture pushed ahead of op-19 (`captureCount = 1`). The control lambda, with
   * a constant, captures nothing.
   */
  @Test
  fun `a lambda reading the delegate captures its slot for op-19, and the constant control captures nothing`() {
    val captured = produced["AlphaSetByLayer"]
    assertTrue("AlphaSetByLayer must convert: $produced", captured != null)
    val ops = captured!!.ops.toList()
    val store = ops.windowed(2).indexOf(listOf(OP_STORE_LOCAL, 0))
    assertTrue("the delegate is stored in slot 0: $ops", store >= 0)
    val make = ops.indexOf(OP_MAKE_LAMBDA)
    assertTrue("op-19 follows the store: $ops", make > store)
    assertEquals("the delegate's slot is the pushed capture", listOf(OP_LOAD_LOCAL, 0), ops.subList(make - 2, make))
    assertEquals("one capture", 1, ops[make + 2])
    val control = produced["ConstSetByLayer"]?.ops?.toList()
    assertTrue("ConstSetByLayer converts: $produced", control != null)
    assertEquals("no capture", 0, control!![control.indexOf(OP_MAKE_LAMBDA) + 2])
  }

  /**
   * The `by animate*AsState(if …)` delegate shape: bare-Float, Color-const, and Dp families. Each: the
   * delegate init pushes the value-if target, op-14 forwards it (`argCount=1`), OP_STORE_LOCAL binds the
   * `State`; the `by`-read hops `[OP_LOAD_LOCAL, slot, OP_INVOKE_GETTER, State.value]` into the sink exit.
   */
  @Test
  fun producer_animateAsStateByDelegate_matchGoldens() {
    // AlphaByFloat: delegate init = [8 enabled, 22 0 1, 14 floatId 1], STORE 0; read = [16 0, 11 State.value]
    // then feed UiFloat via the value-stack exit.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0,
          OP_IF_VALUE, 0, 1,
          OP_INVOKE_COMPOSABLE_VALUE, ANIM_FLOAT_ID, 1,
          OP_STORE_LOCAL, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_GETTER, STATE_VALUE_GETTER_ID,
          OP_INVOKE_COMPOSABLE_STACK, UI_FLOAT_ID, 1,
        ),
        listOf(
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.F(1.0f)), 1)),
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.F(0.5f)), 1)),
        ),
        1,
      ),
      produced.getValue("AlphaByFloat"),
    )

    // BgByColor: Color-const branches (VC_COLOR = kindTag 1, ARGB Long payload).
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0,
          OP_IF_VALUE, 0, 1,
          OP_INVOKE_COMPOSABLE_VALUE, ANIM_COLOR_ID, 1,
          OP_STORE_LOCAL, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_GETTER, STATE_VALUE_GETTER_ID,
          OP_INVOKE_COMPOSABLE_STACK, UI_COLOR_ID, 1,
        ),
        listOf(
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.ValueClass(1, 0xFF112233L)), 1)),
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.ValueClass(1, 0xFF445566L)), 1)),
        ),
        1,
      ),
      produced.getValue("BgByColor"),
    )

    // PadByDp: Dp-const branches (VC_DP = kindTag 2, raw-float-bits payload).
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0,
          OP_IF_VALUE, 0, 1,
          OP_INVOKE_COMPOSABLE_VALUE, ANIM_DP_ID, 1,
          OP_STORE_LOCAL, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_GETTER, STATE_VALUE_GETTER_ID,
          OP_INVOKE_COMPOSABLE_STACK, UI_DP_ID, 1,
        ),
        listOf(
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.ValueClass(2, dpBits(6.0f))), 1)),
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.ValueClass(2, dpBits(0.0f))), 1)),
        ),
        1,
      ),
      produced.getValue("PadByDp"),
    )
  }

  /**
   * The inline `.value` read (`UiFloat(animateFloatAsState(if (on) 1f else 0f).value)`): the whole animate
   * call is a stackable value exit (op-14), `.value` is a State.value getter hop (op-11) on its result, then
   * the value-stack exit into UiFloat. Proves the target push → arg-value exit → State → `.value` chain in
   * the non-delegate position too.
   */
  @Test
  fun producer_animateAsStateInlineValue_matchGolden() {
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0,
          OP_IF_VALUE, 0, 1,
          OP_INVOKE_COMPOSABLE_VALUE, ANIM_FLOAT_ID, 1,
          OP_INVOKE_GETTER, STATE_VALUE_GETTER_ID,
          OP_INVOKE_COMPOSABLE_STACK, UI_FLOAT_ID, 1,
        ),
        listOf(
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.F(1.0f)), 1)),
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.F(0.0f)), 1)),
        ),
        1,
      ),
      produced.getValue("InlineFloatValue"),
    )
  }

  /** A supplied `animationSpec` converts under the 2-arg id; a supplied `label` bails (it would be dropped). */
  @Test
  fun producer_animateAsStateSuppliedSpecOrLabel_bails() {
    // A supplied `animationSpec` converts under the 2-arg id `"<fq>(<targetFq>,<specParamTypeFq>)"` with
    // argCount 2. A supplied label still bails: the invoker masks it, so it would be dropped.
    assertTrue("BailSuppliedSpec missing from produced map (compile issue?)", produced.containsKey("BailSuppliedSpec"))
    val spec = produced["BailSuppliedSpec"]
    assertTrue("a supplied animationSpec must now CONVERT via the 2-arg variant, saw null", spec != null)
    val specOps = spec!!.ops.toList()
    val specId = "androidx.compose.animation.animateColorAsState(androidx.compose.ui.graphics.Color," +
      "androidx.compose.animation.core.AnimationSpec)"
    assertTrue(
      "the stream must carry the 2-arg spec id (${'$'}{specId.hashCode()}) with argCount 2; ops: ${'$'}specOps",
      specOps.windowed(3).any { it[0] == 14 && it[1] == specId.hashCode() && it[2] == 2 },
    )
    assertTrue("BailSuppliedLabel missing from produced map (compile issue?)", produced.containsKey("BailSuppliedLabel"))
    assertNull("a supplied LABEL must still BAIL (it would be dropped)", produced["BailSuppliedLabel"])
  }

  /** Print the `animate*AsState` contract ids (cross-half verification against the runtime registrar). */
  private fun printContractIds() {
    println("[ANIM] animColorId = $ANIM_COLOR_ID")
    println("[ANIM] animFloatId = $ANIM_FLOAT_ID")
    println("[ANIM] animDpId = $ANIM_DP_ID")
    println("[ANIM] stateValueGetterId = $STATE_VALUE_GETTER_ID")
  }

  // ─── In-process K2 (FIR) JVM compiler: the same self-contained harness as OpStreamProducerRegisteredCallGoldenTest.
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
    val disposable = Disposer.newDisposable("OpStreamProducerAnimateAsStateGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-producer-animate-test-module")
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
      configuration.registerIrExtensionsForTest(AnimateProducerCaptureExtension(produced))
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
private class AnimateProducerCaptureExtension(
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
