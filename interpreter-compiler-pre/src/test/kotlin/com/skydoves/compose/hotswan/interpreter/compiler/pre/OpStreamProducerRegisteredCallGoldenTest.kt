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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Golden tests for [OpStreamProducer] breadth: Modifier chains as args, stored/delegated locals, and
 * `remember` widening. Same in-process K2 harness as [OpStreamProducerGoldenTest] (no Compose plugin, the
 * pre-lowering vantage); the stubs mirror the real compose-ui/foundation/lifecycle declarations (fq names +
 * declared param types), so the pinned ids are the real-world contract ints. Pins:
 *  - `[OP_INVOKE_REGISTERED, fnId, argCount]`: receiver pushed first (= args[0]); fnId over the declared
 *    signature (receiver type first for extensions; a member's class rides its fqName); the companion chain
 *    root = the zero-arg id over `"androidx.compose.ui.Modifier.Companion()"`; a trailing omitted-defaulted
 *    run shortens argCount (`.fillMaxWidth()` pops just the receiver);
 *  - `[OP_INVOKE_COMPOSABLE_VALUE, id, argCount]`: the value-returning registered composable
 *    (`flow.collectAsStateWithLifecycle()` → `[14, id, 1]`, receiver-only as the contract pins; the id is
 *    the registrar's receiver-only string `"<fqName>(<receiverFq>)"`, and a call supplying any user arg
 *    bails, because the registered invoker masks every declared user param);
 *  - `[OP_STORE_LOCAL, slot]` / `[OP_LOAD_LOCAL, slot]`: slots 0.. in first-binding order per body, and a
 *    nested content sub-stream gets a fresh slot space (slot 0 again);
 *  - the delegated read hop `[OP_LOAD_LOCAL, slot, OP_INVOKE_GETTER, hash("androidx.compose.runtime.State.value")]`;
 *  - op 17 (`OP_REMEMBER_STATE_CONST`, `[17, constIdx]` over the const pool) for a non-Int `mutableStateOf`.
 * Bail-first is pinned by the negative fixtures (`var` local/delegate, named-skip collect).
 */
class OpStreamProducerRegisteredCallGoldenTest {

  // ── Opcodes: the exact ints the runtime contract assigns (hard-coded so a drift in either half is caught).
  private val OP_INVOKE_COMPOSABLE_CONTENT = 6
  private val OP_LOAD_CONST = 7
  private val OP_LOAD_PARAM = 8
  private val OP_INVOKE_COMPOSABLE_STACK = 9
  private val OP_CONSUME_COMPOSITION_LOCAL = 10
  private val OP_INVOKE_GETTER = 11
  private val OP_PUSH_DEFAULT_OMITTED = 12
  private val OP_INVOKE_REGISTERED = 13
  private val OP_INVOKE_COMPOSABLE_VALUE = 14
  private val OP_STORE_LOCAL = 15
  private val OP_LOAD_LOCAL = 16
  private val OP_REMEMBER_STATE_CONST = 17
  private val OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED = 38

  // ── Contract fnIds, verbatim formulas. The stubs declare the real fq names + param types, so these are
  //    the real-world ints the runtime registrar must key.
  private val COMPANION_ROOT_ID = "androidx.compose.ui.Modifier.Companion()".hashCode()
  private val PADDING_ALL_ID =
    "androidx.compose.foundation.layout.padding(androidx.compose.ui.Modifier,androidx.compose.ui.unit.Dp)"
      .hashCode()

  // The horizontal/vertical padding overload (the mid-omission golden's target).
  private val PADDING_HV_ID =
    (
      "androidx.compose.foundation.layout.padding(androidx.compose.ui.Modifier," +
        "androidx.compose.ui.unit.Dp,androidx.compose.ui.unit.Dp)"
      ).hashCode()
  private val FILL_MAX_WIDTH_ID =
    "androidx.compose.foundation.layout.fillMaxWidth(androidx.compose.ui.Modifier,kotlin.Float)".hashCode()
  private val THEN_ID = "androidx.compose.ui.Modifier.then(androidx.compose.ui.Modifier)".hashCode()

  // Op-14 value-exit id: the registrar's receiver-only contract string (`ComposableThunkInjector.
  // resolveCuratedValueExits` keys `"<fqName>(<receiverFq>)"` and registers the zero-user-arg invoker),
  // not the full declared signature the op-13 factory ids use.
  private val COLLECT_ID =
    "androidx.lifecycle.compose.collectAsStateWithLifecycle(kotlinx.coroutines.flow.StateFlow)".hashCode()
  private val STATE_VALUE_GETTER_ID = "androidx.compose.runtime.State.value".hashCode()

  // ── Theme ids (the fixture-module formulas, as in the main golden test).
  private val LOCAL_TEST_TYPOGRAPHY_ID = "com.skydoves.compose.hotswan.reload.LocalTestTypography".hashCode()
  private val GETTER_TYPOGRAPHY_H2_ID = "com.skydoves.compose.hotswan.reload.TestTypography.h2".hashCode()

  // ── Exit-target ids: the same `"<fqName>(<sig>)".hashCode()` formula as every other callee id.
  private val BOX_LIKE_ID = "com.skydoves.compose.hotswan.reload.BoxLike(androidx.compose.ui.Modifier)".hashCode()
  private val UI_TEXT_ID = "com.skydoves.compose.hotswan.reload.UiText(kotlin.String)".hashCode()
  private val THEMED_TEXT_ID =
    "com.skydoves.compose.hotswan.reload.ThemedText(kotlin.String,com.skydoves.compose.hotswan.reload.TestStyle)"
      .hashCode()
  private val CONTAINER_ID = "com.skydoves.compose.hotswan.reload.Container(kotlin.Function2)".hashCode()

  // ── Value-class const vocabulary (VC_DP = 2; bits = floatToRawIntBits(<Float>).toLong()).
  private fun dpBits(f: Float): Long = java.lang.Float.floatToRawIntBits(f).toLong()

  private val fixtures = mapOf(
    "RegisteredCallFixtures.kt" to """
      package com.skydoves.compose.hotswan.reload

      import androidx.compose.foundation.clickable
      import androidx.compose.foundation.layout.fillMaxWidth
      import androidx.compose.foundation.layout.padding
      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.getValue
      import androidx.compose.runtime.mutableStateOf
      import androidx.compose.runtime.remember
      import androidx.compose.runtime.setValue
      import androidx.compose.runtime.staticCompositionLocalOf
      import androidx.compose.ui.Modifier
      import androidx.compose.ui.unit.dp
      import androidx.lifecycle.Lifecycle
      import androidx.lifecycle.compose.collectAsStateWithLifecycle
      import kotlinx.coroutines.flow.StateFlow

      // EXIT targets
      @Composable fun BoxLike(modifier: Modifier) { }
      @Composable fun UiText(text: String) { }
      @Composable fun Container(content: @Composable () -> Unit) { content() }

      // Theme fixtures (the app-theme object shape, as in the main golden test).
      class TestStyle(val label: String)
      class TestTypography(val h2: TestStyle)
      val LocalTestTypography = staticCompositionLocalOf { TestTypography(TestStyle("h2")) }
      object TestTheme {
        val typography: TestTypography @Composable get() = LocalTestTypography.current
      }
      @Composable fun ThemedText(text: String, style: TestStyle) { }

      // ── Modifier chains as args (ground-truth: modifier = Modifier.padding(16.dp).fillMaxWidth()) ──
      @Composable fun ChainArgHost() { BoxLike(Modifier.padding(16.dp).fillMaxWidth()) }
      @Composable fun ParamRootHost(modifier: Modifier) { BoxLike(modifier.padding(4.dp)) }
      @Composable fun ThenHost(modifier: Modifier) { BoxLike(modifier.then(Modifier.padding(2.dp))) }
      @Composable fun BareCompanionHost() { BoxLike(Modifier) }

      // ── local val bindings ──
      @Composable fun LocalModifierHost() { val m = Modifier.padding(6.dp); BoxLike(m) }
      // A theme-chain LOCAL binding (not only an argument position).
      @Composable fun ThemeLocalHost() { val style = TestTheme.typography.h2; ThemedText("a", style) }
      @Composable fun ThemeLocalReadTwiceHost() {
        val style = TestTheme.typography.h2
        ThemedText("a", style)
        ThemedText("b", style)
      }
      @Composable fun TwoLocalsHost(text: String) {
        val style = TestTheme.typography.h2
        val m = Modifier.padding(3.dp)
        ThemedText(text, style)
        BoxLike(m)
      }
      @Composable fun ConstLocalHost() { val label = "hi"; UiText(label) }
      @Composable fun ParamAliasLocalHost(name: String) { val n = name; UiText(n) }
      @Composable fun NestedFreshSlotHost() {
        val m = Modifier.padding(1.dp)
        BoxLike(m)
        Container { val n = Modifier.padding(2.dp); BoxLike(n) }
      }

      // ── the DIRECT (non-delegated) curated-exit chain: `val v = flow.collectAsStateWithLifecycle().value` ──
      // A common vm-flow chain that would otherwise read as NON_COMPOSABLE_CALL: the curated
      // receiver-exit sits in the STACKABLE ladder, and the `.value` hop rides memberGetterHopOps back
      // through it.
      @Composable fun DirectChainHost(flow: StateFlow<String>) {
        val v = flow.collectAsStateWithLifecycle().value
        UiText(v)
      }

      // ── a Boolean COMPARISON as an arg value (`Check(a == b)`, the EQEQ shape) ──
      @Composable fun Check(flag: Boolean) { UiText(flag.toString()) }
      @Composable fun EqArgHost(a: String, b: String) { Check(a == b) }

      // ── a setOf literal arg (op-41) + `Unit` as an ARG value (`LaunchedEffect(Unit)`'s key) ──
      @Composable fun TakeTags(tags: Set<String>) { UiText(tags.size.toString()) }
      @Composable fun SetOfHost() { TakeTags(setOf("a", "b")) }
      @Composable fun TakeAny(k: Any) { UiText(k.toString()) }
      @Composable fun UnitKeyHost() { TakeAny(Unit) }

      // ── a REAL constructor call as an arg (`SolidColor(c)`-family): @Immutable class → op-13
      // under the "<classFq>.<init>(<tokens>)" contract; a NON-stable class stays bailed.
      @androidx.compose.runtime.Immutable
      class StableChip(val tone: Int)
      class PlainBox(val v: Int)
      @Composable fun TakeChip(c: StableChip) { UiText(c.tone.toString()) }
      @Composable fun TakeBox(b: PlainBox) { UiText(b.v.toString()) }
      @Composable fun CtorArgHost(t: Int) { TakeChip(StableChip(t)) }
      @Composable fun CtorUnstableHost(t: Int) { TakeBox(PlainBox(t)) }

      // ── the SUBJECT-form when (`when (subject) { A -> … }`) ──
      enum class Mood2 { Calm, Bold }
      @Composable fun SubjectWhenHost(mood: Mood2) {
        when (mood) {
          Mood2.Calm -> UiText("calm")
          Mood2.Bold -> UiText("bold")
        }
      }

      // ── an INLINE stdlib Boolean in a CONDITION (`title.isNotEmpty()`) ──
      @Composable fun InlineCondHost(title: String) {
        if (title.isNotEmpty()) {
          UiText(title)
        }
      }

      // ── a bare-T stdlib member (`Set.contains(element: T)`) ──
      @Composable fun ContainsHost(tags: Set<String>) {
        val isCodelab = tags.contains("Codelab")
        Check(isCodelab)
      }

      // ── a geometry pseudo-constructor (`Offset(x, y)`): value-class return
      // on the explicit stable list.
      @Composable fun TakeOffset(o: androidx.compose.ui.geometry.Offset) { UiText(o.x.toString()) }
      @Composable fun OffsetHost() {
        val offset = androidx.compose.ui.geometry.Offset(1f, 2f)
        TakeOffset(offset)
      }

      // ── delegated locals (`val s by flow.collectAsStateWithLifecycle()`) ──
      @Composable fun CollectHost(flow: StateFlow<String>) {
        val s by flow.collectAsStateWithLifecycle()
        UiText(s)
      }

      // ── BAILs (the residual unsound/unencodable shapes stay out — whole body → null) ──
      // a CAPTURING lambda arg inside a chain: the data form
      // reads the param itself (pinned POSITIVE below). The template twin keeps op-19's chain route exercised.
      @Composable fun BailChainLambdaArg(n: Int) { BoxLike(Modifier.clickable { sideEffect(n) }) }
      @Composable fun ChainLambdaOnBaseline(n: Int) { BoxLike(Modifier.clickable { sinkS("${'$'}n!") }) }
      fun sideEffect(v: Int) { }
      fun sinkS(s: String) { }
      // a MIDDLE omitted default (`horizontal` omitted before the supplied named `vertical`) — the omitted
      // slot pushes the omitted-default sentinel and the registrar's sentinel-masked
      // invoker ladder runs the callee's own default (pinned POSITIVE below, not a bail).
      @Composable fun BailChainMidOmit() { BoxLike(Modifier.padding(vertical = 1.dp)) }
      // a `var` local — reassignable; only single-assignment `val` slots are stored.
      @Composable fun BailVarLocal() { var m = Modifier.padding(1.dp); BoxLike(m) }
      // an OUTER local read inside nested content CONVERTS — the read captures the
      // outer slot (the caller pushes it, op-38 threads it as an extra param past the enclosing params);
      // pinned POSITIVE below, not a bail.
      @Composable fun OuterLocalInContent() { val m = Modifier.padding(1.dp); Container { BoxLike(m) } }
      // A capturing content inside a capturing content: the inner capture sits past the outer's at runtime.
      @Composable fun NestedCapture() {
        val m = Modifier.padding(1.dp)
        Container {
          BoxLike(m)
          val n = Modifier.padding(2.dp)
          Container { BoxLike(n) }
        }
      }
      // The same, with the outer content capturing only AFTER the inner one converted.
      @Composable fun NestedCaptureOuterLater() {
        val m = Modifier.padding(1.dp)
        Container {
          val n = Modifier.padding(2.dp)
          Container { BoxLike(n) }
          BoxLike(m)
        }
      }
      @Composable fun ThreeCaptureLevels() {
        val a = Modifier.padding(1.dp)
        Container {
          BoxLike(a)
          val b = Modifier.padding(2.dp)
          Container {
            BoxLike(b)
            val c = Modifier.padding(3.dp)
            Container { BoxLike(c) }
          }
        }
      }
      // The inner content reads its capture only inside an arm, which shares the inner content's frame.
      @Composable fun NestedCaptureReadInArm(show: Boolean) {
        val m = Modifier.padding(1.dp)
        Container {
          BoxLike(m)
          val n = Modifier.padding(2.dp)
          Container { if (show) { BoxLike(n) } }
        }
      }
      // A scoped content prepends its scope: the inner capture sits past the scope, `m` and nothing else.
      interface ScopeLike
      @Composable fun ScopedContainer(content: @Composable ScopeLike.() -> Unit) { }
      @Composable fun NestedScopedCapture() {
        val m = Modifier.padding(1.dp)
        Container {
          BoxLike(m)
          val n = Modifier.padding(2.dp)
          ScopedContainer { BoxLike(n) }
        }
      }
      // An `if` arm runs in its content's frame, so a capture under the arm counts that content's captures too.
      @Composable fun NestedCaptureInArm(show: Boolean) {
        val m = Modifier.padding(1.dp)
        Container {
          BoxLike(m)
          val n = Modifier.padding(2.dp)
          if (show) { Container { BoxLike(n) } }
        }
      }
      // An event lambda in nested content writing the body's `var` delegate: the content captures the delegate and the
      // lambda takes it from the content's params, one content deep and two. `trace("${'$'}on")` is outside the plain
      // grammar (a live template), so these ride op-19; the Data twins ride op-47.
      @Composable fun Tap(onClick: () -> Unit) { }
      fun trace(s: String) { }
      @Composable fun ToggleInContent() {
        var on by remember { mutableStateOf(false) }
        Container { Tap(onClick = { on = !on; trace("${'$'}on") }) }
      }
      @Composable fun ToggleTwoDeep() {
        var on by remember { mutableStateOf(false) }
        Container { Container { Tap(onClick = { on = !on; trace("${'$'}on") }) } }
      }
      @Composable fun ToggleDataInContent() {
        var on by remember { mutableStateOf(false) }
        Container { Tap(onClick = { on = !on }) }
      }
      @Composable fun ToggleDataTwoDeep() {
        var on by remember { mutableStateOf(false) }
        Container { Container { Tap(onClick = { on = !on }) } }
      }
      // An inline stdlib HOF with a lambda: `find` returns its own `T?`, the predicate rides as a lambda value
      // (op-47 when it can be data, op-19 when a live template keeps it off the data form). A predicate that returns
      // from the composable itself has no value form, so its body refuses.
      data class Dest(val route: String)
      @Composable fun SinkAny(x: Any?) { }
      @Composable fun FindByParam(dests: List<Dest>, current: String) {
        val d = dests.find { it.route == current }
        SinkAny(d)
      }
      @Composable fun FindAsData(dests: List<Dest>) {
        val d = dests.find { it.route == "home" }
        SinkAny(d)
      }
      // op-50 calls a plain function value; a `@Composable` one needs a composer it would not pass. Without the Compose
      // plugin its type is a `kotlin.Function0` carrying the annotation, which only the annotation check tells apart.
      @Composable fun ComposableValueInvoke(label: @Composable () -> String) { UiText(label()) }
      @Composable fun FindOnBaseline(dests: List<Dest>, current: String) {
        val d = dests.find { "${'$'}{it.route}!" == current }
        SinkAny(d)
      }
      @Composable fun FindReturnsOut(dests: List<Dest>) {
        val d = dests.find { if (it.route.isEmpty()) return; it.route == "home" }
        SinkAny(d)
      }
      // An inline lambda may call a composable (its body is inlined into this one); no lambda VALUE can, so it refuses.
      // (`with`, not `s.run`: `run`'s receiver is a bare `T`, which the admission refuses before the lambda matters.)
      @Composable fun ComposableInInlineLambda(s: String) { with(s) { UiText(this) } }
      // A lambda that returns from the composable itself. The data form's grammar reads a Unit `return` as its own
      // no-op tail, so without the leave check it would convert and render "never", which the compiled body never
      // reaches.
      @Composable fun ReturnsOutOfRun(s: String) {
        with(s) { sideEffect(1); return }
        UiText("never")
      }
      // `var c by remember { mutableStateOf(0) }` CONVERTS (op-19 calculation →
      // op-34 remember-slot; writes ride op-19 captures as compiled setValue; op-36 models the KEYED
      // overload too). The still-unsupported var delegate is KEYED rememberSaveable — its keys ride the
      // `inputs` VARARG, which the all-masked op-14 invoker cannot thread; converting would DROP the keys.
      @Composable fun BailVarDelegate(k: Int) {
        var c by androidx.compose.runtime.saveable.rememberSaveable(k) { mutableStateOf(0) }
        UiText("x")
      }
      // a named LATER arg skipping an earlier defaulted param on the delegate init → prefix broken → BAIL.
      @Composable fun BailCollectNamedSkip(flow: StateFlow<String>) {
        val s by flow.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
        UiText(s)
      }
      // ── remember widening — `OP_REMEMBER_STATE_CONST`
      //    (`[17, constIdx]`, implemented by the runtime's `Interpreter.kt`) seeds
      //    a `MutableState<Any?>` from the const pool, so a String/Boolean seed now CONVERTS (the Int
      //    literal keeps the byte-identical inline `[1, <int>]`). ──
      @Composable fun WidenedRememberStringState() { remember { mutableStateOf("seed") } }
      @Composable fun WidenedRememberBooleanState() { remember { mutableStateOf(true) } }
    """.trimIndent(),
  )

  /**
   * Modifier chains as args. (a) the ground-truth `Modifier.padding(16.dp).fillMaxWidth()`: companion root
   * (zero-arg 13), the dp const pushed, `padding` popping 2 (companion receiver + dp), `fillMaxWidth`
   * popping only the receiver (`fraction` is a trailing omitted default → argCount 1), the netted Modifier
   * feeding the value-stack exit; (b) a param chain root (`modifier.padding(4.dp)`);
   * (c) `modifier.then(Modifier.padding(2.dp))`, a member link (dispatch receiver pushed as args[0], the
   * nested chain as args[1], the class fq riding the fnId); (d) the bare `Modifier` companion as an arg.
   */
  @Test
  fun producer_modifierChainArgs_matchGoldens() {
    printContractIds()
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("rcchain"))
    assertTrue("compile failed: $messages", ok)

    // (a) { BoxLike(Modifier.padding(16.dp).fillMaxWidth()) } →
    // [13 companion 0, 7 0, 13 padding 2, 13 fillMaxWidth 1, 9 BoxLike 1], consts [VC_DP(16f)].
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_REGISTERED, COMPANION_ROOT_ID, 0,
          OP_LOAD_CONST, 0,
          OP_INVOKE_REGISTERED, PADDING_ALL_ID, 2,
          OP_INVOKE_REGISTERED, FILL_MAX_WIDTH_ID, 1,
          OP_INVOKE_COMPOSABLE_STACK, BOX_LIKE_ID, 1,
        ),
        listOf(Const.ValueClass(2, dpBits(16.0f))),
        0,
      ),
      produced.getValue("ChainArgHost"),
    )

    // (b) { BoxLike(modifier.padding(4.dp)) }: the chain roots at the enclosing param (args[0] = receiver).
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0,
          OP_LOAD_CONST, 0,
          OP_INVOKE_REGISTERED, PADDING_ALL_ID, 2,
          OP_INVOKE_COMPOSABLE_STACK, BOX_LIKE_ID, 1,
        ),
        listOf(Const.ValueClass(2, dpBits(4.0f))),
        1,
      ),
      produced.getValue("ParamRootHost"),
    )

    // (c) { BoxLike(modifier.then(Modifier.padding(2.dp))) }: `then` is a member, so its dispatch receiver is
    // pushed first (args[0]) but is not in the fnId signature (the fqName carries the class); the nested
    // chain arg nets one value (args[1]) → argCount 2.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0,
          OP_INVOKE_REGISTERED, COMPANION_ROOT_ID, 0,
          OP_LOAD_CONST, 0,
          OP_INVOKE_REGISTERED, PADDING_ALL_ID, 2,
          OP_INVOKE_REGISTERED, THEN_ID, 2,
          OP_INVOKE_COMPOSABLE_STACK, BOX_LIKE_ID, 1,
        ),
        listOf(Const.ValueClass(2, dpBits(2.0f))),
        1,
      ),
      produced.getValue("ThenHost"),
    )

    // (d) { BoxLike(Modifier) }: the bare companion arg is the degenerate zero-link chain.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_REGISTERED,
          COMPANION_ROOT_ID,
          0,
          OP_INVOKE_COMPOSABLE_STACK,
          BOX_LIKE_ID,
          1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("BareCompanionHost"),
    )
  }

  /**
   * Stored locals (`OP_STORE_LOCAL`/`OP_LOAD_LOCAL`). (a) a Modifier-chain local; (b) a theme-chain local
   * binding (`val style = TestTheme.typography.h2` then an arg read); (c) two reads of one slot; (d) two
   * locals in first-binding order (slots 0,1) mixed with a live param; (e) a const local and (f) a
   * param-alias local; (g) a nested content sub-stream restarts at slot 0 (fresh slot space).
   */
  @Test
  fun producer_storedLocals_matchGoldens() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("rclocals"))
    assertTrue("compile failed: $messages", ok)

    // (a) { val m = Modifier.padding(6.dp); BoxLike(m) } → chain, store slot 0, read slot 0, exit.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_REGISTERED, COMPANION_ROOT_ID, 0,
          OP_LOAD_CONST, 0,
          OP_INVOKE_REGISTERED, PADDING_ALL_ID, 2,
          OP_STORE_LOCAL, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_COMPOSABLE_STACK, BOX_LIKE_ID, 1,
        ),
        listOf(Const.ValueClass(2, dpBits(6.0f))),
        0,
      ),
      produced.getValue("LocalModifierHost"),
    )

    // (b) { val style = TestTheme.typography.h2; ThemedText("a", style) }: the theme chain binds to a
    // local (consume + hop + store), then the read rides the value-stack exit with the literal.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_CONSUME_COMPOSITION_LOCAL, LOCAL_TEST_TYPOGRAPHY_ID,
          OP_INVOKE_GETTER, GETTER_TYPOGRAPHY_H2_ID,
          OP_STORE_LOCAL, 0,
          OP_LOAD_CONST, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_COMPOSABLE_STACK, THEMED_TEXT_ID, 2,
        ),
        listOf(Const.S("a")),
        0,
      ),
      produced.getValue("ThemeLocalHost"),
    )

    // (c) two reads of slot 0 (the binding evaluates once; each read is a 2-int load).
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_CONSUME_COMPOSITION_LOCAL, LOCAL_TEST_TYPOGRAPHY_ID,
          OP_INVOKE_GETTER, GETTER_TYPOGRAPHY_H2_ID,
          OP_STORE_LOCAL, 0,
          OP_LOAD_CONST, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_COMPOSABLE_STACK, THEMED_TEXT_ID, 2,
          OP_LOAD_CONST, 1,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_COMPOSABLE_STACK, THEMED_TEXT_ID, 2,
        ),
        listOf(Const.S("a"), Const.S("b")),
        0,
      ),
      produced.getValue("ThemeLocalReadTwiceHost"),
    )

    // (d) slots assigned in first-binding order: style=0, m=1; the live param interleaves untouched.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_CONSUME_COMPOSITION_LOCAL, LOCAL_TEST_TYPOGRAPHY_ID,
          OP_INVOKE_GETTER, GETTER_TYPOGRAPHY_H2_ID,
          OP_STORE_LOCAL, 0,
          OP_INVOKE_REGISTERED, COMPANION_ROOT_ID, 0,
          OP_LOAD_CONST, 0,
          OP_INVOKE_REGISTERED, PADDING_ALL_ID, 2,
          OP_STORE_LOCAL, 1,
          OP_LOAD_PARAM, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_COMPOSABLE_STACK, THEMED_TEXT_ID, 2,
          OP_LOAD_LOCAL, 1,
          OP_INVOKE_COMPOSABLE_STACK, BOX_LIKE_ID, 1,
        ),
        listOf(Const.ValueClass(2, dpBits(3.0f))),
        1,
      ),
      produced.getValue("TwoLocalsHost"),
    )

    // (e) { val label = "hi"; UiText(label) }: a const local (load-const, store, read, exit).
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_CONST, 0,
          OP_STORE_LOCAL, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_COMPOSABLE_STACK, UI_TEXT_ID, 1,
        ),
        listOf(Const.S("hi")),
        0,
      ),
      produced.getValue("ConstLocalHost"),
    )

    // (f) { val n = name; UiText(n) }: a param-alias local (param push, store, read).
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0,
          OP_STORE_LOCAL, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_COMPOSABLE_STACK, UI_TEXT_ID, 1,
        ),
        emptyList(),
        1,
      ),
      produced.getValue("ParamAliasLocalHost"),
    )

    // (g) the nested content sub-stream starts a fresh slot space, so its own binding lands in slot 0 again
    // (the runtime runs a nested stream in its own frame).
    val nested = OpStreamModel(
      intArrayOf(
        OP_INVOKE_REGISTERED, COMPANION_ROOT_ID, 0,
        OP_LOAD_CONST, 0,
        OP_INVOKE_REGISTERED, PADDING_ALL_ID, 2,
        OP_STORE_LOCAL, 0,
        OP_LOAD_LOCAL, 0,
        OP_INVOKE_COMPOSABLE_STACK, BOX_LIKE_ID, 1,
      ),
      listOf(Const.ValueClass(2, dpBits(2.0f))),
      0,
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_REGISTERED, COMPANION_ROOT_ID, 0,
          OP_LOAD_CONST, 0,
          OP_INVOKE_REGISTERED, PADDING_ALL_ID, 2,
          OP_STORE_LOCAL, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_COMPOSABLE_STACK, BOX_LIKE_ID, 1,
          OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 1,
        ),
        listOf(Const.ValueClass(2, dpBits(1.0f)), Const.Nested(nested)),
        0,
      ),
      produced.getValue("NestedFreshSlotHost"),
    )
  }

  /**
   * Delegated locals. `{ val s by flow.collectAsStateWithLifecycle(); UiText(s) }`: the delegate init is the
   * receiver-only registered-composable-value invoke `[8 0, 14 COLLECT_ID, 1]` (the three defaulted params
   * are absent, argCount 1 as the contract pins), stored in slot 0; the read of `s` is
   * `[16 0, 11 STATE_VALUE_GETTER_ID]`, the live `State.value` hop, feeding the exit.
   */
  @Test
  fun producer_delegatedCollectLocal_matchesGolden() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("rcdelegated"))
    assertTrue("compile failed: $messages", ok)

    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0,
          OP_INVOKE_COMPOSABLE_VALUE, COLLECT_ID, 1,
          OP_STORE_LOCAL, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_GETTER, STATE_VALUE_GETTER_ID,
          OP_INVOKE_COMPOSABLE_STACK, UI_TEXT_ID, 1,
        ),
        emptyList(),
        1,
      ),
      produced.getValue("CollectHost"),
    )

    // Per-slot id assertions: the operands are exactly the contract hashCode formulas (the op-14 id is the
    // registrar's receiver-only string; the read hop is the State.value getter-registry id).
    val ops = produced.getValue("CollectHost")!!.ops
    assertEquals(OP_INVOKE_COMPOSABLE_VALUE, ops[2])
    assertEquals(
      "androidx.lifecycle.compose.collectAsStateWithLifecycle(kotlinx.coroutines.flow.StateFlow)".hashCode(),
      ops[3],
    )
    assertEquals(OP_INVOKE_GETTER, ops[9])
    assertEquals("androidx.compose.runtime.State.value".hashCode(), ops[10])
  }

  /** `setOf(a, b)` converts via op-41; `Unit` converts as an arg (the LaunchedEffect key shape). */
  @Test
  fun setOfAndUnitArg_convert() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("setUnit"))
    assertTrue("compile failed: $messages", ok)
    val setHost = produced["SetOfHost"]
    assertTrue("SetOfHost must convert — the tags = setOf(…) residual; got $setHost", setHost != null)
    assertTrue("OP_BUILD_SET (41) must appear; got $setHost", setHost!!.ops.contains(41))
    val unitHost = produced["UnitKeyHost"]
    assertTrue("UnitKeyHost must convert — Unit is a value source in ARG position; got $unitHost", unitHost != null)
    assertTrue(
      "the kotlin.Unit() object id must appear; got $unitHost",
      unitHost!!.ops.contains("kotlin.Unit()".hashCode()),
    )
  }

  /** A real ctor call converts under the `<init>` contract id. */
  @Test
  fun realCtorArg_convertsUnderTheInitContract() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("ctorArg"))
    assertTrue("compile failed: $messages", ok)
    val host = produced["CtorArgHost"]
    assertTrue("CtorArgHost must convert — the IrConstructorCall ARG residual; got $host", host != null)
    val ctorId = "com.skydoves.compose.hotswan.reload.StableChip.<init>(kotlin.Int)".hashCode()
    assertTrue(
      "the ctor contract id must appear (\"<classFq>.<init>(kotlin.Int)\" = $ctorId); got $host",
      host!!.ops.contains(ctorId),
    )
    // A constructor needs no stability marker: the compiled body runs it at the same point.
    val plainBoxId = "com.skydoves.compose.hotswan.reload.PlainBox.<init>(kotlin.Int)".hashCode()
    assertTrue(
      "CtorUnstableHost converts, constructing the unmarked class through its registered constructor; " +
        "got ${produced["CtorUnstableHost"]}",
      produced["CtorUnstableHost"]?.ops?.contains(plainBoxId) == true,
    )
  }

  /** `when (mood) { … }` converts: the subject temp binds a slot, the lowered EQEQ conditions read it. */
  @Test
  fun subjectFormWhen_converts() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("subjectWhen"))
    assertTrue("compile failed: $messages", ok)
    val host = produced["SubjectWhenHost"]
    assertTrue("SubjectWhenHost must convert — the K2 WHEN-origin block binds tmp0_subject; got $host", host != null)
    assertTrue("the op-29 composable-if must appear; got $host", host!!.ops.contains(29))
  }

  /** `if (title.isNotEmpty())` converts: the non-reified no-fn-param inline fn registers as op-13. */
  @Test
  fun inlineStdlibBooleanCondition_converts() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("inlineCond"))
    assertTrue("compile failed: $messages", ok)
    val host = produced["InlineCondHost"]
    assertTrue("InlineCondHost must convert — the inline gate must not refuse isNotEmpty; got $host", host != null)
    val isNotEmptyId = "kotlin.text.isNotEmpty(kotlin.CharSequence)".hashCode()
    assertTrue(
      "the op-13 id must be \"kotlin.text.isNotEmpty(kotlin.CharSequence)\" ($isNotEmptyId); got $host",
      host!!.ops.contains(isNotEmptyId),
    )
  }

  /** `tags.contains("Codelab")` converts: bare-T member via op-13, id token `"?"` for the T param. */
  @Test
  fun bareTypeParamMember_convertsWithQuestionToken() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("containsHost"))
    assertTrue("compile failed: $messages", ok)
    val host = produced["ContainsHost"]
    assertTrue("ContainsHost must convert — Set.contains must not read as a NON_COMPOSABLE_CALL; got $host", host != null)
    val containsId = "kotlin.collections.Set.contains(?c0)".hashCode() // class type-parameter identity token
    assertTrue(
      "the op-13 id must be \"kotlin.collections.Set.contains(?c0)\" ($containsId) — the class-TP " +
        "identity token is the WIRE CONTRACT, mirrored in the registrar's registeredContractIdString; got $host",
      host!!.ops.contains(containsId),
    )
  }

  /** `Offset(1f, 2f)` converts: the geometry value classes are on the explicit stable list. */
  @Test
  fun geometryPseudoCtor_converts() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("offsetHost"))
    assertTrue("compile failed: $messages", ok)
    val host = produced["OffsetHost"]
    assertTrue("OffsetHost must convert — Offset is a geometry pseudo-constructor; got $host", host != null)
  }

  /** An EQEQ comparison converts as an arg value: both pushes + OP_CMP_EQ (23) feed the callee. */
  @Test
  fun eqeqAsArgValue_converts() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("eqArg"))
    assertTrue("compile failed: $messages", ok)
    val host = produced["EqArgHost"]
    assertTrue("EqArgHost must convert — `Check(a == b)` is the EQEQ arg shape; got $host", host != null)
    assertTrue("OP_CMP_EQ (23) must appear in the stream; got $host", host!!.ops.contains(23))
  }

  /** The direct chain converts: curated op-14 exit + the `State.value` getter hop, no delegation. */
  @Test
  fun directCuratedChain_convertsWithoutDelegation() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("directChain"))
    assertTrue("compile failed: $messages", ok)
    val host = produced["DirectChainHost"]
    assertTrue(
      "DirectChainHost must convert — `val v = flow.collectAsStateWithLifecycle().value` must not read as " +
        "a NON_COMPOSABLE_CALL; got $host",
      host != null,
    )
    val collectId = "androidx.lifecycle.compose.collectAsStateWithLifecycle(kotlinx.coroutines.flow.StateFlow)".hashCode()
    val valueId = "androidx.compose.runtime.State.value".hashCode()
    assertTrue("the curated exit id must appear; got $host", host!!.ops.contains(collectId))
    assertTrue("the State.value hop id must appear; got $host", host.ops.contains(valueId))
  }

  /**
   * The runtime runs captured content with its invoking frame's whole params plus its own captures, so a content
   * stream under a capturing ancestor finds the ancestor's captures first (`CapturedContentInterpreterTest.
   * anInnerCaptureSitsPastTheOuterContentsCaptures` pins that layout). Numbered from the enclosing params alone,
   * the inner `BoxLike(n)` would read `m`.
   */
  @Test
  fun producer_aCaptureUnderACapturingContentIsNumberedPastTheAncestorsCaptures() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("nestcap"))
    assertTrue("compile failed: $messages", ok)
    fun pad(constIdx: Int) =
      intArrayOf(OP_INVOKE_REGISTERED, COMPANION_ROOT_ID, 0, OP_LOAD_CONST, constIdx) +
        intArrayOf(OP_INVOKE_REGISTERED, PADDING_ALL_ID, 2)
    fun box(param: Int) = intArrayOf(OP_LOAD_PARAM, param, OP_INVOKE_COMPOSABLE_STACK, BOX_LIKE_ID, 1)
    fun container(slot: Int, constIdx: Int) =
      intArrayOf(OP_LOAD_LOCAL, slot, OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED, CONTAINER_ID, constIdx, 1)
    fun top(outer: OpStreamModel) = OpStreamModel(
      pad(0) + intArrayOf(OP_STORE_LOCAL, 0) + container(0, 1),
      listOf(Const.ValueClass(2, dpBits(1.0f)), Const.Nested(outer)),
      0,
    )
    // The inner content: its only capture is param 1, past the outer content's one. Count 2 = 0 + 1 + 1.
    val inner = OpStreamModel(box(1), emptyList(), 2)

    assertEquals(
      top(
        OpStreamModel(
          box(0) + pad(0) + intArrayOf(OP_STORE_LOCAL, 0) + container(0, 1),
          listOf(Const.ValueClass(2, dpBits(2.0f)), Const.Nested(inner)),
          1,
        ),
      ),
      produced.getValue("NestedCapture"),
    )
    // The outer content's capture is allocated after the inner converted; the inner still lands past it.
    assertEquals(
      top(
        OpStreamModel(
          pad(0) + intArrayOf(OP_STORE_LOCAL, 0) + container(0, 1) + box(0),
          listOf(Const.ValueClass(2, dpBits(2.0f)), Const.Nested(inner)),
          1,
        ),
      ),
      produced.getValue("NestedCaptureOuterLater"),
    )
    // Three levels: each capture sits past every ancestor's (0, then 1, then 2).
    assertEquals(
      top(
        OpStreamModel(
          box(0) + pad(0) + intArrayOf(OP_STORE_LOCAL, 0) + container(0, 1),
          listOf(
            Const.ValueClass(2, dpBits(2.0f)),
            Const.Nested(
              OpStreamModel(
                box(1) + pad(0) + intArrayOf(OP_STORE_LOCAL, 0) + container(0, 1),
                listOf(Const.ValueClass(2, dpBits(3.0f)), Const.Nested(OpStreamModel(box(2), emptyList(), 3))),
                2,
              ),
            ),
          ),
          1,
        ),
      ),
      produced.getValue("ThreeCaptureLevels"),
    )
    // Under an `if` arm: `show` is param 0, the outer content's capture param 1, the inner's therefore param 2.
    run {
      val model = produced["NestedCaptureInArm"]
      assertNotNull("NestedCaptureInArm must convert", model)
      val outer = model!!.consts.filterIsInstance<Const.Nested>().single().stream
      assertTrue("the outer content reads its own capture at param 1; got ${outer.ops.toList()}", outer.ops.toList().windowed(5).contains(box(1).toList()))
      fun streams(m: OpStreamModel): List<OpStreamModel> =
        m.consts.filterIsInstance<Const.Nested>().flatMap { listOf(it.stream) + streams(it.stream) }
      val inner = streams(outer).single { it.ops.contains(BOX_LIKE_ID) }
      assertEquals(OpStreamModel(box(2), emptyList(), 3), inner)
    }
    // The inner content's only read of `n` is in its arm: `show` 0, `m` 1, `n` 2, and the inner content states 3.
    run {
      val model = produced["NestedCaptureReadInArm"]
      assertNotNull("NestedCaptureReadInArm must convert", model)
      val outer = model!!.consts.filterIsInstance<Const.Nested>().single().stream
      val inner = outer.consts.filterIsInstance<Const.Nested>().single().stream
      val at = inner.ops.indexOf(29)
      assertTrue("the inner content holds the `if`; got ${inner.ops.toList()}", at >= 0)
      val arm = (inner.consts[inner.ops[at + 2]] as Const.Nested).stream
      assertEquals(box(2).toList(), arm.ops.toList())
      assertEquals(3, inner.valueParamCount)
    }
    // Scoped: the scope is param 0, `m` param 1, `n` param 2.
    run {
      val model = produced["NestedScopedCapture"]
      assertNotNull("NestedScopedCapture must convert", model)
      val outer = model!!.consts.filterIsInstance<Const.Nested>().single().stream
      val at = outer.ops.indexOf(39)
      assertTrue("the inner content is scoped and captures; got ${outer.ops.toList()}", at >= 0 && outer.ops[at + 3] == 1)
      val inner = (outer.consts[outer.ops[at + 2]] as Const.Nested).stream
      assertEquals(OpStreamModel(box(2), emptyList(), 3), inner)
    }
  }

  /**
   * An event lambda (op-19) in nested content capturing a value of the enclosing body: the capture is relayed
   * through the content's own captures rather than resolved in op-19's frame alone.
   */
  @Test
  fun producer_anEventLambdaInNestedContentCapturesTheBodysDelegate() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("lambdacap"))
    assertTrue("compile failed: $messages", ok)
    val OP_MAKE_LAMBDA = 19
    val OP_REMEMBER_VALUE_SLOT = 34

    /** The slot the body binds `on`'s MutableState in, and the stream of the content it captures it into. */
    fun capturedDelegate(top: OpStreamModel): Pair<Int, OpStreamModel> {
      val at = top.ops.indexOf(OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED)
      assertTrue("the content captures; got ${top.ops.toList()}", at >= 2 && top.ops[at + 3] == 1)
      assertEquals("the capture is pushed from a slot", OP_LOAD_LOCAL, top.ops[at - 2])
      val slot = top.ops[at - 1]
      assertTrue(
        "that slot is the one `on`'s remember binds; got ${top.ops.toList()}",
        top.ops.toList().windowed(2).contains(listOf(OP_REMEMBER_VALUE_SLOT, slot)),
      )
      return slot to (top.consts[top.ops[at + 2]] as Const.Nested).stream
    }
    fun assertLambdaTakesParam(stream: OpStreamModel, param: Int) {
      val at = stream.ops.indexOf(OP_MAKE_LAMBDA)
      assertTrue("op-19 is built; got ${stream.ops.toList()}", at >= 2)
      assertEquals("one capture", 1, stream.ops[at + 2])
      assertEquals(
        "its capture is the content's own param $param; got ${stream.ops.toList()}",
        listOf(OP_LOAD_PARAM, param),
        stream.ops.toList().subList(at - 2, at),
      )
    }

    /** The stream of the content inside [middle], after asserting [middle] relays its own capture 0 into it. */
    fun relayedInner(middle: OpStreamModel): OpStreamModel {
      val at = middle.ops.indexOf(OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED)
      assertTrue("the middle content captures for the inner one; got ${middle.ops.toList()}", at >= 2 && middle.ops[at + 3] == 1)
      assertEquals("…from its own param 0", listOf(OP_LOAD_PARAM, 0), middle.ops.toList().subList(at - 2, at))
      return (middle.consts[middle.ops[at + 2]] as Const.Nested).stream
    }

    val one = produced["ToggleInContent"]
    assertNotNull("ToggleInContent converts", one)
    assertLambdaTakesParam(capturedDelegate(one!!).second, 0)
    // Two deep: the middle content relays its own capture (param 0) to the inner one, whose capture then sits past
    // the middle's (param 1, the renumbering pass).
    val two = produced["ToggleTwoDeep"]
    assertNotNull("ToggleTwoDeep converts", two)
    assertLambdaTakesParam(relayedInner(capturedDelegate(two!!).second), 1)

    // The same write as data (op-47): the lambda's own frame is fresh, so the content pushes its capture as the
    // lambda's capture 0; the plain body reads and writes the State through it.
    val OP_PUSH_PLAIN_LAMBDA_N = 47
    fun assertDataLambdaTakesParam(stream: OpStreamModel, param: Int) {
      val at = stream.ops.indexOf(OP_PUSH_PLAIN_LAMBDA_N)
      assertTrue("op-47 is built; got ${stream.ops.toList()}", at >= 2)
      assertEquals("arity 0, one capture", listOf(0, 1), stream.ops.toList().subList(at + 2, at + 4))
      assertEquals(
        "its capture is the content's own param $param; got ${stream.ops.toList()}",
        listOf(OP_LOAD_PARAM, param),
        stream.ops.toList().subList(at - 2, at),
      )
    }
    val dataOne = produced["ToggleDataInContent"]
    assertNotNull("ToggleDataInContent converts", dataOne)
    assertDataLambdaTakesParam(capturedDelegate(dataOne!!).second, 0)
    val dataTwo = produced["ToggleDataTwoDeep"]
    assertNotNull("ToggleDataTwoDeep converts", dataTwo)
    assertDataLambdaTakesParam(relayedInner(capturedDelegate(dataTwo!!).second), 1)
  }

  /** `find` is an auto-factory: its lambda rides as a value and its own `T?` return is pushed erased. */
  @Test
  fun producer_anInlineHofWithALambdaConvertsAndAReturningPredicateDoesNot() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("inlinehof"))
    assertTrue("compile failed: $messages", ok)
    val findId = "kotlin.collections.find(kotlin.collections.Iterable,kotlin.Function1)".hashCode()
    fun registeredFindAt(model: OpStreamModel?): Int {
      assertNotNull("the body converts", model)
      val ops = model!!.ops.toList()
      val at = ops.windowed(3).indexOf(listOf(OP_INVOKE_REGISTERED, findId, 2))
      assertTrue("`find` is invoked as a registered call with its receiver and its lambda; got $ops", at >= 0)
      return at
    }
    // The predicate reads `current`, the body's param 1, as its capture: the body pushes it and the predicate
    // reads it past its own binder `it` (param 0), at param 1.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0,
          OP_LOAD_PARAM, 1,
          47, 0, 1, 1,
          OP_INVOKE_REGISTERED, findId, 2,
          OP_STORE_LOCAL, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_COMPOSABLE_STACK, "com.skydoves.compose.hotswan.reload.SinkAny(kotlin.Any)".hashCode(), 1,
        ),
        listOf(
          Const.Nested(
            OpStreamModel(
              intArrayOf(
                OP_LOAD_PARAM, 0,
                OP_INVOKE_GETTER, "com.skydoves.compose.hotswan.reload.Dest.route".hashCode(),
                OP_LOAD_PARAM, 1,
                OP_INVOKE_REGISTERED, "kotlin.internal.ir.EQEQ(kotlin.Any,kotlin.Any)".hashCode(), 2,
                45,
              ),
              emptyList(),
              2,
            ),
          ),
        ),
        2,
      ),
      produced["FindByParam"],
    )
    // A live template keeps the predicate off the data form, so op-19 carries it with `current` pushed.
    run {
      val model = produced["FindOnBaseline"]
      val at = registeredFindAt(model)
      val ops = model!!.ops.toList()
      assertEquals("op-19, one capture, right before the call", listOf(19, ops[at - 2], 1), ops.subList(at - 3, at))
      assertEquals("…the capture being `current` (param 1)", listOf(OP_LOAD_PARAM, 1), ops.subList(at - 5, at - 3))
    }
    // The predicate is plain data: op-47, arity 1, no capture.
    run {
      val model = produced["FindAsData"]
      val at = registeredFindAt(model)
      val ops = model!!.ops.toList()
      assertEquals("op-47, arity 1, no capture, right before the call", listOf(47, ops[at - 3], 1, 0), ops.subList(at - 4, at))
    }
    assertTrue("ComposableValueInvoke must have been seen", produced.containsKey("ComposableValueInvoke"))
    assertTrue(
      "a `@Composable` function value is never called through op-50; got ${produced["ComposableValueInvoke"]}",
      produced["ComposableValueInvoke"]?.ops?.toList()?.windowed(2)?.none { it == listOf(50, 0) } ?: true,
    )
    assertTrue("FindReturnsOut must have been seen", produced.containsKey("FindReturnsOut"))
    assertNull("a predicate that returns from the composable has no value form", produced["FindReturnsOut"])
    assertTrue("ComposableInInlineLambda must have been seen", produced.containsKey("ComposableInInlineLambda"))
    assertNull("an inline lambda that calls a composable has no value form", produced["ComposableInInlineLambda"])
    assertTrue("ReturnsOutOfRun must have been seen", produced.containsKey("ReturnsOutOfRun"))
    assertNull("a lambda that returns from the composable has no value form", produced["ReturnsOutOfRun"])
  }

  @Test
  fun producer_registeredCallUnsupportedBodies_bailToNull() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("rcbail"))
    assertTrue("compile failed: $messages", ok)

    for (fn in listOf(
      "BailVarLocal", // a `var` local is reassignable → not a single-assignment slot
      "BailVarDelegate", // keyed rememberSaveable delegate: the inputs vararg cannot thread the keys
      "BailCollectNamedSkip", // a named later arg skipping an earlier default → prefix broken
    )) {
      assertTrue("$fn should have been seen by the producer", produced.containsKey(fn))
      assertNull("$fn is unsupported → must BAIL (null), saw ${produced[fn]}", produced[fn])
    }

    // The leaf-arg read of the outer stored local captures the slot: the outer stream stores `m` (slot 0),
    // pushes it back (`[16, 0]`) as the capture, and takes op-38 with capCount 1; the nested stream reads it
    // as the extra param past the (zero) enclosing params (`[8, 0]`, nested valueParamCount 1, the widened
    // `params + caps` space).
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_REGISTERED, COMPANION_ROOT_ID, 0,
          OP_LOAD_CONST, 0,
          OP_INVOKE_REGISTERED, PADDING_ALL_ID, 2,
          OP_STORE_LOCAL, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED, CONTAINER_ID, 1, 1,
        ),
        listOf(
          Const.ValueClass(2, dpBits(1.0f)),
          Const.Nested(
            OpStreamModel(
              intArrayOf(OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, BOX_LIKE_ID, 1),
              emptyList(),
              1,
            ),
          ),
        ),
        0,
      ),
      produced.getValue("OuterLocalInContent"),
    )

    // The chain link's capturing lambda rides the data form: the body pushes `n` (param 0) and the lambda,
    // arity 0, reads it as its capture 0.
    val sideEffectId = "com.skydoves.compose.hotswan.reload.sideEffect(kotlin.Int)".hashCode()
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_REGISTERED, COMPANION_ROOT_ID, 0,
          OP_LOAD_PARAM, 0,
          47, 0, 0, 1,
          OP_INVOKE_REGISTERED,
          "androidx.compose.foundation.clickable(androidx.compose.ui.Modifier,kotlin.Function0)".hashCode(), 2,
          OP_INVOKE_COMPOSABLE_STACK, BOX_LIKE_ID, 1,
        ),
        listOf(
          Const.Nested(
            OpStreamModel(intArrayOf(OP_LOAD_PARAM, 0, OP_INVOKE_REGISTERED, sideEffectId, 1, 44), emptyList(), 1),
          ),
        ),
        1,
      ),
      produced.getValue("BailChainLambdaArg"),
    )

    // Op-19 in a chain: a live template keeps the lambda off the data form. The stackable path pushes the
    // captured enclosing param (`OP_LOAD_PARAM 0`) then emits `[OP_MAKE_LAMBDA, fp, 1]` as the chain link's
    // arg, so the whole `BoxLike(Modifier.clickable { … })` body converts. Capture pushes are param/local
    // loads, never staged consts (the stream's const pool is empty here, which a staged-const leak would break).
    run {
      val model = produced["ChainLambdaOnBaseline"]
      assertNotNull("ChainLambdaOnBaseline must CONVERT (op-19 inside a chain)", model)
      val ops = model!!.ops
      val at = ops.indexOf(19)
      assertTrue("must emit OP_MAKE_LAMBDA", at >= 0)
      assertEquals("exactly one capture", 1, ops[at + 2])
      assertEquals("the capture is pushed immediately before op-19 (OP_LOAD_PARAM)", 8, ops[at - 2])
      assertEquals("…of enclosing param 0 (`n`)", 0, ops[at - 1])
      assertTrue("no const may be staged by the capture push", model.consts.isEmpty())
    }

    // Mid omission: `padding(vertical = 1.dp)` omits `horizontal` before the supplied `vertical`, so the
    // omitted slot pushes the sentinel `[OP_PUSH_DEFAULT_OMITTED]` in position (argCount counts it:
    // receiver + sentinel + vertical = 3) and the registrar's sentinel-masked invoker ladder makes the
    // callee's own `horizontal` default run natively. The id is the declared-signature hash of the (Dp,Dp)
    // overload.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_REGISTERED, COMPANION_ROOT_ID, 0,
          OP_PUSH_DEFAULT_OMITTED,
          OP_LOAD_CONST, 0,
          OP_INVOKE_REGISTERED, PADDING_HV_ID, 3,
          OP_INVOKE_COMPOSABLE_STACK, BOX_LIKE_ID, 1,
        ),
        listOf(Const.ValueClass(2, dpBits(1.0f))),
        0,
      ),
      produced.getValue("BailChainMidOmit"),
    )

    // A non-Int `remember { mutableStateOf(…) }` converts: op 17 rides the const pool.
    assertEquals(
      OpStreamModel(intArrayOf(OP_REMEMBER_STATE_CONST, 0), listOf(Const.S("seed")), 0),
      produced.getValue("WidenedRememberStringState"),
    )
    assertEquals(
      OpStreamModel(intArrayOf(OP_REMEMBER_STATE_CONST, 0), listOf(Const.B(true)), 0),
      produced.getValue("WidenedRememberBooleanState"),
    )
  }

  /** Print the contract ids for cross-checking against the runtime registrars. */
  private fun printContractIds() {
    println("[contract] companionRootId(\"androidx.compose.ui.Modifier.Companion()\") = $COMPANION_ROOT_ID")
    println(
      "[contract] fnId(\"androidx.compose.foundation.layout.padding(androidx.compose.ui.Modifier," +
        "androidx.compose.ui.unit.Dp)\") = $PADDING_ALL_ID",
    )
    println(
      "[contract] fnId(\"androidx.compose.foundation.layout.fillMaxWidth(androidx.compose.ui.Modifier," +
        "kotlin.Float)\") = $FILL_MAX_WIDTH_ID",
    )
    println("[contract] fnId(\"androidx.compose.ui.Modifier.then(androidx.compose.ui.Modifier)\") = $THEN_ID")
    println(
      "[contract] valueExitId(\"androidx.lifecycle.compose.collectAsStateWithLifecycle(" +
        "kotlinx.coroutines.flow.StateFlow)\" — receiver-only) = $COLLECT_ID",
    )
    println("[contract] getterId(\"androidx.compose.runtime.State.value\") = $STATE_VALUE_GETTER_ID")
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // In-process K2 (FIR) JVM compiler: the same self-contained harness as OpStreamProducerGoldenTest
  // (a read-only extension records name → produced model or null; no Compose plugin registered).
  // ─────────────────────────────────────────────────────────────────────────────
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
    val disposable = Disposer.newDisposable("OpStreamProducerRegisteredCallGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-producer-rc-test-module")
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
      configuration.registerIrExtensionsForTest(RegisteredCallCaptureExtension(produced))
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
private class RegisteredCallCaptureExtension(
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
