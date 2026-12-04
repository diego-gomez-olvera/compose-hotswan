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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The content-lambda `invoke` contract, against the real Compose function-type kind.
 *
 * In `@Composable fun Wrapper(content: @Composable () -> Unit) { content() }`, K2 resolves `content()` to
 * `androidx.compose.runtime.internal.ComposableFunction0.invoke`, whose `invoke` is `@Composable`-annotated,
 * so the producer's `isComposable()` exit test says yes. An exit against
 * `"androidx.compose.runtime.internal.ComposableFunction0.invoke()".hashCode()` could never be registered
 * (the registrar admits only callees whose parameters are all `Regular`; an `invoke` has a dispatch
 * receiver), so the stream would install-reject on the device while the host reports success. The producer
 * instead emits the id-free `OP_INVOKE_PARAM_CONTENT` (op-33) over the live lambda parameter.
 *
 * The real plugin is required. `ComposableFunction{N}` is synthesized by Compose's
 * `ComposableFunctionTypeKindExtension`, a FIR extension that stamps the generated `invoke` with
 * `@Composable` via the kind's `annotationOnInvokeClassId`; the class is not in the Compose runtime jar.
 * Against this module's hand-written `composestubs` the callee is a plain `fun interface
 * ComposableFunction0.invoke` with no annotation, so the producer's earlier `isComposable()` gate fires and
 * a stub fixture would pass for the wrong reason. [RealComposePreK2Compiler] compiles with the real plugin.
 *
 * [the ComposableFunctionN KIND is what the content recognizer matches] independently pins the CFN branch of
 * `composableFunctionArity()`.
 */
class RealComposeContentInvokeBailTest {

  @get:Rule val tmp = TemporaryFolder()

  // Opcodes / id formula, mirrored from the runtime as `OpStreamManifestEmissionTest` does.
  private val opInvokeComposable = 4
  private val opInvokeComposableContent = 6
  private val opInvokeParamContent = 33

  private val labelId = "demo.Label(kotlin.String)".hashCode()

  /** `Wrapper`'s exit id and its own manifest funKey: `ComposableFunction0` normalizes to `kotlin.Function2`. */
  private val wrapperId = "demo.Wrapper(kotlin.Function2)".hashCode()
  private val wrapperKey = wrapperId

  private val themedKey = "demo.Themed(kotlin.Function2)".hashCode()
  private val wrapperHostKey = "demo.WrapperHost()".hashCode()
  private val labelHostKey = "demo.LabelHost()".hashCode()

  /** The id an unguarded producer would emit for `content()`, unregisterable by construction. */
  private val syntheticInvokeExitId =
    "androidx.compose.runtime.internal.ComposableFunction0.invoke()".hashCode()

  /**
   * `Wrapper` is the subject: its whole body is `content()`. `WrapperHost` is the caller-side control, the
   * same parameter seen from the call site, which must still convert to op-6 plus a nested stream.
   * `LabelHost` is a plain-exit control proving the producer ran at all.
   *
   * The content parameter is written in ordinary source syntax: the real frontend produces
   * `androidx.compose.runtime.internal.ComposableFunction0` from `@Composable () -> Unit`, as in user code,
   * where stub fixtures in this module have to hand-declare it.
   */
  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable

    @Composable fun Label(text: String) { }

    @Composable fun Wrapper(content: @Composable () -> Unit) { content() }

    @Composable fun LabelHost() { Label("plain") }

    @Composable fun WrapperHost() { Wrapper { Label("Nested") } }

    // The WRAPPER/THEME shape — a `content()` nested INSIDE a content lambda. Covered only because the
    // arity-0 sub-stream now inherits the enclosing frame's params (which the runtime always threaded).
    @Composable fun Themed(content: @Composable () -> Unit) { Wrapper { content() } }

    // An aliased content lambda. `c` is a stored LOCAL, not `params[i]`, so op-33 (a PARAM index) cannot carry it;
    // op-52 invokes the local's own value instead, never a param index.
    @Composable fun AliasedWrapper(content: @Composable () -> Unit) { val c = content; c() }
  """

  private fun compile(): RealComposePreK2Compiler.Result {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("content-invoke-bail"),
      moduleName = "pre-content-bail",
      sources = mapOf("Screen.kt" to fixture),
      // Manifest pass only, the configuration `OpStreamManifestEmissionTest` drives. The call-site key-wrap
      // pass is off so the produced streams are the bare producer output.
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return r
  }

  @Test fun `the harness really compiles against the synthetic Compose function types`() {
    // Guard: if this module's `composestubs` ever shadowed the real runtime, `@Composable () -> Unit` would
    // stay a bare `Function0`, and every assertion below would silently become a stub test that proves
    // nothing. Compose lowering rewrites the content param to `Function2<Composer, Int, Unit>` and appends
    // `$composer`/`$changed`, so the descriptor is a decisive fingerprint of which world we are in.
    val r = compile()
    val descriptor = methodDescriptor(
      requireNotNull(r.bytesOf("demo/ScreenKt")) { "demo/ScreenKt not emitted" },
      "Wrapper",
    )
    assertEquals(
      "the content param must be the Compose-lowered `Function2` and the function must carry " +
        "\$composer/\$changed — a plain `(Lkotlin/jvm/functions/Function0;)V` means the stubs won",
      "(Lkotlin/jvm/functions/Function2;Landroidx/compose/runtime/Composer;I)V",
      descriptor,
    )
  }

  @Test fun `a content-lambda invoke never becomes an EXIT the device could not install`() {
    val r = compile()
    val manifest = r.opStreamManifest
    assertTrue("the op-stream manifest must be written to $manifest", manifest.isFile)
    val text = manifest.readText()

    // The producer ran and converted what it should; otherwise "absent" would be trivially true.
    assertTrue(
      "the plain-EXIT control must be in the manifest — otherwise the producer never ran\n$text",
      text.contains("\"funKey\": $labelHostKey"),
    )

    // The pin: the unregisterable id must appear nowhere. `OP_INVOKE_PARAM_CONTENT` carries no id at all,
    // so covering this shape does not weaken it.
    assertFalse(
      "no op-stream may reference $syntheticInvokeExitId " +
        "(`androidx.compose.runtime.internal.ComposableFunction0.invoke()`). No registrar can ever bind it " +
        "— the injector's eligibility gates require Regular-only parameters and an `invoke` has a dispatch " +
        "receiver — so the stream install-rejects on device while the host reports success.\n$text",
      text.contains(", $syntheticInvokeExitId,") || text.contains("[$syntheticInvokeExitId,"),
    )
  }

  /**
   * `Wrapper`'s whole body is `content()`, the shape at the top of every theme / wrapper / slot composable.
   * It converts to the id-free param-content op, so the body is covered.
   *
   * Red with only `appendParamContentInvoke` reverted.
   */
  @Test fun `invoking a Composable lambda PARAMETER converts to the id-free param-content op`() {
    val text = compile().opStreamManifest.readText()
    assertTrue(
      "`Wrapper(content) { content() }` must convert to [$opInvokeParamContent, 0] — the live " +
        "`params[0]` lambda invoked directly, with NO callee id to register\n$text",
      text.contains("\"funKey\": $wrapperKey") &&
        text.contains("\"ops\": [$opInvokeParamContent, 0]"),
    )
    assertTrue(
      "…and `Wrapper` must therefore be reported COVERED\n$text",
      Regex("\"key\": \"demo\\.Wrapper\\(kotlin\\.Function2\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
  }

  /**
   * The wrapper half: `Theme { content() }`, where the `content()` sits inside an arity-0 content lambda.
   * Red with only the `nestedEnclosing` arity-0 widening reverted (back to `lambda.function
   * .sourceValueParams()`), which leaves the nested scope with an empty enclosing-param list so the inner
   * `content()` cannot resolve to a param index and the whole body bails.
   */
  @Test fun `a content invoke NESTED inside a content lambda resolves to the enclosing frame's param`() {
    val text = compile().opStreamManifest.readText()
    assertTrue(
      "`Themed(content) { Wrapper { content() } }` must be op-6 into `Wrapper` with a NESTED " +
        "[$opInvokeParamContent, 0] — the runtime threads the SAME params array into arity-0 content, so " +
        "index 0 is the enclosing frame's `content`\n$text",
      text.contains("\"funKey\": $themedKey") &&
        text.contains("\"ops\": [$opInvokeComposableContent, $wrapperId, 0]") &&
        text.contains("\"ops\": [$opInvokeParamContent, 0]"),
    )
    assertTrue(
      "…and `Themed` must be COVERED\n$text",
      Regex("\"key\": \"demo\\.Themed\\(kotlin\\.Function2\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
  }

  /**
   * The control that keeps the param-content op from over-admitting. `val c = content; c()` binds the
   * lambda to a local slot, and op-33's operand is a param index: emitting index 0 there would invoke
   * whatever the composable's first parameter happens to be. The stream must invoke the local's own value
   * through op-52, never an op-33.
   *
   * Without this, a regression that dropped `appendParamContentInvoke`'s `enclosingParams` lookup in favour
   * of "any IrGetValue" would still pass every assertion above.
   */
  @Test fun `an ALIASED content lambda invokes the local's own value, never a param index`() {
    val text = compile().opStreamManifest.readText()
    assertTrue(
      "`val c = content; c()` must invoke the LOCAL through op-52\n$text",
      text.contains("\"ops\": [8, 0, 15, 0, 16, 0, 52, 0]"),
    )
  }

  @Test fun `the ComposableFunctionN KIND is what the content recognizer matches`() {
    // `composableFunctionArity()` has two branches: the K2 kind (`…internal.ComposableFunction{N}`) and a
    // legacy `kotlin.Function{N}` carrying a `@Composable` type annotation. Under the real plugin only the
    // first can fire, whereas stub fixtures exercise whichever branch their hand-written declarations hit.
    // Reverting the kind branch turns `WrapperHost` from an op-6 content exit into a bail.
    val r = compile()
    val text = r.opStreamManifest.readText()

    assertTrue(
      "the CALLER side must convert — `@Composable () -> Unit` in ordinary source syntax must be " +
        "recognized as content through the ComposableFunction0 KIND\n$text",
      text.contains("\"funKey\": $wrapperHostKey"),
    )
    assertTrue(
      "WrapperHost must emit OP_INVOKE_COMPOSABLE_CONTENT for `Wrapper` plus a NESTED stream for the " +
        "content lambda\n$text",
      text.contains("\"ops\": [$opInvokeComposableContent, $wrapperId, 0]") &&
        text.contains("\"type\": \"NESTED\"") &&
        text.contains("\"ops\": [$opInvokeComposable, $labelId, 1, 0]"),
    )
  }

  // ── helpers ──────────────────────────────────────────────────────────────────────────────────────

  private fun methodDescriptor(classBytes: ByteArray, name: String): String {
    var found: String? = null
    org.jetbrains.org.objectweb.asm.ClassReader(classBytes).accept(
      object : org.jetbrains.org.objectweb.asm.ClassVisitor(
        org.jetbrains.org.objectweb.asm.Opcodes.ASM9,
      ) {
        override fun visitMethod(
          access: Int,
          methodName: String,
          descriptor: String,
          signature: String?,
          exceptions: Array<out String>?,
        ): org.jetbrains.org.objectweb.asm.MethodVisitor? {
          if (methodName == name) found = descriptor
          return null
        }
      },
      org.jetbrains.org.objectweb.asm.ClassReader.SKIP_CODE,
    )
    return requireNotNull(found) { "no method named $name" }
  }
}
