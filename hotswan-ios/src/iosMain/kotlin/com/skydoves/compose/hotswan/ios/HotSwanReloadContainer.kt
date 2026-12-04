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

import com.skydoves.compose.hotswan.interpreter.runtime.Interpreter
import com.skydoves.compose.hotswan.reload.HotSwanReloadDiag
import com.skydoves.compose.hotswan.reload.HotSwanWarmRestartReset
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCClass
import kotlinx.cinterop.ObjCObject
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.interpretCPointer
import kotlinx.cinterop.interpretObjCPointerOrNull
// The C function pointer call operator `CPointer<CFunction<..>>.invoke(..)` is a top-level
// extension in kotlinx.cinterop; import it to call `factory(self, sel)`.
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.objcPtr
import kotlinx.cinterop.ptr
import kotlinx.cinterop.rawValue
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.Foundation.NSBundle
import platform.Foundation.NSClassFromString
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSLog
import platform.Foundation.NSRunLoop
import platform.Foundation.NSRunLoopCommonModes
import platform.Foundation.NSTimer
import platform.Foundation.timeIntervalSince1970
import kotlin.native.ref.WeakReference
import platform.UIKit.UIColor
import platform.UIKit.UIStatusBarAnimation
import platform.UIKit.UIStatusBarStyle
import platform.UIKit.UIView
import platform.UIKit.UIViewAutoresizingFlexibleHeight
import platform.UIKit.UIViewAutoresizingFlexibleWidth
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
// ObjC category methods (UIViewController containment) map to Kotlin/Native top-level
// extension functions in platform.UIKit, so they must be imported explicitly.
import platform.UIKit.addChildViewController
import platform.UIKit.didMoveToParentViewController
import platform.UIKit.removeFromParentViewController
import platform.UIKit.willMoveToParentViewController
import platform.darwin.NSObject
import platform.objc.class_copyMethodList
import platform.objc.class_getClassMethod
import platform.objc.method_getImplementation
import platform.objc.method_getName
import platform.objc.objc_copyClassNamesForImage
import platform.objc.objc_copyImageNames
import platform.objc.object_getClass
import platform.objc.sel_getName
import platform.objc.sel_registerName
import platform.posix.Dl_info
import platform.posix.RTLD_LOCAL
import platform.posix.RTLD_NOW
import platform.posix.dladdr
import platform.posix.dlerror
import platform.posix.dlopen
import platform.posix.free
import platform.posix.getenv

/** Unified log tag; device-log tooling greps for this string. */
private const val TAG = "HOTSWAN"

/**
 * Returns a reload container `UIViewController` that hosts the app's statically linked baseline UI,
 * polls the app's `Documents` directory for a newly delivered dynamic `*.framework`, `dlopen`s it,
 * resolves the reloaded root VC through the image's `<Prefix><entryFacade>` ObjC facade class, and swaps
 * it in as its child (keeping the old VC if anything fails). A placeholder is hosted if the facade
 * cannot be found.
 *
 * @param entryFacade the Kotlin/Native file-facade class of the app's entry file (its top-level
 *   `fun MainViewController()`). The container matches the ObjC class whose name ends with this
 *   (e.g. `SharedMain_iosKt`, `Hotswanreload7Main_iosKt`); everything else is discovered at runtime.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
fun hotSwanReloadContainerViewController(entryFacade: String = "Main_iosKt"): UIViewController =
    newHotSwanReloadContainer().apply { this.entryFacade = entryFacade }

/**
 * The single place a reload container is created, so the single place the process container slot is
 * claimed. This covers a Swift-rooted container in an app the compiler also wraps: the Swift container is
 * created first and wins, and `hotSwanHostInReloadContainer` only peeks ([hotSwanContainerSlotTaken]),
 * so no second container polls, `dlopen`s or writes the same `.ack`.
 *
 * Not claimed in `viewDidLoad`: creation order is the order the app asked for containers, while
 * `viewDidLoad` order is UIKit's. Directly constructed instances (unit tests) keep `hosting = true`
 * without consuming the process latch.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun newHotSwanReloadContainer(): HotSwanReloadContainerViewController =
    HotSwanReloadContainerViewController().apply { hosting = hotSwanClaimContainerSlot() }

/**
 * Same container, for an app whose Compose entry is not a zero-argument `MainViewController()`, such as
 * `fun appViewController(appGraph: AppGraph): UIViewController`. The host passes the expression that
 * builds its root:
 * ```swift
 * HotSwanReloadContainerKt.hotSwanReloadContainerViewController(
 *   entryFacade: "AppViewControllerKt",
 *   baseline: { AppViewControllerKt.appViewController(appGraph: graph) }
 * )
 * ```
 * The closure runs in the baseline image, where no cross-image argument limits apply. A reload still
 * re-resolves the entry inside the `dlopen`ed image, where a Kotlin class-typed argument cannot be passed
 * across, so [baseline] governs the baseline only; if the reload image has no zero-argument entry, the
 * container keeps the current VC and says so.
 *
 * An overload rather than a defaulted parameter because Kotlin/Native exports one ObjC selector per
 * Kotlin signature and synthesises no default-argument overloads.
 *
 * @param baseline builds the app's root view controller. When null this behaves exactly like the
 *   single-argument overload.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
fun hotSwanReloadContainerViewController(
    entryFacade: String,
    baseline: (() -> UIViewController)?,
): UIViewController = newHotSwanReloadContainer().apply {
    this.entryFacade = entryFacade
    this.baselineFactory = baseline
}

/**
 * Same container, told the exact name of the entry function to invoke inside a reloaded image.
 *
 * Kotlin/Native derives the entry's ObjC selector from the function name, so without it the container
 * can only try likely candidates ([hotSwanEntrySelectorCandidates]), which an entry such as
 * `ComposeEntryPoint` does not match. The compiler's `ComposeEntryRootWrapper` injects this call from
 * inside the entry function and passes its name. An overload for the same reason as the `baseline:` one.
 *
 * @param entryFunction the Kotlin entry function's name (e.g. `"ComposeEntryPoint"`). Empty behaves
 *   exactly like the two-argument overload; the heuristic candidates remain a fallback either way.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
fun hotSwanReloadContainerViewController(
    entryFacade: String,
    entryFunction: String,
    baseline: (() -> UIViewController)?,
): UIViewController = newHotSwanReloadContainer().apply {
    this.entryFacade = entryFacade
    this.entryFunction = entryFunction
    this.baselineFactory = baseline
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal class HotSwanReloadContainerViewController :
    UIViewController(nibName = null, bundle = null) {

    var entryFacade: String = "Main_iosKt"

    /** The app's entry function name, if known; empty falls back to the heuristic selector candidates. */
    var entryFunction: String = ""

    /** Host-supplied baseline builder; see the two-argument [hotSwanReloadContainerViewController]. */
    var baselineFactory: (() -> UIViewController)? = null

    /**
     * Whether this container won the process container slot and therefore adjudicates deliveries; `true`
     * by default for directly constructed instances (unit tests).
     *
     * A `false` container still renders its baseline but skips all process-global work: no poll timer,
     * no `dlopen`, no presence marker, no verdict write and no verdict clear (a clear would erase the
     * winner's published verdict).
     */
    internal var hosting: Boolean = true

    private var current: UIViewController? = null
    private var timer: NSTimer? = null

    /**
     * Every adjudicated delivery: `<name>.framework` to its bundle mtime at verdict time. The mtime stops
     * re-judging the same bundle every tick; the key's presence marks a name as used, because a new
     * payload under a used name cannot be loaded (see [HotSwanDeliveryVerdict.NAME_COLLISION]).
     */
    private val loaded = mutableMapOf<String, Double>()

    /** Test seam: poll a scratch directory instead of the app's real `Documents/`. */
    internal var deliveryDirectoryOverride: String? = null

    // [hotSwanDocumentsDirectory] returns null rather than a temp dir on purpose.
    private val documentsPath: String?
        get() = deliveryDirectoryOverride ?: hotSwanDocumentsDirectory()

    /**
     * Whether a delivered `.framework` has been swapped in; latched on the first successful warm restart.
     *
     * The delta pass refuses once it is set ([HotSwanDeltaVerdict.SUPERSEDED]): a warm-restart framework is
     * a second, self-contained Kotlin world with its own `HotSwanBlocks` registry, local-only `kfun:`
     * symbols and its own runtime and GC, so a delta (which binds into the shared dynamic-cache world) can
     * neither link against it nor install into the registry that renders. Lifting this would require
     * linking the reload framework against the app's dynamic caches, a host-side redesign.
     */
    private var warmRestarted: Boolean = false

    /** The delta leg of the poll; see [HotSwanDeltaPoll] for why it is separate but shares the timer. */
    internal val deltaPoll: HotSwanDeltaPoll = HotSwanDeltaPoll(
        directory = { documentsPath },
        isSuperseded = { warmRestarted },
    )

    override fun viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = UIColor.blackColor

        // 0. Cold-launch reset (process-latched, shared with [HotSwanReloadableRoot]). Running it before the
        //    baseline composes and before any dlopen guarantees a fresh launch starts from the statically
        //    linked baseline; a reload only swaps the child VC and never re-runs viewDidLoad.
        hotSwanColdLaunchResetOnce()

        // 0b. Presence marker, written after the reset (which deletes a stale one) so the host knows a
        //     delivered framework will be dlopen'd; see [hotSwanContainerMarkerPath]. Only the slot winner
        //     writes it and clears the verdict beside it. See [hosting].
        if (hosting) {
            writeContainerMarker()
        } else {
            NSLog(
                "$TAG container: another reload container already hosts this process — this one RENDERS " +
                    "its content but does not poll, dlopen or write verdicts (entryFacade=$entryFacade)",
            )
        }

        // 1. Host the baseline. A host-supplied [baselineFactory] wins; otherwise resolve the entry facade.
        val hostBaseline = baselineFactory?.let { factory ->
            try {
                factory()
            } catch (t: Throwable) {
                NSLog("$TAG host baseline factory threw, falling back to facade lookup: ${t.message}")
                null
            }
        }
        if (hostBaseline != null) {
            embed(hostBaseline)
            NSLog("$TAG container hosted REAL baseline via host-supplied factory; " +
                "$pollNote")
        } else {
            // A missing facade class and a found class with no callable entry need different remedies, so
            // they are reported separately (see [placeholderReason]). The lookup is logged hit or miss.
            val lookup = hotSwanLookupFacadeClass(entryFacade)
            val baselineClass = lookup.className
            NSLog("$TAG entry-facade lookup *$entryFacade -> ${baselineClass ?: "<none>"} ${lookup.describe()}")
            val resolution = baselineClass?.let { resolveViewController(it) }
                ?: HotSwanEntryResolution.NotFound
            when (resolution) {
                is HotSwanEntryResolution.Resolved -> {
                    embed(resolution.vc)
                    NSLog("$TAG container hosted REAL baseline via $baselineClass; " +
                        "$pollNote")
                }
                is HotSwanEntryResolution.EntryThrew -> {
                    // Only reachable at baseline through the `@Throws` NSError bridge; report the entry's
                    // own error, not a lookup diagnostic.
                    embed(makePlaceholderViewController())
                    hotSwanLogLiteral("$TAG container hosted placeholder: the baseline entry threw " +
                        "(${resolution.reason}); $pollNote")
                }
                is HotSwanEntryResolution.NotFound -> {
                    embed(makePlaceholderViewController())
                    NSLog("$TAG container hosted placeholder: ${placeholderReason(baselineClass)}; " +
                        "$pollNote")
                }
            }
        }

        if (!hosting) return
        startPolling()
    }

    // ---- 1b. poll timer lifetime ------------------------------------------------------------------
    /**
     * Schedules the poll on the main run loop in common modes, so it keeps firing while the hosted UI
     * tracks touches. Idempotent.
     *
     * The timer holds the container weakly: the run loop retains the timer and the timer its block, so a
     * strong capture would keep a removed container (and its Compose world) alive and adjudicating. The
     * first tick after the container is gone invalidates the timer ([hotSwanFirePollTick]), which covers
     * disposal paths a view controller cannot observe, such as its window's root being replaced.
     */
    @OptIn(kotlin.experimental.ExperimentalNativeApi::class)
    internal fun startPolling() {
        // A container that lost the process slot must never schedule a wake-up, on any route.
        if (!hosting) return
        if (timer != null) return
        val weakSelf = WeakReference(this)
        val t = NSTimer.timerWithTimeInterval(hotSwanContainerPollSeconds(), repeats = true) { firing ->
            hotSwanFirePollTick(firing, weakSelf.get())
        }
        NSRunLoop.mainRunLoop.addTimer(t, forMode = NSRunLoopCommonModes)
        timer = t
    }

    /**
     * Stops this container's poll timer. Idempotent and intentionally instance-scoped: the process slot
     * ([hotSwanClaimContainerSlot]) is never released (that would allow a second adjudicator), and no
     * marker, verdict or `loaded` state is touched.
     */
    internal fun stopPolling() {
        timer?.invalidate()
        timer = null
    }

    /** Test seam: the live poll timer, so a test can assert it was invalidated. */
    internal val pollTimerForTest: NSTimer?
        get() = timer

    /**
     * Stops polling when the container actually leaves the hierarchy. `viewDidDisappear` also fires when it
     * is merely covered, and polling must continue then, hence the two "going away" flags.
     * `didMoveToParentViewController:` would be more direct, but Kotlin/Native declares it as an extension
     * (an ObjC category method), which cannot be overridden.
     */
    override fun viewDidDisappear(animated: Boolean) {
        super.viewDidDisappear(animated)
        if (movingFromParentViewController || beingDismissed) {
            stopPolling()
        }
    }

    /** The tail of the `container hosted …` log lines: what this container will do next. */
    private val pollNote: String
        get() = if (hosting) {
            "polling ${documentsPath ?: "<no-docs>"}"
        } else {
            "NOT polling — another reload container already hosts this process"
        }

    // ---- 2. poll Documents for the newest unjudged framework, then for a delta --------------------
    /**
     * One timer tick: the `.framework` leg, then the `.hotswandelta` leg. Sequenced rather than merged
     * (see [HotSwanDeltaPoll]); the delta leg runs second so it sees a warm restart that just happened.
     */
    internal fun poll() {
        if (!hosting) return
        pollFramework()
        deltaPoll.tick()
    }

    private fun pollFramework() {
        val docs = documentsPath ?: return
        val fm = NSFileManager.defaultManager
        val names = fm.contentsOfDirectoryAtPath(docs, null)
            ?.filterIsInstance<String>() ?: return
        // Skip in-flight `.stg_*` staging dirs. The mtime is part of each delivery's identity.
        val deliveries = names
            .filter { it.endsWith(".framework") && !it.startsWith(".stg_") }
            .map { it to hotSwanFileModifiedAt("$docs/$it") }
        // Unjudged means an unseen name, or a name whose bundle was replaced since it was judged (the host
        // renames a whole bundle into place, so a re-delivery always moves the mtime).
        val fresh = deliveries.filter { (name, modifiedAt) -> loaded[name] != modifiedAt }
        if (fresh.isEmpty()) return
        val (newest, newestModifiedAt) = fresh.maxByOrNull { (_, modifiedAt) -> modifiedAt } ?: return

        val base = newest.removeSuffix(".framework")
        val binary = "$docs/$newest/$base"
        // Partial-delivery guard: only act once the Mach-O binary itself is present. If the dir
        // exists but the binary hasn't landed yet, leave it un-`loaded` so the next tick retries.
        if (!fm.fileExistsAtPath(binary)) return
        // Name collision: a new payload under an already-used name. iOS `dlclose` is a no-op and
        // Kotlin/Native bakes the ObjC class prefix from the base name, so the new image's classes would
        // lose to the old ones and render stale code. Refuse in both the device log and the verdict file.
        // Recorded first so each payload is refused once.
        val previous = loaded[newest]
        loaded[newest] = newestModifiedAt
        if (previous != null) {
            hotSwanLogLiteral("$TAG DISCARDED ${hotSwanDescribeNameCollision(newest)}")
            hotSwanWriteDeliveryVerdict(HotSwanDeliveryVerdict.NAME_COLLISION)
            // Unloadable residue; reclaimed after the verdict because the host reads the ack, not the bundle.
            reclaim(docs, newest)
            return
        }

        // Provenance gate: nothing removes an old delivery, so after a rebuild it could still be the newest
        // unjudged one and render code that no longer exists. Checked before `dlopen`, which cannot be
        // undone, and after the `loaded` record so each payload is judged once.
        val stampPath = hotSwanDeliveryBaseStampPath(docs, newest)
        val baseImage = hotSwanBaseImage()
        val provenance = hotSwanJudgeDelivery(
            deliveredAtEpochSeconds = hotSwanFileModifiedAt(binary),
            base = baseImage,
            recordedBaseStamp = hotSwanReadDeliveryBaseStamp(stampPath),
        )
        if (provenance != HotSwanDeliveryProvenance.Adopt) {
            hotSwanLogLiteral("$TAG DISCARDED ${hotSwanDescribeProvenanceRefusal(newest, provenance)}")
            // Terminal: without a verdict the host would read the delivery as unproven and could report
            // success for an edit that was never applied.
            hotSwanWriteDeliveryVerdict(HotSwanDeliveryVerdict.STALE_DELIVERY)
            reclaim(docs, newest)
            return
        }
        // Record which base build adopted this delivery, so a later launch of a different build can tell it
        // is foreign even when the ordering check cannot. Best-effort, and written before the reclaim below
        // so a failed delete still leaves the sidecar.
        baseImage?.let { hotSwanRecordDeliveryBaseStamp(stampPath, it.stamp) }
        loadDelivery(base, binary)
        // The `dlopen` either mapped the image or failed, and a terminal verdict is on disk either way, so
        // the file has no further consumer. Keeps `Documents/` bounded; see [hotSwanReclaimDelivery].
        reclaim(docs, newest)
    }

    /** Reclamation seam: production deletes; a test can observe or suppress it. */
    internal var reclaim: (docs: String, frameworkName: String) -> Unit = { docs, name ->
        hotSwanReclaimDelivery(docs, name)
    }

    /** The `dlopen` and swap step, as a seam so tests can drive the gate's adopt arm; production calls [swap]. */
    internal var loadDelivery: (base: String, binary: String) -> Unit = { b, bin -> swap(b, bin) }

    // ---- 3./4. dlopen + resolve reloaded root VC ---------------------------------
    private fun swap(base: String, binary: String) {
        val handle = dlopen(binary, RTLD_NOW or RTLD_LOCAL)
        if (handle == null) {
            NSLog("$TAG dlopen FAILED $base: ${dlerror()?.toKString() ?: "unknown"}")
            // Terminal (`loaded` holds the name, so no retry). A framework that never became an image exposes
            // no entry; the `dlopen FAILED` line distinguishes this from a missing entry.
            hotSwanWriteDeliveryVerdict(HotSwanDeliveryVerdict.ENTRY_MISSING)
            return
        }
        // Prefer the facade class the image actually registered (robust to Kotlin/Native's base-name
        // abbreviation); fall back to the capitalised base name plus entryFacade.
        val className = firstClassNameEndingWith(entryFacade, binary)
            ?: (base.replaceFirstChar { it.uppercase() } + entryFacade)
        applyEntryResolution(base, className, resolveViewController(className))
    }

    /** Acts on one reload-entry resolution; split from [swap] so tests can drive it without a `dlopen`. */
    internal fun applyEntryResolution(
        base: String,
        className: String,
        resolution: HotSwanEntryResolution,
    ) {
        // Silent unless HOTSWAN_DIAG is set. Logged from the base image; with the new image's
        // `container event=entry` line it dates the moment the process went from one live image to two.
        HotSwanReloadDiag.log(
            "container",
            "event=swap base=$base class=$className outcome=" +
                when (resolution) {
                    is HotSwanEntryResolution.Resolved -> "resolved"
                    is HotSwanEntryResolution.EntryThrew -> "entry-threw"
                    is HotSwanEntryResolution.NotFound -> "not-found"
                },
        )
        when (resolution) {
            is HotSwanEntryResolution.NotFound -> {
                // Report what the facade actually declares, not one assumed selector.
                NSLog(
                    "$TAG $base: could not resolve a reload entry on $className — " +
                        hotSwanNoEntryPointReason(
                            className,
                            hotSwanClassMethodNames(className),
                            entryFunction,
                        ),
                )
                // Terminal: without it the host could treat an edit that never reached the screen as applied.
                hotSwanWriteDeliveryVerdict(HotSwanDeliveryVerdict.ENTRY_MISSING)
            }

            is HotSwanEntryResolution.EntryThrew -> {
                // The throw was already contained, so abandon: never embed this framework, keep the
                // previous generation, and let the next delivery load normally.
                hotSwanLogLiteral(
                    "$TAG $base ABANDONED — the reload entry threw (${resolution.reason}); keeping the " +
                        "previous UI generation. The poll stays alive; fix the change and save again.",
                )
                // Recorded per process, not into this image's health ledger: after a warm restart the
                // swapped-in image answers health polls (`0x1D`) and folds this channel in
                // (`IosReloadHealthRecorder.installCrossImageContainmentReader`), so a local record would
                // never be read.
                hotSwanRecordCrossImageContainment(
                    key = "WarmRestartEntryThrew",
                    atUnixMs = hotSwanNowUnixMs(),
                )
                // Terminal: the container is hosting, yet this framework will never be consumed.
                hotSwanWriteDeliveryVerdict(HotSwanDeliveryVerdict.ENTRY_THREW)
            }

            is HotSwanEntryResolution.Resolved -> {
                // Marker the swapped-in image's [HotSwanReloadableRoot] reads on first composition to open
                // the crash-backstop window (fresh effects run against reloaded code, and an uncaught throw
                // aborts on Kotlin/Native). Written before [embed] so it exists before the new image
                // composes. See [hotSwanWarmRestartMarkerPath].
                writeWarmRestartMarker()
                // Warm-restart reset: must run after the outgoing root stops composing and before the
                // incoming image composes. The new image composes during [embed] (its `vc.view` is the first
                // read of a lazily loaded view), and this frame runs between frames on the main thread, so
                // this is the only point that satisfies both. Runs on every warm restart (the device cannot
                // read the host's `hotswan.iosSharedWorldReload` property); [HotSwanWarmRestartReset.enabled]
                // turns it off. If the embed below fails, the kept generation re-renders its compiled
                // baselines; resetting after the embed would let the new image read stale maps.
                HotSwanWarmRestartReset.runAtSwap(Interpreter::resetForWarmRestart)
                // 5. The VC is fully resolved before the view tree is touched, so an embed failure keeps the
                //    old one. This catch guards our own UIKit containment calls; entry throws are handled in
                //    [resolveViewController].
                try {
                    embedResolved(resolution.vc)
                    // The process now renders a second Kotlin world; the delta leg must refuse. See [warmRestarted].
                    warmRestarted = true
                    NSLog("$TAG RELOAD $base complete")
                    // The only success path, written after the swap so `consumed` means it is on screen.
                    hotSwanWriteDeliveryVerdict(HotSwanDeliveryVerdict.CONSUMED)
                } catch (t: Throwable) {
                    NSLog("$TAG $base: embed failed, keeping previous VC: ${t.message}")
                    hotSwanWriteDeliveryVerdict(HotSwanDeliveryVerdict.EMBED_FAILED)
                }
            }
        }
    }

    /** Best-effort write of the warm-restart marker consumed by the swapped-in image's reload root. */
    private fun writeWarmRestartMarker() {
        val path = hotSwanWarmRestartMarkerPath() ?: return
        NSFileManager.defaultManager.createFileAtPath(path, null, null)
    }

    /**
     * Best-effort write of the presence marker that tells the host a delivery will be consumed. See
     * [hotSwanContainerMarkerPath].
     */
    private fun writeContainerMarker() {
        // Any existing verdict (framework or delta) is a previous session's and would read as a false
        // success. Cleared here, not in the cold-launch reset; see [hotSwanClearDeliveryVerdict].
        hotSwanClearDeliveryVerdict()
        hotSwanClearDeltaVerdict()
        val path = hotSwanContainerMarkerPath() ?: return
        val ok = NSFileManager.defaultManager.createFileAtPath(path, null, null)
        NSLog("$TAG container presence marker $path written=$ok")
    }

    /**
     * Resolves a root VC through the facade class and a zero-argument class factory chosen from
     * [hotSwanEntrySelectorCandidates]. Every result is `-isKindOfClass:`-checked, since a discovered
     * selector may return something other than a view controller.
     *
     * Two entry-throw containment channels turn a throw into [HotSwanEntryResolution.EntryThrew]:
     *  1. [hotSwanContainEntryThrow], compiled into the reload framework around the entry's
     *     `ComposeUIViewController` construction, catches below the export bridge, sets a process flag
     *     and returns a throwaway VC; the flag is consumed right after each invoke.
     *  2. A `@Throws` entry, exported only as `+<sel>AndReturnError:`, returns an `NSError` instead of
     *     aborting ([invokeIdClassMethodWithError]). The plain selector is always probed first.
     */
    internal fun resolveViewController(className: String): HotSwanEntryResolution = try {
        // The entry-threw flag must describe exactly one invocation; a leftover one is cleared and logged.
        hotSwanConsumeEntryThrowFlag()?.let {
            hotSwanLogLiteral("$TAG cleared a STALE entry-threw flag before invoking $className: $it")
        }
        val candidates =
            hotSwanEntrySelectorCandidates(entryFacade, hotSwanClassMethodNames(className), entryFunction)
        // Not a `var` accumulator with non-local `break`s out of inline lambdas: that shape miscompiled on
        // Kotlin/Native 2.x (a bad smart cast threw ClassCastException at runtime).
        candidates.firstNotNullOfOrNull { selName -> resolveOneCandidate(className, selName) }
            ?: HotSwanEntryResolution.NotFound
    } catch (t: Throwable) {
        // Covers throws in our own frames above. A Kotlin exception escaping a non-`@Throws` export in the
        // reload image hits `Kotlin_ObjCExport_trapOnUndeclaredException` and aborts inside that image
        // without unwinding here. The containment channels above cover throws inside the wrapped entry
        // expression and `@Throws` entries; a throw in app-owned entry code outside the wrapped expression
        // (for example DI setup before `ComposeUIViewController`) still aborts.
        NSLog("$TAG factory on $className threw: ${t.message}")
        HotSwanEntryResolution.NotFound
    }

    /**
     * Tries one candidate selector. `null` means keep probing; a non-null result ends the walk (a success,
     * or a throw, after which probing further would re-invoke a broken entry).
     */
    private fun resolveOneCandidate(className: String, selName: String): HotSwanEntryResolution? {
        // 1) The plain zero-argument selector.
        val raw = invokeIdClassMethod(className, selName)
        // A set flag means the result is [hotSwanContainEntryThrow]'s throwaway placeholder.
        val contained = hotSwanConsumeEntryThrowFlag()
        if (contained != null) {
            return HotSwanEntryResolution.EntryThrew("+$selName threw in the reload image: $contained")
        }
        if (raw != null) {
            val vc = adoptResolvedPointer(raw, className, selName) ?: return null
            return HotSwanEntryResolution.Resolved(vc)
        }
        // 2) The `@Throws` shape, exported only as `+<sel>AndReturnError:`, so it cannot shadow a plain one.
        return when (val bridged = invokeIdClassMethodWithError(className, selName + "AndReturnError:")) {
            is HotSwanErrorBridgedCall.NotDeclared -> null
            is HotSwanErrorBridgedCall.ThrewNSError -> {
                // Never leave the flag armed past its invocation, or it poisons the next resolution.
                hotSwanConsumeEntryThrowFlag()
                HotSwanEntryResolution.EntryThrew(
                    "+${selName}AndReturnError: bridged a Kotlin throw as NSError" +
                        (bridged.description?.let { ": $it" } ?: ""),
                )
            }
            is HotSwanErrorBridgedCall.Returned -> {
                // [hotSwanContainEntryThrow] catches below the `@Throws` bridge, so the bridge sees a
                // normal return; check the flag before adopting the placeholder as the app.
                val containedInBridge = hotSwanConsumeEntryThrowFlag()
                if (containedInBridge != null) {
                    HotSwanEntryResolution.EntryThrew(
                        "+${selName}AndReturnError: threw in the reload image: $containedInBridge",
                    )
                } else {
                    val bridgedRaw = bridged.raw ?: return null
                    val vc = adoptResolvedPointer(bridgedRaw, className, "${selName}AndReturnError:")
                        ?: return null
                    HotSwanEntryResolution.Resolved(vc)
                }
            }
        }
    }

    /** Interpret + `-isKindOfClass:`-check one returned `id`; null (with one log line) for a non-VC. */
    private fun adoptResolvedPointer(
        raw: COpaquePointer,
        className: String,
        selName: String,
    ): UIViewController? {
        val obj = interpretObjCPointerOrNull<NSObject>(raw.rawValue) ?: return null
        if (!obj.isKindOfClass(UIViewController)) {
            NSLog("$TAG $className.+$selName returned a non-UIViewController; ignoring it")
            return null
        }
        return interpretObjCPointerOrNull<UIViewController>(raw.rawValue)
    }

    /** Which of the two placeholder causes happened, phrased so the reader can act. */
    private fun placeholderReason(baselineClass: String?): String =
        if (baselineClass == null) {
            hotSwanNoFacadeClassReason(entryFacade, hotSwanOwnImagePath())
        } else {
            hotSwanNoEntryPointReason(
                baselineClass,
                hotSwanClassMethodNames(baselineClass),
                entryFunction,
            )
        }

    // ---- 5. child-VC swap --------------------------------------------------------

    private fun embed(vc: UIViewController) {
        current?.let { c ->
            c.willMoveToParentViewController(null)
            c.view.removeFromSuperview()
            c.removeFromParentViewController()
        }
        addChildViewController(vc)
        val child: UIView = vc.view
        child.setFrame(view.bounds)
        child.autoresizingMask =
            UIViewAutoresizingFlexibleWidth or UIViewAutoresizingFlexibleHeight
        view.addSubview(child)
        vc.didMoveToParentViewController(this)
        current = vc
        // The forwarded appearance answers below just changed target; make UIKit re-query them.
        setNeedsStatusBarAppearanceUpdate()
    }

    // ---- 6. appearance forwarding ------------------------------------------------
    //
    // UIKit asks the root for status-bar appearance and a container answers for itself unless it names a
    // child, so inserting this container would hide the Compose content's preference. Naming the child
    // (`childViewControllerForStatusBarStyle` and friends) is impossible because Kotlin/Native exposes those
    // ObjC category methods as non-overridable extensions, so the child's values are forwarded for the
    // member properties instead. `prefersHomeIndicatorAutoHidden` and
    // `preferredScreenEdgesDeferringSystemGestures` cannot be forwarded for the same reason.
    /** Test seam: make [vc] the appearance-forwarding target without running `viewDidLoad`. */
    internal fun setAppearanceChildForTest(vc: UIViewController?) {
        current = vc
    }

    /**
     * The embed step of a resolved swap, as a seam; production always calls [embed]. UIKit containment
     * failures raise ObjC exceptions that would take a test process down, so this is how
     * [HotSwanDeliveryVerdict.EMBED_FAILED] is tested.
     */
    internal var embedResolved: (UIViewController) -> Unit = { embed(it) }

    /**
     * Forwards invalidation as well as values: UIKit tracks this container rather than the child, so the
     * child's own `setNeedsStatusBarAppearanceUpdate()` never arrives. Every case that can change the
     * child's answer (rotation, size class, reload swap) lays this container out, and the change guard
     * avoids per-frame churn and update/layout loops.
     */
    override fun viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        // Root-vs-embedded is unknowable at wrap time (no superview, parent or window yet), so it is read
        // on the first layout pass, after attachment and before the first pixels.
        applyPlacementIfDecided(
            hotSwanDecideContainerPlacement(
                isWindowRoot = view.window?.rootViewController == this,
                hasParentViewController = parentViewController != null,
                hasNonWindowSuperview = view.superview.let { it != null && it !is UIWindow },
            ),
        )
        val hidden = prefersStatusBarHidden()
        val style = preferredStatusBarStyle()
        if (hidden != lastStatusBarHidden || style != lastStatusBarStyle) {
            lastStatusBarHidden = hidden
            lastStatusBarStyle = style
            setNeedsStatusBarAppearanceUpdate()
        }
    }

    /** The decided placement, latched so a later reparent cannot toggle the backdrop under the hosted UI. */
    internal var placement: HotSwanContainerPlacement = HotSwanContainerPlacement.UNDECIDED
        private set

    /**
     * Clears the opaque backdrop when the container is embedded (nav stack, tab child, plain subview), so
     * it does not paint over the host's background; the window-root shape keeps it. The compiler injects
     * the container in the Compose VC's own slot, so hierarchy and geometry are untouched.
     *
     * The child stays at the container's origin rather than being offset, because Compose Multiplatform
     * assumes its view sits at the window origin for back-gesture mapping. Nav/tab items a hosted VC sets
     * on itself are not consulted (`navigationItem`/`tabBarItem` are non-overridable extensions in
     * Kotlin/Native); items set on the returned container work.
     */
    internal fun applyPlacementIfDecided(decided: HotSwanContainerPlacement) {
        if (placement != HotSwanContainerPlacement.UNDECIDED) return
        if (decided == HotSwanContainerPlacement.UNDECIDED) return
        placement = decided
        if (decided == HotSwanContainerPlacement.EMBEDDED_IN_PLACE) {
            view.backgroundColor = UIColor.clearColor
            view.opaque = false
            NSLog(
                "$TAG container placement EMBEDDED_IN_PLACE — hosting in the host-assigned slot, " +
                    "backdrop cleared (no full-screen takeover); window-root behaviour unchanged",
            )
        }
    }

    private var lastStatusBarHidden: Boolean? = null
    private var lastStatusBarStyle: UIStatusBarStyle? = null

    override fun preferredStatusBarStyle(): UIStatusBarStyle =
        current?.preferredStatusBarStyle() ?: super.preferredStatusBarStyle()

    override fun prefersStatusBarHidden(): Boolean =
        current?.prefersStatusBarHidden() ?: super.prefersStatusBarHidden()

    override fun preferredStatusBarUpdateAnimation(): UIStatusBarAnimation =
        current?.preferredStatusBarUpdateAnimation() ?: super.preferredStatusBarUpdateAnimation()

    private fun makePlaceholderViewController(): UIViewController {
        val vc = UIViewController(nibName = null, bundle = null)
        vc.view.backgroundColor = UIColor.darkGrayColor
        return vc
    }
}

/**
 * One firing of a container's poll timer, at the ObjC-block boundary.
 *
 * Nothing may throw out of here: a Kotlin exception escaping into an ObjC block makes Kotlin/Native
 * `abort()`, and a failed tick (for example a delivery rewritten mid-read) must cost one tick, never the
 * app. A `null` [container] (released; the timer holds it weakly) invalidates the timer, which the run
 * loop would otherwise keep alive forever. The process container slot is never touched.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal fun hotSwanFirePollTick(timer: NSTimer?, container: HotSwanReloadContainerViewController?) {
    if (container == null) {
        timer?.invalidate()
        return
    }
    try {
        container.poll()
    } catch (t: Throwable) {
        notePollFailure("${t::class.simpleName ?: "Throwable"}: ${t.message ?: "<no message>"}")
    }
}

/** Distinct poll-tick failures seen in this Kotlin world, with their counts. See [notePollFailure]. */
private val pollFailureCounts = LinkedHashMap<String, Int>()

/** Logs a contained poll-tick failure once per distinct reason and counts every occurrence. */
private fun notePollFailure(reason: String) {
    val n = (pollFailureCounts[reason] ?: 0) + 1
    pollFailureCounts[reason] = n
    if (n == 1) {
        hotSwanLogLiteral(
            "$TAG container: a delivery poll tick failed and was CONTAINED — this tick did nothing, the " +
                "poll stays alive and the app is unaffected (reported once): $reason",
        )
    }
}

/** Test seam: forget the tally so a test can assert report-once behaviour from a known state. */
internal fun hotSwanResetPollFailureStatsForTest() = pollFailureCounts.clear()

/** Test seam: how many times a poll-tick failure with this exact [reason] has been contained. */
internal fun hotSwanPollFailureCountForTest(reason: String): Int = pollFailureCounts[reason] ?: 0

/**
 * Returns the first ObjC class registered by the Mach-O image at [imagePath] whose runtime name ends with
 * [suffix], or null. Uses only class names, never raw `Class` objects, so it is safe on any image.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal fun firstClassNameEndingWith(suffix: String, imagePath: String): String? = memScoped {
    firstClassNameEndingWithIn(imagePath, suffix, alloc())
}

/**
 * Finds the first loaded ObjC class whose runtime name ends with [suffix], or null, searching this image
 * ([hotSwanOwnImagePath]) first, then images inside the app bundle, then all others.
 *
 * The per-image `objc_copyClassNamesForImage` call (runtime lock plus an allocation per image) dominates
 * the cost, so checking the own image first makes the common case one call. Bridging names with
 * `toKString()` is faster than comparing raw C strings in unoptimised Kotlin/Native. Class names are used
 * rather than `objc_copyClassList`, whose `.value` crashes on Kotlin/Native's own runtime classes.
 */
internal fun firstLoadedClassNameEndingWith(suffix: String): String? =
    hotSwanLookupFacadeClass(suffix).className

/** What [hotSwanLookupFacadeClass] did (tier, images and class names traversed, time), for the launch log. */
internal class HotSwanFacadeLookup(
    val className: String?,
    val ownImagePath: String?,
    val ownImageHit: Boolean,
    val imagesSearched: Int,
    val classNamesSearched: Int,
    val elapsedMs: Double,
) {
    /** One compact line; log tooling greps it. */
    fun describe(): String = "tier=${if (ownImageHit) "own-image" else "sweep"} " +
        "images=$imagesSearched classNames=$classNamesSearched " +
        "ms=${(elapsedMs * 10).toLong() / 10.0} own=${ownImagePath ?: "<none>"}"
}

/** [firstLoadedClassNameEndingWith] plus the counters that make its cost and its outcome inspectable. */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal fun hotSwanLookupFacadeClass(suffix: String): HotSwanFacadeLookup {
    val startedAt = NSDate().timeIntervalSince1970
    var images = 0
    var classNames = 0
    val own = hotSwanOwnImagePath()

    fun finish(className: String?, ownImageHit: Boolean) = HotSwanFacadeLookup(
        className = className,
        ownImagePath = own,
        ownImageHit = ownImageHit,
        imagesSearched = images,
        classNamesSearched = classNames,
        elapsedMs = (NSDate().timeIntervalSince1970 - startedAt) * 1000.0,
    )

    return memScoped {
        val countVar = alloc<UIntVar>()

        // 1. this image.
        if (own != null) {
            images++
            val hit = firstClassNameEndingWithIn(own, suffix, countVar)
            classNames += countVar.value.toInt()
            if (hit != null) return finish(hit, ownImageHit = true)
        }

        // 2./3. App-bundle images first, then everything else, each image visited once. `bundlePath` has
        //       no trailing slash, so the prefix test also accepts the executable and `<App>.debug.dylib`.
        val bundlePath = NSBundle.mainBundle.bundlePath
        val imageCountVar = alloc<UIntVar>()
        val allImages = objc_copyImageNames(imageCountVar.ptr) ?: return finish(null, false)
        try {
            val imageCount = imageCountVar.value.toInt()
            for (insideBundle in booleanArrayOf(true, false)) {
                for (i in 0 until imageCount) {
                    val path = allImages[i]?.toKString() ?: continue
                    if (path == own) continue
                    if (path.startsWith(bundlePath) != insideBundle) continue
                    images++
                    val hit = firstClassNameEndingWithIn(path, suffix, countVar)
                    classNames += countVar.value.toInt()
                    if (hit != null) return finish(hit, ownImageHit = false)
                }
            }
            finish(null, ownImageHit = false)
        } finally {
            free(allImages)
        }
    }
}

/**
 * One image, one `objc_copyClassNamesForImage`. The caller supplies [countVar] so a search over many
 * images does not grow its `memScoped` arena per image.
 */
@OptIn(ExperimentalForeignApi::class)
private fun firstClassNameEndingWithIn(
    imagePath: String,
    suffix: String,
    countVar: UIntVar,
): String? {
    // Cleared first: an image with no ObjC content leaves the previous image's count, which the caller reads.
    countVar.value = 0u
    val names = objc_copyClassNamesForImage(imagePath, countVar.ptr) ?: return null
    try {
        for (i in 0 until countVar.value.toInt()) {
            val name = names[i]?.toKString() ?: continue
            if (name.endsWith(suffix)) return name
        }
        return null
    } finally {
        free(names)
    }
}

/**
 * Every class-method selector [className] declares (e.g. `appViewControllerAppGraph:`), for entry
 * discovery and diagnostics; empty if the class or its metaclass cannot be reached.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal fun hotSwanClassMethodNames(className: String): List<String> = memScoped {
    val cls: ObjCClass = NSClassFromString(className) ?: return@memScoped emptyList()
    val meta = object_getClass(cls as ObjCObject) ?: return@memScoped emptyList()
    val countVar = alloc<UIntVar>()
    val methods = class_copyMethodList(meta, countVar.ptr) ?: return@memScoped emptyList()
    try {
        val out = ArrayList<String>(countVar.value.toInt())
        for (i in 0 until countVar.value.toInt()) {
            val method = methods[i] ?: continue
            val sel = method_getName(method) ?: continue
            sel_getName(sel)?.toKString()?.let(out::add)
        }
        out
    } finally {
        free(methods)
    }
}

/**
 * Invokes a zero-argument ObjC class method by name and returns the resulting `id` as a raw pointer (or
 * null). The `+selName` IMP (`id (*)(id self, SEL _cmd)`) is fetched and called directly as a C function,
 * since the variadic `objc_msgSend` cannot be called from Kotlin/Native.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal fun invokeIdClassMethod(className: String, selName: String): COpaquePointer? {
    val cls: ObjCClass = NSClassFromString(className) ?: return null
    val selfPtr: COpaquePointer? = interpretCPointer((cls as ObjCObject).objcPtr())
    val sel = sel_registerName(selName)
    val method = class_getClassMethod(cls, sel) ?: return null
    val imp = method_getImplementation(method) ?: return null
    val factory: CPointer<CFunction<(COpaquePointer?, COpaquePointer?) -> COpaquePointer?>> =
        imp.reinterpret()
    return factory(selfPtr, sel)
}

/**
 * How one reload-entry resolution ended. The failures need opposite follow-ups: [NotFound] reports the
 * facade's real exports; [EntryThrew] abandons the delivery and calls nothing else.
 */
internal sealed class HotSwanEntryResolution {
    /** The entry resolved to a real `UIViewController`; embed it. */
    internal class Resolved(val vc: UIViewController) : HotSwanEntryResolution()

    /** The entry was invoked and threw, contained Kotlin-side or bridged as an `NSError`. */
    internal class EntryThrew(val reason: String) : HotSwanEntryResolution()

    /** No candidate selector yielded a view controller. */
    internal object NotFound : HotSwanEntryResolution()
}

/**
 * Result of one `+<sel>AndReturnError:` class-method invocation, the ObjC error-out-param calling
 * convention Kotlin/Native generates for a `@Throws` export (`id (*)(id self, SEL _cmd, NSError** err)`).
 */
@OptIn(ExperimentalForeignApi::class)
internal sealed class HotSwanErrorBridgedCall {
    /** The class does not declare the selector; nothing was invoked. */
    internal object NotDeclared : HotSwanErrorBridgedCall()

    /** Invoked; the entry returned normally (possibly nil) and wrote no error. */
    internal class Returned(val raw: COpaquePointer?) : HotSwanErrorBridgedCall()

    /** Invoked; the entry returned nil and wrote an `NSError`: a Kotlin throw, bridged rather than trapped. */
    internal class ThrewNSError(val description: String?) : HotSwanErrorBridgedCall()
}

/**
 * Invokes the `+<name>AndReturnError:` class method Kotlin/Native exports for a `@Throws` function (the
 * only variant such an export declares), like [invokeIdClassMethod] but with an `NSError*` out-slot. A
 * throw inside the entry is bridged rather than aborting and returns [HotSwanErrorBridgedCall.ThrewNSError].
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal fun invokeIdClassMethodWithError(className: String, selName: String): HotSwanErrorBridgedCall {
    val cls: ObjCClass = NSClassFromString(className) ?: return HotSwanErrorBridgedCall.NotDeclared
    val selfPtr: COpaquePointer? = interpretCPointer((cls as ObjCObject).objcPtr())
    val sel = sel_registerName(selName)
    val method = class_getClassMethod(cls, sel) ?: return HotSwanErrorBridgedCall.NotDeclared
    val imp = method_getImplementation(method) ?: return HotSwanErrorBridgedCall.NotDeclared
    val factory:
        CPointer<CFunction<(COpaquePointer?, COpaquePointer?, COpaquePointer?) -> COpaquePointer?>> =
        imp.reinterpret()
    return memScoped {
        val errorSlot = alloc<COpaquePointerVar>()
        errorSlot.value = null
        val result = factory(selfPtr, sel, errorSlot.ptr)
        val error = errorSlot.value
        if (result == null && error != null) {
            HotSwanErrorBridgedCall.ThrewNSError(describeBridgedNSError(error))
        } else {
            HotSwanErrorBridgedCall.Returned(result)
        }
    }
}

/**
 * Best-effort `localizedDescription` of a bridged `NSError`. Guarded because its userInfo strings can be
 * Kotlin string proxies owned by the reload image's runtime.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun describeBridgedNSError(error: COpaquePointer): String? = runCatching {
    interpretObjCPointerOrNull<NSError>(error.rawValue)?.localizedDescription
}.getOrNull()

// ---- entry-point naming ---------------------------------------------------------
//
// Pure functions with no ObjC state, so tests can pin the decisions exactly.

/** An ObjC selector's argument count is its colon count; `appViewControllerAppGraph:` takes one. */
internal fun hotSwanSelectorArity(selector: String): Int = selector.count { it == ':' }

/**
 * The selectors Kotlin/Native can export a top-level `fun [entryFunction]()` as: first character
 * lower-cased, and verbatim. Both are needed because the lower-casing rule does not always hold
 * (`fun MainViewController()` exports `+mainViewController`, but `fun ComposeEntryPoint()` has been seen
 * exported as `+ComposeEntryPoint`). Empty for an empty name.
 */
internal fun hotSwanEntrySelectorsForFunction(entryFunction: String): List<String> {
    if (entryFunction.isEmpty()) return emptyList()
    val decapitalized = entryFunction.replaceFirstChar { it.lowercaseChar() }
    return if (decapitalized == entryFunction) listOf(entryFunction) else listOf(decapitalized, entryFunction)
}

/**
 * The zero-argument class-method selectors to try on the entry facade, most likely first:
 *  1. the exact selectors for [entryFunction], which the compiler knows;
 *  2. `mainViewController` and `MainViewController`;
 *  3. the facade's stem (`AppViewControllerKt` to `appViewController`), Kotlin/Native's export rule;
 *  4. [declared] selectors with no arguments named `*ViewController` (narrow, so a stray factory is not
 *     invoked for its side effects);
 *  5. the base names of `@Throws` entries discovered the same way.
 *
 * The heuristics cover hosts that pass no entry function. Named candidates are never filtered against
 * [declared], so a working app does not depend on `class_copyMethodList`; a miss costs one hash probe.
 */
internal fun hotSwanEntrySelectorCandidates(
    entryFacade: String,
    declared: List<String> = emptyList(),
    entryFunction: String = "",
): List<String> {
    val candidates = LinkedHashSet<String>()
    candidates += hotSwanEntrySelectorsForFunction(entryFunction)

    candidates += "mainViewController"
    candidates += "MainViewController"

    val stem = entryFacade.removeSuffix("Kt")
    if (stem.isNotEmpty()) {
        candidates += stem.replaceFirstChar { it.lowercase() }
        candidates += stem
    }

    candidates += declared.filter {
        hotSwanSelectorArity(it) == 0 && it.endsWith("ViewController")
    }

    // A `@Throws` entry exists only as `+<name>AndReturnError:`, invisible to the zero-arity filter. Add
    // its base name; the resolver probes both variants per candidate.
    candidates += declared.filter(::hotSwanIsErrorBridgedSelector)
        .filter { it.removeSuffix("AndReturnError:").endsWith("ViewController") }
        .map { it.removeSuffix("AndReturnError:") }

    return candidates.toList()
}

/**
 * Whether [selector] is the `+<name>AndReturnError:` shape Kotlin/Native exports for a `@Throws`
 * function: exactly one argument, the `NSError**` out-param.
 */
internal fun hotSwanIsErrorBridgedSelector(selector: String): Boolean =
    hotSwanSelectorArity(selector) == 1 && selector.endsWith("AndReturnError:")

/**
 * The argument-taking selector [declared] exports for [entryFunction], if that is why no zero-argument
 * entry was found (e.g. `+composeEntryPointWithUIViewControllerCreateUIViewController:`), so the failure
 * can be reported precisely; `null` otherwise.
 */
internal fun hotSwanEntryArityMismatch(entryFunction: String, declared: List<String>): String? {
    val bases = hotSwanEntrySelectorsForFunction(entryFunction)
    if (bases.isEmpty()) return null
    return declared.firstOrNull { sel ->
        // `+<entry>AndReturnError:` is not an arity mismatch: its one `:` is the NSError out-param of a
        // `@Throws` export, which the resolver supplies.
        hotSwanSelectorArity(sel) > 0 && bases.any { sel.startsWith(it) } &&
            !hotSwanIsErrorBridgedSelector(sel)
    }
}

/** NSObject and Kotlin/Native plumbing every class carries, filtered out of the diagnostic. */
private val HOTSWAN_UNINFORMATIVE_SELECTORS = setOf(
    "alloc", "allocWithZone:", "new", "load", "initialize", "class", "superclass",
    "self", "description", "debugDescription", "hash", "init",
)

/** True for a selector worth showing a user hunting for their entry point. */
internal fun hotSwanIsInformativeSelector(selector: String): Boolean =
    !selector.startsWith("_") && selector !in HOTSWAN_UNINFORMATIVE_SELECTORS

/** Placeholder cause 1: no loaded class ends with [entryFacade]. */
internal fun hotSwanNoFacadeClassReason(entryFacade: String, ownImagePath: String?): String =
    "NO LOADED CLASS ends with *$entryFacade — the entry facade is genuinely absent from every loaded " +
        "image (searched this image first: ${ownImagePath ?: "<unknown>"}). Check that `entryFacade` " +
        "names the KN file facade of your entry file (`Foo.kt` -> \"FooKt\"), and that the file is part " +
        "of the framework the app links."

/**
 * Placeholder cause 2: the class was found, but no zero-argument entry could be called on it. Lists what
 * the facade exports so an arity mismatch is evident.
 */
internal fun hotSwanNoEntryPointReason(
    className: String,
    classMethods: List<String>,
    entryFunction: String = "",
): String {
    val informative = classMethods.filter(::hotSwanIsInformativeSelector)
    val shown = informative.take(8).joinToString(", ")
    val more = if (informative.size > 8) " (+${informative.size - 8} more)" else ""
    val exports = if (informative.isEmpty()) "none" else "$shown$more"
    // When the entry function is known, an arity mismatch becomes a named cause with a named remedy.
    val named = hotSwanEntryArityMismatch(entryFunction, classMethods)?.let { selector ->
        "Your entry `$entryFunction` takes ${hotSwanSelectorArity(selector)} argument(s) " +
            "(exported as +$selector), and a reload has no way to supply them across the image boundary. "
    } ?: ""
    return "FOUND class $className but NONE of its class methods is a usable zero-argument entry. " +
        named +
        "It exports: $exports. HotSwan can only CALL a zero-argument factory returning a " +
        "UIViewController; a selector with a `:` takes arguments it cannot supply. Either add a " +
        "zero-argument `fun MainViewController(): UIViewController` to that file, or — for an entry " +
        "that needs arguments — build the baseline yourself and pass it in: " +
        "hotSwanReloadContainerViewController(entryFacade:baseline:)."
}

/**
 * How often the container looks for a delivery (both legs), i.e. reload discovery latency. 50 ms because
 * the delta's settle pass also lands on a tick, so a slower rate adds a whole tick to a warm delta save;
 * a tick is one directory listing per leg. The delta settle window ([HOTSWAN_DELTA_SETTLE_MIN_MS] /
 * [HOTSWAN_DELTA_SETTLE_MAX_MS]) is independent of this value and must stay so.
 */
internal const val HOTSWAN_CONTAINER_POLL_SECONDS: Double = 0.05

/**
 * [HOTSWAN_CONTAINER_POLL_SECONDS], or the milliseconds (10 to 1000) [HOTSWAN_CONTAINER_POLL_MS_ENV] names
 * in the launch environment, e.g. `SIMCTL_CHILD_HOTSWAN_CONTAINER_POLL_MS=250 xcrun simctl launch …`.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun hotSwanContainerPollSeconds(env: (String) -> String? = { getenv(it)?.toKString() }): Double =
    env(HOTSWAN_CONTAINER_POLL_MS_ENV)?.trim()?.toLongOrNull()?.takeIf { it in 10L..1_000L }?.let { it / 1000.0 }
        ?: HOTSWAN_CONTAINER_POLL_SECONDS

internal const val HOTSWAN_CONTAINER_POLL_MS_ENV: String = "HOTSWAN_CONTAINER_POLL_MS"
