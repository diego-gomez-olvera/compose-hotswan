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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember

/**
 * The iOS leg's expression of the twelve-shape parity corpus.
 *
 * `:testbench`'s `ShapeCorpus` carries each shape as before/after Kotlin source, because the desktop and
 * Android legs express an edit by recompiling the fixture. This leg cannot: its reload unit is an
 * `OpStream` installed at a funKey, and `ShapeCorpus`'s own KDoc says so ("each leg expresses it in its
 * own vocabulary (a Kotlin recompile on the JVM legs, a hand-written op-stream on the iOS one)"). So a
 * shape here is a triple:
 *
 *  - `…Base()`: the running composition's compiled body (what is on screen before the reload);
 *  - `…Edited()`: the same source with the edit applied, composed in its own composition that never saw a
 *    reload. This is the oracle, and it is a second composition rather than a written-down expected tree
 *    for the reason `ShapeCorpus` gives: a hand-written expectation is a second implementation of the
 *    fixture and it drifts;
 *  - a stream: what the producer would emit for `…Edited()`'s body.
 *
 * ### Why the streams are hand-written
 *
 * A produced op-stream is not reachable from a `macosArm64` test, for three independent reasons: (1) the
 * producer lives in `interpreter-compiler-pre`, which is neither on this module's compiler-plugin classpath
 * nor shaded into `interpreter-compiler`; (2) production is gated by `emitOpStreamManifest`, an option of
 * the pre plugin id (`reloadAdapterBlanket=true`, which this module does set, only generates the adapter
 * shell an externally supplied stream is installed into, and produces nothing to install); (3) even with
 * both wired, the artifact is a JSON file at `<module>/build/generated/hotswan-v2/op-stream-manifest.json`
 * that is never linked into the test binary, and the JSON-to-`IntArray` step happens in the JVM Gradle
 * daemon (`HotReloadIosTask.buildOpStreamReloadRequest`); there is no JSON reader on the Kotlin/Native side.
 *
 * ### Why every fixture body is a sequence of exit calls
 *
 * An op-stream cannot emit a node; its only way to put something on screen is to invoke a registered
 * compiled `@Composable` by id ([ParityLeaf] / [ParityText] / [ParityCount] / [ParityBox] / [ParityFrame]).
 * The base bodies are written the same way on purpose. If a base emitted `Node(...)` inline while its
 * reload reached the same node through an exit, the two would have different group/slot shapes for a
 * reason that has nothing to do with the edit, and the install-time slot gate would be judging the fixture
 * rather than the reload. Written this way, base and reload differ in exactly what the shape says they
 * differ in.
 */

// ── literal-prop ─────────────────────────────────────────────────────────────────────────────────────

@Composable
fun ParityLiteralPropBase() {
    ParityText("Header", "text", "before")
}

@Composable
fun ParityLiteralPropEdited() {
    ParityText("Header", "text", "after")
}

// ── add-node / remove-node ───────────────────────────────────────────────────────────────────────────

@Composable
fun ParityAddNodeBase() {
    ParityLeaf("A")
}

@Composable
fun ParityAddNodeEdited() {
    ParityLeaf("A")
    ParityLeaf("B")
}

@Composable
fun ParityRemoveNodeBase() {
    ParityLeaf("A")
    ParityLeaf("B")
}

@Composable
fun ParityRemoveNodeEdited() {
    ParityLeaf("A")
}

// ── reorder-keyed ────────────────────────────────────────────────────────────────────────────────────
//
// `[a,b,c,d] -> [c,d,a,b]` moves a block of two: `[a,b,c,d] -> [d,c,b,a]` would prove nothing, because a
// wrong `move` implementation agrees with a right one on it.

/** Non-`const` on purpose: a `const val` would be folded and the loop would lose its collection read. */
val parityReorderBaseOrder: List<String> = listOf("a", "b", "c", "d")

val parityReorderEditedOrder: List<String> = listOf("c", "d", "a", "b")

@Composable
fun ParityReorderKeyedBase() {
    for (label in parityReorderBaseOrder) {
        key(label) { ParityText("Row", "label", label) }
    }
}

@Composable
fun ParityReorderKeyedEdited() {
    for (label in parityReorderEditedOrder) {
        key(label) { ParityText("Row", "label", label) }
    }
}

// ── wrap-node ────────────────────────────────────────────────────────────────────────────────────────

@Composable
fun ParityWrapNodeBase() {
    ParityCount("Text", "v", 1)
}

@Composable
fun ParityWrapNodeEdited() {
    ParityBox { ParityCount("Text", "v", 1) }
}

// ── conditional-branch ───────────────────────────────────────────────────────────────────────────────
//
// The corpus's `conditional-branch` flips an `if/else` through a val in a second file, and `Root.kt` is
// identical between base and edited. That property is the whole shape, and it is preserved here: the two
// bodies below are the same source, reading a val whose value differs.

val parityShowDetailBase: Boolean = false

val parityShowDetailEdited: Boolean = true

@Composable
fun ParityConditionalBranchBase() {
    if (parityShowDetailBase) ParityLeaf("Detail") else ParityLeaf("Summary")
}

@Composable
fun ParityConditionalBranchEdited() {
    if (parityShowDetailEdited) ParityLeaf("Detail") else ParityLeaf("Summary")
}

// ── loop-count ───────────────────────────────────────────────────────────────────────────────────────

val parityLoopCountBase: Int = 2

val parityLoopCountEdited: Int = 3

@Composable
fun ParityLoopCountBase() {
    for (i in 0 until parityLoopCountBase) ParityCount("Item", "i", i)
}

@Composable
fun ParityLoopCountEdited() {
    for (i in 0 until parityLoopCountEdited) ParityCount("Item", "i", i)
}

// ── remember-body ────────────────────────────────────────────────────────────────────────────────────
//
// An edit inside a `remember { }` whose keys did not change. On the desktop and Android legs the delta
// installs 1/1, reports success, and `remember` returns the base image's slot, so the reload succeeds while
// keeping the old value. What this leg does is measured, not assumed.

@Composable
fun ParityRememberBodyBase() {
    val label = remember { "before" }
    ParityText("Text", "label", label)
}

@Composable
fun ParityRememberBodyEdited() {
    val label = remember { "after" }
    ParityText("Text", "label", label)
}

// ── cross-file-val ───────────────────────────────────────────────────────────────────────────────────

val parityTitleBase: String = "before"

val parityTitleEdited: String = "after"

@Composable
fun ParityCrossFileValBase() {
    ParityText("Title", "text", parityTitleBase)
}

@Composable
fun ParityCrossFileValEdited() {
    ParityText("Title", "text", parityTitleEdited)
}

// ── hoisted-lambda-content ───────────────────────────────────────────────────────────────────────────
//
// The edit lives inside a non-capturing `@Composable` lambda handed to a wrapper whose own arguments did
// not move. Compose hoists such a lambda into a `ComposableSingletons` field and passes it with static
// `$changed` bits, so an unchanged wrapper never compares the new singleton to the old one.

@Composable
fun ParityHoistedLambdaBase() {
    ParityFrame { ParityText("Slot", "v", "before") }
}

@Composable
fun ParityHoistedLambdaEdited() {
    ParityFrame { ParityText("Slot", "v", "after") }
}

// ── callee-body ──────────────────────────────────────────────────────────────────────────────────────
//
// The edit is in a callee's body, so the stream is installed at the callee's funKey and the root is never
// touched: the ordinary case, and the control for the rest.

@Composable
fun ParityCalleeBodyBase() {
    ParityBadgeHost()
}

@Composable
fun ParityBadgeHost() {
    ParityCount("Badge", "count", 1)
}

@Composable
fun ParityCalleeBodyEdited() {
    ParityBadgeHostEdited()
}

@Composable
fun ParityBadgeHostEdited() {
    ParityCount("Badge", "count", 2)
}

// ── funKeys ──────────────────────────────────────────────────────────────────────────────────────────
//
// Every subject is a zero-value-param `@Composable`, so its key is `hotswanFunKey(fqName)` with an empty
// signature (the `SCREEN_KEY` rule). The blanket pass (`reloadAdapterBlanket=true` on this test
// compilation) computes the identical key from the lowered IR, which is what makes an install at these
// constants reach these bodies.

private const val PKG = "com.skydoves.compose.hotswan.reload."

val PARITY_LITERAL_PROP_KEY: Int = hotswanFunKey(PKG + "ParityLiteralPropBase")
val PARITY_ADD_NODE_KEY: Int = hotswanFunKey(PKG + "ParityAddNodeBase")
val PARITY_REMOVE_NODE_KEY: Int = hotswanFunKey(PKG + "ParityRemoveNodeBase")
val PARITY_REORDER_KEYED_KEY: Int = hotswanFunKey(PKG + "ParityReorderKeyedBase")
val PARITY_WRAP_NODE_KEY: Int = hotswanFunKey(PKG + "ParityWrapNodeBase")
val PARITY_CONDITIONAL_KEY: Int = hotswanFunKey(PKG + "ParityConditionalBranchBase")
val PARITY_LOOP_COUNT_KEY: Int = hotswanFunKey(PKG + "ParityLoopCountBase")
val PARITY_REMEMBER_BODY_KEY: Int = hotswanFunKey(PKG + "ParityRememberBodyBase")
val PARITY_CROSS_FILE_VAL_KEY: Int = hotswanFunKey(PKG + "ParityCrossFileValBase")
val PARITY_HOISTED_LAMBDA_KEY: Int = hotswanFunKey(PKG + "ParityHoistedLambdaBase")
val PARITY_BADGE_HOST_KEY: Int = hotswanFunKey(PKG + "ParityBadgeHost")

// ── the registered plain-function ids the two val-driven shapes read through ──────────────────────────
//
// A top-level `val` read compiles to a getter call, and the producer encodes such a call as
// `OP_INVOKE_REGISTERED` against an id the app's own generated registrar bound to the app's compiled
// getter. That indirection is the point of those two shapes on this leg: the delta tier ships op-streams
// for `@Composable` bodies and cannot relink the val's own file, so the getter still returns what the
// running image holds. `ParityLegTest` registers these two as a generated registrar would, pointing at the
// base vals, because the base vals are what a running image contains.

val PARITY_SHOW_DETAIL_FN_ID: Int = hotswanFunKey(PKG + "parityShowDetailBase\$get")

val PARITY_TITLE_FN_ID: Int = hotswanFunKey(PKG + "parityTitleBase\$get")
