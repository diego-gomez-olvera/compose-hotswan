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

/**
 * One shape's reloadable triple: the running body, the edited body (the oracle), and the op-stream a
 * producer would emit for the edited body.
 *
 * @param note an extra sentence prepended to a non-`applied` verdict's detail, naming a mechanism the
 *   verdict alone would mis-read. Used only by the two val-driven shapes, whose reload is refused before
 *   anything is installed.
 */
class ParityRun(
    val key: Int,
    val base: @Composable () -> Unit,
    val edited: @Composable () -> Unit,
    /** The stream a producer emits for the edited body. */
    val stream: OpStream,
    /**
     * The stream a producer emits for the base body, supplied only by a shape whose edit does not touch
     * any `@Composable` body, and then equal to [stream] by construction.
     *
     * Its presence tells the leg "this edit produces no delta for this key", and the leg checks that
     * premise before acting on it: the two streams are compared structurally, and a shape whose streams
     * turn out to differ is reported [Verdict.ERROR] rather than graded; a fixture that claims an unchanged
     * body and does not have one would otherwise manufacture a refusal out of nothing.
     */
    val baseStream: OpStream? = null,
    val note: String? = null,
    /**
     * A bound that rides an applied verdict: one line, printed in the matrix's per-leg Detail section
     * beside the `applied` symbol.
     *
     * [note] explains a cell that is not applied; this explains a cell that is. `applied` is the cell a
     * reader stops reading at, and a shape whose mechanism has a known boundary would otherwise publish it
     * nowhere: `remember-body` is carried on the first install only for a factory that declares a
     * constant, and a reader who takes the green cell to mean "iOS carries every `remember{}` edit on the
     * first push" would be misled.
     *
     * Must be a single line: the matrix renders `detail.lineSequence().first()` for a Detail entry.
     */
    val appliedBound: String? = null,
)

/** A corpus row. [run] is null for a shape this leg does not attempt; then [absentReason] must say why. */
class ParityShape(val id: String, val run: ParityRun?, val absentReason: String = "")

/**
 * The corpus, as the iOS leg expresses it. [SHAPE_IDS] is the join key with `:testbench`'s
 * `ShapeCorpus.IDS` and must stay character-identical and in the same order: the matrix takes its row set
 * from the corpus, so an id that drifts here reads as a missing cell there rather than as an error.
 */
object ParityLeg {

    const val LEG: String = "ios"

    /** A stable, arbitrary group key for the interpreted `key(item) { … }`; any distinct constant works. */
    private const val ROW_MOVABLE_GROUP_KEY: Int = 0x50A1

    /** The two distinct branch keys op 29 needs; distinctness is what makes a condition flip slot-correct. */
    private const val IF_THEN_KEY: Int = 0x50B1
    private const val IF_ELSE_KEY: Int = 0x50B2

    val SHAPES: List<ParityShape> = listOf(
        ParityShape(
            "literal-prop",
            ParityRun(
                key = PARITY_LITERAL_PROP_KEY,
                base = { ParityLiteralPropBase() },
                edited = { ParityLiteralPropEdited() },
                stream = OpStream(
                    intArrayOf(OP_INVOKE_COMPOSABLE, PARITY_TEXT_ID, 3, 0, 1, 2),
                    arrayOf("Header", "text", "after"),
                ),
            ),
        ),
        ParityShape(
            "add-node",
            ParityRun(
                key = PARITY_ADD_NODE_KEY,
                base = { ParityAddNodeBase() },
                edited = { ParityAddNodeEdited() },
                stream = OpStream(
                    intArrayOf(
                        OP_INVOKE_COMPOSABLE, PARITY_LEAF_ID, 1, 0,
                        OP_INVOKE_COMPOSABLE, PARITY_LEAF_ID, 1, 1,
                    ),
                    arrayOf("A", "B"),
                ),
            ),
        ),
        ParityShape(
            "remove-node",
            ParityRun(
                key = PARITY_REMOVE_NODE_KEY,
                base = { ParityRemoveNodeBase() },
                edited = { ParityRemoveNodeEdited() },
                stream = OpStream(
                    intArrayOf(OP_INVOKE_COMPOSABLE, PARITY_LEAF_ID, 1, 0),
                    arrayOf("A"),
                ),
            ),
        ),
        ParityShape(
            "reorder-keyed",
            ParityRun(
                key = PARITY_REORDER_KEYED_KEY,
                base = { ParityReorderKeyedBase() },
                edited = { ParityReorderKeyedEdited() },
                // `[a,b,c,d] -> [c,d,a,b]`: build the new order, then loop it with a movable group per item
                // (op 31/32, the only construct that gives item rather than positional identity, i.e. the
                // lowered form of `key(label) { … }`). `OP_FOREACH_NO_GROUP` because nothing follows the loop
                // inside the same group, which is when Compose materialises no loop group either.
                stream = OpStream(
                    intArrayOf(
                        OP_LOAD_CONST, 0,
                        OP_LOAD_CONST, 1,
                        OP_LOAD_CONST, 2,
                        OP_LOAD_CONST, 3,
                        OP_BUILD_LIST, 4,
                        OP_FOREACH, OP_FOREACH_NO_GROUP, 4, 0, -1,
                    ),
                    arrayOf(
                        "c", "d", "a", "b",
                        OpStream(
                            intArrayOf(
                                OP_LOAD_LOCAL, 0,
                                OP_START_MOVABLE_GROUP, ROW_MOVABLE_GROUP_KEY,
                                OP_LOAD_CONST, 0,
                                OP_LOAD_CONST, 1,
                                OP_LOAD_LOCAL, 0,
                                OP_INVOKE_COMPOSABLE_STACK, PARITY_TEXT_ID, 3,
                                OP_END_MOVABLE_GROUP,
                            ),
                            arrayOf("Row", "label"),
                        ),
                    ),
                ),
            ),
        ),
        ParityShape(
            "wrap-node",
            ParityRun(
                key = PARITY_WRAP_NODE_KEY,
                base = { ParityWrapNodeBase() },
                edited = { ParityWrapNodeEdited() },
                stream = OpStream(
                    intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, PARITY_BOX_ID, 0),
                    arrayOf(
                        OpStream(
                            intArrayOf(OP_INVOKE_COMPOSABLE, PARITY_COUNT_ID, 3, 0, 1, 2),
                            arrayOf("Text", "v", 1),
                        ),
                    ),
                ),
            ),
        ),
        ParityShape(
            "conditional-branch",
            ParityRun(
                key = PARITY_CONDITIONAL_KEY,
                base = { ParityConditionalBranchBase() },
                edited = { ParityConditionalBranchEdited() },
                // In this fixture the composable's own source is identical before and after (only the val
                // in the other file moved), so one stream serves as both: read the val through its compiled
                // getter (op 13 against a registrar-bound id), then branch.
                stream = conditionalBranchStream(),
                // Same stream for both, which is the premise the leg checks (see [ParityRun.baseStream]).
                baseStream = conditionalBranchStream(),
                note = VAL_EDIT_NOTE,
            ),
        ),
        ParityShape(
            "loop-count",
            ParityRun(
                key = PARITY_LOOP_COUNT_KEY,
                base = { ParityLoopCountBase() },
                edited = { ParityLoopCountEdited() },
                stream = OpStream(
                    intArrayOf(
                        OP_LOAD_CONST, 0,
                        OP_LOAD_CONST, 1,
                        OP_LOAD_CONST, 2,
                        OP_BUILD_LIST, 3,
                        OP_FOREACH, OP_FOREACH_NO_GROUP, 3, 0, -1,
                    ),
                    arrayOf(
                        0, 1, 2,
                        OpStream(
                            intArrayOf(
                                OP_LOAD_CONST, 0,
                                OP_LOAD_CONST, 1,
                                OP_LOAD_LOCAL, 0,
                                OP_INVOKE_COMPOSABLE_STACK, PARITY_COUNT_ID, 3,
                            ),
                            arrayOf("Item", "i"),
                        ),
                    ),
                ),
            ),
        ),
        ParityShape(
            "remember-body",
            ParityRun(
                key = PARITY_REMEMBER_BODY_KEY,
                base = { ParityRememberBodyBase() },
                edited = { ParityRememberBodyEdited() },
                // Op 46 pushes the edited factory `{ "after" }` as a plain nested stream, op 34 performs the
                // low-level remember with it. This is a first install, so the stream diff arms nothing; what
                // carries the edit is the declared-constant slot check (see the note below).
                stream = rememberBodyStream("after"),
                note = FIRST_INSTALL_REINIT_NOTE,
                appliedBound = REMEMBER_FIRST_INSTALL_BOUND,
            ),
        ),
        ParityShape(
            "rename-composable",
            null,
            "not expressible on this leg: an op-stream delta is a SET of (funKey -> stream) installs, and " +
                "there is no `the delta no longer declares this key` event for the runtime to observe. A " +
                "rename produces a stream for the NEW key that nothing is composed under, and leaves the " +
                "OLD key's compiled body untouched — so the leg would be measuring an install into a void, " +
                "not the all-or-nothing refusal the JVM legs measure. Reported ABSENT rather than REFUSED " +
                "on purpose: a `refused` cell claims the leg looked at this edit and declined it",
        ),
        ParityShape(
            "cross-file-val",
            ParityRun(
                key = PARITY_CROSS_FILE_VAL_KEY,
                base = { ParityCrossFileValBase() },
                edited = { ParityCrossFileValEdited() },
                stream = crossFileValStream(),
                baseStream = crossFileValStream(),
                note = VAL_EDIT_NOTE,
            ),
        ),
        ParityShape(
            "hoisted-lambda-content",
            ParityRun(
                key = PARITY_HOISTED_LAMBDA_KEY,
                base = { ParityHoistedLambdaBase() },
                edited = { ParityHoistedLambdaEdited() },
                stream = OpStream(
                    intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, PARITY_FRAME_ID, 0),
                    arrayOf(
                        OpStream(
                            intArrayOf(OP_INVOKE_COMPOSABLE, PARITY_TEXT_ID, 3, 0, 1, 2),
                            arrayOf("Slot", "v", "after"),
                        ),
                    ),
                ),
            ),
        ),
        ParityShape(
            "callee-body",
            ParityRun(
                // The stream goes to the callee's key; the root is never touched. That is the whole shape.
                key = PARITY_BADGE_HOST_KEY,
                base = { ParityCalleeBodyBase() },
                edited = { ParityCalleeBodyEdited() },
                stream = OpStream(
                    intArrayOf(OP_INVOKE_COMPOSABLE, PARITY_COUNT_ID, 3, 0, 1, 2),
                    arrayOf("Badge", "count", 2),
                ),
            ),
        ),
    )

    /**
     * The `remember-body` body as a stream, parameterised by the factory's literal so the leg and
     * [ParityRememberReinitTest] install the same shape and differ only where the shape says they differ.
     * `ops` are identical across values, which is [RememberFactoryReinit]'s precondition for looking at the
     * consts, so a caller cannot accidentally construct two streams the re-init diff would decline to
     * compare.
     */
    fun rememberBodyStream(factoryValue: String): OpStream = OpStream(
        intArrayOf(
            OP_PUSH_PLAIN_LAMBDA0, 0, 0,
            OP_REMEMBER_VALUE_SLOT, 0,
            OP_LOAD_CONST, 1,
            OP_LOAD_CONST, 2,
            OP_LOAD_LOCAL, 0,
            OP_INVOKE_COMPOSABLE_STACK, PARITY_TEXT_ID, 3,
        ),
        arrayOf(
            OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_RETURN_VALUE), arrayOf(factoryValue)),
            "Text",
            "label",
        ),
    )

    /** `if (showDetail) Leaf("Detail") else Leaf("Summary")`, read through the val's compiled getter. */
    private fun conditionalBranchStream(): OpStream = OpStream(
        intArrayOf(
            OP_INVOKE_REGISTERED, PARITY_SHOW_DETAIL_FN_ID, 0,
            OP_IF, IF_THEN_KEY, 0, IF_ELSE_KEY, 1,
        ),
        arrayOf(
            OpStream(intArrayOf(OP_INVOKE_COMPOSABLE, PARITY_LEAF_ID, 1, 0), arrayOf("Detail")),
            OpStream(intArrayOf(OP_INVOKE_COMPOSABLE, PARITY_LEAF_ID, 1, 0), arrayOf("Summary")),
        ),
    )

    /** `Text("Title", "text", title)`, with `title` read through the val's compiled getter. */
    private fun crossFileValStream(): OpStream = OpStream(
        intArrayOf(
            OP_LOAD_CONST, 0,
            OP_LOAD_CONST, 1,
            OP_INVOKE_REGISTERED, PARITY_TITLE_FN_ID, 0,
            OP_INVOKE_COMPOSABLE_STACK, PARITY_TEXT_ID, 3,
        ),
        arrayOf("Title", "text"),
    )

    /**
     * Structural equality for two op-streams. `OpStream` is a plain class, so `==` is identity and would
     * answer "different" for two streams built from the same source, which is the question here.
     *
     * Recurses into nested sub-streams (a content lambda, a conditional branch, a loop body, a remember
     * factory) because that is where a body edit usually lands: a shape whose only difference sits three
     * levels down inside a branch must not read as "no delta".
     */
    fun sameStream(a: OpStream, b: OpStream): Boolean {
        if (!a.ops.contentEquals(b.ops)) return false
        if (a.consts.size != b.consts.size) return false
        for (i in a.consts.indices) {
            val x = a.consts[i]
            val y = b.consts[i]
            val equal = when {
                x is OpStream && y is OpStream -> sameStream(x, y)
                x is OpStream || y is OpStream -> false
                else -> x == y
            }
            if (!equal) return false
        }
        return true
    }

    val SHAPE_IDS: List<String> = SHAPES.map { it.id }

    /**
     * The join key, written out literally: `:testbench`'s `ShapeCorpus.IDS`, transcribed in corpus order.
     *
     * It duplicates a list that already exists, and has to: the two builds cannot import each other, and
     * the matrix takes its row set from the corpus, so an id that drifts here does not fail anywhere, it
     * silently prints as a cell this leg "did not report". Deriving this from [SHAPES] would make the check
     * tautological (deleting a whole shape from [SHAPES] would leave the suite green); pinning the literal
     * keeps the leg from quietly shrinking the table.
     */
    val CORPUS_IDS: List<String> = listOf(
        "literal-prop",
        "add-node",
        "remove-node",
        "reorder-keyed",
        "wrap-node",
        "conditional-branch",
        "loop-count",
        "remember-body",
        "rename-composable",
        "cross-file-val",
        "hoisted-lambda-content",
        "callee-body",
    )

    init {
        require(SHAPE_IDS.distinct().size == SHAPE_IDS.size) { "duplicate shape id on the ios leg" }
        require(SHAPES.all { it.run != null || it.absentReason.isNotBlank() }) {
            "a shape this leg does not attempt must say why — an unexplained ABSENT is a hole nobody can act on"
        }
    }
}

/**
 * The sentence the two val-driven shapes carry. Both edits live in a non-`@Composable` top-level `val`,
 * which the host's fast-reload gate refuses, so the leg falls back to the full reload. The note names that
 * gate, because the verdict alone would read as a defect of this leg.
 */
private const val VAL_EDIT_NOTE: String =
    "the only changed declaration is a non-@Composable top-level val. The host refuses the whole fast " +
        "path for exactly this case: `fastReloadGate` marks any CHANGED top-level declaration that is not " +
        "a covered-and-adapted composable as offending (`key !in reloadable` => `allowed = false`), and a " +
        "val can never be one; the gate's own comment calls this the silent-stale safety gate and names " +
        "`val edit` as the case it exists for. So nothing reaches the device and the leg falls back to the " +
        "full reload, which does carry the edit. NOT CHECKED HERE: that gate is JVM code in the root " +
        "build (interpreter-compiler-gradle/.../HotReloadIosTask.kt) which a Kotlin/Native leg cannot " +
        "execute. Here the reading composable's op-stream is IDENTICAL before and after and the val's " +
        "value is not in the stream at all. That is " +
        "TRUE OF THIS FIXTURE and FALSE OF THE PRODUCT — the streams here are identical because " +
        "`crossFileValStream()` supplies one instance as both `stream` and `baseStream`, whereas the " +
        "shipped producer folds a same-MODULE top-level val (the gate is the module, not the file) into " +
        "the reader's const pool, so the real streams differ and the reader's fingerprint moves. Pinned " +
        "on the JVM side by OpStreamProducerCrossFileValGoldenTest. The REFUSAL comes from the gate " +
        "above, not from the stream"

/**
 * The bound the `applied` `remember-body` cell carries (see [ParityRun.appliedBound]). One line, and it
 * names the test that pins each half so a reader can check rather than trust.
 */
private const val REMEMBER_FIRST_INSTALL_BOUND: String =
    "BOUND: carried on the FIRST install only where the factory DECLARES a constant " +
        "(`remember { <literal> }`), which the runtime can check against the live slot without a " +
        "predecessor (RememberFactoryReinit.armChecked; kill switch HOTSWAN_REMEMBER_SLOT_CHECK=0). A " +
        "factory that COMPUTES its value has no predecessor on a first install and still lands stale " +
        "until the second push, and `remember { mutableStateOf(<const>) }` is excluded on purpose " +
        "(re-seeding it would discard live user state). Both halves are pinned: " +
        "RememberDeclaredConstSlotCheckTest (repair + residual) and ParityRememberReinitTest (the " +
        "stream diff)."

/**
 * The sentence `remember-body` carries. The iOS runtime's answer to "a `remember {}` initialiser changed"
 * is [RememberFactoryReinit] (the iOS half of Android's `changedCacheOrdinals`), reached here through
 * `HotSwanBlocks.install`, the same call the device path makes. Its stream diff has nothing to compare on
 * a first install, whose predecessor is compiled Kotlin/Native code rather than a stream, so a first push
 * carries the edit only through the declared-constant slot check; `ParityRememberReinitTest` covers the
 * second-install half.
 */
private const val FIRST_INSTALL_REINIT_NOTE: String =
    "iOS derives `which remember{} initialiser moved` by diffing the incoming op-stream against the one " +
        "previously installed for this key (RememberFactoryReinit, the stated iOS half of Android's " +
        "changedCacheOrdinals). A one-edit cycle is the FIRST install for the key, whose predecessor is " +
        "compiled machine code rather than a stream, so THAT diff has nothing to compare. This shape is " +
        "carried anyway, by the second arm: `remember { <literal> }` lowers to a two-op factory whose " +
        "product is a compile-time constant, so the stream itself states what the slot must hold and the " +
        "runtime compares the live slot against it (RememberFactoryReinit.armChecked, kill switch " +
        "HOTSWAN_REMEMBER_SLOT_CHECK=0). A cell that is NOT applied therefore means the second arm " +
        "declined too — the residual is a factory that COMPUTES rather than declares, which still lands " +
        "stale on the first push of a session and correct on every push after it " +
        "(RememberDeclaredConstSlotCheckTest pins both halves)"
