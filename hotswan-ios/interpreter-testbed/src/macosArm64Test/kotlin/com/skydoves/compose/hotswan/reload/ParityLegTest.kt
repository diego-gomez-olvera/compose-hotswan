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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * The iOS leg of the parity matrix.
 *
 * One shape, one cycle:
 *
 * ```
 * truth : a fresh composition of …Edited(), which never saw a reload   → the tree a reload must reach
 * run   : a fresh composition of …Base()  → install the stream → settle → the tree it actually reached
 * ```
 *
 * and the verdict comes from [Classify], whose branch order is the JVM `Classify.of`'s. Everything the leg
 * measures is a fact about the shipping runtime: `HotSwanBlocks.install`'s admission, the post-settle slot
 * gate's verdict, and the tree the interpreted body actually emitted through the real Compose runtime.
 *
 * ### Why this test can see a wrong reload
 *
 * Other tests in this module compose into `TestHarness.kt`'s `NoOpApplier`, whose every override is
 * empty, and assert on a side channel (`Sink.text`, `LabelRecorder.lastText`, an invocation count). Those
 * say what a fixture recorded. A reload that installs, runs, records the right string and emits the wrong
 * tree passes all of them. [TreeApplier] is the missing instrument, and this test uses it.
 *
 * ### What this leg's install path skips
 *
 * A harness that omits a product phase reports a working product as broken. So here is every phase the
 * shipped device push performs (`HotSwanIosSocketServer` -> `OpStreamReloadHandler.handleFrame` -> `handle`)
 * against what this leg performs, in wire order:
 *
 *  1. Frame decode (`OpStreamReloadCodec.decodeRequest`). Skipped: the leg builds [OpStream] objects
 *     in-process. It therefore cannot see a codec defect, and a const type the wire cannot carry would pass
 *     here and fail on a device.
 *  2. Provenance ledger (`IosReloadStatsRecorder.recordPush`). Skipped. Diagnostic only.
 *  3. Wire-protocol skew guard (`refuseIfWireProtocolSkewed`). Skipped. Refuses a whole push.
 *  4. Image-identity guard (`refuseIfNotThisImage`: `expectedImageId` + port-file ownership). Skipped.
 *     Refuses a whole push.
 *  5. The one-shot revert latch (`IosReloadHealthRecorder.consumeLatchedRevertReason`). Skipped, and it is
 *     the one omission that changes a reading: on a device, the push after a reverted one is answered
 *     `RestartRequired` and installs nothing. This leg installs unconditionally, so every cell here is the
 *     "clean previous push" case.
 *  6. The compose-thread hop and ObjC throw containment (`dispatch_sync(main)`). Structurally absent (the
 *     leg is already single-threaded on the composition), but the containment it protects lives inside
 *     `HotSwanBlocks.install` itself, which is exercised.
 *  7. `HotSwanBlocks.install`. Exercised, and it is the same call the device makes (`handle` invokes the
 *     injected `OpStreamInstaller`, which is `HotSwanBlocks.install`). Everything inside it runs here:
 *     `validateOpStream`, the exit / compositionLocal / getter / function / value-exit / lambda / setter id
 *     gates, `armRememberFactoryReinit` and `commitBlock` (store-once baseline capture, the copy-on-write
 *     CAS, the gate arm, the crash-backstop window, the per-key generation bump, the stats ledger).
 *  8. The post-settle slot gate (`finishReloadGate`). Exercised, self-driving off `recordComposition`, and
 *     its verdict is printed per shape so an unarmed gate is distinguishable from an accepting one.
 *  9. Rejection drain (`IosReloadRejectionRecorder`). Exercised for the per-key reason.
 * 10. The reply and the host's interpretation of it. Skipped, and this matters most for reading the
 *     matrix: the device answers `Ok`/`Failed`/`RestartRequired`, and the host maps the last two onto the
 *     full reload, which relinks the real framework and therefore carries edits no op-stream can. A cell
 *     here reports what the delta tier did, never what the user finally sees.
 * 11. The producer and the host's stream selection (`includeFunKeys`, the fast-reload gate, the manifest).
 *     Skipped: a produced op-stream is not reachable from a Kotlin/Native test, so the streams are
 *     hand-written (see `ParityShapeFixtures`).
 * 12. The other two tiers, entirely. The `0x0F` LITERAL_PATCH channel (the IDE's no-recompile literal fast
 *     path, `Interpreter.applyLiteralPatch`) and the native delta tier (`HotSwanBlocks.installNative` from a
 *     `dlopen`'d relinked image), plus warm restart. This leg is the interpreted op-stream tier only.
 *
 * ### Anti-vacuity
 *
 * Three guards, because "the tree matched" is worthless if nothing was measured:
 *  1. every attempted shape asserts `baseTree != truthTree`: a shape whose base already renders the edit
 *     would score `applied` no matter what the reload did;
 *  2. no shape may come back [Verdict.ERROR]: an errored cell is a broken fixture, not a finding;
 *  3. the report must carry a line for all twelve corpus ids, in corpus order.
 */
class ParityLegTest {

    @BeforeTest
    fun setUp() {
        resetRuntime()
        registerParityExits()
    }

    @AfterTest
    fun tearDown() {
        resetRuntime()
    }

    /**
     * Runs the corpus, writes `parity-leg.tsv`, and prints it. The report is the deliverable; the
     * assertions below keep it honest.
     */
    @Test
    fun iosLegRunsTheShapeCorpusAndEmitsALegReport() {
        val outcomes = ArrayList<ShapeOutcome>()
        val corpusStarted = TimeSource.Monotonic.markNow()
        for (shape in ParityLeg.SHAPES) outcomes.add(runShape(shape))
        val corpusTook = corpusStarted.elapsedNow()

        val report = LegReport(ParityLeg.LEG, outcomes)
        val rendered = report.render()
        // Printed because the per-shape `millis` column is legitimately 0 and a reader has no other way to
        // tell that apart from a broken timer: the whole corpus is a few dozen tiny headless compositions
        // with no I/O, and one cycle really is sub-millisecond here.
        println("---- hotswan parity leg (${ParityLeg.LEG}) — corpus ran in $corpusTook ----")
        println(rendered)
        val path = ParityReportWriter.write(report)
        println(
            if (path != null) {
                "---- wrote $path ----"
            } else {
                "---- ${ParityReportWriter.OUT_DIR_ENV} unset: the report was NOT written to disk " +
                    "(printed above only) ----"
            },
        )

        assertEquals(
            ParityLeg.CORPUS_IDS,
            outcomes.map { it.shapeId },
            "the report must carry a line for every id in `:testbench`'s ShapeCorpus, in corpus order — " +
                "a leg that omits a shape leaves a hole the matrix cannot tell from a shape the corpus " +
                "does not contain, and an id that drifts by one character prints as a cell nobody reported",
        )
        val errored = outcomes.filter { it.verdict == Verdict.ERROR }
        assertTrue(
            errored.isEmpty(),
            "a cell may be applied, refused, wrong or absent — never ERROR, which means the FIXTURE " +
                "broke and the cell says nothing about the product:\n" +
                errored.joinToString("\n") { it.toString() },
        )
        // The empty-delta contract: a shape whose edit touches no @Composable body installs nothing, so it
        // is a refusal (the leg declined and the user pays a full leg). Grading such a cell on its tree
        // would print `WRONG`, a silent defect, exactly where the product has a dedicated gate refusing to
        // be silent (`fastReloadGate`). A false WRONG is the most harmful cell this matrix can emit, so the
        // invariant is asserted rather than left to the fixtures.
        for (shape in ParityLeg.SHAPES) {
            if (shape.run?.baseStream == null) continue
            val cell = outcomes.first { it.shapeId == shape.id }
            assertEquals(
                Verdict.REFUSED,
                cell.verdict,
                "shape `${shape.id}` produces no delta for its key, so nothing is installed and the only " +
                    "honest verdict is REFUSED: $cell",
            )
        }
        assertTrue(
            outcomes.none { it.verdict != Verdict.APPLIED && it.detail.isBlank() },
            "every non-applied cell must name WHY, or two `refused` cells cannot be told apart:\n" +
                outcomes.filter { it.verdict != Verdict.APPLIED && it.detail.isBlank() },
        )
        // ...and a shape that declares a bound must publish it on its applied cell. `remember-body` is
        // carried on a first install only for a factory that declares a constant; a green cell with that
        // bound missing would read as the whole shape being covered. Deleting the `appliedBound` arm of
        // `annotate` turns this red.
        for (shape in ParityLeg.SHAPES) {
            val bound = shape.run?.appliedBound ?: continue
            val cell = outcomes.first { it.shapeId == shape.id }
            if (cell.verdict != Verdict.APPLIED) continue
            assertEquals(
                bound,
                cell.detail,
                "shape `${shape.id}` is applied and declares a bound, which must reach the report " +
                    "verbatim — the matrix prints it beside the green cell",
            )
        }
    }

    /**
     * The anti-vacuity gate, as its own test. For every shape the leg attempts, a from-scratch boot of the
     * edit must differ from a from-scratch boot of the base. Without this the matrix could go green on
     * fixtures that encode no edit at all: `Classify` compares the post-reload tree with the truth tree,
     * and if the base already equals the truth then doing nothing scores `applied`.
     */
    @Test
    fun everyAttemptedShapeEncodesAnEditItsBaseDoesNotAlreadyRender() {
        for (shape in ParityLeg.SHAPES) {
            val run = shape.run ?: continue
            val baseTree = compose(run.base)
            val truthTree = compose(run.edited)
            assertNotEquals(
                baseTree,
                truthTree,
                "shape `${shape.id}`: the base fixture already renders what the edit renders, so this " +
                    "cell would score `applied` without any reload happening.\nbase:\n$baseTree",
            )
        }
    }

    /**
     * The cross-build contract. The two builds meet through this file and nothing else: the JVM
     * `ParityMatrix` reads it with `ShapeOutcome.parse`, which splits on TAB, takes field 1 as a `Verdict`
     * name and maps U+2424 back to a newline. Each of those is a byte-level agreement between two source
     * trees that cannot import each other, so it is asserted literally. The multi-line, tab-carrying detail
     * is the case that actually breaks: a raw newline in a detail would silently split one outcome into two
     * unparseable records.
     */
    @Test
    fun theRenderedReportIsExactlyTheFormatTheJvmMatrixParses() {
        val rendered = LegReport(
            "ios",
            listOf(
                ShapeOutcome("literal-prop", Verdict.APPLIED, "", 12),
                ShapeOutcome("remember-body", Verdict.WRONG, "line one\tafter a tab\nline two", 7),
            ),
        ).render()

        val lines = rendered.lines().filter { it.isNotBlank() }
        assertEquals(4, lines.size, "header + leg + one line per outcome")
        assertEquals("# hotswan parity leg report", lines[0])
        assertEquals("leg\tios", lines[1])
        assertEquals("literal-prop\tAPPLIED\t12\t", lines[2])
        assertEquals("remember-body\tWRONG\t7\tline one after a tab\u2424line two", lines[3])
        assertTrue(
            lines.drop(2).all { it.split("\t").size == 4 },
            "every outcome record must have exactly four tab-separated fields",
        )
    }

    /**
     * The empty-delta premise is checked, not assumed. [ParityLeg.sameStream] is what stands between "this
     * edit produces no stream for this key" and a manufactured refusal, so it has to see a difference
     * wherever a body edit can put one, including several levels down inside a branch, where most of them
     * land.
     */
    @Test
    fun theEmptyDeltaComparatorSeesADifferenceWhereverABodyEditCanPutOne() {
        assertTrue(
            ParityLeg.sameStream(nested("Detail"), nested("Detail")),
            "two streams built from the same source must compare equal — `OpStream` has identity equality, " +
                "which is exactly why this comparator exists",
        )
        assertFalse(
            ParityLeg.sameStream(nested("Detail"), nested("Banner")),
            "a const three levels down inside a branch is still a body edit",
        )
        assertFalse(
            ParityLeg.sameStream(
                OpStream(intArrayOf(OP_INVOKE_COMPOSABLE, PARITY_LEAF_ID, 1, 0), arrayOf("A")),
                OpStream(intArrayOf(OP_INVOKE_COMPOSABLE, PARITY_LEAF_ID, 1, 0), arrayOf("B")),
            ),
            "a top-level const move is a body edit",
        )
        assertFalse(
            ParityLeg.sameStream(
                OpStream(intArrayOf(OP_INVOKE_COMPOSABLE, PARITY_LEAF_ID, 1, 0), arrayOf("A")),
                OpStream(
                    intArrayOf(
                        OP_INVOKE_COMPOSABLE, PARITY_LEAF_ID, 1, 0,
                        OP_INVOKE_COMPOSABLE, PARITY_LEAF_ID, 1, 0,
                    ),
                    arrayOf("A"),
                ),
            ),
            "an added call is a body edit",
        )
    }

    /**
     * Negative control: a cell really can be graded `WRONG`, on an iOS-only mechanism.
     *
     * The other assertions in this file guard against a false wrong (the empty-delta contract, the
     * misdescribed-fixture error, the applied-bound pin). All of them make the matrix harder to alarm, and
     * none of them shows it can alarm at all; an instrument only ever shown not to over-report is
     * indistinguishable from one whose alarm is disconnected.
     *
     * So: an honest fixture (the base body really is `…Base()`, the edit really is `…Edited()`) whose
     * stream installs successfully and renders something that is neither. The mechanism under test is
     * iOS-only by construction: a `funKey → OpStream` install into `HotSwanBlocks`, interpreted by the
     * Kotlin/Native op-stream interpreter inside a real Compose composition.
     *
     * The cell must come back `WRONG` with a diff, not `APPLIED` (the install succeeded, so a leg that
     * graded on the install count alone would call this green, the silent stale this matrix exists to
     * catch) and not `REFUSED` (nothing declined it).
     */
    @Test
    fun aStreamThatInstallsButRendersTheWrongTreeIsGradedWrong() {
        val silentlyWrong = ParityShape(
            "literal-prop",
            ParityRun(
                key = PARITY_LITERAL_PROP_KEY,
                base = { ParityLiteralPropBase() },
                edited = { ParityLiteralPropEdited() },
                // Installs cleanly at the right funKey and renders a third value, neither the base's
                // "before" nor the edit's "after". This is what an interpreter defect looks like from the
                // outside: `installedCount` says 1/1 and the screen is wrong.
                stream = OpStream(
                    intArrayOf(OP_INVOKE_COMPOSABLE, PARITY_TEXT_ID, 3, 0, 1, 2),
                    arrayOf("Header", "text", "neither-before-nor-after"),
                ),
            ),
        )
        val outcome = runShape(silentlyWrong)
        assertEquals(
            Verdict.WRONG,
            outcome.verdict,
            "the install SUCCEEDED and the tree is not the edit — grading this anything but WRONG means " +
                "the matrix cannot report an iOS-only defect at all: $outcome",
        )
        assertTrue(
            outcome.detail.contains("reported success, but the composition is not the edit"),
            "a WRONG must say what it means, or a reader cannot act on it: ${outcome.detail}",
        )
        assertTrue(
            outcome.detail.contains("neither-before-nor-after"),
            "…and must carry the DIFF, so the reader sees what the reload actually left on screen: " +
                outcome.detail,
        )
    }

    /**
     * A fixture that misdescribes its own shape must be loud. `baseStream` is a claim ("this edit changes no
     * `@Composable` body") and the leg acts on it by installing nothing. Taken on trust, any shape could be
     * turned into a comfortable `REFUSED` by attaching a `baseStream` to it. So a mismatch is
     * [Verdict.ERROR]: a broken fixture, never a verdict about the product.
     */
    @Test
    fun aShapeThatMisdescribesItsEditIsAnErrorNotAManufacturedRefusal() {
        val lying = ParityShape(
            "literal-prop",
            ParityRun(
                key = PARITY_LITERAL_PROP_KEY,
                base = { ParityLiteralPropBase() },
                edited = { ParityLiteralPropEdited() },
                stream = OpStream(
                    intArrayOf(OP_INVOKE_COMPOSABLE, PARITY_TEXT_ID, 3, 0, 1, 2),
                    arrayOf("Header", "text", "after"),
                ),
                // The misdescription: the base body produces a different stream.
                baseStream = OpStream(
                    intArrayOf(OP_INVOKE_COMPOSABLE, PARITY_TEXT_ID, 3, 0, 1, 2),
                    arrayOf("Header", "text", "before"),
                ),
            ),
        )
        val outcome = runShape(lying)
        assertEquals(Verdict.ERROR, outcome.verdict, "a misdescribed shape must not be graded: $outcome")
        assertTrue(
            outcome.detail.contains("NOT identical"),
            "the error must name what was wrong with the fixture: ${outcome.detail}",
        )
    }

    private fun nested(leaf: String): OpStream = OpStream(
        intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, PARITY_FRAME_ID, 0),
        arrayOf(
            OpStream(
                intArrayOf(OP_INVOKE_REGISTERED, PARITY_TITLE_FN_ID, 0, OP_POP, OP_INVOKE_COMPOSABLE, PARITY_LEAF_ID, 1, 0),
                arrayOf(leaf),
            ),
        ),
    )

    // ── the cycle ────────────────────────────────────────────────────────────────────────────────────

    private fun runShape(shape: ParityShape): ShapeOutcome {
        val run = shape.run ?: return ShapeOutcome(shape.id, Verdict.ABSENT, shape.absentReason, 0)
        val started = TimeSource.Monotonic.markNow()
        return try {
            resetRuntime()
            registerParityExits()
            val truth = compose(run.edited)
            val facts = reloadCycle(shape.id, run)
            annotate(Classify.of(shape.id, truth, facts, started.elapsedNow().inWholeMilliseconds), run)
        } catch (t: Throwable) {
            ShapeOutcome(
                shape.id,
                Verdict.ERROR,
                ((t::class.simpleName ?: "Throwable") + ": " + (t.message ?: ""))
                    .lineSequence().first(),
                started.elapsedNow().inWholeMilliseconds,
            )
        } finally {
            resetRuntime()
        }
    }

    /**
     * Prepend a shape's mechanism [ParityRun.note] to a non-`applied` verdict.
     *
     * Applied after [Classify], never inside it: the note must not be able to influence a verdict, and a
     * reader of a `WRONG` cell needs to know whether the tree is wrong because the reload corrupted
     * something or because the edit was never carryable by this tier at all.
     */
    private fun annotate(outcome: ShapeOutcome, run: ParityRun): ShapeOutcome {
        if (outcome.verdict == Verdict.APPLIED) {
            // A green cell is where a reader stops reading, so a mechanism with a known boundary has to
            // publish it here. Still applied after Classify, still unable to move a verdict.
            val bound = run.appliedBound ?: return outcome
            return ShapeOutcome(outcome.shapeId, outcome.verdict, bound, outcome.millis)
        }
        val note = run.note ?: return outcome
        return ShapeOutcome(
            outcome.shapeId,
            outcome.verdict,
            note + ". " + outcome.detail,
            outcome.millis,
        )
    }

    /** A composition that never sees a reload: the ground truth, and the base-tree reading. */
    private fun compose(content: @Composable () -> Unit): String {
        var dump = ""
        runTreeComposition {
            setContent(content)
            advance()
            dump = treeDump()
        }
        return dump
    }

    /**
     * Boot the base, install the stream, settle, read the tree.
     *
     * Two facts are read back rather than assumed, and both matter:
     *
     *  - `install`'s own Boolean: a stream the validator refuses never becomes a block, and the reason is
     *    taken verbatim from [IosReloadRejectionRecorder], the runtime's own channel;
     *  - `HotSwanBlocks.isInstalled` after the settle: an `install` that returned `true` can still be undone
     *    by the post-settle slot-shape gate ([HotSwanBlocks.finishReloadGate]), which drops the block and
     *    sends the composable back to its compiled baseline. That is a refusal by every meaning the matrix
     *    has (nothing is installed, the user pays a full leg), and grading it on the tree alone would print
     *    it as `WRONG`, a silent defect where there is none. The runtime's own words for it are captured
     *    off [HotSwanReloadDiag], which documents `enabled`/`sink` as writable for this.
     */
    private fun reloadCycle(shapeId: String, run: ParityRun): CycleFacts {
        val diag = ArrayList<String>()
        val diagWasEnabled = HotSwanReloadDiag.enabled
        val previousSink = HotSwanReloadDiag.sink
        HotSwanReloadDiag.sink = { diag.add(it) }
        HotSwanReloadDiag.enabled = true
        var facts: CycleFacts? = null
        try {
            runTreeComposition {
                val nudge = mutableStateOf(0)
                setContent {
                    nudge.value
                    run.base()
                }
                advance()
                val baseTree = treeDump()
                IosReloadRejectionRecorder.resetForTest()
                // A shape whose edit touches no @Composable body produces no delta for this key, so the
                // leg installs nothing (see [ParityRun.baseStream] and VAL_EDIT_NOTE). The premise is checked
                // first: if the two streams differ, the fixture misdescribes the shape and that is an ERROR,
                // never a manufactured refusal.
                val emptyDelta = run.baseStream != null
                if (emptyDelta && !ParityLeg.sameStream(run.baseStream!!, run.stream)) {
                    facts = CycleFacts(
                        ok = false,
                        installed = 0,
                        requested = 0,
                        treeAfter = baseTree,
                        errors = listOf(
                            "this shape declares that its edit changes no @Composable body, but the " +
                                "stream produced for the base body and the stream produced for the edited " +
                                "body are NOT identical — the fixture is misdescribing the shape",
                        ),
                    )
                    return@runTreeComposition
                }
                val accepted = if (emptyDelta) false else HotSwanBlocks.install(run.key, run.stream, valueParamCount = 0)
                val rejection =
                    if (accepted || emptyDelta) null else IosReloadRejectionRecorder.consume(run.key)
                Snapshot.withMutableSnapshot { nudge.value++ }
                advance()
                val live = HotSwanBlocks.isInstalled(run.key)
                val reverted = accepted && !live
                // Printed, not asserted, as evidence: it is the only way to tell "the post-settle slot gate
                // ran and accepted this reload" from "no gate was ever armed". Several shapes here
                // (`add-node`, `wrap-node`, `loop-count`) move the composable's slot shape, so an `applied`
                // cell for them means something different depending on which of those two happened.
                println(
                    "     gate[$shapeId] accepted=$accepted live=$live " +
                        diag.filter { it.contains("funKey=${run.key}") && it.contains(" gate ") }
                            .joinToString(" ; ") { it.substringAfter("reason=", it) }
                            .ifBlank { "<no gate line>" },
                )
                facts = CycleFacts(
                    ok = true,
                    installed = if (live) 1 else 0,
                    requested = if (emptyDelta) 0 else 1,
                    treeAfter = treeDump(),
                    refusals = listOfNotNull(
                        rejection,
                        if (reverted) revertReason(diag, run.key, baseTree) else null,
                    ),
                )
            }
        } finally {
            HotSwanReloadDiag.sink = previousSink
            HotSwanReloadDiag.enabled = diagWasEnabled
        }
        return facts ?: CycleFacts(false, 0, 1, "", errors = listOf("the composition produced no facts"))
    }

    /**
     * The runtime's own sentence for a post-settle revert, taken from the diag stream it already writes
     * ([HotSwanReloadDiag.logGate] / [HotSwanReloadDiag.logRevert]). Never invented: when the stream
     * carried nothing for this key, the fallback states only what was observed: the block was accepted at
     * install and is gone after the settle.
     */
    private fun revertReason(diag: List<String>, key: Int, baseTree: String): String {
        val mine = diag.filter { it.contains("funKey=$key") && (it.contains("gate") || it.contains("revert")) }
        val runtimeWords = mine.joinToString(" | ") { it.substringAfter("HOTSWAN ").trim() }
        return "install accepted the stream and the post-settle slot gate then REVERTED it — the " +
            "composable is back on its compiled body" +
            (if (runtimeWords.isBlank()) "" else ": $runtimeWords") +
            "; the tree after the cycle is the base tree (" + baseTree.lines().size + " line(s))"
    }

    // ── isolation ────────────────────────────────────────────────────────────────────────────────────

    /**
     * Everything a previous shape (or a previous test: a Kotlin/Native test binary is one process, so every
     * registry here is shared with the other tests) could have left behind.
     */
    private fun resetRuntime() {
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
        HotSwanFunctionRegistry.clear()
        IosReloadRejectionRecorder.resetForTest()
    }

    /**
     * Wire the exit ids and the two compiled-getter ids as the generated `@HotSwanExitRegistrarFn`
     * registrar does, through the compiler-filled thunk bridge, whose dispatch exists only in this module's
     * `main`.
     *
     * Explicit registration rather than relying on the interpreter's bridge fallback, because the fallback
     * is only consulted for an id the registry does not know, while `HotSwanBlocks.install`'s validator
     * rejects an unregistered exit id the moment `HotSwanExitRegistry.aggregatorHasRun` is true, a latch
     * another test in this same process can set. Registering makes the leg's admission independent of test
     * order.
     */
    private fun registerParityExits() {
        for (id in listOf(PARITY_LEAF_ID, PARITY_TEXT_ID, PARITY_COUNT_ID)) {
            HotSwanExitRegistry.register(id) { args, c, changed ->
                HotSwanComposableThunks.invokeComposable(id, args, c, changed)
            }
        }
        for (id in listOf(PARITY_BOX_ID, PARITY_FRAME_ID)) {
            HotSwanExitRegistry.registerContent(id) { args, content, c, changed ->
                HotSwanComposableThunks.invokeComposableWithContent(id, args, content, c, changed)
            }
        }
        // The two top-level vals the corpus's val-driven shapes read. A registrar binds these to the running
        // image's compiled getters, and the running image is the base one, which is the property those two
        // shapes measure.
        HotSwanFunctionRegistry.register(PARITY_SHOW_DETAIL_FN_ID) { parityShowDetailBase }
        HotSwanFunctionRegistry.register(PARITY_TITLE_FN_ID) { parityTitleBase }
    }
}
