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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * IR-level unit tests for [RememberSaveablePromoter] (iOS state preservation). Compiles a snippet against
 * tiny Compose stubs (test classpath) with the promote pass on/off and asserts which `remember` call sites
 * became `rememberSaveable` in the emitted IR.
 */
class RememberSaveablePromoterTest {

  // One snippet exercising every promotable/non-promotable shape. All functions are plain (not
  // `@Composable`): the promoter matches `remember` by package+name, so composition context is
  // irrelevant to the rewrite under test.
  private val snippet = mapOf(
    "Fixtures.kt" to """
      import androidx.compose.runtime.MutableState
      import androidx.compose.runtime.mutableStateOf
      import androidx.compose.runtime.mutableStateListOf
      import androidx.compose.runtime.mutableStateMapOf
      import androidx.compose.runtime.remember
      import androidx.compose.runtime.saveable.Saver
      import androidx.compose.runtime.saveable.rememberSaveable
      import androidx.compose.runtime.snapshots.SnapshotStateList
      import androidx.compose.runtime.snapshots.SnapshotStateMap
      import kotlinx.serialization.KSerializer
      import kotlinx.serialization.Serializable

      enum class Dir { N, S }
      // A couple of fields → proves the saver carries a whole domain object, not just a counter.
      // The hand-written companion `serializer()` mimics the kotlinx-serialization-generated accessor
      // the promoter resolves in IR (see SerializationStubs.kt).
      @Serializable data class Vec(val x: Int, val y: Int) {
        companion object { fun serializer(): KSerializer<Vec> = TODO() }
      }
      // @Serializable but NO companion serializer() accessor (e.g. a dependency type without one) →
      // the promoter can't resolve the serializer → defensive plain-remember floor.
      @Serializable class NoSer(val x: Int)
      class Plain(val x: Int)
      class FakeScope   // stands in for a non-serializable CoroutineScope
      // The two shapes the refusal REPORT exists for: Kotlin's own markers for "this is a value".
      // `Dp` stands in for androidx's `Dp`/`Color`/`TextUnit` — a value class the codec cannot rebuild,
      // and the single most surprising thing to lose because it looks exactly like ordinary state.
      @JvmInline value class Dp(val v: Float)
      data class UiState(val n: Int)   // a data class WITHOUT @Serializable → no saver to build

      fun promotePrimitive(): Int = remember { 0 }
      fun promoteMutableState(): MutableState<Int> = remember { mutableStateOf(0) }
      fun promoteString(): String = remember { "hi" }
      //  plain enum + MutableState of one → the hotswan enum savers (resolving Dir.values() in IR).
      fun promoteEnum(): Dir = remember { Dir.N }
      fun promoteEnumState(): MutableState<Dir> = remember { mutableStateOf(Dir.N) }
      // — Set<enum> + MutableState<Set<enum>> → the hotswan enum-set savers (name-reduction,
      // resolving Dir.values() in IR). The state one is the exact imageviewer `Set<FilterType>` shape.
      fun promoteEnumSet(): Set<Dir> = remember { setOf(Dir.N) }
      fun promoteEnumSetState(): MutableState<Set<Dir>> = remember { mutableStateOf(emptySet<Dir>()) }
      //  @Serializable domain object + MutableState of one → the hotswan serializable savers.
      fun promoteSerializable(): Vec = remember { Vec(1, 2) }
      fun promoteSerializableState(): MutableState<Vec> = remember { mutableStateOf(Vec(1, 2)) }
      fun promoteList(): List<Int> = remember { listOf(1, 2, 3) }
      fun promoteMutableStateOfList(): MutableState<List<Int>> = remember { mutableStateOf(listOf(1)) }
      // — Set<primitive> rides autoSaver (the codec's T_SET round-trips the live Set); NO hotswan saver.
      fun promoteSetOfInt(): Set<Int> = remember { setOf(1, 2, 3) }
      fun promoteMutableStateOfSet(): MutableState<Set<Int>> = remember { mutableStateOf(setOf(1, 2, 3)) }
      //  every remember overload (0/1/2/3 explicit keys + vararg-spread) preserved into inputs.
      fun promoteNoKey(): Int = remember { 0 }
      fun promoteOneKey(): Int = remember(1) { 0 }
      fun promoteKeyed(): Int = remember(1, 2) { 0 }
      fun promoteThreeKeys(): Int = remember(1, 2, 3) { 0 }
      fun promoteSpread(arr: Array<Any?>): Int = remember(*arr) { 0 }
      //  snapshot collections routed through the hotswan Saver (autoSaver can't round-trip them).
      fun promoteSnapshotStateList(): SnapshotStateList<Int> = remember { mutableStateListOf(1, 2, 3) }
      fun promoteSnapshotStateMap(): SnapshotStateMap<String, Int> = remember { mutableStateMapOf("a" to 1) }
      fun skipScope(): FakeScope = remember { FakeScope() }
      fun skipPlain(): Plain = remember { Plain(1) }
      fun skipNullable(): String? = remember { null as String? }
      fun skipMutableStateOfPlain(): MutableState<Plain> = remember { mutableStateOf(Plain(1)) }
      //  @Serializable with an unresolvable serializer stays a plain remember (defensive floor).
      fun skipSerializableWithoutSerializer(): NoSer = remember { NoSer(1) }
      //  a List of enum has no per-element enum saver → left plain (enum removed from autoSaver recurse).
      fun skipListOfEnum(): List<Dir> = remember { listOf(Dir.N) }
      //  a NULLABLE-inner MutableState<enum?> can't feed the `E : Enum<E>` saver → plain-remember floor.
      fun skipMutableStateOfNullableEnum(): MutableState<Dir?> = remember { mutableStateOf(null as Dir?) }
      //  a snapshot collection of a NON-serializable element is left plain (allowlist recurse).
      fun skipSnapshotStateListOfPlain(): SnapshotStateList<Plain> = remember { mutableStateListOf(Plain(1)) }
      // — a Set of a NON-serializable element is left plain (allowlist recurse; not an enum set).
      fun skipSetOfPlain(): Set<Plain> = remember { setOf(Plain(1)) }
      // VALUE-shaped refusals — the band the report WARNS about (see the refusal-report test).
      fun skipValueClass(): Dp = remember { Dp(8f) }
      fun skipStateOfValueClass(): MutableState<Dp> = remember { mutableStateOf(Dp(8f)) }
      fun skipDataClass(): UiState = remember { UiState(1) }

      // ── — a USER-WRITTEN `rememberSaveable` riding the DEFAULT `autoSaver()` ──
      // `autoSaver` is the identity (`save = { it }`), so the app's live value reaches HotSwanStateCodec
      // verbatim. The codec has no enum / @Serializable / snapshot-collection leaf, so it writes a bare
      // T_NULL and the slot resets on EVERY warm restart. Rebuilding the value needs its class, which KN
      // cannot recover at runtime (`enumValues<T>()` is a reified @TypedIntrinsic the BACKEND resolves) —
      // so the same dedicated saver the plain-`remember` equivalents get must be injected HERE too.
      fun saveableEnum(): Dir = rememberSaveable { Dir.N }
      fun saveableEnumState(): MutableState<Dir> = rememberSaveable { mutableStateOf(Dir.N) }
      fun saveableEnumSet(): Set<Dir> = rememberSaveable { setOf(Dir.N) }
      fun saveableEnumSetState(): MutableState<Set<Dir>> = rememberSaveable { mutableStateOf(emptySet<Dir>()) }
      fun saveableSerializable(): Vec = rememberSaveable { Vec(1, 2) }
      fun saveableSnapshotList(): SnapshotStateList<Int> = rememberSaveable { mutableStateListOf(1, 2, 3) }
      // The source call's own `inputs` must survive the re-target (it is a vararg, like remember's keys).
      fun saveableEnumKeyed(): Dir = rememberSaveable(1, 2) { Dir.N }

      // ── negatives — must be left EXACTLY as written ──
      // (a) the user supplied their OWN Saver: they DEFINED the save contract for that slot. Substituting
      //     HotSwan's would restore a value they never agreed to encode — worse than a clean reset.
      fun skipSaveableUserSaver(s: Saver<Dir, Any>): Dir = rememberSaveable(saver = s) { Dir.N }
      fun skipSaveableUserStateSaver(s: Saver<Dir, Any>): MutableState<Dir> =
        rememberSaveable(stateSaver = s) { mutableStateOf(Dir.N) }
      // (b) a type `autoSaver` already round-trips — a rewrite is a semantic no-op that would only move
      //     the call's `currentCompositeKeyHashCode`, i.e. relocate a slot that works today.
      fun skipSaveablePrimitive(): Int = rememberSaveable { 0 }
      fun skipSaveableString(): String = rememberSaveable { "hi" }
      fun skipSaveableStateOfList(): MutableState<List<Int>> = rememberSaveable { mutableStateOf(listOf(1)) }
      // (c) a type NOTHING can reconstruct — stays dropped rather than guessed at.
      fun skipSaveablePlain(): Plain = rememberSaveable { Plain(1) }
      fun skipSaveableSerializableWithoutSerializer(): NoSer = rememberSaveable { NoSer(1) }
      // An EXPLICIT user `key` IS the saved-state key. Whether this promotes depends on which of the two
      // `saver`-carrying overloads `rememberSaveableSymbol` resolved to (only one declares `key`), so the
      // invariant — never DROP it — is what the test asserts, not a fixed outcome.
      fun saveableEnumUserKey(): Dir = rememberSaveable(key = "user-chosen") { Dir.N }
    """.trimIndent(),
  )

  // autoSaver promotions: become rememberSaveable with no explicit saver argument. Includes
  // `Set<primitive>` (the codec's T_SET round-trips the live Set, so no dedicated saver is needed).
  private val autoSaverPromotable = listOf(
    "promotePrimitive", "promoteMutableState", "promoteString",
    "promoteList", "promoteMutableStateOfList",
    "promoteSetOfInt", "promoteMutableStateOfSet",
    "promoteNoKey", "promoteOneKey", "promoteKeyed", "promoteThreeKeys", "promoteSpread",
  )

  // snapshot-collection promotions: become rememberSaveable with a hotswan Saver argument.
  private val snapshotPromotable = mapOf(
    "promoteSnapshotStateList" to "hotswanSnapshotStateListSaver",
    "promoteSnapshotStateMap" to "hotswanSnapshotStateMapSaver",
  )

  // enum promotions: become rememberSaveable with the matching hotswan enum Saver (resolving
  // `Dir.values()` in IR), not autoSaver.
  private val enumPromotable = mapOf(
    "promoteEnum" to "hotswanEnumSaver",
    "promoteEnumState" to "hotswanEnumStateSaver",
  )

  // Set<enum> promotions: become rememberSaveable with the matching hotswan enum-set Saver
  // (resolving `Dir.values()` in IR), not autoSaver (an enum inside a Set is no codec leaf).
  private val enumSetPromotable = mapOf(
    "promoteEnumSet" to "hotswanEnumSetSaver",
    "promoteEnumSetState" to "hotswanEnumSetStateSaver",
  )

  // @Serializable promotions: become rememberSaveable with the matching hotswan serializable Saver
  // (resolving `Vec.serializer()` in IR), not autoSaver.
  private val serializablePromotable = mapOf(
    "promoteSerializable" to "hotswanSerializableSaver",
    "promoteSerializableState" to "hotswanSerializableStateSaver",
  )

  private val nonPromotable = listOf(
    "skipScope", "skipPlain", "skipNullable", "skipMutableStateOfPlain", "skipSnapshotStateListOfPlain",
    "skipSerializableWithoutSerializer", "skipListOfEnum", "skipMutableStateOfNullableEnum",
    "skipSetOfPlain", "skipValueClass", "skipStateOfValueClass", "skipDataClass",
  )

  /**
   * The refusals the report must warn about: Kotlin itself marks each of these types as a value (a
   * `value class`, a `data class`, an `enum`), so losing one is the user's own state silently resetting,
   * not an infrastructure handle being rebuilt.
   */
  private val valueShapedRefusals = listOf(
    "skipValueClass" to "Dp",
    "skipStateOfValueClass" to "MutableState<Dp>",
    "skipDataClass" to "UiState",
    "skipListOfEnum" to "List<Dir>",
    "skipMutableStateOfNullableEnum" to "MutableState<Dir?>",
  )

  /** Refusals that must stay at INFO: live handles nobody expects to survive a process restart. */
  private val quietRefusals = listOf("skipScope", "skipPlain", "skipMutableStateOfPlain", "skipSetOfPlain")

  // User-written `rememberSaveable` on the default autoSaver, re-savered to the dedicated hotswan Saver its
  // type needs. Value = the saver callee, plus the IR accessor that proves the reconstruction data was
  // materialised at compile time (`Dir.values()` / `Vec.serializer()`); null = no accessor.
  private val saveableRepromotable = mapOf(
    "saveableEnum" to ("hotswanEnumSaver" to "values"),
    "saveableEnumState" to ("hotswanEnumStateSaver" to "values"),
    "saveableEnumSet" to ("hotswanEnumSetSaver" to "values"),
    "saveableEnumSetState" to ("hotswanEnumSetStateSaver" to "values"),
    "saveableSerializable" to ("hotswanSerializableSaver" to "serializer"),
    "saveableSnapshotList" to ("hotswanSnapshotStateListSaver" to null),
    "saveableEnumKeyed" to ("hotswanEnumSaver" to "values"),
  )

  // User-written `rememberSaveable` the promoter must leave untouched. Value = the parameter-name
  // signature of the overload the call must still be bound to afterwards.
  private val saveableUntouched = mapOf(
    // (a) user-supplied Saver: their contract.
    "skipSaveableUserSaver" to "inputs,saver,init",
    "skipSaveableUserStateSaver" to "inputs,stateSaver,key,init",
    // (b) already fine on autoSaver: rewriting would only move the save key.
    "skipSaveablePrimitive" to "inputs,init",
    "skipSaveableString" to "inputs,init",
    "skipSaveableStateOfList" to "inputs,init",
    // (c) not reconstructible by anyone: stays dropped, never guessed.
    "skipSaveablePlain" to "inputs,init",
    "skipSaveableSerializableWithoutSerializer" to "inputs,init",
  )

  @Test
  fun promoteOn_serializableRemember_becomesRememberSaveable_nonSerializableUntouched() {
    val result = PreInProcessCompiler.compile(freshWorkDir("promote-on"), snippet, promote = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    for (fn in autoSaverPromotable) {
      val callees = result.calleesIn(fn)
      assertTrue("$fn should have been promoted → rememberSaveable, saw $callees", "rememberSaveable" in callees)
      assertFalse("$fn should NOT still call remember, saw $callees", "remember" in callees)
      // autoSaver path: no hotswan saver injected, only the typed saved-state key.
      assertEquals("$fn calls the state key alone, saw $callees", listOf("hotswanStateKey"), callees.filter { it.startsWith("hotswan") })
    }
    // Snapshot collections promote and inject the matching hotswan saver.
    for ((fn, saver) in snapshotPromotable) {
      val callees = result.calleesIn(fn)
      assertTrue("$fn should be promoted → rememberSaveable, saw $callees", "rememberSaveable" in callees)
      assertFalse("$fn should NOT still call remember, saw $callees", "remember" in callees)
      assertTrue("$fn must inject $saver as its saver, saw $callees", saver in callees)
    }
    // @Serializable promotes, injects the hotswan serializable saver and resolves `serializer()` (proving
    // the companion accessor was found and the call built), never autoSaver.
    for ((fn, saver) in serializablePromotable) {
      val callees = result.calleesIn(fn)
      assertTrue("$fn should be promoted → rememberSaveable, saw $callees", "rememberSaveable" in callees)
      assertFalse("$fn should NOT still call remember, saw $callees", "remember" in callees)
      assertTrue("$fn must inject $saver as its saver, saw $callees", saver in callees)
      assertTrue("$fn must resolve serializer() in IR, saw $callees", "serializer" in callees)
    }
    // A plain enum promotes, injects the hotswan enum saver and resolves `values()` (proving the enum's
    // synthetic `values()` was found in IR and the call built), never autoSaver.
    for ((fn, saver) in enumPromotable) {
      val callees = result.calleesIn(fn)
      assertTrue("$fn should be promoted → rememberSaveable, saw $callees", "rememberSaveable" in callees)
      assertFalse("$fn should NOT still call remember, saw $callees", "remember" in callees)
      assertTrue("$fn must inject $saver as its saver, saw $callees", saver in callees)
      assertTrue("$fn must resolve values() in IR, saw $callees", "values" in callees)
      // An enum goes through the dedicated saver only, never a wasted autoSaver + serializable path.
      assertFalse(
        "$fn must NOT inject a serializable saver, saw $callees",
        callees.any { it.startsWith("hotswanSerializable") },
      )
    }
    // A Set<enum> promotes, injects the hotswan enum-set saver and resolves `values()`; never autoSaver,
    // and never the single-value enum/serializable savers.
    for ((fn, saver) in enumSetPromotable) {
      val callees = result.calleesIn(fn)
      assertTrue("$fn should be promoted → rememberSaveable, saw $callees", "rememberSaveable" in callees)
      assertFalse("$fn should NOT still call remember, saw $callees", "remember" in callees)
      assertTrue("$fn must inject $saver as its saver, saw $callees", saver in callees)
      assertTrue("$fn must resolve values() in IR, saw $callees", "values" in callees)
      assertFalse(
        "$fn must NOT inject a serializable saver, saw $callees",
        callees.any { it.startsWith("hotswanSerializable") },
      )
      // The enum-set saver, not the single-value enum saver (exact-name callees, no substring overlap).
      assertFalse(
        "$fn must NOT inject the single-value enum saver, saw $callees",
        "hotswanEnumSaver" in callees || "hotswanEnumStateSaver" in callees,
      )
    }
    for (fn in nonPromotable) {
      val callees = result.calleesIn(fn)
      assertTrue("$fn should stay plain remember, saw $callees", "remember" in callees)
      assertFalse("$fn should NOT be promoted, saw $callees", "rememberSaveable" in callees)
    }
  }

  /**
   * A user-written `rememberSaveable` on the default `autoSaver()` gets the dedicated saver.
   *
   * `autoSaver` is the identity, so the codec receives the app's live value and, having no enum /
   * `@Serializable` / snapshot-collection leaf, writes a bare `T_NULL`; the slot then resets on every warm
   * restart. The reconstruction data (`Dir.values()`, `Vec.serializer()`) exists only at compile time,
   * because Kotlin/Native's `enumValues<T>()` is a `reified` `@TypedIntrinsic` the backend resolves from a
   * statically known type, so nothing at runtime can recover it from an observed value. The rewrite needs
   * nothing from the user: the pass is on by default for iOS-simulator `main` compilations.
   */
  @Test
  fun promoteOn_userWrittenRememberSaveableOnAutoSaver_getsTheDedicatedSaver() {
    val result = PreInProcessCompiler.compile(freshWorkDir("saveable-repromote"), snippet, promote = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    for ((fn, expected) in saveableRepromotable) {
      val (saver, accessor) = expected
      val callees = result.calleesIn(fn)
      assertTrue("$fn must inject $saver as its saver, saw $callees", saver in callees)
      if (accessor != null) {
        assertTrue(
          "$fn must resolve $accessor() in IR — that is the compile-time reconstruction data KN cannot " +
            "recover at runtime, saw $callees",
          accessor in callees,
        )
      }
      // The `saver` slot is now filled: the discriminator that the call was genuinely re-savered rather
      // than merely still being named `rememberSaveable`.
      val shape = result.saveableShapeIn(fn)
      assertTrue("$fn must bind an overload that HAS a saver slot, saw $shape", shape?.params?.contains("saver") == true)
      assertTrue("$fn's saver slot must be FILLED, saw $shape", shape?.saverFilled == true)
    }
    // The source call's own `inputs` survive the re-target, followed by its type fingerprint.
    assertEquals(PreInProcessCompiler.InputsShape(3, false), result.inputsShapeIn("saveableEnumKeyed"))
    assertEquals(PreInProcessCompiler.InputsShape(1, false), result.inputsShapeIn("saveableEnum"))
  }

  /**
   * The three reasons a user `rememberSaveable` must be left untouched, pinned by the bound overload's
   * parameter signature (the callee name is `rememberSaveable` either way, so only the signature
   * distinguishes "untouched" from "re-targeted"):
   *
   * (a) the user passed their own `saver`/`stateSaver`: a wrong-value restore is worse than a clean reset;
   * (b) the type already round-trips on `autoSaver`: a rewrite is a no-op that would still move the call's
   *     `currentCompositeKeyHashCode`, relocating a slot that works;
   * (c) the type is reconstructible by nobody: it stays dropped rather than guessed at.
   */
  @Test
  fun promoteOn_userWrittenRememberSaveable_isLeftAloneWhenItMustBe() {
    val result = PreInProcessCompiler.compile(freshWorkDir("saveable-untouched"), snippet, promote = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    for ((fn, expectedParams) in saveableUntouched) {
      val callees = result.calleesIn(fn)
      assertFalse(
        "$fn must NOT have a hotswan saver injected, saw $callees",
        callees.any { it.startsWith("hotswan") },
      )
      assertEquals(
        "$fn must still be bound to the overload the user wrote (a re-target would move its save key)",
        expectedParams,
        result.saveableShapeIn(fn)?.params,
      )
    }
    // The user's own saver stays exactly where they put it.
    assertTrue(
      "skipSaveableUserSaver's saver slot must still hold the USER's saver",
      result.saveableShapeIn("skipSaveableUserSaver")?.saverFilled == true,
    )

    // Key safety: an explicit `key` is the saved-state key, so it must never be silently dropped.
    // [preferredRememberSaveableOverload] makes the overload choice independent of `referenceFunctions`'
    // iteration order (only one `saver`-carrying overload declares `key`, and `promote` refuses to re-target
    // a keyed call onto the other), so the keyed call is promoted onto the `key`-carrying overload, key intact.
    val keyed = result.saveableShapeIn("saveableEnumUserKey") ?: error("no rememberSaveable for the keyed fn")
    assertTrue(
      "a user-supplied `key` must survive the promote (shape=$keyed) — dropping it would relocate the very " +
        "slot this pass exists to preserve",
      keyed.keyFilled,
    )
    // The user's key is the user's chosen identity, so it gets no typed key and no fingerprint input either.
    assertFalse("the user-keyed call gets no typed key", "hotswanStateKey" in result.calleesIn("saveableEnumUserKey"))
    assertEquals(PreInProcessCompiler.InputsShape(0, false), result.inputsShapeIn("saveableEnumUserKey"))
    assertTrue(
      "the resolution is deterministic now, so the keyed call MUST be bound to the `key`-carrying " +
        "overload (a `key`-less one would have forced the promote to bail), saw $keyed",
      keyed.params.split(",").contains("key"),
    )
  }

  /**
   * The overload choice must not depend on `IrPluginContext.referenceFunctions`' iteration order. Two
   * upstream overloads pass the `vararg` + `saver` + `init` filter, `(inputs, saver, key, init)` and
   * `(inputs, saver, init)`, and taking the first match would let the symbol-table layout decide. Only one
   * declares `key`, and `promote` refuses to re-target a call carrying an explicit user `key` onto an
   * overload that has none, so the same source could promote or not promote between compiles.
   */
  @Test
  fun `the rememberSaveable overload choice is order-independent`() {
    val withKey = listOf("inputs", "saver", "key", "init")
    val withoutKey = listOf("inputs", "saver", "init")
    fun pick(candidates: List<List<String>>): List<String>? =
      preferredRememberSaveableOverload(candidates)?.let { candidates[it] }

    assertEquals("the `key`-carrying overload wins", withKey, pick(listOf(withKey, withoutKey)))
    assertEquals(
      "…and it still wins when the candidates arrive in the other order — that is the whole point",
      withKey,
      pick(listOf(withoutKey, withKey)),
    )
    // Degenerate inputs must not throw or invent a candidate.
    assertEquals("a lone candidate is chosen as-is", withoutKey, pick(listOf(withoutKey)))
    assertEquals("no candidate ⇒ the pass stays inert", null, pick(emptyList()))
    // Total order: candidates indistinguishable by `key` and arity are still resolved deterministically.
    val a = listOf("inputs", "saver", "init")
    val b = listOf("inputs", "saver", "calc")
    assertEquals(pick(listOf(a, b)), pick(listOf(b, a)))
  }

  /**
   * Idempotence: running the pass over its own output must be a fixed point. A promoted call is a
   * `rememberSaveable` with its `saver` slot filled, which [defaultSaverSaveable] rejects; an
   * `autoSaver`-promoted one has an empty slot but a type that needs no dedicated saver, which the
   * DEFAULT_SAVER_SAVEABLE branch bails on.
   */
  @Test
  fun promoteOn_isAFixedPoint_whenRunOverItsOwnOutput() {
    val once = PreInProcessCompiler.compile(freshWorkDir("fixedpoint-1"), snippet, promote = true)
    assertTrue("compile failed: ${once.messages}", once.success)
    // `visitCall` transforms children first, so a promoted node built by an inner visit is re-examined by
    // nothing. A second compile of the same sources with the pass on must produce the identical shape map,
    // and every promoted call must be one the matcher would now refuse (saver filled) or bail on (autoSaver
    // + no dedicated saver need).
    val twice = PreInProcessCompiler.compile(freshWorkDir("fixedpoint-2"), snippet, promote = true)
    assertTrue("compile failed: ${twice.messages}", twice.success)
    assertEquals(
      "the promote must be deterministic — the same input yields the same bound overloads + saver slots",
      once.rememberSaveableShapes,
      twice.rememberSaveableShapes,
    )
    for ((fn, expected) in saveableRepromotable) {
      val shape = once.saveableShapeIn(fn) ?: error("no rememberSaveable recorded for $fn")
      assertTrue(
        "$fn's promoted call must have a FILLED saver slot, which the matcher refuses → fixed point " +
          "(expected saver ${expected.first}), saw $shape",
        shape.saverFilled,
      )
    }
  }

  @Test
  fun promoteOn_allRememberOverloads_carryKeysIntoInputs() {
    // 0/1/2/3 explicit keys and a vararg spread are each preserved into rememberSaveable's `inputs` vararg
    // with the exact element count; a spread stays a spread (not silently dropped).
    val result = PreInProcessCompiler.compile(freshWorkDir("overloads"), snippet, promote = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    // Every promoted call's inputs end with its type fingerprint, after the keys.
    assertEquals(PreInProcessCompiler.InputsShape(1, false), result.inputsShapeIn("promoteNoKey"))
    assertEquals(PreInProcessCompiler.InputsShape(2, false), result.inputsShapeIn("promoteOneKey"))
    assertEquals(PreInProcessCompiler.InputsShape(3, false), result.inputsShapeIn("promoteKeyed"))
    assertEquals(PreInProcessCompiler.InputsShape(4, false), result.inputsShapeIn("promoteThreeKeys"))
    // `remember(*arr) { … }`: the spread element must survive into `inputs`.
    assertEquals(PreInProcessCompiler.InputsShape(2, true), result.inputsShapeIn("promoteSpread"))
  }

  /**
   * Every promoted state carries its type fingerprint twice, as its last input and in its saved-state key
   * (`hotswanStateKey(<ordinal>, <fp>)`), the same value in both. It follows the remembered type, so a state
   * edited from `Int` to `String` at one place starts fresh while an edited initial value (the same type)
   * keeps its state. The ordinal counts the keyed calls of one function, so same-type siblings never share a
   * key, and a lambda counts its own. The saver is untouched: the saved value keeps the form any reader reads.
   */
  @Test
  fun promoteOn_everyPromotedStateCarriesItsTypeInItsInputAndItsKey() {
    val types = mapOf(
      "typeInt" to "remember { mutableStateOf(0) }",
      "typeIntEdited" to "remember { mutableStateOf(5) }",
      "typeString" to "remember { mutableStateOf(\"x\") }",
      "typeListOfInt" to "remember { mutableStateOf(listOf(1)) }",
      "typeListOfString" to "remember { mutableStateOf(listOf(\"a\")) }",
    )
    val source = mapOf(
      "Types.kt" to (
        "import androidx.compose.runtime.mutableStateOf\nimport androidx.compose.runtime.remember\n" +
          types.entries.joinToString("\n") { (fn, body) -> "fun $fn() = $body" } +
          "\nfun siblings(): Any {\n  val a = remember { mutableStateOf(1) }\n  val b = remember { mutableStateOf(\"b\") }\n" +
          "  val inner = { remember { mutableStateOf(3) } }\n  return listOf(a, b, inner)\n}\n"
        ),
    )
    val result = PreInProcessCompiler.compile(freshWorkDir("typed-fingerprints"), source, promote = true)
    assertTrue("compile failed: ${result.messages}", result.success)
    val fp = types.keys.associateWith { fn ->
      val input = result.intConstArgs["$fn::rememberSaveable#inputs"].orEmpty()
      assertEquals("$fn: the key is ordinal 0 and the input's fingerprint", listOf(0) + input, result.intArgsOf(fn, "hotswanStateKey"))
      assertFalse("$fn: no saver is injected for autoSaver", result.calleesIn(fn).any { it.endsWith("Saver") })
      input.single()
    }
    assertEquals("a value edit keeps the fingerprint", fp["typeInt"], fp["typeIntEdited"])
    assertNotEquals("Int and String differ", fp["typeInt"], fp["typeString"])
    assertNotEquals("type arguments count", fp["typeListOfInt"], fp["typeListOfString"])
    assertEquals(
      "siblings: ordinals 0 and 1, each with its own type",
      listOf(0, fp.getValue("typeInt"), 1, fp.getValue("typeString")),
      result.intArgsOf("siblings", "hotswanStateKey"),
    )
    assertEquals("a lambda counts its own calls", listOf(0, fp.getValue("typeInt")), result.intArgsOf("<anonymous>", "hotswanStateKey"))

    // The kill switch (`typedState=false`): no fingerprint input and no key on any call.
    val off = PreInProcessCompiler.compile(freshWorkDir("typed-fingerprints-off"), source, promote = true, typedState = false)
    assertTrue("compile failed: ${off.messages}", off.success)
    for (fn in types.keys + "siblings") {
      assertTrue("$fn: still promoted with the switch off", "rememberSaveable" in off.calleesIn(fn))
      assertEquals("$fn: no fingerprint input", emptyList<Int>(), off.intConstArgs["$fn::rememberSaveable#inputs"].orEmpty())
      assertFalse("$fn: no key", "hotswanStateKey" in off.calleesIn(fn))
    }
  }

  @Test
  fun promoteOff_everythingStaysRemember() {
    val result = PreInProcessCompiler.compile(freshWorkDir("promote-off"), snippet, promote = false)
    assertTrue("compile failed: ${result.messages}", result.success)

    val allFns = autoSaverPromotable + snapshotPromotable.keys + serializablePromotable.keys +
      enumPromotable.keys + enumSetPromotable.keys + nonPromotable
    for (fn in allFns) {
      val callees = result.calleesIn(fn)
      assertTrue("$fn should stay remember when promote=off, saw $callees", "remember" in callees)
      assertFalse("$fn must NOT be rememberSaveable when promote=off, saw $callees", "rememberSaveable" in callees)
    }
    // The user-written `rememberSaveable`s stay `rememberSaveable`, but with the pass off none may carry a
    // hotswan saver, and each must still be bound to the overload the user wrote. This A/B half makes the
    // promote-on assertions attributable to the pass and not to the fixtures.
    for (fn in saveableRepromotable.keys + saveableUntouched.keys) {
      val callees = result.calleesIn(fn)
      assertTrue("$fn should still be rememberSaveable when promote=off, saw $callees", "rememberSaveable" in callees)
      assertFalse(
        "$fn must NOT have a hotswan saver when promote=off, saw $callees",
        callees.any { it.startsWith("hotswan") },
      )
    }
    for ((fn, expectedParams) in saveableUntouched) {
      assertEquals(
        "$fn must be bound to the same overload with the pass off as with it on (it is never rewritten)",
        expectedParams,
        result.saveableShapeIn(fn)?.params,
      )
    }
  }

  // ── refusal reporting ────────────────────────────────────────────────────────────────────────────────

  /**
   * A `remember` this pass refuses must not vanish without a trace.
   *
   * A refused call site emits no save code: nothing registers with the `SaveableStateRegistry`, so at
   * runtime it can neither be dropped by `HotSwanStateCodec` (which only sees registered values) nor
   * spotted by the key-drift detector (which only compares registered keys). The compile is the only place
   * the refusal can be reported, because it is a compile-time decision about a call site that emits nothing
   * at runtime to observe.
   */
  @Test
  fun promoteOn_everyRefusedPlainRemember_isReportedWithFileLineScopeAndType() {
    val result = PreInProcessCompiler.compile(freshWorkDir("refusal-report"), snippet, promote = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    val warning = result.messages.singleOrNull {
      it.startsWith("WARNING: [HotSwan v2]") && "cannot persist" in it
    } ?: throw AssertionError(
      "expected exactly ONE aggregate warning naming the value-shaped refusals, saw: ${result.messages}",
    )

    for ((fn, type) in valueShapedRefusals) {
      assertTrue("the report must name the composable `$fn`, got: $warning", fn in warning)
      assertTrue("the report must name the refused type `$type`, got: $warning", "remember<$type>" in warning)
    }
    // file:line, without which the report is a list of names a developer still has to go hunting for.
    assertTrue("the report must locate each refusal in the source, got: $warning", "Fixtures.kt:" in warning)
    // …and the remedy, because "your state resets" without "here is what to do" is only half a report.
    assertTrue("the report must say how to fix it, got: $warning", "@Serializable" in warning)
  }

  /**
   * The severity split keeps the report usable rather than ignored. Refusing
   * `remember { CoroutineScope(…) }` / `FocusRequester()` / `Animatable(…)` is correct and expected: those
   * are live handles that are supposed to be rebuilt. Warning about them on every build would teach a user
   * to skip HotSwan's warnings, so they are counted (INFO) but never warned about.
   */
  @Test
  fun promoteOn_refusedInfrastructureHandles_areCountedButDoNotWarn() {
    val result = PreInProcessCompiler.compile(freshWorkDir("refusal-severity"), snippet, promote = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    val warning = result.messages.single { it.startsWith("WARNING: [HotSwan v2]") && "cannot persist" in it }
    for (fn in quietRefusals) {
      assertFalse("`$fn` is an infrastructure handle and must NOT warn, got: $warning", fn in warning)
    }

    val info = result.messages.single { it.startsWith("INFO: [HotSwan v2] rememberSaveable promote:") }
    // The ratio covers the whole plain-`remember` population (promoted and refused), so the quiet band is
    // accounted for even though it does not warn.
    val promoted = Regex("promote: (\\d+)/(\\d+)").find(info)
      ?: throw AssertionError("the INFO line must carry a promoted/total ratio, got: $info")
    val (promotedCount, total) = promoted.destructured
    assertEquals(
      "every plain `remember` in the fixture is either promoted or refused",
      autoSaverPromotable.size + snapshotPromotable.size + enumPromotable.size +
        enumSetPromotable.size + serializablePromotable.size + nonPromotable.size,
      total.toInt(),
    )
    assertEquals(
      "the refused ones are exactly the non-promotable fixtures",
      nonPromotable.size,
      total.toInt() - promotedCount.toInt(),
    )
    assertTrue("the INFO line must say what refusal COSTS, got: $info", "RESET" in info)
    // A refused type appears in the histogram even when it is too quiet to warn about.
    assertTrue("the histogram must cover the quiet band too, got: $info", "FakeScope" in info)
  }

  /**
   * A/B half: with the pass off nothing is promoted and nothing is refused, so the refusal report must be
   * silent. Without this, a report that fired unconditionally would look identical to one that genuinely
   * measured the pass.
   */
  @Test
  fun promoteOff_emitsNoRefusalReportAtAll() {
    val result = PreInProcessCompiler.compile(freshWorkDir("refusal-off"), snippet, promote = false)
    assertTrue("compile failed: ${result.messages}", result.success)
    assertTrue(
      "the promote pass is not registered, so it must say nothing at all, saw: ${result.messages}",
      result.messages.none { "[HotSwan v2] rememberSaveable promote" in it || "cannot persist" in it },
    )
  }

  private fun freshWorkDir(name: String): File =
    File("build/promoter-test/$name-${System.nanoTime()}").apply {
      deleteRecursively()
      mkdirs()
    }
}
