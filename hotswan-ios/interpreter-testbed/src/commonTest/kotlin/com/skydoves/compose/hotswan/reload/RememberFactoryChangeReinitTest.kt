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
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Editing a `remember` initialiser (for example `remember { mutableStateOf("X") }` to `"Y"`) must
 * re-initialise that slot on reload.
 *
 * On recomposition the four remember opcodes keep the occupied slot:
 *
 * | op | site | what it does when the slot is occupied |
 * |----|------|----------------------------------------|
 * | 1 `OP_REMEMBER_STATE` | `remember { mutableStateOf(<int>) }` | returns the live `MutableState` |
 * | 17 `OP_REMEMBER_STATE_CONST` | `remember { mutableStateOf(<literal>) }` | returns the live `MutableState` |
 * | 34 `OP_REMEMBER_VALUE_SLOT` | `val x = remember { … }` | `existing !== Composer.Empty` ⇒ returns it |
 * | 36 `OP_REMEMBER_KEYED_VALUE_SLOT` | `remember(k) { … }` | re-runs on a key change only |
 *
 * That is correct for a recomposition and wrong for a reload whose edit is inside the factory: the
 * pushed stream carries the new initialiser and the screen must show it. On Android,
 * `ClassTable.swapAndCollectComposableKeyDelta` computes `changedCacheOrdinals` from the bytecode diff
 * and `StackInterpreter.hotReloadCacheReinit` returns `Composer.Empty` for exactly those ordinals.
 * Here [RememberFactoryReinit] diffs the incoming stream against the one it replaces at
 * [HotSwanBlocks.install] and arms only the sites whose factory changed, with no new opcode and no
 * wire change. The first install of a session replaces compiled Kotlin/Native code and has no
 * previous stream to compare; the first-push tests at the end pin that boundary.
 *
 * Two tests keep the re-init scoped. [aRememberWhoseFactoryDidNotChangeMustKeepItsState]:
 * re-initialising a slot whose factory did not move would discard state the user never touched.
 * [theReInitArmDoesNotOutliveItsCompositionPass]: an arm that outlived its pass would re-run the
 * initialiser on every recomposition, so the remembered state could never change again.
 */
class RememberFactoryChangeReinitTest {

  private val labelExitId = 0xF29A
  private val secondLabelExitId = 0xF29B

  /** What the primary label exit last rendered (the user-visible value). */
  private var rendered: Any? = null

  /** What the second label exit last rendered (the two-site scoping subject). */
  private var renderedSecond: Any? = null

  /** How many times each site's factory actually ran, by site index. */
  private val factoryRuns = mutableMapOf<Int, Int>()

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanFunctionRegistry.clear()
    HotSwanBlocks.clear()
    rendered = null
    renderedSecond = null
    factoryRuns.clear()
    HotSwanExitRegistry.register(labelExitId) { args, _, _ -> rendered = args[0] }
    HotSwanExitRegistry.register(secondLabelExitId) { args, _, _ -> renderedSecond = args[0] }
    // Called from inside a factory's nested stream, so a test can count factory runs independently of
    // what the slot ends up holding: the difference between "re-initialised" and "never ran again".
    HotSwanFunctionRegistry.register(FACTORY_PROBE_ID) { args ->
      val site = args[0] as Int
      factoryRuns[site] = (factoryRuns[site] ?: 0) + 1
      args[1]
    }
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanFunctionRegistry.clear()
    HotSwanBlocks.clear()
    Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
  }

  // ── the symptom, on each op that carries it ─────────────────────────────────────────────────────────

  /**
   * `val x = remember { "X" }` → `"Y"` (op 46 factory + op 34 slot). The edit lives entirely inside the
   * factory's nested stream; the site's ordinal, its slot index and every surrounding op are
   * byte-identical, which is the shape the re-init signal has to recognise ("the factory stream changed
   * while the slot position did not").
   */
  @Test
  fun aChangedRememberFactoryReInitialisesItsSlot() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, valueSlotStream("X"), valueParamCount = 1))
    advance()
    assertEquals("X", rendered, "the first interpreted composition seeds the slot from its factory")
    assertEquals(1, factoryRuns[0], "…by running the factory exactly once")

    // The edit: same ops, same slot, same ordinal; only the factory's nested stream differs.
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, valueSlotStream("Y"), valueParamCount = 1))
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()

    assertEquals(
      "Y",
      rendered,
      "the reload carried a changed `remember` factory, so op-34's slot re-initialises and the screen shows " +
        "the NEW value — the install diffed this stream against the one it replaced and armed exactly the " +
        "const the factory was built from",
    )
    assertEquals(2, factoryRuns[0], "…by RE-RUNNING the factory, not by reading a lucky value out of the slot")
  }

  /**
   * `remember { mutableStateOf("X") }` → `"Y"` (op 17). The seed is a const-pool entry, so the edit
   * moves `consts[0]` and nothing else; the build's `1 update(s)` says nothing about whether the screen
   * changed.
   */
  @Test
  fun aChangedMutableStateOfSeedReSeedsTheState() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stateConstStream("X"), valueParamCount = 1))
    advance()
    assertEquals("X", sink.stateConst?.value, "the fresh slot is seeded from consts[0]")

    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stateConstStream("Y"), valueParamCount = 1))
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()

    assertEquals(
      "Y",
      sink.stateConst?.value,
      "`remember { mutableStateOf(\"X\") }` edited to \"Y\" now re-seeds — the single most common shape of " +
        "\"why isn't my edit showing\" on iOS. The edit moves consts[0] and nothing else, which is exactly " +
        "what the install-time diff is able to see.",
    )
  }

  /**
   * `remember(k) { "X" }` → `"Y"` with an unchanged key (op 36). The keyed path alone does not cover
   * this: op 36 re-runs on a key change and compares nothing else. The re-init signal must OR into
   * op 36's `keys.contentEquals` decision, never replace it.
   */
  @Test
  fun aChangedFactoryUnderAnUnchangedKeyReInitialisesToo() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, keyedSlotStream("k", "X"), valueParamCount = 1))
    advance()
    assertEquals("X", rendered)
    assertEquals(1, factoryRuns[0])

    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, keyedSlotStream("k", "Y"), valueParamCount = 1))
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()

    assertEquals(
      "Y",
      rendered,
      "op-36 compares KEYS and nothing else, so on keys alone an edited factory under a stable key would be " +
        "as stale as an unkeyed one. The re-init reason ORs into that comparison — and the KEY comparison " +
        "must still hold on its own, which the control below pins.",
    )

    // Control: a key change alone still re-runs the factory. The re-init signal adds a second reason to
    // re-run and removes none, and both gate the same single branch, so the two can never double-run.
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, keyedSlotStream("k2", "Y"), valueParamCount = 1))
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()
    assertEquals("Y", rendered, "a CHANGED key re-runs the factory — the mechanism the re-init reason composes with")
    // 3, not 2: the previous install re-initialised as well. Both reasons gate the same single branch,
    // so a factory never runs twice for one install.
    assertEquals(3, factoryRuns[0])
  }

  // ── the scoping guard rail ──────────────────────────────────────────────────────────────────────────

  /**
   * The scoping contract. Two `remember` sites in one body; the reload edits the second factory only.
   * Site 0's state was written by the user between reloads, and re-initialising it would throw that
   * away for an edit that never touched it. The second half (site 1 does re-initialise) keeps the test
   * from passing under a policy that never re-initialises.
   */
  @Test
  fun aRememberWhoseFactoryDidNotChangeMustKeepItsState() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, twoSiteStream("A", "B"), valueParamCount = 1))
    advance()
    assertEquals("A", rendered)
    assertEquals("B", renderedSecond)
    assertEquals(1, factoryRuns[0])
    assertEquals(1, factoryRuns[1])

    // Edit the second factory only.
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, twoSiteStream("A", "B2"), valueParamCount = 1))
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()

    // The untouched site keeps its state and its factory does not re-run.
    assertEquals("A", rendered, "an untouched `remember` must never be re-initialised by someone else's edit")
    assertEquals(1, factoryRuns[0], "…and its factory must not re-run")

    // Together with the two assertions above this requires a surgical re-init: either half alone is
    // satisfiable by a blanket policy, together they are not.
    assertEquals(
      "B2",
      renderedSecond,
      "the EDITED site re-initialises while the untouched site above keeps its state — re-init scoped to " +
        "the changed factory, exactly like Android's `changedCacheOrdinals`",
    )
    assertEquals(2, factoryRuns[1], "…and only the edited site's factory re-ran")
  }

  /**
   * The re-init arm must end with its composition pass.
   *
   * An arm hands `Composer.Empty` back for a site whose initialiser moved. If it outlived the pass that
   * consumed it, the factory would re-run and overwrite the slot on every recomposition, so the
   * remembered state could never change again until the next reload.
   *
   * The shape is the one a user produces: reload an edited factory (arming it), then interact (write
   * the slot), then recompose. The write must survive, and the factory must not have run again.
   */
  @Test
  fun theReInitArmDoesNotOutliveItsCompositionPass() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stateConstStream("X"), valueParamCount = 1))
    advance()
    assertEquals("X", sink.stateConst?.value)

    // The edit: arms op-17's const, re-seeds once.
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stateConstStream("Y"), valueParamCount = 1))
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()
    assertEquals("Y", sink.stateConst?.value, "the reload re-seeded (the precondition this test builds on)")

    // Now the user interacts, exactly as they would after seeing the edit land…
    Snapshot.withMutableSnapshot { sink.stateConst!!.value = "USER" }
    advance()
    // ...and the interpreted body re-runs afterwards. The generation bump is the testbed's only lever
    // for that: the body subscribes to it, and `advance()` alone recomposes nothing. Nothing is
    // installed here; this re-runs the live stream, which is the recomposition a surviving arm would
    // corrupt.
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()

    assertEquals(
      "USER",
      sink.stateConst?.value,
      "the arm was consumed by the pass that used it: a later recomposition must NOT re-seed. A surviving " +
        "arm would reset this to \"Y\" on every recomposition and the state could never change again — " +
        "worse than the stale value the re-init exists to remove.",
    )
  }

  /**
   * The same disarm contract on the factory path (op 46 + op 34), where the arm is carried by lambda
   * identity rather than a const index. Both mechanisms are dropped by the same disarm, and a test that
   * only covered the const path would leave the identity path's lifetime unpinned.
   */
  @Test
  fun theFactoryPathArmIsAlsoConsumedByOnePass() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, valueSlotStream("X"), valueParamCount = 1))
    advance()
    assertEquals(1, factoryRuns[0])

    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, valueSlotStream("Y"), valueParamCount = 1))
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()
    assertEquals("Y", rendered)
    assertEquals(2, factoryRuns[0], "the edited factory re-ran exactly once")

    // Re-run the body twice with no install in between: the factory must stay at 2 runs. (As above,
    // `advance()` on its own does not re-enter the interpreted body.)
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()
    assertEquals(
      2,
      factoryRuns[0],
      "a consumed arm must not re-run the factory on later recompositions — one reload, one re-init",
    )
  }

  // ── streams ─────────────────────────────────────────────────────────────────────────────────────────

  /**
   * The factory body as a nested plain value stream: `probe(site, seed)` returns `seed`. A registered
   * call rather than a bare `OP_LOAD_CONST` makes "the factory ran" observable separately from "the slot
   * holds this value", the difference between a re-init and a lucky read.
   */
  private fun factoryBody(site: Int, seed: String) = OpStream(
    intArrayOf(
      OP_LOAD_CONST, 0,
      OP_LOAD_CONST, 1,
      OP_INVOKE_REGISTERED, FACTORY_PROBE_ID, 2,
      OP_RETURN_VALUE,
    ),
    arrayOf(site, seed),
  )

  /**
   * A first push of `remember { compute() }` adopts the compiled slot (op 34).
   *
   * The factory-path counterpart of
   * [aCompiledMutableStateOfSeedIsSTALEOnTheFirstPushAndCorrectsOnTheNext]: `RememberFactoryReinit`
   * notes that a first install whose factory is not a single constant has nothing to compare. The
   * observation is the factory run count: if the compiled slot is adopted, the interpreted factory
   * never runs at all.
   */
  @Test
  fun aFirstPushWhoseFactoryIsAComputationAdoptsTheCompiledSlot() = runComposition {
    val sink = Sink()
    setContent { FactoryProbe(sink) }
    advance()
    assertEquals("compiled-A", sink.text, "arrange: the COMPILED body ran its computation into the slot")
    assertEquals(null, factoryRuns[0], "arrange: no interpreted factory has run yet")

    assertTrue(HotSwanBlocks.install(FACTORY_PROBE_KEY, bareValueSlotStream("edit-B"), valueParamCount = 1))
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()

    assertEquals(
      null,
      factoryRuns[0],
      "THE LOSS CLASS: the first push's factory NEVER RAN — op-34 adopted the value the compiled body had " +
        "already computed, so the edited factory is invisible on save one. Same mechanism as the op-17 " +
        "case, reached through the other op, and the same deliberate exclusion: with nothing to diff " +
        "against, re-running a factory over a live slot would discard state",
    )
  }

  /**
   * [valueSlotStream] without its own group, so op 34 meets whatever the compiled body left in the
   * slot.
   */
  private fun bareValueSlotStream(seed: String) = OpStream(
    intArrayOf(
      OP_PUSH_PLAIN_LAMBDA0, 0, 0,
      OP_REMEMBER_VALUE_SLOT, 0,
    ),
    arrayOf(factoryBody(site = 0, seed = seed)),
  )

  /** `val x = remember { … }; Label(x)`: op-46 factory, op-34 slot, under a fresh replace group. */
  private fun valueSlotStream(seed: String) = OpStream(
    intArrayOf(
      OP_START_REPLACE_GROUP, 0xF29F,
      OP_PUSH_PLAIN_LAMBDA0, 0, 0,
      OP_REMEMBER_VALUE_SLOT, 0,
      OP_END_REPLACE_GROUP,
      OP_LOAD_LOCAL, 0,
      OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1,
    ),
    arrayOf(factoryBody(site = 0, seed = seed)),
  )

  // What a compiled `remember { mutableStateOf(<const>) }` does on the first push.
  //
  // The other re-seed tests start from a fresh slot (`GreetingV3` is lambda-based and holds no compiled
  // `remember { mutableStateOf(<const>) }`), while `SeedProbe` holds a compiled seed. `stateConstStream`
  // opens its own `OP_START_REPLACE_GROUP`, so the interpreted op 17 gets a fresh slot and re-seeds. A
  // bare op 17 runs in the composable's own group, adopts the compiled slot and stays stale
  // (`aCompiledMutableStateOfSeedIsSTALEOnTheFirstPushAndCorrectsOnTheNext`). The pair shows that the
  // discriminator is slot adoption, not the seed edit.

  @Test
  fun aFirstPushOverACompiledMutableStateOfSeedReSeedsRatherThanAdopting() = runComposition {
    val sink = Sink()
    setContent { SeedProbe(sink) }
    advance()
    assertEquals("compiled-A", sink.stateConst?.value, "arrange: the COMPILED body seeded the slot")

    assertTrue(HotSwanBlocks.install(SEED_PROBE_KEY, stateConstStream("edit-B"), valueParamCount = 1))
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()
    assertEquals(
      "edit-B",
      sink.stateConst?.value,
      "the FIRST push of a session, over a body that already held a compiled seed, shows the edit. Nothing " +
        "had pinned this against a compiled baseline before — every other test here starts from a fresh slot",
    )

    assertTrue(HotSwanBlocks.install(SEED_PROBE_KEY, stateConstStream("edit-C"), valueParamCount = 1))
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()
    assertEquals("edit-C", sink.stateConst?.value, "and the second push re-seeds through the stream diff")
  }

  /**
   * A bare op 17 over a compiled `mutableStateOf` seed stays stale on the first push.
   *
   * `RememberFactoryReinit` excludes op-17 `remember { mutableStateOf(<const>) }` from the first-install
   * comparison on purpose: that slot holds a `MutableState` the user mutates, so "the slot disagrees
   * with the seed" is the normal state of a working screen, and re-seeding on sight would throw live
   * state away. The price is that such an edit lands stale on the first push of a session and corrects
   * on every push after it ("my first edit did nothing and the second one worked").
   *
   * A bare op 17 runs inside the composable's own group and adopts the compiled slot; going through
   * `stateConstStream` would give it a fresh slot instead.
   */
  @Test
  fun aCompiledMutableStateOfSeedIsSTALEOnTheFirstPushAndCorrectsOnTheNext() = runComposition {
    val sink = Sink()
    setContent { SeedProbe(sink) }
    advance()
    assertEquals("compiled-A", sink.stateConst?.value, "arrange: the COMPILED body seeded the slot")

    assertTrue(
      HotSwanBlocks.install(
        SEED_PROBE_KEY,
        OpStream(intArrayOf(OP_REMEMBER_STATE_CONST, 0), arrayOf("edit-B")),
        valueParamCount = 1,
      ),
    )
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()
    assertEquals(
      "compiled-A",
      sink.stateConst?.value,
      "THE LOSS CLASS, INDUCED: the edit moved the seed to \"edit-B\" and the screen still shows the " +
        "compiled value, because op-17 ADOPTED the compiled slot rather than re-seeding it. This is the " +
        "documented residual, not a defect to fix here — re-seeding a user-mutated MutableState on first " +
        "sight would discard live state, which is exactly why op-17 is excluded from that comparison",
    )

    assertTrue(
      HotSwanBlocks.install(
        SEED_PROBE_KEY,
        OpStream(intArrayOf(OP_REMEMBER_STATE_CONST, 0), arrayOf("edit-C")),
        valueParamCount = 1,
      ),
    )
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()
    assertEquals(
      "edit-C",
      sink.stateConst?.value,
      "…and it corrects on the NEXT push, exactly as documented: there is now a PREVIOUS STREAM to diff " +
        "the seed against, so the change is seen. The loss is bounded to one save, not permanent",
    )
  }

  /** `remember { mutableStateOf(<literal>) }`: op 17, seeded from the const pool. */
  private fun stateConstStream(seed: String) = OpStream(
    intArrayOf(
      OP_START_REPLACE_GROUP, 0xF29E,
      OP_REMEMBER_STATE_CONST, 0,
      OP_END_REPLACE_GROUP,
    ),
    arrayOf(seed),
  )

  /** `val x = remember(key) { … }; Label(x)`: op-46 factory, op-36 slot. */
  private fun keyedSlotStream(key: String, seed: String) = OpStream(
    intArrayOf(
      OP_START_REPLACE_GROUP, 0xF29D,
      OP_PUSH_PLAIN_LAMBDA0, 0, 0,
      OP_LOAD_CONST, 1,
      OP_REMEMBER_KEYED_VALUE_SLOT, 1, 0,
      OP_END_REPLACE_GROUP,
      OP_LOAD_LOCAL, 0,
      OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1,
    ),
    arrayOf(factoryBody(site = 0, seed = seed), key),
  )

  /** Two independent `remember` sites in one body (the scoping subject). */
  private fun twoSiteStream(first: String, second: String) = OpStream(
    intArrayOf(
      OP_START_REPLACE_GROUP, 0xF29C,
      OP_PUSH_PLAIN_LAMBDA0, 0, 0,
      OP_REMEMBER_VALUE_SLOT, 0,
      OP_PUSH_PLAIN_LAMBDA0, 1, 0,
      OP_REMEMBER_VALUE_SLOT, 1,
      OP_END_REPLACE_GROUP,
      OP_LOAD_LOCAL, 0,
      OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1,
      OP_LOAD_LOCAL, 1,
      OP_INVOKE_COMPOSABLE_STACK, secondLabelExitId, 1,
    ),
    arrayOf(factoryBody(site = 0, seed = first), factoryBody(site = 1, seed = second)),
  )

  private companion object {
    /** The registered probe every factory body calls: `(siteIndex, seed) -> seed`, counting the run. */
    val FACTORY_PROBE_ID: Int = "test.rememberFactoryProbe".hashCode()
  }
}
