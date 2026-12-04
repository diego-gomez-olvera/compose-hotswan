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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Auto registration: the registrar half of the producer's coverage extensions. Under blanket mode,
 * the module's registrar fill must also register, from composable bodies only, every producer-admissible:
 *  - (A) pure factory callee (op-13; member `Specs.of`, receiverless defaulted `makeSpec`) under the
 *    declared-signature contract id `"<fqName>(<paramFqs, receiver first>)"`, the exact string the producer's
 *    `registeredFnId` hashes (id-formula parity);
 *  - (A) singleton token read (zero-arg op-13): the pushed `object` (`"ext2.Specs()"`), an object-member `val`
 *    (`"ext2.Tokens.Primary()"`), an enum entry (`"ext2.Mode.Fast()"`);
 *  - (B) member-getter read (`"ext2.UiState.title"`, the theme-getter registry formula);
 * and must not register the mirror-guard rejects: an unstable-return factory, an inline factory, a `var`
 * property, or anything referenced only outside composable bodies. (C) A defaulted auto factory's invoker must
 * carry the sentinel-masked omission ladder (the only `HotSwanDefaultOmitted` reference in this fixture; the
 * composables here have no `$default`, so a sentinel reference proves the ladder).
 *
 * Same two-stage real-K2 harness as [ExternalExitRegistrationTest]; ids asserted as big-endian
 * `CONSTANT_Integer` probes over the emitted bytecode.
 */
class AutoRegistrationTest {

  @get:Rule val tmp = TemporaryFolder()

  /** Minimal runtime: the [ExternalExitRegistrationTest] set + the factory and getter registries + stability markers. */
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
      object HotSwanFunctionRegistry {
        fun register(id: Int, fn: (Array<Any?>) -> Any?) {}
      }
      object HotSwanGetterRegistry {
        fun register(id: Int, getter: (Any?) -> Any?) {}
      }
    """,
    // The reactive-return widening: the reactive-handle stub (the real fq names; kotlin-compiler-embeddable bundles no
    // kotlinx-coroutines, so declaring them is conflict-free).
    "Flow.kt" to """
      package kotlinx.coroutines.flow
      interface Flow<out T>
      interface StateFlow<out T> : Flow<T> { val value: T }
    """,
  )

  /** The "library" module: the shared vocabulary (factories, singletons, an enum, a state class). */
  private val libSource = "Ext2.kt" to """
    package ext2
    import androidx.compose.runtime.Immutable
    import androidx.compose.runtime.Stable

    @Immutable class Spec(val v: Int)
    object Specs { @Stable fun of(v: Int): Spec = Spec(v) }
    @Stable fun makeSpec(v: Int = 1, w: Int = 2): Spec = Spec(v + w)
    @Stable fun onlyOutside(v: Int): Spec = Spec(v)
    // Omitted-slot shapes: 6 defaulted params, BEYOND MAX_SENTINEL_MASKABLE_DEFAULTED. The sentinel ladder is
    // exponential in the defaulted slots before the last supplied one, so this callee's mid-omissions are
    // served by OMITTED-SLOT-keyed shapes instead (the `TextStyle.copy` shape, in miniature).
    @Stable fun bigSpec(a: Int = 1, b: Int = 2, c: Int = 3, d: Int = 4, e: Int = 5, f: Int = 6): Spec =
      Spec(a + b + c + d + e + f)
    class Thing(val v: Int)
    fun makeThing(v: Int): Thing = Thing(v)
    // A plain inline fn (non-reified, no function-typed params) registers, as `isNotEmpty`'s family
    // does; the REIFIED form is the refusal this fixture pins.
    @Stable inline fun <reified T> makeInline(v: Int): Spec = Spec(v)
    object Tokens { val Primary: Spec = Spec(1) }
    enum class Mode { Fast, Slow }
    class UiState(val title: String) { var count: Int = 0 }
    // The REACTIVE-SOURCE return widening (vm-getter shape): `events()` returns a curated
    // reactive handle (StateFlow) → admitted; `opaque()` returns a random class → still refused. The
    // producer mirror is pinned by OpStreamProducerCoverageGoldenTest on the sibling module.
    class EventsHolder {
      fun events(): kotlinx.coroutines.flow.StateFlow<String> =
        object : kotlinx.coroutines.flow.StateFlow<String> { override val value: String get() = "e" }
      fun opaque(): Thing = Thing(1)
    }
    // Getter registration, EXTENSION form — a TOP-LEVEL extension `val` on an object receiver (the `Icons.Filled.Event`
    // shape). It has NO declaring class, so the anchor — the id owner and the invoker's cast target alike —
    // is the RECEIVER TYPE. `Default` is the `Icons.Default` alias: a member `val` typed as the receiver
    // object, so a read through it must land on the SAME registration rather than on a second one.
    object IconPack {
      object Filled
      val Default: Filled get() = Filled
    }
    val IconPack.Filled.Star: Spec get() = Spec(21)
    // The refused twin — an extension `var`. The `val`-only auto-getter guard is a property of the PROPERTY,
    // so it must bind in the extension form exactly as it does for a member.
    var IconPack.Filled.Slot: Spec
      get() = Spec(22)
      set(value) { }
    // An inline fn with a function-typed param and a return typed by its OWN type parameter (the `find`
    // shape) registers; so does a return typed by its CLASS's type parameter (`Box.first`'s `E`, the `Map.get`
    // shape), which the invoker erases the same way.
    inline fun <T> pick(items: List<T>, predicate: (T) -> Boolean): T? = items.firstOrNull(predicate)
    class Box<E>(val e: E) { fun first(): E = e }
  """

  /**
   * Omitted-slot ids: the callee behind the shared id golden. Declared with exactly the fq-name and the five `Int` params
   * [OmittedSlotIdOracle.GOLDEN_CONTRACT] names, so the id this module registers for `spec5(b = ...)` is the
   * same literal `:interpreter-compiler-pre` pins for the stream it emits. Without a shared literal both suites
   * can pass while the two halves disagree and every beyond-cap stream install-rejects on the device.
   */
  private val omittedSlotGoldenSource = "Spec5.kt" to """
    package com.skydoves.compose.hotswan.reload
    import androidx.compose.runtime.Stable
    @Stable fun spec5(a: Int = 1, b: Int = 2, c: Int = 3, d: Int = 4, e: Int = 5): ext2.Spec =
      ext2.Spec(a + b + c + d + e)
  """

  /** The "app" module: a hand-lowered blanket `@Composable` whose body references the vocabulary. */
  private val appSource = "Screen.kt" to """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    import androidx.compose.runtime.Stable
    // A TOP-LEVEL extension property resolves from the SCOPE, never from a qualified receiver path, so the
    // consuming file imports the callable itself — `ext2.IconPack.Filled.Star` alone does not resolve.
    import ext2.Star
    import ext2.Slot
    // A MODULE-LOCAL defaulted factory: its `defaultValue`s are present in this compile's IR (a JVM
    // .class dependency hides default expressions — the KN klib leg serializes them), so ITS invoker
    // must carry the sentinel-masked omission ladder.
    @Stable fun localSpec(v: Int = 1, w: Int = 2): ext2.Spec = ext2.Spec(v + w)
    // A PUBLIC object + a PUBLIC `val` nested inside a FILE-PRIVATE object. Every declaration below the
    // `private` link carries a public visibility WORD, so a one-level `isAutoVisible` admits all of them —
    // but the enclosing chain is broken, so their klib IdSignatures are file-local and a reference from the
    // generated registrar's own file cannot resolve. The `PublicHolder` control proves the walk rejects only
    // the broken chain, not nesting as such.
    private object PrivateOuter { object Nested { val Token: ext2.Spec = ext2.Spec(7) } }
    object PublicHolder { object Nested { val Token: ext2.Spec = ext2.Spec(8) } }
    @Composable
    fun Screen(u: ext2.UiState, `${'$'}composer`: Composer) {
      PrivateOuter.Nested.Token
      PublicHolder.Nested.Token
      ext2.Specs.of(1)
      ext2.makeSpec(2)
      localSpec(3)
      ext2.bigSpec(e = 7) // omitted-slot shape: supplied slot {4}
      ext2.bigSpec(b = 8) // omitted-slot shape: supplied slot {1}; the module's observed union is therefore {1,4}
      com.skydoves.compose.hotswan.reload.spec5(b = 7) // the SHARED cross-module omitted-slot id golden
      ext2.makeThing(3)
      ext2.makeInline<kotlin.String>(4)
      ext2.Tokens.Primary
      ext2.Mode.Fast
      u.title
      u.count
      ext2.EventsHolder().events() // a curated reactive return → auto-factory-admitted
      ext2.EventsHolder().opaque() // negative: a random-class return stays refused
      ext2.IconPack.Filled.Star // getter extension form → the RECEIVER-TYPE-anchored getter id
      ext2.IconPack.Default.Star // the alias spelling of the SAME property → the same anchor, no second id
      ext2.IconPack.Filled.Slot // the extension `var` → must NOT get a getter registration
      listOf(1, 2).find { it > 1 } // the stdlib inline HOF with a lambda and a `T?` return
      ext2.pick(listOf("a")) { it.isNotEmpty() } // the same shape, module-declared
      ext2.Box(1).first() // a class type parameter's return, erased
      emptyMap<Int, String>()[1] // the same shape in the stdlib: `Map.get`'s `V?`
      val format: (Int) -> String = { it.toString() }
      format(1) // a function value's `invoke` (op-50's): its `R` return must not make it a registered call
    }
    fun plainHelper() {
      ext2.onlyOutside(9) // referenced ONLY outside a composable body → must NOT be collected
    }
  """

  // ── The contract ids, verbatim (the producer hashes the same strings: id-formula parity).
  private val specsOfId = "ext2.Specs.of(kotlin.Int)".hashCode()
  private val makeSpecId = "ext2.makeSpec(kotlin.Int,kotlin.Int)".hashCode()
  private val localSpecId = "demo.localSpec(kotlin.Int,kotlin.Int)".hashCode()
  private val specsObjectId = "ext2.Specs()".hashCode()
  private val tokensPrimaryId = "ext2.Tokens.Primary()".hashCode()
  private val modeFastId = "ext2.Mode.Fast()".hashCode()
  private val uiStateTitleGetterId = "ext2.UiState.title".hashCode()
  private val makeThingId = "ext2.makeThing(kotlin.Int)".hashCode()
  private val makeInlineId = "ext2.makeInline(kotlin.Int)".hashCode()
  private val stdlibFindId = "kotlin.collections.find(kotlin.collections.Iterable,kotlin.Function1)".hashCode()
  private val pickId = "ext2.pick(kotlin.collections.List,kotlin.Function1)".hashCode()
  private val boxFirstId = "ext2.Box.first()".hashCode()
  private val mapGetId = "kotlin.collections.Map.get(?c0)".hashCode()
  private val function1InvokeId = "kotlin.Function1.invoke(?c0)".hashCode()
  private val uiStateCountGetterId = "ext2.UiState.count".hashCode()
  private val onlyOutsideId = "ext2.onlyOutside(kotlin.Int)".hashCode()

  // The reactive-return widening: the member factory (admitted) and its random-class twin (refused).
  private val eventsHolderEventsId = "ext2.EventsHolder.events()".hashCode()
  private val eventsHolderOpaqueId = "ext2.EventsHolder.opaque()".hashCode()

  // ── Getter hops, extension form: the getter id anchors on the receiver type, so `IconPack.Filled.Star` and
  //    `IconPack.Default.Star` are one id. The receiver pushes the producer emits (an object read and the
  //    alias `val` read) need their own zero-arg registrations, which is what the last two pin.
  private val iconPackStarGetterId = "ext2.IconPack.Filled.Star".hashCode()
  private val iconPackSlotGetterId = "ext2.IconPack.Filled.Slot".hashCode()
  private val iconPackFilledObjectId = "ext2.IconPack.Filled()".hashCode()
  private val iconPackDefaultValId = "ext2.IconPack.Default()".hashCode()

  // ── The nested-under-`private` ids: same zero-arg `<owner>()` formula, distinguished only by whether the
  //    enclosing chain is reachable. The `PublicHolder` twin is the control (identical nesting depth, clean
  //    chain), so a test that merely broke all nested objects cannot pass.
  private val privateOuterNestedObjectId = "demo.PrivateOuter.Nested()".hashCode()
  private val privateOuterNestedTokenId = "demo.PrivateOuter.Nested.Token()".hashCode()
  private val publicHolderNestedObjectId = "demo.PublicHolder.Nested()".hashCode()
  private val publicHolderNestedTokenId = "demo.PublicHolder.Nested.Token()".hashCode()

  // ── Omitted-slot-keyed ids, `"<contract>@<ascending omitted indices>"`. The producer hashes the
  //    same strings for a call with the same omitted set, so these assertions are the parity check.
  private val bigSpecContract =
    "ext2.bigSpec(kotlin.Int,kotlin.Int,kotlin.Int,kotlin.Int,kotlin.Int,kotlin.Int)"
  private val bigSpecOmitForSlot4Id = "$bigSpecContract@0,1,2,3,5".hashCode() // `bigSpec(e = 7)`
  private val bigSpecOmitForSlot1Id = "$bigSpecContract@0,2,3,4,5".hashCode() // `bigSpec(b = 8)`
  private val bigSpecOmitAllId = "$bigSpecContract@0,1,2,3,4,5".hashCode() // supplying nothing is a prefix
  private val bigSpecOmitForSlots14Id = "$bigSpecContract@0,2,3,5".hashCode() // the edit that adds the other
  private val bigSpecOmitForSlot0Id = "$bigSpecContract@1,2,3,4,5".hashCode() // slot 0 never supplied here

  // At or below the cap the sentinel ladder already covers every subset in one registration, so omitted-slot ids must
  // stay out of the way entirely: no `@`-keyed id for a 2-defaulted callee.
  private val localSpecOmittedSlotId = "demo.localSpec(kotlin.Int,kotlin.Int)@1".hashCode()

  private fun compileLib(dir: String): K2PluginCompiler.Result =
    K2PluginCompiler.compile(
      workDir = tmp.newFolder(dir),
      moduleName = "ext2-lib",
      sources = runtimeSources + libSource,
      pluginOptions = emptyList(), // the lib compiles with the plugin inert (flags off)
    )

  private fun compileApp(dir: String, lib: K2PluginCompiler.Result, blanket: Boolean): K2PluginCompiler.Result =
    K2PluginCompiler.compile(
      workDir = tmp.newFolder(dir),
      moduleName = "app-ui",
      sources = runtimeSources + omittedSlotGoldenSource + appSource,
      pluginOptions = if (blanket) listOf("reloadAdapterBlanket=true") else listOf("injectReloadAdapter=true"),
      extraClasspath = listOf(lib.classesDir),
    )

  private fun allEmittedText(r: K2PluginCompiler.Result): String =
    r.emittedClassInternalNames().mapNotNull { r.bytesOf(it) }
      .joinToString("\n") { String(it, Charsets.ISO_8859_1) }

  /** Big-endian 4-byte `CONSTANT_Integer` probe (the shared id-contract technique). */
  private fun containsIntConstant(text: String, value: Int): Boolean {
    val bytes = byteArrayOf(
      (value ushr 24).toByte(),
      (value ushr 16).toByte(),
      (value ushr 8).toByte(),
      value.toByte(),
    )
    return text.contains(String(bytes, Charsets.ISO_8859_1))
  }

  @Test fun `blanket auto-registers factories, singletons, enum entries and getters under the producer ids`() {
    val lib = compileLib("autoreg-lib")
    assertTrue("lib compile must succeed: ${lib.errors}", lib.exitOk)
    val app = compileApp("autoreg-app", lib, blanket = true)
    assertTrue("app compile must succeed: ${app.errors}", app.exitOk)

    val text = allEmittedText(app)
    // Factories under the declared-signature id.
    assertTrue("Specs.of must be registered (member factory)", containsIntConstant(text, specsOfId))
    assertTrue("makeSpec must be registered (receiverless defaulted factory)", containsIntConstant(text, makeSpecId))
    assertTrue("localSpec must be registered (module-local defaulted factory)", containsIntConstant(text, localSpecId))
    // Singleton reads under the zero-arg `<owner>()` ids.
    assertTrue("the pushed `Specs` object must be registered", containsIntConstant(text, specsObjectId))
    assertTrue("Tokens.Primary must be registered (object-member val)", containsIntConstant(text, tokensPrimaryId))
    assertTrue("Mode.Fast must be registered (enum entry)", containsIntConstant(text, modeFastId))
    // The member getter under the theme-getter registry formula.
    assertTrue("UiState.title must be registered (member getter)", containsIntConstant(text, uiStateTitleGetterId))
    // The defaulted factory's invoker carries the sentinel-masked omission ladder; the composables here
    // have no `$default`, so a sentinel reference outside the sentinel's own class file / the runtime declaration
    // facade (both emitted by this compile) proves the ladder. The FIR-synthesized registrar itself lives in
    // `com/skydoves/compose/hotswan/reload/generated/` and must stay in the probe.
    val nonRuntimeText = app.emittedClassInternalNames()
      .filterNot {
        it == "com/skydoves/compose/hotswan/reload/HotSwanDefaultOmitted" ||
          it == "com/skydoves/compose/hotswan/reload/RuntimeKt"
      }
      .mapNotNull { app.bytesOf(it) }
      .joinToString("\n") { String(it, Charsets.ISO_8859_1) }
    assertTrue(
      "the defaulted factory invoker must reference HotSwanDefaultOmitted (the masked ladder)",
      nonRuntimeText.contains("HotSwanDefaultOmitted"),
    )
    // The reactive-return mirror-symmetry pair. A member fn returning a curated reactive handle registers, one returning
    // a random class stays refused (the widening is the curated set, never a mechanism).
    assertTrue(
      "EventsHolder.events (StateFlow return) must be registered — the curated reactive-return widening",
      containsIntConstant(text, eventsHolderEventsId),
    )
    assertFalse(
      "EventsHolder.opaque (random-class return) must stay refused — the widening covers the curated set only",
      containsIntConstant(text, eventsHolderOpaqueId),
    )
    // Getter hops, extension form: a top-level extension `val` on an object receiver registers under the receiver-type
    // anchor, and the receiver pushes the producer's stream opens with register too. The `var` twin stays refused,
    // which shows the `val`-only guard binds in the extension form as well.
    assertTrue(
      "IconPack.Filled.Star must be registered — a top-level extension `val` anchored on its receiver type",
      containsIntConstant(text, iconPackStarGetterId),
    )
    assertTrue(
      "the extension receiver's own object read must be registered (the hop's receiver push)",
      containsIntConstant(text, iconPackFilledObjectId),
    )
    assertTrue(
      "the `Icons.Default`-style alias `val` must be registered (the alias hop's receiver push)",
      containsIntConstant(text, iconPackDefaultValId),
    )
    assertFalse(
      "an extension `var` must not get a getter registration — the `val`-only guard binds in both forms",
      containsIntConstant(text, iconPackSlotGetterId),
    )
    // Mirror-guard rejects.
    assertFalse("an unstable-return factory must be skipped", containsIntConstant(text, makeThingId))
    assertFalse("a REIFIED inline factory must be skipped (a plain inline one registers)", containsIntConstant(text, makeInlineId))
    // An inline fn with a lambda param and an own-`T` return registers, in the stdlib and in a module; a class type
    // parameter's return registers too, since the invoker erases it like the own one. A function value's `invoke`
    // returns its class's `R` as well, and is refused by name: calling one is op-50's job.
    assertTrue("stdlib `find` must be registered (inline, lambda param, `T?` return)", containsIntConstant(text, stdlibFindId))
    assertTrue("`pick` must be registered (the same shape, module-declared)", containsIntConstant(text, pickId))
    assertTrue("`Box.first` must be registered (a class type parameter's return, erased)", containsIntConstant(text, boxFirstId))
    assertTrue("`Map.get` must be registered (`V?`, the class's parameter)", containsIntConstant(text, mapGetId))
    assertFalse("`Function1.invoke` must not be registered (op-50 calls a function value)", containsIntConstant(text, function1InvokeId))
    assertFalse("a `var` property must not get a getter registration", containsIntConstant(text, uiStateCountGetterId))
    assertFalse(
      "a factory referenced only OUTSIDE composable bodies must not be collected",
      containsIntConstant(text, onlyOutsideId),
    )
  }

  /**
   * Omitted-slot ids: the registrar half of the beyond-cap mid-omission. A callee with more defaulted params than the
   * sentinel ladder can enumerate gets one registration per omitted-slot shape, keyed by the exact id the
   * producer hashes for the same call, so a stream and its invoker meet on the shape rather than on a shared
   * numeric cap.
   *
   * It also pins the two bounds that keep the superset from becoming exponential: shapes are drawn from the
   * slots this module actually supplies (a never-supplied slot registers nothing), and a callee at or below the
   * cap is untouched, because its one sentinel-ladder registration already covers every subset and is strictly
   * more edit-robust.
   */
  /**
   * The enclosing-chain visibility walk. A public `object`/`val` nested inside a file-private object has a public
   * visibility word but a file-local klib `IdSignature`, because effective visibility is a property of the whole
   * chain. A one-level visibility check would admit it, so this registrar would emit a reference the KN linker
   * cannot resolve, and partial linkage puts the resulting `IrLinkageError` throw inside the registrar body:
   * registration succeeds and the throw fires at render. That is strictly worse than an honest bail, and
   * invisible to any count-based check.
   *
   * The `PublicHolder` twin is the control: identical nesting depth, clean chain, must still register. So a
   * regression that simply stopped admitting nested objects would fail this test rather than pass it.
   *
   * Discriminator: revert `isAutoVisible(IrClass)` to the one-level `isAutoVisible(cls.visibility)` at the
   * `autoObjects` / `autoSingletonValEntry` sites and the two `assertFalse`s go red.
   */
  @Test fun `blanket refuses a container whose enclosing chain passes through a private link`() {
    val lib = compileLib("chain-lib")
    assertTrue("lib compile must succeed: ${lib.errors}", lib.exitOk)
    val app = compileApp("chain-app", lib, blanket = true)
    assertTrue("app compile must succeed: ${app.errors}", app.exitOk)

    val text = allEmittedText(app)
    assertFalse(
      "an object nested in a file-private object must NOT be registered (its klib signature is file-local, " +
        "so the registrar's reference becomes a render-time IrLinkageError)",
      containsIntConstant(text, privateOuterNestedObjectId),
    )
    assertFalse(
      "a val of an object nested in a file-private object must NOT be registered",
      containsIntConstant(text, privateOuterNestedTokenId),
    )
    // The control (same shape, reachable chain) must be unaffected.
    assertTrue(
      "a nested object under a PUBLIC chain must still be registered",
      containsIntConstant(text, publicHolderNestedObjectId),
    )
    assertTrue(
      "a val of a nested object under a PUBLIC chain must still be registered",
      containsIntConstant(text, publicHolderNestedTokenId),
    )
  }

  @Test fun `blanket registers an omitted-slot shape per observed subset beyond the sentinel cap`() {
    val lib = compileLib("omitted-slot-lib")
    assertTrue("lib compile must succeed: ${lib.errors}", lib.exitOk)
    val app = compileApp("omitted-slot-app", lib, blanket = true)
    assertTrue("app compile must succeed: ${app.errors}", app.exitOk)
    val text = allEmittedText(app)

    // The two shapes the module's call sites actually emit; without these the streams install-reject.
    assertTrue(
      "bigSpec(e = 7) must register its omitted-slot shape",
      containsIntConstant(text, bigSpecOmitForSlot4Id),
    )
    assertTrue(
      "bigSpec(b = 8) must register its omitted-slot shape",
      containsIntConstant(text, bigSpecOmitForSlot1Id),
    )
    // The one-argument neighbourhood: adding the other slot the module already names is the edit a user makes at
    // such a call site, and only a shipped shape can be installed.
    assertTrue(
      "adding the other observed slot must stay registered (Hamming-1 neighbour of an observed set)",
      containsIntConstant(text, bigSpecOmitForSlots14Id),
    )
    // ...but only around what is observed: slot 0 is never supplied in this module, so its shape is not
    // registered. This keeps the neighbourhood from re-creating the 2^N the cap exists to forbid.
    assertFalse(
      "a slot this module never supplies must not register a shape",
      containsIntConstant(text, bigSpecOmitForSlot0Id),
    )
    // Supplying nothing is a contiguous prefix, so the producer serves it with the plain contract id and a short
    // argCount; an `@`-keyed registration for it could never be reached and must not be minted.
    assertFalse(
      "a contiguous-prefix supplied set has no mid-omission — it must not mint an omitted-slot id",
      containsIntConstant(text, bigSpecOmitAllId),
    )
    // At or below the cap, no omitted-slot id is emitted; the sentinel ladder still owns that shape.
    assertFalse(
      "a 2-defaulted callee must keep the sentinel ladder, not an omitted-slot id",
      containsIntConstant(text, localSpecOmittedSlotId),
    )
  }

  /**
   * Omitted-slot ids: the shared id golden. `:interpreter-compiler-pre` pins the same three literals in
   * [OmittedSlotIdMirror] against the op-stream its producer emits for the same declaration and call shape,
   * so a change to the separator, the ordering, or the definition of "omitted" in either half breaks both suites.
   * The per-module tests above cannot catch that on their own: they assert each half against its own fixture,
   * which stays green while the two halves disagree.
   */
  @Test fun `the registered omitted-slot id matches the shared cross-module golden`() {
    // The oracle must be self-consistent before it is used as evidence.
    assertEquals(
      "the oracle's own derivation must reproduce the golden id string",
      OmittedSlotIdOracle.GOLDEN_ID_STRING,
      OmittedSlotIdOracle.GOLDEN_CONTRACT + "@" +
        OmittedSlotIdOracle.omittedFor(5, setOf(1)).joinToString(","),
    )
    assertEquals(
      "the pinned golden int must be the hash of the pinned golden string",
      OmittedSlotIdOracle.GOLDEN_ID,
      OmittedSlotIdOracle.GOLDEN_ID_STRING.hashCode(),
    )

    val lib = compileLib("omitted-slot-golden-lib")
    assertTrue("lib compile must succeed: ${lib.errors}", lib.exitOk)
    val app = compileApp("omitted-slot-golden-app", lib, blanket = true)
    assertTrue("app compile must succeed: ${app.errors}", app.exitOk)
    assertTrue(
      "the registrar must register the SHARED golden id for `spec5(b = 7)` — the producer emits exactly it",
      containsIntConstant(allEmittedText(app), OmittedSlotIdOracle.GOLDEN_ID),
    )
  }

  @Test fun `marker mode does not auto-register anything`() {
    val lib = compileLib("autoreg-marker-lib")
    assertTrue("lib compile must succeed: ${lib.errors}", lib.exitOk)
    val app = compileApp("autoreg-marker-app", lib, blanket = false)
    assertTrue("app compile must succeed: ${app.errors}", app.exitOk)
    val text = allEmittedText(app)
    assertFalse("marker mode must NOT auto-register factories", containsIntConstant(text, specsOfId))
    assertFalse("marker mode must NOT auto-register singletons", containsIntConstant(text, tokensPrimaryId))
    assertFalse("marker mode must NOT auto-register getters", containsIntConstant(text, uiStateTitleGetterId))
  }
}
