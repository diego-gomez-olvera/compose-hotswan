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
@file:OptIn(ExperimentalAtomicApi::class, InternalComposeApi::class)

package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.Composer
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.invalidateGroupsWithKey
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.tooling.CompositionData
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970

/**
 * Registry of reloadable `@Composable` bodies, consulted by the adapter shell the compiler
 * generates for every instrumentable composable:
 *
 * ```
 * @Composable fun Foo(params) {
 *   val block = HotSwanBlocks.blockFor(FOO_KEY, baseline = { p, c, _ -> <original lowered body> })
 *   rememberComposableLambda(FOO_KEY, tracked = true, block)(params, currentComposer, 0)
 * }
 * ```
 *
 * `rememberComposableLambda` gives an identity-stable `ComposableLambdaImpl(FOO_KEY)` whose
 * `update(block)` swaps `_block` only when `blockFor` returns a different instance. The baseline is
 * a stable singleton and an installed block is cached once, so nothing invalidates (and nothing
 * loops) until an op-stream is installed. `invoke` then opens `startRestartGroup(FOO_KEY)`, the
 * same group, so the reloaded body's `remember`s re-enter the same slots.
 */
object HotSwanBlocks {
    /**
     * Installed blocks by key. A block is `(a1..aN, Composer, Int) -> Any?` for the composable's N
     * value params; `ComposableLambdaImpl` stores `_block` as `Any?` and casts it to the right
     * arity at `invoke`, so the registry never needs the arity and the value goes straight into
     * `composableLambda`.
     *
     * [blocks] and [generations] are read on the composition thread and written on the reload
     * transport thread, so both are copy-on-write immutable maps behind an [AtomicReference]
     * (Compose's own `synchronized` is internal to the runtime module). Installs are rare, so the
     * copy is cheap.
     */
    private val blocks = AtomicReference<Map<Int, Any>>(emptyMap())

    /**
     * Per-key reload generation. A composable subscribes to its own key's state in [blockFor], so
     * `install(A)` invalidates only A's scope. Created lazily; copy-on-write like [blocks].
     */
    private val generations = AtomicReference<Map<Int, MutableState<Int>>>(emptyMap())

    // Install-time slot-shape gate.
    //
    // A produced op-stream that is one slot off does not throw; it silently corrupts the
    // composition. The gate compares the reloaded composable's slot shape with the compiled
    // baseline's (see [SlotKeyDiffer]):
    //  1. The shape can be read only once the recomposer has settled, so [install] arms the gate
    //     (captures the baseline, installs, bumps the generation) and [finishReloadGate] decides
    //     after the reload's recomposition applies. [recordComposition] schedules that as a Compose
    //     side effect, so the gate drives itself.
    //  2. `currentComposer.compositionData` can only be read inside the composition, so the adapter
    //     shell records it ([recordComposition]) and the gate only reads the stored handle.
    //  3. A revert drops only this key's block and bumps the same per-key generation, never
    //     touching [generations] itself, so the composable's subscription survives.

    /**
     * The live [CompositionData] each reloadable composable records for its key on every
     * composition. It covers the whole slot table and is stable across recompositions, so the gate
     * can read the settled shape from outside the composition.
     */
    private val compositionHandles = AtomicReference<Map<Int, CompositionData>>(emptyMap())

    /**
     * The compiled baseline's [CompositionShape] per key, captured once at the first gated
     * [install], while the composable still renders its baseline. Later reloads are compared
     * against this original, not against a previous reload. An empty capture is never stored,
     * because comparing nothing with nothing would pass everything.
     *
     * [install] captures only while `blocks[key]` is empty; otherwise a first install made while
     * the composable was off-screen would capture an interpreted composition as the "baseline".
     */
    private val baselineShapes = AtomicReference<Map<Int, CompositionShape>>(emptyMap())

    /**
     * Keys with an in-flight reload awaiting a [finishReloadGate] verdict. [install] adds a key
     * only when it has a baseline to compare against; a key absent here has nothing to check and is
     * accepted.
     */
    private val pendingGates = AtomicReference<Set<Int>>(emptySet())

    /**
     * The stream currently installed for each key, so the next install can tell which `remember`
     * initialisers the edit changed (see [RememberFactoryReinit]). Written only on a successful
     * install, and dropped with the block, since a reverted key is back to having nothing to diff
     * against.
     */
    private val installedStreams = AtomicReference<Map<Int, OpStream>>(emptyMap())

    /**
     * The interpreted literal keys each key's installed stream reads ([interpretedLiteralKeysOf]).
     * Separate from [installedStreams], which a native install keeps for the remember diff, because
     * a native body replacing a stream reads the literal key without the interpreted prefix.
     */
    private val literalReadKeys = AtomicReference<Map<Int, Set<String>>>(emptyMap())

    /**
     * Records that [key] now runs [stream] (or no stream when null). Literal keys the previous
     * stream read that no installed stream reads any more are passed to
     * [HotSwanLiteralReads.retire].
     */
    private fun trackLiteralReads(key: Int, stream: OpStream?) {
        val keys = stream?.let(::interpretedLiteralKeysOf).orEmpty()
        var previous: Set<String>
        var next: Map<Int, Set<String>>
        while (true) {
            val cur = literalReadKeys.load()
            previous = cur[key].orEmpty()
            next = if (keys.isEmpty()) cur - key else cur + (key to keys)
            if (next == cur || literalReadKeys.compareAndSet(cur, next)) break
        }
        if (previous.isEmpty()) return
        val stillRead = next.values.flatMapTo(HashSet()) { it }
        val gone = previous.filterTo(LinkedHashSet()) { it !in stillRead }
        if (gone.isNotEmpty()) HotSwanLiteralReads.retire?.invoke(gone)
    }

    /** Retires every literal key at once, for a reset that drops every stream. */
    private fun retireAllLiteralReads() {
        val previous = literalReadKeys.exchange(emptyMap())
        val gone = previous.values.flatMapTo(LinkedHashSet()) { it }
        if (gone.isNotEmpty()) HotSwanLiteralReads.retire?.invoke(gone)
    }

    /**
     * Keys whose installed stream currently carries a re-init arm ([OpStream.reinitConsts]), so the
     * interpreted body's "anything to disarm?" check costs one atomic read when nothing is armed.
     */
    private val reinitArmedKeys = AtomicReference<Set<Int>>(emptySet())

    /**
     * Per-key revert epoch, bumped only by [revertToBaseline], never by an install.
     *
     * Dropping a block affects future compositions but not work that already escaped composition.
     * An interpreted body can hand a `suspend` lambda to a compiled exit such as `LaunchedEffect`,
     * which launches it during the apply phase, before the gate's verdict, and the coroutine body
     * runs on a later main-loop turn. Without this stamp a rejected reload would still run its
     * effect once, outside [runContained]. The built lambda checks it through [revertEpochOf].
     *
     * Not the [generations] counter, which also bumps on a good install and would suppress
     * legitimate effects.
     */
    private val revertEpochs = AtomicReference<Map<Int, Int>>(emptyMap())

    /**
     * Keys the gate has proved can be restored by swapping the block back: `slot-aligned` verdicts,
     * and misaligned runs whose divergence lies entirely past the baseline's extent
     * ([CompositionShape.displacesBaselineSlots] false). Anything else is treated as unsafe,
     * because restoring the compiled body over a run it did not write feeds `remember` a foreign
     * value through an unchecked cast (an abort on Kotlin/Native), while a needless reset costs
     * only state. It is a proof set because several gate exits accept without proving anything.
     * Consulted only for keys that had a block.
     */
    private val restorableKeys = AtomicReference<Set<Int>>(emptySet())

    /**
     * Compose's error state when each pending gate was armed. `RecomposerInfo.errorState` is per
     * recomposer, so comparing it with the reading at settle time tells whether this install broke
     * something. Lives and dies with the [pendingGates] entry.
     */
    private val errorMarkAtArm = AtomicReference<Map<Int, String>>(emptyMap())

    /**
     * Whether anything in this process has armed Compose's error capture yet.
     *
     * `RecomposerInfo.errorState` holds a throwable only while Compose's hot-reload flag is set,
     * which only `invalidateGroupsWithKey` does, reached here only through
     * [discardComposedGroupState]. Until the first discard, the keep arm's "Compose holds no caught
     * error" evidence is vacuous; this flag lets the log say so (see [composeQuietEvidenceCaveat]).
     */
    private val errorCaptureArmed = AtomicReference(false)

    /**
     * Keys whose gate accepted without comparing shapes (the `inconclusive-root-count` exit),
     * consumed by [finishReloadGate] so the ledger can tell such a keep from one that compared.
     */
    private val inconclusiveKeys = AtomicReference<Set<Int>>(emptySet())

    /**
     * Records [key]'s live `compositionData` (composition thread) so the gate can later read the
     * settled shape. A plain call and property read, so it does not change the composable's own
     * slot shape.
     */
    fun recordCompositionData(key: Int, data: CompositionData) {
        while (true) { // copy-on-write store of the latest handle
            val cur = compositionHandles.load()
            if (cur[key] === data) return
            if (compositionHandles.compareAndSet(cur, cur + (key to data))) return
        }
    }

    /**
     * Gate entry point the compiler injects at the top of every adapter shell
     * (`HotSwanBlocks.recordComposition(FUN_KEY, $composer)`). Takes the [Composer] so the property
     * accessor, named differently on the JVM and Kotlin/Native backends, is resolved here, and so a
     * key with an in-flight reload can schedule [finishReloadGate] as a side effect that runs once
     * this composition applies. Writes no group or slot; with no reload in flight it costs one
     * atomic load.
     */
    fun recordComposition(key: Int, composer: Composer) {
        recordCompositionData(key, composer.compositionData)
        // A reload for this key is in flight and this is its recomposition: schedule the verdict.
        if (key in pendingGates.load()) composer.recordSideEffect { finishReloadGate(key) }
    }

    /**
     * This key's reload-generation state, created lazily through a CAS loop so racing threads share
     * one instance. The caller reads `.value`, outside this map access, so the snapshot
     * subscription lands in the composition's observer.
     */
    private fun genFor(key: Int): MutableState<Int> {
        generations.load()[key]?.let { return it }
        val created = mutableStateOf(0)
        while (true) {
            val cur = generations.load()
            cur[key]?.let { return it } // another thread created it first
            if (generations.compareAndSet(cur, cur + (key to created))) return created
        }
    }

    /**
     * Installs an interpreted body for [key], cached so [blockFor] returns a stable instance.
     * [valueParamCount] selects the interpreter arity matching the `ComposableLambda.invoke`
     * overload the compiler emitted: 0..9 use the single-`changed` overloads ([interpretBlock0] ..
     * [interpretBlock9]), 10..18 the two-`changed` overloads ([interpretBlock10] ..
     * [interpretBlock18]). A malformed or version-skewed [stream], or an arity above 18, is
     * rejected: the baseline is kept and `false` returned.
     *
     * Never throws. On device this runs inside a `dispatch_sync` block, where an escaping Kotlin
     * exception aborts the app, so the body lives in [installOrReject] and anything that escapes it
     * becomes a named refusal through [reportRejection].
     */
    fun install(key: Int, stream: OpStream, valueParamCount: Int = 1): Boolean =
        try {
            installOrReject(key, stream, valueParamCount)
        } catch (t: Throwable) {
            // The report itself is contained too: the `false` verdict matters more than its
            // message.
            try {
                reportRejection(
                    key,
                    "installing it threw ${t::class.simpleName ?: "a throwable"}" +
                        (t.message?.let { m -> " ($m)" } ?: "") +
                        " inside this app's HotSwan runtime — the composable keeps its COMPILED body " +
                        "(the app is most likely older than the plugin that produced this stream; " +
                        "rebuild + relaunch, or take the full reload)",
                )
            } catch (_: Throwable) {
                // Nothing may escape install().
            }
            false
        }

    /** [install]'s body; every `return` is a verdict, and [install] makes it total. */
    private fun installOrReject(key: Int, stream: OpStream, valueParamCount: Int): Boolean {
        // Diagnostic (HOTSWAN_DIAG). [peekGeneration] does not create a state for a key about to be
        // rejected, so tracing cannot change which keys have a generation.
        val diagGenerationBefore = if (HotSwanReloadDiag.enabled) peekGeneration(key) else 0
        // Validate against the block's arity so an OP_LOAD_PARAM index is bounded by the live-param
        // count. Once the startup aggregator has run, the exit registry is authoritative and a
        // stream referencing an unregistered `@Composable` id is rejected; before that (fixtures
        // reaching targets through the bridge fallback, which isRegistered cannot see) the
        // predicate is null.
        val isRegistered: ((Int) -> Boolean)? =
            if (HotSwanExitRegistry.aggregatorHasRun) { id -> HotSwanExitRegistry.isRegistered(id) } else null
        // The value-op registries are always authoritative: there is no fallback for an
        // unregistered CompositionLocal, getter, function or value-exit id, and the interpreter
        // resolves them with `lookup(id)!!`, so installing such a stream would crash at render. The
        // verdict goes through [opStreamRejectionOf] so a refusal names its reason (see
        // [reportRejection]).
        val rejection = opStreamRejectionOf {
            validateOpStream(
                stream,
                valueParamCount,
                isRegistered,
                isLocalRegistered = { id -> HotSwanCompositionLocalRegistry.isRegistered(id) },
                isGetterRegistered = { id -> HotSwanGetterRegistry.isRegistered(id) },
                isFunctionRegistered = { id -> HotSwanFunctionRegistry.isRegistered(id) },
                isValueExitRegistered = { id -> HotSwanValueExitRegistry.isRegistered(id) },
                isLambdaRegistered = { id -> HotSwanLambdaRegistry.isRegistered(id) },
                isSetterRegistered = { id -> HotSwanSetterRegistry.isRegistered(id) },
                allowReturn = true, // a top-level value stream may end in OP_RETURN_VALUE
                allowExit = stream.ops.lastOrNull() != OP_RETURN_VALUE, // an early return ends a Unit body only
            )
        }
        if (rejection != null) {
            reportRejection(key, rejection.describe())
            return diagInstallOutcome(key, false, diagGenerationBefore, valueParamCount, stream)
        }
        // Every arm passes [key] so the block runs inside the per-key crash containment
        // ([runContained]): a stream that throws at render reverts only this key to its compiled
        // baseline instead of unwinding the recomposition.
        val block: Any = when (valueParamCount) {
            0 -> interpretBlock0(stream, key) // `@Composable Screen()` with no value params
            1 -> interpretBlock(stream, key)
            2 -> interpretBlock2(stream, key)
            3 -> interpretBlock3(stream, key)
            4 -> interpretBlock4(stream, key)
            5 -> interpretBlock5(stream, key)
            6 -> interpretBlock6(stream, key)
            7 -> interpretBlock7(stream, key)
            8 -> interpretBlock8(stream, key)
            9 -> interpretBlock9(stream, key) // last single-`changed` ComposableLambda.invoke overload
            10 -> interpretBlock10(stream, key) // first two-`changed` overload (…, c, changed, changed1)
            11 -> interpretBlock11(stream, key)
            12 -> interpretBlock12(stream, key)
            13 -> interpretBlock13(stream, key)
            14 -> interpretBlock14(stream, key)
            15 -> interpretBlock15(stream, key)
            16 -> interpretBlock16(stream, key)
            17 -> interpretBlock17(stream, key)
            18 -> interpretBlock18(stream, key) // the native ComposableLambda ceiling (Function21)
            // No ComposableLambda overload beyond 18: keep the baseline.
            else -> {
                reportRejection(
                    key,
                    "the composable takes $valueParamCount value parameter(s); HotSwan's interpreter " +
                        "stops at 18 (the native ComposableLambda ceiling), so this body can only be " +
                        "delivered by a full reload",
                )
                return diagInstallOutcome(key, false, diagGenerationBefore, valueParamCount, stream)
            }
        }
            // Decide, against the stream this one replaces, which `remember {}` initialisers were
            // edited so only those re-run. After every rejection path (a refused stream must never
            // become the diff baseline) and before the block goes live (the block reads this arm).
            // Nothing is armed by the diff on a key's first install; see [RememberFactoryReinit].
        armRememberFactoryReinit(key, stream)
        commitBlock(key, block)
        trackLiteralReads(key, stream)
        return diagInstallOutcome(key, true, diagGenerationBefore, valueParamCount, stream)
    }

    /**
     * Installs a natively compiled body (a `FunctionN` from a reload delta image) for [key],
     * through [install]'s tail ([commitBlock]) after wrapping it in crash containment.
     *
     * A compiled body references nothing by id, so there is no id validation; the only pre-render
     * check is the unchecked cast at invoke (an arity mismatch becomes a contained
     * `ClassCastException`). The arity ceiling and the post-settle [finishReloadGate] slot gate
     * still apply.
     *
     * Limitation: the composable recomposes in the same group, preserving state, so a value
     * memoised inside the body keeps its old value (Compose's `changed(p)` over unchanged
     * parameters is false). An edit inside a memoised lambda is then not on screen although this
     * returns `true`
     * (`NativeBlockInstallTest.aMemoisedValueInsideTheBodyIsNotReinitialisedByANativeInstall`).
     * Runtime tools are all whole-group, so the fix would belong in the producer: a one-shot arm
     * ORed into `ReloadableAdapterInjector.honestChangedFor`.
     *
     * @param valueParamCount the composable's value-param count (0..18; above that the install is
     *   refused, as in [install]).
     * @param gated `false` skips the baseline capture and gate arming; production should keep
     *   `true`.
     * @return `true` when installed; `false` (baseline kept) when the feature flag is off or the
     *   arity is too high.
     */
    fun installNative(key: Int, block: Any, valueParamCount: Int = 1, gated: Boolean = true): Boolean {
        val diagGenerationBefore = if (HotSwanReloadDiag.enabled) peekGeneration(key) else 0
        if (!HotSwanNativeBlocks.enabled) {
            reportRejection(
                key,
                "a natively-compiled reload body was pushed, but the native-block path is OFF — set " +
                    "$HOTSWAN_NATIVE_BLOCKS_ENV=1 in the app process environment to enable it. This " +
                    "composable keeps its compiled body",
            )
            return diagNativeInstallOutcome(key, false, diagGenerationBefore, valueParamCount)
        }
        val contained = HotSwanNativeBlocks.containedNativeBlock(key, block, valueParamCount)
        if (contained == null) {
            reportRejection(
                key,
                "the composable takes $valueParamCount value parameter(s); HotSwan stops at 18 (the " +
                    "native ComposableLambda ceiling), so this body can only be delivered by a full reload",
            )
            return diagNativeInstallOutcome(key, false, diagGenerationBefore, valueParamCount)
        }
        // [commitBlock]'s generation bump is enough to render a second push at the same key after
        // one settle (`NativeBlockInstallTest.aSecondPushAtTheSameKeyIsVisibleAfterOneSettle`). The
        // forced nudge stays off; see [HotSwanNativeBlocks.nudgeOnInstall]. It runs after
        // [commitBlock] so a forced recompose sees the new block.
        commitBlock(key, contained, gated)
        trackLiteralReads(key, null)
        if (HotSwanNativeBlocks.nudgeOnInstall) HotSwanNativeBlocks.nudgeRecomposition(key)
        return diagNativeInstallOutcome(key, true, diagGenerationBefore, valueParamCount)
    }

    /**
     * Arms [stream] against the stream it replaces, then records it as the new comparison baseline,
     * in that order, because the diff must read the previous stream.
     */
    private fun armRememberFactoryReinit(key: Int, stream: OpStream) {
        val armed = RememberFactoryReinit.armReinit(installedStreams.load()[key], stream)
        while (true) {
            val cur = installedStreams.load()
            if (installedStreams.compareAndSet(cur, cur + (key to stream))) break
        }
        while (true) {
            val cur = reinitArmedKeys.load()
            val next = if (armed) cur + key else cur - key
            if (next == cur || reinitArmedKeys.compareAndSet(cur, next)) break
        }
    }

    /**
     * Schedules the re-init arm's removal for when this composition applies, from inside the
     * interpreted body's own run so no rendering path can skip it.
     *
     * An arm that survived its pass would re-run the initialiser on every recomposition and freeze
     * the remembered state. `recordSideEffect` runs after the composition applies, so every
     * instance composed in this pass sees the arm (all N rows of a list re-initialise) and nothing
     * later does. Idempotent: several instances may each schedule it.
     */
    internal fun scheduleReinitDisarm(key: Int, stream: OpStream, composer: Composer) {
        if (key !in reinitArmedKeys.load()) return
        composer.recordSideEffect {
            RememberFactoryReinit.disarmReinit(stream)
            while (true) {
                val cur = reinitArmedKeys.load()
                if (key !in cur || reinitArmedKeys.compareAndSet(cur, cur - key)) break
            }
        }
    }

    /** Forgets [key]'s installed stream: a dropped block leaves nothing to diff against. */
    private fun forgetInstalledStream(key: Int) {
        while (true) {
            val cur = installedStreams.load()
            if (key !in cur || installedStreams.compareAndSet(cur, cur - key)) break
        }
        while (true) {
            val cur = reinitArmedKeys.load()
            if (key !in cur || reinitArmedKeys.compareAndSet(cur, cur - key)) break
        }
    }

    /**
     * Install tail shared by [install] and [installNative]: one-time baseline capture, the
     * copy-on-write write into [blocks], gate arming, opening the crash-backstop window, the
     * per-key generation bump, and the install ledger ([IosReloadStatsRecorder]).
     *
     * [gated] `false` skips the capture and gate arming, but not the ledger: an ungated install is
     * still a block on screen.
     */
    private fun commitBlock(key: Int, block: Any, gated: Boolean = true) {
        // Capture the compiled baseline shape once, before the block is installed, from the handle
        // the composable recorded. Without a handle (no composition yet) the install is simply
        // ungated.
        val handle = if (gated) compositionHandles.load()[key] else null
        // Capture only while nothing is installed for this key, i.e. while the composition still
        // renders the compiled body. Otherwise, for a composable edited while off-screen, push 1
        // installs ungated, the composable then records a handle while rendering push 1's
        // interpreted body, and push 2 would capture that as the "baseline". An interpreted shape
        // lacks the compiler's lambda-memoization tail slots, so a later faithful reload adding one
        // `remember` would no longer be a prefix of it and would be wrongly reverted. Such a key
        // stays ungated until [revertToBaseline] or [clear] drops the block.
        if (handle != null && baselineShapes.load()[key] == null && blocks.load()[key] == null) {
            // Scoped to this composable's own restart groups; see SlotKeyDiffer.captureForKey.
            val baseline = SlotKeyDiffer.captureForKey(handle, key)
            // An empty capture means the composable is not composed, so there is nothing to
            // compare; storing it would arm a gate that always passes. Leave it unset and retry on
            // the next install.
            if (baseline.roots.isNotEmpty()) {
                while (true) { // store-once: later reloads keep the original baseline
                    val cur = baselineShapes.load()
                    if (cur[key] != null) break
                    if (baselineShapes.compareAndSet(cur, cur + (key to baseline))) break
                }
            }
        }
        // Every install replaces the body, so any restorability proof about the previous body is
        // stale. A gated install re-establishes it at settle; an ungated one must stay unproven, or
        // a later sibling revert could swap the compiled body back over a slot run it did not write
        // (see [restorableKeys]). `HotSwanDeltaPoll.settleWatchedInstall` waits for armed gates
        // before reverting a sibling, so no revert lands inside the install-to-settle window this
        // opens.
        forgetRestorable(key)
        while (true) { // copy-on-write swap
            val cur = blocks.load()
            if (blocks.compareAndSet(cur, cur + (key to block))) break
        }
        // Arm the gate only with a baseline to compare against. Kept as a val because the op-stream
        // render ledger below reports exactly this decision (see [OpStreamRenderRecorder]).
        val gateArmed = gated && baselineShapes.load()[key] != null
        if (gateArmed) {
            while (true) {
                val cur = pendingGates.load()
                if (key in cur) break
                if (pendingGates.compareAndSet(cur, cur + key)) break
            }
            // Stamp Compose's current error state, so the gate asks whether this install broke
            // something rather than whether anything is broken anywhere (the state is per
            // recomposer, not per key). See [ComposeErrorProbe].
            while (true) {
                val cur = errorMarkAtArm.load()
                if (errorMarkAtArm.compareAndSet(cur, cur + (key to ComposeErrorProbe.render()))) break
            }
        }
        // Open the crash-backstop window before bumping the generation: the recomposition can
        // disturb an active coroutine on the reloaded screen, whose uncaught throw would abort on
        // Kotlin/Native (see [IosReloadCrashBackstop]).
        IosReloadCrashBackstop.markReloadApplied()
        genFor(key).value++ // state-preserving recompose of only this key's composable
        // Install ledger. [IosReloadStatsRecorder] answers "what is installed in this image?" for
        // the `0x13`/`0x14` frames, one of the witnesses the host checks before reporting a
        // zero-update save as success. It is written here, in the registry, so every writer
        // ([install] and [installNative]) is counted. Every refusal returns before this point and
        // both writers return `true` after it, so it counts exactly the successful installs. [key]
        // is the funKey, the identity the host looks up. A revert does not decrement (see
        // [revertToBaseline]); the counters are a monotone history.
        IosReloadStatsRecorder.recordInstalled(key)
        // Op-stream render ledger: whether the composition then ran this body, which the `Ok` reply
        // cannot say. Only an op-stream push opens a window ([OpStreamRenderRecorder.beginWindow]),
        // so a native install outside one records nothing. `composed` separates a key running on
        // screen with no gate judging it (accepted on the `no-pending-mark` exit) from a key that
        // was never on screen.
        OpStreamRenderRecorder.recordInstall(
            key,
            gateArmed = gateArmed,
            composed = compositionHandles.load().containsKey(key),
        )
    }

    /**
     * This key's generation without creating a state, for the tracer before a verdict is known.
     * Absent reads as `0`, the value a new state starts at.
     */
    private fun peekGeneration(key: Int): Int = generations.load()[key]?.value ?: 0

    /**
     * Publishes why [key]'s stream was refused, outside the `HOTSWAN_DIAG` flag:
     *  1. to the device console, through [HotSwanReloadDiag.logUnconditional];
     *  2. to the reply, through [IosReloadRejectionRecorder], which `OpStreamReloadHandler` drains
     *     so the host can name the reason next to the composable.
     */
    private fun reportRejection(key: Int, reason: String) {
        IosReloadRejectionRecorder.record(key, reason)
        HotSwanReloadDiag.logUnconditional(
            "HOTSWAN reload REJECTED image=${HotSwanReloadDiag.imageToken} funKey=$key — $reason. " +
                "This composable keeps its COMPILED body; the pushed update was NOT installed.",
        )
    }

    /**
     * Diagnostic tail shared by every [install] exit: logs one `install` line (image, registry
     * identity, generation before and after) and returns [accepted]. Silent unless
     * [HotSwanReloadDiag.enabled].
     */
    private fun diagInstallOutcome(
        key: Int,
        accepted: Boolean,
        generationBefore: Int,
        valueParamCount: Int,
        stream: OpStream,
    ): Boolean {
        if (HotSwanReloadDiag.enabled) {
            HotSwanReloadDiag.logInstall(
                key = key,
                accepted = accepted,
                blocksIdentity = hashCode(),
                generationBefore = generationBefore,
                generationAfter = peekGeneration(key),
                installedKeys = blocks.load().size,
                valueParamCount = valueParamCount,
                opCount = stream.ops.size,
            )
        }
        return accepted
    }

    /**
     * Native counterpart of [diagInstallOutcome]: the same `install` line with `opCount = -1`,
     * marking a body that has no op-stream.
     */
    private fun diagNativeInstallOutcome(
        key: Int,
        accepted: Boolean,
        generationBefore: Int,
        valueParamCount: Int,
    ): Boolean {
        if (HotSwanReloadDiag.enabled) {
            HotSwanReloadDiag.logInstall(
                key = key,
                accepted = accepted,
                blocksIdentity = hashCode(),
                generationBefore = generationBefore,
                generationAfter = peekGeneration(key),
                installedKeys = blocks.load().size,
                valueParamCount = valueParamCount,
                opCount = -1,
            )
        }
        return accepted
    }

    /**
     * Second phase of the install gate, run after the recomposition [install] triggered has applied
     * (scheduled by [recordComposition]; tests call it after `advance()`). Compares the reloaded
     * slot shape with the baseline using [CompositionShape.ownSlotsAlignWith]:
     *  - aligned, no gate armed, or inconclusive: keep, return `true`;
     *  - misaligned inside the baseline's extent with Compose holding no caught error: keep via
     *    [keepShapeMovedBody], return `true`;
     *  - otherwise: revert this key only and return `false`.
     * Every "cannot tell" branch accepts, because a wrong revert throws away a correct edit.
     */
    fun finishReloadGate(key: Int): Boolean {
        // A pending mark means the composable re-ran with the installed body (this runs as a side
        // effect of that recomposition), which is the evidence the op-stream render ledger reports.
        // Read before the verdict, reported after it; no mark (ungated or already consumed) records
        // nothing.
        val wasPending = key in pendingGates.load()
        val kept = finishReloadGateVerdict(key)
        // Consume the marker the inconclusive exit may have left, so the ledger records "kept
        // without comparing" rather than a verified keep.
        var adjudicated = true
        while (true) {
            val cur = inconclusiveKeys.load()
            if (key !in cur) break
            if (inconclusiveKeys.compareAndSet(cur, cur - key)) { adjudicated = false; break }
        }
        if (wasPending) {
            OpStreamRenderRecorder.recordGateSettled(key, kept = kept, adjudicated = adjudicated)
            // A socket push is one edit over several declarations, but its gates settle
            // independently. Once every armed gate has settled,
            // [OpStreamRenderRecorder.siblingsToRevertOnCompletedPush] reports the siblings to
            // revert if any key was reverted, so the push renders all or nothing. Waiting for all
            // gates keeps the rule [commitBlock] relies on: no revert inside another key's
            // install-to-settle window (the delta path gets the same from `HotSwanDeltaPoll`).
            OpStreamRenderRecorder.siblingsToRevertOnCompletedPush()?.forEach { revertSiblingOfRevertedPush(it) }
        }
        return kept
    }

    /** [finishReloadGate]'s body; see that function for the render-ledger wrapper. */
    private fun finishReloadGateVerdict(key: Int): Boolean {
        // Consume the pending mark; absent means an ungated install with nothing to verify.
        while (true) {
            val cur = pendingGates.load()
            if (key !in cur) {
                // Nothing was compared, so nothing is proven about the live run.
                forgetRestorable(key)
                return diagGateVerdict(key, true, "no-pending-mark")
            }
            if (pendingGates.compareAndSet(cur, cur - key)) break
        }
        // Consume the arm-time error stamp here, before any of the exits, so it never outlives its
        // gate.
        var errorsAtArm: String? = null
        while (true) {
            val cur = errorMarkAtArm.load()
            errorsAtArm = cur[key]
            if (key !in cur) break
            if (errorMarkAtArm.compareAndSet(cur, cur - key)) break
        }
        // No baseline: cannot gate, and so cannot prove anything about the live run.
        val baseline = baselineShapes.load()[key]
            ?: run { forgetRestorable(key); return diagGateVerdict(key, true, "no-baseline-shape") }
        // No live handle: cannot read the reload.
        val handle = compositionHandles.load()[key]
            ?: run { forgetRestorable(key); return diagGateVerdict(key, true, "no-composition-handle") }
        val reloaded = SlotKeyDiffer.captureForKey(handle, key) // settled, scoped shape
        // A different number of live instances means the caller's structure changed between the
        // captures (navigation, an upstream `if`, a growing list), which says nothing about whether
        // the body is slot-faithful. Inconclusive, so accept.
        if (reloaded.roots.size != baseline.roots.size) {
            forgetRestorable(key) // inconclusive is not proof
            // Record it for the ledger, so this keep is not mistaken for a verified one.
            while (true) {
                val cur = inconclusiveKeys.load()
                if (key in cur || inconclusiveKeys.compareAndSet(cur, cur + key)) break
            }
            return diagGateVerdict(
                key,
                true,
                "inconclusive-root-count-baseline=${baseline.roots.size}-reloaded=${reloaded.roots.size}",
            )
        }
        // Compare only the own-slot dimension, which positional memoization does not protect, using
        // prefix alignment (see [CompositionShape.ownSlotSignature] and
        // [CompositionShape.ownSlotsAlignWith]).
        val aligned = reloaded.ownSlotsAlignWith(baseline)
        val differs = reloaded.ownSlotSignature() != baseline.ownSlotSignature()
        // Diagnostic: whenever the shapes differ, log the divergence. For the misaligned case it is
        // logged only once keep or revert is decided, so the trace never contradicts its own
        // verdict.
        if (aligned) {
            if (HotSwanReloadDiag.enabled && differs) {
                HotSwanReloadDiag.logGateShapeDiff(key, true, reloaded.renderOwnSlotDiff(baseline))
            }
            // Proven: every index the compiled body reads still holds its own value, so a later
            // revert can simply swap the block back (see [restorableKeys]).
            rememberRestorable(key)
            return diagGateVerdict(key, true, "slot-aligned") // no displaced read
        }
        // The reload displaces or invents a slot. Compute the diverging index for the revert's log
        // line, which is printed unconditionally because nothing else tells the user the edit was
        // discarded.
        val divergeAt = reloaded.firstOwnSlotDivergence(baseline)
        // Whether restoring the block undoes the reload: a divergence inside the baseline's extent
        // means the rejected body overwrote a slot the compiled body reads, so a revert must also
        // discard the composed state (see [revertToBaseline]'s `discardComposedState`).
        val displaces = reloaded.displacesBaselineSlots(baseline)
        // A divergence entirely past the baseline's extent is proven restorable by a block swap; a
        // displacing one is not, and the revert will dispose the group.
        if (displaces) forgetRestorable(key) else rememberRestorable(key)
        // Second piece of evidence: slot divergence alone cannot separate a legitimately moved
        // shape from a broken body. A body that actually threw leaves a captured throwable in
        // `RecomposerInfo.errorState`; one that merely changed shape (for example a body newly
        // wrapped in a content lambda) leaves none. See [ComposeErrorProbe].
        val composeErrors = ComposeErrorProbe.render()
        // Keep requires Compose to hold nothing at both readings, not merely nothing new: a reading
        // that changed either way is reload-related (a reset can clear another key's stamp), and
        // `invalidateGroupsWithKey` silently skips a recomposer holding a non-recoverable error, so
        // a latched error that reads the same at both ends would make the keep's reset a no-op.
        val errorsBefore = errorsAtArm ?: ComposeErrorProbe.NONE
        val quiet = composeErrors == ComposeErrorProbe.NONE && errorsBefore == ComposeErrorProbe.NONE
        // Keep when the divergence is the in-place kind whose revert would reset the group anyway
        // and Compose holds nothing; see [keepShapeMovedBody].
        if (displaces && quiet && keepShapeMovedBody(key, divergeAt, reloaded, baseline)) {
            if (HotSwanReloadDiag.enabled && differs) {
                HotSwanReloadDiag.logGateShapeDiff(key, true, reloaded.renderOwnSlotDiff(baseline))
            }
            return diagGateVerdict(key, true, "shape-moved-kept")
        }
        if (HotSwanReloadDiag.enabled && differs) {
            HotSwanReloadDiag.logGateShapeDiff(key, false, reloaded.renderOwnSlotDiff(baseline))
        }
        revertToBaseline(
            key,
            diagCause = "gate-slot-shape-mismatch",
            discardComposedState = displaces,
            detail = "divergingSlot=$divergeAt displacesBaseline=$displaces " +
                "composeErrors=$composeErrors atArm=$errorsBefore " +
                reloaded.renderOwnSlotDiff(baseline).joinToString(" | "),
            latchReason = "HotSwan: the reload of the composable with funKey=$key was applied and then " +
                "REVERTED on device — its body wrote a different slot sequence than the compiled one " +
                "(own-slot #$divergeAt diverges) AND HotSwan could not rule out that the difference was " +
                "corruption rather than a redesign" +
                (if (composeErrors != ComposeErrorProbe.NONE) " (Compose reported: $composeErrors)" else "") +
                ", so it put the compiled body back. Your edit did NOT take effect for that composable. " +
                "This build does a full reload instead, which applies it.",
        )
        return diagGateVerdict(key, false, "slot-shape-mismatch")
    }

    /**
     * Diagnostic tail shared by every [finishReloadGate] exit: one `gate` line with the verdict and
     * the branch that produced it, then returns [accepted]. Silent unless
     * [HotSwanReloadDiag.enabled].
     */
    private fun diagGateVerdict(key: Int, accepted: Boolean, reason: String): Boolean {
        if (HotSwanReloadDiag.enabled) HotSwanReloadDiag.logGate(key, accepted, reason)
        return accepted
    }

    /**
     * Restores [key]'s compiled body because a sibling from the same delta was reverted, so the
     * delta renders all or nothing. The gate judges one block at a time; leaving the siblings
     * installed would show new decorations around old content, a state neither build ever rendered.
     *
     * Requests `discardComposedState = false` because this key's own slots did not diverge, and
     * passes no `latchReason` because the reverted block already latched one. [revertToBaseline]
     * still discards the group unless this key is in [restorableKeys].
     */
    fun revertSiblingOfRevertedDelta(key: Int) {
        revertToBaseline(key, diagCause = "delta-sibling-of-reverted")
    }

    /**
     * Socket-push counterpart of [revertSiblingOfRevertedDelta], with its own cause string so the
     * log says which path reverted the screen.
     */
    fun revertSiblingOfRevertedPush(key: Int) {
        revertToBaseline(key, diagCause = "push-sibling-of-reverted")
    }

    /**
     * Puts [key]'s compiled body back and recomposes it: the mechanics shared by [revertToBaseline]
     * and [uninstall]. Returns whether [key]'s composed state was discarded; parameters as in
     * [revertToBaseline].
     */
    private fun restoreCompiledBody(key: Int, discardComposedState: Boolean, bashVia: Composer?): Boolean {
        // Read before the drop: whether a block was installed decides whether the compiled body is
        // about to land on a slot run something else wrote.
        val hadBlock = blocks.load().containsKey(key)
        while (true) { // drop only this key's block; generations untouched
            val cur = blocks.load()
            if (key !in cur) break
            if (blocks.compareAndSet(cur, cur - key)) break
        }
        bumpRevertEpoch(key) // escaped work must not run the discarded stream
        forgetInstalledStream(key) // the compiled body is live again, nothing to diff
        trackLiteralReads(key, null) // it reads literals without the interpreted prefix
        // A key without a restorability proof has a group whose slots were written by the installed
        // body, so putting the compiled body back requires disposing the group, whatever the caller
        // asked. Enforced here, where every revert passes. See [restorableKeys].
        val discard = discardComposedState || (hadBlock && key !in restorableKeys.load())
        // After the block is dropped, so the re-inserted group composes the compiled body, and
        // before the generation bump, so the recomposition it schedules sees the reset group.
        //
        // [bashVia] serves the caller that reverts from inside an open composition (containment):
        // the reset opens a `SlotWriter`, which fails against an open reader, so it is recorded as
        // a side effect and runs in the apply phase, still before the scheduled recomposition. The
        // key is marked restorable inside that lambda, only if the reset actually ran, because a
        // side effect can be dropped if any composition in the frame throws.
        if (discard) {
            if (bashVia != null) {
                bashVia.recordSideEffect { if (discardComposedGroupState(key)) rememberRestorable(key) }
            } else if (discardComposedGroupState(key)) {
                rememberRestorable(key)
            }
            // The reset group recomposes the compiled body into an empty run, so the stored
            // baseline no longer describes what is live. Dropping it reopens [install]'s one-time
            // capture.
            forgetBaselineShape(key)
        }
        genFor(key).value++ // recompose this key's composable back to its compiled body
        return discard
    }

    /**
     * Returns [key] to its compiled body because the source returned to it (the host's uninstall).
     *
     * A save that restores the installed app's source leaves nothing to push, so without this the
     * host could only do a full reload. This is [revertToBaseline]'s restore without its failure
     * bookkeeping: no revert count, no latch, and a log line saying the screen now matches the
     * source.
     *
     * Call on the compose thread with no composition open. Returns null when [key] had no block,
     * else whether its composed state had to be discarded (see [restorableKeys]).
     */
    fun uninstall(key: Int): Boolean? {
        if (!blocks.load().containsKey(key)) return null
        val discarded = restoreCompiledBody(key, discardComposedState = false, bashVia = null)
        HotSwanReloadDiag.logUnconditional(
            "HOTSWAN reload UNINSTALLED image=${HotSwanReloadDiag.imageToken} funKey=$key cause=host-uninstall: " +
                "back on its COMPILED body, which is what the source now says." +
                if (discarded) " Its composed state was discarded with it, so its `remember`s reset." else "",
        )
        HotSwanReloadDiag.log("uninstall", "funKey=$key discarded=$discarded installedKeys=${blocks.load().size}")
        return discarded
    }

    /**
     * The keys currently running an installed block; the stats frame reports only install history.
     */
    fun liveKeys(): Set<Int> = blocks.load().keys

    /**
     * Reverts [key] after a failure: drops its block so [blockFor] and [consultValue] return the
     * compiled baseline, and bumps its generation to recompose only this composable ([generations]
     * is untouched). Used by the slot gate, crash containment and sibling reverts.
     *
     * A revert discards an edit the user already saw succeed, so it is reported unconditionally in
     * the device log, in the health ledger ([IosReloadHealthRecorder.recordRevert],
     * `/api/reload-health`), and, on the gate path, as a latch ([latchReason]) that turns the next
     * reload reply into `RestartRequired`, so a full reload lands the edit.
     *
     * Dropping the block cannot restore slots the rejected body overwrote, and the compiled body
     * reading a foreign value would abort on Kotlin/Native. Then the group is disposed and
     * re-inserted ([discardComposedGroupState]) at the cost of this composable's own state: for a
     * displacing gate divergence, always for [containInterpretedFailure], and for any key with a
     * block that is not in [restorableKeys].
     *
     * @param diagCause the machine-readable cause, such as `gate-slot-shape-mismatch`.
     * @param discardComposedState also discard the composed groups; only legal with the slot table
     *   closed (from inside a composition, pass [bashVia]). A request: keys without a restorability
     *   proof are discarded regardless.
     * @param bashVia the open composer to defer the group reset to, or null to reset inline.
     * @param detail optional evidence appended to the log line.
     * @param latchReason a sentence for the next reload reply, or null to record without latching
     *   (containment passes null; the next push installing a fresh stream is its remedy).
     */
    private fun revertToBaseline(
        key: Int,
        diagCause: String,
        discardComposedState: Boolean = false,
        detail: String? = null,
        latchReason: String? = null,
        bashVia: Composer? = null,
    ) {
        val discard = restoreCompiledBody(key, discardComposedState, bashVia)
        IosReloadHealthRecorder.recordRevert(
            key = "funKey=$key $diagCause",
            atUnixMs = (NSDate().timeIntervalSince1970 * 1000.0).toLong(),
            latchReason = latchReason,
        )
        HotSwanReloadDiag.logUnconditional(
            "HOTSWAN reload REVERTED image=${HotSwanReloadDiag.imageToken} funKey=$key cause=$diagCause" +
                (detail?.let { " $it" } ?: "") +
                " — this composable is back on its COMPILED body: the pushed update was accepted but is " +
                "NOT on screen." +
                if (discard) {
                    " Its composed state was discarded with it: the group was disposed and re-inserted, " +
                        "because the compiled body could not safely re-enter a run it did not write. " +
                        "That resets this composable's `remember`s and everything it composes; state in " +
                        "its caller is untouched."
                } else {
                    ""
                },
        )
        if (HotSwanReloadDiag.enabled) {
            HotSwanReloadDiag.logRevert(
                key = key,
                cause = diagCause,
                blocksIdentity = hashCode(),
                generationAfter = peekGeneration(key),
                installedKeys = blocks.load().size,
            )
        }
    }

    /** Drops [key]'s stored baseline so [install]'s one-time capture can re-anchor it. */
    private fun forgetBaselineShape(key: Int) {
        while (true) {
            val cur = baselineShapes.load()
            if (key !in cur) return
            if (baselineShapes.compareAndSet(cur, cur - key)) return
        }
    }

    /** Records that [key]'s live run can be restored by a plain block swap. */
    private fun rememberRestorable(key: Int) {
        while (true) {
            val cur = restorableKeys.load()
            if (key in cur) return
            if (restorableKeys.compareAndSet(cur, cur + key)) return
        }
    }

    /** Withdraws that proof for [key]. */
    private fun forgetRestorable(key: Int) {
        while (true) {
            val cur = restorableKeys.load()
            if (key !in cur) return
            if (restorableKeys.compareAndSet(cur, cur - key)) return
        }
    }

    /**
     * Keeps a reload whose own-slot shape moved, resetting the group when needed so it lands; like
     * [revertToBaseline] except the block stays.
     *
     * Reached only when the divergence is the in-place kind whose revert would reset the group
     * anyway (so the state loss is not new; only the body the group composes changes), and Compose
     * reports no caught error ([ComposeErrorProbe]). A body that is wrong but throws nothing is
     * still admitted, as with an unchanged shape and on the JVM path.
     *
     * The stream is kept, so nothing goes to the health ledger or the latch (a latch would force
     * the full reload this avoids). The log line is unconditional because a reset loses in-body
     * state.
     */
    private fun keepShapeMovedBody(
        key: Int,
        divergeAt: Int,
        reloaded: CompositionShape,
        baseline: CompositionShape,
    ): Boolean {
        // Withdraw any earlier proof first: the live run is now this body's, so later reverts must
        // dispose the group.
        forgetRestorable(key)
        // Usually no reset is needed: Compose has already reconciled the slot run to the kept
        // body's shape (overwritten slots forgotten, extra slots trimmed, new ones appended), and
        // the edit is on screen. The exception is adoption: an index at or after the first
        // divergence whose type matches on both sides may never have been written, leaving the old
        // value in place. [CompositionShape.writesEverySlotItDiverges] rules that out; otherwise
        // the group is reset.
        val needsBash = !reloaded.writesEverySlotItDiverges(baseline)
        if (needsBash) {
            // The keep relies on the reset, so if it fails let the caller revert instead.
            if (!discardComposedGroupState(key)) {
                return false
            }
        }
            // Re-anchor the baseline to the live shape. Otherwise [install]'s capture can never
            // reopen (the block stays), and every later reload would measure against the compiled
            // shape and reset the group again on every save. Safe because [restorableKeys] no
            // longer holds this key, so any revert disposes the group and drops the anchor again
            // (see [revertToBaseline]).
        while (true) {
            val cur = baselineShapes.load()
            if (baselineShapes.compareAndSet(cur, cur + (key to reloaded))) break
        }
        // Both belong to the reset. The revert epoch: the kept body's `LaunchedEffect` already
        // launched during the settling apply, and the reset re-launches it; bumping makes the
        // first, discarded launch decline to run, so a non-idempotent effect does not fire twice.
        // The generation bump composes the kept body into the reset group. Without a reset neither
        // applies (bumping the epoch would suppress the body's only effect).
        if (needsBash) {
            bumpRevertEpoch(key)
            genFor(key).value++
            // Report the state reset to the host too, as its own ledger field: a revert means old
            // code is on screen, a containment means the body threw, and this means new code is
            // running over reset state.
            IosReloadHealthRecorder.recordStateReset(
                key = "funKey=$key",
                atUnixMs = (NSDate().timeIntervalSince1970 * 1000.0).toLong(),
            )
        }
        HotSwanReloadDiag.logUnconditional(
            "HOTSWAN reload KEPT image=${HotSwanReloadDiag.imageToken} funKey=$key " +
                "cause=gate-shape-moved own-slot #$divergeAt " +
                // First root only, capped; the full diff is behind HOTSWAN_DIAG
                // (`logGateShapeDiff`).
                reloaded.renderOwnSlotDiff(baseline).firstOrNull().orEmpty().take(200) +
                " — this composable's slot shape MOVED and Compose was holding no caught error, so the " +
                "reload was KEPT: the edit IS on screen." +
                if (needsBash) {
                    " Its group was also bashed, because at least one slot past the divergence carries the " +
                        "same type on both sides and may therefore never have been written — the new body " +
                        "would have silently inherited the old one's value there. The price is the state " +
                        "inside this composable: its own `remember`s and every `remember` in what it " +
                        "composes. State in its CALLER is untouched, and the same bash and the same loss " +
                        "is what a revert of this shape already paid — the difference is that the edit now " +
                        "lands."
                } else {
                    " Nothing was disposed: the reloaded body wrote every slot it diverged at, so " +
                        "there is nothing it could have silently inherited. Values the OLD body held at " +
                        "those slots were already forgotten by Compose when the new body overwrote them " +
                        "— HotSwan discarded nothing on top of that."
                } + composeQuietEvidenceCaveat(errorCaptureArmed.load()),
        )
        return true
    }

    /**
     * What a keep can truthfully say about its "Compose holds no caught error" evidence: before
     * [errorCaptureArmed] the reading is absent, not clean, since only [discardComposedGroupState]
     * arms Compose's error capture. The decision is unchanged (reverting would cost a full relink
     * on every session's first such edit, and arming capture early would change crash behaviour
     * process-wide); the caveat reports it. Public so `:interpreter-testbed` can pin the wording.
     */
    fun composeQuietEvidenceCaveat(armed: Boolean): String = if (armed) {
        ""
    } else {
        " ⚠ NOTE: Compose's error capture had not been armed in this process yet (only a HotSwan revert or " +
            "bash arms it), so \"holding no caught error\" here is an ABSENT reading rather than a clean " +
            "one — this keep rests on the slot-shape evidence alone."
    }

    /**
     * Makes Compose dispose and re-insert every group carrying [key] through its public live-edit
     * primitive `invalidateGroupsWithKey`, which also invalidates the parent scope so the group can
     * be deleted. A funKey is the group key, so one composable is affected. It also sets Compose's
     * hot-reload flag for the rest of the process (composition throws are then captured, not
     * propagated); accepted because the alternative is a process abort, and only during reloads.
     * Failures are logged and return `false`.
     */
    private fun discardComposedGroupState(key: Int): Boolean {
        try {
            invalidateGroupsWithKey(key)
            // This call sets Compose's hot-reload flag process-wide, after which
            // `RecomposerInfo.errorState` can hold something.
            errorCaptureArmed.store(true)
            return true
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            HotSwanReloadDiag.logUnconditional(
                "HOTSWAN could not discard the composed state of funKey=$key (${t::class.simpleName}) — " +
                    "whichever body ends up composing this group re-enters slots a previous one wrote " +
                    "into. Restart the app if this composable misbehaves.",
            )
            return false
        }
    }

    /** Bumps [key]'s [revertEpochs] stamp. */
    private fun bumpRevertEpoch(key: Int) {
        while (true) {
            val cur = revertEpochs.load()
            if (revertEpochs.compareAndSet(cur, cur + (key to ((cur[key] ?: 0) + 1)))) return
        }
    }

    /**
     * [key]'s current [revertEpochs] stamp (absent reads as `0`). Interpreted work that escapes the
     * composition reads it when built and when invoked, and declines to run if the stream was
     * discarded in between (see `buildSuspendLambda`).
     */
    internal fun revertEpochOf(key: Int): Int = revertEpochs.load()[key] ?: 0

    /**
     * Per-key runtime crash containment, the revert half of [runContained]'s boundary, called when
     * [key]'s validated stream throws while executing: reverts this key via [revertToBaseline]
     * (until the next reload installs a new stream), drops its pending gate mark, records the
     * containment in [IosReloadHealthRecorder] and logs one unconditional line. Cancellation never
     * reaches here, and the [IosReloadCrashBackstop] budget is not consumed.
     */
    internal fun containInterpretedFailure(
        key: Int,
        failure: Throwable,
        bodyKind: String = "interpreted",
        bashVia: Composer? = null,
    ) {
        // Always discard the composed state: a body that threw part-way may already have rewritten
        // its own slots (a `remember`, a `changed`, a keyed-remember holder), and the compiled body
        // reading them back would hit an unchecked cast with no containment (an abort on
        // Kotlin/Native). The composer was abandoned mid-body, so the run cannot be inspected; an
        // unnecessary state reset is the safe choice for a body that already crashed.
        revertToBaseline(key, "runtime-crash-containment", discardComposedState = true, bashVia = bashVia)
        while (true) { // consume any pending gate mark; the block it would judge is gone
            val cur = pendingGates.load()
            if (key !in cur) break
            if (pendingGates.compareAndSet(cur, cur - key)) break
        }
        while (true) { // and its arm-time error stamp
            val cur = errorMarkAtArm.load()
            if (key !in cur) break
            if (errorMarkAtArm.compareAndSet(cur, cur - key)) break
        }
        val kind = failure::class.simpleName ?: "UnknownThrowable"
        val detail = failure.message?.let { ": ${it.take(160)}" } ?: ""
        IosReloadHealthRecorder.recordContainment(
            key = "funKey=$key $kind$detail",
            atUnixMs = (NSDate().timeIntervalSince1970 * 1000.0).toLong(),
        )
        // Through the shared unconditional writer, which escapes `%` for NSLog and lets tests
        // assert the text.
        HotSwanReloadDiag.logUnconditional(
            "HOTSWAN $bodyKind body for funKey=$key threw at runtime ($kind$detail) — CONTAINED: " +
                "this composable reverts to its compiled baseline (siblings unaffected, app kept alive) " +
                "and stays there until the next reload installs a new stream for it. Its composed state " +
                "was discarded too — its own `remember`s and everything it composes — because a body " +
                "that threw part-way may already have rewritten its own slots, and putting the compiled " +
                "body back over them is not survivable.",
        )
    }

    /**
     * Whether a reloaded body is installed for [key]: a lock-free read of the snapshot [blockFor]
     * consults. Lets the native-delta delivery contract observe an `installed → not installed`
     * transition (a gate revert or containment), which nothing else announces.
     */
    fun isInstalled(key: Int): Boolean = blocks.load().containsKey(key)

    /**
     * Whether this key still awaits its gate verdict. The mark is consumed by [finishReloadGate] or
     * by containment, so its absence means the composition has run the reloaded body. Lets the
     * delta settle (`HotSwanDeltaPoll.settleWatchedInstall`) wait for the gate instead of a fixed
     * delay. A key that never armed a gate reads `false`, so the caller also keeps a short minimum
     * wait.
     */
    fun isReloadGatePending(key: Int): Boolean = key in pendingGates.load()

    /**
     * Whether this key's composable has composed in this process ([recordComposition] runs in every
     * adapter shell). The delta settle uses it to tell apart keys [isReloadGatePending] reports as
     * `false`: a key that never composed cannot revert or throw, so it need not be waited on, while
     * a key that composed without a gate runs unjudged and gets the full settle window.
     */
    fun hasComposed(key: Int): Boolean = compositionHandles.load().containsKey(key)

    /** A snapshot of every key with a reloaded body installed. */
    internal fun installedKeys(): Set<Int> = blocks.load().keys

    /**
     * The registry as a snapshot, from key to the installed block object.
     *
     * [HotSwanNativeDelta] diffs these objects by identity to learn which keys a delta wrote,
     * including replacements of existing keys (every later save re-installs over the previous one).
     * [commitBlock] always stores a freshly allocated wrapper, so identity differs on every
     * install; `==` would miss a replacement just as a key-set diff would.
     */
    internal fun installedBlocks(): Map<Int, Any> = blocks.load()

    /** The installed block for [key] if any, else the compiled [baseline] (a stable singleton). */
    fun blockFor(key: Int, baseline: Any): Any {
        // Subscribe to this key's generation so install(key) recomposes only this composable. Kept
        // in a local so the tracer can report the value read.
        val generation = genFor(key).value
        val installed = blocks.load()[key] // lock-free read of the copy-on-write snapshot
        if (HotSwanReloadDiag.enabled) {
            HotSwanReloadDiag.logConsultOnce(key, hashCode(), generation, installed != null, "blockFor")
        }
        return installed ?: baseline
    }

    /**
     * Prologue consult for a value-returning `@Composable fun f(...): T`, which has no restart
     * group of its own, so its injected prologue calls this at the top of the lowered body:
     *
     *   `val r = HotSwanBlocks.consultValue(KEY, arrayOf(p1..pN), $composer)
     *    if (r != null) return r[0] as T`
     *
     * One compiled call avoids `FunctionN.invoke` resolution in IR, which is fragile on
     * Kotlin/Native. The generation read subscribes the caller's scope. Returns null when nothing
     * is installed, else a one-element array so a null result differs from absent. `changed = 0`
     * means "unknown".
     */
    @Suppress("UNCHECKED_CAST")
    fun consultValue(key: Int, args: Array<Any?>, c: Any): Array<Any?>? {
        // Subscribe so install(key) recomposes the caller's scope. Kept in a local for the tracer.
        val generation = genFor(key).value
        val installedBlock = blocks.load()[key]
        if (HotSwanReloadDiag.enabled) {
            HotSwanReloadDiag.logConsultOnce(key, hashCode(), generation, installedBlock != null, "consultValue")
        }
        val block = installedBlock ?: return null
        val composer = c as androidx.compose.runtime.Composer
        val r = when (args.size) {
            0 -> (block as (androidx.compose.runtime.Composer, Int) -> Any?)(composer, 0)
            1 -> (block as (Any?, androidx.compose.runtime.Composer, Int) -> Any?)(args[0], composer, 0)
            2 -> (block as (Any?, Any?, androidx.compose.runtime.Composer, Int) -> Any?)(args[0], args[1], composer, 0)
            3 -> (block as (Any?, Any?, Any?, androidx.compose.runtime.Composer, Int) -> Any?)(
                args[0], args[1], args[2], composer, 0,
            )
            4 -> (block as (Any?, Any?, Any?, Any?, androidx.compose.runtime.Composer, Int) -> Any?)(
                args[0], args[1], args[2], args[3], composer, 0,
            )
            5 -> (block as (Any?, Any?, Any?, Any?, Any?, androidx.compose.runtime.Composer, Int) -> Any?)(
                args[0], args[1], args[2], args[3], args[4], composer, 0,
            )
            6 -> (block as (Any?, Any?, Any?, Any?, Any?, Any?, androidx.compose.runtime.Composer, Int) -> Any?)(
                args[0], args[1], args[2], args[3], args[4], args[5], composer, 0,
            )
            // Beyond the supported value arity band: fall back to the compiled body.
            else -> return null
        }
        // Contained crash ([runContained] caught a throw and reverted this key): report absent so
        // the caller's original body runs in this pass, never the sentinel as a value.
        if (r === ContainedFailure) return null
        return arrayOf(r)
    }

    /**
     * Drops every installed block, reverting to compiled baselines. The per-key [generations] are
     * kept: composables are subscribed to those `MutableState`s, and replacing them would orphan
     * the subscriptions. Only changes recompose, so the retained values are harmless.
     */
    fun clear() {
        // Bump every installed key's revert epoch, so escaped work (a suspend body queued into a
        // `LaunchedEffect`) declines to run a dropped stream. [revertEpochs] itself is never reset,
        // so a stamp taken before a clear cannot read as current.
        for (key in blocks.load().keys) bumpRevertEpoch(key)
        blocks.store(emptyMap()) // generations kept (see above)
        // Gate state belongs to the composition being torn down; a new composition records its own,
        // and baselines and pending marks are recaptured on the next gated install.
        compositionHandles.store(emptyMap())
        baselineShapes.store(emptyMap())
        pendingGates.store(emptySet())
        // Cleared with the rest. Dropping blocks without resetting their groups would leave the
        // compiled body over slots a kept body wrote (see [restorableKeys]); that is sound only
        // because callers of [clear] are test tear-downs, where the composition goes away too. A
        // production caller would have to reset those groups first.
        restorableKeys.store(emptySet())
        errorMarkAtArm.store(emptyMap())
        // No block remains, so the next install is a first install with nothing to diff against.
        installedStreams.store(emptyMap())
        retireAllLiteralReads()
        reinitArmedKeys.store(emptySet())
        // Stale consult stamps would swallow the first `consult` line after the reset.
        HotSwanReloadDiag.clearConsultStamps()
        // A pending revert latch would describe a reload that no longer exists and bounce an
        // unrelated push to a full reload, so consume and discard it. The ledger counts are
        // untouched.
        IosReloadHealthRecorder.consumeLatchedRevertReason()
    }

    /**
     * Resets the registry across a warm restart, so the swapped-in image renders its own bodies.
     *
     * With the `hotswan.iosSharedWorldReload` link the reload framework and the app share this
     * object, so the incoming image would otherwise render the outgoing world's installed bodies
     * over its own compiled code.
     *
     * Call at the swap, after the outgoing root stops composing and before the incoming image
     * composes, and never inside a composition pass (the group reset opens a `SlotWriter`; a
     * misplaced call shows as `bashed` below `dropped` in the log). Production code calls this
     * together with `Interpreter.resetForWarmRestart()` (the literal overlay, which has the same
     * hazard) through [HotSwanWarmRestartReset.runAtSwap].
     *
     * Returns how many keys had a block.
     */
    fun resetForWarmRestart(): Int {
        // Snapshot before anything is dropped.
        val installed = installedKeys()
        // Reset groups first, then drop blocks: the reverse of [revertToBaseline], which drops
        // first so the re-inserted group composes the compiled body. Here nothing is being
        // restored. Drop-then-reset would leave a moment where the compiled body sits over a run
        // the interpreted body wrote; reset-then-drop leaves only a moment where the interpreted
        // body composes into its own empty run.
        var bashed = 0
        for (key in installed) {
            if (discardComposedGroupState(key)) bashed++
        }
        // A suspend body from the outgoing world may still be queued on the main dispatcher, and a
        // shared registry would let it find its key alive again; bumping the epoch makes it
        // decline. See [revertEpochs].
        for (key in installed) bumpRevertEpoch(key)
        blocks.store(emptyMap()) // the incoming image must consult an empty map
        // Every handle points at the outgoing composition's slot table.
        compositionHandles.store(emptyMap())
        // A baseline from the outgoing composition is not ground truth for the incoming one and
        // would make the gate revert faithful reloads.
        baselineShapes.store(emptyMap())
        // Gates armed in the outgoing world will never be consumed; left behind,
        // [isReloadGatePending] would make the delta settle wait for a verdict that never comes.
        pendingGates.store(emptySet())
        // The arm-time error stamps of those gates.
        errorMarkAtArm.store(emptyMap())
        // The inconclusive marker, which would mislabel an unrelated keep in the incoming world.
        inconclusiveKeys.store(emptySet())
        // Restorability proofs describe live runs in the outgoing composition.
        restorableKeys.store(emptySet())
        // The next install is a first install with nothing to diff against. The re-init arm goes
        // too: its scheduled disarm rode a side effect of the outgoing composition and will never
        // run.
        installedStreams.store(emptyMap())
        retireAllLiteralReads()
        reinitArmedKeys.store(emptySet())
        // Kept: [generations], whose `MutableState`s are the subscriptions; replacing them would
        // orphan every subscribed composable, and inherited values are benign because only changes
        // recompose. Kept: [errorCaptureArmed], a process-wide fact (Compose's hot-reload flag
        // stays set across a warm restart); clearing it would make [composeQuietEvidenceCaveat]
        // call a real reading absent.
        //
        // Reset like [clear]: consult stamps, and the pending revert latch, which a warm restart
        // (itself a full reload) makes meaningless. The ledger counts are untouched.
        HotSwanReloadDiag.clearConsultStamps()
        IosReloadHealthRecorder.consumeLatchedRevertReason()
        // Logged even when zero, so "nothing was installed" and "the reset never ran" can be told
        // apart.
        HotSwanReloadDiag.logUnconditional(
            "HOTSWAN registry RESET for a warm restart image=${HotSwanReloadDiag.imageToken} " +
                "dropped=${installed.size} bashed=$bashed. The swapped-in image now composes its own " +
                "compiled bodies." +
                if (bashed < installed.size) {
                    " WARNING: ${installed.size - bashed} group(s) could not be discarded (the lines " +
                        "above name them): if the outgoing composition is still composing, it may read " +
                        "a slot run it did not write. Restart the app if it misbehaves before the swap " +
                        "completes."
                } else {
                    ""
                },
        )
        return installed.size
    }
}
