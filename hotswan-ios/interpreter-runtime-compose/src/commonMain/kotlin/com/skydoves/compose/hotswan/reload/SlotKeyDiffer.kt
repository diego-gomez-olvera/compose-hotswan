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

import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.runtime.tooling.CompositionGroup

/**
 * One Compose group in a [CompositionShape]: the structural fingerprint the reload gate uses to
 * detect silent slot corruption.
 *
 * An interpreted body that is one slot off does not throw; it silently corrupts the composition.
 * The gate (see `HotSwanBlocks.install` and `finishReloadGate`) captures the compiled baseline's
 * shape on first composition and compares the reloaded body's shape after the reload settles,
 * reverting on a mismatch. The shape is read from Compose's tooling API
 * (`Composer.compositionData`), which is available on Kotlin/Native.
 *
 * Slot counts are captured as well as group keys, because `remember {}` writes a slot without
 * opening a group. Slot value types ([ownSlotTypes]) are captured too, so a same-count retype (a
 * `String` where the baseline held a `MutableState`) is caught. Slot values are not captured, and a
 * reorder of two slots of the same type is undetectable.
 */
data class GroupShape(
    /** The group key: a compiler-generated `Int`, or an object key if `key(...)` was used. */
    val key: Any,
    /** The number of this group's own slots (`remember`ed values and change-tracked params). */
    val ownSlots: Int,
    /**
     * Each own slot's value type (`simpleName`, or `null` for a `null` slot), in slot order.
     * Diverges on a same-count retype even when [ownSlots] matches.
     */
    val ownSlotTypes: List<String?>,
    /** Slots in this group and its descendants (`CompositionGroup.slotsSize`). */
    val subtreeSlots: Int,
    /** Child groups, in composition order. */
    val children: List<GroupShape>,
) {
    /** This group with slot value types stripped: the count-only fingerprint. */
    fun countsOnly(): GroupShape =
        copy(ownSlotTypes = emptyList(), children = children.map { it.countsOnly() })
}

/** The whole composition's group and slot structure: a forest of top-level [GroupShape]s. */
data class CompositionShape(val roots: List<GroupShape>) {
    /** This shape with slot value types stripped: what a count-only differ would compare. */
    fun countsOnly(): CompositionShape = CompositionShape(roots.map { it.countsOnly() })

    /**
     * Each root group's own-slot type sequence: what the live gate compares (see
     * [ownSlotsAlignWith]).
     *
     * The gate ignores child groups. Groups are keyed, so a reload that adds a composable call or
     * invokes a content lambda changes the group tree safely through ordinary recomposition. Slots
     * written directly into a group are positional and unkeyed: one extra `remember` shifts every
     * later read, and that corruption lands in the reloaded composable's own restart group.
     *
     * Known gaps, both in the safe direction (a missed detection, never a wrong revert):
     *  1. Only each root's own slots are compared, so a misaligned `remember` inside a group the
     *     interpreted body opens itself (a conditional arm, a loop body) is not seen. Comparing
     *     every matched group would revert correct reloads, because a callee's change-tracking slot
     *     types legitimately change when a nullable argument becomes non-null.
     *  2. An interpreted body that nests a child one group deeper than the compiled body loses that
     *     child's state without tripping this comparison. Nothing at runtime can see this, so any
     *     construct that opens groups must be checked at compile time against the real Compose
     *     lowering (as `ParamContentRealCompositionTest` and `OpStreamProducer.realizeLoopGroups`
     *     do).
     */
    fun ownSlotSignature(): List<List<String?>> = roots.map { it.ownSlotTypes }

    /**
     * Whether this reloaded shape's slot usage aligns with [baseline]'s: per root, the reloaded
     * signature must be a prefix of the baseline's.
     *
     * A body reads its group's slots in order. If the reloaded slot at index k differs in type from
     * the baseline's, the reloaded `remember` at k receives the baseline's value (wrong state, or a
     * `ClassCastException` at the point of use), so every index the reloaded body occupies must
     * match. Baseline slots past the reloaded body's extent are never read and stay intact for a
     * later revert.
     *
     * Prefix rather than equality because the Compose compiler adds slots the interpreter does not
     * write: lambdas in argument position become `remember(captures) { ... }` or
     * `rememberComposableLambda(...)`, while the interpreter's lambda and content ops are
     * composer-neutral, and the op-stream producer runs before Compose lowering and cannot count
     * them. These slots usually sit at the end of the body's own slots (a trailing
     * `Foo(onClick = { … }) { … }`), so equality would revert nearly every such reload. The exact
     * count per lambda is not modelled because it differs between JVM and Kotlin/Native for
     * capture-free plain lambdas, and a wrong count would turn a safe prefix into a misalignment.
     *
     * Still refused: an extra slot (the reloaded run is longer than the baseline's), and any
     * displaced or retyped slot within the reloaded extent, including a `remember` shifted onto a
     * memoized lambda's slot. Accepted: a reloaded body that omits a slot the source owns at the
     * very tail of the group; nothing is displaced, but that slot's state is not carried over.
     *
     * Both shapes must have the same number of roots; the caller treats a differing count as
     * inconclusive, and this returns `false` for it.
     */
    fun ownSlotsAlignWith(baseline: CompositionShape): Boolean {
        val reloaded = ownSlotSignature()
        val original = baseline.ownSlotSignature()
        if (reloaded.size != original.size) return false
        for (r in reloaded.indices) {
            val mine = reloaded[r]
            val theirs = original[r]
            if (mine.size > theirs.size) return false // invented slots the compiled source does not have
            for (k in mine.indices) if (mine[k] != theirs[k]) return false // displaced or retyped
        }
        return true
    }

    /**
     * The own-slot index at which this reloaded shape stops being a prefix of [baseline]'s, or `-1`
     * when [ownSlotsAlignWith] holds. Reported on the revert's log line and in the next reload
     * reply, because it is what makes a revert actionable. A retyped read reports its index; an
     * invented slot reports the first index past the baseline's extent. Roots are scanned in
     * composition order.
     */
    fun firstOwnSlotDivergence(baseline: CompositionShape): Int {
        val reloaded = ownSlotSignature()
        val original = baseline.ownSlotSignature()
        for (r in reloaded.indices) {
            val mine = reloaded[r]
            val theirs = original.getOrNull(r) ?: return 0 // a root the baseline does not have
            for (k in mine.indices) {
                if (k >= theirs.size) return k // a slot the compiled source does not own
                if (mine[k] != theirs[k]) return k // a displaced or retyped read
            }
        }
        return -1
    }

    /**
     * Whether this reloaded body wrote every slot from its first divergence on, so a kept
     * shape-moved reload can stay as it is instead of having its group reset.
     *
     * By the time the gate runs, Compose has already reconciled the slot run to the reloaded body's
     * shape: overwritten slots go through `Operation.UpdateValue` (which forgets or releases the
     * old value), slots past the body's extent are trimmed, and slots past the baseline's extent
     * are appended. The edit is already on screen, and a reset would only discard state.
     *
     * The unsafe case is an index at or after the first divergence whose type is the same on both
     * sides: `Composer.cache` returns a non-empty slot unchanged, so the new body may have adopted
     * the old value. This returns `true` only when every index from the first divergence to the end
     * of the shorter run differs in type. Comparing `simpleName`s is conservative here: a name
     * collision can only route to a reset, never to a false "safe".
     *
     * `RememberObserver` is not tested directly because the tooling API exposes remembered
     * observers wrapped in an internal `RememberObserverHolder`, whose name is already in
     * [GroupShape.ownSlotTypes].
     */
    fun writesEverySlotItDiverges(baseline: CompositionShape): Boolean {
        val reloaded = ownSlotSignature()
        val original = baseline.ownSlotSignature()
        if (reloaded.size != original.size) return false // inconclusive, never claim safety on it
        for (r in reloaded.indices) {
            val mine = reloaded[r]
            val theirs = original[r]
            val from = (0 until minOf(mine.size, theirs.size)).firstOrNull { mine[it] != theirs[it] }
                ?: continue // no divergence inside the overlap, nothing to adopt
            for (k in from until minOf(mine.size, theirs.size)) {
                if (mine[k] == theirs[k]) return false // re-converged: may be adopted
            }
        }
        return true
    }

    /**
     * Whether the restored compiled body would read a slot this reloaded shape rewrote, that is,
     * whether putting the compiled body back is not enough to undo the reload.
     *
     * Slots are overwritten in place, so no revert can restore an old value:
     *  - A divergence inside the baseline's extent means the compiled body would read a foreign
     *    value at that index and throw in the baseline, which has no containment (a process abort
     *    on Kotlin/Native). A revert there must also discard the group's composed state (see
     *    `HotSwanBlocks.revertToBaseline`), which is why the gate keeps such a reload instead
     *    (`HotSwanBlocks.keepShapeMovedBody`) when Compose holds no caught error.
     *  - A divergence past the baseline's extent (one `remember` too many) leaves every slot the
     *    baseline reads intact, so restoring the block is a complete restoration that keeps state.
     *
     * Scans roots like [firstOwnSlotDivergence]; always `false` when [ownSlotsAlignWith] holds.
     *
     * Types are compared by `simpleName`, so two classes sharing a simple name compare equal.
     * `qualifiedName` would close that, but [GroupShape.ownSlotTypes] is also the rendered value
     * many tests pin; a separate qualified list used only by the comparisons would be the way to
     * add it.
     */
    fun displacesBaselineSlots(baseline: CompositionShape): Boolean {
        val reloaded = ownSlotSignature()
        val original = baseline.ownSlotSignature()
        if (reloaded.size != original.size) return false // inconclusive; never reverted on
        for (r in reloaded.indices) {
            val mine = reloaded[r]
            val theirs = original[r]
            for (k in 0 until minOf(mine.size, theirs.size)) if (mine[k] != theirs[k]) return true
        }
        return false
    }

    /**
     * A one-line-per-root diff against [baseline] for the `HOTSWAN_DIAG` tracer and assertion
     * messages: the root, the first diverging index (`-1` when one is a prefix of the other) and
     * both sequences. Only called when a divergence is reported.
     */
    fun renderOwnSlotDiff(baseline: CompositionShape): List<String> {
        val reloaded = ownSlotSignature()
        val original = baseline.ownSlotSignature()
        val rootCount = maxOf(reloaded.size, original.size)
        return (0 until rootCount).map { r ->
            val mine = reloaded.getOrNull(r) ?: emptyList()
            val theirs = original.getOrNull(r) ?: emptyList()
            val divergeAt = (0 until minOf(mine.size, theirs.size)).firstOrNull { mine[it] != theirs[it] } ?: -1
            "root=$r/$rootCount divergeAt=$divergeAt baselineLen=${theirs.size} reloadedLen=${mine.size} " +
                "baseline=${theirs.joinToString(",") { it ?: "?" }} " +
                "reloaded=${mine.joinToString(",") { it ?: "?" }}"
        }
    }

    /** A human-readable tree dump for assertion diagnostics. */
    fun render(): String {
        val sb = StringBuilder()
        fun go(g: GroupShape, indent: String) {
            sb.append(indent)
                .append("key=").append(g.key)
                .append(" ownSlots=").append(g.ownSlots)
                .append(" ownSlotTypes=").append(g.ownSlotTypes)
                .append(" subtreeSlots=").append(g.subtreeSlots)
                .append('\n')
            g.children.forEach { go(it, "$indent  ") }
        }
        roots.forEach { go(it, "") }
        return sb.toString()
    }
}

/**
 * Captures the [CompositionShape] of a composition from its [CompositionData] (from
 * `currentComposer.compositionData`). Call after the recomposer has settled, when the slot table is
 * closed; the traversal is a single synchronous pass.
 */
object SlotKeyDiffer {
    fun capture(data: CompositionData): CompositionShape =
        CompositionShape(data.compositionGroups.map { it.toShape() })

    /**
     * The gate's capture, scoped to one reloadable composable's own restart groups.
     *
     * [capture] fingerprints the whole composition, which is right for a hermetic differ test but
     * wrong for a live gate: between the baseline and reloaded captures, an animation, a data load
     * or a new list row can change groups elsewhere, and a whole-composition comparison would
     * revert a faithful reload (pinned by `GateScopeTest`). Scoping also makes the capture much
     * cheaper.
     *
     * The adapter shell hands the interpreted block to a `ComposableLambda` built with the
     * composable's function key, whose `invoke` opens `startRestartGroup(key)`, so every group with
     * `key == groupKey` is one live instance of the reloaded composable. Matching subtrees are
     * collected in composition order without descending past a match.
     *
     * Returns an empty shape when the composable is not composed; callers must treat that as
     * "nothing to compare", never as a match.
     */
    fun captureForKey(data: CompositionData, groupKey: Int): CompositionShape {
        val roots = ArrayList<GroupShape>()
        fun walk(groups: Iterable<CompositionGroup>) {
            for (group in groups) {
                if (group.key == groupKey) roots.add(group.toShape()) else walk(group.compositionGroups)
            }
        }
        walk(data.compositionGroups)
        return CompositionShape(roots)
    }

    private fun CompositionGroup.toShape(): GroupShape {
        // One pass over the group's own slots gives both the count and each slot's type.
        val slots = data.toList()
        return GroupShape(
            key = key,
            ownSlots = slots.size,
            ownSlotTypes = slots.map { slot -> slot?.let { it::class.simpleName } },
            subtreeSlots = slotsSize,
            children = compositionGroups.map { it.toShape() },
        )
    }
}
