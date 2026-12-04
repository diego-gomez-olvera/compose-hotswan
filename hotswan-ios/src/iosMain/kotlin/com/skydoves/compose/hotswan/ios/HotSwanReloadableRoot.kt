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
package com.skydoves.compose.hotswan.ios

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import com.skydoves.compose.hotswan.reload.HotSwanExitRegistry
import com.skydoves.compose.hotswan.reload.HotSwanReloadDiag
import com.skydoves.compose.hotswan.reload.IosReloadCrashBackstop
import com.skydoves.compose.hotswan.reload.IosReloadHealthRecorder
import kotlinx.coroutines.delay
import platform.Foundation.NSFileManager
import platform.Foundation.NSLog

private const val TAG = "HOTSWAN"

/**
 * Default cadence for the continuous save loop: large enough not to thrash the file, small enough that what
 * reaches disk is never far behind the live state. The loop is the only writer, so a change made within
 * this interval before a warm-restart swap comes back as its previously saved value; shrinking it narrows
 * that window but can never close it.
 */
private const val DEFAULT_SAVE_INTERVAL_MS = 300L

/**
 * The `key(…)` object key that anchors the app subtree's composite key path; see the note at the bottom of
 * [HotSwanReloadableRoot].
 *
 * This is a wire constant, not a label. Its `hashCode()` is mixed into the `currentCompositeKeyHash` of every
 * `rememberSaveable` slot in every consuming app, so the exact character sequence is part of the on-disk
 * `hotswan_state.bin` contract, and changing it resets every consumer's saved state once. It is spelled out
 * in full rather than derived from a class reference so a rename or repackage cannot move it by accident.
 */
private const val ROOT_ANCHOR: String = "com.skydoves.compose.hotswan.ios.HotSwanReloadableRoot#1"

/**
 * Preserves Compose state across a warm-restart hot reload on iOS. A Kotlin/Native port of the Android
 * `SaveableRegistryInjector` design, adapted to a reload model where the pre- and post-reload roots live in
 * two separate Kotlin/Native worlds that share no Kotlin global, only the filesystem.
 *
 * Wrap the app's iOS entry in it:
 *
 * ```
 * fun MainViewController(): UIViewController =
 *     ComposeUIViewController { HotSwanReloadableRoot { App() } }
 * ```
 *
 * ### How it works
 *  1. **Restore (first composition).** [remember] reads the state file written by the previous world before
 *     it was swapped out, decodes it with [HotSwanStateCodec], and seeds a registry through the official
 *     `SaveableStateRegistry(restoredValues, canBeSaved)` factory. Children's `rememberSaveable` then
 *     restores through `consumeRestored(key)`, the same API that restores state across an Android
 *     configuration change.
 *  2. **Provide.** `CompositionLocalProvider(LocalSaveableStateRegistry provides registry)` makes it the
 *     registry every `rememberSaveable`, saveable navigation and `LazyListState` under [content] uses.
 *  3. **Save continuously.** A [LaunchedEffect] runs `performSave()`, encodes and writes every
 *     [saveIntervalMillis]. The swapping container lives in the app's static world and cannot ask the
 *     active (`dlopen`ed) root to save on demand, so the root saves itself, independent of dispose ordering.
 *  4. **Dispose: report, never write.** `onDispose` performs a final `performSave()` and logs it without
 *     committing: children are forgotten before this ancestor effect, so the dispose-time save is a
 *     truncation of the live state. Only a live composition writes the state file.
 *
 * ### What survives
 *  - **Survives:** `rememberSaveable` values, `LazyListState`/`LazyGridState` scroll, saveable navigation
 *    back stacks: anything a `Saver` reduces to the [HotSwanStateCodec] leaf set. A plain `remember { … }` of
 *    a serializable value also survives, because the compiler's promote pass rewrites it to
 *    `rememberSaveable` (on unless a consumer opts out; see
 *    `InterpreterCompilerGradlePlugin.iosPromoteRememberEnabled`).
 *  - **Does not survive:** `ViewModel`/DI-scoped objects, and any value no `Saver` reduces to the leaf set,
 *    as on an Android configuration change.
 *  - **Bounded staleness:** a warm restart restores the last completed save tick, so a change made within
 *    the final [DEFAULT_SAVE_INTERVAL_MS] before the swap comes back as its previous value. Only the full
 *    reload restores from disk; the instant and delta tiers never save, so they cannot lose it.
 *
 * @param stateFilePath where to persist and restore the save form. Defaults to `Documents/hotswan_state.bin`
 *   (see [defaultHotSwanStateFilePath]).
 * @param saveIntervalMillis continuous-save cadence.
 */
@Composable
fun HotSwanReloadableRoot(
    stateFilePath: String = defaultHotSwanStateFilePath(),
    saveIntervalMillis: Long = DEFAULT_SAVE_INTERVAL_MS,
    content: @Composable () -> Unit,
) {
    // The tree this world was seeded with, kept as the baseline the drift detector diffs the live save tree
    // against (see [HotSwanStateDiagnostics]). Without it a key the new composition never asked for is
    // indistinguishable from a screen not yet visited, and the state loss stays silent.
    val restoredTree = remember(stateFilePath) {
        // Cold-launch bound. `performSave()` re-emits every restored-but-never-consumed key, so without a
        // per-launch wipe [stateFilePath] grows without bound and a cold launch restores the previous
        // session's UI. It runs here too because the container is wired by hand, while this root is injected
        // by the compiler. Process-latched (see [hotSwanColdLaunchResetForRoot]), so it is a no-op after the
        // container's reset and in a warm restart's `dlopen`ed image, which must keep the state it restores.
        // Folded into this existing `remember` because a new sibling group above the provider would re-key
        // every consumer's saved state (see the key-anchor note at the bottom of this function).
        hotSwanColdLaunchResetForRoot(stateFilePath)
        // `lift()` is the restore half of the domain-object ladder (see [HotSwanDomainState]): every sentinel
        // `String` the previous world wrote for an app-defined domain object becomes a real instance in this
        // world again, so a `listSaver` back stack of routes, or a `SaveableStateHolder` keyed by a route
        // object, comes back instead of resetting to the start destination. It is an expression around the
        // existing read, not a new `remember`, for the same key-anchor reason.
        HotSwanDomainState.lift(HotSwanStateCodec.readFromFile(stateFilePath))
    }

    val registry = remember(stateFilePath) {
        val restored = restoredTree
        NSLog(
            "$TAG HotSwanReloadableRoot RESTORE from $stateFilePath -> " +
                "${restored?.size ?: -1} key(s) ${restored?.keys ?: "<none>"}",
        )
        // Warm-restart crash containment. Install the Kotlin/Native unhandled-exception hook first
        // (idempotent) so the window is enforced. If the container left a warm-restart marker (written right
        // before it embeds a freshly `dlopen`ed reload image; see HotSwanReloadContainer.swap), this root's
        // fresh effects are about to run against reloaded code, so open the reload crash-backstop window.
        // The marker, not "restored != null", decides: an empty-state warm restart restores nothing yet
        // still needs containment. A cold launch has no marker, so a genuine startup crash still aborts
        // normally, as with the JVM backstop.
        IosReloadCrashBackstop.installHook()
        val warmRestart = consumeWarmRestartMarker()
        if (warmRestart) {
            IosReloadCrashBackstop.markReloadApplied()
        }
        // Diagnostic (silent unless HOTSWAN_DIAG is set): which image is building this composition. After a
        // warm restart the process holds two Kotlin/Native images, each with its own `HotSwanBlocks`;
        // pairing this line's `image=` with the `install`/`consult` lines' tells a stale push from a real
        // one. Emitted inside this existing `remember` for the key-anchor reason.
        HotSwanReloadDiag.log(
            "composition",
            "root=HotSwanReloadableRoot warmRestart=$warmRestart " +
                "restoredKeys=${restored?.size ?: -1} stateFile=$stateFilePath",
        )
        SaveableStateRegistry(
            restoredValues = restored,
            canBeSaved = { HotSwanStateCodec.canBeSaved(it) },
        )
    }

    // Start the on-device op-stream reload socket server once, so the host Gradle task can push reload
    // frames straight into this live process (port published to `Documents/hotswan_v2_port`). Idempotent;
    // independent of the state-save loop below.
    LaunchedEffect(Unit) {
        // Install the crash-backstop hook before the socket server can accept a push: a socket reload opens
        // the containment window (HotSwanBlocks.install → markReloadApplied), and the hook must already be
        // installed for that window to contain a coroutine crash. Idempotent.
        IosReloadCrashBackstop.installHook()
        // Run the startup exit aggregator (every module's @HotSwanExitRegistrarFn registrar) before the
        // server starts, so no pushed op-stream id can resolve to an unregistered target.
        HotSwanExitRegistry.runStartupAggregator()
        HotSwanReloadServer.ensureStarted()
    }

    // When a warm-restart swap disposes this root's composition, close this image's reload listener.
    // Kotlin globals are per image, so the swapped-in image's server cannot reach the old one; only this
    // dispose hook runs in the old image's world. Without it every reload would leave a stale LISTEN socket
    // behind (8601, 8602, …) until the 20-port scan range is exhausted. The port file is left alone (the new
    // image's server rewrites it on bind; see [HotSwanReloadServer.stop]); if this composition is re-created
    // without a swap, the start effect above re-arms the reset server idempotently.
    DisposableEffect(Unit) {
        onDispose {
            HotSwanReloadServer.stop()
        }
    }

    // Continuous save: the only writer of the state file.
    LaunchedEffect(registry, restoredTree, stateFilePath, saveIntervalMillis) {
        // The per-tick latches live in [PeriodicSaveDecider], which is pure and unit-tested. This loop only
        // ticks, asks, performs the IO and logs.
        val decider = PeriodicSaveDecider()
        // The ladder's own loss latch, alongside the codec's `dropKindCount`: a restore-side ladder loss
        // produces no codec drop, so polling `dropKindCount` alone cannot surface it, and polling a summary
        // string would re-log on every tick.
        var reportedDomainLossKinds = HotSwanDomainState.lossKindCount()
        while (true) {
            delay(saveIntervalMillis)
            // Guarded (see [attemptPeriodicSave]): a throwing consumer `Saver` must not cancel the sole
            // writer of `hotswan_state.bin`; the failure is recorded and retried next tick. `lower()`, the
            // save half of the domain-object ladder (a domain object the codec cannot express becomes a
            // sentinel `String`), runs inside the guarded step because it calls consumer `equals`/`hashCode`.
            val attempt = attemptPeriodicSave(registry::performSave) {
                HotSwanStateCodec.encode(HotSwanDomainState.lower(it))
            }
            attempt.failure?.let { HotSwanStateDiagnostics.noteSaveFailure(it) }
            val freshFailure = HotSwanStateDiagnostics.consumeFreshSaveFailure()
            // A failed `performSave()` yields no tree, so skip the tick rather than feed the decider a
            // phantom "0 keys" that would log a key-count change and flap back. A failed encode still has a
            // valid tree and falls through with `encoded = null`: no write, but drift detection and the
            // key-count log still work.
            val saved = attempt.saved
            if (saved == null) {
                // Same reporter as the success path, so "your state did not survive" has one vocabulary.
                HotSwanStateDiagnostics.describeStateLoss(emptyList(), null, freshFailure)
                    ?.let { NSLog("$TAG HotSwanReloadableRoot $it") }
                continue
            }
            val bytes = attempt.encoded
            val plan = decider.onTick(
                keyCount = saved.size,
                encoded = bytes,
                oversizedNote = bytes?.let { describeOversizedStateFile(it.size, saved.size) },
                drift = HotSwanStateDiagnostics.detectDrift(restoredTree, saved),
                dropKindCount = HotSwanStateCodec.dropKindCount(),
            )
            var written = false
            plan.bytesToWrite?.let { toWrite ->
                written = HotSwanStateCodec.writeBytesToFile(stateFilePath, toWrite)
                // Only a successful write advances the dedup latch; otherwise one failure would make every
                // later tick see "unchanged" and saving would quietly stop.
                if (written) decider.commitWrite(toWrite)
            }
            // The cold-launch bound stopped running and orphan keys are accumulating. Logged once, and
            // never an eviction (see [describeOversizedStateFile]).
            plan.oversizedNote?.let { NSLog("$TAG HotSwanReloadableRoot $it") }
            if (plan.logKeyCountLine) {
                NSLog(
                    "$TAG HotSwanReloadableRoot periodic save: ${saved.size} key(s) " +
                        "${saved.keys} written=$written",
                )
            }

            // One report for "why did my state reset?":
            // (1) positional-key drift (the edit moved the Compose group keys under a slot);
            // (2) non-encodable leaves the codec dropped, named by slot path and type;
            // (3) a save tick that threw;
            // (4) the cause this process cannot observe: a plain `remember` the compiler refused to promote
            //     never reaches the registry. The report always names it and points at the build log, so
            //     (1) to (3) are not mistaken for the only ways state can be lost.
            // Every input is pre-latched by [PeriodicSaveDecider] / [consumeFreshSaveFailure], so a healthy
            // session logs nothing and a persistent fault logs once.
            // A domain loss is fresh only when a new kind of ladder loss appeared since the last report,
            // counted by distinct kinds rather than compared as strings.
            val freshDomainLoss = HotSwanDomainState.lossKindCount() > reportedDomainLossKinds ||
                (plan.dropSummaryLine && HotSwanDomainState.refusalSummary() != null)
            if (freshDomainLoss) reportedDomainLossKinds = HotSwanDomainState.lossKindCount()
            // Publish the same fact to the host, which reads none of these log lines: a value the codec
            // cannot encode restores as its `init()` default after the next warm restart. It is a level, so
            // re-publishing an unchanged count is a no-op.
            IosReloadHealthRecorder.recordUnsaveableStateKinds(HotSwanStateCodec.dropKindCount().toLong())
            HotSwanStateDiagnostics.describeStateLoss(
                drift = plan.freshDrift,
                dropSummary = if (plan.dropSummaryLine) HotSwanStateCodec.dropSummary() else null,
                saveFailure = freshFailure,
                // A codec drop names the type; this names which ladder rung refused it, and so what would
                // fix it. It is also the only signal for a restore-side loss, hence its own latch above.
                domainDetail = if (freshDomainLoss) HotSwanDomainState.refusalSummary() else null,
            )?.let { NSLog("$TAG HotSwanReloadableRoot $it") }
        }
    }

    // Final save on dispose: reported, never written.
    //
    // Only a live composition writes `hotswan_state.bin`. `SaveableStateRegistry.performSave()` returns the
    // unconsumed `restored` entries plus every provider still registered, but Compose forgets children
    // before this ancestor effect, so by `onDispose` the live providers have unregistered and survivors may
    // be hollow (a navigation `SaveableStateHolder` whose child registry emptied saves an empty bundle). The
    // dispose-time save is a truncation, never fresher than the loop's last write, and writing it would also
    // race the incoming root's restore of the same path.
    //
    // The periodic loop is the live writer: it is cancelled as part of disposal and cannot interleave with
    // teardown (both run on the composition's main-thread dispatcher). While the outgoing composition is
    // still alive beside the incoming one, its skip-if-identical write guard holds the rule, because a
    // detached composition's save form does not change; its snapshot is at most one [saveIntervalMillis]
    // old. See [HotSwanFinalSaveTest].
    //
    // The report costs one line per dispose. It is `runCatching`-guarded because `performSave()` runs
    // arbitrary consumer lambdas mid-teardown, and a diagnostic must never take `Composition.dispose()`
    // down with it.
    DisposableEffect(registry, stateFilePath) {
        onDispose {
            val saved = runCatching { registry.performSave() }
            NSLog(
                "$TAG HotSwanReloadableRoot onDispose performSave(): " +
                    saved.fold(
                        onSuccess = { "${it.size} key(s) ${it.keys}" },
                        onFailure = { "threw ${it::class.simpleName}: ${it.message}" },
                    ) +
                    " (reported only — a disposing root never writes $stateFilePath)",
            )
        }
    }

    // Key anchor: why a change to this function must not reset the app's saved state.
    //
    // Every `rememberSaveable` key under here is `currentCompositeKeyHash`, which the Compose runtime
    // accumulates over ancestor groups as
    //     h = (((h rol 3) xor groupKey) rol 3) xor rGroupIndex
    // (`Composer.updateCompoundKeyWhenWeEnterGroupKeyHash`; `GapComposer.compoundWith` in 1.9+).
    // This root is the outermost ancestor of the entire app, and `rGroupIndex` is the group's ordinal among
    // its object-key-less siblings (`GapComposer.rGroupIndexOf`). Every `remember` / `LaunchedEffect` /
    // `DisposableEffect` written above the provider in this body is such a sibling, so adding or removing
    // one would shift the provider's ordinal and re-key every saved slot in the user's app.
    //
    // `key(…)` prevents that: an object-keyed (movable) group is entered with `effectiveRGroupIndex` fixed
    // at 0 (`GapComposer`: `if (objectKey == null) rGroupIndex++`, and the `dataKey != null` branch passes
    // `0`), so `key(…)`-ed content no longer depends on how many effects live in this body.
    //
    // What is and is not frozen. The `CompositionLocalProvider` is inside the anchor (its sole child,
    // `rGroupIndex` 0), so it contributes nothing position-dependent. HotSwan's contribution to every app
    // key is:
    //   frozen     · [ROOT_ANCHOR]'s `hashCode()` (an object key, so its ordinal is forced to 0);
    //   frozen     · this function's own `startRestartGroup` key, which Compose derives from the FQN and
    //                signature rather than source offsets, so editing this body cannot move it;
    //   not frozen · this function's restart key moves if it is renamed or re-signatured;
    //   not frozen · for consumers on the auto-injected entry, the wrapper lambda in
    //                [hotSwanComposeUIViewController] (`ComposeUIViewController(content = { … })`), whose
    //                key is source-offset-derived, so editing HotSwanEntry.kt above it moves it. (A
    //                consumer who wraps this root by hand owns that lambda.)
    // Both residuals move only when HotSwan's own source changes structurally, which means a new artifact,
    // a rebuild, a reinstall and a cold launch, and [hotSwanColdLaunchResetOnce] deletes the state file on
    // every cold launch. That reset is what makes the residual harmless.
    //
    // [ROOT_ANCHOR] is a wire constant: changing its text re-keys every consumer's saved state once.
    // [content] is forwarded, never re-wrapped in a `{ content() }` trailing lambda, which would add one
    // more HotSwan-owned group to every app key.
    key(ROOT_ANCHOR) {
        CompositionLocalProvider(LocalSaveableStateRegistry provides registry, content = content)
    }
}

/**
 * The outcome of one periodic-save tick's two fallible steps.
 *
 * @property saved what `performSave()` returned, or `null` if it threw (the tick then has no tree at all).
 * @property encoded the codec's bytes, or `null` when there was nothing to save or `encode()` threw.
 * @property failure a human description of whichever step threw, or `null` on a clean tick.
 */
internal class PeriodicSaveAttempt(
    val saved: Map<String, List<Any?>>?,
    val encoded: ByteArray?,
    val failure: String?,
)

/**
 * Runs one tick's `performSave()` and `encode()` with both steps contained: the guarded half of
 * [HotSwanReloadableRoot]'s save loop, extracted from the `LaunchedEffect` so it can be tested off device.
 *
 * Both steps run consumer code: `performSave()` invokes every registered provider's `Saver.save`, and
 * `encode()` walks what they returned, calling `equals`/`hashCode` on user keys. An escape from either would
 * cancel the save loop, the sole writer of `hotswan_state.bin`, and state would silently stop being
 * persisted for the rest of the session. So a throw becomes a recorded, retried failure.
 *
 * `CancellationException` is rethrown: it is the composition being disposed, not a `Saver` fault, and
 * containing it would keep a cancelled loop alive for one more tick.
 */
internal fun attemptPeriodicSave(
    performSave: () -> Map<String, List<Any?>>,
    encode: (Map<String, List<Any?>>) -> ByteArray,
): PeriodicSaveAttempt {
    val saved = runCatching { performSave() }.getOrElse { t ->
        if (t is kotlin.coroutines.cancellation.CancellationException) throw t
        return PeriodicSaveAttempt(null, null, describeSaveThrow("performSave()", t))
    }
    // Nothing registered yet (or everything unregistered): a clean tick with nothing to write.
    if (saved.isEmpty()) return PeriodicSaveAttempt(saved, null, null)
    val bytes = runCatching { encode(saved) }.getOrElse { t ->
        if (t is kotlin.coroutines.cancellation.CancellationException) throw t
        return PeriodicSaveAttempt(saved, null, describeSaveThrow("encode()", t))
    }
    return PeriodicSaveAttempt(saved, bytes, null)
}

/** Stable one-line rendering of a save-step throw. It is the dedup key of the failure tally, so it must
 *  not embed anything per tick (no timestamps, no counts). */
private fun describeSaveThrow(step: String, t: Throwable): String =
    "$step threw ${t::class.simpleName ?: "Throwable"}: ${t.message ?: "<no message>"}"

/**
 * Reads and deletes the warm-restart marker the reload container drops before it embeds a freshly
 * `dlopen`ed image (see [hotSwanWarmRestartMarkerPath] / `HotSwanReloadContainer.swap`). Returns `true` if it
 * was present, meaning this composition is a warm-restart root (open the crash-backstop window) rather than a
 * cold launch (leave it closed so a genuine startup crash still aborts). Consumed once, so a later
 * re-composition in the same image without a fresh swap does not reopen the window. Best-effort: any failure
 * to read or delete degrades to "cold" (no containment), never a crash.
 */
@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
private fun consumeWarmRestartMarker(): Boolean {
    val path = hotSwanWarmRestartMarkerPath() ?: return false
    val fm = NSFileManager.defaultManager
    if (!fm.fileExistsAtPath(path)) return false
    fm.removeItemAtPath(path, null)
    return true
}
