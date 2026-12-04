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
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.currentComposer

/**
 * Fixtures for the content-lambda group-context measurement (`ContentGroupContextRealCompositionTest`).
 *
 * The producer's `realizeLoopGroups` rests on one premise, "a content sub-stream is its own group
 * context", and therefore marks a loop that is last inside a content lambda `LOOP_GROUP_NONE`. That
 * premise is about the runtime, not the compiler: it holds only if the path an interpreted content
 * sub-stream takes (`OP_INVOKE_COMPOSABLE_CONTENT`, then the compiler-generated exit invoker, then the
 * callee's `content()` param) opens a Compose group of its own the way a compiled `@Composable` lambda
 * argument does.
 *
 * These fixtures are matched pairs (same signature, so the blanket adapter gives each the identical
 * shell, and the same content) differing only in who writes the body:
 *  - `Compiled…Host` bodies are lowered by the real Compose plugin (ground truth).
 *  - `Reloaded…Host` bodies are empty and driven by an op-stream, so anything that appears under their
 *    root group was put there by the interpreter.
 *
 * Everything the bodies need arrives through a `CompositionLocal` rather than a value parameter, for two
 * reasons: the interpreted twin reaches them with `OP_CONSUME_COMPOSITION_LOCAL` (`LoopOpsTest`'s
 * idiom), and every host keeps the same one-parameter signature, so a funKey never has to encode a
 * generic type.
 */

/** The text the single-`Label` pair renders inside the callee's content. */
val contentGroupLabelLocal = compositionLocalOf { "x" }

/** The list the loop pair iterates. */
val contentGroupItemsLocal = compositionLocalOf { emptyList<String>() }

/** Bumped once per mutation step so every row re-executes and the row record is complete (see `LoopRowRecorder`). */
val contentGroupEpochLocal = compositionLocalOf { 0 }

/** Runtime ids the interpreted twins consume these locals by (`OP_CONSUME_COMPOSITION_LOCAL`). */
const val CONTENT_GROUP_LABEL_LOCAL_ID: Int = 0x2101
const val CONTENT_GROUP_ITEMS_LOCAL_ID: Int = 0x2102
const val CONTENT_GROUP_EPOCH_LOCAL_ID: Int = 0x2103

// ── Pair 1: a single leaf inside a non-inline callee's content ───────────────────────────────────────────

val COMPILED_CONTAINER_HOST_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.CompiledContainerHost",
    "com.skydoves.compose.hotswan.reload.Sink",
)

val RELOADED_CONTAINER_HOST_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.ReloadedContainerHost",
    "com.skydoves.compose.hotswan.reload.Sink",
)

/**
 * Ground truth: `Container { Label(text) }` compiled by the real Compose plugin. The content lambda is a
 * `@Composable` lambda argument, so `ComposerLambdaMemoization` gives it a `ComposableLambdaImpl` whose
 * `invoke` opens `startRestartGroup(<lambda key>)`: the group context the producer's premise names.
 */
@Composable
fun CompiledContainerHost(sink: Sink) {
    sink.text = "compiled"
    Container { Label(contentGroupLabelLocal.current) }
}

/** The subject: signature-identical, empty body; driven to the same shape by an op-6 stream. */
@Suppress("UNUSED_PARAMETER")
@Composable
fun ReloadedContainerHost(sink: Sink) {
}

// ── Pair 1b: the scoped-content twin (op 18), the opcode real layouts take ─────────────────────────────────

val COMPILED_SCOPED_HOST_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.CompiledScopedHost",
    "com.skydoves.compose.hotswan.reload.Sink",
)

val RELOADED_SCOPED_HOST_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.ReloadedScopedHost",
    "com.skydoves.compose.hotswan.reload.Sink",
)

/**
 * Ground truth for the receiver-scoped shape. `Column`/`Row`/`Box` all take
 * `@Composable <Scope>.() -> Unit`, so `OP_INVOKE_COMPOSABLE_CONTENT_SCOPED` (op 18), not op 6, is the
 * opcode a real layout's content goes through. Compose memoizes the lambda into a `ComposableLambdaImpl`
 * exactly as it does an unscoped one, so this pair asks whether the interpreted op-18 path loses the same
 * group level op 6 does.
 */
@Composable
fun CompiledScopedHost(sink: Sink) {
    sink.text = "compiled"
    ScopedFrame { Label(contentGroupLabelLocal.current) }
}

/** The subject: empty body; driven to the same shape by an op-18 stream. */
@Suppress("UNUSED_PARAMETER")
@Composable
fun ReloadedScopedHost(sink: Sink) {
}

// ── Pair 1c: a leaf exit, where the `$changed` word is the only thing under measurement ──────────────────

val COMPILED_LEAF_HOST_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.CompiledLeafHost",
    "com.skydoves.compose.hotswan.reload.Sink",
)

val RELOADED_LEAF_HOST_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.ReloadedLeafHost",
    "com.skydoves.compose.hotswan.reload.Sink",
)

/**
 * Ground truth with no content lambda anywhere. The content pairs above answer a question about group
 * nesting; this one isolates the `$changed` word, which every interpreted call into compiled code passes
 * and which decides whether the callee computes (and therefore stores) its own `$dirty` bits. A single
 * `Label(text)`: whatever own slots `Label`'s group holds here is what an interpreted
 * `OP_INVOKE_COMPOSABLE_STACK` at the same callee must also produce.
 */
@Composable
fun CompiledLeafHost(sink: Sink) {
    sink.text = "compiled"
    Label(contentGroupLabelLocal.current)
}

/** The subject: empty body; driven to the same single `Label` call by an op-2 stream. */
@Suppress("UNUSED_PARAMETER")
@Composable
fun ReloadedLeafHost(sink: Sink) {
}

// ── Pair 1d: is the `$changed` word the interpreter passes even read? ────────────────────────────────────

/**
 * `ParamState.Different` for the first value parameter, in Compose's `$changed` encoding: the compiler
 * packs 3 bits per parameter starting at bit 1 (`bits shl (slot * 3 + 1)`), and `Different` is `0b010`, so
 * slot 0 is `0b0100`. It is the value a caller passes to say "this argument changed, do not compare it
 * yourself", which is the answer `Container`'s prologue computes for an interpreter-built content lambda,
 * since the interpreter constructs a fresh instance on every run.
 *
 * `ComposableThunkInjector.buildComposableCall` bakes this literal into the lowered call for a threaded
 * content slot. It is written out independently here, so the probe below checks the compiler's arithmetic
 * against a second source rather than against itself.
 */
const val CONTENT_PARAM_DIFFERENT_BITS: Int = 0b0100

/** A content lambda that emits nothing; the callee's own slots are what is under measurement. */
private val emptyContent: (Composer, Int) -> Unit = { _, _ -> }

val CHANGED_WORD_PROBE_HOST_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.ChangedWordProbeHost",
    "com.skydoves.compose.hotswan.reload.Sink",
)

/**
 * Separates "the invoker bakes the word" from "the word is right". It calls the compiler-generated
 * `Container` exit invoker twice from one composition, once with the `$changed` word the interpreter
 * passes (`0`) and once with [CONTENT_PARAM_DIFFERENT_BITS], so a test can compare the two resulting
 * `Container` groups against each other and against the compiled control. The only difference between
 * the two sibling `Container` groups is the word the caller supplied.
 *
 * The two come out identical because the invoker ignores its own `changed` parameter and bakes a
 * literal; which literal it bakes is read off the comparison against the compiled control.
 *
 * Calling the invoker straight from a `@Composable` body is legitimate and is what the interpreter does:
 * the invoker is an ordinary function value that drives the composer explicitly.
 */
@Composable
fun ChangedWordProbeHost(sink: Sink) {
    sink.text = "compiled"
    val invoker = HotSwanExitRegistry.lookupContent(CONTAINER_ID)!!
    invoker(emptyArray(), emptyContent, currentComposer, 0)
    invoker(emptyArray(), emptyContent, currentComposer, CONTENT_PARAM_DIFFERENT_BITS)
}

// ── Pair 2: a loop last inside a non-inline callee's content (the producer's `LOOP_GROUP_NONE` shape) ─────

val COMPILED_LOOP_CONTENT_HOST_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.CompiledLoopContentHost",
    "com.skydoves.compose.hotswan.reload.Sink",
)

val RELOADED_LOOP_CONTENT_HOST_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.ReloadedLoopContentHost",
    "com.skydoves.compose.hotswan.reload.Sink",
)

/**
 * Ground truth for the loop shape: `ComposeSlotShapeOracleTest`'s `LoopInContent` on a real Kotlin/Native
 * composition, a `forEach` that is the only statement of a non-inline callee's content lambda. The JVM
 * oracle finds zero loop groups here; this fixture is what the interpreted twin's group tree is compared to.
 */
@Composable
fun CompiledLoopContentHost(sink: Sink) {
    sink.text = "compiled"
    Container {
        val epoch = contentGroupEpochLocal.current
        contentGroupItemsLocal.current.forEach { LoopRow(it, epoch) }
    }
}

/** The subject: empty body; driven by an op-6 stream whose content sub-stream ends in an `OP_FOREACH`. */
@Suppress("UNUSED_PARAMETER")
@Composable
fun ReloadedLoopContentHost(sink: Sink) {
}

// ── Pair 3: the same loop, but the callee writes an own slot after `content()` ────────────────────────────

val RELOADED_TRAILING_LOOP_HOST_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.ReloadedTrailingLoopHost",
    "com.skydoves.compose.hotswan.reload.Sink",
)

/**
 * The subject for the displacement question: empty body, driven into [TrailingContainer], whose own
 * `remember` sits behind the children. Growing the interpreted loop then asks the question that decides
 * `realizeLoopGroups`: does a variable-length run at the end of a content sub-stream displace what
 * follows it in the callee's group?
 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun ReloadedTrailingLoopHost(sink: Sink) {
}
