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
package com.skydoves.compose.hotswan.interpreter.runtime

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Reactive backstop for crashes caused by a reload.
 *
 * A reload can add a member to a class that resolves on the installed ART/DEX image while the new
 * member does not, so a `NoSuchMethodError` escapes [ReflectionArtBridge] during composition or draw
 * and would otherwise kill the process. This backstop turns such an unforeseen resolve failure into a
 * clean restart. It is neither a blanket `UncaughtExceptionHandler` nor a silent swallow:
 *
 *  - The server calls [markReloadApplied] after every applied reload, opening a bounded post-reload
 *    window ([WINDOW_MS]) tied to a monotonically increasing epoch.
 *  - [InterpreterDispatcher.dispatch] wraps the interpret call. When an [isReloadAttributable]
 *    throwable escapes inside the window it calls [onReloadAttributedFailure], which latches a reason
 *    (read by the server at the top of `handleReload` and turned into `RestartRequired`, which the
 *    IDE answers with `am force-stop` and a relaunch, not `Activity.recreate`) and normally returns
 *    `true` so the dispatcher degrades that one slot to its type default for this frame. The failure
 *    is logged and surfaced, and it arms the restart.
 *  - Loop guard: when one epoch trips the backstop more than [MAX_DEGRADES_PER_EPOCH] times (the
 *    same bad bytecode keeps getting re-pushed), [onReloadAttributedFailure] returns `false` and the
 *    dispatcher rethrows; the surfaced reason tells the user to revert or rebuild.
 *  - Outside the window, or for a throwable that is not reload-attributable, the original exception
 *    propagates unchanged to the original `Thread.UncaughtExceptionHandler`.
 *
 * Process-global singleton (one class table, server and interpreter per process). It decouples the
 * dispatcher from the server while reusing the server's `RESTART_REQUIRED` relaunch path.
 */
internal object ReloadCrashBackstop {
  private const val TAG = "HotSwanV2"

  /**
   * How long after a reload a resolve failure is still attributed to it. A stale-resolve crash shows
   * on the first draw after the reload; this covers the server's drain budget (about 2.5 s) plus draw
   * slack.
   */
  private const val WINDOW_MS: Long = 6_000L

  /** Loop-guard: max type-default degrades for one reload epoch before we stop masking and rethrow. */
  private const val MAX_DEGRADES_PER_EPOCH: Int = 24

  /**
   * Who restarts the app after a latched reason, phrased as what will happen: the latch is written
   * while the app is still running, the IDE restarts only an Android app and only when the next
   * reload reads the latch, and a desktop app or a command-line reload is never restarted for the user.
   */
  internal const val RESTART_HOW: String =
    "the IDE restarts an Android app at the next save; relaunch a desktop app, or one reloaded from the command line"

  private val epoch = AtomicLong(0)

  /** `SystemClock.uptimeMillis`-style monotonic stamp of the last applied reload; 0 = none yet. */
  @Volatile private var lastReloadAtMs: Long = 0L

  private val degradeCountThisEpoch = AtomicInteger(0)

  /** Non-null once a reload-attributed failure has latched a pending restart reason. */
  private val latched = AtomicReference<String?>(null)

  /** Monotonic clock, independent of wall-clock changes and usable in JVM unit tests (no `SystemClock`). */
  private fun nowMs(): Long = System.nanoTime() / 1_000_000L

  /** Called by [HotSwanV2Server.handleReload] after a reload is successfully applied. */
  fun markReloadApplied() {
    epoch.incrementAndGet()
    degradeCountThisEpoch.set(0)
    lastReloadAtMs = nowMs()
  }

  /** True while still inside the post-reload attribution window. */
  fun inPostReloadWindow(): Boolean {
    val t = lastReloadAtMs
    return t != 0L && (nowMs() - t) in 0..WINDOW_MS
  }

  /**
   * True for a resolve failure caused by a reload: [NoSuchMethodError], [NoSuchMethodException] or an
   * analogous [LinkageError] (`NoSuchFieldError`, `IncompatibleClassChangeError`), which is what a
   * reload that adds or changes a member produces when it resolves against a stale installed class.
   * Walks the cause chain, so a wrapped failure (an `ExceptionInInitializerError`, an interpreter
   * wrapper) is still attributed.
   *
   * Also true for a [ClassCastException] minted by the interpreter itself: a CCE whose top frame is
   * one of [INTERPRETER_THROW_SITES] was constructed by HotSwan (the interpreted `CHECKCAST` arm in
   * `StackInterpreter.step`, or an internal `as` cast), never by user code. Without this arm Compose
   * catches such a failure as a live-edit error, no restart is latched, and the screen stays broken
   * while the log reports the reload as applied.
   *
   * The narrowing to CCE is deliberate. "Any throwable that passed through an interpreter frame"
   * would capture ordinary user exceptions (an interpreted body's own `IllegalStateException` keeps
   * its frame on top and must stay unattributed), and "any throwable minted in the interpreter
   * package" would capture the genuine user NPE that `invokeWithReceiver` mints for a call on a null
   * receiver. Only the cast family is unambiguously ours.
   */
  fun isReloadAttributable(t: Throwable?): Boolean {
    var cur: Throwable? = t
    var hops = 0
    while (cur != null && hops < 12) {
      when (cur) {
        is NoSuchMethodError,
        is NoSuchMethodException,
        is NoSuchFieldError,
        is NoSuchFieldException,
        is IncompatibleClassChangeError,
        -> return true
        is ClassCastException -> if (mintedByInterpreter(cur)) return true
      }
      cur = cur.cause
      hops++
    }
    return false
  }

  /**
   * True when the reload's change list failed while Compose was mutating the node tree, for example:
   *
   * ```
   * java.lang.ArrayIndexOutOfBoundsException: src.length=16 srcPos=5 dst.length=16 dstPos=6 length=-1
   *   at java.lang.System.arraycopy
   *   at androidx.compose.runtime.collection.MutableVector.add
   *   at androidx.compose.ui.node.MutableVectorWithMutationTracking.add
   *   at androidx.compose.ui.node.LayoutNode.insertAt$ui
   *   at androidx.compose.ui.node.UiApplier.insertBottomUp
   * ```
   *
   * `length = -1` is an applier node-index desync. Compose's live-edit boundary catches it, but a
   * throw during `applyChanges` leaves the node tree half-applied and no later composition reconciles
   * it; the damaged subtree can later crash a remeasure where no boundary exists. During the settle
   * window the only thing driving an apply is HotSwan's own forced recompose, and the applier's index
   * bookkeeping is unreachable from user code.
   *
   * The gate has two conditions:
   *  - walking outward from the top of the stack, the first frame that is not transparent plumbing
   *    ([APPLIER_SCAN_TRANSPARENT_PREFIXES]) must be a node-tree mutation frame
   *    ([isNodeTreeMutationFrame]). This rejects user code that runs in the same phase (`SideEffect`,
   *    `DisposableEffect.onDispose`, a `RememberObserver`, a `ReusableComposeNode` update block).
   *  - the throwable must be an [IndexOutOfBoundsException] or [NegativeArraySizeException]. Compose's
   *    inline `check`/`require` helpers throw through `androidx.compose.` frames, so app-misuse
   *    diagnostics ("Cannot insert … it already has a parent", "Composition is disposed while
   *    composing", ...) arrive with no app frame at all. An index desync is an out-of-range index from
   *    the collection layer, never a named Compose precondition.
   *
   * Under-latching is the accepted direction: an `IllegalArgumentException` such as "onReuse is only
   * expected on attached node" is not latched because a shared `SubcomposeLayoutState` throws it with
   * no reload involved, and the `modifier` setter's "updated when deactivated" has no applier frame.
   *
   * Kept apart from [isReloadAttributable] because [InterpreterDispatcher.dispatch] also consults that
   * one and degrades the failing slot, which is wrong for a half-applied node tree (pinned by
   * `ApplierFailureAttributionTest`).
   */
  fun isApplierFailure(t: Throwable?): Boolean {
    var cur: Throwable? = t
    var hops = 0
    while (cur != null && hops < CAUSE_CHAIN_HOPS) {
      if (thrownWhileMutatingNodeTree(cur)) return true
      cur = cur.cause
      hops++
    }
    return false
  }

  /**
   * True when Compose read one of its own remember slots back and found a value that slot cannot
   * legally hold, i.e. the slot table is out of step with the body being composed:
   *
   * ```
   * java.lang.ClassCastException: androidx.compose.material3.ListItemKt$$ExternalSyntheticLambda28
   *     cannot be cast to androidx.compose.runtime.internal.ComposableLambdaImpl
   *   at androidx.compose.runtime.internal.ComposableLambdaKt.rememberComposableLambda(ComposableLambda.kt:1373)
   * ```
   *
   * The value is the neighbouring slot's lambda (a one-slot shift). Without this predicate nothing
   * latches and the screen keeps the pre-edit UI. It cannot false-positive: it tests the top frame
   * only (a user's own failing `as` keeps the user frame on top), the frame is gated on class and
   * method, and the only cast in those methods is on a value read back from a remember slot.
   * Kept apart from [isReloadAttributable] for the reason given on [isApplierFailure].
   */
  fun isComposeSlotCastFailure(t: Throwable?): Boolean {
    var cur: Throwable? = t
    var hops = 0
    while (cur != null && hops < CAUSE_CHAIN_HOPS) {
      if (cur is ClassCastException && matchingSlotReadbackFrame(cur) != null) return true
      cur = cur.cause
      hops++
    }
    return false
  }

  /**
   * The frame that makes [t] a slot-readback cast failure, or `null`. Single source of truth, so
   * the classifier and [describeComposeSlotCastFailure] can never name different frames.
   */
  private fun matchingSlotReadbackFrame(t: Throwable): StackTraceElement? {
    val fr = t.stackTrace?.firstOrNull() ?: return null
    val cls = fr.className ?: return null
    if (cls != COMPOSABLE_LAMBDA_FACTORY_CLASS) return null
    // Kotlin `internal`/inline mangling, as [isNodeTreeMutationFrame] does.
    val method = fr.methodName.orEmpty().substringBefore('$')
    return if (method in SLOT_READBACK_METHODS) fr else null
  }

  /**
   * The two `ComposableLambdaKt` factories that read a remember slot back and cast it.
   * `composableLambda` and `rememberComposableLambda` carry `checkcast ComposableLambdaImpl`;
   * `composableLambdaInstance` has no `Composer` parameter, hence no slot and no cast.
   */
  private const val COMPOSABLE_LAMBDA_FACTORY_CLASS = "androidx.compose.runtime.internal.ComposableLambdaKt"
  private val SLOT_READBACK_METHODS = setOf("composableLambda", "rememberComposableLambda")

  /**
   * Describes an [isComposeSlotCastFailure] throwable from its own evidence, with the same one-line
   * and length contract as the other describers.
   *
   * Must not go through [describeReloadAttributableCause]: its `DOTTED_MEMBER_RE` would read the
   * dotted type name out of the message and claim the VM could not resolve `ComposableLambdaImpl`,
   * which is wrong (the class resolves; the slot held the wrong object).
   */
  internal fun describeComposeSlotCastFailure(t: Throwable?): String {
    if (t == null) return ""
    var cur: Throwable? = t
    var hops = 0
    var root: Throwable? = null
    while (cur != null && hops < CAUSE_CHAIN_HOPS) {
      if (cur is ClassCastException && matchingSlotReadbackFrame(cur) != null) {
        root = cur
        break
      }
      cur = cur.cause
      hops++
    }
    val r = root ?: return ""
    val at = matchingSlotReadbackFrame(r)?.let { " at $it" }.orEmpty()
    // Guarded like [describeApplierFailure]: a throwing `getMessage()` would otherwise empty the whole
    // caught-error list.
    val message = runCatching {
      r.message?.replace('\n', ' ')?.replace('\r', ' ')?.trim()
    }.getOrNull().orEmpty()
    val said = if (message.isNotEmpty()) ", which reported \"${message.take(200)}\"" else ""
    return (
      "this reload left the composition's slot table out of step with the code being composed, so " +
        "Compose read one of its own remember slots back and found another slot's value" + at + said
      ).replace('\n', ' ').take(600)
  }

  /** Cause-chain walk depth: deep enough to find a wrapped failure, bounded so a cycle terminates. */
  private const val CAUSE_CHAIN_HOPS: Int = 12

  /**
   * How far down a throwable's own stack the node-mutation frame may sit. A typical capture reaches
   * `LayoutNode.insertAt` in 4 frames; 16 leaves room for collection plumbing without letting an
   * unrelated deep stack wander into an applier frame.
   */
  private const val APPLIER_SCAN_FRAMES: Int = 16

  private fun thrownWhileMutatingNodeTree(t: Throwable): Boolean =
    matchingNodeTreeMutationFrame(t) != null

  /**
   * The frame that makes [t] an applier failure, or `null`. Single source of truth: the classifier
   * and [describeApplierFailure] must never name a different frame than the one that matched.
   */
  private fun matchingNodeTreeMutationFrame(t: Throwable): StackTraceElement? {
    // No `VirtualMachineError` exclusion is needed: an OOM or a stack overflow is never an
    // `IndexOutOfBoundsException`, so the gate below already rejects both.
    val indexFailure = t is IndexOutOfBoundsException || t is NegativeArraySizeException
    val frames = t.stackTrace ?: return null
    for (i in 0 until minOf(frames.size, APPLIER_SCAN_FRAMES)) {
      val fr = frames[i] ?: continue
      // The stub frame alone identifies the failure, whatever it throws (see [isThrowingApplierStubFrame]).
      if (isThrowingApplierStubFrame(fr)) return fr
      if (isNodeTreeMutationFrame(fr)) return if (indexFailure) fr else null
      // Anything that is not transparent plumbing, sitting above the applier, threw this itself.
      if (APPLIER_SCAN_TRANSPARENT_PREFIXES.none { fr.className.orEmpty().startsWith(it) }) return null
    }
    return null
  }

  /**
   * Frames the applier merely reaches through: Compose internals plus JDK/Kotlin plumbing. A frame
   * outside this set, above the applier, is a throw site of its own and ends the scan.
   *
   * `com.skydoves.compose.hotswan.` is deliberately absent, unlike in [firstApplicationFrame]. When
   * HotSwan interprets user code that runs in the apply phase (`Modifier.Node.onReset`, a
   * `ReusableComposeNode` update block), the user's `throw` is constructed inside [StackInterpreter],
   * so our frame sits on top of the user's own exception. Treating it as transparent would restart the
   * app for the app's bug; an exception HotSwan really minted is covered by [mintedByInterpreter].
   */
  private val APPLIER_SCAN_TRANSPARENT_PREFIXES = listOf(
    "androidx.compose.", "java.", "javax.", "jdk.", "kotlin.", "kotlinx.", "sun.", "dalvik.", "libcore.",
  )

  /**
   * `ThrowingApplierStub` exists only to raise "ChangeList cannot call the Applier when executing
   * pending changes outside of the applier phase". No app code can route through it, so it is the one
   * arm exempt from the index-failure gate, including its own `throwIllegalOperationException` frame.
   */
  private fun isThrowingApplierStubFrame(fr: StackTraceElement): Boolean =
    fr.className.orEmpty().substringAfterLast('.').substringBefore('$') == "ThrowingApplierStub" &&
      fr.className.orEmpty().startsWith("androidx.compose.")

  /**
   * Compose's node-tree mutation layer, derived from the `Applier` contract:
   *  - an `Applier` implementation under `androidx.compose.` on one of [APPLIER_MUTATION_METHODS]:
   *    `UiApplier`, `AbstractApplier`, the `OffsetApplier` around subcompositions, the
   *    `RecordingApplier` a paused or prefetch composition replays through (`VectorApplier` matches
   *    too and is admitted knowingly, as it is still a change-list apply failure);
   *  - `LayoutNode`'s structural mutators: `insertAt` / `removeAt` / `move` (the targets of
   *    `Applier.insertTopDown` / `insertBottomUp` / `remove` / `move`) and the
   *    `ComposeNodeLifecycleCallback` trio `onReuse` / `onRelease` / `onDeactivate`.
   *
   * `CompositionImpl.applyChanges` and the change-list executors are deliberately excluded: user side
   * effects run in that phase too, and only frames that mutate the tree are unambiguously Compose's.
   */
  private fun isNodeTreeMutationFrame(fr: StackTraceElement): Boolean {
    val cls = fr.className ?: return false
    if (!cls.startsWith("androidx.compose.")) return false
    // `Foo$Inner` counts as Foo, as in [mintedByInterpreter].
    val simple = cls.substringAfterLast('.').substringBefore('$')
    // Kotlin `internal` mangling: `insertAt$ui`.
    val method = fr.methodName.orEmpty().substringBefore('$')
    if (simple.endsWith("Applier")) return method in APPLIER_MUTATION_METHODS
    if (simple == "LayoutNode") return method in NODE_STRUCTURE_METHODS
    return false
  }

  /**
   * `Applier`'s node-mutation methods plus the recording applier's `playTo` replay.
   *
   * This allowlist is the false-positive guard. `onBeginChanges`, `onEndChanges` and `apply` are on
   * the same interface but run foreign code, so a throw under them is not the applier's:
   * `UiApplier.onEndChanges` drains `AndroidComposeView.endApplyChangesListeners` (focus, autofill
   * and modifier-local callbacks, all transparent `androidx.compose.` frames), and `Applier.apply`
   * invokes the caller's `ReusableComposeNode` `set { }` block, which is user code.
   */
  private val APPLIER_MUTATION_METHODS = setOf(
    "insertTopDown", "insertBottomUp", "remove", "move", "clear", "reuse", "down", "up", "playTo",
  )

  private val NODE_STRUCTURE_METHODS = setOf(
    "insertAt",
    "removeAt",
    "move",
    "onReuse",
    "onRelease",
    "onDeactivate",
  )

  /**
   * Describes an [isApplierFailure] throwable from its own evidence, with the same one-line and
   * length contract as [describeReloadAttributableCause] (the reason travels in a one-line
   * `hotReload:` marker that the IDE matches with `[^\n]*`).
   *
   * States the phase, the mutation frame that matched, and the VM's own message (for an index desync,
   * something like `src.length=16 srcPos=5 dst.length=16 dstPos=6 length=-1`). No member is named:
   * unlike a resolve failure there is none to read, and inventing one would be a wrong claim.
   */
  internal fun describeApplierFailure(t: Throwable?): String {
    if (t == null) return ""
    val root = rootApplierFailureCause(t) ?: return ""
    val at = firstNodeTreeMutationFrame(root)?.let { " at $it" }.orEmpty()
    // `getMessage()` itself can throw (`ComposePausableCompositionException` throws
    // `IndexOutOfBoundsException` from it). Unguarded, that would escape into
    // `getCaughtLiveEditErrors`'s best-effort catch, which then returns an empty list and the latch
    // never happens.
    val message = runCatching {
      root.message?.replace('\n', ' ')?.replace('\r', ' ')?.trim()
    }.getOrNull().orEmpty()
    val said = if (message.isNotEmpty()) ", which reported \"${message.take(200)}\"" else ""
    return (
      "the reload's change list threw while Compose was mutating the UI node tree" + at + said +
        ", leaving the node tree half-applied"
      ).replace('\n', ' ').take(600)
  }

  /** The first cause in the chain that is itself the apply-phase failure, so its own message is quoted. */
  private fun rootApplierFailureCause(t: Throwable): Throwable? {
    var cur: Throwable? = t
    var hops = 0
    while (cur != null && hops < CAUSE_CHAIN_HOPS) {
      if (thrownWhileMutatingNodeTree(cur)) return cur
      cur = cur.cause
      hops++
    }
    return null
  }

  /**
   * The frame the classifier matched, not merely the first mutation-looking frame, so the restart
   * reason never makes a second, unverified claim about the same throwable.
   */
  private fun firstNodeTreeMutationFrame(t: Throwable): String? =
    matchingNodeTreeMutationFrame(t)?.let { "${it.className}.${it.methodName}" }

  /**
   * The classes that execute interpreted bytecode. A cast failure thrown from one of these is HotSwan
   * mis-typing a value it was carrying.
   *
   * Not a package prefix: the interpreter runtime package also holds the server, the class table and
   * this module's tests, so a prefix match would attribute a plain `ClassCastException` merely because
   * it was constructed in that package. Nested classes are covered by the `$`-aware comparison in
   * [mintedByInterpreter].
   */
  private val INTERPRETER_THROW_SITES = setOf(
    "com.skydoves.compose.hotswan.interpreter.runtime.StackInterpreter",
    "com.skydoves.compose.hotswan.interpreter.runtime.InterpreterInstance",
    "com.skydoves.compose.hotswan.interpreter.runtime.InterpreterLambda",
    "com.skydoves.compose.hotswan.interpreter.runtime.InterpreterDispatcher",
  )

  /**
   * True when [t]'s own throw site (its top stack frame, not merely a frame it propagated through) is
   * one of [INTERPRETER_THROW_SITES]. `fillInStackTrace` runs at construction, so user code that
   * throws keeps its own frame on top even when every caller below it is an interpreter frame.
   */
  private fun mintedByInterpreter(t: Throwable): Boolean {
    val top = t.stackTrace?.firstOrNull()?.className ?: return false
    // `Foo$inner` / `Foo$lambda$1` count as Foo; `FooBar` does not.
    val outer = top.substringBefore('$')
    return outer in INTERPRETER_THROW_SITES
  }

  /**
   * Consulted by [InterpreterDispatcher.dispatch] when a reload-attributable throwable escapes
   * interpretation inside the post-reload window. Always latches a restart reason.
   *
   * @return `true` when the caller should degrade this slot to its type default for this frame;
   *   `false` when the caller must rethrow, either because the loop guard tripped or because the
   *   frame is `@Composable`.
   */
  fun onReloadAttributedFailure(internalName: String, nameAndDesc: String, t: Throwable): Boolean {
    val n = degradeCountThisEpoch.incrementAndGet()
    val member = "$internalName.$nameAndDesc"
    if (n > MAX_DEGRADES_PER_EPOCH) {
      val reason =
        "HotSwan: reload could not be applied safely — $member kept failing to resolve " +
          "($n×) after the just-applied reload. Revert the change or do a full rebuild + reinstall."
      latched.set(reason)
      HotLog.e(
        TAG,
        "ReloadCrashBackstop: loop-guard tripped for $member (epoch=${epoch.get()}, " +
          "$n degrades) — rethrowing (honest FATAL). $reason",
        t,
      )
      return false
    }
    val reason =
      "HotSwan: reload could not be applied safely — $member not resolvable after the " +
        "just-applied reload, so the app has to restart ($RESTART_HOW). If it recurs, revert the " +
        "change or do a full rebuild + reinstall."
    latched.compareAndSet(null, reason)
    // Inside a @Composable, degrading is the more dangerous answer: with a type default where a
    // `MutableState` was, the body can take another branch and emit a different number of groups
    // than the slot table holds. Compose reports that as an immediate, unrecoverable start/end
    // imbalance that never reaches the recompose error boundary. Rethrowing lands the same error in
    // that boundary instead, and the settle reports a clean RestartRequired. A @Composable always
    // carries a `Composer` parameter, so the descriptor alone identifies the frame.
    if (COMPOSER_PARAM_DESC in nameAndDesc) {
      HotLog.e(
        TAG,
        "ReloadCrashBackstop: reload-attributed ${t.javaClass.simpleName} at $member within the " +
          "post-reload window, and the frame is @Composable — NOT degrading the slot (a defaulted " +
          "value changes the group structure the body emits, which Compose reports as an " +
          "unrecoverable start/end imbalance). Rethrowing into Compose's recompose error boundary " +
          "so the settle can report a clean RestartRequired (epoch=${epoch.get()}). $reason",
        t,
      )
      return false
    }
    HotLog.e(
      TAG,
      "ReloadCrashBackstop: reload-attributed ${t.javaClass.simpleName} at $member within " +
        "the post-reload window — degrading this slot to its default and latching a clean " +
        "RestartRequired (epoch=${epoch.get()}, degrade #$n/$MAX_DEGRADES_PER_EPOCH). $reason",
      t,
    )
    return true
  }

  /**
   * Latches a clean `RestartRequired` from the composition side (the dispatcher path is
   * [onReloadAttributedFailure]). After a reload settles, [HotSwanV2Server] reads the live-edit errors
   * Compose caught ([RecomposerInvalidator.getCaughtLiveEditErrors]) and calls this for one classified
   * as reload-attributable. Compose catches such an error silently and the screen can stay blank, so
   * the reason is returned by the next [consumeLatchedRestartReason]. An edit that recomposes cleanly,
   * or an ordinary user exception, never reaches this. The first un-consumed reason wins.
   *
   * The message states only what was observed; a guessed cause sends the user to the wrong place.
   *
   * @param exceptionClass the caught cause's class name, for the surfaced message and the log.
   * @param detail the derived description ([describeReloadAttributableCause] or
   *   [describeApplierFailure]), or `""` when there was no throwable to derive from, in which case the
   *   message says the cause is unknown.
   */
  fun latchCompositionSchemaChange(exceptionClass: String, detail: String = "") {
    val observed = detail.ifBlank { "HotSwan could not determine which member failed to resolve" }
    val reason =
      "HotSwan: the recompose after the last reload failed with $exceptionClass — $observed. " +
        "Hot reload cannot repair that in place, so the app has to restart ($RESTART_HOW). " +
        "If the screen is still wrong after that, do a full rebuild + reinstall."
    val didLatch = latched.compareAndSet(null, reason)
    HotLog.e(
      TAG,
      "ReloadCrashBackstop: composition-side reload-attributable error ($exceptionClass) caught " +
        "during the post-reload recompose — ${if (didLatch) "latched" else "already latched"} a " +
        "clean RestartRequired. $reason",
    )
  }

  /**
   * Describes a reload-attributable [Throwable] from its own evidence. Single-line by construction:
   * the reason travels in a one-line `hotReload:` marker and the IDE's regex is `[^\n]*`, so a newline
   * would truncate it.
   *
   * Three facts, each included only when present:
   *  1. The member the VM could not resolve, from the VM's own message. Both ART's `No static field
   *     lambda$X of type L…; in class Lcom/x/Foo; or its superclasses` and the JVM/HotSwan
   *     `com.x.Foo.bar` form are parsed; otherwise the raw message is quoted verbatim.
   *  2. Where it was observed: the first stack frame outside Compose, HotSwan and the JDK.
   *  3. One classification, only when the evidence carries it: a `ComposableSingletons$…` or
   *     `lambda$…` member is a Compose lambda singleton (the name shape follows
   *     `createSingletonLambdaName` in the Compose compiler plugin), and a `…Factory.create`-shaped
   *     member or frame is generated DI code.
   */
  internal fun describeReloadAttributableCause(t: Throwable?): String {
    if (t == null) return ""
    val root = rootReloadAttributableCause(t) ?: t
    val rawMessage = root.message?.replace('\n', ' ')?.trim().orEmpty()
    val member = parseUnresolvedMember(rawMessage)
    val site = firstApplicationFrame(root)

    val what = when {
      member != null -> "the VM could not resolve $member"
      rawMessage.isNotEmpty() -> "the VM reported \"${rawMessage.take(200)}\""
      else -> "the VM gave no detail message"
    }
    val where = if (site != null) ", reached from $site" else ""
    val classification = classifyUnresolvedMember(member, site)
    return (what + where + classification).replace('\n', ' ').take(600)
  }

  /** The first cause in the chain that is itself the resolve failure, so its own message is quoted. */
  private fun rootReloadAttributableCause(t: Throwable): Throwable? {
    var cur: Throwable? = t
    var hops = 0
    while (cur != null && hops < 12) {
      when (cur) {
        is NoSuchMethodError, is NoSuchMethodException,
        is NoSuchFieldError, is NoSuchFieldException,
        is IncompatibleClassChangeError,
        -> return cur
      }
      cur = cur.cause
      hops++
    }
    return null
  }

  /** ART: `… <name> of type L…; in class Lcom/x/Foo; …`. Returns `com.x.Foo.<name>` or `null`. */
  private val ART_MEMBER_RE =
    Regex("""\b(?:field|method)\s+([^\s;]+?)(?:\s+of type\s+\S+)?\s+in class\s+L([^;]+);""", RegexOption.IGNORE_CASE)

  /** JVM/HotSwan: a bare dotted `com.x.Foo.bar` / `com.x.Foo.bar(…)V` token anywhere in the message. */
  private val DOTTED_MEMBER_RE = Regex("""\b([\w${'$'}]+(?:\.[\w${'$'}]+){2,})(\([^)]*\)\S*)?""")

  /** A generated-DI member shape (`…_Factory.create`, `…Provider.get`), matched on observed text only. */
  private val FACTORYISH_RE =
    Regex("""(?:_Factory|${'$'}Factory|Factory|Provider)\.(?:create|newInstance|get)\b""")

  private fun parseUnresolvedMember(message: String): String? {
    if (message.isEmpty()) return null
    ART_MEMBER_RE.find(message)?.let { m ->
      return "${m.groupValues[2].replace('/', '.')}.${m.groupValues[1]}"
    }
    // The plain JVM form is `com.x.Foo.bar()V`. Take the longest dotted candidate so a
    // package-qualified owner wins over an incidental `a.b.c` inside prose.
    return DOTTED_MEMBER_RE.findAll(message)
      .map { it.groupValues[1] + it.groupValues[2] }
      .maxByOrNull { it.length }
  }

  /** The frame that was actually running; Compose, HotSwan and JDK frames are skipped. */
  private fun firstApplicationFrame(t: Throwable): String? {
    val skipped = listOf(
      "androidx.compose.", "com.skydoves.compose.hotswan.", "java.", "javax.", "jdk.",
      "kotlin.", "kotlinx.", "sun.", "dalvik.", "libcore.",
    )
    return t.stackTrace.firstOrNull { fr -> skipped.none { fr.className.startsWith(it) } }
      ?.let { "${it.className}.${it.methodName}" }
  }

  /**
   * At most one classification, and only when the name itself carries the evidence. An unclassifiable
   * failure gets an empty string; the caller's sentence already says what was observed.
   */
  private fun classifyUnresolvedMember(member: String?, site: String?): String {
    val m = member.orEmpty()
    if (m.contains("ComposableSingletons$") || m.substringAfterLast('.').startsWith("lambda$")) {
      return " — that is a Compose lambda singleton, whose name is derived from the call's position, " +
        "so a structural edit above it renames the field"
    }
    val factoryish = listOf(site, member).any { s ->
      s != null && FACTORYISH_RE.containsMatchIn(s)
    }
    if (factoryish) {
      return " — that member is generated dependency-injection code, which hot reload cannot rewrite"
    }
    return ""
  }

  /**
   * Reads and clears the pending restart reason. [HotSwanV2Server.handleReload] calls this first: a
   * non-null value means a prior reload-attributed failure asked for a clean relaunch, and the server
   * returns `RestartRequired(reason)` instead of applying the new push.
   */
  fun consumeLatchedRestartReason(): String? = latched.getAndSet(null)

  /**
   * Reads the pending restart reason without consuming it, so the reload that caused it can report it
   * on its own `0x1F` confirm reply.
   *
   * Non-consuming is the safety property. [consumeLatchedRestartReason] arms the relaunch on the next
   * `handleReload`. If reporting on the confirm also cleared it, a pusher that cannot act on the
   * answer (plain `./gradlew` with no IDE, a dropped socket) would consume the app's only warning and
   * leave it running on a half-applied tree. Peeking repeats the demand on every reload until a real
   * restart happens, which drops the latch with the process.
   */
  fun peekLatchedRestartReason(): String? = latched.get()

  /** Test-only reset (process singleton would otherwise leak state across unit tests). */
  internal fun resetForTest() {
    epoch.set(0)
    lastReloadAtMs = 0L
    degradeCountThisEpoch.set(0)
    latched.set(null)
  }
}
