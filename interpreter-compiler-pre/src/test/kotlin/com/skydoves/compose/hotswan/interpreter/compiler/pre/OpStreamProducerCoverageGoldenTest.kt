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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Golden tests for the [OpStreamProducer] coverage extensions:
 *  - auto-registered pure factory calls: an object-member factory (`Arrangement.spacedBy(8.dp)`),
 *    a receiverless generic top-level factory (`tween(200)`: type param in return position only, trailing
 *    defaults shortened), a return-class-`@Immutable` factory (`RoundedCornerShape`-like), stdlib
 *    arithmetic (`Int.plus`);
 *  - singleton token reads as zero-arg op-13 (`"<owner>()"`, the `Modifier.Companion()` formula
 *    generalized): an object push (the spacedBy receiver), an enum-entry push, a classpath companion `val`
 *    (`Alignment.Companion.CenterVertically`), a module-local top-level `val`;
 *  - op-11 member-getter hops off any stackable root: a param (`ui.title`), a chained hop
 *    (`ui.speaker.name`), a stored local, a factory result; the consecutive-hop cap and the `var`-property
 *    mirror bail are pinned negative;
 *  - mid-omitted defaulted args of a registered call: the sentinel `[12]` in position (receiverless
 *    `tween(easing = …)` masks two leading defaults) and the parity-cap bail (> 4 defaulted).
 * Ids are pinned against the verbatim contract strings (the registrar derives the same ints from the same
 * declarations). Same in-process K2 harness as the other goldens.
 */
class OpStreamProducerCoverageGoldenTest {

  // Opcodes: the exact runtime ints (a drift in either half breaks these goldens).
  private val OP_LOAD_CONST = 7
  private val OP_LOAD_PARAM = 8
  private val OP_INVOKE_COMPOSABLE_STACK = 9
  private val OP_INVOKE_GETTER = 11
  private val OP_INVOKE_COMPOSABLE_VALUE = 14
  private val OP_PUSH_DEFAULT_OMITTED = 12
  private val OP_INVOKE_REGISTERED = 13
  private val OP_STORE_LOCAL = 15
  private val OP_LOAD_LOCAL = 16
  private val OP_BUILD_LIST = 35

  // Registered-factory contract ids (declared signature; a member fqName carries the class; the
  // dispatch receiver is pushed as args[0] but is not in the signature; receiverless = no leading type).
  private val ARRANGEMENT_OBJECT_ID = "androidx.compose.foundation.layout.Arrangement()".hashCode()
  private val SPACED_BY_ID =
    "androidx.compose.foundation.layout.Arrangement.spacedBy(androidx.compose.ui.unit.Dp)".hashCode()
  private val TWEEN_ID =
    (
      "androidx.compose.animation.core.tween(kotlin.Int,kotlin.Int," +
        "androidx.compose.animation.core.Easing)"
      ).hashCode()
  private val MK_SESSION_ID = "com.skydoves.compose.hotswan.reload.mkSession()".hashCode()
  private val MK_SHAPE_ID = "com.skydoves.compose.hotswan.reload.mkShape(kotlin.Int)".hashCode()

  // The contract int for the `RoundedCornerShape(4.dp)` shape (supertype-walk admission).
  private val ROUNDED_CORNER_SHAPE_ID =
    "androidx.compose.foundation.shape.RoundedCornerShape(androidx.compose.ui.unit.Dp)".hashCode()

  // Omitted-slot-keyed ids, the plain contract string + `"@"` + the ascending indices of every
  // omitted source value param (mid and trailing). One id names one exact call shape, so the registrar
  // answers with one static call instead of the sentinel ladder's 2^k omission subsets.
  // `SPEC5_OMIT_ACDE_ID` is the shared cross-module golden: `:interpreter-compiler` pins the identical literal
  // in `OmittedSlotIdOracle` and asserts its registrar registers exactly it for the same declaration
  // and call shape, so a drift in either half breaks both suites.
  private val SPEC5_CONTRACT = OmittedSlotIdMirror.GOLDEN_CONTRACT
  private val SPEC5_OMIT_ABCD_ID = "$SPEC5_CONTRACT@0,1,2,3".hashCode()
  private val SPEC5_OMIT_ACDE_ID = OmittedSlotIdMirror.GOLDEN_ID

  // Zero-arg singleton-read ids (`"<owner fq>[.<name>]()"`).
  private val ALIGN_CENTER_VERTICALLY_ID =
    "androidx.compose.ui.Alignment.Companion.CenterVertically()".hashCode()
  private val KIND_FAST_ID = "com.skydoves.compose.hotswan.reload.KindLike.Fast()".hashCode()
  private val LINEAR_LIKE_OBJECT_ID = "com.skydoves.compose.hotswan.reload.LinearLike()".hashCode()
  private val TOKEN_SHAPE_VAL_ID = "com.skydoves.compose.hotswan.reload.TokenShape()".hashCode()

  // Getter-registry ids (`"<declaring class fq>.<prop>"`, the theme-getter formula).
  private val GETTER_UI_TITLE_ID = "com.skydoves.compose.hotswan.reload.SessionUi.title".hashCode()
  private val GETTER_UI_SPEAKER_ID = "com.skydoves.compose.hotswan.reload.SessionUi.speaker".hashCode()
  private val GETTER_SPEAKER_NAME_ID = "com.skydoves.compose.hotswan.reload.Speaker.name".hashCode()

  // Getter hops, extension form: the id anchors on the receiver type (`"<receiver class fq>.<prop>"`), because a
  // top-level extension `val` has no declaring class to anchor on. Same registry, same formula, same
  // `{ recv -> (recv as C).prop }` invoker as the member form.
  private val EXT_GETTER_STAR_ID = "com.skydoves.compose.hotswan.reload.IconPack.Filled.Star".hashCode()
  private val ICON_PACK_FILLED_OBJECT_ID = "com.skydoves.compose.hotswan.reload.IconPack.Filled()".hashCode()
  private val ICON_PACK_DEFAULT_VAL_ID = "com.skydoves.compose.hotswan.reload.IconPack.Default()".hashCode()

  // Resource value-EXIT ids (receiver-only: the single value param plays the receiver role) and the
  // `Res.string.*` / `Res.drawable.*` accessor zero-arg ids (`"<receiver object fq>.<name>()"`).
  private val STRING_RESOURCE_EXIT_ID =
    "org.jetbrains.compose.resources.stringResource(org.jetbrains.compose.resources.StringResource)".hashCode()
  private val PAINTER_RESOURCE_EXIT_ID =
    "org.jetbrains.compose.resources.painterResource(org.jetbrains.compose.resources.DrawableResource)".hashCode()
  private val RES_STRING_HELLO_ID = "com.skydoves.compose.hotswan.reload.Res.string.hello()".hashCode()
  private val RES_DRAWABLE_LOGO_ID = "com.skydoves.compose.hotswan.reload.Res.drawable.logo()".hashCode()

  // EXIT-target ids: the `"<fqName>(<sig>)".hashCode()` formula.
  private val UI_TEXT_ID = "com.skydoves.compose.hotswan.reload.UiText(kotlin.String)".hashCode()

  /** The formatArgs overload's arg-carrying value EXIT: its declared signature, nothing omitted. */
  private val STRING_RESOURCE_FORMAT_ARGS_ID =
    "org.jetbrains.compose.resources.stringResource(org.jetbrains.compose.resources.StringResource,kotlin.Array)".hashCode()
  private val PAINTER_SINK_ID =
    "com.skydoves.compose.hotswan.reload.PainterSink(org.jetbrains.compose.resources.Painter)".hashCode()
  private val ROW_LIKE_ID =
    (
      "com.skydoves.compose.hotswan.reload.RowLike(" +
        "androidx.compose.foundation.layout.Arrangement.HorizontalOrVertical)"
      ).hashCode()
  private val SPEC_SINK_ID =
    "com.skydoves.compose.hotswan.reload.SpecSink(androidx.compose.animation.core.TweenSpec)".hashCode()
  private val ALIGN_SINK_ID =
    "com.skydoves.compose.hotswan.reload.AlignSink(androidx.compose.ui.Alignment.Vertical)".hashCode()
  private val KIND_SINK_ID =
    "com.skydoves.compose.hotswan.reload.KindSink(com.skydoves.compose.hotswan.reload.KindLike)".hashCode()
  private val SHAPE_SINK_ID =
    "com.skydoves.compose.hotswan.reload.ShapeSink(com.skydoves.compose.hotswan.reload.ShapeLike)".hashCode()
  private val CORNER_SINK_ID =
    "com.skydoves.compose.hotswan.reload.CornerSink(androidx.compose.foundation.shape.RoundedCornerShape)".hashCode()

  // Ctor ids. The contract string carries every declared param whatever the call omits, so a short call
  // reuses the same registration instead of opening a second id space; the registrar's `autoCtorEntry`
  // derives it from the same full list.
  private val STYLE_CTOR_ID =
    "com.skydoves.compose.hotswan.reload.Style.<init>(kotlin.Int,kotlin.Int,kotlin.Int)".hashCode()
  private val WIDE_CTOR_ID =
    (
      "com.skydoves.compose.hotswan.reload.Wide.<init>(" +
        "kotlin.Int,kotlin.Int,kotlin.Int,kotlin.Int,kotlin.Int)"
      ).hashCode()
  private val STYLE_SINK_ID =
    "com.skydoves.compose.hotswan.reload.StyleSink(com.skydoves.compose.hotswan.reload.Style)".hashCode()
  private val WIDE_SINK_ID =
    "com.skydoves.compose.hotswan.reload.WideSink(com.skydoves.compose.hotswan.reload.Wide)".hashCode()

  private fun dpBits(f: Float): Long = java.lang.Float.floatToRawIntBits(f).toLong()

  private val fixtures = mapOf(
    "CoverageFixtures.kt" to """
      package com.skydoves.compose.hotswan.reload

      import androidx.compose.animation.core.Easing
      import androidx.compose.animation.core.TweenSpec
      import androidx.compose.animation.core.tween
      import androidx.compose.foundation.layout.Arrangement
      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.Immutable
      import androidx.compose.runtime.Stable
      import androidx.compose.ui.text.AnnotatedString
      import androidx.compose.ui.Alignment
      import androidx.compose.ui.unit.dp
      import org.jetbrains.compose.resources.DrawableResource
      import org.jetbrains.compose.resources.Painter
      import org.jetbrains.compose.resources.StringResource
      import org.jetbrains.compose.resources.painterResource
      import org.jetbrains.compose.resources.stringResource

      // EXIT targets.
      @Composable fun UiText(text: String) { }
      @Composable fun RowLike(h: Arrangement.HorizontalOrVertical) { }
      @Composable fun SpecSink(s: TweenSpec<Float>) { }
      @Composable fun AlignSink(v: Alignment.Vertical) { }
      @Composable fun KindSink(k: KindLike) { }
      @Composable fun ShapeSink(s: ShapeLike) { }

      // Module-local factory vocabulary.
      class ShapeLike(val corner: Int)
      @Stable fun mkShape(corner: Int): ShapeLike = ShapeLike(corner)
      val TokenShape = ShapeLike(4)
      enum class KindLike { Fast, Slow }
      object LinearLike : Easing

      // Getter-hop vocabulary (public module-local classes — the `uiState.title` shape).
      class Speaker(val name: String)
      class SessionUi(val title: String, val speaker: Speaker)
      @Stable fun mkSession(): SessionUi = SessionUi("t", Speaker("s"))

      // ── Factory calls at arg positions ──
      @Composable fun SpacedHost() { RowLike(Arrangement.spacedBy(8.dp)) }
      @Composable fun TweenHost() { SpecSink(tween(200)) }
      @Composable fun ShapeFactoryHost() { ShapeSink(mkShape(6)) }
      // The real `RoundedCornerShape` shape: an UNANNOTATED factory + concrete class — admission comes from
      // the TRANSITIVE supertype walk (`: CornerBasedShape : @Stable Shape`), pinned as a local binding.
      @Composable fun CornerShapeHost() {
        val shape = androidx.compose.foundation.shape.RoundedCornerShape(4.dp)
        CornerSink(shape)
      }
      @Composable fun CornerSink(s: androidx.compose.foundation.shape.RoundedCornerShape) { }

      // ── Singleton token reads ──
      @Composable fun AlignHost() { AlignSink(Alignment.CenterVertically) }
      @Composable fun EnumHost() { KindSink(KindLike.Fast) }
      @Composable fun TopLevelValHost() { ShapeSink(TokenShape) }

      // ── The ENCLOSING-CHAIN visibility walk. Every declaration under the `private` link carries a PUBLIC
      //    visibility WORD, so a one-level check admits it — but its klib IdSignature is FILE-LOCAL, and the
      //    registrar's reference to it becomes a render-time `IrLinkageError` on Kotlin/Native. `NestedOk` is
      //    the CONTROL: same nesting depth, reachable chain, must still convert.
      private object PrivateOuter { object Nested { val Token: ShapeLike = ShapeLike(9) } }
      object PublicOuter { object Nested { val Token: ShapeLike = ShapeLike(10) } }
      @Composable fun BailPrivateChainVal() { ShapeSink(PrivateOuter.Nested.Token) }
      @Composable fun NestedOkHost() { ShapeSink(PublicOuter.Nested.Token) }

      // ── Getter hops off arbitrary stackable roots ──
      @Composable fun HopParamHost(ui: SessionUi) { UiText(ui.title) }
      @Composable fun HopChainHost(ui: SessionUi) { UiText(ui.speaker.name) }
      @Composable fun HopLocalHost(ui: SessionUi) { val t = ui.title; UiText(t) }
      @Composable fun HopFactoryResultHost() { UiText(mkSession().title) }

      // ── Mid-omitted defaulted args (receiverless factory) ──
      @Composable fun TweenEasingOnlyHost() { SpecSink(tween(easing = LinearLike)) }

      // ── Pinned NEGATIVES ──
      // a `var` member property → the registrar's auto-getter guard is `val`-only → hop rejected → BAIL.
      class MutCounter(var count: Int)
      @Composable fun BailVarPropHop(c: MutCounter) { UiText(c.count.toString()) }
      // a 5-deep generalized hop chain exceeds MAX_GETTER_CHAIN_HOPS → BAIL (never truncate).
      class L5(val leafText: String)
      class L4(val l5: L5)
      class L3(val l4: L4)
      class L2(val l3: L3)
      class L1(val l2: L2)
      @Composable fun BailHopDepth5(root: L1) { UiText(root.l2.l3.l4.l5.leafText) }
      @Composable fun HopDepth4(root: L2) { UiText(root.l3.l4.l5.leafText) }
      // ── Omitted-slot ids: > MAX_SENTINEL_MASKABLE_DEFAULTED (4) defaulted params + a mid-omission. The
      // sentinel ladder is exponential in the defaulted slots before the last supplied one, so beyond the cap
      // the call takes the OMITTED-SLOT-keyed id instead and pushes ONLY the supplied args. This is the
      // `TextStyle.copy(lineHeight = …)` shape in miniature.
      @Stable fun spec5(a: Int = 1, b: Int = 2, c: Int = 3, d: Int = 4, e: Int = 5): ShapeLike = ShapeLike(a + b + c + d + e)
      @Composable fun OmittedSlotLastOnly() { ShapeSink(spec5(e = 9)) }
      @Composable fun OmittedSlotMidOnly() { ShapeSink(spec5(b = 7)) }
      // an UNSTABLE-return factory (no @Stable/@Immutable, not a value class/enum/stdlib type) → BAIL.
      class OpaqueBox(val n: Int)
      fun mkOpaque(n: Int): OpaqueBox = OpaqueBox(n)
      @Composable fun OpaqueSink(o: OpaqueBox) { }
      @Composable fun BailUnstableFactory() { OpaqueSink(mkOpaque(1)) }

      // ── The constructor path, the OMITTED-DEFAULT half. `Style` is `CtorArityLadderTest`'s own shape, deliberately:
      // that suite pins the registrar invoker's ladder against it, so the two halves are pinned on one
      // fixture. requiredCount 1, declared 3, two defaulted params (inside the sentinel cap).
      @Immutable class Style(val size: Int, val weight: Int = 400, val color: Int = 0)
      @Composable fun StyleSink(s: Style) { }
      // TRAILING omission, the `AnnotatedString(text)` shape the corpus actually contains: a short argCount,
      // no sentinel, and the invoker runs the ctor's own defaults for everything past the prefix.
      @Composable fun CtorTrailingHost() { StyleSink(Style(1)) }
      // MID omission inside the cap: the default sentinel sits in `weight`'s position and IS counted in argCount.
      @Composable fun CtorMidHost() { StyleSink(Style(1, color = 5)) }
      // The unchanged control. Every ctor call outside this widening must emit the same bytes.
      @Composable fun CtorFullHost() { StyleSink(Style(1, 2, 3)) }

      // The cap governs the sentinel MASK, never the prefix: 5 defaulted params still shorten trailingly.
      @Immutable class Wide(val a: Int = 1, val b: Int = 2, val c: Int = 3, val d: Int = 4, val e: Int = 5)
      @Composable fun WideSink(w: Wide) { }
      @Composable fun CtorBeyondCapTrailingHost() { WideSink(Wide(7)) }
      // ...but a MID omission beyond it must still BAIL. There are no omitted-slot ids on the ctor path: the registrar
      // collects omitted-slot shapes off the auto-FACTORY admission only, so an omitted-slot-keyed ctor id
      // would name a registration nothing writes and install-reject as a silent-stale reload.
      @Composable fun BailCtorBeyondCapMid() { WideSink(Wide(e = 9)) }

      // An unannotated class with a trailing default: the constructor path has no stability bar, so it
      // converts, as an unannotated `coil3.ColorImage` does.
      class LooseBox(val n: Int = 1, val m: Int = 2)
      @Composable fun LooseSink(b: LooseBox) { }
      @Composable fun BailCtorUnstableTrailing() { LooseSink(LooseBox(1)) }

      // The common real-world shape, over a class that is already a compiled `.class` on this compile's classpath
      // (`composestubs/ComposeUiTextStubs.kt`). `AnnotatedString(text)` is what a design-system `Text`
      // and rich-text builders commonly carry. A module-local
      // fixture class cannot tell whether a DESERIALIZED defaulted param still reports `hasDefaultValue()`
      // here, and that is the difference between this conversion reaching library classes and reaching nothing.
      @Composable fun AnnotatedSink(a: AnnotatedString) { }
      @Composable fun CtorClasspathTrailingHost() { AnnotatedSink(AnnotatedString("hi")) }

      // ── The REACTIVE-SOURCE return widening (the vm-getter shape): a plain MEMBER fn whose
      // declared return is a curated reactive handle (`StateFlow`) is auto-factory-admissible — the
      // compiled body re-executes the same getter call each recompose, so replaying it is faithful.
      class ReactiveHolder {
        fun events(): kotlinx.coroutines.flow.StateFlow<String> =
          object : kotlinx.coroutines.flow.StateFlow<String> { override val value: String get() = "e" }
        // the REFUSED twin: a random-class return stays outside the curated set → the whole body bails.
        fun box(): OpaqueBox = OpaqueBox(1)
      }
      @Composable fun FlowTag(f: kotlinx.coroutines.flow.StateFlow<String>) { }
      @Composable fun ReactiveGetterHost(h: ReactiveHolder) { FlowTag(h.events()) }
      @Composable fun BailReactiveOpaqueMember(h: ReactiveHolder) { OpaqueSink(h.box()) }
      // Omitted-slot ids are gated on the SAME auto-factory admission the registrar collects shapes from: an
      // unstable-return callee is never collected there, so a beyond-cap mid-omission on it must still BAIL
      // rather than emit an id nothing will register (which would install-reject as a silent-stale reload).
      fun opaque5(a: Int = 1, b: Int = 2, c: Int = 3, d: Int = 4, e: Int = 5): OpaqueBox = OpaqueBox(a + b + c + d + e)
      @Composable fun BailOmittedSlotUnstableCallee() { OpaqueSink(opaque5(e = 9)) }

      // ── Getter hops, EXTENSION form: a TOP-LEVEL extension `val` read off an object receiver. This is the
      //    `Icons.Filled.Event` / `AppIcons.Github` shape, a common `ARG_UNSUPPORTED` sole blocker
      //    (an `ImageVector`). `Default` is the `Icons.Default` alias — a member `val`
      //    TYPED as the receiver object — so the two hosts below reach the SAME getter by different spellings.
      object IconPack {
        object Filled
        val Default: Filled get() = Filled
      }
      val IconPack.Filled.Star: ShapeLike get() = ShapeLike(11)
      @Composable fun ExtGetterObjectHost() { ShapeSink(IconPack.Filled.Star) }
      // The alias read. The anchor is the getter's DECLARED receiver type, never the call-site spelling, so
      // this emits the SAME getter id over a different receiver push — one registration serves both.
      @Composable fun ExtGetterAliasHost() { ShapeSink(IconPack.Default.Star) }
      // NEGATIVE — a NULLABLE extension receiver. The stored invoker's `recv as C` cast is unconditional, so
      // a null receiver would throw INSIDE it rather than return. The receiver here pushes fine (it is the
      // same object read), which is what makes this isolate the nullability gate and nothing else.
      val IconPack.Filled?.Maybe: ShapeLike get() = ShapeLike(12)
      @Composable fun BailExtGetterNullableRecv() { ShapeSink(IconPack.Filled.Maybe) }
      // NEGATIVE — a plain CLASS extension receiver. This is the extension form's deliberate edge: only an `object`
      // receiver lets the anchor class pin the receiver totally, so the general extension property (the
      // `val Int.dp` family, pinned as `BailVarDp` in OpStreamProducerGoldenTest) stays out and is pinned
      // on its own. The receiver here is an enclosing PARAM, so it pushes — only the object gate refuses.
      val ShapeLike.widened: ShapeLike get() = ShapeLike(corner + 1)
      @Composable fun BailExtGetterClassRecv(s: ShapeLike) { ShapeSink(s.widened) }
      // NEGATIVE — an extension `var`. The `val`-only auto-getter guard is a property of the PROPERTY, so it
      // must bind identically in the extension form; a gate that only looked at member properties fails here.
      var IconPack.Filled.Slot: ShapeLike
        get() = ShapeLike(14)
        set(value) { }
      @Composable fun BailExtGetterVar() { ShapeSink(IconPack.Filled.Slot) }

      // ── Compose-MP resource reads ──
      // The GENERATED `Res.string` / `Res.drawable` objects + their extension `val` accessors (app-generated
      // shape: nested public objects, `internal val Res.string.foo: StringResource`).
      object Res {
        object string
        object drawable
      }
      val Res.string.hello: StringResource get() = StringResource("hello")
      val Res.drawable.logo: DrawableResource get() = DrawableResource("logo")

      // `stringResource(Res.string.hello)` — the accessor pushes the StringResource (op-13 zero-arg), the
      // value-EXIT consumes it (op-14) → a String feeding UiText.
      @Composable fun StringResHost() { UiText(stringResource(Res.string.hello)) }
      // `painterResource(Res.drawable.logo)` — the DrawableResource accessor + the painter value-EXIT.
      @Composable fun PainterResHost() { PainterSink(painterResource(Res.drawable.logo)) }
      @Composable fun PainterSink(p: Painter) { }

      // The vararg-formatArgs overload: the arg-carrying value EXIT carries
      // a vararg as one list. The resource path still owns the one-argument overload above.
      @Composable fun FormatArgResHost(n: Int) { UiText(stringResource(Res.string.hello, n)) }
    """.trimIndent(),
  )

  /** Factory calls at arg positions (object receiver / receiverless / module-local). */
  @Test
  fun factoryCalls_matchGoldens() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("factoryCalls"))
    assertTrue("compile failed: $messages", ok)

    // { RowLike(Arrangement.spacedBy(8.dp)) }: the receiver is the object push (zero-arg 13), the dp const
    // rides the pool, the member factory pops 2 (receiver + dp), the result feeds the EXIT.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_REGISTERED, ARRANGEMENT_OBJECT_ID, 0,
          OP_LOAD_CONST, 0,
          OP_INVOKE_REGISTERED, SPACED_BY_ID, 2,
          OP_INVOKE_COMPOSABLE_STACK, ROW_LIKE_ID, 1,
        ),
        listOf(Const.ValueClass(2, dpBits(8.0f))),
        0,
      ),
      produced.getValue("SpacedHost"),
    )

    // { SpecSink(tween(200)) }: receiverless factory. argCount = the supplied prefix only (1); the two
    // trailing defaults are absent (the invoker runs the callee's own defaults); the generic T (return-only)
    // is erased on the registrar side.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_CONST,
          0,
          OP_INVOKE_REGISTERED,
          TWEEN_ID,
          1,
          OP_INVOKE_COMPOSABLE_STACK,
          SPEC_SINK_ID,
          1,
        ),
        listOf(Const.I(200)),
        0,
      ),
      produced.getValue("TweenHost"),
    )

    // { ShapeSink(mkShape(6)) }: a module-local `@Stable`-annotated factory (fn-annotation admission).
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_CONST,
          0,
          OP_INVOKE_REGISTERED,
          MK_SHAPE_ID,
          1,
          OP_INVOKE_COMPOSABLE_STACK,
          SHAPE_SINK_ID,
          1,
        ),
        listOf(Const.I(6)),
        0,
      ),
      produced.getValue("ShapeFactoryHost"),
    )

    // { val shape = RoundedCornerShape(4.dp); CornerSink(shape) }: the unannotated factory/class admits via
    // the transitive supertype walk (`: CornerBasedShape : @Stable Shape`, the real compose-foundation
    // layering), riding the stored-local path.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_CONST, 0,
          OP_INVOKE_REGISTERED, ROUNDED_CORNER_SHAPE_ID, 1,
          OP_STORE_LOCAL, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_COMPOSABLE_STACK, CORNER_SINK_ID, 1,
        ),
        listOf(Const.ValueClass(2, dpBits(4.0f))),
        0,
      ),
      produced.getValue("CornerShapeHost"),
    )
  }

  /** Singleton token reads (classpath companion val / enum entry / module-local top-level val). */
  @Test
  fun singletonReads_matchGoldens() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("singletonReads"))
    assertTrue("compile failed: $messages", ok)

    // { AlignSink(Alignment.CenterVertically) }: a classpath companion `val` (property parent = the real
    // `Companion` class) → the zero-arg read under `"androidx.compose.ui.Alignment.Companion.CenterVertically()"`.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_REGISTERED,
          ALIGN_CENTER_VERTICALLY_ID,
          0,
          OP_INVOKE_COMPOSABLE_STACK,
          ALIGN_SINK_ID,
          1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("AlignHost"),
    )

    // { KindSink(KindLike.Fast) }: an enum-entry push (`"<enum fq>.<entry>()"`).
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_REGISTERED,
          KIND_FAST_ID,
          0,
          OP_INVOKE_COMPOSABLE_STACK,
          KIND_SINK_ID,
          1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("EnumHost"),
    )

    // { ShapeSink(TokenShape) }: a module-local top-level `val` of a non-value class (the [constFold]
    // classifier rejects it first; the order matters) → the package-owner zero-arg read.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_REGISTERED,
          TOKEN_SHAPE_VAL_ID,
          0,
          OP_INVOKE_COMPOSABLE_STACK,
          SHAPE_SINK_ID,
          1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("TopLevelValHost"),
    )
  }

  /** Member-getter hops off param / chained / local / factory-result roots. */
  @Test
  fun getterHops_matchGoldens() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("getterHops"))
    assertTrue("compile failed: $messages", ok)

    // { UiText(ui.title) }: a hop off the live param root.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM,
          0,
          OP_INVOKE_GETTER,
          GETTER_UI_TITLE_ID,
          OP_INVOKE_COMPOSABLE_STACK,
          UI_TEXT_ID,
          1,
        ),
        emptyList(),
        1,
      ),
      produced.getValue("HopParamHost"),
    )

    // { UiText(ui.speaker.name) }: chained hops (the receiver of a hop is itself a hop).
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0,
          OP_INVOKE_GETTER, GETTER_UI_SPEAKER_ID,
          OP_INVOKE_GETTER, GETTER_SPEAKER_NAME_ID,
          OP_INVOKE_COMPOSABLE_STACK, UI_TEXT_ID, 1,
        ),
        emptyList(),
        1,
      ),
      produced.getValue("HopChainHost"),
    )

    // { val t = ui.title; UiText(t) }: the hop as a stored-local initializer.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0,
          OP_INVOKE_GETTER, GETTER_UI_TITLE_ID,
          OP_STORE_LOCAL, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_COMPOSABLE_STACK, UI_TEXT_ID, 1,
        ),
        emptyList(),
        1,
      ),
      produced.getValue("HopLocalHost"),
    )

    // { UiText(mkSession().title) }: the hop off a registered-factory result (call-result root).
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_REGISTERED,
          MK_SESSION_ID,
          0,
          OP_INVOKE_GETTER,
          GETTER_UI_TITLE_ID,
          OP_INVOKE_COMPOSABLE_STACK,
          UI_TEXT_ID,
          1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("HopFactoryResultHost"),
    )

    // 4 consecutive generalized hops = the cap → still converts.
    assertTrue("HopDepth4 must convert", produced.getValue("HopDepth4") != null)
  }

  /** Mid-omitted defaulted args, sentinel in position; parity-cap bail beyond 4 defaults. */
  @Test
  fun midOmittedArgs_matchGoldens() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("midOmitted"))
    assertTrue("compile failed: $messages", ok)

    // { SpecSink(tween(easing = LinearLike)) }: `durationMillis`/`delayMillis` are omitted before the
    // supplied `easing`: two sentinels in position, then the module-local `object LinearLike` push,
    // argCount = 3 (receiverless: the full prefix through the last supplied arg).
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_PUSH_DEFAULT_OMITTED,
          OP_PUSH_DEFAULT_OMITTED,
          OP_INVOKE_REGISTERED, LINEAR_LIKE_OBJECT_ID, 0,
          OP_INVOKE_REGISTERED, TWEEN_ID, 3,
          OP_INVOKE_COMPOSABLE_STACK, SPEC_SINK_ID, 1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("TweenEasingOnlyHost"),
    )
  }

  /**
   * Beyond the sentinel cap, a mid-omission converts under the omitted-slot-keyed id instead of
   * bailing. The two goldens differ only in which slot is supplied, so they pin that the id is a function of
   * the exact omitted-slot set (not of the callee alone): with a single id per declaration the registrar
   * could not tell `spec5(e = 9)` from `spec5(b = 7)` without re-deriving the sentinel ladder, which is `2^k`
   * call shapes and is what the cap forbids. Nothing is pushed for an omitted slot: the shape lives in the
   * id, and `argCount` counts only supplied args.
   */
  @Test
  fun beyondCapMidOmission_keysTheOmittedSlots() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("omittedSlots"))
    assertTrue("compile failed: $messages", ok)

    // { ShapeSink(spec5(e = 9)) }: a,b,c,d omitted (all before the supplied `e`), so the id names slots
    // 0,1,2,3 and exactly one arg is pushed.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_CONST,
          0,
          OP_INVOKE_REGISTERED,
          SPEC5_OMIT_ABCD_ID,
          1,
          OP_INVOKE_COMPOSABLE_STACK,
          SHAPE_SINK_ID,
          1,
        ),
        listOf(Const.I(9)),
        0,
      ),
      produced.getValue("OmittedSlotLastOnly"),
    )

    // { ShapeSink(spec5(b = 7)) }: the trailing omitted run (c,d,e) is in the id too, so the shape is fully
    // pinned; a different supplied slot ⇒ a different id ⇒ a different registered call shape.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_CONST,
          0,
          OP_INVOKE_REGISTERED,
          SPEC5_OMIT_ACDE_ID,
          1,
          OP_INVOKE_COMPOSABLE_STACK,
          SHAPE_SINK_ID,
          1,
        ),
        listOf(Const.I(7)),
        0,
      ),
      produced.getValue("OmittedSlotMidOnly"),
    )
    assertNotEquals(
      "the two shapes must not collapse to one id",
      SPEC5_OMIT_ABCD_ID,
      SPEC5_OMIT_ACDE_ID,
    )
    // The shared golden must be self-consistent, and the id the producer emitted above must be it; that is
    // what ties this suite to the registrar's.
    assertEquals(
      "the mirror's own derivation must reproduce the golden id string",
      OmittedSlotIdMirror.GOLDEN_ID_STRING,
      OmittedSlotIdMirror.GOLDEN_CONTRACT + "@" +
        OmittedSlotIdMirror.omittedFor(5, setOf(1)).joinToString(","),
    )
    assertEquals(
      "the pinned golden int must be the hash of the pinned golden string",
      OmittedSlotIdMirror.GOLDEN_ID,
      OmittedSlotIdMirror.GOLDEN_ID_STRING.hashCode(),
    )
  }

  /**
   * Ctor calls with omitted defaults (the positional-prefix contract).
   *
   * `ComposableThunkInjector.buildCtorInvokerLambda` routes ctor invokers through the same `emitPrefixLadder`
   * the op-13 factory invokers use, so the producer may emit a short ctor argCount.
   *
   * Nothing on the wire changes. A trailing omission is the existing `OP_INVOKE_REGISTERED` with a smaller
   * argCount, a mid omission reuses the sentinel op-12 the factory path emits, and the id is derived from the
   * full declared param list in both halves, so a short call reuses the registration a full call already
   * opened. No opcode is added and no operand layout moves.
   *
   * [CtorFullHost] is the control: a fully supplied ctor call must emit byte-identical ops.
   */
  @Test
  fun ctorOmittedDefaults_matchGoldens() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("ctorOmitted"))
    assertTrue("compile failed: $messages", ok)

    // { StyleSink(Style(1)) }: `weight`/`color` are a trailing defaulted run, so they are simply absent,
    // argCount 1, no sentinel. This is the `AnnotatedString(text)` shape.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_CONST,
          0,
          OP_INVOKE_REGISTERED,
          STYLE_CTOR_ID,
          1,
          OP_INVOKE_COMPOSABLE_STACK,
          STYLE_SINK_ID,
          1,
        ),
        listOf(Const.I(1)),
        0,
      ),
      produced.getValue("CtorTrailingHost"),
    )

    // { StyleSink(Style(1, color = 5)) }: `weight` is omitted before a supplied arg, so the sentinel holds
    // its slot and argCount is the full prefix (3). The registrar's masked branch tests slot identity and
    // leaves exactly that slot unset, so the ctor's own default for `weight` runs natively.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_CONST, 0,
          OP_PUSH_DEFAULT_OMITTED,
          OP_LOAD_CONST, 1,
          OP_INVOKE_REGISTERED, STYLE_CTOR_ID, 3,
          OP_INVOKE_COMPOSABLE_STACK, STYLE_SINK_ID, 1,
        ),
        listOf(Const.I(1), Const.I(5)),
        0,
      ),
      produced.getValue("CtorMidHost"),
    )

    // The control: a fully supplied call takes no new branch (same ops, same id, same argCount). If this
    // moves, the omitted-default support is not additive.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_CONST, 0,
          OP_LOAD_CONST, 1,
          OP_LOAD_CONST, 2,
          OP_INVOKE_REGISTERED, STYLE_CTOR_ID, 3,
          OP_INVOKE_COMPOSABLE_STACK, STYLE_SINK_ID, 1,
        ),
        listOf(Const.I(1), Const.I(2), Const.I(3)),
        0,
      ),
      produced.getValue("CtorFullHost"),
    )

    // { WideSink(Wide(7)) }: 5 defaulted params, beyond the sentinel cap, and it still converts. The cap
    // bounds the mask tree (exponential in the defaulted slots before the last supplied one), never the
    // prefix ladder (linear). A gate that read the cap as a ctor-wide refusal fails here.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_CONST,
          0,
          OP_INVOKE_REGISTERED,
          WIDE_CTOR_ID,
          1,
          OP_INVOKE_COMPOSABLE_STACK,
          WIDE_SINK_ID,
          1,
        ),
        listOf(Const.I(7)),
        0,
      ),
      produced.getValue("CtorBeyondCapTrailingHost"),
    )

    // The two pinned ctor negatives, each isolating one gate that must stay closed.
    assertNull(
      "a MID omission beyond the sentinel cap must still BAIL: the registrar generates no masked ctor " +
        "branch past the cap and collects no omitted-slot ctor shapes, so anything emitted here would " +
        "name a registration nothing writes",
      produced["BailCtorBeyondCapMid"],
    )
    assertTrue(
      "an unannotated class converts like any other, trailing default shortened; got ${produced["BailCtorUnstableTrailing"]}",
      produced["BailCtorUnstableTrailing"]?.ops?.contains(
        "com.skydoves.compose.hotswan.reload.LooseBox.<init>(kotlin.Int,kotlin.Int)".hashCode(),
      ) == true,
    )
  }

  /**
   * Does the ctor omitted-default support reach a class this compile did not declare?
   *
   * Every other assertion in [ctorOmittedDefaults_matchGoldens] is over a class declared in the same
   * fixture string. `TextStyle`, `AnnotatedString` and `Colors` sit on the far side of a compilation
   * boundary, so if a deserialized defaulted param stopped reporting `hasDefaultValue()` before lowering, the
   * encoding would still be byte-correct here and yet reach no real class. It is a separate test so it can
   * fail on its own.
   *
   * `AnnotatedString(text)` resolves to a compiled `.class` on this compile's classpath, the JVM leg and the
   * harsher of the two: the iOS leg reads a klib, where FIR2IR materializes a stub `IrExpressionBody` for the
   * same signal.
   *
   * The oracle is the contract (a trailing-prefix call pushes exactly the supplied args), never the emitted
   * id, so it cannot derive its expectation from the artifact it is testing.
   */
  @Test
  fun ctorTrailingOmission_reachesAClasspathClass() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("ctorClasspath"))
    assertTrue("compile failed: $messages", ok)

    val real = produced["CtorClasspathTrailingHost"]
    assertNotNull(
      "the CLASSPATH `AnnotatedString(text)` must convert; a null here means a deserialized defaulted " +
        "param is invisible pre-lowering, so the widening cannot reach a class it did not compile and its " +
        "yield on the corpus is zero",
      real,
    )
    val ops = real!!.ops.toList()
    val at = ops.indexOf(OP_INVOKE_REGISTERED)
    assertTrue("the stream must carry a registered ctor invoke: $ops", at >= 0)
    assertEquals(
      "the ctor invoke must pop exactly the ONE supplied arg; the two defaulted tail params are absent and " +
        "the registrar's prefix branch runs AnnotatedString's own defaults for them: $ops",
      1,
      ops[at + 2],
    )
  }

  /** The pinned negatives: mirror-guard bails that keep producer/registrar parity sound. */
  @Test
  fun pinnedNegatives_bailToNull() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("negatives"))
    assertTrue("compile failed: $messages", ok)

    for (fn in listOf(
      "BailVarPropHop", // a `var` member property; the registrar's auto-getter guard is `val`-only
      "BailHopDepth5", // 5 consecutive generalized hops exceed MAX_GETTER_CHAIN_HOPS → never truncate
      "BailUnstableFactory", // an unstable-return factory (no marker/value-class/enum/stdlib type)
      "BailReactiveOpaqueMember", // the reactive widening covers the curated reactive set only; a random class stays out
      "BailOmittedSlotUnstableCallee", // omitted-slot ids only serve callees the registrar's auto-collection also admits
      // Getter hops, extension form: the three gates that bound it. Each fixture's receiver pushes, so each pins
      // its gate and not an incidental receiver bail.
      "BailExtGetterNullableRecv", // a nullable receiver type; the invoker's cast is unconditional
      "BailExtGetterClassRecv", // a plain-class receiver; the extension form admits `object` receivers only
      "BailExtGetterVar", // an extension `var`; the `val`-only auto-getter guard binds in both forms
      // A container reachable only through a `private` link. Its own visibility is public, so a one-level
      // guard would admit it and the registrar would emit a file-local reference that Kotlin/Native partial
      // linkage turns into a throw inside the registrar body (registration succeeds, the throw fires at
      // render). `NestedOkHost` below is the control that keeps this from over-rejecting.
      "BailPrivateChainVal",
    )) {
      assertTrue("$fn should have been seen by the producer", produced.containsKey(fn))
      assertNull("$fn is unsupported → must BAIL (null), saw ${produced[fn]}", produced[fn])
    }
    // The control for the enclosing-chain walk: identical nesting depth, clean chain ⇒ still converts. A
    // change that stopped admitting nested objects fails here rather than passing the bail above.
    assertNotNull(
      "a nested object under a PUBLIC chain must still convert (the walk must reject only broken chains)",
      produced["NestedOkHost"],
    )
  }

  /**
   * Getter hops, extension form: a top-level extension `val` read off an object receiver converts to the ordinary
   * op-11 hop: the receiver's push ops, then `[OP_INVOKE_GETTER, id]`, with the id anchored on the getter's
   * declared receiver type (`"…IconPack.Filled.Star"`). This is the `Icons.Filled.Event` shape: `ImageVector`
   * top-level extension `val`s on an `Icons.*` object.
   *
   * The second assertion matters most. `Icons.Default.Event` and `Icons.Filled.Event` are the same property
   * reached through an alias `val`, and anchoring on the call-site receiver expression would give them two
   * different ids (one of which nothing registers). Anchoring on the declared receiver type gives one id and
   * one registration, with only the receiver push differing (the object read vs. the op-13 singleton-`val`
   * read of the alias).
   *
   * Restoring `memberGetterHopOps`' dispatch-receiver-only gate (or its `property.parent as? IrClass`
   * anchor) makes both hosts bail to null.
   */
  @Test
  fun extensionGetterHop_matchGoldens() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("extensionGetter"))
    assertTrue("compile failed: $messages", ok)

    // { ShapeSink(IconPack.Filled.Star) }: the object push (op-13 zero-arg), the extension getter hop
    // (op-11), then the EXIT.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_REGISTERED,
          ICON_PACK_FILLED_OBJECT_ID,
          0,
          OP_INVOKE_GETTER,
          EXT_GETTER_STAR_ID,
          OP_INVOKE_COMPOSABLE_STACK,
          SHAPE_SINK_ID,
          1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("ExtGetterObjectHost"),
    )

    // { ShapeSink(IconPack.Default.Star) }: the same getter id over the alias `val` read.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_REGISTERED,
          ICON_PACK_DEFAULT_VAL_ID,
          0,
          OP_INVOKE_GETTER,
          EXT_GETTER_STAR_ID,
          OP_INVOKE_COMPOSABLE_STACK,
          SHAPE_SINK_ID,
          1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("ExtGetterAliasHost"),
    )
    assertNotEquals(
      "the two receiver pushes must stay distinct — only the GETTER id is shared",
      ICON_PACK_FILLED_OBJECT_ID,
      ICON_PACK_DEFAULT_VAL_ID,
    )
  }

  /**
   * Compose Multiplatform resource reads. `stringResource(Res.string.x)` converts as an op-13 accessor read
   * (the `Res.string.x` extension `val` off the generated object, zero-arg) feeding the op-14 value-EXIT (the
   * single value param is the receiver role), whose result feeds the EXIT. `painterResource(Res.drawable.y)`
   * is the same shape over `DrawableResource`. Ids are pinned against the verbatim contract strings (the
   * registrar derives the same ints from the same declarations).
   */
  @Test
  fun resources_stringAndPainterResource_matchGoldens() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("resources"))
    assertTrue("compile failed: $messages", ok)

    // { UiText(stringResource(Res.string.hello)) }: accessor push (op-13 zero-arg) → value-EXIT (op-14) →
    // the String feeds the UiText EXIT.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_REGISTERED, RES_STRING_HELLO_ID, 0,
          OP_INVOKE_COMPOSABLE_VALUE, STRING_RESOURCE_EXIT_ID, 1,
          OP_INVOKE_COMPOSABLE_STACK, UI_TEXT_ID, 1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("StringResHost"),
    )

    // { UiText(stringResource(Res.string.hello, n)) }: the accessor, the one formatArg as a one-element list
    // (op-35), then the arg-carrying value EXIT on the overload's declared signature with its 2 arguments.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_REGISTERED, RES_STRING_HELLO_ID, 0,
          OP_LOAD_PARAM, 0,
          OP_BUILD_LIST, 1,
          OP_INVOKE_COMPOSABLE_VALUE, STRING_RESOURCE_FORMAT_ARGS_ID, 2,
          OP_INVOKE_COMPOSABLE_STACK, UI_TEXT_ID, 1,
        ),
        emptyList(),
        1,
      ),
      produced.getValue("FormatArgResHost"),
    )

    // { PainterSink(painterResource(Res.drawable.logo)) }: the DrawableResource accessor + the painter EXIT.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_REGISTERED, RES_DRAWABLE_LOGO_ID, 0,
          OP_INVOKE_COMPOSABLE_VALUE, PAINTER_RESOURCE_EXIT_ID, 1,
          OP_INVOKE_COMPOSABLE_STACK, PAINTER_SINK_ID, 1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("PainterResHost"),
    )
  }

  /**
   * Reactive-source return widening: a plain member fn returning a curated reactive handle
   * (`ReactiveHolder.events(): StateFlow<String>`) is auto-factory-admitted (receiver = args[0], op-13 over
   * the member contract id), so the vm-getter shape `FlowTag(h.events())` converts. The refused twin
   * (`box(): OpaqueBox`, a random class) is pinned in [pinnedNegatives_bailToNull]: the widening covers
   * the curated set only. The registrar mirror is pinned by `AutoRegistrationTest` on the sibling module.
   */
  @Test
  fun reactiveReturnMemberFactory_matchGolden() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("reactiveReturn"))
    assertTrue("compile failed: $messages", ok)

    val eventsId = "com.skydoves.compose.hotswan.reload.ReactiveHolder.events()".hashCode()
    val flowTagId =
      "com.skydoves.compose.hotswan.reload.FlowTag(kotlinx.coroutines.flow.StateFlow)".hashCode()
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM,
          0,
          OP_INVOKE_REGISTERED,
          eventsId,
          1,
          OP_INVOKE_COMPOSABLE_STACK,
          flowTagId,
          1,
        ),
        emptyList(),
        1,
      ),
      produced.getValue("ReactiveGetterHost"),
    )
  }

  // In-process K2 (FIR) JVM compiler: the same scaffold as the other producer goldens.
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
    val disposable = Disposer.newDisposable("OpStreamProducerCoverageGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-producer-coverage-test-module")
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
      configuration.registerIrExtensionsForTest(CoverageProducerCaptureExtension(produced))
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
private class CoverageProducerCaptureExtension(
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
