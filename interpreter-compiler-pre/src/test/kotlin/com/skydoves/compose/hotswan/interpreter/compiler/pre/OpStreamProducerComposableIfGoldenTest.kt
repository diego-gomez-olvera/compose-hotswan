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
@file:OptIn(org.jetbrains.kotlin.K1Deprecation::class)

package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.config.addKotlinSourceRoot
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.cli.jvm.config.addJvmClasspathRoots
import org.jetbrains.kotlin.cli.jvm.config.configureJdkClasspathRoots
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.ApiVersion
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.JVMConfigurationKeys
import org.jetbrains.kotlin.config.JvmTarget
import org.jetbrains.kotlin.config.LanguageVersion
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Golden tests for [OpStreamProducer]: a statement-position `if`/`when` that conditionally emits
 * `@Composable`s converts to op-29 (`OP_IF`) with a distinct, structurally-derived replace-group key per arm.
 * The runtime half (`Interpreter.OP_IF` → real `composer.startReplaceGroup(key)`) and its slot fidelity are
 * tested on the runtime side; this pins the producer's emission and branch-key assignment.
 *
 * The key scheme under test (`OpStreamProducer.branchGroupKey`) is `("HotSwanIf|" + ordinal +
 * "|then"/"|else").hashCode()`, with `ordinal` allocated pre-order, conversion-wide, and advanced only by a
 * composable conditional. The three properties these tests pin:
 *  - distinct arms: then ≠ else at every site (the point of the replace group);
 *  - distinct sites: two conditionals anywhere in one produced stream never share a key (a nested arm, a
 *    content sub-stream and an inline-expanded callee all draw from the same ordinal space);
 *  - edit-stable: literal edits, added/removed non-conditional statements, added value-`if`s and
 *    reformatting all leave every key byte-identical (`keysAreStableAcrossNonConditionalEdits`).
 */
class OpStreamProducerComposableIfGoldenTest {

  private val OP_INVOKE_COMPOSABLE = 4
  private val OP_LOAD_CONST = 7
  private val OP_LOAD_PARAM = 8
  private val OP_INVOKE_COMPOSABLE_STACK = 9
  private val OP_STORE_LOCAL = 15
  private val OP_LOAD_LOCAL = 16
  private val OP_IF_VALUE = 22
  private val OP_IF = 29
  private val OP_PUSH_NULL = 25
  private val OP_POP = 44
  private val OP_RETURN = 51

  private val I_SINK_ID = "p.ISink(kotlin.Int)".hashCode()
  private val S_SINK_ID = "p.SSink(kotlin.String)".hashCode()

  /** The key contract, recomputed independently of the producer so a scheme change breaks this test. */
  private fun key(ordinal: Int, thenArm: Boolean): Int =
    ("HotSwanIf|" + ordinal + if (thenArm) "|then" else "|else").hashCode()

  private val fixtures = mapOf(
    "CondEmit.kt" to """
      package p
      import androidx.compose.runtime.Composable

      @Composable fun ISink(i: Int) {}
      @Composable fun SSink(s: String) {}

      // ── the shapes ──

      // One-armed `if` — the else arm is an EMPTY keyed group (the compiler's empty-else group).
      @Composable fun OneArmedIf(c: Boolean) { if (c) ISink(1) }
      // Two-armed if/else.
      @Composable fun IfElseEmit(c: Boolean) { if (c) ISink(1) else ISink(2) }
      // Braced arms holding SEVERAL statements.
      @Composable fun BracedArms(c: Boolean) { if (c) { ISink(1); ISink(2) } else { SSink("x") } }
      // A multi-arm `when` → a RIGHT-associative nest of op-29s, each with its own ordinal.
      @Composable fun WhenEmit(n: Int) {
        when {
          n == 0 -> ISink(0)
          n == 1 -> ISink(1)
          else -> ISink(2)
        }
      }
      // Statements around the conditional (they must NOT consume an ordinal).
      @Composable fun SiblingsAroundIf(c: Boolean) { ISink(9); if (c) ISink(1) else ISink(2); ISink(8) }
      // TWO sibling conditionals → DISTINCT ordinals ⇒ four distinct keys.
      @Composable fun TwoIfs(a: Boolean, b: Boolean) { if (a) ISink(1); if (b) ISink(2) }
      // A conditional NESTED inside an arm → pre-order ordinals 0 (outer) then 1 (inner).
      @Composable fun NestedIf(a: Boolean, b: Boolean) {
        if (a) { if (b) ISink(1) else ISink(2) } else ISink(3)
      }
      // An arm reading an enclosing PARAM.
      @Composable fun ParamInBranch(c: Boolean, s: String) { if (c) SSink(s) else SSink("no") }
      // An arm reading an OUTER stored local (the runtime runs an arm in the SAME frame).
      @Composable fun LocalInBranch(c: Boolean, s: String) { val t = s; if (c) SSink(t) else SSink("no") }
      // An arm declaring its OWN local — it must get a FRESH slot, never the enclosing body's slot 0.
      @Composable fun BranchLocal(c: Boolean, s: String) {
        val outer = s
        if (c) { val inner = s; SSink(inner) } else SSink(outer)
      }
      // A common real-world arm shape: a `!= null` guard
      // whose arm is a braced call with OUT-OF-ORDER named args, which K2 lowers to an
      // IrBlock(ARGUMENTS_REORDERING_FOR_CALL) — a block WITH an origin, i.e. a single expression, not a
      // statement list. It must route through the existing reordering handler, not be mis-split.
      @Composable fun Reordered(a: Int, b: String) {}
      @Composable fun NullGuardReorderedArm(note: String?) {
        if (note != null) { Reordered(b = note, a = note.length) }
      }
      // A VALUE-`if` must NOT consume a branch ordinal (it opens no group), so the composable `if` after it
      // still gets ordinal 0.
      @Composable fun ValueIfThenComposableIf(c: Boolean) {
        ISink(if (c) 1 else 2)
        if (c) ISink(3) else ISink(4)
      }

      // ── pinned NEGATIVES ──
      // An arm containing an unsupported statement BAILs the WHOLE body (the standard contract).
      @Composable fun BailUnsupportedArm(c: Boolean) { if (c) throw IllegalStateException("x") }  // a plain println-arm CONVERTS (op-13 + op-44 fire-and-forget); a throw stays outside the grammar
      // An EARLY RETURN in an arm must never read as the tail the linear grammar drops (the interpreter would keep
      // running the ops after the conditional). It rides op-51, which ends the body.
      @Composable fun EarlyReturnGuard(c: Boolean) { if (c) return; ISink(1) }
      @Composable fun EarlyReturnInBlock(c: Boolean) { if (c) { ISink(1); return }; ISink(2) }
    """.trimIndent(),
  )

  /** `if (c) ISink(1) else ISink(2)`: the canonical two-armed shape. */
  @Test
  fun ifElseEmit_matchesGolden() {
    val produced = producedFixtures()
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_IF, key(0, true), 0, key(0, false), 1),
        listOf(
          Const.Nested(
            OpStreamModel(intArrayOf(OP_INVOKE_COMPOSABLE, I_SINK_ID, 1, 0), listOf(Const.I(1)), 1),
          ),
          Const.Nested(
            OpStreamModel(intArrayOf(OP_INVOKE_COMPOSABLE, I_SINK_ID, 1, 0), listOf(Const.I(2)), 1),
          ),
        ),
        1,
      ),
      produced.getValue("IfElseEmit"),
    )
  }

  /** `if (c) ISink(1)`: the else arm is an empty sub-stream, still its own keyed group. */
  @Test
  fun oneArmedIf_getsAnEmptyKeyedElseBranch() {
    val produced = producedFixtures()
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_IF, key(0, true), 0, key(0, false), 1),
        listOf(
          Const.Nested(
            OpStreamModel(intArrayOf(OP_INVOKE_COMPOSABLE, I_SINK_ID, 1, 0), listOf(Const.I(1)), 1),
          ),
          Const.Nested(OpStreamModel(intArrayOf(), listOf(), 1)),
        ),
        1,
      ),
      produced.getValue("OneArmedIf"),
    )
  }

  /** A braced arm converts all its statements into the one branch sub-stream. */
  @Test
  fun bracedArms_convertEveryStatement() {
    val produced = producedFixtures()
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_IF, key(0, true), 0, key(0, false), 1),
        listOf(
          Const.Nested(
            OpStreamModel(
              intArrayOf(
                OP_INVOKE_COMPOSABLE,
                I_SINK_ID,
                1,
                0,
                OP_INVOKE_COMPOSABLE,
                I_SINK_ID,
                1,
                1,
              ),
              listOf(Const.I(1), Const.I(2)),
              1,
            ),
          ),
          Const.Nested(
            OpStreamModel(intArrayOf(OP_INVOKE_COMPOSABLE, S_SINK_ID, 1, 0), listOf(Const.S("x")), 1),
          ),
        ),
        1,
      ),
      produced.getValue("BracedArms"),
    )
  }

  /** A 3-arm `when` folds right-associatively into nested op-29s with ordinals 0 (outer) and 1 (inner). */
  @Test
  fun whenEmit_foldsRightAssociativelyWithDistinctOrdinals() {
    val produced = producedFixtures()
    val model = produced.getValue("WhenEmit")!!
    // Outer level: `n == 0` → op-29 with ordinal 0.
    assertEquals(OP_IF, model.ops[model.ops.size - 5])
    assertEquals(key(0, true), model.ops[model.ops.size - 4])
    assertEquals(key(0, false), model.ops[model.ops.size - 2])
    // The else const is the nested chain, whose own op-29 carries ordinal 1 (pre-order: outer, then its arms).
    val elseStream = (model.consts[model.ops[model.ops.size - 1]] as Const.Nested).stream
    assertEquals(OP_IF, elseStream.ops[elseStream.ops.size - 5])
    assertEquals(key(1, true), elseStream.ops[elseStream.ops.size - 4])
    assertEquals(key(1, false), elseStream.ops[elseStream.ops.size - 2])
    // Every key in the whole tree is distinct, so no two replace groups can be confused for one another.
    assertAllBranchKeysDistinct("WhenEmit", model)
  }

  /** Two sibling conditionals get distinct ordinals; plain statements around them consume none. */
  @Test
  fun twoSiblingIfs_getDistinctOrdinals() {
    val produced = producedFixtures()
    val model = produced.getValue("TwoIfs")!!
    val keys = branchKeysOf(model)
    assertEquals(listOf(key(0, true), key(0, false), key(1, true), key(1, false)), keys)
    assertAllBranchKeysDistinct("TwoIfs", model)
  }

  /** A conditional nested in an arm draws from the same ordinal space (pre-order 0 → 1). */
  @Test
  fun nestedIf_drawsFromTheSameOrdinalSpace() {
    val produced = producedFixtures()
    val model = produced.getValue("NestedIf")!!
    assertEquals(listOf(key(0, true), key(0, false), key(1, true), key(1, false)), branchKeysOf(model))
    assertAllBranchKeysDistinct("NestedIf", model)
  }

  /** Plain sibling statements do not consume an ordinal; the `if` is still ordinal 0. */
  @Test
  fun siblingStatementsDoNotConsumeAnOrdinal() {
    val produced = producedFixtures()
    assertEquals(listOf(key(0, true), key(0, false)), branchKeysOf(produced.getValue("SiblingsAroundIf")!!))
  }

  /** A value-`if` opens no group, so it must not advance the composable-branch ordinal. */
  @Test
  fun aValueIfDoesNotConsumeAnOrdinal() {
    val produced = producedFixtures()
    val model = produced.getValue("ValueIfThenComposableIf")!!
    assertTrue("the value-if must still convert to op-22", model.ops.contains(OP_IF_VALUE))
    assertEquals(listOf(key(0, true), key(0, false)), branchKeysOf(model))
  }

  /**
   * A `!= null` guard whose arm is a braced out-of-order named-arg call, i.e. an
   * `IrBlock(ARGUMENTS_REORDERING_FOR_CALL)`. A block with an origin is one expression, so the arm must hand
   * it whole to the existing reordering handler (splitting its statements would bind the hoisted temporaries
   * as if they were the arm's own statements).
   */
  @Test
  fun aReorderedNamedArgCallArmRoutesThroughTheReorderingHandler() {
    val produced = producedFixtures()
    val model = produced.getValue("NullGuardReorderedArm")
    assertNotNull("the real-world null-guard + reordered-args arm must CONVERT, not bail", model)
    assertEquals(listOf(key(0, true), key(0, false)), branchKeysOf(model!!))
    val thenStream = (model.consts[model.ops[model.ops.size - 3]] as Const.Nested).stream
    // The hoisted temporaries land as STORE_LOCALs inside the arm and the call reads them back: the
    // reordering block was expanded, not treated as an opaque statement.
    assertTrue(
      "the arm must contain the reordering block's hoisted locals — saw $thenStream",
      thenStream.ops.contains(OP_STORE_LOCAL) && thenStream.ops.contains(OP_LOAD_LOCAL),
    )
  }

  /** An arm reads the enclosing param through the shared frame. */
  @Test
  fun paramInBranch_forwardsTheLiveParam() {
    val produced = producedFixtures()
    val model = produced.getValue("ParamInBranch")!!
    val thenStream = (model.consts[model.ops[model.ops.size - 3]] as Const.Nested).stream
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 1, OP_INVOKE_COMPOSABLE_STACK, S_SINK_ID, 1),
        listOf(),
        2,
      ),
      thenStream,
    )
  }

  /** An arm reads an outer stored local: same slot number, because the runtime shares the frame's `locals`. */
  @Test
  fun localInBranch_readsTheOuterSlot() {
    val produced = producedFixtures()
    val model = produced.getValue("LocalInBranch")!!
    assertEquals(intArrayOf(OP_LOAD_PARAM, 1, OP_STORE_LOCAL, 0).toList(), model.ops.take(4).toList())
    val thenStream = (model.consts[model.ops[model.ops.size - 3]] as Const.Nested).stream
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, S_SINK_ID, 1),
        listOf(),
        2,
      ),
      thenStream,
    )
  }

  /**
   * The slot-collision guard. An arm's own `val` must get a fresh slot from the shared allocator (slot 1 here,
   * never the enclosing body's slot 0). A per-branch allocator restarting at 0 would make the arm write over
   * `outer` in the shared runtime `locals`, silently corrupting the else arm's value.
   */
  @Test
  fun aBranchLocalNeverReusesTheEnclosingSlot() {
    val produced = producedFixtures()
    val model = produced.getValue("BranchLocal")!!
    assertEquals(intArrayOf(OP_LOAD_PARAM, 1, OP_STORE_LOCAL, 0).toList(), model.ops.take(4).toList())
    val thenStream = (model.consts[model.ops[model.ops.size - 3]] as Const.Nested).stream
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 1, OP_STORE_LOCAL, 1, // slot 1, not the enclosing 0
          OP_LOAD_LOCAL, 1, OP_INVOKE_COMPOSABLE_STACK, S_SINK_ID, 1,
        ),
        listOf(),
        2,
      ),
      thenStream,
    )
    val elseStream = (model.consts[model.ops[model.ops.size - 1]] as Const.Nested).stream
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, S_SINK_ID, 1),
        listOf(),
        2,
      ),
      elseStream,
    )
  }

  /** An arm holding an unsupported statement bails the whole body, never a truncated conditional. */
  @Test
  fun anUnsupportedArmBailsTheWholeBody() {
    val produced = producedFixtures()
    assertNull(
      "BailUnsupportedArm must BAIL (null), saw ${produced["BailUnsupportedArm"]}",
      produced["BailUnsupportedArm"],
    )
  }

  /**
   * The soundness guard. An early return inside an arm must never read as the tail the linear grammar drops:
   * the interpreter would run the arm and then keep going, rendering the statements the real body skips. It
   * rides op-51, which ends the body: a bare `if (c) return` opens no group (no branch calls a composable, so
   * the compiled `if` has none either), and a braced arm ends in op-51 inside its own op-29 group, which the
   * runtime closes on the way out (`EarlyReturnOpsTest`, against the compiled control).
   */
  @Test
  fun anEarlyReturnInAnArmRidesOp51RatherThanSilentlyMisrendering() {
    val produced = producedFixtures()
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_IF_VALUE, 0, 1, OP_POP, OP_INVOKE_COMPOSABLE, I_SINK_ID, 1, 2),
        listOf(
          Const.Nested(OpStreamModel(intArrayOf(OP_RETURN), emptyList(), 1)),
          Const.Nested(OpStreamModel(intArrayOf(OP_PUSH_NULL), emptyList(), 1)),
          Const.I(1),
        ),
        1,
      ),
      produced.getValue("EarlyReturnGuard"),
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_IF, key(0, true), 0, key(0, false), 1, OP_INVOKE_COMPOSABLE, I_SINK_ID, 1, 2),
        listOf(
          Const.Nested(OpStreamModel(intArrayOf(OP_INVOKE_COMPOSABLE, I_SINK_ID, 1, 0, OP_RETURN), listOf(Const.I(1)), 1)),
          Const.Nested(OpStreamModel(IntArray(0), emptyList(), 1)),
          Const.I(2),
        ),
        1,
      ),
      produced.getValue("EarlyReturnInBlock"),
    )
  }

  /**
   * The edit-stability proof. Two source variants of the same body differing by everything a user edits day
   * to day (literal values, added/removed plain statements, an added value-`if`, reformatting) must produce
   * identical branch keys, or a reload would silently re-key (and therefore discard) the state living inside
   * a branch.
   */
  @Test
  fun keysAreStableAcrossNonConditionalEdits() {
    val before = produce(
      "EditA.kt",
      """
      package p
      import androidx.compose.runtime.Composable
      @Composable fun ISink(i: Int) {}
      @Composable fun Subject(c: Boolean) {
        ISink(1)
        if (c) ISink(2) else ISink(3)
        if (c) ISink(4)
      }
      """.trimIndent(),
      "editA",
    )
    val after = produce(
      "EditA.kt",
      """
      package p
      import androidx.compose.runtime.Composable
      @Composable fun ISink(i: Int) {}

      @Composable
      fun Subject(c: Boolean) {
        // a comment, a reformat, a NEW plain statement, an edited literal and an added VALUE-if
        ISink(99)
        ISink(7)
        ISink(if (c) 5 else 6)
        if (c) ISink(20) else ISink(30)
        if (c) ISink(40)
      }
      """.trimIndent(),
      "editB",
    )
    val keysBefore = branchKeysOf(before.getValue("Subject")!!)
    val keysAfter = branchKeysOf(after.getValue("Subject")!!)
    assertEquals(listOf(key(0, true), key(0, false), key(1, true), key(1, false)), keysBefore)
    assertEquals(
      "branch keys must survive a literal/statement/format edit — otherwise the reload silently resets " +
        "every remember inside a branch",
      keysBefore,
      keysAfter,
    )
    // …and the streams did change (so the test is not vacuously comparing two identical conversions).
    assertTrue(
      "the two variants must actually differ",
      !before.getValue("Subject")!!.ops.contentEquals(after.getValue("Subject")!!.ops),
    )
  }

  // ── Helpers ──

  /** Every `OP_IF` key in [model] and, recursively, in its nested sub-streams, in stream order. */
  private fun branchKeysOf(model: OpStreamModel): List<Int> {
    val out = ArrayList<Int>()
    fun walk(m: OpStreamModel) {
      var i = 0
      while (i < m.ops.size) {
        if (m.ops[i] == OP_IF && i + 4 < m.ops.size) {
          out += m.ops[i + 1]
          out += m.ops[i + 3]
          (m.consts.getOrNull(m.ops[i + 2]) as? Const.Nested)?.let { walk(it.stream) }
          (m.consts.getOrNull(m.ops[i + 4]) as? Const.Nested)?.let { walk(it.stream) }
          i += 5
        } else {
          i += 1
        }
      }
    }
    walk(model)
    return out
  }

  private fun assertAllBranchKeysDistinct(name: String, model: OpStreamModel) {
    val keys = branchKeysOf(model)
    assertEquals("$name has DUPLICATE branch group keys: $keys", keys.size, keys.toSet().size)
  }

  // ── In-process K2 harness (same as the other producer goldens) ──

  private fun producedFixtures(): Map<String, OpStreamModel?> {
    val (ok, msg, produced) = compileAndProduce(freshWorkDir("condEmit"), fixtures)
    assertTrue("compile failed: $msg", ok)
    return produced
  }

  private fun produce(fileName: String, source: String, dir: String): Map<String, OpStreamModel?> {
    val (ok, msg, produced) = compileAndProduce(freshWorkDir(dir), mapOf(fileName to source))
    assertTrue("compile failed: $msg", ok)
    return produced
  }

  private data class Compiled(
    val ok: Boolean,
    val messages: List<String>,
    val produced: Map<String, OpStreamModel?>,
  )

  private fun compileAndProduce(workDir: File, sources: Map<String, String>): Compiled {
    val srcDir = File(workDir, "src").apply { mkdirs() }
    val outDir = File(workDir, "classes").apply { mkdirs() }
    sources.forEach { (name, text) -> File(srcDir, name).writeText(text) }
    val messages = mutableListOf<String>()
    val collector = object : MessageCollector {
      override fun clear() {}
      override fun hasErrors(): Boolean = messages.any { it.startsWith("ERROR:") }
      override fun report(s: CompilerMessageSeverity, m: String, l: CompilerMessageSourceLocation?) {
        messages += "${s.name}: $m"
      }
    }
    val produced = LinkedHashMap<String, OpStreamModel?>()
    val disposable = Disposer.newDisposable("OpStreamProducerComposableIfGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-producer-composable-if-test-module")
        put(JVMConfigurationKeys.OUTPUT_DIRECTORY, outDir)
        put(JVMConfigurationKeys.JVM_TARGET, JvmTarget.JVM_17)
        put(
          CommonConfigurationKeys.LANGUAGE_VERSION_SETTINGS,
          LanguageVersionSettingsImpl(LanguageVersion.LATEST_STABLE, ApiVersion.LATEST_STABLE),
        )
        addJvmClasspathRoots(hostClasspath())
        addKotlinSourceRoot(srcDir.absolutePath)
        put(JVMConfigurationKeys.JDK_HOME, File(System.getProperty("java.home")))
        configureJdkClasspathRoots()
      }
      configuration.registerIrExtensionsForTest(ComposableIfCaptureExtension(produced))
      val ok = compileForTest(configuration, disposable)
      return Compiled(ok, messages.toList(), produced.toMap())
    } finally {
      Disposer.dispose(disposable)
    }
  }

  private fun hostClasspath(): List<File> =
    System.getProperty("java.class.path").orEmpty()
      .split(File.pathSeparator).filter { it.isNotBlank() }.map { File(it) }.filter { it.exists() }

  private fun freshWorkDir(name: String): File =
    File("build/op-stream-producer-test/$name-${System.nanoTime()}").apply {
      deleteRecursively()
      mkdirs()
    }
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
private class ComposableIfCaptureExtension(
  private val sink: MutableMap<String, OpStreamModel?>,
) : IrGenerationExtension {
  override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
    for (file in moduleFragment.files) {
      for (decl in file.declarations) {
        if (decl is IrSimpleFunction) sink[decl.name.asString()] = OpStreamProducer.bodyToOpStream(decl)
      }
    }
  }
}
