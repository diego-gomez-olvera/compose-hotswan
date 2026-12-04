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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * OP_MAKE_LAMBDA registrar synthesis and fingerprint parity: the injector half of the baseline-lambda band.
 * Under blanket mode, the module's registrar fill must register, from composable bodies only, every eligible
 * non-composable zero-capture lambda literal under `HotSwanLambdaRegistry.register(<fp>, ...)`, where `<fp>` is
 * the exact `hotswanLambdaFingerprint(<lambda source span>, "")` the producer emits for the same lambda (the
 * runtime install accepts the op-19 stream only if these agree). Verified by recomputing the fp from the emitted
 * `.kt` file's actual span (character offsets into that file, which both halves read) and probing the baked
 * `CONSTANT_Integer` in the registrar bytecode. Also pins the mirror rejects: a `@Composable` content lambda, a
 * `suspend` lambda, and a capturing lambda are not registered as zero-capture baseline lambdas.
 */
class MakeLambdaRegistrationTest {

  @get:Rule val tmp = TemporaryFolder()

  private val runtimeSources = mapOf(
    "Runtime.kt" to """
      package com.skydoves.compose.hotswan.reload
      annotation class ComposableThunk
      annotation class HotSwanExitRegistrarFn
      object HotSwanDefaultOmitted
    """,
    "Composer.kt" to """
      package androidx.compose.runtime
      interface Composer
      @Target(
        AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.PROPERTY_SETTER,
        AnnotationTarget.TYPE, AnnotationTarget.TYPE_PARAMETER, AnnotationTarget.PROPERTY,
      )
      annotation class Composable
      annotation class Stable
      annotation class Immutable
    """,
    "Registry.kt" to """
      package com.skydoves.compose.hotswan.reload
      import androidx.compose.runtime.Composer
      object HotSwanExitRegistry {
        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Unit) {}
        fun registerContent(id: Int, invoker: (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit) {}
      }
      object HotSwanFunctionRegistry { fun register(id: Int, fn: (Array<Any?>) -> Any?) {} }
      object HotSwanLambdaRegistry { fun register(id: Int, factory: (Array<Any?>) -> Any?) {} }
    """,
  )

  // Each host body has exactly one lambda so its span is unambiguous. The empty + top-level-call lambdas are
  // zero-capture (registered); the capturing/suspend/composable ones are rejects.
  private val appFileName = "Screen.kt"
  private val cmp = "`" + "\$composer" + "`"
  private val appSource = """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    fun globalFn() { }
    fun globalFn2(n: Int) { }
    @Composable fun Button(onClick: () -> Unit, $cmp: Composer) { }
    fun runSuspend(block: suspend () -> Unit) { }
    @Composable fun EmptyHost($cmp: Composer) { Button({}, $cmp) }
    @Composable fun CallHost($cmp: Composer) { Button({ globalFn() }, $cmp) }
    @Composable fun CapturingHost(x: Int, $cmp: Composer) { Button({ globalFn2(x) }, $cmp) }
    @Composable fun SuspendHost($cmp: Composer) { runSuspend(suspend { globalFn() }) }
  """

  @Test fun `blanket registers zero-capture non-composable lambdas under the producer fingerprint`() {
    val workDir = tmp.newFolder("mklambda-reg")
    val app = K2PluginCompiler.compile(
      workDir = workDir,
      moduleName = "app-ui",
      sources = runtimeSources + (appFileName to appSource),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("app compile must succeed: ${app.messages}", app.exitOk)

    val srcFile = File(File(workDir, "src"), appFileName)
    val srcText = srcFile.readText()
    val text = allEmittedText(app)

    // Recompute each zero-capture lambda's fp from its actual span in the emitted source (the same span both
    // halves read). The lambda IR offsets are the `{ ... }` braces for a lambda literal; locate them by the
    // unique `Button({` prefix, then match the closing brace.
    val emptyFp = lambdaFp(srcFile.absolutePath, srcText, "EmptyHost", afterMarker = "Button(")
    val callFp = lambdaFp(srcFile.absolutePath, srcText, "CallHost", afterMarker = "Button(")

    assertTrue(
      "the empty zero-capture lambda must be registered under its producer fingerprint",
      containsIntConstant(text, emptyFp),
    )
    assertTrue(
      "the top-level-call zero-capture lambda must be registered under its producer fingerprint",
      containsIntConstant(text, callFp),
    )
    // Distinct bodies give distinct fps (the changed-lambda bail foundation, injector side).
    assertTrue("distinct lambda bodies must have distinct fingerprints", emptyFp != callFp)

    // A capturing lambda (closes over the enclosing `x` param) is registered, but under a fingerprint that
    // folds in its ordered capture signature. Both halves must agree on both ingredients, so this pins the span
    // and the sig: the id computed with an empty sig must be absent, and the id computed with `x:kotlin.Int`
    // present. (The @Composable-content-lambda reject is covered by the runtime e2e and the coverage gate: in
    // this minimal stub compile, with no Compose FIR plugin, a `@Composable ()->Unit` lambda literal is a bare
    // `Function0` with no distinguishing marker on the expression, so the injector's composable discriminator
    // (the K2 `ComposableFunction{N}` kind, a `$composer` type arg, or the type annotation) has no signal; a
    // real compile rewrites the lambda and the discriminator fires.)
    val capturingFp =
      lambdaFp(srcFile.absolutePath, srcText, "CapturingHost", "Button(", captureSig = "x:kotlin.Int")
    assertTrue(
      "a CAPTURING lambda must be registered under its span+captureSig fingerprint",
      containsIntConstant(text, capturingFp),
    )
    val capturingSpanOnlyFp =
      lambdaFp(srcFile.absolutePath, srcText, "CapturingHost", "Button(", captureSig = "")
    assertFalse(
      "the capture signature must PARTICIPATE — the empty-sig (zero-capture) id must not be what was registered",
      containsIntConstant(text, capturingSpanOnlyFp),
    )
  }

  // A lambda whose body calls a declaration local to the enclosing composable (here a local `fun`). After Compose
  // lowering, real code produces this shape for a property-delegate `<get-x>` read too. Deep-copying such a body
  // into the synthetic registrar file (the OP_MAKE_LAMBDA store) relocates a reference to a foreign file-local
  // declaration; on the KLIB/native path that dangles and the module klib fails to deserialize at the framework
  // link ("Not found Idx" / `MissingDeclarationStubGenerator`). The injector must not choke on it.
  private val enclosingLocalHost = """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    fun sink(block: () -> Unit) { }
    @Composable fun Btn(onClick: () -> Unit, $cmp: Composer) { }
    @Composable fun LocalCalleeHost($cmp: Composer) {
      fun localHelper() { }
      Btn({ localHelper() }, $cmp)
    }
  """

  @Test fun `a lambda calling an enclosing-scope-local declaration is DROPPED and does not break the build`() {
    // Hoist safety: this shape breaks the iOS framework link and crashes JVM codegen (`RuntimeException ...
    // LOCAL_FUNCTION_FOR_LAMBDA ... returnType:kotlin.Unit?`) once the body is deep-copied into the synthetic
    // registrar file. [rebuiltBodyIsClosed] drops the non-self-contained lambda on both backends, so the module
    // compiles cleanly and the registrar is still emitted (with the safe registrations only). The native-link
    // half is covered by the `linkDebugFrameworkIosSimulatorArm64` gate (a KN compile isn't runnable in this
    // in-process JVM harness); this pins the shared IR-synthesis fix.
    val workDir = tmp.newFolder("mklambda-enclosing-local")
    val app = K2PluginCompiler.compile(
      workDir = workDir,
      moduleName = "app-encl",
      sources = runtimeSources + ("EnclHost.kt" to enclosingLocalHost),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    // Without the closure drop this compile crashes at codegen, so a clean success is the assertion.
    assertTrue("compile with an enclosing-local-callee lambda must succeed: ${app.messages}", app.exitOk)
    val text = allEmittedText(app)
    // The registrar is still generated (the module has the `Btn` EXIT target); the drop is surgical.
    assertTrue(
      "the blanket registrar must still be generated for a module with a composable EXIT target",
      text.contains("hotSwanGeneratedExitRegistrar_"),
    )
    // And the unsafe (enclosing-local-calling) lambda is not registered: its op-19 fingerprint is absent.
    val srcFile = File(File(workDir, "src"), "EnclHost.kt")
    val unsafeFp = lambdaFp(srcFile.absolutePath, srcFile.readText(), "LocalCalleeHost", afterMarker = "Btn(")
    assertFalse(
      "a lambda that calls an enclosing-scope-local declaration must NOT be registered (it is not klib/codegen-safe once hoisted)",
      containsIntConstant(text, unsafeFp),
    )
  }

  // A lambda that declares its own local function: the function is inside the copy, so the lambda is closed. A
  // closure walk that climbs past the copy's own function to the registrar's factory would drop every such lambda
  // while the producer still emits its op-19 (for example a Canvas lambda declaring `drawEye`), leaving an id
  // nothing registered.
  private val ownLocalFunHost = """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    fun sinkInt(n: Int) { }
    @Composable fun Btn(onClick: () -> Unit, $cmp: Composer) { }
    @Composable fun OwnLocalFunHost($cmp: Composer) {
      Btn({ fun twice(n: Int) { sinkInt(n * 2) }; twice(1) }, $cmp)
    }
  """

  @Test fun `a lambda declaring its own local function is registered`() {
    val workDir = tmp.newFolder("mklambda-own-local-fun")
    val app = K2PluginCompiler.compile(
      workDir = workDir,
      moduleName = "app-own-local",
      sources = runtimeSources + ("OwnLocal.kt" to ownLocalFunHost),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)
    val srcFile = File(File(workDir, "src"), "OwnLocal.kt")
    val fp = lambdaFp(srcFile.absolutePath, srcFile.readText(), "OwnLocalFunHost", afterMarker = "Btn(")
    assertTrue("a lambda declaring its own local function must be registered", containsIntConstant(allEmittedText(app), fp))
  }

  // op-19's capture cap (16, the producer's too): sixteen register, seventeen do not.
  private val captureCapHost = """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    fun sinkInt(n: Int) { }
    @Composable fun Btn(onClick: () -> Unit, $cmp: Composer) { }
    @Composable fun Cap16Host(a: Int, b: Int, c: Int, d: Int, e: Int, f: Int, g: Int, h: Int, i: Int, j: Int, k: Int, l: Int, m: Int, n: Int, o: Int, p: Int, $cmp: Composer) { Btn({ sinkInt(a + b + c + d + e + f + g + h + i + j + k + l + m + n + o + p) }, $cmp) }
    @Composable fun Cap17Host(a: Int, b: Int, c: Int, d: Int, e: Int, f: Int, g: Int, h: Int, i: Int, j: Int, k: Int, l: Int, m: Int, n: Int, o: Int, p: Int, q: Int, $cmp: Composer) { Btn({ sinkInt(a + b + c + d + e + f + g + h + i + j + k + l + m + n + o + p + q) }, $cmp) }
  """

  @Test fun `the capture cap is sixteen`() {
    val workDir = tmp.newFolder("mklambda-cap")
    val app = K2PluginCompiler.compile(
      workDir = workDir,
      moduleName = "app-cap",
      sources = runtimeSources + ("Cap.kt" to captureCapHost),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)
    val srcFile = File(File(workDir, "src"), "Cap.kt")
    val text = allEmittedText(app)
    fun sig(n: Int) = "abcdefghijklmnopq".take(n).map { "$it:kotlin.Int" }.joinToString(",")
    val fp16 = lambdaFp(srcFile.absolutePath, srcFile.readText(), "Cap16Host", "Btn(", captureSig = sig(16))
    val fp17 = lambdaFp(srcFile.absolutePath, srcFile.readText(), "Cap17Host", "Btn(", captureSig = sig(17))
    assertTrue("sixteen captures register", containsIntConstant(text, fp16))
    assertFalse("seventeen do not", containsIntConstant(text, fp17))
  }

  // Hoist linkability fixtures; each host body has exactly one lambda. The `Public*` hosts reference only
  // module-wide (public / internal) symbols and must stay registered; the `Private*` hosts reference a
  // file-`private` declaration, which carries a file-local klib signature bound to this file. Hoisting the body
  // into the registrar's file unlinks it (KN: "uses unlinked class symbol ... |null[0]", the reference then
  // patched into a `throw IrLinkageError` inside an otherwise registered factory), so they must be dropped.
  // `PrivateObjHost` is a common real shape: `remember { IosMapHandler }`, a lone `IrGetObjectValue` with zero
  // captures that the closure gate admits.
  private val visibilityHost = """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    private object PrivObj { fun go() { } }
    internal object InternalObj { fun go() { } }
    object PublicObj { fun go() { } }
    private fun privTopLevel() { }
    fun publicTopLevel() { }
    private class PrivClass
    class PublicClass
    fun sink(value: Any?) { }
    @Composable fun Btn(onClick: () -> Unit, $cmp: Composer) { }
    @Composable fun PublicObjHost($cmp: Composer) { Btn({ sink(PublicObj) }, $cmp) }
    @Composable fun InternalObjHost($cmp: Composer) { Btn({ sink(InternalObj) }, $cmp) }
    @Composable fun PublicCallHost($cmp: Composer) { Btn({ publicTopLevel() }, $cmp) }
    @Composable fun PublicCtorHost($cmp: Composer) { Btn({ sink(PublicClass()) }, $cmp) }
    @Composable fun PrivateObjHost($cmp: Composer) { Btn({ sink(PrivObj) }, $cmp) }
    @Composable fun PrivateCallHost($cmp: Composer) { Btn({ privTopLevel() }, $cmp) }
    @Composable fun PrivateMemberHost($cmp: Composer) { Btn({ PrivObj.go() }, $cmp) }
    @Composable fun PrivateCtorHost($cmp: Composer) { Btn({ sink(PrivClass()) }, $cmp) }
    interface Provider { fun go(): Int }
    // A call whose file-private classifier appears ONLY in its own TYPE ARGUMENT list -- never in a value
    // param, never in the return type. `checkType` walks `element.type` and a `typeOperand`, but a call's
    // `typeArguments` are neither, so this escaped the linkability walk entirely; the deep copy then carried
    // `tagged<PrivClass>` into the registrar's file where `PrivClass`'s file-local signature dangles.
    fun <T> tagged(v: Int): Int = v
    @Composable fun PrivateTypeArgHost($cmp: Composer) { Btn({ sink(tagged<PrivClass>(1)) }, $cmp) }
    @Composable fun PublicTypeArgHost($cmp: Composer) { Btn({ sink(tagged<PublicClass>(1)) }, $cmp) }
    // A capture typed by the ENCLOSING composable's type parameter. The capture rebind materializes
    // `args[0] as T`, putting a foreign type-parameter symbol into the registrar's file — which `classOrNull`
    // (null for a type parameter) would wave straight through the linkability walk.
    @Composable fun <T> GenericCaptureHost(item: T, $cmp: Composer) { Btn({ sink(item) }, $cmp) }
    // A CLASS-private member: no function outside the class reaches it, the file's own registration function included.
    class Panel {
      private fun hidden() { }
      @Composable fun ClassPrivateHost($cmp: Composer) { Btn({ hidden() }, $cmp) }
    }
    @Composable fun AnonObjectHost(spacing: Int, $cmp: Composer) {
      Btn({ sink(object : Provider { override fun go(): Int = spacing }) }, $cmp)
    }
  """

  @Test fun `a lambda referencing a file-private declaration registers from its own file, a public one from the registrar`() {
    // Regression for the KN warning
    //   "Lambda in lambda in function 'registerHotSwanDemoExits' uses unlinked class symbol
    //    '[ File 'HotSwanDemo.kt' <- <package>/IosMapHandler|null[0] ]'".
    // The `private` reference is not a capture, so [rebuiltBodyIsClosed] admits it, and registering it from the
    // registrar gives KN a body it patches into a `throw IrLinkageError`: an id the install gate accepts
    // (`isRegistered` == true) and the interpreter then fails on at `lookup(id)!!.invoke(args)`.
    // [rebuiltBodyIsLinkable] flags exactly the private-referencing lambdas; the registrar hoists them into
    // their own file's registration function, where the reference is a same-file one, and the registrar's file
    // never holds them. (The KN warning itself is covered by the `linkDebugFrameworkIosSimulatorArm64` gate; a
    // KN compile isn't runnable in this in-process JVM harness. This pins the shared IR-synthesis contract.)
    val workDir = tmp.newFolder("mklambda-visibility")
    val app = K2PluginCompiler.compile(
      workDir = workDir,
      moduleName = "app-vis",
      sources = runtimeSources + ("VisHost.kt" to visibilityHost),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)
    val text = allEmittedText(app)
    val registrarText = app.emittedClassInternalNames().filter { it.contains("/generated/") }
      .joinToString("\n") { String(app.bytesOf(it)!!, Charsets.ISO_8859_1) }
    val fileText = app.emittedClassInternalNames().filter { it.startsWith("demo/VisHostKt") }
      .joinToString("\n") { String(app.bytesOf(it)!!, Charsets.ISO_8859_1) }
    val srcFile = File(File(workDir, "src"), "VisHost.kt")
    val src = srcFile.readText()
    fun fp(host: String) = lambdaFp(srcFile.absolutePath, src, host, afterMarker = "Btn(")

    // Keep: module-wide symbols hoist cleanly (guards against an over-broad gate silently killing coverage).
    for (host in listOf(
      "PublicObjHost",
      "InternalObjHost",
      "PublicCallHost",
      "PublicCtorHost",
      // The control for the type-argument walk: a module-wide type argument must not be rejected.
      "PublicTypeArgHost",
    )) {
      assertTrue(
        "a lambda referencing only module-wide symbols must STAY registered ($host)",
        containsIntConstant(text, fp(host)),
      )
    }
    // Own file: every flavour of file-local reference (object read, top-level call, member call, constructor, and
    // one reachable only through the call's own type-argument list). Registered from the file, never the registrar.
    for (host in listOf(
      "PrivateObjHost",
      "PrivateCallHost",
      "PrivateMemberHost",
      "PrivateCtorHost",
      "PrivateTypeArgHost",
    )) {
      assertTrue("$host registers from its own file", containsIntConstant(fileText, fp(host)))
      assertFalse("$host is not in the registrar's file, where it would unlink", containsIntConstant(registrarText, fp(host)))
    }
    assertFalse(
      "a lambda calling a class-private member is not registered anywhere",
      containsIntConstant(text, lambdaFp(srcFile.absolutePath, src, "ClassPrivateHost", "Btn(", "<this>:demo.Panel")) ||
        containsIntConstant(text, fp("ClassPrivateHost")),
    )
    // Drop: a body that declares a local or anonymous class. Unlike a value or a nested lambda, a local class is
    // referenceable, so the KLIB serializer anchors its IdSignature to the original enclosing top-level
    // declaration; the deep copy relocates the nodes but not the signature parent, and the whole module klib then
    // fails to deserialize ("Not found Idx for ...rememberTooltipPositionProvider", a module-wide corruption,
    // strictly worse than a per-lambda IrLinkageError). The real shape is
    // `remember(spacing) { object : PopupPositionProvider { ... } }`.
    assertFalse(
      "a lambda declaring a local/anonymous class must NOT be registered — hoisted, its signature parent is " +
        "absent from the registrar's file and the module klib fails to deserialize",
      containsIntConstant(text, lambdaFp(srcFile.absolutePath, src, "AnonObjectHost", "Btn(", "spacing:kotlin.Int")),
    )
    // Drop: a capture typed by the enclosing composable's type parameter. `T` is not a class, so
    // `IrType.classOrNull` is null and a declaration walk would admit it; but a lambda declares no type parameters
    // of its own, so any that reaches the registrar's file is dangling (the rebuilt body materializes an
    // `args[i] as T` cast).
    assertFalse(
      "a lambda capturing a value typed by the enclosing generic's type parameter must NOT be registered",
      containsIntConstant(text, lambdaFp(srcFile.absolutePath, src, "GenericCaptureHost", "Btn(", "item:?")),
    )
  }

  // Receiver-scoped fixtures: a lambda whose value is an extension-function type (`ScopeRecv.() -> Unit`), i.e.
  // the `Modifier.drawBehind { }` / `semantics { heading() }` shape that dominates real Compose code. Its
  // receiver is an `IrParameterKind.ExtensionReceiver` parameter, and reading it inside the body must not be left
  // dangling by `rebuiltLambda`. Each host body has exactly one lambda so its span is unambiguous, and each is
  // written in parenthesized form so `afterMarker` anchors on the call's `(`.
  private val scopedReceiverHost = """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    class ScopeRecv { fun tag() { } }
    fun scoped(block: ScopeRecv.() -> Unit) { }
    fun scopedArg(block: ScopeRecv.(Int) -> Unit) { }
    fun plain(block: () -> Unit) { }
    @Composable fun ScopedReceiverHost($cmp: Composer) { scoped({ tag() }) }
    @Composable fun ScopedReceiverArgHost($cmp: Composer) { scopedArg({ n -> tag(); sinkInt(n) }) }
    @Composable fun PlainControlHost($cmp: Composer) { plain({ sinkInt(1) }) }
    fun sinkInt(n: Int) { }
  """

  @Test fun `a RECEIVER-SCOPED lambda is registered - its extension receiver is rebuilt as a leading param`() {
    // If `rebuiltLambda` re-created only `IrParameterKind.Regular` parameters, a receiver-scoped lambda's body
    // would keep pointing at the original extension-receiver symbol: [rebuiltBodyIsClosed] would see a free value
    // and drop the lambda (`UNCLOSED`), while the producer, which seeds "owned" from all parameter kinds, still
    // emits the op-19 id. An unregistered id takes the whole stream down at install (`Interpreter` refuses a
    // stream naming an unknown lambda), and this shape is the most common capture drop in real apps.
    //
    // The receiver is re-created as a leading regular parameter, which is exactly the underlying representation
    // of an extension-function type (`Recv.() -> R` is `Function1<Recv, R>`), so the rebuilt object's arity and
    // shape are unchanged for the consumer.
    val workDir = tmp.newFolder("mklambda-scoped")
    val app = K2PluginCompiler.compile(
      workDir = workDir,
      moduleName = "app-scoped",
      sources = runtimeSources + ("ScopedHost.kt" to scopedReceiverHost),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)
    val text = allEmittedText(app)
    val srcFile = File(File(workDir, "src"), "ScopedHost.kt")
    val src = srcFile.readText()

    // The zero-capture control still registers (guards against the change breaking the existing path).
    assertTrue(
      "a plain zero-capture lambda must stay registered",
      containsIntConstant(text, lambdaFp(srcFile.absolutePath, src, "PlainControlHost", "plain(")),
    )
    // The receiver-scoped lambda must register. Its capture set is empty (both halves' `lambdaCaptures` seed
    // owned symbols from every parameter kind, so the receiver is owned, not captured), hence the fingerprint
    // carries an empty captureSig, byte-identical to what the producer bakes.
    assertTrue(
      "a receiver-scoped lambda must be registered — its extension receiver is OWNED (empty captureSig), " +
        "so the producer emits its op-19 id and an unregistered id would reject the whole stream",
      containsIntConstant(text, lambdaFp(srcFile.absolutePath, src, "ScopedReceiverHost", "scoped(")),
    )
    // ...and one that also has a regular parameter, pinning the parameter order (receiver first, then the
    // regulars; `src.parameters` already orders `ExtensionReceiver` ahead of `Regular`).
    assertTrue(
      "a receiver-scoped lambda WITH a regular parameter must be registered too (arity = receiver + regulars)",
      containsIntConstant(text, lambdaFp(srcFile.absolutePath, src, "ScopedReceiverArgHost", "scopedArg(")),
    )
  }

  // Non-local return fixtures. `NonLocalReturnHost`'s innermost lambda contains `return@compute`, i.e. an
  // `IrReturn` naming the enclosing `compute { ... }` lambda, which the hoist does not copy. `once` is `inline`
  // because Kotlin only permits a non-local return out of an inline lambda, the same reason the real shape goes
  // through `let` (`derivedStateOf { ...?.let { ... ?: return@derivedStateOf null } }`).
  //
  // Every host here is top-level and receiver-free on purpose, except `DeclinedReceiverHost`: the corruption is a
  // property of the return target, not of the enclosing composable's receiver/context shape. The receiver host is
  // the control that pins the converse: a `RECEIVER_CAPTURE`-declined composable's safe lambda must stay
  // hoistable, so the adapter's decline is not (and must not become) a hoist gate.
  private val nonLocalReturnHost = """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    fun compute(block: () -> Int): Int = block()
    inline fun once(block: () -> Int): Int = block()
    fun sinkInt(n: Int) { }
    @Composable fun Btn(onClick: () -> Unit, $cmp: Composer) { }
    @Composable fun NonLocalReturnHost($cmp: Composer) {
      Btn({ sinkInt(compute { once { return@compute 7 } }) }, $cmp)
    }
    @Composable fun LocalReturnHost($cmp: Composer) {
      Btn({ sinkInt(compute { return@compute 8 }) }, $cmp)
    }
    @Composable fun String.DeclinedReceiverHost($cmp: Composer) {
      Btn({ sinkInt(9) }, $cmp)
    }
  """

  @Test fun `a lambda whose return targets an ENCLOSING lambda is DROPPED, a self-targeting one is kept`() {
    // Hoisting the inner `let` lambda of `derivedStateOf { ...?.let { ... ?: return@derivedStateOf null } }` into
    // the synthetic registrar file, while its `return@derivedStateOf` still names the outer lambda, corrupts the
    // whole module klib at the iOS framework link:
    //
    //   e: Compilation failed: Not found Idx for <package>/AppUi|AppUi(...)(androidx.compose.runtime.Composer?;kotlin.Int){}[0]
    //        at IrFileDeserializer.loadTopLevelDeclarationProto   ·   Output kind: FRAMEWORK
    //
    // The outer lambda is an uncopied local function whose klib `IdSignature` is a `FileLocalSignature` anchored
    // to its enclosing top-level declaration, so the deserializer demands that declaration inside the registrar's
    // file. Same corruption class as the local-class hole, reached through `IrReturn.returnTargetSymbol`, which
    // the hoist gates have to inspect alongside values, fields, calls, references and types.
    //
    // A `RECEIVER_CAPTURE` decline on the enclosing composable is not the cause: nothing on the hoist path reads
    // the enclosing composable's receiver shape. `NonLocalReturnHost` below is top-level and receiver-free and
    // corrupts identically; `DeclinedReceiverHost` has a receiver and stays registered.
    val workDir = tmp.newFolder("mklambda-nonlocal-return")
    val app = K2PluginCompiler.compile(
      workDir = workDir,
      moduleName = "app-nlr",
      sources = runtimeSources + ("NlrHost.kt" to nonLocalReturnHost),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)
    val text = allEmittedText(app)
    val srcFile = File(File(workDir, "src"), "NlrHost.kt")
    val src = srcFile.readText()

    // Drop: the innermost lambda's only statement is `return@compute 7`, whose target is the enclosing
    // `compute { ... }` lambda. Hoisted alone, that target is a foreign file-local declaration.
    assertFalse(
      "a lambda returning NON-LOCALLY to an enclosing lambda must NOT be registered — hoisted, its return " +
        "target is a file-local declaration anchored to the original top-level parent and the module klib " +
        "fails to deserialize (Not found Idx)",
      containsIntConstant(text, lambdaFp(srcFile.absolutePath, src, "NonLocalReturnHost", "once ")),
    )
    // Keep: the two enclosing lambdas own that return target inside their own copied trees, so they hoist cleanly.
    // Guards against over-rejecting (a blanket "any IrReturn bails" would kill both).
    assertTrue(
      "the enclosing `compute` lambda OWNS the return target inside its own tree and must stay registered",
      containsIntConstant(text, lambdaFp(srcFile.absolutePath, src, "NonLocalReturnHost", "compute ")),
    )
    assertTrue(
      "the outermost lambda owns the whole nest and must stay registered",
      containsIntConstant(text, lambdaFp(srcFile.absolutePath, src, "NonLocalReturnHost", "Btn(")),
    )
    // Keep: a local `return@compute` from the very lambda passed to `compute` targets that lambda itself, which is
    // the copied tree. The commonest `return@` shape in real code; it must not regress.
    assertTrue(
      "a lambda whose `return@` targets ITSELF must stay registered",
      containsIntConstant(text, lambdaFp(srcFile.absolutePath, src, "LocalReturnHost", "compute ")),
    )
    // Keep: a `RECEIVER_CAPTURE`-declined (extension-receiver) composable's safe lambda still hoists. The adapter's
    // exclusion set is not a hoist gate, and making it one would cost coverage for no correctness.
    assertTrue(
      "a lambda inside a receiver'd (adapter-DECLINED) composable must stay registered — the decline is " +
        "orthogonal to hoist safety",
      containsIntConstant(text, lambdaFp(srcFile.absolutePath, src, "DeclinedReceiverHost", "Btn(")),
    )
  }

  // Foreign-loop fixtures: the structural twin of the non-local-return hole, one node kind over. An
  // `IrBreakContinue` points at its `IrLoop` node (not a symbol), and `deepCopyWithSymbols` keeps a loop outside
  // the copied subtree verbatim (`transformedLoops.getOrDefault(loop, loop)`); there is no retarget hook for it,
  // unlike returns. `break` inside a non-crossinline inline lambda is legal since Kotlin 2.2
  // (`LanguageFeature.BreakContinueInInlineLambdas`), so this is ordinary, compilable app code.
  private val foreignLoopHost = """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    fun sinkInt(n: Int) { }
    @Composable fun Btn(onClick: () -> Unit, $cmp: Composer) { }
    @Composable fun ForeignBreakHost($cmp: Composer) {
      Btn({
        for (i in 1..3) {
          run { if (i == 2) break }
          sinkInt(i)
        }
      }, $cmp)
    }
    @Composable fun ForeignContinueHost($cmp: Composer) {
      Btn({
        for (i in 1..3) {
          run { if (i == 2) continue }
          sinkInt(i)
        }
      }, $cmp)
    }
    @Composable fun OwnLoopHost($cmp: Composer) {
      Btn({
        for (i in 1..3) {
          if (i == 2) break
          sinkInt(i)
        }
      }, $cmp)
    }
  """

  @Test fun `a lambda whose break-continue targets an ENCLOSING loop is DROPPED, an own loop is kept`() {
    // A `break`/`continue` naming a loop the hoist does not copy is relocated verbatim into the registrar's file,
    // and nothing downstream can repair it:
    //   * KLIB/Native: `IrFileSerializer.serializeBreak` is `loopIndex[loop] ?: -1` and only `serializeLoop`
    //     populates that index, so a foreign loop silently serializes as `loopId = -1`; the reader then throws
    //     `IllegalStateException("break clause before loop header")`. Ids start at 0, so -1 never resolves.
    //   * JVM: `ExpressionCodegen.visitBreakContinue` unwinds an exhausted block stack to null and falls into the
    //     non-local-return branch, which does `loop.label!!` (an NPE in the compiler for an unlabeled loop, the
    //     normal case), or emits an orphan `$$$$$NON_LOCAL_RETURN$$$$$` marker for a labeled one.
    // `IrBreakContinue.loop` is a node pointer with no symbol, so it falls through `visitElement`;
    // `rebuiltBodyIsClosed` owns the loops of its own tree exactly as it owns its return targets. These lambdas
    // are the worst case for the other gates: `run { ... break }` is zero-capture apart from the loop variable,
    // has no `IrGetField`, no foreign-local callee and no file-local reference.
    val workDir = tmp.newFolder("mklambda-foreign-loop")
    val app = K2PluginCompiler.compile(
      workDir = workDir,
      moduleName = "app-loop",
      sources = runtimeSources + ("LoopHost.kt" to foreignLoopHost),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    // A clean compile is itself half the assertion on the JVM side (the undropped shape NPEs at codegen).
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)
    val text = allEmittedText(app)
    val srcFile = File(File(workDir, "src"), "LoopHost.kt")
    val src = srcFile.readText()

    // Drop: the `run { ... }` lambda's jump names the enclosing `for`, which the copy does not contain. It
    // captures only the loop variable, so the fingerprint carries `i:kotlin.Int`.
    assertFalse(
      "a lambda whose `break` targets an ENCLOSING loop must NOT be registered — hoisted, the loop pointer " +
        "is relocated out of its tree and the klib serializes loopId=-1 (\"break clause before loop header\")",
      containsIntConstant(text, lambdaFp(srcFile.absolutePath, src, "ForeignBreakHost", "run ", "i:kotlin.Int")),
    )
    assertFalse(
      "the same must hold for `continue` — both are IrBreakContinue",
      containsIntConstant(
        text,
        lambdaFp(srcFile.absolutePath, src, "ForeignContinueHost", "run ", "i:kotlin.Int"),
      ),
    )
    // Keep: the loop lives inside the hoisted lambda, so `deepCopyWithSymbols` remaps the jump to the copied loop
    // (`transformedLoops`) and it is self-contained. Guards against a blunt "any break bails" over-fix, which
    // would kill every `for`-containing lambda.
    assertTrue(
      "a lambda that OWNS its loop must stay registered — the copy remaps the jump to the copied loop",
      containsIntConstant(text, lambdaFp(srcFile.absolutePath, src, "OwnLoopHost", "Btn(")),
    )
  }

  /**
   * The op-19 fingerprint of the single lambda literal in [hostFn]'s body: locate the `{ ... }` after
   * [afterMarker] within the host declaration's source, and apply the shared formula
   * `"HotSwanLambda|<path>|<span>|<captureSig>".hashCode()` ([MakeLambdaFingerprintOracle], this module's single
   * independent re-derivation). [captureSig] is `""` for a zero-capture lambda and the ordered `name:typeFqn`
   * list for a capturing one.
   */
  private fun lambdaFp(
    path: String,
    srcText: String,
    hostFn: String,
    afterMarker: String,
    captureSig: String = "",
  ): Int = MakeLambdaFingerprintOracle.fingerprintOf(path, srcText, hostFn, afterMarker, captureSig)

  private fun allEmittedText(r: K2PluginCompiler.Result): String =
    r.emittedClassInternalNames().mapNotNull { r.bytesOf(it) }
      .joinToString("\n") { String(it, Charsets.ISO_8859_1) }

  private fun containsIntConstant(text: String, value: Int): Boolean {
    val bytes = byteArrayOf(
      (value ushr 24).toByte(),
      (value ushr 16).toByte(),
      (value ushr 8).toByte(),
      value.toByte(),
    )
    return text.contains(String(bytes, Charsets.ISO_8859_1))
  }
}
