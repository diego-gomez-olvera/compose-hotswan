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
 * Golden test for [OpStreamProducer]. Compiles small fixture `@Composable`s shaped like the hand-written
 * Kotlin/Native runtime op-streams (`labelViaComposableOpStream`/`badgeViaComposableOpStream`/
 * `containerViaComposableOpStream` in `Interpreter.kt`) before Compose lowering (no Compose plugin, same
 * in-process K2 harness as [PreInProcessCompiler]/[RememberSaveablePromoterTest]) and asserts
 * `bodyToOpStream` emits exactly the expected [OpStreamModel]:
 *  - produced ops/consts equal the goldens (opcode vocabulary, callee ids, arg layout);
 *  - the callee ids equal the runtime `hotswanFunKey(...)` formula, so an installed op-stream matches the
 *    device `when(id)` dispatch, and the produced nested stream is byte-identical to the hand-written,
 *    slot-validated `containerViaComposableOpStream` nested ops;
 *  - unsupported bodies (if/for/assignment/foreign-call/non-literal state) bail to null (baseline kept).
 */
class OpStreamProducerGoldenTest {

  // Opcodes: the exact ints `Interpreter.kt` (Kotlin/Native) assigns. Hard-coded so a drift on either side
  // is caught here (the producer holds its own private copy).
  private val OP_REMEMBER_STATE = 1
  private val OP_INVOKE_COMPOSABLE = 4
  private val OP_INVOKE_COMPOSABLE_CONTENT = 6

  // Value-stack ops for a live-param forward, as `Interpreter.kt` assigns them.
  private val OP_LOAD_CONST = 7
  private val OP_LOAD_PARAM = 8
  private val OP_INVOKE_COMPOSABLE_STACK = 9

  // Theme-token ops, as the runtime assigns them: [10, localId] pushes the consumed CompositionLocal value;
  // [11, getterId] pops a receiver and pushes getter(receiver).
  private val OP_CONSUME_COMPOSITION_LOCAL = 10
  private val OP_INVOKE_GETTER = 11

  // The omitted-default sentinel push: `[12]`, no operand; the runtime pushes the `HotSwanDefaultOmitted`
  // singleton and the EXIT invoker masks that slot's `$default` bit.
  private val OP_PUSH_DEFAULT_OMITTED = 12

  // The registered plain-function invoke `[13, fnId, argCount]` (zero-arg = singleton read).
  private val OP_INVOKE_REGISTERED = 13

  /** The composable value EXIT a `@Composable` singleton getter encodes to (argCount 0). */
  private val OP_INVOKE_COMPOSABLE_VALUE = 14

  // The non-Int remember widening: `[17, constIdx]` seeds a `MutableState<Any?>` from the const pool
  // (`remember { mutableStateOf(consts[constIdx]) }`); the Int literal keeps the inline `[1, <int>]`.
  private val OP_REMEMBER_STATE_CONST = 17

  // Theme-token id formulas, verbatim:
  //    localId  = "<CompositionLocal val property fqName>".hashCode()
  //    getterId = "<declaring class fqName>.<property name>".hashCode()
  private val LOCAL_TEST_TYPOGRAPHY_ID = "com.skydoves.compose.hotswan.reload.LocalTestTypography".hashCode()
  private val LOCAL_TEST_COLORS_ID = "com.skydoves.compose.hotswan.reload.LocalTestColors".hashCode()
  private val LOCAL_DEEP_ID = "com.skydoves.compose.hotswan.reload.LocalDeep".hashCode()
  private val GETTER_TYPOGRAPHY_H2_ID = "com.skydoves.compose.hotswan.reload.TestTypography.h2".hashCode()
  private val GETTER_DEEP_A_B_ID = "com.skydoves.compose.hotswan.reload.DeepA.b".hashCode()
  private val GETTER_DEEP_B_C_ID = "com.skydoves.compose.hotswan.reload.DeepB.c".hashCode()
  private val GETTER_DEEP_C_D_ID = "com.skydoves.compose.hotswan.reload.DeepC.d".hashCode()
  private val GETTER_DEEP_D_E_ID = "com.skydoves.compose.hotswan.reload.DeepD.e".hashCode()

  // The 5th hop rides the generalized getter-hop classifier (same id formula).
  private val GETTER_DEEP_E_LEAF_ID = "com.skydoves.compose.hotswan.reload.DeepE.leaf".hashCode()

  // Theme-token EXIT-target ids: the same `"<fqName>(<sig>)".hashCode()` formula as every other callee id.
  private val THEMED_TEXT_ID =
    "com.skydoves.compose.hotswan.reload.ThemedText(kotlin.String,com.skydoves.compose.hotswan.reload.TestStyle)".hashCode()
  private val COLORS_SINK_ID =
    "com.skydoves.compose.hotswan.reload.ColorsSink(com.skydoves.compose.hotswan.reload.TestColors)".hashCode()
  private val DEEP_SINK4_ID =
    "com.skydoves.compose.hotswan.reload.DeepSink4(com.skydoves.compose.hotswan.reload.DeepE)".hashCode()
  private val DEEP_SINK5_ID =
    "com.skydoves.compose.hotswan.reload.DeepSink5(com.skydoves.compose.hotswan.reload.TestStyle)".hashCode()

  // The zero-arg singleton-val read id (`"<owner>.<name>()"`, the Modifier-companion formula).
  private val BOX_VAL_SINGLETON_ID = "com.skydoves.compose.hotswan.reload.BoxVal()".hashCode()
  private val BOXED_ID = "com.skydoves.compose.hotswan.reload.Boxed(com.skydoves.compose.hotswan.reload.Box)".hashCode()
  private val EVENT_BUTTON_ID =
    "com.skydoves.compose.hotswan.reload.EventButton(kotlin.Function0,kotlin.Function2)".hashCode()
  private val FANCY_CARD_ID =
    "com.skydoves.compose.hotswan.reload.FancyCard(kotlin.String,com.skydoves.compose.hotswan.reload.TestStyle,kotlin.Function2)"
      .hashCode()
  private val CLICKABLE_ID = "com.skydoves.compose.hotswan.reload.Clickable(kotlin.Function0)".hashCode()
  private val TITLED_CARD_ID =
    "com.skydoves.compose.hotswan.reload.TitledCard(kotlin.String,kotlin.Function2)".hashCode()

  // Omitted-default EXIT-target ids: same formula; a defaulted param's type flows into the signature
  // unchanged (the funKey is nullability-blind, so the post-lowering `String?` still hashes as
  // `kotlin.String` on the injector side).
  private val DEFAULTED_LEAF_ID =
    "com.skydoves.compose.hotswan.reload.DefaultedLeaf(kotlin.String,kotlin.String,kotlin.Int)".hashCode()
  private val OPTIONAL_CONTENT_ID =
    "com.skydoves.compose.hotswan.reload.OptionalContent(kotlin.String,kotlin.Function2)".hashCode()
  private val CARD_LIKE_ID =
    "com.skydoves.compose.hotswan.reload.CardLike(kotlin.String,kotlin.Function2)".hashCode()

  // Callee ids: the runtime `hotswanFunKey(fqName, vararg paramTypeFqns)` formula, "<fqName>(<sig>)".hashCode().
  // These equal the runtime `LABEL_ID`/`BADGE_ID`/`CONTAINER_ID` (ComposableExit.kt) by construction; full-model
  // equality proves the produced ids match (the id sits at ops[1]). `Container` uses the lowered
  // `kotlin.Function2` (a `@Composable ()->Unit` after Compose lowering), which the producer must reproduce
  // from the pre-lowering `kotlin.Function0`.
  private val LABEL_ID = "com.skydoves.compose.hotswan.reload.Label(kotlin.String)".hashCode()
  private val BADGE_ID = "com.skydoves.compose.hotswan.reload.Badge(kotlin.Int,kotlin.Boolean)".hashCode()
  private val CONTAINER_ID = "com.skydoves.compose.hotswan.reload.Container(kotlin.Function2)".hashCode()

  // Value-stack EXIT-target ids: same formula, so the value-stack path derives the callee id identically to
  // the OP_INVOKE_COMPOSABLE path (the id sits at ops[3] in the stack form).
  private val UITEXTLIKE_ID = "com.skydoves.compose.hotswan.reload.UiTextLike(kotlin.String)".hashCode()
  private val UILABELED_ID = "com.skydoves.compose.hotswan.reload.UiLabeled(kotlin.Int,kotlin.String)".hashCode()

  // Value-class EXIT id: the signature embeds the value-class param type fqName (`Color` flows into the funKey
  // like any other param type).
  private val LEAF_ID =
    "com.skydoves.compose.hotswan.reload.Leaf(kotlin.String,androidx.compose.ui.graphics.Color)".hashCode()

  // Dimension value-class EXIT ids: `Dp` / `TextUnit` param type fqNames flow into the funKey like any other
  // param type (unchanged from the pre-lowering declared type).
  private val STYLED_ID =
    "com.skydoves.compose.hotswan.reload.Styled(androidx.compose.ui.unit.Dp,androidx.compose.ui.unit.TextUnit,androidx.compose.ui.graphics.Color)".hashCode()
  private val PADONLY_ID = "com.skydoves.compose.hotswan.reload.PadOnly(androidx.compose.ui.unit.Dp)".hashCode()

  // Fixtures live in package `com.skydoves.compose.hotswan.reload` so a produced callee id == the runtime id.
  private val fixtures = mapOf(
    "Fixtures.kt" to """
      package com.skydoves.compose.hotswan.reload

      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.remember
      import androidx.compose.runtime.mutableStateOf
      import androidx.compose.runtime.staticCompositionLocalOf
      import androidx.compose.ui.graphics.Color
      import androidx.compose.ui.unit.Dp
      import androidx.compose.ui.unit.TextUnit
      import androidx.compose.ui.unit.dp
      import androidx.compose.ui.unit.sp

      // EXIT targets — same fqNames + source value-param types as the runtime's built-in targets, so the producer's
      // callee id is byte-identical to LABEL_ID / BADGE_ID / CONTAINER_ID.
      @Composable fun Label(text: String) { }
      @Composable fun Badge(count: Int, loud: Boolean) { }
      @Composable fun Container(content: @Composable () -> Unit) { content() }
      // Value-class EXIT target — a leaf @Composable taking a `Color` value class.
      @Composable fun Leaf(text: String, color: Color) { }
      // Dimension value-class EXIT targets — leaf @Composables taking `Dp` (padding/size) + `TextUnit` (sp).
      @Composable fun Styled(pad: Dp, fontSize: TextUnit, tint: Color) { }
      @Composable fun PadOnly(pad: Dp) { }

      // Non-composable helper + a mutable sink for the side-effect / foreign-call BAIL fixtures.
      fun plainHelper(): Any = Unit  // a plain Unit helper CONVERTS (op-13 + op-44); an unstable `Any` return keeps these bail pins honest
      fun sideEffect(v: Int) { } // a plain (non-composable) sink for a CAPTURING event-lambda BAIL fixture
      class Sink { var text: String = "" }

      // ── PRODUCE (supported subset) ──
      @Composable fun LabelHost() { Label("Hi from Label") }
      @Composable fun RememberThenLabelHost() { remember { mutableStateOf(0) }; Label("x") }
      @Composable fun BadgeHost() { Badge(5, true) }
      @Composable fun ContainerHost() { Container { Label("Nested") } }
      @Composable fun LabelThenBadgeHost() { Label("Hi"); Badge(5, true) }
      @Composable fun ColorLeafHost() { Leaf("x", Color(0xFF1B1F3B)) } // value-class const arg → VC pool entry
      @Composable fun ColorLeafIntHost() { Leaf("y", Color(0x1B1F3B)) } // Color(Int) overload → widened to Long
      @Composable fun DimHost() { Styled(12.dp, 44.sp, Color(0xFF1B1F3B)) } // Dp + sp + Color value-class consts
      @Composable fun FloatDpHost() { PadOnly(12.5f.dp) }                  // Float-literal .dp (12.5f, not widened)
      // An UNSUFFIXED decimal literal is a `Double`, so these bind androidx's `Double.dp` / `Double.sp`
      // overloads — the shape a design-system writes (`letterSpacing = 0.4.sp`, `.border(1.5.dp, …)`) and the
      // one that needs a `Double` branch in the receiver switch, or the whole body would BAIL.
      @Composable fun DoubleDimHost() { Styled(1.5.dp, 0.4.sp, Color(0xFF1B1F3B)) }

      // ── op-17 PRODUCE — a NON-Int `remember { mutableStateOf(<seed>) }` rides the CONST POOL
      //    (`[17, constIdx]`); the Int literal keeps the legacy inline `[1, <int>]` (RememberThenLabelHost
      //    above pins that byte-identity). Same [constFold] vocabulary as EXIT args. ──
      @Composable fun RememberStringHost() { remember { mutableStateOf("seed") }; Label("x") }
      @Composable fun RememberBoolHost() { remember { mutableStateOf(true) } }
      @Composable fun RememberColorHost() { remember { mutableStateOf(Color(0xFF1B1F3B)) } }
      @Composable fun RememberValColorHost() { remember { mutableStateOf(AccentColor) } } // stable-val fold
      // op-17 SYNERGY: a Float/Long/Double literal seed now rides the CONST POOL (FL/LN/DB rides wire+KN),
      // so it converts to `[17, constIdx]` too — the seed the inline Int operand could never encode.
      @Composable fun RememberFloatHost() { remember { mutableStateOf(1.5f) } }
      @Composable fun RememberLongHost() { remember { mutableStateOf(5L) } }
      @Composable fun RememberDoubleHost() { remember { mutableStateOf(2.25) } }

      // ── PRODUCE (stable-immutable `val` const-fold) — a top-level / `object` immutable `val` referencing a
      //    representable const (Color/Dp/…) is folded to that const, exactly as if the literal were inline. ──
      val AccentColor = Color(0xFF1B1F3B)   // top-level Color `val` → folds to the SAME VC_COLOR const as inline
      val CornerPad = 8.dp                  // top-level Dp `val`    → folds to VC_DP
      val AliasColor = AccentColor          // `val` → `val` chain   → folds transitively to AccentColor's const
      object Palette { val brand = Color(0xFFC202D7) } // object-member Color `val` → folds
      @Composable fun ValColorHost() { Leaf("x", AccentColor) }               // Color `val` → VC_COLOR pool entry
      @Composable fun ValChainHost() { Leaf("y", AliasColor) }                // `val`→`val` chain folds
      @Composable fun ObjValColorHost() { Leaf("z", Palette.brand) }          // object-member `val` folds
      @Composable fun ValDimHost() { Styled(CornerPad, 44.sp, AccentColor) }  // Dp `val` + sp literal + Color `val`

      // ── BAIL — a `var` (mutable, not stable) and a stable `val` whose initializer is NOT representable
      //    (a non-value-class object — same path a top-level `val NowButtonShape = RoundedCornerShape(..)` takes). ──
      var MutableTint = Color(0xFF000000)   // `var` (mutable) → NOT a stable const → BAIL
      class Box(val n: Int)                 // a non-value-class type: its `val` init can't be represented → BAIL
      val BoxVal = Box(5)
      @Composable fun Boxed(b: Box) { }
      @Composable fun BailVarColor() { Leaf("v", MutableTint) }              // `var`-backed arg → BAIL
      @Composable fun BailBoxVal() { Boxed(BoxVal) }                         // a zero-arg registered singleton read
      // A CROSS-MODULE `val` (ExternalAccent lives in composestubs, on the classpath): the fold must not bake
      // its value, or a value-only edit to the dependency would leave this un-recompiled consumer silently stale.
      // It converts as a live singleton read of the accessor instead (asserted below).
      @Composable fun BailExternalVal() { Leaf("e", androidx.compose.ui.graphics.ExternalAccent) }

      // ── Computed-getter — a theme-token-SHAPED computed getter whose body is NOT a `.current` read (it
      //    returns a Color literal). `constFold` still has no backing field to fold and the theme-token one-level
      //    inline still requires a DIRECT `SomeLocal.current` body, so neither of those may claim it; the
      //    accessor EXIT encodes it as a ZERO-ARG op-14 EXIT that INVOKES the real accessor instead. Still proves the
      //    producer never mis-folds a computed getter to a stale constant nor mis-consumes a
      //    non-CompositionLocal getter as a theme token — the value is read LIVE, not baked.
      object ThemeTokenShape { val accent: Color @Composable get() = Color(0xFF010203) }
      @Composable fun BailThemeTokenGetter() { Leaf("t", ThemeTokenShape.accent) }

      // ── PRODUCE (live-param forward) — an edited @Composable forwards its OWN incoming value param into
      //    a compiled @Composable EXIT, emitting the value-stack shape the runtime interpreter executes. ──
      @Composable fun UiTextLike(text: String) { }
      @Composable fun UiLabeled(count: Int, text: String) { }
      @Composable fun Demo(name: String) { UiTextLike(name) }               // all-param → value-stack form
      @Composable fun DemoMixed(prefix: String, name: String) { UiLabeled(7, name) } // literal + param → mixed
      @Composable fun DemoConst() { UiTextLike("hi") }                      // SAME callee, all-literal → legacy

      // ── theme-token read chains (the app-theme object shape, in-module like a real
      //    design-system module): CompositionLocal vals + a theme object whose computed getters inline to
      //    `.current`, read as EXIT args. The produced values (TestColors/TestStyle) flow OPAQUE on the value
      //    stack — no const encoding exists for them, by design. ──
      class TestStyle(val label: String)
      class TestTypography(val h2: TestStyle)
      class TestColors(val primaryText: TestStyle)
      val LocalTestTypography = staticCompositionLocalOf { TestTypography(TestStyle("h2")) }
      val LocalTestColors = staticCompositionLocalOf { TestColors(TestStyle("primary")) }
      object TestTheme {
        val typography: TestTypography @Composable get() = LocalTestTypography.current
        val colors: TestColors @Composable get() = LocalTestColors.current
      }
      @Composable fun ThemedText(text: String, style: TestStyle) { }
      @Composable fun ColorsSink(colors: TestColors) { }
      // (a) the `Text(text, style = AppTheme.typography.h2)` shape: live param + computed-getter
      //     inline + ONE getter hop, mixed in one value-stack EXIT.
      @Composable fun ThemeChainHost(text: String) { ThemedText(text, TestTheme.typography.h2) }
      // (b) DIRECT `.current` read as an arg (no inlining) and the one-level computed-getter inline of the
      //     SAME local — both must emit the IDENTICAL `[10, localId]` consume.
      @Composable fun DirectCurrentHost() { ColorsSink(LocalTestColors.current) }
      @Composable fun InlinedGetterHost() { ColorsSink(TestTheme.colors) }

      // (c) getter-chain depth: 4 hops = the cap → converts; 5 hops → BAIL.
      class DeepE(val leaf: TestStyle)
      class DeepD(val e: DeepE)
      class DeepC(val d: DeepD)
      class DeepB(val c: DeepC)
      class DeepA(val b: DeepB)
      val LocalDeep = staticCompositionLocalOf { DeepA(DeepB(DeepC(DeepD(DeepE(TestStyle("deep")))))) }
      @Composable fun DeepSink4(v: DeepE) { }
      @Composable fun DeepSink5(v: TestStyle) { }
      @Composable fun ChainDepth4Host() { DeepSink4(LocalDeep.current.b.c.d.e) }
      @Composable fun BailChainDepth5() { DeepSink5(LocalDeep.current.b.c.d.e.leaf) } // the 5th hop rides the generalized getter classifier

      // ── multi-param content + forwarded event lambdas ──
      @Composable fun EventButton(onClick: () -> Unit, content: @Composable () -> Unit) { content() }
      @Composable fun FancyCard(title: String, style: TestStyle, content: @Composable () -> Unit) { content() }
      @Composable fun Clickable(onClick: () -> Unit) { }
      // (d) the `Button(onClick = fwd) { … }` shape: a forwarded event lambda + a content lambda.
      @Composable fun ButtonHost(onBack: () -> Unit) { EventButton(onClick = onBack) { Label("Go") } }
      // (d') a content callee mixing a live param, a stacked theme chain, AND the content lambda.
      @Composable fun CardHost(title: String) { FancyCard(title, TestTheme.typography.h2) { Label("In") } }
      // (d'') a content callee with a LITERAL other-arg — pins the const-pool order (arg consts first,
      //       the nested stream's const LAST).
      @Composable fun TitledCard(title: String, content: @Composable () -> Unit) { content() }
      @Composable fun TitledHost() { TitledCard("T") { Label("N") } }
      // a LEAF forwarded event lambda (no content) — flows as an opaque live param.
      @Composable fun LeafForwardHost(onClick: () -> Unit) { Clickable(onClick) }

      // ── OMITTED DEFAULTED ARGS (the `Text(text = text)` real-screen shape) ──
      @Composable fun DefaultedLeaf(text: String, suffix: String = "!", count: Int = 3) { }
      // all defaulted args omitted → sentinel pushes in their positions → the value-stack EXIT form.
      @Composable fun OmitAllHost() { DefaultedLeaf("hi") }
      // a MIDDLE defaulted arg omitted while a LATER one is named — the sentinel keeps positional arg order.
      @Composable fun OmitMidHost(name: String) { DefaultedLeaf(name, count = 9) }
      // an omitted-defaulted OTHER arg on a CONTENT callee (title omitted, content supplied).
      @Composable fun CardLike(title: String = "", content: @Composable () -> Unit) { content() }
      @Composable fun OmitOtherArgContentHost() { CardLike { Label("y") } }
      // an OMITTED defaulted CONTENT lambda → the sentinel rides the LEAF/stack form (no nested stream).
      @Composable fun OptionalContent(tag: String, content: @Composable () -> Unit = {}) { content() }
      @Composable fun OmitContentHost() { OptionalContent("t") }
      // the SAME callee with the content SUPPLIED keeps the existing nested path.
      @Composable fun SuppliedContentHost() { OptionalContent("t") { Label("x") } }
      // BAIL — an omitted NON-defaulted param (a vararg has no default) must still BAIL the call.
      @Composable fun VarargLeaf(vararg xs: Int) { }
      @Composable fun BailOmittedVararg() { VarargLeaf() }

      // ── BAIL (→ null; caller keeps the compiled baseline) ──
      // A composable `if` CONVERTS (op-29) — see OpStreamProducerComposableIfGoldenTest.
      // What still BAILs, and what this pins, is an `if` whose ARM holds an unsupported statement: the whole
      // body bails, never a truncated conditional.
      @Composable fun BailIfElse(cond: Boolean) { if (cond) plainHelper() else Label("b") }
      @Composable fun BailLoop() { for (i in 0 until 3) Label("x") }
      @Composable fun BailAssignment(sink: Sink) { sink.text = "x" }
      @Composable fun BailForeignCall() { plainHelper() }
      @Composable fun BailNonLiteralState(seed: Int) { remember { mutableStateOf(seed) } }
      @Composable fun BailVarDp(n: Int) { PadOnly(n.dp) } // `.dp` receiver is a non-const var → not a const → BAIL

      // ── BAILs — the documented residual unsound shapes stay out ──
      // (e) a CAPTURING event-lambda literal: the
      // data form reads the param itself (pinned below). op-19's capture push is pinned by
      // OpStreamProducerMakeLambdaGoldenTest's `CapturingClickHost`.
      @Composable fun BailEventLambdaLiteral(n: Int) { EventButton(onClick = { sideEffect(n) }) { Label("x") } }
      @Composable fun BailLeafLambdaLiteral(n: Int) { Clickable(onClick = { sideEffect(n) }) }
      // op-18 — a content lambda with ONE parameter (the item shape) now CONVERTS: the binder is the
      // nested stream's params[0] (the same lowered Function3 the scoped shape has).
      @Composable fun ItemHolder(content: @Composable (Int) -> Unit) { }
      @Composable fun ItemContentHost() { ItemHolder { _ -> Label("i") } }
      // MULTI-content with an ARITY-2+ slot — op-37 converts plain (shape 0) AND scoped (shape 1)
      // multi slots, but `ScopeT.(A) -> Unit` (arity 2) has no faithful encoding → still BAILs.
      class TwoSlotScope
      @Composable fun TwoSlots(top: @Composable () -> Unit, bottom: @Composable TwoSlotScope.(Int) -> Unit) { }
      @Composable fun BailTwoContent() { TwoSlots({ Label("t") }, { _ -> Label("b") }) }
      // a FORWARDED content param — no literal body at this site to convert into a nested stream.
      @Composable fun BailForwardedContent(content: @Composable () -> Unit) { Container(content) }
      // (2·D) a NON-UNIT-returning `@Composable` callee. The registrar's two admission gates
      // (`isEligibleThunk` / `isEligibleExternalExit`) categorically refuse a non-Unit `@Composable`, so an
      // EXIT id emitted for one can never be registered and the whole stream install-REJECTS on device —
      // silently stale. The producer now mirrors that Unit bar, so the caller BAILs to the warm restart.
      // Called in STATEMENT position with no args, so nothing else in the body can mask the gate: without the
      // Unit bar this converts to a bare `[OP_INVOKE_COMPOSABLE, <id>, 0]` against an id nothing registers.
      @Composable fun NonUnitComposable(): Int = 7
      @Composable fun BailNonUnitCallee() { NonUnitComposable() }
      // a CROSS-MODULE computed theme getter (classpath-resolved → getter body ABSENT → cannot inline; the
      // accessor EXIT covers it by INVOKING the accessor (zero-arg op-14), not by inlining a missing body).
      @Composable fun ExtColorsSink(v: com.skydoves.compose.hotswan.extstubs.ExtColors) { }
      @Composable fun BailExternalComputedGetter() {
        ExtColorsSink(com.skydoves.compose.hotswan.extstubs.ExternalTheme.colors)
      }
    """.trimIndent(),
  )

  @Test
  fun producer_supportedBodies_matchGoldenOpStreams() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("goldens"))
    assertTrue("compile failed: $messages", ok)

    // { Label("Hi from Label") } → [OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0], consts [S("Hi from Label")].
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0),
        listOf(Const.S("Hi from Label")),
        0,
      ),
      produced.getValue("LabelHost"),
    )

    // { remember { mutableStateOf(0) }; Label("x") } → [REMEMBER_STATE, 0, INVOKE, LABEL_ID, 1, 0].
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_REMEMBER_STATE, 0, OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0),
        listOf(Const.S("x")),
        0,
      ),
      produced.getValue("RememberThenLabelHost"),
    )

    // { Badge(5, true) } → [OP_INVOKE_COMPOSABLE, BADGE_ID, 2, 0, 1], consts [I(5), B(true)].
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE, BADGE_ID, 2, 0, 1),
        listOf(Const.I(5), Const.B(true)),
        0,
      ),
      produced.getValue("BadgeHost"),
    )

    // { Label("Hi"); Badge(5, true) } → two EXIT invokes sharing one const pool:
    // [INVOKE, LABEL_ID, 1, 0, INVOKE, BADGE_ID, 2, 1, 2], consts [S("Hi"), I(5), B(true)]. Proves the
    // per-arg const indices advance across statements (0 for "Hi", then 1,2 for Badge's Int/Boolean).
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0, OP_INVOKE_COMPOSABLE, BADGE_ID, 2, 1, 2),
        listOf(Const.S("Hi"), Const.I(5), Const.B(true)),
        0,
      ),
      produced.getValue("LabelThenBadgeHost"),
    )

    // { Container { Label("Nested") } } → [OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 0], consts
    // [Nested([OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0], [S("Nested")])].
    val expectedNested = OpStreamModel(
      intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0),
      listOf(Const.S("Nested")),
      0,
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 0),
        listOf(Const.Nested(expectedNested)),
        0,
      ),
      produced.getValue("ContainerHost"),
    )

    // The produced nested op-stream is byte-identical to the hand-written, slot-validated
    // `containerViaComposableOpStream` nested ops `intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0)`
    // (Interpreter.kt), so a produced stream lands the same slot sequence as a known-faithful one.
    val containerModel = produced.getValue("ContainerHost")!!
    val nestedOps = (containerModel.consts.single() as Const.Nested).stream.ops
    assertTrue(
      "produced nested ops ${nestedOps.toList()} must byte-match the hand-written containerViaComposableOpStream nested",
      nestedOps.contentEquals(intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0)),
    )
  }

  /**
   * Op 17, the non-Int `remember { mutableStateOf(<seed>) }` widening. Op 1 (`[1, initialInt]`) carries its
   * seed inline, so only an `Int` literal fits there. `[17, constIdx]` puts the seed in the const pool with the
   * same encodings as EXIT args (S/B/VC and the stable-`val` fold), while the Int literal keeps the
   * byte-identical `[1, <int>]` (pinned by `RememberThenLabelHost` in the main golden). Float/Long/Double seeds
   * ride their own FL/LN/DB const tags; only a Char seed still bails, never a mis-typed slot.
   */
  @Test
  fun producer_nonIntRememberSeeds_rideTheConstPool() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("rememberconst"))
    assertTrue("compile failed: $messages", ok)

    // { remember { mutableStateOf("seed") }; Label("x") } → [17, 0, INVOKE, LABEL_ID, 1, 1]: the seed
    // takes const 0, and the following statement's arg const index advances past it.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_REMEMBER_STATE_CONST, 0, OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 1),
        listOf(Const.S("seed"), Const.S("x")),
        0,
      ),
      produced.getValue("RememberStringHost"),
    )

    // { remember { mutableStateOf(true) } } → [17, 0], consts [B(true)].
    assertEquals(
      OpStreamModel(intArrayOf(OP_REMEMBER_STATE_CONST, 0), listOf(Const.B(true)), 0),
      produced.getValue("RememberBoolHost"),
    )

    // { remember { mutableStateOf(Color(0xFF1B1F3B)) } } → [17, 0], consts [VC_COLOR bits]: the same
    // value-class encoding EXIT args use; the device hydrates it to a real `Color` before install.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_REMEMBER_STATE_CONST, 0),
        listOf(Const.ValueClass(1, 0xFF1B1F3B)),
        0,
      ),
      produced.getValue("RememberColorHost"),
    )

    // { remember { mutableStateOf(AccentColor) } }: the stable-`val` fold reaches remember seeds too, giving
    // the same VC const as the inline literal (AccentColor = Color(0xFF1B1F3B)).
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_REMEMBER_STATE_CONST, 0),
        listOf(Const.ValueClass(1, 0xFF1B1F3B)),
        0,
      ),
      produced.getValue("RememberValColorHost"),
    )

    // Float/Long/Double literal seeds ride the const pool (FL/LN/DB) → `[17, 0]`, consts [F/L/D]; the
    // runtime op-17 seeding test covers the other end.
    assertEquals(
      OpStreamModel(intArrayOf(OP_REMEMBER_STATE_CONST, 0), listOf(Const.F(1.5f)), 0),
      produced.getValue("RememberFloatHost"),
    )
    assertEquals(
      OpStreamModel(intArrayOf(OP_REMEMBER_STATE_CONST, 0), listOf(Const.L(5L)), 0),
      produced.getValue("RememberLongHost"),
    )
    assertEquals(
      OpStreamModel(intArrayOf(OP_REMEMBER_STATE_CONST, 0), listOf(Const.D(2.25)), 0),
      produced.getValue("RememberDoubleHost"),
    )
  }

  /**
   * The live-param forward. An edited `@Composable` that passes its own incoming value param into a compiled
   * `@Composable` call must produce the value-stack shape the runtime interpreter executes
   * (`OP_LOAD_PARAM`/`OP_INVOKE_COMPOSABLE_STACK`, covered by `LiveParamTest`/`UiExitRenderTest`), not the
   * const-only `OP_INVOKE_COMPOSABLE`. Proves: (a) a bare `{ UiTextLike(name) }` forwards the live `name`
   * (source index 0) via the stack; (b) a mix `{ UiLabeled(7, name) }` interleaves a const load and a param
   * load; (c) the same callee via an all-literal call still uses the inline path with the same callee id (so
   * the value-stack id derivation matches the OP_INVOKE_COMPOSABLE path).
   */
  @Test
  fun producer_liveParamForwardBodies_matchValueStackGoldens() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("liveparam"))
    assertTrue("compile failed: $messages", ok)

    // { UiTextLike(name) } forwards the live `name` param (source index 0) into the EXIT via the value stack:
    // [OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, UITEXTLIKE_ID, 1], no consts, valueParamCount 1.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, UITEXTLIKE_ID, 1),
        emptyList(),
        1,
      ),
      produced.getValue("Demo"),
    )

    // { UiLabeled(7, name) }: literal 7 (OP_LOAD_CONST, const idx 0) + live `name` (2nd param, source idx 1):
    // [OP_LOAD_CONST, 0, OP_LOAD_PARAM, 1, OP_INVOKE_COMPOSABLE_STACK, UILABELED_ID, 2], consts [I(7)], count 2.
    // Proves the param source index (name = index 1, not 0) and the const/param interleave in arg order.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_CONST, 0, OP_LOAD_PARAM, 1, OP_INVOKE_COMPOSABLE_STACK, UILABELED_ID, 2),
        listOf(Const.I(7)),
        2,
      ),
      produced.getValue("DemoMixed"),
    )

    // The same callee (UiTextLike) via an all-literal call keeps the inline OP_INVOKE_COMPOSABLE with the same
    // UITEXTLIKE_ID (here at ops[1]), confirming the value-stack path (id at ops[3] above) derives the callee
    // id identically (`"<fqName>(<sig>)".hashCode()`).
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE, UITEXTLIKE_ID, 1, 0),
        listOf(Const.S("hi")),
        0,
      ),
      produced.getValue("DemoConst"),
    )
  }

  /**
   * Value-class const arg. An edited `@Composable` passing `Color(<ARGB Long literal>)` into a compiled
   * `@Composable` EXIT must capture the Color as a `Const.ValueClass(VC_COLOR, bits)` in the const pool.
   * Proves: (a) `Color(0xFF1B1F3B)`, a top-level factory `IrCall` rather than a ctor, is recognized;
   * (b) the full 32-bit ARGB `0xFF1B1F3B` (beyond Int range) is carried losslessly as the payload `Long`;
   * (c) mixed with a String literal it stays the all-literal `OP_INVOKE_COMPOSABLE` (both are consts);
   * (d) the value-class param type `androidx.compose.ui.graphics.Color` flows into `LEAF_ID` (the signature).
   */
  @Test
  fun producer_valueClassColorArg_matchesGolden() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("valueclass"))
    assertTrue("compile failed: $messages", ok)

    // { Leaf("x", Color(0xFF1B1F3B)) } → [OP_INVOKE_COMPOSABLE, LEAF_ID, 2, 0, 1],
    // consts [S("x"), ValueClass(VC_COLOR=1, 0xFF1B1F3B)], valueParamCount 0 (ColorLeafHost has no params).
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE, LEAF_ID, 2, 0, 1),
        listOf(Const.S("x"), Const.ValueClass(1, 0xFF1B1F3B)),
        0,
      ),
      produced.getValue("ColorLeafHost"),
    )

    // { Leaf("y", Color(0x1B1F3B)) }: the Color(Int) overload. The Int const (0x1B1F3B = 1777979) is widened
    // to the payload Long, so the same `Const.ValueClass(VC_COLOR, …)` pool entry results (kind-agnostic bits).
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE, LEAF_ID, 2, 0, 1),
        listOf(Const.S("y"), Const.ValueClass(1, 0x1B1F3B)),
        0,
      ),
      produced.getValue("ColorLeafIntHost"),
    )
  }

  /**
   * Dimension value-class const args (`.dp` / `.sp`). An edited `@Composable` passing `12.dp` / `44.sp`
   * (extension-property getter calls whose extension receiver is the numeric literal) into a compiled
   * `@Composable` EXIT must capture each as `Const.ValueClass(VC_DP|VC_SP, floatToRawIntBits(<Float>).toLong())`.
   * Proves: (a) `12.dp` / `44.sp` (`<get-dp>`/`<get-sp>` getter `IrCall`s, not ctors) are recognized by
   * property name + return-type fqName; (b) only the `Float` value bits are carried (not the packed
   * `Dp`/`TextUnit` `Long`): `12` widens to `12.0f`, `44` to `44.0f`; (c) a `Float` literal (`12.5f.dp`) is
   * carried verbatim as `12.5f`; (d) mixed with `Color` all stay the all-literal `OP_INVOKE_COMPOSABLE`
   * (every arg is a const); (e) the `Dp`/`TextUnit` param types flow into the funKey.
   */
  @Test
  fun producer_valueClassDpSpArg_matchesGolden() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("dimension"))
    assertTrue("compile failed: $messages", ok)

    // The golden payload bits = floatToRawIntBits(<Float>).toLong() (IEEE-754, platform-independent), pinned to
    // the exact JVM encoding so a producer-formula drift is caught (the goldens are not re-derived below).
    val dp12Bits = java.lang.Float.floatToRawIntBits(12.0f).toLong() // 1094713344L (0x41400000)
    val dp12_5Bits = java.lang.Float.floatToRawIntBits(12.5f).toLong() // 1095237632L (0x41480000)
    val sp44Bits = java.lang.Float.floatToRawIntBits(44.0f).toLong() // 1110441984L (0x42300000)
    assertEquals("12.0f raw int bits", 1094713344L, dp12Bits)
    assertEquals("12.5f raw int bits", 1095237632L, dp12_5Bits)
    assertEquals("44.0f raw int bits", 1110441984L, sp44Bits)

    // { Styled(12.dp, 44.sp, Color(0xFF1B1F3B)) } → all-literal EXIT (every arg is a const):
    // [OP_INVOKE_COMPOSABLE, STYLED_ID, 3, 0, 1, 2], consts
    // [ValueClass(VC_DP=2, bits(12.0f)), ValueClass(VC_SP=3, bits(44.0f)), ValueClass(VC_COLOR=1, 0xFF1B1F3B)].
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE, STYLED_ID, 3, 0, 1, 2),
        listOf(
          Const.ValueClass(2, dp12Bits),
          Const.ValueClass(3, sp44Bits),
          Const.ValueClass(1, 0xFF1B1F3B),
        ),
        0,
      ),
      produced.getValue("DimHost"),
    )

    // { PadOnly(12.5f.dp) }: a Float literal is carried verbatim (12.5f, not widened): [OP_INVOKE_COMPOSABLE,
    // PADONLY_ID, 1, 0], consts [ValueClass(VC_DP=2, bits(12.5f))].
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE, PADONLY_ID, 1, 0),
        listOf(Const.ValueClass(2, dp12_5Bits)),
        0,
      ),
      produced.getValue("FloatDpHost"),
    )
  }

  /**
   * A `Double`-literal receiver on `.dp` / `.sp`. An unsuffixed decimal is a `Double` in Kotlin, so
   * `1.5.dp` / `0.4.sp` bind androidx's `Double.dp` / `Double.sp` overloads, a common shape for sub-unit
   * letter spacing and hairline borders. Without the `Double` arm, `dimensionConst` returns null, no other
   * classifier accepts an extension-property getter, and the whole enclosing composable bails.
   *
   * Proves: (a) a `Double` receiver folds; (b) it narrows through `.toFloat()`, the same narrowing androidx's
   * own `Double.dp`/`Double.sp` getters perform, so the const is bit-identical to the compiled baseline;
   * (c) the wire encoding is unchanged (plain `Float` value bits, no new kindTag, no packed `TextUnit`).
   *
   * Removing the `is Double -> v.toFloat()` branch in `OpStreamProducer.dimensionConst` drops `DoubleDimHost`
   * from `produced`, so `getValue` throws.
   */
  @Test
  fun producer_doubleLiteralDpSpArg_matchesGolden() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("dimension-double"))
    assertTrue("compile failed: $messages", ok)

    // The goldens are the bits of the narrowed Float, pinned literally so a "carry the Double bits instead"
    // drift (which would hydrate to a garbage dimension on device) is caught here.
    val dp1_5Bits = java.lang.Float.floatToRawIntBits(1.5f).toLong()
    val sp0_4Bits = java.lang.Float.floatToRawIntBits(0.4f).toLong()
    assertEquals("1.5f raw int bits", 1069547520L, dp1_5Bits)
    assertEquals("0.4f raw int bits", 1053609165L, sp0_4Bits)
    // `(1.5).toFloat()` and `(0.4).toFloat()` are exactly these; androidx narrows the same way.
    assertEquals("1.5 narrows to 1.5f", dp1_5Bits, java.lang.Float.floatToRawIntBits((1.5).toFloat()).toLong())
    assertEquals("0.4 narrows to 0.4f", sp0_4Bits, java.lang.Float.floatToRawIntBits((0.4).toFloat()).toLong())

    // { Styled(1.5.dp, 0.4.sp, Color(0xFF1B1F3B)) } → the same all-literal EXIT shape the Int/Float goldens
    // pin: the Double receiver changes only which overload resolves, never the emitted vocabulary.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE, STYLED_ID, 3, 0, 1, 2),
        listOf(
          Const.ValueClass(2, dp1_5Bits),
          Const.ValueClass(3, sp0_4Bits),
          Const.ValueClass(1, 0xFF1B1F3B),
        ),
        0,
      ),
      produced.getValue("DoubleDimHost"),
    )
  }

  /**
   * Stable-immutable `val` const-fold. An edited `@Composable` passing a top-level / `object` immutable `val`
   * (a stable palette/token reference) into a compiled `@Composable` EXIT must fold that `val` to the same
   * const its initializer would produce inline. Proves: (a) a top-level `val AccentColor = Color(0xFF1B1F3B)`
   * folds byte-identically to the inline `ColorLeafHost` VC_COLOR const; (b) a `val` → `val` chain
   * (`AliasColor = AccentColor`) folds transitively; (c) an `object`-member `val` (`Palette.brand`) folds;
   * (d) a folded `Dp` `val` mixes with an inline `sp` + a folded `Color` `val`. The bail side (a `var`, a
   * non-representable `val` like a Shape) is covered by [producer_unsupportedBodies_bailToNull].
   */
  @Test
  fun producer_stableValConstFold_matchesGolden() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("valfold"))
    assertTrue("compile failed: $messages", ok)

    // { Leaf("x", AccentColor) }: AccentColor = Color(0xFF1B1F3B) folds to the same VC_COLOR const as the
    // inline ColorLeafHost: [OP_INVOKE_COMPOSABLE, LEAF_ID, 2, 0, 1], consts [S("x"), ValueClass(1, 0xFF1B1F3B)].
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE, LEAF_ID, 2, 0, 1),
        listOf(Const.S("x"), Const.ValueClass(1, 0xFF1B1F3B)),
        0,
      ),
      produced.getValue("ValColorHost"),
    )

    // { Leaf("y", AliasColor) }: AliasColor = AccentColor folds transitively to the same VC_COLOR const.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE, LEAF_ID, 2, 0, 1),
        listOf(Const.S("y"), Const.ValueClass(1, 0xFF1B1F3B)),
        0,
      ),
      produced.getValue("ValChainHost"),
    )

    // { Leaf("z", Palette.brand) }: an object-member `val` = Color(0xFFC202D7) folds to VC_COLOR.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE, LEAF_ID, 2, 0, 1),
        listOf(Const.S("z"), Const.ValueClass(1, 0xFFC202D7)),
        0,
      ),
      produced.getValue("ObjValColorHost"),
    )

    // { Styled(CornerPad, 44.sp, AccentColor) }: CornerPad = 8.dp folds to VC_DP bits(8.0f), the inline 44.sp
    // to VC_SP bits(44.0f), AccentColor to VC_COLOR: all-const EXIT [OP_INVOKE_COMPOSABLE, STYLED_ID, 3, 0, 1, 2].
    val dp8Bits = java.lang.Float.floatToRawIntBits(8.0f).toLong()
    val sp44Bits = java.lang.Float.floatToRawIntBits(44.0f).toLong()
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE, STYLED_ID, 3, 0, 1, 2),
        listOf(
          Const.ValueClass(2, dp8Bits),
          Const.ValueClass(3, sp44Bits),
          Const.ValueClass(1, 0xFF1B1F3B),
        ),
        0,
      ),
      produced.getValue("ValDimHost"),
    )
  }

  /**
   * Theme-token read chains (`OP_CONSUME_COMPOSITION_LOCAL`/`OP_INVOKE_GETTER`). Proves:
   * (a) the `Text(text, style = AppTheme.typography.h2)` shape (a live param + a computed-getter inline + one
   * getter hop) emits `[OP_LOAD_PARAM, 0, 10, localId, 11, getterId, 9, id, 2]` with the ids matching the
   * contract hashCode formulas (asserted per slot and by full-model equality); (b) a direct
   * `SomeLocal.current` read and the one-level computed-getter inline of the same local emit the identical
   * consume (`TestTheme.colors` ≡ `LocalTestColors.current`); (c-positive) a 4-hop getter chain (the cap)
   * still converts, each hop id keyed by its declaring class. The consumed/getter-produced values flow
   * opaque (no const-pool entries; `consts` stays empty unless a literal is present).
   */
  @Test
  fun producer_themeTokenChains_matchGoldensAndContractIdFormulas() {
    // Print the contract-formula ids for cross-checking against the runtime registries.
    println("[theme] localId(\"com.skydoves.compose.hotswan.reload.LocalTestTypography\") = $LOCAL_TEST_TYPOGRAPHY_ID")
    println("[theme] getterId(\"com.skydoves.compose.hotswan.reload.TestTypography.h2\") = $GETTER_TYPOGRAPHY_H2_ID")
    println(
      "[theme] app localId(\"com.example.app.ui.theme.LocalColors\") = " +
        "com.example.app.ui.theme.LocalColors".hashCode(),
    )
    println(
      "[theme] app getterId(\"com.example.app.ui.theme.Colors.primaryText\") = " +
        "com.example.app.ui.theme.Colors.primaryText".hashCode(),
    )

    val (ok, messages, produced) = compileAndProduce(freshWorkDir("themechain"))
    assertTrue("compile failed: $messages", ok)

    // (a) { ThemedText(text, TestTheme.typography.h2) } → push the live param, consume LocalTestTypography,
    // hop `.h2`, stack-invoke with 2 args. No consts (the TextStyle-like value is opaque on the stack).
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0,
          OP_CONSUME_COMPOSITION_LOCAL, LOCAL_TEST_TYPOGRAPHY_ID,
          OP_INVOKE_GETTER, GETTER_TYPOGRAPHY_H2_ID,
          OP_INVOKE_COMPOSABLE_STACK, THEMED_TEXT_ID, 2,
        ),
        emptyList(),
        1,
      ),
      produced.getValue("ThemeChainHost"),
    )
    // Per-slot id assertions: the operands are exactly the contract hashCode formulas.
    val chainOps = produced.getValue("ThemeChainHost")!!.ops
    assertEquals(OP_CONSUME_COMPOSITION_LOCAL, chainOps[2])
    assertEquals("com.skydoves.compose.hotswan.reload.LocalTestTypography".hashCode(), chainOps[3])
    assertEquals(OP_INVOKE_GETTER, chainOps[4])
    assertEquals("com.skydoves.compose.hotswan.reload.TestTypography.h2".hashCode(), chainOps[5])

    // (b) Direct `.current` and the computed-getter inline of the same local → identical models.
    val directExpected = OpStreamModel(
      intArrayOf(
        OP_CONSUME_COMPOSITION_LOCAL,
        LOCAL_TEST_COLORS_ID,
        OP_INVOKE_COMPOSABLE_STACK,
        COLORS_SINK_ID,
        1,
      ),
      emptyList(),
      0,
    )
    assertEquals(directExpected, produced.getValue("DirectCurrentHost"))
    assertEquals(directExpected, produced.getValue("InlinedGetterHost"))

    // (c-positive) a 4-hop chain (== MAX_GETTER_CHAIN_HOPS) converts; each hop keyed by its declaring class.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_CONSUME_COMPOSITION_LOCAL, LOCAL_DEEP_ID,
          OP_INVOKE_GETTER, GETTER_DEEP_A_B_ID,
          OP_INVOKE_GETTER, GETTER_DEEP_B_C_ID,
          OP_INVOKE_GETTER, GETTER_DEEP_C_D_ID,
          OP_INVOKE_GETTER, GETTER_DEEP_D_E_ID,
          OP_INVOKE_COMPOSABLE_STACK, DEEP_SINK4_ID, 1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("ChainDepth4Host"),
    )
  }

  /**
   * Multi-param content path + forwarded event lambdas. Proves: (d) the `Button(onClick = fwd) { … }` shape
   * converts: the non-content arg is pushed (`OP_LOAD_PARAM`) before the unchanged
   * `[OP_INVOKE_COMPOSABLE_CONTENT, id, nestedIdx]` terminator, and the content lambda still nests via
   * `Const.Nested`; (d') a content callee mixing a live param and a stacked theme chain pushes both in
   * source-param order; (leaf) a forwarded plain function-typed param with no content flows as an opaque live
   * param through the value-stack EXIT (the `argSource` param branch has no type filter). The bail side
   * (lambda literals, item lambdas, two content slots, forwarded content) is in
   * [producer_unsupportedBodies_bailToNull].
   */
  @Test
  fun producer_multiParamContentAndForwardedEventLambdas_matchGoldens() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("content"))
    assertTrue("compile failed: $messages", ok)

    // (d) { EventButton(onClick = onBack) { Label("Go") } } → [OP_LOAD_PARAM, 0, CONTENT, EVENT_BUTTON_ID, 0],
    // consts [Nested([INVOKE, LABEL_ID, 1, 0], [S("Go")])], valueParamCount 1. The content id lowers the
    // `@Composable ()->Unit` to kotlin.Function2 while the plain onClick stays kotlin.Function0.
    // The nested count is the enclosing frame's arity (1), not 0: an arity-0 content sub-stream shares the
    // enclosing `params` array, which the runtime threads (`runOps(nested, params, c2)`) and
    // `validateOpStream` bounds by the same `valueParamCount`. The field is wire-inert (the runtime
    // `OpStream` has no such field; `OpStreamReloadCodec` treats a nested stream's count as decorative).
    val nestedGo = OpStreamModel(
      intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0),
      listOf(Const.S("Go")),
      1,
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_CONTENT, EVENT_BUTTON_ID, 0),
        listOf(Const.Nested(nestedGo)),
        1,
      ),
      produced.getValue("ButtonHost"),
    )

    // (d') { FancyCard(title, TestTheme.typography.h2) { Label("In") } } → live param + stacked theme chain
    // pushed in source-param order, then the content terminator; const pool = [Nested] only (opaque style).
    val nestedIn = OpStreamModel(
      intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0),
      listOf(Const.S("In")),
      1, // the enclosing frame's arity, see `nestedGo` above
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0,
          OP_CONSUME_COMPOSITION_LOCAL, LOCAL_TEST_TYPOGRAPHY_ID,
          OP_INVOKE_GETTER, GETTER_TYPOGRAPHY_H2_ID,
          OP_INVOKE_COMPOSABLE_CONTENT, FANCY_CARD_ID, 0,
        ),
        listOf(Const.Nested(nestedIn)),
        1,
      ),
      produced.getValue("CardHost"),
    )

    // (d'') { TitledCard("T") { Label("N") } }: a literal other-arg on a content callee. The literal's const is
    // pushed first (index 0), the nested stream's const comes last (index 1), the pinned pool order.
    val nestedN = OpStreamModel(
      intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0),
      listOf(Const.S("N")),
      0,
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_CONTENT, TITLED_CARD_ID, 1),
        listOf(Const.S("T"), Const.Nested(nestedN)),
        0,
      ),
      produced.getValue("TitledHost"),
    )

    // (leaf forward) { Clickable(onClick) } → the function-typed live param forwards opaque:
    // [OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, CLICKABLE_ID, 1], no consts.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, CLICKABLE_ID, 1),
        emptyList(),
        1,
      ),
      produced.getValue("LeafForwardHost"),
    )
  }

  /**
   * Omitted defaulted args → the sentinel push (`[12]`). Call sites commonly omit defaulted params
   * (`Text(text = text, style = …)` omits `modifier`/`color`); without the sentinel the whole body would bail.
   * Proves: (a) every omitted-defaulted slot emits a bare `OP_PUSH_DEFAULT_OMITTED` in its positional arg
   * order and the call takes the value-stack EXIT form (a sentinel is not a literal, so the all-literal
   * encoding cannot fire); (b) a middle omitted slot between a live param and a named later arg keeps
   * positional order; (c) an omitted-defaulted other arg on a content callee pushes the sentinel before the
   * unchanged content terminator; (d) an omitted defaulted content lambda rides the leaf/stack form (sentinel
   * in the content position, no nested const) while the same callee with content supplied keeps the nested
   * path; (e) an omitted non-defaulted param (vararg) still bails.
   */
  @Test
  fun producer_omittedDefaultedArgs_emitSentinelPushes() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("omitdefault"))
    assertTrue("compile failed: $messages", ok)

    // (a) { DefaultedLeaf("hi") }: suffix + count omitted → [LOAD_CONST 0, 12, 12, STACK, id, 3].
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_CONST,
          0,
          OP_PUSH_DEFAULT_OMITTED,
          OP_PUSH_DEFAULT_OMITTED,
          OP_INVOKE_COMPOSABLE_STACK,
          DEFAULTED_LEAF_ID,
          3,
        ),
        listOf(Const.S("hi")),
        0,
      ),
      produced.getValue("OmitAllHost"),
    )

    // (b) { DefaultedLeaf(name, count = 9) }: live param, omitted middle (suffix), named count:
    // [LOAD_PARAM 0, 12, LOAD_CONST 0, STACK, id, 3], consts [I(9)], valueParamCount 1.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM,
          0,
          OP_PUSH_DEFAULT_OMITTED,
          OP_LOAD_CONST,
          0,
          OP_INVOKE_COMPOSABLE_STACK,
          DEFAULTED_LEAF_ID,
          3,
        ),
        listOf(Const.I(9)),
        1,
      ),
      produced.getValue("OmitMidHost"),
    )

    // (c) { CardLike { Label("y") } }: title omitted on a content callee. The sentinel is pushed before the
    // unchanged content terminator; const pool = [Nested] only.
    val nestedY = OpStreamModel(
      intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0),
      listOf(Const.S("y")),
      0,
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_PUSH_DEFAULT_OMITTED, OP_INVOKE_COMPOSABLE_CONTENT, CARD_LIKE_ID, 0),
        listOf(Const.Nested(nestedY)),
        0,
      ),
      produced.getValue("OmitOtherArgContentHost"),
    )

    // (d) { OptionalContent("t") }: the omitted defaulted content lambda rides the leaf/stack form with the
    // sentinel in the content position (arg order = source-param order): [LOAD_CONST 0, 12, STACK, id, 2].
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_CONST, 0, OP_PUSH_DEFAULT_OMITTED, OP_INVOKE_COMPOSABLE_STACK, OPTIONAL_CONTENT_ID, 2),
        listOf(Const.S("t")),
        0,
      ),
      produced.getValue("OmitContentHost"),
    )

    // (d) The same callee with content supplied keeps the nested path.
    val nestedX = OpStreamModel(
      intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0),
      listOf(Const.S("x")),
      0,
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_CONTENT, OPTIONAL_CONTENT_ID, 1),
        listOf(Const.S("t"), Const.Nested(nestedX)),
        0,
      ),
      produced.getValue("SuppliedContentHost"),
    )

    // (e) An omitted non-defaulted param (vararg, no default value) must still bail the whole body.
    assertTrue("BailOmittedVararg should have been seen", produced.containsKey("BailOmittedVararg"))
    assertNull("an omitted NON-defaulted param must BAIL", produced["BailOmittedVararg"])
  }

  @Test
  fun producer_unsupportedBodies_bailToNull() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("bail"))
    assertTrue("compile failed: $messages", ok)

    for (fn in listOf(
      "BailIfElse", // an `if` whose arm is unsupported (a foreign call) → the whole body bails
      "BailAssignment", // side-effect assignment (sink.text = "x")
      "BailForeignCall", // call to a non-@Composable function
      "BailNonLiteralState", // remember { mutableStateOf(<non-literal>) }
      "BailVarDp", // `.dp` on a non-const receiver (n.dp) → not a value-class const → bail
      "BailVarColor", // a `var`-backed arg (MutableTint) → not a stable const → bail
      "BailTwoContent", // an arity-2+ slot among the multi contents → bail (plain+scoped convert via op-37)
      "BailForwardedContent", // a forwarded content param (no literal body at this site) → bail
      // A non-Unit @Composable callee: the registrar refuses to register one, so an EXIT id for it is dead on
      // arrival and the stream install rejects. Mirrors `isEligibleExternalExit`'s Unit bar.
      "BailNonUnitCallee",
    )) {
      assertTrue("$fn should have been seen by the producer", produced.containsKey(fn))
      assertNull("$fn is unsupported → must BAIL (null), saw ${produced[fn]}", produced[fn])
    }

    // The two `@Composable` computed-getter shapes convert: `BailThemeTokenGetter` (same-module, body not a
    // `.current` read) and `BailExternalComputedGetter` (cross-module, no body at all). Requiring the getter's
    // IR body would leave every `MaterialTheme.colorScheme`-style read uncoverable when the design system lives
    // in its own Gradle module. `composableSingletonGetterOps` encodes the read as a zero-arg op-14 value EXIT
    // that invokes the real accessor with the block's live composer, so no body is required and nothing is
    // baked. Pinned in full by `OpStreamProducerCrossModuleThemeGoldenTest`; this only asserts they convert
    // with the zero-arg op-14 shape.
    // A cross-module `val` is never folded: it is read live through its accessor (`[13, "<pkg>.<name>()", 0]`),
    // so the only const is the label. A K1 compile re-parented the accessor under its JVM file facade, which
    // made this bail; K2, like a Kotlin/Native klib, keeps the package fragment the singleton read admits.
    val externalAccentId = "androidx.compose.ui.graphics.ExternalAccent()".hashCode()
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_REGISTERED, externalAccentId, 0, OP_INVOKE_COMPOSABLE_STACK, LEAF_ID, 2),
        listOf(Const.S("e")),
        0,
      ),
      produced["BailExternalVal"],
    )

    for (fn in listOf("BailThemeTokenGetter", "BailExternalComputedGetter")) {
      val model = produced[fn]
      assertNotNull("$fn must now CONVERT — a `@Composable` singleton getter is a zero-arg op-14 EXIT", model)
      assertTrue(
        "$fn must carry `[OP_INVOKE_COMPOSABLE_VALUE, <id>, 0]`; ops were ${model!!.ops.toList()}",
        model.ops.toList().windowed(3).any { it[0] == OP_INVOKE_COMPOSABLE_VALUE && it[2] == 0 },
      )
    }

    // A `for` over `0 until 3`: the range is a registered call and the loop rides op-30, with no group because
    // nothing follows it.
    assertEquals(
      OpStreamModel(
        intArrayOf(7, 0, 7, 1, OP_INVOKE_REGISTERED, "kotlin.ranges.until(kotlin.Int,kotlin.Int)".hashCode(), 2, 30, 0, 2, 0, -1),
        listOf(
          Const.I(0),
          Const.I(3),
          Const.Nested(OpStreamModel(intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0), listOf(Const.S("x")), 0)),
        ),
        0,
      ),
      produced["BailLoop"],
    )

    // Capturing lambdas ride the data form: `onClick = { sideEffect(n) }` closes over the enclosing param `n`,
    // which the body pushes (`OP_LOAD_PARAM 0`) as the lambda's capture 0, so an edit to the lambda's body
    // re-encodes as data instead of moving op-19's fingerprint.
    val sideEffectId = "com.skydoves.compose.hotswan.reload.sideEffect(kotlin.Int)".hashCode()
    val sideEffectData = Const.Nested(
      OpStreamModel(intArrayOf(8, 0, OP_INVOKE_REGISTERED, sideEffectId, 1, 44), emptyList(), 1),
    )
    val eventButtonId =
      "com.skydoves.compose.hotswan.reload.EventButton(kotlin.Function0,kotlin.Function2)".hashCode()
    assertEquals(
      OpStreamModel(
        intArrayOf(8, 0, 47, 0, 0, 1, 6, eventButtonId, 1),
        listOf(
          sideEffectData,
          Const.Nested(OpStreamModel(intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0), listOf(Const.S("x")), 1)),
        ),
        1,
      ),
      produced["BailEventLambdaLiteral"],
    )
    val clickableId = "com.skydoves.compose.hotswan.reload.Clickable(kotlin.Function0)".hashCode()
    assertEquals(
      OpStreamModel(intArrayOf(8, 0, 47, 0, 0, 1, 9, clickableId, 1), listOf(sideEffectData), 1),
      produced["BailLeafLambdaLiteral"],
    )

    // Item content: a single-param content lambda rides `OP_INVOKE_COMPOSABLE_CONTENT_SCOPED` with the item
    // binder as the nested stream's params[0] (the unused binder still occupies the space, vpc = 1). The
    // scoped/receiver form and the nested-shift contract are pinned in `OpStreamProducerScopedContentGoldenTest`.
    assertEquals(
      OpStreamModel(
        intArrayOf(18, "com.skydoves.compose.hotswan.reload.ItemHolder(kotlin.Function3)".hashCode(), 0),
        listOf(
          Const.Nested(
            OpStreamModel(intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0), listOf(Const.S("i")), 1),
          ),
        ),
        0,
      ),
      produced.getValue("ItemContentHost"),
    )

    // A stable top-level `val` of a non-value class (`BoxVal`) rides the zero-arg registered singleton read
    // `[13, hash("…BoxVal()"), 0]`; the registrar registers `{ _ -> BoxVal }` under the same id, so the read
    // re-executes live each recompose (no baking, no staleness).
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_REGISTERED,
          BOX_VAL_SINGLETON_ID,
          0,
          OP_INVOKE_COMPOSABLE_STACK,
          BOXED_ID,
          1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("BailBoxVal"),
    )

    // A 5-hop chain: the outermost hop (`.leaf`) rides the generalized member-getter classifier (receiver = the
    // in-cap 4-hop CompositionLocal chain), so the whole read converts: 1 consume + 5 live getter hops, ids per
    // the `"<class>.<prop>"` formula.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_CONSUME_COMPOSITION_LOCAL, LOCAL_DEEP_ID,
          OP_INVOKE_GETTER, GETTER_DEEP_A_B_ID,
          OP_INVOKE_GETTER, GETTER_DEEP_B_C_ID,
          OP_INVOKE_GETTER, GETTER_DEEP_C_D_ID,
          OP_INVOKE_GETTER, GETTER_DEEP_D_E_ID,
          OP_INVOKE_GETTER, GETTER_DEEP_E_LEAF_ID,
          OP_INVOKE_COMPOSABLE_STACK, DEEP_SINK5_ID, 1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("BailChainDepth5"),
    )
  }

  // In-process K2 (FIR) JVM compiler, like PreInProcessCompiler, but registers a read-only extension that runs
  // `OpStreamProducer.bodyToOpStream` over every top-level function (before Compose lowering: no Compose
  // plugin registered) and records name → produced model (or null on bail).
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
    val disposable = Disposer.newDisposable("OpStreamProducerGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-producer-test-module")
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
      configuration.registerIrExtensionsForTest(ProducerCaptureExtension(produced))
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
private class ProducerCaptureExtension(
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
