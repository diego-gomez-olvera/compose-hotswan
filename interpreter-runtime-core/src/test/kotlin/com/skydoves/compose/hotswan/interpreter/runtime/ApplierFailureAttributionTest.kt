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

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A swallowed applier error during a reload settle is a reload failure, not a `not-rendered` the
 * user is invited to keep working through.
 *
 * When a structural reload's settle pass throws out of `UiApplier.insertBottomUp` (for example
 * `ArrayIndexOutOfBoundsException: … dstPos=6 length=-1`), Compose's live-edit boundary catches it
 * and the app keeps running on a half-applied `LayoutNode` tree. The damaged subtree can park in the
 * `SubcomposeLayout` reuse pool and later kill the process inside `MeasurePassDelegate`'s
 * `requirePrecondition(!isDeactivated)` when the item scrolls back.
 *
 * These tests drive the exact production seams:
 * [ReloadCrashBackstop.isApplierFailure] (classification) →
 * [RecomposerInvalidator.toCaughtLiveEditError] (what the settle path calls) →
 * [ReloadCrashBackstop.latchCompositionSchemaChange] (the `RestartRequired` the user reads).
 *
 * The trigger is the phase, not the exception type: the applier's node-index bookkeeping is
 * unreachable from user code, and the same desync surfaces as an AIOOBE, an `IllegalArgumentException`
 * at `onReuse`, or a pausable-composition exception depending only on which Compose entry point
 * reaches the damaged subtree first. What keeps it free of false positives is the own-throw-site rule
 * this file's second half pins: user code that throws during the apply phase keeps its frame on top.
 */
class ApplierFailureAttributionTest {

  @Before fun setUp() = ReloadCrashBackstop.resetForTest()

  @After fun tearDown() = ReloadCrashBackstop.resetForTest()

  /** Stand-in for Compose's `RecomposerErrorInfo`: the same reflective surface the runtime reads. */
  @Suppress("unused")
  class FakeErrorInfo(private val cause: Throwable?, private val recoverable: Boolean = false) {
    fun getCause(): Throwable? = cause
    fun getRecoverable(): Boolean = recoverable
  }

  private fun frame(cls: String, method: String, file: String = "X.kt", line: Int = 1) =
    StackTraceElement(cls, method, file, line)

  private fun <T : Throwable> T.at(vararg frames: StackTraceElement): T =
    apply { stackTrace = arrayOf(*frames) }

  /**
   * A real insert-time desync throwable, frame for frame. `length = -1` is the applier asking to
   * insert a child past the parent's child count.
   */
  private fun insertAtDesync(): ArrayIndexOutOfBoundsException =
    ArrayIndexOutOfBoundsException(
      "src.length=16 srcPos=5 dst.length=16 dstPos=6 length=-1",
    ).at(
      frame("java.lang.System", "arraycopy", "System.java", -2),
      frame("androidx.compose.runtime.collection.MutableVector", "add", "MutableVector.kt", 1125),
      frame("androidx.compose.ui.node.MutableVectorWithMutationTracking", "add", "MutableVectorWithMutationTracking.kt", 38),
      frame("androidx.compose.ui.node.LayoutNode", "insertAt\$ui", "LayoutNode.kt", 304),
      frame("androidx.compose.ui.node.UiApplier", "insertBottomUp", "UiApplier.android.kt", 29),
      frame("androidx.compose.runtime.changelist.Operation\$InsertNodeFixup", "execute", "Operation.kt", 1),
      frame("androidx.compose.runtime.CompositionImpl", "applyChangesInLocked", "Composition.kt", 1),
    )

  /**
   * A real reuse-time throwable from the same mechanism as [insertAtDesync], deliberately not
   * latched. See `the Stage-3 onReuse signature is deliberately NOT latched` below.
   */
  private fun onReuseOnDetachedNode(): IllegalArgumentException =
    IllegalArgumentException("onReuse is only expected on attached node").at(
      frame("androidx.compose.ui.internal.InlineClassHelperKt", "throwIllegalArgumentException", "InlineClassHelper.kt", 35),
      frame("androidx.compose.ui.node.LayoutNode", "onReuse", "LayoutNode.kt", 1460),
      frame("androidx.compose.ui.node.UiApplier", "reuse", "UiApplier.android.kt", 41),
      frame("androidx.compose.runtime.changelist.Operation\$UseCurrentNode", "execute", "Operation.kt", 1),
      frame("androidx.compose.runtime.CompositionImpl", "applyChangesInLocked", "Composition.kt", 1),
      frame("androidx.compose.ui.layout.LayoutNodeSubcompositionsState", "subcompose", "SubcomposeLayout.kt", 719),
    )

  // ─────────────────────────────────────────────────────────────────────────
  //  1. the mechanism is recognised
  // ─────────────────────────────────────────────────────────────────────────

  @Test fun `the captured insertAt node-index desync is an applier failure`() {
    assertTrue(
      "the reload's own settle threw inside UiApplier — that is HotSwan's failure, not the app's",
      ReloadCrashBackstop.isApplierFailure(insertAtDesync()),
    )
  }

  /**
   * `LayoutNode.kt:1460`'s `requirePrecondition(isAttached) { "onReuse is only expected on attached
   * node" }` is one signature of this mechanism, but it is also what a shared
   * `SubcomposeLayoutState`, a `ReusableContentHost` over removed content, or an `AndroidView` in a
   * reusable item produces with no reload at all. Compose's precondition helpers are `inline`, so
   * the app's frame is absent from the stack and nothing distinguishes the two.
   *
   * Latching it would restart the user's app for the app's own bug. It is not the settle error
   * either: the settle read sees the insert-time index failure, and this one fires later, on the
   * scroll. Under-latch.
   */
  @Test fun `the Stage-3 onReuse signature is deliberately NOT latched (app-reachable, indistinguishable)`() {
    assertFalse(ReloadCrashBackstop.isApplierFailure(onReuseOnDetachedNode()))
  }

  @Test fun `a throw inside a recording applier replay is an applier failure`() {
    // The paused/prefetch path (`RecordingApplier.playTo`), the third signature. Matched by the
    // `*Applier` rule, so a Compose rename of the concrete class does not silently un-cover it.
    assertTrue(
      ReloadCrashBackstop.isApplierFailure(
        IndexOutOfBoundsException("Index 2 must be in 0..1").at(
          frame("androidx.compose.runtime.RecordingApplier", "playTo", "PausableComposition.kt", 567),
          frame("androidx.compose.runtime.PausableCompositionImpl", "apply", "PausableComposition.kt", 588),
        ),
      ),
    )
  }

  @Test fun `an applier failure wrapped in the cause chain is still found`() {
    assertTrue(
      "Compose wraps caught composition errors; the chain must be walked like isReloadAttributable does",
      ReloadCrashBackstop.isApplierFailure(
        RuntimeException("composition failed", IllegalStateException("apply", insertAtDesync())),
      ),
    )
  }

  @Test fun `plumbing frames above the applier do not hide it`() {
    // The real capture reaches `LayoutNode.insertAt` only at frame 4, through `System.arraycopy` and
    // two Compose collection frames. Inspecting frame 0 alone would classify every one of these as
    // "someone else threw"; the scan has to see through JDK/Kotlin/Compose-internal plumbing.
    assertTrue(
      ReloadCrashBackstop.isApplierFailure(
        IndexOutOfBoundsException("index 7, size 4").at(
          frame("kotlin.collections.ArraysKt___ArraysJvmKt", "copyInto", "_ArraysJvm.kt", 1),
          frame("java.util.Arrays", "copyOf", "Arrays.java", 3512),
          frame("androidx.compose.runtime.collection.MutableVector", "add", "MutableVector.kt", 1125),
          frame("androidx.compose.ui.node.UiApplier", "insertBottomUp", "UiApplier.android.kt", 29),
        ),
      ),
    )
  }

  /**
   * The subtlest false positive in this classifier, and the reason `com.skydoves.compose.hotswan.`
   * is not transparent to the applier scan.
   *
   * `LayoutNode.onReuse` calls user-implemented `Modifier.Node.onReset()`. Under HotSwan that body
   * is interpreted, so the user's own `throw` is constructed inside `StackInterpreter` and
   * `fillInStackTrace` puts our frame on top of their exception: there is no user frame left to
   * stop the scan. Skipping HotSwan frames as plumbing would walk straight down to
   * `LayoutNode.onReuse` and force-restart the app for the app's bug. Nothing is lost: an exception
   * HotSwan genuinely minted is already covered by `isReloadAttributable`'s interpreter-CCE arm.
   */
  @Test fun `an interpreted user throw above the applier does NOT become ours`() {
    assertFalse(
      ReloadCrashBackstop.isApplierFailure(
        IllegalStateException("user check() failed").at(
          frame("com.skydoves.compose.hotswan.interpreter.runtime.StackInterpreter", "step", "StackInterpreter.kt", 1232),
          frame("androidx.compose.ui.node.NodeChain", "resetState", "NodeChain.kt", 1),
          frame("androidx.compose.ui.node.LayoutNode", "onReuse", "LayoutNode.kt", 1458),
          frame("androidx.compose.ui.node.UiApplier", "reuse", "UiApplier.android.kt", 41),
        ),
      ),
    )
  }

  // ─────────────────────────────────────────────────────────────────────────
  //  2. the zero-false-positive gate: a restart costs the user their whole session
  // ─────────────────────────────────────────────────────────────────────────

  @Test fun `a user side effect that throws during the apply phase is NOT an applier failure`() {
    // `SideEffect`, `DisposableEffect.onDispose`, `RememberObserver` callbacks and node `update`
    // blocks are user code that runs in the same phase. The adversarial shape: a UiApplier frame is
    // on the stack, just below the app's own. The app threw; the applier did not.
    assertFalse(
      ReloadCrashBackstop.isApplierFailure(
        IllegalStateException("user precondition").at(
          frame("com.example.HomeScreenKt\$HomeScreen\$2\$1", "invoke", "HomeScreen.kt", 88),
          frame("androidx.compose.runtime.changelist.Operation\$UpdateNode", "execute", "Operation.kt", 1),
          frame("androidx.compose.ui.node.UiApplier", "onEndChanges", "UiApplier.android.kt", 60),
          frame("androidx.compose.runtime.CompositionImpl", "applyChangesInLocked", "Composition.kt", 1),
        ),
      ),
    )
  }

  @Test fun `a user Modifier Node onReset that throws inside LayoutNode onReuse is NOT an applier failure`() {
    // `LayoutNode.onReuse` calls into user-implemented `Modifier.Node.onReset()`. Two Compose frames
    // sit between, so only the "first non-plumbing frame decides" rule keeps this out.
    assertFalse(
      ReloadCrashBackstop.isApplierFailure(
        NullPointerException("user node state").at(
          frame("com.example.ui.MyMeasureNode", "onReset", "MyMeasureNode.kt", 24),
          frame("androidx.compose.ui.node.NodeChain", "resetState", "NodeChain.kt", 1),
          frame("androidx.compose.ui.node.LayoutNode", "onReuse", "LayoutNode.kt", 1458),
          frame("androidx.compose.ui.node.UiApplier", "reuse", "UiApplier.android.kt", 41),
        ),
      ),
    )
  }

  /**
   * Why "any method on an applier class" is too broad.
   *
   * `UiApplier.onEndChanges()` is `root.owner?.onEndApplyChanges()`, and `AndroidComposeView` drains
   * `endApplyChangesListeners` there: focus, autofill, modifier-local and node attach/detach
   * callbacks. Every frame above them is `androidx.compose.` and therefore transparent to the scan,
   * so an unrestricted applier rule walks straight past a callback failure and blames the reload for
   * it, with no user frame anywhere to stop it. Only mutating methods may match.
   */
  @Test fun `a Compose end-apply listener that throws under UiApplier onEndChanges is NOT an applier failure`() {
    assertFalse(
      ReloadCrashBackstop.isApplierFailure(
        IllegalStateException("focus target not attached").at(
          frame("androidx.compose.ui.focus.FocusOwnerImpl", "clearFocus", "FocusOwnerImpl.kt", 1),
          frame("androidx.compose.ui.platform.AndroidComposeView", "onEndApplyChanges", "AndroidComposeView.android.kt", 1541),
          frame("androidx.compose.ui.node.UiApplier", "onEndChanges", "UiApplier.android.kt", 60),
          frame("androidx.compose.runtime.CompositionImpl", "applyChangesInLocked", "Composition.kt", 1),
        ),
      ),
    )
  }

  @Test fun `Applier apply — which invokes the caller's update block — is NOT a mutation method`() {
    // `Applier.apply(block, value)` runs the `ReusableComposeNode { set(x) { … } }` lambda. Even when
    // the lambda is inlined away and leaves no frame of its own, it must not read as the applier's.
    assertFalse(
      ReloadCrashBackstop.isApplierFailure(
        IllegalStateException("update block").at(
          frame("androidx.compose.runtime.AbstractApplier", "apply", "Applier.kt", 289),
          frame("androidx.compose.runtime.changelist.Operation\$UpdateNode", "execute", "Operation.kt", 1),
        ),
      ),
    )
  }

  @Test fun `the ThrowingApplierStub signal is recognised even though its name does not end in Applier`() {
    // `Applier.kt`'s stub exists only to raise "ChangeList cannot call the Applier when executing
    // pending changes outside of the applier phase", an apply-order failure of the same family. Its
    // own private thrower is the top frame.
    assertTrue(
      ReloadCrashBackstop.isApplierFailure(
        IllegalStateException("ChangeList cannot call the Applier …").at(
          frame("androidx.compose.runtime.ThrowingApplierStub", "throwIllegalOperationException", "Applier.kt", 321),
          frame("androidx.compose.runtime.ThrowingApplierStub", "up", "Applier.kt", 307),
        ),
      ),
    )
  }

  @Test fun `a hostile getMessage cannot delete the finding`() {
    // `ComposePausableCompositionException.getMessage()` can throw. An unguarded read would
    // propagate out of the mapping into `getCaughtLiveEditErrors`'s best-effort catch, which returns
    // an empty list: no log, no latch, no restart.
    val hostile = object : IndexOutOfBoundsException() {
      override val message: String get() = throw IndexOutOfBoundsException("Index 2 must be in 0..1")
    }.at(frame("androidx.compose.ui.node.UiApplier", "insertBottomUp", "UiApplier.android.kt", 29))
    assertTrue(ReloadCrashBackstop.isApplierFailure(hostile))
    val detail = ReloadCrashBackstop.describeApplierFailure(hostile)
    assertTrue("the phase must still be reported: $detail", detail.contains("mutating the UI node tree"))
    assertTrue("and the frame: $detail", detail.contains("UiApplier.insertBottomUp"))
    assertFalse("no fabricated quote: $detail", detail.contains("which reported"))
  }

  // ---- five app-caused families in Compose's source that reach a matching frame ----
  //
  // Compose's `check`/`require` are all `inline` and throw from `InlineClassHelperKt` /
  // `PreconditionsKt`, which are `androidx.compose.` and therefore transparent, so an app-misuse
  // diagnostic Compose raises on the app's behalf arrives with no app frame to stop the scan. Each
  // of these is the app's own bug, needs no reload, and must not force-restart the user. What
  // rejects them is that a node-index desync is an out-of-range index, never a named precondition.
  // Each fixture below keeps its real exception type: that is the assertion.

  @Test fun `S1 — a legacy LocalIndication require under LayoutNode onReuse is NOT ours`() {
    // AbstractClickableNode.onAttach -> onObservedReadsChanged -> requirePrecondition(indication is
    // IndicationNodeFactory). Fires on ordinary LazyColumn item reuse in any app still on the
    // pre-1.7 `Indication` interface. 11 frames deep, all transparent.
    assertFalse(
      ReloadCrashBackstop.isApplierFailure(
        IllegalArgumentException("Indication must implement IndicationNodeFactory").at(
          frame("androidx.compose.foundation.internal.InlineClassHelperKt", "throwIllegalArgumentException", "InlineClassHelper.kt", 30),
          frame("androidx.compose.foundation.AbstractClickableNode\$onObservedReadsChanged\$1", "invoke", "Clickable.kt", 1837),
          frame("androidx.compose.runtime.snapshots.SnapshotStateObserver", "observeReads", "SnapshotStateObserver.kt", 1),
          frame("androidx.compose.ui.node.OwnerSnapshotObserver", "observeReads", "OwnerSnapshotObserver.kt", 1),
          frame("androidx.compose.ui.node.ObserverModifierNodeKt", "observeReads", "ObserverModifierNode.kt", 54),
          frame("androidx.compose.foundation.AbstractClickableNode", "onObservedReadsChanged", "Clickable.kt", 1831),
          frame("androidx.compose.foundation.AbstractClickableNode", "onAttach", "Clickable.kt", 1823),
          frame("androidx.compose.ui.Modifier\$Node", "runAttachLifecycle", "Modifier.kt", 258),
          frame("androidx.compose.ui.node.NodeChain", "runAttachLifecycle", "NodeChain.kt", 281),
          frame("androidx.compose.ui.node.LayoutNode", "onReuse", "LayoutNode.kt", 1477),
          frame("androidx.compose.ui.node.UiApplier", "reuse", "UiApplier.android.kt", 50),
        ),
      ),
    )
  }

  @Test fun `S2 — the disposed-SubcomposeLayout consistency check under LayoutNode onRelease is NOT ours`() {
    // Compose's own message names the app's mistake; latching it would contradict the message we
    // then quote back at the user.
    assertFalse(
      ReloadCrashBackstop.isApplierFailure(
        IllegalArgumentException(
          "Inconsistency between the count of nodes tracked by the state and the children count " +
            "on the SubcomposeLayout. Are you trying to use the state of the disposed SubcomposeLayout?",
        ).at(
          frame("androidx.compose.ui.internal.InlineClassHelperKt", "throwIllegalArgumentException", "InlineClassHelper.kt", 35),
          frame("androidx.compose.ui.layout.LayoutNodeSubcompositionsState", "makeSureStateIsConsistent", "SubcomposeLayout.kt", 850),
          frame("androidx.compose.ui.layout.LayoutNodeSubcompositionsState", "disposeCurrentNodes", "SubcomposeLayout.kt", 845),
          frame("androidx.compose.ui.layout.LayoutNodeSubcompositionsState", "onRelease", "SubcomposeLayout.kt", 579),
          frame("androidx.compose.ui.node.LayoutNode", "onRelease", "LayoutNode.kt", 1504),
          frame("androidx.compose.runtime.internal.RememberEventDispatcher", "dispatchRememberObservers", "RememberEventDispatcher.kt", 228),
          frame("androidx.compose.runtime.CompositionImpl", "applyChangesInLocked", "Composition.kt", 1209),
        ),
      ),
    )
  }

  @Test fun `S3 — LayoutNode insertAt and removeAt preconditions are NOT ours`() {
    assertFalse(
      "\"Cannot insert … it already has a parent\" = an AndroidView reusing a parented View",
      ReloadCrashBackstop.isApplierFailure(
        IllegalStateException("Cannot insert  because it already has a parent").at(
          frame("androidx.compose.ui.internal.InlineClassHelperKt", "throwIllegalStateException", "InlineClassHelper.kt", 25),
          frame("androidx.compose.ui.node.LayoutNode", "insertAt\$ui", "LayoutNode.kt", 297),
          frame("androidx.compose.ui.node.UiApplier", "insertBottomUp", "UiApplier.android.kt", 29),
        ),
      ),
    )
    assertFalse(
      "\"Cannot detach node that is already detached!\" reached from removeAt",
      ReloadCrashBackstop.isApplierFailure(
        IllegalStateException("Cannot detach node that is already detached!").at(
          frame("androidx.compose.ui.internal.InlineClassHelperKt", "throwIllegalStateExceptionForNullCheck", "InlineClassHelper.kt", 40),
          frame("androidx.compose.ui.node.LayoutNode", "detach\$ui", "LayoutNode.kt", 570),
          frame("androidx.compose.ui.node.LayoutNode", "onChildRemoved", "LayoutNode.kt", 373),
          frame("androidx.compose.ui.node.LayoutNode", "removeAt\$ui", "LayoutNode.kt", 348),
          frame("androidx.compose.ui.node.UiApplier", "remove", "UiApplier.android.kt", 33),
        ),
      ),
    )
  }

  @Test fun `S4 — a ModifierNodeElement returning an attached node under onDeactivate is NOT ours`() {
    assertFalse(
      ReloadCrashBackstop.isApplierFailure(
        IllegalStateException(
          "A ModifierNodeElement cannot return an already attached node from create()",
        ).at(
          frame("androidx.compose.ui.internal.InlineClassHelperKt", "throwIllegalStateException", "InlineClassHelper.kt", 25),
          frame("androidx.compose.ui.node.NodeChain", "createAndInsertNodeAsChild", "NodeChain.kt", 570),
          frame("androidx.compose.ui.node.LayoutNode", "resetModifierState", "LayoutNode.kt", 970),
          frame("androidx.compose.ui.node.LayoutNode", "onDeactivate", "LayoutNode.kt", 1493),
        ),
      ),
    )
  }

  @Test fun `S5 — VectorApplier's own error() under insertTopDown is NOT ours`() {
    assertFalse(
      ReloadCrashBackstop.isApplierFailure(
        IllegalStateException("Cannot only insert VNode into Group").at(
          frame("androidx.compose.ui.graphics.vector.VectorApplier", "asGroup", "VectorCompose.kt", 161),
          frame("androidx.compose.ui.graphics.vector.VectorApplier", "insertTopDown", "VectorCompose.kt", 1),
        ),
      ),
    )
  }

  @Test fun `the latent pausable-composition wrapper cannot launder an app exception into ours`() {
    // `PausableComposition.kt` catches `Exception` and rethrows a wrapper with `RecordingApplier.playTo`
    // on top, demoting the app's own frame to the cause and defeating the throw-site rule entirely.
    // Not reachable through `getCurrentErrors()` in 1.11.3, but one Compose refactor away.
    assertFalse(
      ReloadCrashBackstop.isApplierFailure(
        RuntimeException("pausable composition failed", IllegalStateException("user update block")).at(
          frame("androidx.compose.runtime.RecordingApplier", "playTo", "PausableComposition.kt", 480),
          frame("androidx.compose.runtime.PausableCompositionImpl", "apply", "PausableComposition.kt", 588),
        ),
      ),
    )
  }

  // ---- the same shapes, but index-typed, so every rule is pinned independently ----
  //
  // The index gate alone rejects the `IllegalStateException` fixtures above, so they do not pin
  // the throw-site rule, the method whitelists or the HotSwan-frame stop. Those rules are still
  // load-bearing: an app can raise an IndexOutOfBoundsException of its own during the apply phase
  // (`list[i]` in a `SideEffect`, a bad index in an interpreted body), and then only the throw-site
  // rule stands between it and a force-restart.

  @Test fun `an INDEX failure raised by user code during apply is still rejected by the throw-site rule`() {
    assertFalse(
      ReloadCrashBackstop.isApplierFailure(
        IndexOutOfBoundsException("Index 5 out of bounds for length 2").at(
          frame("java.util.ArrayList", "get", "ArrayList.java", 427),
          frame("com.example.HomeScreenKt\$HomeScreen\$2\$1", "invoke", "HomeScreen.kt", 88),
          frame("androidx.compose.runtime.internal.RememberEventDispatcher", "dispatchSideEffects", "RememberEventDispatcher.kt", 250),
          frame("androidx.compose.ui.node.UiApplier", "insertBottomUp", "UiApplier.android.kt", 29),
        ),
      ),
    )
  }

  @Test fun `an INDEX failure from an interpreted user body above the applier is still not ours`() {
    assertFalse(
      ReloadCrashBackstop.isApplierFailure(
        IndexOutOfBoundsException("Index 3 out of bounds for length 1").at(
          frame("com.skydoves.compose.hotswan.interpreter.runtime.StackInterpreter", "step", "StackInterpreter.kt", 1232),
          frame("androidx.compose.ui.node.NodeChain", "resetState", "NodeChain.kt", 215),
          frame("androidx.compose.ui.node.LayoutNode", "onReuse", "LayoutNode.kt", 1477),
          frame("androidx.compose.ui.node.UiApplier", "reuse", "UiApplier.android.kt", 41),
        ),
      ),
    )
  }

  @Test fun `an INDEX failure from an end-apply listener is still not a mutation method`() {
    // `UiApplier.onEndChanges` drains `AndroidComposeView.endApplyChangesListeners`; a focus or
    // autofill listener raising an index failure must not read as the change list's own.
    assertFalse(
      ReloadCrashBackstop.isApplierFailure(
        IndexOutOfBoundsException("Index 2 must be in 0..1").at(
          frame("androidx.compose.ui.focus.FocusOwnerImpl", "clearFocus", "FocusOwnerImpl.kt", 1),
          frame("androidx.compose.ui.platform.AndroidComposeView", "onEndApplyChanges", "AndroidComposeView.android.kt", 1601),
          frame("androidx.compose.ui.node.UiApplier", "onEndChanges", "UiApplier.android.kt", 45),
        ),
      ),
    )
    assertFalse(
      "…and `Applier.apply`, the JVM default method that trampolines into the update block",
      ReloadCrashBackstop.isApplierFailure(
        IndexOutOfBoundsException("Index 9 out of bounds").at(
          frame("androidx.compose.runtime.Applier", "apply", "Applier.kt", 180),
          frame("androidx.compose.runtime.changelist.Operation\$UpdateNode", "execute", "Operation.kt", 566),
        ),
      ),
    )
  }

  @Test fun `an INDEX failure in the MEASURE pass is still not the apply phase`() {
    // The later crash of this same bug runs under Choreographer, not the change list. Catching it to
    // continue is ruled out: the tree is already corrupt.
    assertFalse(
      ReloadCrashBackstop.isApplierFailure(
        IndexOutOfBoundsException("Index 4 out of bounds for length 3").at(
          frame("androidx.compose.ui.node.LayoutNodeLayoutDelegate\$MeasurePassDelegate", "remeasure", "LayoutNodeLayoutDelegate.kt", 477),
          frame("androidx.compose.ui.node.LayoutNode", "remeasure\$ui", "LayoutNode.kt", 1061),
          frame("androidx.compose.ui.node.MeasureAndLayoutDelegate", "remeasureAndRelayoutIfNeeded", "MeasureAndLayoutDelegate.kt", 1),
        ),
      ),
    )
  }

  @Test fun `an ordinary composition-phase user exception is NOT an applier failure`() {
    assertFalse(
      ReloadCrashBackstop.isApplierFailure(
        NullPointerException("user state was null").at(
          frame("com.example.HomeScreenKt", "HomeScreen", "HomeScreen.kt", 42),
          frame("androidx.compose.runtime.internal.ComposableLambdaImpl", "invoke", "ComposableLambda.kt", 131),
        ),
      ),
    )
  }

  @Test fun `an OutOfMemoryError inside the applier is NOT attributed to the reload`() {
    // Growing the child vector allocates. An OOM there is environmental, and "your reload corrupted
    // the node tree" would be a confident wrong claim.
    assertFalse(
      ReloadCrashBackstop.isApplierFailure(
        OutOfMemoryError("Failed to allocate a 16 byte allocation").at(
          frame("androidx.compose.ui.node.LayoutNode", "insertAt\$ui", "LayoutNode.kt", 304),
          frame("androidx.compose.ui.node.UiApplier", "insertBottomUp", "UiApplier.android.kt", 29),
        ),
      ),
    )
  }

  @Test fun `a StackOverflowError whose top frame happens to be the applier is NOT attributed`() {
    // A deep user recursion can overflow at an arbitrary frame; the top frame is not evidence.
    assertFalse(
      ReloadCrashBackstop.isApplierFailure(
        StackOverflowError().at(
          frame("androidx.compose.ui.node.UiApplier", "insertBottomUp", "UiApplier.android.kt", 29),
        ),
      ),
    )
  }

  @Test fun `a LayoutNode frame that is not a structural mutator is NOT an applier failure`() {
    // The measure-time guard (`measure is called on a deactivated node`) is the later crash, not the
    // reload's own apply work, and catching it to continue is ruled out.
    assertFalse(
      ReloadCrashBackstop.isApplierFailure(
        IllegalArgumentException("measure is called on a deactivated node").at(
          frame("androidx.compose.ui.node.LayoutNodeLayoutDelegate\$MeasurePassDelegate", "remeasure", "LayoutNodeLayoutDelegate.kt", 477),
          frame("androidx.compose.ui.node.LayoutNode", "remeasure\$ui", "LayoutNode.kt", 1061),
          frame("androidx.compose.ui.node.MeasureAndLayoutDelegate", "remeasureAndRelayoutIfNeeded", "MeasureAndLayoutDelegate.kt", 1),
        ),
      ),
    )
  }

  @Test fun `a class merely named like an applier outside androidx compose is NOT matched`() {
    assertFalse(
      ReloadCrashBackstop.isApplierFailure(
        IllegalStateException("app bug").at(frame("com.example.render.FastApplier", "insert", "FastApplier.kt", 9)),
      ),
    )
  }

  @Test fun `a null throwable and an empty stack are not applier failures`() {
    assertFalse(ReloadCrashBackstop.isApplierFailure(null))
    assertFalse(ReloadCrashBackstop.isApplierFailure(IllegalStateException("no frames").at()))
  }

  // ─────────────────────────────────────────────────────────────────────────
  //  3. the invariant that keeps the dispatcher out of this: the rule is scoped, not blanket
  // ─────────────────────────────────────────────────────────────────────────

  /**
   * [ReloadCrashBackstop.isReloadAttributable] is also consulted by
   * [InterpreterDispatcher.dispatch], whose response is to degrade the failing slot and keep
   * rendering. This bug's fatal propagates through interpreter frames (an interpreted
   * `Modifier.layout { }` block calling `measurable.measure(...)`), so folding the applier family
   * into the shared predicate would make the dispatcher swallow a fatal error and continue on a tree
   * that is already corrupt. If this test ever fails, that is what happened.
   */
  @Test fun `the applier family is NOT folded into the shared isReloadAttributable predicate`() {
    assertFalse(
      "widening this predicate would make InterpreterDispatcher degrade-and-continue on a corrupt tree",
      ReloadCrashBackstop.isReloadAttributable(insertAtDesync()),
    )
    assertFalse(ReloadCrashBackstop.isReloadAttributable(onReuseOnDetachedNode()))
  }

  // ─────────────────────────────────────────────────────────────────────────
  //  4. the settle seam: what HotSwanV2Server actually reads
  // ─────────────────────────────────────────────────────────────────────────

  @Test fun `the settle mapping flags the captured desync reload-attributable`() {
    val caught = RecomposerInvalidator.toCaughtLiveEditError(FakeErrorInfo(insertAtDesync()))
    assertEquals("java.lang.ArrayIndexOutOfBoundsException", caught.exceptionClass)
    assertTrue(
      "this is the flag the settle path filters on before latching RestartRequired",
      caught.reloadAttributable,
    )
    assertTrue("and it must carry a derived account, not an empty string", caught.detail.isNotBlank())
  }

  @Test fun `the settle mapping leaves a user apply-phase throw unattributed and undescribed`() {
    val caught = RecomposerInvalidator.toCaughtLiveEditError(
      FakeErrorInfo(
        IllegalStateException("user precondition").at(
          frame("com.example.HomeScreenKt\$HomeScreen\$2\$1", "invoke", "HomeScreen.kt", 88),
          frame("androidx.compose.ui.node.UiApplier", "onEndChanges", "UiApplier.android.kt", 60),
        ),
        recoverable = true,
      ),
    )
    assertFalse("a healthy edit must never restart the user's app", caught.reloadAttributable)
    assertEquals("", caught.detail)
    assertTrue("observability is unaffected — the error is still reported", caught.recoverable)
  }

  @Test fun `a stale-callsite failure keeps its own more specific account`() {
    // Both families could match a resolve error raised from inside the applier; the resolve account
    // names the member, so it wins.
    val caught = RecomposerInvalidator.toCaughtLiveEditError(
      FakeErrorInfo(
        NoSuchMethodError("com.example.Theme.getAccent()J").at(
          frame("androidx.compose.ui.node.UiApplier", "insertBottomUp", "UiApplier.android.kt", 29),
        ),
      ),
    )
    assertTrue(caught.reloadAttributable)
    assertTrue(
      "the resolve account must survive: ${caught.detail}",
      caught.detail.contains("could not resolve") && caught.detail.contains("com.example.Theme.getAccent"),
    )
  }

  // ─────────────────────────────────────────────────────────────────────────
  //  5. the restart reason the user reads: derived, never guessed
  // ─────────────────────────────────────────────────────────────────────────

  // ─────────────────────────────────────────────────────────────────────────
  //  6. the demand must survive being reported: peek, never consume
  // ─────────────────────────────────────────────────────────────────────────

  /**
   * The confirm reply reports the latched reason so the push that caused it is the one told. If
   * reporting also cleared it, a pusher that cannot act on the answer (plain `./gradlew` with no IDE
   * attached, a dropped socket) would consume the app's only warning and leave it running on a
   * half-applied node tree with nothing left to fire. The next `handleReload` must still find it.
   */
  @Test fun `reporting the restart demand does not disarm it`() {
    ReloadCrashBackstop.latchCompositionSchemaChange("java.lang.ArrayIndexOutOfBoundsException", "half-applied")
    val first = ReloadCrashBackstop.peekLatchedRestartReason()
    assertTrue("the settle must be able to read it", !first.isNullOrBlank())
    assertEquals("peeking twice must be idempotent", first, ReloadCrashBackstop.peekLatchedRestartReason())
    assertEquals(
      "…and the next handleReload must STILL find it, or the restart never happens",
      first,
      ReloadCrashBackstop.consumeLatchedRestartReason(),
    )
    assertEquals("consuming is what disarms it", null, ReloadCrashBackstop.peekLatchedRestartReason())
  }

  @Test fun `nothing is demanded when nothing latched`() {
    assertEquals(null, ReloadCrashBackstop.peekLatchedRestartReason())
  }

  private fun reasonFor(cause: Throwable): String {
    val caught = RecomposerInvalidator.toCaughtLiveEditError(FakeErrorInfo(cause))
    assertTrue("fixture must be reload-attributable or the settle path never latches", caught.reloadAttributable)
    ReloadCrashBackstop.latchCompositionSchemaChange(caught.exceptionClass, caught.detail)
    return ReloadCrashBackstop.consumeLatchedRestartReason()
      ?: throw AssertionError("the composition path must latch a restart reason")
  }

  @Test fun `the restart reason names the phase, the frame and the VM's own words`() {
    val reason = reasonFor(insertAtDesync())
    assertTrue("what threw: $reason", reason.contains("java.lang.ArrayIndexOutOfBoundsException"))
    assertTrue("the phase is the finding: $reason", reason.contains("mutating the UI node tree"))
    assertTrue(
      "the matched mutation frame must be named: $reason",
      reason.contains("androidx.compose.ui.node.LayoutNode.insertAt"),
    )
    assertTrue(
      "the VM's own message IS the evidence of the desync: $reason",
      reason.contains("dstPos=6 length=-1"),
    )
    assertTrue("why it cannot be salvaged: $reason", reason.contains("half-applied"))
    assertTrue("the actionable remedy survives: $reason", reason.contains("rebuild + reinstall"))
  }

  @Test fun `the restart reason invents no linkage, DI or signature story`() {
    val reason = reasonFor(insertAtDesync())
    assertFalse("no DI guess: $reason", reason.contains("dependency-injection"))
    assertFalse("no signature guess: $reason", reason.contains("signature changed"))
    assertFalse("no lambda-singleton guess: $reason", reason.contains("Compose lambda singleton"))
    assertFalse(
      "the old fixed sentence blamed a linked callsite — wrong for a node-tree desync: $reason",
      reason.contains("callsite that is already linked"),
    )
    assertFalse(
      "and it must not claim the member could not be resolved: $reason",
      reason.contains("could not resolve") || reason.contains("could not determine"),
    )
  }

  @Test fun `the restart reason stays single-line (the IDE marker regex is one line)`() {
    val noisy = ArrayIndexOutOfBoundsException("length=-1\nsecond line\rthird").at(
      frame("androidx.compose.ui.node.UiApplier", "insertBottomUp", "UiApplier.android.kt", 29),
    )
    val reason = reasonFor(noisy)
    assertFalse("a newline would truncate the IDE-side capture: $reason", reason.contains('\n'))
    assertFalse(reason.contains('\r'))
  }

  @Test fun `a message-less applier failure still reports the phase and the frame`() {
    val reason = reasonFor(
      IndexOutOfBoundsException().at(
        frame("androidx.compose.ui.node.LayoutNode", "removeAt\$ui", "LayoutNode.kt", 348),
        frame("androidx.compose.ui.node.UiApplier", "remove", "UiApplier.android.kt", 33),
      ),
    )
    assertTrue("the phase is still stated: $reason", reason.contains("mutating the UI node tree"))
    assertTrue("the frame is still named: $reason", reason.contains("LayoutNode.removeAt"))
    assertTrue("no quoted message is fabricated: $reason", !reason.contains("which reported"))
  }

  @Test fun `the reason names the frame that MATCHED, not merely the first mutation-looking frame`() {
    // `describeApplierFailure` must re-use the classifier's own decision. A separate scan could name
    // a frame that did not decide anything: a second, unverified claim about the same throwable.
    val reason = reasonFor(
      ArrayIndexOutOfBoundsException("length=-1").at(
        frame("java.lang.System", "arraycopy", "System.java", -2),
        frame("androidx.compose.ui.node.LayoutNode", "insertAt\$ui", "LayoutNode.kt", 304),
        frame("androidx.compose.ui.node.UiApplier", "insertBottomUp", "UiApplier.android.kt", 29),
      ),
    )
    assertTrue("the first matching frame decides: $reason", reason.contains("LayoutNode.insertAt"))
    assertFalse("the deeper applier frame must not be named instead: $reason", reason.contains("UiApplier.insertBottomUp"))
  }
}
