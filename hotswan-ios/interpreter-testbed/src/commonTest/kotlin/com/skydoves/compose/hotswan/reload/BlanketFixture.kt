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
@file:OptIn(InternalComposeApi::class)

package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.internal.rememberComposableLambda
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember

/**
 * Blanket-mode fixtures (compiled in the interpreter-testbed test compilation under
 * `reloadAdapterBlanket=true`).
 *
 * The test compilation is the isolation boundary: `main` stays marker-gated (so the hand-written protos
 * `Greeting`, `ReloadableGreeting`, `GreetingV3`, ... keep their var-swap and hand-adapter shapes),
 * while these fixtures, the only top-level `@Composable`s in commonTest, get blanket-instrumented. That
 * covers blanket targeting (an unmarked plain composable is auto-transformed and reloads) and proto
 * exclusion (a composable already carrying a hand-written adapter is left native, not double-wrapped)
 * without colliding with the marker-gated protos. `BlanketAdapterTest` drives them.
 */

// ── Targeting subject: a plain unmarked @Composable ──────────────────────────────────────────────────────

/** funKey for [BlanketGreeting]: same rule as `GREETINGV4_KEY` (fqName + value-param type signature). */
val BLANKET_GREETING_KEY: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.BlanketGreeting", "com.skydoves.compose.hotswan.reload.Sink")

/**
 * A plain `@Composable` with a normal `remember` body: no `@Reloadable` marker, no hand-written adapter.
 * Under `reloadAdapterBlanket=true` the `ReloadableAdapterInjector` auto-transforms it into the
 * registry-driven reloadable shape (identical to what `GreetingV4` gets under the marker). `Sink` is
 * unstable, so the composable is non-skippable and the outer body re-runs on the root nudge that drives
 * the reload.
 */
@Composable
fun BlanketGreeting(sink: Sink) {
    val counter = remember { mutableStateOf(0) }
    sink.counter = counter
    sink.text = "Hello ${counter.value}"
}

// ── Op-33 real-composition subjects: the compiled `content()` ground truth and its interpreted twin ──────
//
// `OP_INVOKE_PARAM_CONTENT` opens no caller-side group, on the reasoning that
// `ComposableLambdaImpl.invoke` opens its own `startRestartGroup`. That is a claim about what the real
// Compose lowering emits for `content()`, so a golden op-stream test cannot check it (it compares our
// output to our own expectation). These two fixtures let `ParamContentRealCompositionTest` check it
// against the real lowering, in a real composition.
//
// They are a matched pair: the same parameter list (so the blanket pass gives both the identical adapter
// shell) and the same content-lambda instance (so their child group keys coincide), differing only in the
// body. [CompiledContentWrapper] calls `content()` and is compiled by the real Compose plugin (the ground
// truth); [ReloadedContentWrapper] has an empty body and is driven to `content()` by the op-33 stream.
// Comparing their slot-table shapes isolates the group/slot footprint of the interpreted op versus the
// compiled call it replaces.

/** Per-composition invocation counter for [sharedContent], the behavioural evidence that the reload ran. */
var sharedContentInvocations: Int = 0
    private set

/**
 * The content lambda both wrappers are handed. A top-level `val` on purpose: Compose lowers it to one
 * `composableLambdaInstance` with one fixed key, so the two wrappers receive the same
 * `ComposableLambdaImpl` and their captured subtrees are comparable (two lambda expressions at two call
 * sites would be memoized under two different source-derived keys and could never compare equal). It
 * `remember`s a slot so a mis-shaped invoke shows up in the slot dimension, not only the group dimension.
 */
val sharedContent: @Composable () -> Unit = {
    val marker = remember { mutableStateOf(0) }
    sharedContentInvocations++
    marker.value
}

/** Resets [sharedContentInvocations] between tests (the counter is a top-level var). */
fun resetSharedContentInvocations() {
    sharedContentInvocations = 0
}

/**
 * funKey for [CompiledContentWrapper]. The `@Composable () -> Unit` param is lowered by Compose to
 * `Function2<Composer, Int, Unit>` before the hotswan pass sees it, so the signature element is
 * `kotlin.Function2` (`FunKey.composableFunKeyString` renders each param's `type.classFqName`).
 */
val COMPILED_CONTENT_WRAPPER_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.CompiledContentWrapper",
    "com.skydoves.compose.hotswan.reload.Sink",
    "kotlin.Function2",
)

/** funKey for [ReloadedContentWrapper]: same param signature, different fqName. */
val RELOADED_CONTENT_WRAPPER_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.ReloadedContentWrapper",
    "com.skydoves.compose.hotswan.reload.Sink",
    "kotlin.Function2",
)

/**
 * Ground truth: a wrapper whose body is exactly `content()`, compiled by the real Compose plugin. Its
 * slot-table shape is what an op-33 reload must reproduce. `sink` is present only to match
 * [ReloadedContentWrapper]'s signature (and to keep the composable non-skippable).
 */
@Composable
fun CompiledContentWrapper(sink: Sink, content: @Composable () -> Unit) {
    sink.text = "compiled"
    content()
}

/**
 * The subject: signature-identical to [CompiledContentWrapper] but with an empty body, so its compiled
 * baseline does not invoke the content. Installing `[OP_INVOKE_PARAM_CONTENT, 1]` at
 * [RELOADED_CONTENT_WRAPPER_KEY] is then the only thing that can make the content compose, which keeps
 * the comparison non-vacuous: the pre-reload shape differs from the ground truth, and the post-reload
 * shape must match it.
 */
@Composable
fun ReloadedContentWrapper(sink: Sink, content: @Composable () -> Unit) {
}

// ── Exclusion subject: a composable that already carries a hand-written adapter ──────────────────────────

/**
 * The hand-adapter's own registry key, a fixed constant distinct from the fqName-derived key the blanket
 * pass would use (asserted in the test). Installing at this key reloads the intact hand-adapter;
 * installing at the fqName key must do nothing (blanket did not wrap it at that key).
 */
const val HANDWRITTEN_EXPLICIT_KEY: Int = 0x7A5D

/** The hand-adapter's compiled baseline (lowered shape), a stable singleton; renders "Hand \<counter>". */
val handWrittenBaseline: (Any?, Composer, Int) -> Any? = { p1, c, _ ->
    val sink = p1 as Sink
    val existing = c.rememberedValue()
    @Suppress("UNCHECKED_CAST")
    val counter =
        if (existing === Composer.Empty) {
            mutableStateOf(0).also { c.updateRememberedValue(it) }
        } else {
            existing as MutableState<Int>
        }
    sink.counter = counter
    sink.text = "Hand ${counter.value}"
}

/**
 * A `@Composable` that already contains a hand-written registry adapter (`HotSwanBlocks.blockFor` +
 * `rememberComposableLambda`, exactly `GreetingV3`'s shape). Under blanket the injector must skip it (its
 * `bodyReferencesAdapterRuntime` guard detects the adapter-runtime calls); wrapping it again would nest
 * one `composableLambda` inside another. Installing at its fqName key is a no-op (nothing subscribed
 * there), while installing at [HANDWRITTEN_EXPLICIT_KEY] reloads it via its own adapter.
 */
@Composable
fun HandWrittenAdapterGreeting(sink: Sink) {
    val block = HotSwanBlocks.blockFor(HANDWRITTEN_EXPLICIT_KEY, handWrittenBaseline)
    rememberComposableLambda(HANDWRITTEN_EXPLICIT_KEY, tracked = true, block)(sink, currentComposer, 0)
}
