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
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.util.fileOrNull
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `OP_MAKE_LAMBDA` (op 19) producer goldens for non-composable lambda literals, zero-capture and capturing,
 * plus the boundary where the op-47 data form supersedes op 19 (`OpStreamProducerPlainLambdaNGoldenTest`
 * owns the op-47 band itself). Pins the emission shape and the fingerprint contract that keeps reload sound:
 *  - an empty `onClick = {}` and a top-level call `onClick = { GlobalFn() }` (zero-capture,
 *    plain-convertible) ride the op-47 data form (`[47, nestedIdx, 0, 0]`) instead of a registered fp: the
 *    body crosses as a nested plain stream of baseline call-site ids, so an edit re-encodes as fresh data
 *    instead of a moved fp that the install rejects;
 *  - two different lambda bodies (`{}` vs `{ GlobalFn() }`) yield different fps, so an edited op-19 body
 *    reaches the runtime as an unregistered id (validate-reject, then warm restart). Same source span, same
 *    fp is the other half, checked by the recompute matching;
 *  - a capturing lambda (`onClick = { onBack() }` closing over an enclosing param) converts to
 *    `[OP_LOAD_PARAM 0] + [OP_MAKE_LAMBDA, fp, 1]`, the capture pushed first (the factory's `args[0]`), and the
 *    fp folds in the ordered capture signature. The recompute checks that the signature moves the id (else a
 *    permuted capture order could mis-bind) while a zero-capture id stays identical to the plain span
 *    formula, so already-registered baselines still resolve;
 *  - a capture the enclosing scope cannot push still bails; a suspend lambda never takes op 19 (a
 *    fire-and-forget one is op 42); a forwarded function param (`onClick = onBack`) flows opaque as a live
 *    param, not op 19;
 *  - producer/injector parity: the producer must not emit an op-19 id the injector never registers, since
 *    that id would make the install reject the whole stream while the producer reports it covered.
 *
 * Same in-process K2 harness as the other producer goldens.
 */
class OpStreamProducerMakeLambdaGoldenTest {

  private val OP_LOAD_PARAM = 8
  private val OP_INVOKE_COMPOSABLE = 4
  private val OP_INVOKE_COMPOSABLE_STACK = 9
  private val OP_MAKE_LAMBDA = 19
  private val OP_INVOKE_REGISTERED = 13
  private val OP_POP = 44
  private val OP_PUSH_PLAIN_LAMBDA_N = 47
  private val OP_PUSH_SUSPEND_LAMBDA = 42
  private val OP_INVOKE_FUNCTION_VALUE = 50

  private val BUTTON_ID =
    "com.skydoves.compose.hotswan.reload.Button(kotlin.Function0,kotlin.String)".hashCode()

  private val fixtures = mapOf(
    // Minimal compose-runtime `State` delegate stubs: the `getValue` extension on
    // `androidx.compose.runtime.State` is what the producer's delegated-local matcher
    // ([appendDelegatedLocal]/`stateValueGetterId`) resolves, so `val a by animateFloatAsState(…)` converts as a
    // supported outer statement.
    "ComposeRuntimeStubs.kt" to """
      package androidx.compose.runtime

      @Target(
        AnnotationTarget.FUNCTION, AnnotationTarget.TYPE, AnnotationTarget.PROPERTY_GETTER,
        AnnotationTarget.PROPERTY, AnnotationTarget.PROPERTY_SETTER, AnnotationTarget.TYPE_PARAMETER,
      )
      annotation class Composable

      interface State<out T> { val value: T }
      operator fun <T> State<T>.getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): T = value

      class FloatFlow
      private class FloatState(override val value: Float) : State<Float>
      // A RECEIVER-ONLY value-EXIT `@Composable` extension returning `State<Float>` — the receiver-only shape the
      // producer's delegated-local matcher supports (`val a by someFlow.collectAsFloat()`, no supplied user args),
      // structurally identical to the real `StateFlow.collectAsState()` the device delegate resolves through.
      @Composable fun FloatFlow.collectAsFloat(): State<Float> = FloatState(0.0f)
    """.trimIndent(),
    "MakeLambdaFixtures.kt" to """
      package com.skydoves.compose.hotswan.reload

      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.FloatFlow
      import androidx.compose.runtime.collectAsFloat
      import androidx.compose.runtime.getValue

      // A leaf EXIT with a NON-composable `onClick: () -> Unit` param + a String label.
      @Composable fun Button(onClick: () -> Unit, label: String) { }

      // A top-level plain fn a zero-capture lambda body may call.
      fun globalFn() { }
      // A top-level sink taking a value (used by the delegate-getter parity fixture).
      fun sink(x: Float) { }
      fun sinkS(s: String) { }
      // A content holder — the nested sub-stream scope used by the unpushable-capture fixture.
      @Composable fun Holder(content: @Composable () -> Unit) { }

      // ── Zero-capture lambdas → op-19 ──
      // Empty lambda — the epidemic shape.
      @Composable fun EmptyClickHost() { Button(onClick = {}, label = "Go") }
      // A top-level-fn call — no free variables.
      @Composable fun TopLevelCallClickHost() { Button(onClick = { globalFn() }, label = "Go") }

      // ── STAGE 2 — a CAPTURING lambda → the capture is pushed, then op-19 with captureCount = 1 ──
      // Four arguments are past op-50's arity, which keeps it off the data form (a call of up to three rides op-47).
      @Composable fun CapturingClickHost(onBack: (Int, Int, Int, Int) -> Unit) {
        Button(onClick = { onBack(1, 2, 3, 4) }, label = "Go")
      }

      // A capture of an ENCLOSING local: the nested content has a fresh slot space, so the content captures the
      // local's slot and the lambda takes it from the content's params. The live template keeps it off the data form.
      @Composable fun EnclosingLocalCaptureHost(label: String) {
        val local = label
        Holder { Button(onClick = { sinkS("${'$'}local!") }, label = "Go") }
      }

      // ── Pinned BAILs ──
      // A capture no frame binds in a slot: a `var` local is not single-assignment, so nothing holds it.
      @Composable fun VarCaptureHost(label: String) {
        var local = label
        Holder { Button(onClick = { sinkS(local) }, label = "Go") }
      }
      // A forwarded FUNCTION param (`onClick = onBack`) flows opaque as a live param — NOT op-19 (unchanged).
      @Composable fun ForwardedParamHost(onBack: () -> Unit) { Button(onClick = onBack, label = "Go") }
      // A suspend lambda is a state machine op-19 can't reconstruct; a fire-and-forget one takes op-42.
      @Composable fun SuspendLambdaHost(run: (suspend () -> Unit) -> Unit) { run(suspend { globalFn() }) }

      // ── PARITY BAIL (the live false-covered path) — the injector's `rebuiltBodyIsClosed` DROPS this
      //    (calleeIsForeignLocal on the delegate getter), so the producer must NOT emit op-19 for it either, or
      //    the emitted id references a fingerprint the injector never registered → runtime install-REJECT (the
      //    FALSE-COVERED defect this fix removes). The OUTER body converts (the `by animateFloatAsState(…)`
      //    delegated local is a supported statement), and the lambda's read of `alpha` desugars to an IrCall of
      //    the LOCAL `<get-alpha>` getter (NOT an IrGetValue) — which free-var analysis MISSES but the added
      //    self-containment CALLEE check catches. This is the exact device `by animateFloatAsState(...)` shape. ──
      @Composable fun DelegateGetterHost(flow: FloatFlow) {
        val alpha by flow.collectAsFloat()
        Button(onClick = { sink(alpha) }, label = "Go")
      }
      // A `by` delegate declared INSIDE the lambda is the lambda's own local; it captures `s` and `label`.
      @Composable fun OwnDelegateHost(s: androidx.compose.runtime.State<Float>, label: String) {
        Button(onClick = { val alpha by s; sink(alpha); sinkS(label) }, label = "Go")
      }
      // A delegate whose initializer no path pushes: an anonymous object is a local class nothing can register.
      @Composable fun AnonymousDelegateHost() {
        val alpha by object : androidx.compose.runtime.State<Float> { override val value: Float = 0f }
        Button(onClick = { sink(alpha) }, label = "Go")
      }

      // ── LINKABILITY PARITY (the second half of the producer↔injector contract) ──
      //    Textually the SAME eight host shapes as `MakeLambdaRegistrationTest.visibilityHost` in
      //    :interpreter-compiler, asserted from the OTHER side. Post-op-47: the module-wide PLAIN bodies
      //    ride the DATA form (registrar-visible op-13 ids — no hoist), `PublicCtorHost` stays the op-19
      //    KEEP witness (a non-stable ctor has no plain route), and the producer must still BAIL on every
      //    file-private one through BOTH encodings. Divergence in either direction is the defect.
      //    `PrivateObjHost` is the real-world shape (`remember { MapHandler }`, a file-private top-level
      //    object): a lone IrGetObjectValue with zero captures, which self-containment alone HAPPILY ADMITS. ──
      private object PrivObj { fun go() { } }
      internal object InternalObj
      object PublicObj
      private fun privTopLevel() { }
      fun publicTopLevel() { }
      private class PrivClass
      class PublicClass
      fun consume(value: Any?) { }

      // KEEP — module-wide (public / internal) symbols hoist cleanly; these must still emit op-19.
      @Composable fun PublicObjHost() { Button(onClick = { consume(PublicObj) }, label = "Go") }
      @Composable fun InternalObjHost() { Button(onClick = { consume(InternalObj) }, label = "Go") }
      @Composable fun PublicCallHost() { Button(onClick = { publicTopLevel() }, label = "Go") }
      @Composable fun PublicCtorHost() { Button(onClick = { consume(PublicClass()) }, label = "Go") }

      // DROP: every flavour of file-local reference: object read, member call, constructor. The top-level call
      // (PrivateCallHost) rides the data form: its file registers it.
      @Composable fun PrivateObjHost() { Button(onClick = { consume(PrivObj) }, label = "Go") }
      @Composable fun PrivateCallHost() { Button(onClick = { privTopLevel() }, label = "Go") }
      @Composable fun PrivateMemberHost() { Button(onClick = { PrivObj.go() }, label = "Go") }
      @Composable fun PrivateCtorHost() { Button(onClick = { consume(PrivClass()) }, label = "Go") }

      // -- Type-argument pair -- under op-19 a file-private classifier in the call's TYPE-ARGUMENT list
      //    bailed the hoist (the deep copy carries it verbatim into the registrar's file, where the
      //    file-local signature dangles). Under the op-47 DATA form there is NO hoist: the body emits the
      //    ERASED op-13 contract id and the registrar erases type args too, so BOTH hosts now convert.
      //    `PublicTypeArgHost` doubles as the control that generic calls are not blanket-refused.
      fun <T> tagged(v: Int): Int = v
      @Composable fun PrivateTypeArgHost() { Button(onClick = { consume(tagged<PrivClass>(1)) }, label = "Go") }
      @Composable fun PublicTypeArgHost() { Button(onClick = { consume(tagged<PublicClass>(1)) }, label = "Go") }

      // -- Residual #3b -- a capture typed by the ENCLOSING generic's type parameter. The injector rebinds a
      //    capture as `args[i] as T`, which puts a foreign type-parameter symbol into the registrar's file, so
      //    it refuses; the producer must refuse the same shape on op-19 or emit a false-covered id. The data
      //    form has no rebind: it reads `v` as its capture, so only a body it refuses (the live
      //    template) keeps the residual.
      @Composable fun <T> GenericCaptureHost(v: T) { Button(onClick = { consume(v) }, label = "Go") }
      @Composable fun <T> GenericCaptureOnBaseline(v: T) { Button(onClick = { consume("${'$'}v!") }, label = "Go") }
    """.trimIndent(),
  )

  /**
   * Empty `onClick = {}`, the most common shape, rides the op-47 data form: an empty nested plain stream,
   * arity 0, zero captures. No fp anywhere in the stream, so an edit to the body re-encodes as fresh data
   * instead of becoming a foreign registered id.
   */
  @Test
  fun emptyLambda_convertsToPlainLambdaData() {
    val (ok, messages, produced, _) = compileAndProduce(freshWorkDir("mklambdaEmpty"))
    assertTrue("compile failed: $messages", ok)

    // `Button(onClick = {}, label = "Go")`: the lambda body as data (nested const 0), the label const,
    // then the stack exit pops [lambda, "Go"].
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_PUSH_PLAIN_LAMBDA_N, 0, 0, 0, // [47, nestedIdx, arity 0, capCount 0]
          7, 1, // OP_LOAD_CONST "Go"
          OP_INVOKE_COMPOSABLE_STACK, BUTTON_ID, 2,
        ),
        listOf(Const.Nested(OpStreamModel(intArrayOf(), emptyList(), 0)), Const.S("Go")),
        valueParamCount = 0,
      ),
      produced["EmptyClickHost"],
    )
  }

  /**
   * A top-level-fn-call lambda `{ globalFn() }` (zero-capture, plain-convertible) becomes the op-47 data form
   * whose nested body is the fire-and-forget shape `[13 globalFnId 0, 44]`: an id the baseline registers from
   * its own call sites, so no span fp is emitted at all.
   */
  @Test
  fun topLevelCallLambda_convertsAsDataWithTheRegisteredCallInside() {
    val (ok, messages, produced, fps) = compileAndProduce(freshWorkDir("mklambdaCall"))
    assertTrue("compile failed: $messages", ok)

    val globalFnId = "com.skydoves.compose.hotswan.reload.globalFn()".hashCode()
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_PUSH_PLAIN_LAMBDA_N, 0, 0, 0,
          7, 1,
          OP_INVOKE_COMPOSABLE_STACK, BUTTON_ID, 2,
        ),
        listOf(
          Const.Nested(
            OpStreamModel(intArrayOf(OP_INVOKE_REGISTERED, globalFnId, 0, OP_POP), emptyList(), 0),
          ),
          Const.S("Go"),
        ),
        valueParamCount = 0,
      ),
      produced["TopLevelCallClickHost"],
    )
    // The changed-lambda property, pinned on the op-19 residual band (the formula matters for every body op 47
    // refuses): a different body gives a different fp, so an edited op-19 lambda reaches the device as an
    // unregistered id (validate-reject, then warm restart). Recomputed fps, independent of emission.
    val callFp = fps["TopLevelCallClickHost"] ?: error("no fp for TopLevelCallClickHost")
    val emptyFp = fps["EmptyClickHost"] ?: error("no fp for EmptyClickHost")
    assertTrue(
      "a byte-different lambda body must yield a different fingerprint (the changed-lambda bail)",
      callFp != emptyFp,
    )
  }

  /**
   * A lambda capturing an enclosing param converts to `[OP_LOAD_PARAM 0] + [OP_MAKE_LAMBDA, fp, 1]`: the
   * capture is pushed before the op (first-pushed is the factory's `args[0]`), and the fp is recomputed here
   * over the same IR including the ordered capture signature. This is the common `onClick = { … }` shape.
   */
  @Test
  fun capturingLambda_convertsWithCapturePushedAndAMatchingFingerprint() {
    val (ok, messages, produced, fps) = compileAndProduce(freshWorkDir("mklambdaCapture"))
    assertTrue("compile failed: $messages", ok)

    val fp = fps["CapturingClickHost"] ?: error("no fingerprint captured for CapturingClickHost")
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0, // the captured `onBack`, pushed first: the factory's args[0]
          OP_MAKE_LAMBDA, fp, 1,
          7, 0, // OP_LOAD_CONST "Go"
          OP_INVOKE_COMPOSABLE_STACK, BUTTON_ID, 2,
        ),
        listOf(Const.S("Go")),
        valueParamCount = 1,
      ),
      produced["CapturingClickHost"],
    )
  }

  /**
   * The capture-signature half of the fingerprint matters: two lambdas with the same source text but
   * different captures must not collide. `CapturingClickHost` (`{ onBack(1, 2, 3, 4) }`, captures `onBack`)
   * and `TopLevelCallClickHost` (`{ globalFn() }`, zero capture) already differ by span; this pins that the
   * capturing one's fp also differs from the zero-capture fp of the very same span, i.e. the signature
   * participates.
   */
  @Test
  fun captureSignatureParticipatesInTheFingerprint() {
    val (ok, messages, _, fps, spanOnlyFps) = compileAndProduce(freshWorkDir("mklambdaCaptureSig"))
    assertTrue("compile failed: $messages", ok)
    val fp = fps["CapturingClickHost"] ?: error("no fp for CapturingClickHost")
    // The same lambda span hashed with an empty signature (the zero-capture formula). Must differ.
    val spanOnly = spanOnlyFps["CapturingClickHost"] ?: error("no span-only fp for CapturingClickHost")
    assertTrue("the ordered capture signature must move the fingerprint", fp != spanOnly)
    // …and for a zero-capture lambda the two must coincide, so every already-registered zero-capture baseline
    // still resolves.
    assertEquals(
      "a zero-capture lambda's fingerprint must be byte-identical to the Stage-1 formula",
      spanOnlyFps["EmptyClickHost"],
      fps["EmptyClickHost"],
    )
  }

  /**
   * A lambda in nested content capturing an enclosing local. The content captures the local's slot (op-38)
   * and the lambda takes it from the content's params.
   */
  @Test
  fun captureOfAnEnclosingLocal_ridesTheContentsCapture() {
    val workDir = freshWorkDir("mklambdaEnclosing")
    val (ok, messages, produced, _) = compileAndProduce(workDir)
    assertTrue("compile failed: $messages", ok)
    // The onClick lambda's own span: this harness's first-lambda walk cannot tell the Holder content lambda from an
    // event lambda (no Compose plugin types it `ComposableFunction`), so the mirror is aimed at the literal itself.
    val src = File(workDir, "src/MakeLambdaFixtures.kt")
    val fp = MakeLambdaFingerprintMirror.fingerprintOf(
      src.absolutePath,
      src.readText(),
      "EnclosingLocalCaptureHost",
      "onClick = ",
      captureSig = "local:kotlin.String",
    )
    val holderId = "com.skydoves.compose.hotswan.reload.Holder(kotlin.Function2)".hashCode()
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0, 15, 0, // `val local = label` into slot 0
          16, 0, 38, holderId, 0, 1, // the content captures slot 0: op-38, one capture
        ),
        listOf(
          Const.Nested(
            OpStreamModel(
              intArrayOf(OP_LOAD_PARAM, 1, OP_MAKE_LAMBDA, fp, 1, 7, 0, OP_INVOKE_COMPOSABLE_STACK, BUTTON_ID, 2),
              listOf(Const.S("Go")),
              valueParamCount = 2,
            ),
          ),
        ),
        valueParamCount = 1,
      ),
      produced["EnclosingLocalCaptureHost"],
    )
  }

  /** A capture no frame binds in a slot still bails the whole body: an op-19 id with no push would be falsely covered. */
  @Test
  fun captureOfAVarLocal_bailsTheWholeBody() {
    val (ok, messages, produced, _) = compileAndProduce(freshWorkDir("mklambdaVar"))
    assertTrue("compile failed: $messages", ok)
    assertTrue("VarCaptureHost must have been seen", produced.containsKey("VarCaptureHost"))
    assertNull("a `var` local is in no slot, so the lambda's capture has no push", produced["VarCaptureHost"])
  }

  /**
   * A suspend lambda never takes op-19, which cannot rebuild its state machine. On K2, the compiler consumers run,
   * `suspend { globalFn() }` reaches the producer as a suspend lambda literal, so its fire-and-forget body converts
   * as the op-42 value (`OpStreamProducerSuspendLambdaGoldenTest` pins that grammar). The K1 harness this was
   * first written against never presented it that way, so it bailed instead.
   */
  @Test
  fun suspendLambda_takesOp42NeverOp19() {
    val (ok, messages, produced, _) = compileAndProduce(freshWorkDir("mklambdaSuspend"))
    assertTrue("compile failed: $messages", ok)
    val globalFnId = "com.skydoves.compose.hotswan.reload.globalFn()".hashCode()
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_PUSH_SUSPEND_LAMBDA, 0, 0, 0, OP_INVOKE_FUNCTION_VALUE, 1, OP_POP),
        listOf(Const.Nested(OpStreamModel(intArrayOf(OP_INVOKE_REGISTERED, globalFnId, 0, OP_POP), emptyList(), 0))),
        valueParamCount = 1,
      ),
      produced["SuspendLambdaHost"],
    )
  }

  /**
   * A delegate whose initializer does not convert bails the whole body. (A lambda reading a State delegate
   * converts, since the injector rebinds the delegate's accessor; see `DelegatedAccessorRebindTest`.) The
   * fixture uses an anonymous object, which no path can push; a call such as `flow.collectAsFloat()` goes
   * through the value ladder as an arg-carrying op-14 (next test).
   */
  @Test
  fun unconvertibleDelegateInitializer_bailsTheWholeBody() {
    val (ok, messages, produced, _) = compileAndProduce(freshWorkDir("mklambdaDelegate"))
    assertTrue("compile failed: $messages", ok)
    // Sanity: the self-contained hosts in the same compile did emit, so the producer ran and the null below is the bail.
    assertNotNull("EmptyClickHost must still emit (proves the compile+producer ran)", produced["EmptyClickHost"])
    assertNull(
      "a body whose `by` delegate initializer does not convert must BAIL whole",
      produced["AnonymousDelegateHost"],
    )
  }

  /**
   * A receiver-carrying `@Composable` delegate initializer converts through the value ladder: the receiver
   * param, the arg-carrying op-14 under its declared contract, the State bound to a slot, and the lambda's
   * read of `alpha` as op-47 data over that slot as its one capture.
   */
  @Test
  fun receiverCarryingDelegateInitializer_convertsThroughTheValueLadder() {
    val (ok, messages, produced, _) = compileAndProduce(freshWorkDir("mklambdaDelegateLadder"))
    assertTrue("compile failed: $messages", ok)
    val collect = "androidx.compose.runtime.collectAsFloat(androidx.compose.runtime.FloatFlow)".hashCode()
    val stateValue = "androidx.compose.runtime.State.value".hashCode()
    val sink = "com.skydoves.compose.hotswan.reload.sink(kotlin.Float)".hashCode()
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0, 14, collect, 1, 15, 0,
          16, 0, OP_PUSH_PLAIN_LAMBDA_N, 0, 0, 1, 7, 1, OP_INVOKE_COMPOSABLE_STACK, BUTTON_ID, 2,
        ),
        listOf(
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_PARAM, 0, 11, stateValue, OP_INVOKE_REGISTERED, sink, 1, OP_POP), emptyList(), 1)),
          Const.S("Go"),
        ),
        valueParamCount = 1,
      ),
      produced["DelegateGetterHost"],
    )
  }

  /**
   * A `by` delegate declared inside the lambda is the lambda's own local, not a capture. Counting it as one
   * leaves a capture with no push (no frame outside the body holds a value declared inside the lambda), and
   * the adapter's copy of the same count would put a key on a memo site outside the lambda, which breaks the
   * iOS link (`MemoReinitArmSaltTest`). The lambda captures `s` and `label`, pushed in first-use order, under
   * the fingerprint the independent mirror derives.
   */
  @Test
  fun delegateDeclaredInsideTheLambda_isNotACapture() {
    val (ok, messages, produced, fps) = compileAndProduce(freshWorkDir("mklambdaOwnDelegate"))
    assertTrue("compile failed: $messages", ok)
    val fp = fps["OwnDelegateHost"] ?: error("no fp for OwnDelegateHost")
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_LOAD_PARAM, 1, OP_MAKE_LAMBDA, fp, 2, 7, 0, OP_INVOKE_COMPOSABLE_STACK, BUTTON_ID, 2),
        listOf(Const.S("Go")),
        valueParamCount = 2,
      ),
      produced["OwnDelegateHost"],
    )
  }

  /** A forwarded function param flows opaque as a live param, not op 19. */
  @Test
  fun forwardedFunctionParam_flowsAsLiveParamNotMakeLambda() {
    val (ok, messages, produced, _) = compileAndProduce(freshWorkDir("mklambdaForward"))
    assertTrue("compile failed: $messages", ok)
    // `Button(onClick = onBack, label = "Go")`: onBack is the enclosing param 0, so OP_LOAD_PARAM 0; no op 19.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM,
          0,
          7,
          0,
          OP_INVOKE_COMPOSABLE_STACK,
          BUTTON_ID,
          2,
        ),
        listOf(Const.S("Go")),
        valueParamCount = 1,
      ),
      produced["ForwardedParamHost"],
    )
  }

  /**
   * Linkability parity: the producer side of the [rebuiltBodyIsLinkable] contract.
   *
   * A lambda that reads a file-`private` declaration is self-contained (zero captures, no enclosing-local
   * callee), but the injector hoists the body into the exit registrar's file, where a file-local
   * `IdSignature` no longer resolves, so it drops the registration. A producer that still emitted the op-19
   * id would emit an id nobody registers: the runtime's `isLambdaRegistered` says false and the whole
   * composable's stream is rejected at install. So the producer must bail on exactly the shapes the
   * injector drops, and keep exactly the ones it registers.
   *
   * The hosts are textually the same as `MakeLambdaRegistrationTest.visibilityHost`
   * (`:interpreter-compiler`), asserted from the opposite side; that pairing is the parity pin. The two
   * gates are independent: `PrivateObjHost`'s body is a lone `IrGetObjectValue`, which `lambdaCaptures`
   * accepts (zero captures), so only `lambdaBodyIsLinkable` can reject it.
   */
  @Test
  fun fileLocalReferencingLambdas_bail_whileModuleWideOnesStillEmit() {
    val workDir = freshWorkDir("mklambdaVisibility")
    val (ok, messages, produced, _) = compileAndProduce(workDir)
    assertTrue("compile failed: $messages", ok)

    // Keep, data form: a module-wide reference is visible from the registrar, so the plain grammar carries the
    // body and the op-47 supersession applies: the nested stream names only auto-registered op-13 ids (object
    // instance / top-level call / consume), no fp. Guards against an over-broad plain gate silently deleting
    // these bodies' coverage.
    val pkg = "com.skydoves.compose.hotswan.reload"
    val consumeId = "$pkg.consume(kotlin.Any)".hashCode()
    val dataHosts = mapOf(
      "PublicObjHost" to intArrayOf(
        OP_INVOKE_REGISTERED, "$pkg.PublicObj()".hashCode(), 0,
        OP_INVOKE_REGISTERED, consumeId, 1, OP_POP,
      ),
      "InternalObjHost" to intArrayOf(
        OP_INVOKE_REGISTERED, "$pkg.InternalObj()".hashCode(), 0,
        OP_INVOKE_REGISTERED, consumeId, 1, OP_POP,
      ),
      "PublicCallHost" to intArrayOf(OP_INVOKE_REGISTERED, "$pkg.publicTopLevel()".hashCode(), 0, OP_POP),
    )
    for ((host, nested) in dataHosts) {
      assertEquals(
        "$host must ride the op-47 data form with the registered call(s) inside",
        OpStreamModel(
          intArrayOf(
            OP_PUSH_PLAIN_LAMBDA_N, 0, 0, 0,
            7, 1, // OP_LOAD_CONST "Go"
            OP_INVOKE_COMPOSABLE_STACK, BUTTON_ID, 2,
          ),
          listOf(Const.Nested(OpStreamModel(nested, emptyList(), 0)), Const.S("Go")),
          valueParamCount = 0,
        ),
        produced[host],
      )
    }

    // Keep, data form: a constructor of an unmarked class is in the registrable vocabulary, so the plain grammar
    // carries `consume(PublicClass())`. The injector still registers the op-19 hoist
    // (`MakeLambdaRegistrationTest` keeps it), unused here.
    assertEquals(
      "PublicCtorHost must ride the op-47 data form, the constructor a registered call",
      OpStreamModel(
        intArrayOf(OP_PUSH_PLAIN_LAMBDA_N, 0, 0, 0, 7, 1, OP_INVOKE_COMPOSABLE_STACK, BUTTON_ID, 2),
        listOf(
          Const.Nested(
            OpStreamModel(
              intArrayOf(
                OP_INVOKE_REGISTERED,
                "$pkg.PublicClass.<init>()".hashCode(),
                0,
                OP_INVOKE_REGISTERED,
                consumeId,
                1,
                OP_POP,
              ),
              emptyList(),
              0,
            ),
          ),
          Const.S("Go"),
        ),
        valueParamCount = 0,
      ),
      produced["PublicCtorHost"],
    )

    // Keep, data form: a file-private top-level function is registered from its own file, so the data form
    // calls it under its contract plus the file's salt; op 19 never hoists it.
    val salt = java.security.MessageDigest.getInstance("SHA-256")
      .digest(File(workDir, "src/MakeLambdaFixtures.kt").absolutePath.toByteArray(Charsets.UTF_8))
      .take(8).joinToString("") { "%02x".format(it) }
    assertEquals(
      "PrivateCallHost must ride the op-47 data form, calling the file-private function through its file's registration",
      OpStreamModel(
        intArrayOf(OP_PUSH_PLAIN_LAMBDA_N, 0, 0, 0, 7, 1, OP_INVOKE_COMPOSABLE_STACK, BUTTON_ID, 2),
        listOf(
          Const.Nested(
            OpStreamModel(
              intArrayOf(OP_INVOKE_REGISTERED, "$pkg.privTopLevel()@$salt".hashCode(), 0, OP_POP),
              emptyList(),
              0,
            ),
          ),
          Const.S("Go"),
        ),
        valueParamCount = 0,
      ),
      produced["PrivateCallHost"],
    )

    // Keep, op 19: the plain grammar refuses these file-local references (a private object, its member, a
    // private class's constructor), and op 19 takes them: the injector hoists a lambda that references its own
    // file's privates into that file's registration function, where the reference links.
    val fixtureFile = File(workDir, "src/MakeLambdaFixtures.kt")
    for (host in listOf("PrivateObjHost", "PrivateMemberHost", "PrivateCtorHost")) {
      val fp = MakeLambdaFingerprintMirror.fingerprintOf(fixtureFile.absolutePath, fixtureFile.readText(), host, "Button(onClick = ")
      assertEquals(
        "$host must ride op-19, hoisted into its own file",
        OpStreamModel(intArrayOf(OP_MAKE_LAMBDA, fp, 0, 7, 0, OP_INVOKE_COMPOSABLE_STACK, BUTTON_ID, 2), listOf(Const.S("Go")), 0),
        produced[host],
      )
    }
    // Drop: a capture typed by the enclosing generic's type parameter in a body the data form refuses; no file
    // can name that `T`.
    assertNull("GenericCaptureOnBaseline must BAIL", produced["GenericCaptureOnBaseline"])
    // The same `T`-typed capture as data: the body pushes `v` and the lambda reads it as its capture 0, with
    // nothing hoisted and nothing typed by `T` in the registrar's file (`consume` takes `Any?`).
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_PUSH_PLAIN_LAMBDA_N, 0, 0, 1, 7, 1, OP_INVOKE_COMPOSABLE_STACK, BUTTON_ID, 2),
        listOf(
          Const.Nested(
            OpStreamModel(intArrayOf(OP_LOAD_PARAM, 0, 13, "$pkg.consume(kotlin.Any)".hashCode(), 1, 44), emptyList(), 1),
          ),
          Const.S("Go"),
        ),
        1,
      ),
      produced["GenericCaptureHost"],
    )
    // A private classifier only in the call's type-argument list does not bail the body: the data form emits
    // the erased op-13 contract id (`tagged(kotlin.Int)`, no type args in the id), and the registrar generates
    // the invoker with erased type arguments (`ComposableThunkInjector`'s `typeArguments[t] = erasure ?: anyNType`),
    // so no private classifier reaches the registrar file. With no op-19 hoist (whose deep copy carries type args
    // verbatim) there is nothing to bail for. The control (PublicTypeArgHost) converts identically.
    for (host in listOf("PrivateTypeArgHost", "PublicTypeArgHost")) {
      val model = produced[host]
      assertNotNull("$host must convert as data — type args are erased on both halves", model)
      assertEquals(
        "$host must ride op-47 (no hoist, no fp)",
        OP_PUSH_PLAIN_LAMBDA_N,
        model!!.ops[0],
      )
      val nested = (model.consts[0] as? Const.Nested)?.stream ?: error("$host: first const must be the body")
      assertTrue(
        "$host's nested body must carry the ERASED `tagged` contract id; nested ops = ${nested.ops.toList()}",
        nested.ops.toList().contains("$pkg.tagged(kotlin.Int)".hashCode()),
      )
    }
  }

  // ── Harness ─────────────────────────────────────────────────────────────────────────────────────────────

  private data class Compiled(
    val ok: Boolean,
    val messages: List<String>,
    val produced: Map<String, OpStreamModel?>,
    val fingerprints: Map<String, Int>,
    /** The same span hashed with an empty capture signature, for the signature-participation check. */
    val spanOnlyFingerprints: Map<String, Int>,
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
    val fingerprints = LinkedHashMap<String, Int>()
    val spanOnlyFingerprints = LinkedHashMap<String, Int>()
    val disposable = Disposer.newDisposable("OpStreamProducerMakeLambdaGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-producer-mklambda-test-module")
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
        MakeLambdaCaptureExtension(produced, fingerprints, spanOnlyFingerprints, srcDir),
      )
      val ok = compileForTest(configuration, disposable)
      return Compiled(
        ok,
        messages.toList(),
        produced.toMap(),
        fingerprints.toMap(),
        spanOnlyFingerprints.toMap(),
      )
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
 * Runs the producer over every top-level fn (recording name to model), and independently recomputes each
 * host's expected op-19 fingerprint by walking its body for the first non-composable zero-capture lambda
 * literal and applying the same `hotswanLambdaFingerprint` formula. The producer must emit exactly this fp.
 * The formula string must stay byte-identical to `OpStreamProducer.hotswanLambdaFingerprint` and
 * `ComposableThunkInjector.hotswanLambdaFingerprint`.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private class MakeLambdaCaptureExtension(
  private val sink: MutableMap<String, OpStreamModel?>,
  private val fpSink: MutableMap<String, Int>,
  private val spanOnlyFpSink: MutableMap<String, Int>,
  private val srcDir: File,
) : IrGenerationExtension {
  override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
    val srcCache = HashMap<String, String?>()
    for (file in moduleFragment.files) {
      for (decl in file.declarations) {
        if (decl !is IrSimpleFunction) continue
        sink[decl.name.asString()] = OpStreamProducer.bodyToOpStream(decl)
        firstLambdaFp(decl, srcCache, spanOnly = false)?.let { fpSink[decl.name.asString()] = it }
        firstLambdaFp(decl, srcCache, spanOnly = true)?.let { spanOnlyFpSink[decl.name.asString()] = it }
      }
    }
  }

  /**
   * Walks [fn]'s body for the first non-composable, non-suspend lambda literal and returns its fp,
   * independently re-deriving both halves of the formula: the source span and the ordered capture signature.
   * The producer must emit exactly this int; that agreement is what makes the injector's registration resolvable.
   */
  private fun firstLambdaFp(
    fn: IrSimpleFunction,
    srcCache: MutableMap<String, String?>,
    spanOnly: Boolean,
  ): Int? {
    var result: Int? = null
    val body = fn.body ?: return null
    body.acceptChildrenVoid(object : org.jetbrains.kotlin.ir.visitors.IrVisitorVoid() {
      override fun visitElement(element: org.jetbrains.kotlin.ir.IrElement) {
        if (result == null) element.acceptChildrenVoid(this)
      }

      override fun visitFunctionExpression(
        expression: org.jetbrains.kotlin.ir.expressions.IrFunctionExpression,
      ) {
        if (result == null && eligible(expression)) {
          span(expression, srcCache)?.let {
            val sig = if (spanOnly) "" else captureSig(expression.function)
            result = "HotSwanLambda|$it|$sig".hashCode()
          }
        }
        if (result == null) expression.acceptChildrenVoid(this)
      }
    })
    return result
  }

  /**
   * The ordered `name:typeFqn` capture signature, re-derived from scratch (first-read order, deduped): the
   * independent mirror of the producer's and the injector's `lambdaCaptureSig`.
   */
  private fun captureSig(lambdaFn: IrSimpleFunction): String {
    val body = lambdaFn.body ?: return ""
    val own = HashSet<org.jetbrains.kotlin.ir.symbols.IrValueSymbol>()
    lambdaFn.parameters.forEach { own.add(it.symbol) }
    body.acceptChildrenVoid(object : org.jetbrains.kotlin.ir.visitors.IrVisitorVoid() {
      override fun visitElement(element: org.jetbrains.kotlin.ir.IrElement) = element.acceptChildrenVoid(this)
      override fun visitVariable(declaration: org.jetbrains.kotlin.ir.declarations.IrVariable) {
        own.add(declaration.symbol)
        declaration.acceptChildrenVoid(this)
      }
      override fun visitSimpleFunction(declaration: IrSimpleFunction) {
        declaration.parameters.forEach { own.add(it.symbol) }
        declaration.acceptChildrenVoid(this)
      }
    })
    val free = LinkedHashMap<org.jetbrains.kotlin.ir.symbols.IrValueSymbol, String>()
    body.acceptChildrenVoid(object : org.jetbrains.kotlin.ir.visitors.IrVisitorVoid() {
      override fun visitElement(element: org.jetbrains.kotlin.ir.IrElement) = element.acceptChildrenVoid(this)
      override fun visitGetValue(expression: org.jetbrains.kotlin.ir.expressions.IrGetValue) {
        if (expression.symbol !in own) {
          val d = expression.symbol.owner
          free.putIfAbsent(expression.symbol, "${d.name.asString()}:${d.type.classFqName?.asString() ?: "?"}")
        }
      }
    })
    return free.values.joinToString(",")
  }

  private fun eligible(expr: org.jetbrains.kotlin.ir.expressions.IrFunctionExpression): Boolean {
    val f = expr.function
    if (f.isSuspend) return false
    val fq = expr.type.classFqName?.asString() ?: return false
    if (fq.startsWith("androidx.compose.runtime.internal.ComposableFunction")) return false
    return true
  }

  /**
   * The span key `"<filePath>|<uniqueSpanText>"`, re-derived independently of production via
   * [MakeLambdaFingerprintMirror], this module's single mirror of the shared formula. Null when no unique
   * window exists, which is exactly when production bails (no id exists to compare against).
   */
  private fun span(
    expr: org.jetbrains.kotlin.ir.expressions.IrFunctionExpression,
    srcCache: MutableMap<String, String?>,
  ): String? {
    val filePath = runCatching {
      expr.function.fileOrNull?.fileEntry?.name
    }.getOrNull() ?: return null
    val start = expr.startOffset
    val end = expr.endOffset
    if (start < 0 || end <= start) return null
    val text = srcCache.getOrPut(filePath) { runCatching { File(filePath).readText() }.getOrNull() } ?: return null
    if (end > text.length) return null
    val unique = MakeLambdaFingerprintMirror.uniqueSpanText(text, start, end) ?: return null
    return MakeLambdaFingerprintMirror.spanKey(filePath, unique)
  }
}
