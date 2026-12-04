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
package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.snapshots.Snapshot
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * What a reload does, and cannot do, to a `LaunchedEffect` whose key did not change (iOS leg).
 *
 * The two legs differ here, and the limitation is pinned rather than "fixed": the first half of it is
 * Compose, not hotswan.
 *
 * ### The contract, in three facts
 *  1. Neither leg restarts a key-unchanged effect. `LaunchedEffect(key1) { block }` is
 *     `remember(key1) { LaunchedEffectImpl(ctx, block) }`; an unchanged key retains the remembered
 *     instance, so nothing is forgotten, nothing is re-`onRemembered`, and the running coroutine is left
 *     alone. A reload must not change that: a screen that re-ran every effect on every save would re-fire
 *     navigation, re-issue network calls and re-play animations.
 *  2. iOS materializes the suspend lambda as a composition-time value. [OP_PUSH_SUSPEND_LAMBDA] (op 42)
 *     builds a real `suspend` function during the composition pass, closing over the nested plain
 *     op-stream (the edited body, ops 43/44 and friends) that was current at build time. A reload does
 *     produce a new block carrying the edit on the next composition, and `remember(key1)` discards it
 *     unread. The block the running effect executes is the one built at the first composition, and
 *     nothing can re-point it.
 *  3. Android differs. There the suspend lambda is a compiled `ContinuationImpl` whose `invokeSuspend` is
 *     resolved late, at each resumption, so hotswan swapping that method body lets an already running
 *     effect pick the edit up when it next resumes. On iOS the body is data captured in a closure, so
 *     there is no late binding. The only escape hatch is a key change, which is fact 1 working for you.
 *
 * ### Why the suspend-lambda tests elsewhere cannot see this
 * [SuspendLambdaInterpreterTest]'s exit stand-in discards the composer and calls `startCoroutine` on
 * every composition, so it launches unconditionally: it shows op 42 produces a runnable lambda, and is
 * blind to whether a keyed `remember` would have handed that lambda over at all.
 *
 * These tests use the interpreter's own keyed remember, [OP_REMEMBER_KEYED_VALUE_SLOT] (op 36) over an
 * [OP_PUSH_PLAIN_LAMBDA0] (op 46) factory, which is the ops encoding of `remember(key) { … }` and runs
 * against the real composer's real slot. The key comparison under test is therefore Compose's, and the
 * exit's only rule is the one `RememberObserver` gives it: launch when, and only when, a new value was
 * remembered.
 */
class KeyedEffectReloadSemanticsTest {

  /** The `LaunchedEffect`-shaped exit: hands over whatever `remember(key)` produced. */
  private val effectExitId = 0x4E11

  /** The op-42 output before any remember, used to show the edit really is re-materialized. */
  private val rawExitId = 0x4E12

  /** The registered plain call the effect body makes; its argument identifies which body version ran. */
  private val recordId = "test.recordEffectBody".hashCode()

  /** Every marker an effect body actually executed, in order. */
  private val ran = ArrayList<String>()

  /** Every block the `remember`-backed exit was handed, in composition order. */
  private val handed = ArrayList<Any?>()

  /** Every block the raw (un-remembered) exit was handed. */
  private val rawHanded = ArrayList<Any?>()

  /** The block the exit has already launched: `RememberObserver.onRemembered` fires once per value. */
  private var launched: Any? = null
  private var launches = 0

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    HotSwanFunctionRegistry.clear()
    ran.clear()
    handed.clear()
    rawHanded.clear()
    launched = null
    launches = 0

    HotSwanFunctionRegistry.register(recordId) { args -> ran.add(args[0] as String) }

    // The effect exit. It models `LaunchedEffectImpl` and nothing else: a value that was just remembered
    // is `onRemembered`, so launch; a value that was retained is not, so leave the running coroutine
    // alone. All key logic lives in op 36 and the real composer slot, so what these tests assert about
    // keys is Compose's behaviour rather than this stand-in's.
    HotSwanExitRegistry.register(effectExitId) { args, _, _ ->
      val block = args[0]
      handed.add(block)
      if (block !== launched) {
        launched = block
        launches++
        startEffect(block)
      }
    }
    // The raw exit captures op 42's output without remembering it, so a test can hold the exact value
    // one composition produced and run it later.
    HotSwanExitRegistry.register(rawExitId) { args, _, _ -> rawHanded.add(args[1]) }
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    HotSwanFunctionRegistry.clear()
    Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
  }

  // ── the contract ────────────────────────────────────────────────────────────────────────────────

  @Test
  fun aReloadWithAnUnchangedKeyDoesNotRestartTheEffect() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, keyedEffectStream(key = "k", marker = "v1")))
    advance()
    assertEquals(listOf("v1"), ran, "the first composition remembers a new block, so it launches")
    assertEquals(1, launches)

    // The edit: same effect key, different body. This is the save the user just made.
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, keyedEffectStream(key = "k", marker = "v2")))
    advance()

    assertEquals(
      listOf("v1"),
      ran,
      "a key-unchanged effect must NOT restart across a reload — that is Compose (`remember(key1)` " +
        "retains the LaunchedEffectImpl), and a reload that re-fired every effect would re-navigate, " +
        "re-request and re-animate on every save",
    )
    assertEquals(1, launches, "nothing was re-remembered, so nothing was re-launched")
  }

  @Test
  fun theEditIsReMaterializedEveryCompositionAndThenDiscardedByTheKeyedRemember() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, keyedEffectStream(key = "k", marker = "v1")))
    advance()
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, keyedEffectStream(key = "k", marker = "v2")))
    advance()

    // The limitation. The reload did reach op 42 (the second composition built a new suspend lambda over
    // the edited body), and `remember(key1)` handed the old one back instead, unread. So the edit is not
    // missing, it is unreachable; there is no re-pointing step on this leg because the body is data
    // closed over at build time, not a late-bound `invokeSuspend`.
    assertEquals(2, handed.size, "the block-holding EXIT must have run once per composition")
    assertSame(
      handed[0],
      handed[1],
      "the keyed remember must hand back the block built at the FIRST composition — this identity IS " +
        "the reason a running effect can never see the edit on iOS",
    )
  }

  @Test
  fun anAlreadyMaterializedBlockKeepsRunningTheBodyItWasBuiltWith() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    // No remember here: the raw exit captures exactly what op 42 produced, per composition.
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, rawEffectStream(key = "k", marker = "v1")))
    advance()
    val builtFromV1 = assertNotNull(rawHanded.getOrNull(0), "op-42 must have produced a lambda")

    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, rawEffectStream(key = "k", marker = "v2")))
    advance()
    val builtFromV2 = assertNotNull(rawHanded.getOrNull(1), "the reload must re-materialize the lambda")

    // The reload genuinely produced a different value carrying the edit...
    assertTrue(builtFromV1 !== builtFromV2, "a reload must materialize a NEW lambda, not reuse the old")
    startEffect(builtFromV2)
    assertEquals(listOf("v2"), ran, "the freshly materialized block runs the EDITED body")

    // ...but the one a running effect is holding is frozen at its build. On Android the same edit would
    // reach a running effect at its next resumption, because `invokeSuspend` is resolved late and
    // hotswan swaps that method body; here the body is a nested op-stream captured in a closure, so
    // there is nothing late-bound to swap.
    startEffect(builtFromV1)
    assertEquals(
      listOf("v2", "v1"),
      ran,
      "the block built by the FIRST composition still runs the OLD body after the reload — no " +
        "late-binding exists on the iOS leg, so an already-launched effect cannot pick an edit up",
    )
  }

  @Test
  fun aKeyChangeAcrossAReloadRestartsTheEffectAndRunsTheEditedBody() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, keyedEffectStream(key = "k", marker = "v1")))
    advance()
    assertEquals(listOf("v1"), ran)

    // The escape hatch is not a hotswan feature: it is fact 1 read the other way round.
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, keyedEffectStream(key = "k2", marker = "v3")))
    advance()

    assertEquals(
      listOf("v1", "v3"),
      ran,
      "a CHANGED key forgets the old remembered block and remembers the new one, so the effect is " +
        "restarted — and being restarted is precisely what lets it run the edited body",
    )
    assertEquals(2, launches)
    assertTrue(handed[0] !== handed[1], "a key change must produce a DIFFERENT remembered block")
  }

  @Test
  fun aPlainRecompositionWithoutAnyReloadNeverRestartsTheEffectEither() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, keyedEffectStream(key = "k", marker = "v1")))
    advance()
    assertEquals(1, launches)

    // The control: without it, "an unchanged key did not restart" could be read as "the reload was
    // silently dropped". The same retention holds with no reload involved at all, so the behaviour under
    // test belongs to Compose and not to the reload machinery.
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()

    assertEquals(listOf("v1"), ran, "recomposition alone must never re-launch a key-unchanged effect")
    assertEquals(1, launches)
    assertTrue(handed.size >= 3, "the EXIT did keep running — it was handed the retained block each time")
    assertTrue(handed.all { it === handed[0] }, "...and it was the SAME block every time")
  }

  // ── streams ─────────────────────────────────────────────────────────────────────────────────────

  /**
   * `LaunchedEffect(key) { record(marker) }`, in the ops the producer emits for it:
   *
   * ```
   * OP_PUSH_SUSPEND_LAMBDA      -> the suspend block, built now (composition time), over `body`
   * OP_PUSH_PLAIN_LAMBDA0       -> `{ block }`, the remember factory, capturing it
   * OP_LOAD_CONST k1            -> the effect key
   * OP_REMEMBER_KEYED_VALUE_SLOT-> locals[0] = remember(k1) { block }   <- Compose's real slot
   * OP_INVOKE_COMPOSABLE_STACK  -> hand the remembered block to the effect callee
   * ```
   *
   * The replace group mirrors [KeyedRememberInterpreterTest]'s: op 36 needs a group of its own so the
   * keyed slot is not inherited from the baseline body's. The two versions of this stream are
   * structurally identical (only [marker] and [key] change), which is what an edit looks like and what
   * keeps the slot walk aligned across the reload.
   */
  private fun keyedEffectStream(key: String, marker: String) = OpStream(
    intArrayOf(
      OP_START_REPLACE_GROUP, 0x4E1F,
      OP_PUSH_SUSPEND_LAMBDA, 1, 1, 0,
      OP_PUSH_PLAIN_LAMBDA0, 2, 1,
      OP_LOAD_CONST, 0,
      OP_REMEMBER_KEYED_VALUE_SLOT, 1, 0,
      OP_END_REPLACE_GROUP,
      OP_LOAD_LOCAL, 0,
      OP_INVOKE_COMPOSABLE_STACK, effectExitId, 1,
    ),
    arrayOf(key, effectBody(marker), REMEMBER_FACTORY),
  )

  /** The same effect with no remember: the callee is handed op 42's output directly. */
  private fun rawEffectStream(key: String, marker: String) = OpStream(
    intArrayOf(
      OP_LOAD_CONST, 0,
      OP_PUSH_SUSPEND_LAMBDA, 1, 1, 0,
      OP_INVOKE_COMPOSABLE_STACK, rawExitId, 2,
    ),
    arrayOf(key, effectBody(marker)),
  )

  /**
   * The effect body as a nested plain stream: `record(marker)` in statement position (op 44 discards the
   * result, the fire-and-forget shape). [marker] lives in this stream's own const pool, so editing the
   * effect's body is exactly what differs between two versions.
   */
  private fun effectBody(marker: String) = OpStream(
    intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_REGISTERED, recordId, 1, OP_POP),
    arrayOf(marker),
  )

  /** Start the captured `suspend (scope) -> Unit` inline (these bodies never suspend, so it completes). */
  private fun startEffect(block: Any?) {
    @Suppress("UNCHECKED_CAST")
    (block as suspend (Any?) -> Unit).startCoroutine("SCOPE", Continuation(EmptyCoroutineContext) {})
  }

  private companion object {
    /** `{ block }`: op 46's nested value stream, producing the one capture (the suspend lambda). */
    val REMEMBER_FACTORY = OpStream(intArrayOf(OP_LOAD_PARAM, 0, OP_RETURN_VALUE), arrayOf())
  }
}
