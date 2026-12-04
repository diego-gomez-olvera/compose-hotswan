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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Golden tests for [OpStreamProducer]: a value conditional (`if (c) A else B` / a `when`-expression / elvis
 * `a ?: b`) whose branches are non-composable single values converts to the value ops (op-22 [OP_IF_VALUE],
 * op-26 [OP_ELVIS], op-21 [OP_NOT], op-23/24 [OP_CMP_EQ]/[OP_CMP_NE], op-25 [OP_PUSH_NULL]), e.g.
 * `val buttonSize = if (large) 40.dp else 36.dp`. Ids are pinned against the verbatim
 * `"<fqName>(<sig>)".hashCode()` contract (the runtime half derives the same ints). Same in-process K2
 * harness as the other producer goldens.
 */
class OpStreamProducerConditionalGoldenTest {

  private val OP_LOAD_CONST = 7
  private val OP_LOAD_PARAM = 8
  private val OP_INVOKE_COMPOSABLE_STACK = 9
  private val OP_INVOKE_GETTER = 11
  private val OP_STORE_LOCAL = 15
  private val OP_LOAD_LOCAL = 16
  private val OP_NOT = 21
  private val OP_IF_VALUE = 22
  private val OP_CMP_EQ = 23
  private val OP_CMP_NE = 24
  private val OP_PUSH_NULL = 25
  private val OP_ELVIS = 26

  private val I_SINK_ID = "p.ISink(kotlin.Int)".hashCode()
  private val S_SINK_ID = "p.SSink(kotlin.String)".hashCode()
  private val BADGE_ID = "p.Badge(kotlin.Int,kotlin.Boolean)".hashCode()
  private val LOGO_URL_DARK_ID = "p.Partner.logoUrlDark".hashCode()
  private val LOGO_URL_LIGHT_ID = "p.Partner.logoUrlLight".hashCode()

  private val fixtures = mapOf(
    "Cond.kt" to """
      package p
      import androidx.compose.runtime.Composable

      class Partner(val logoUrlDark: String, val logoUrlLight: String)

      @Composable fun ISink(i: Int) {}
      @Composable fun SSink(s: String) {}
      @Composable fun Badge(count: Int, loud: Boolean) {}

      // ── VALUE if / when / elvis ──

      // The stored value-`if` shape (Int branches to keep the golden literal-simple).
      @Composable fun StoredValueIf(large: Boolean) {
        val buttonSize = if (large) 40 else 36
        ISink(buttonSize)
      }
      // A value-if DIRECTLY as a leaf arg.
      @Composable fun LeafValueIf(large: Boolean) { ISink(if (large) 40 else 36) }
      // Branches that READ an enclosing param (member-getter hop) — the `logoUrl` shape.
      @Composable fun ParamBranchIf(isDark: Boolean, partner: Partner) {
        SSink(if (isDark) partner.logoUrlDark else partner.logoUrlLight)
      }
      // A NEGATED condition → OP_NOT.
      @Composable fun NegatedIf(large: Boolean) { ISink(if (!large) 1 else 2) }
      // A `when`-expression (3 branches) → nested op-22 chain.
      @Composable fun WhenExpr(n: Int) {
        val v = when {
          n == 0 -> 10
          n == 1 -> 20
          else -> 30
        }
        ISink(v)
      }
      // Elvis `a ?: b` where a is a nullable param.
      @Composable fun ElvisArg(name: String?) { SSink(name ?: "fallback") }
      // A value-if feeding one arg of a multi-arg EXIT (the other arg a plain param forward).
      @Composable fun ValueIfWithSibling(large: Boolean) { Badge(if (large) 40 else 36, large) }
      // A `!= null` NULL-CHECK condition → OP_PUSH_NULL + OP_CMP_NE.
      @Composable fun NullCheckIf(name: String?) { SSink(if (name != null) "has" else "none") }

      // ── braced arms are the arms (`if (isSelected) { Modifier.border(…) } else Modifier`) ──
      @Composable fun BracedThenIf(large: Boolean) { ISink(if (large) { 40 } else 36) }
      @Composable fun BracedBothIf(large: Boolean) { ISink(if (large) { 40 } else { 36 }) }
      @Composable fun BracedWhen(n: Int) { ISink(when { n == 0 -> { 10 }; n == 1 -> 20; else -> { 30 } }) }
      @Composable fun UnbracedWhen(n: Int) { ISink(when { n == 0 -> 10; n == 1 -> 20; else -> 30 }) }
      // The SUBJECT form in value position (`painterResource(when (theme) { … })`).
      enum class Mode { A, B, C }
      @Composable fun SubjectWhenElse(n: Int) { ISink(when (n) { 0 -> 10; 1 -> 20; else -> 30 }) }
      @Composable fun SubjectWhenExhaustive(mode: Mode) { SSink(when (mode) { Mode.A -> "a"; Mode.B -> "b"; Mode.C -> "c" }) }
      // A block with a statement before its value is not just braces: it stays a BAIL.
      @Composable fun BailBlockArm(c: Boolean) { ISink(if (c) { sideEffect(); 40 } else 36) }
      fun sideEffect(): Any = Unit

      // A branch whose value is a lambda literal. A braced arm reads as its value, and a
      // lambda push (op-47) is slot-neutral, so the arm converts like a lambda value anywhere else.
      @Composable fun LambdaArmIf(c: Boolean) { Sink2(if (c) { {} } else { {} }) }
      @Composable fun Sink2(f: () -> Unit) {}

      // ── a safe call in value position (`if (isDark) images?.dark else images?.light`) ──
      class Images(val dark: String, val light: String)
      @Composable fun NSink(s: String?) {}
      @Composable fun SafeCallArg(images: Images?) { NSink(images?.dark) }
      @Composable fun SafeCallArms(isDark: Boolean, images: Images?) { NSink(if (isDark) images?.dark else images?.light) }
      // ── `let` in value position, alone and behind a safe call (`startsInMinutes?.let { … }`) ──
      @Composable fun LetGetter(images: Images) { SSink(images.let { it.dark }) }
      @Composable fun SafeLet(images: Images?) { NSink(images?.let { im -> im.light }) }
      // A body with a statement before its value is not one value: it stays a bail.
      @Composable fun LetWithStatement(images: Images) { SSink(images.let { sideEffect(); it.dark }) }
      // A `return` out of the enclosing function is no value of the let's: `SSink` never runs.
      @Composable fun letReturnsOuter(images: Images): String {
        SSink(images.let { return it.dark })
        return ""
      }

      // ── Pinned NEGATIVES ──
      // A statement `if` (no else, Unit type) is NOT a value conditional. It is not a BAIL either:
      // it routes to the COMPOSABLE conditional (op-29 + replace-group keys) — the shape and its
      // key scheme are pinned by OpStreamProducerComposableIfGoldenTest; here we only pin that it does NOT
      // take the value path.
      @Composable fun StatementIf(c: Boolean) { if (c) ISink(1) }
      // An `if` whose ARM is unsupported (a foreign, non-@Composable call) still BAILs the whole body.
      @Composable fun BailStatementIf(c: Boolean) { if (c) plainHelper() }
      fun plainHelper(): Any = Unit  // a plain Unit helper converts (op-13+op-44); an unstable `Any` return keeps the bail
    """.trimIndent(),
    // A `let` that is not `kotlin.let`: an ordinary function may never run its block, or run it twice.
    "OtherLet.kt" to """
      package q
      fun <T> T.let(block: (T) -> String): String = "not the block"
    """.trimIndent(),
    "NotKotlinLet.kt" to """
      package r
      import androidx.compose.runtime.Composable
      import p.Images
      import p.SSink
      import q.let

      @Composable fun NotKotlinLet(images: Images) { SSink(images.let { it.dark }) }
    """.trimIndent(),
  )

  /** `val buttonSize = if (large) 40 else 36; ISink(buttonSize)`: a stored local value-if, then the read. */
  @Test
  fun storedValueIf_matchesGolden() {
    val (ok, msg, produced) = compileAndProduce(freshWorkDir("condStored"))
    assertTrue("compile failed: $msg", ok)
    // Store: push (LOAD_PARAM 0 large; IF_VALUE then=0 else=1); STORE_LOCAL 0. Then read: LOAD_LOCAL 0 → EXIT.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0,
          OP_IF_VALUE, 0, 1,
          OP_STORE_LOCAL, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_COMPOSABLE_STACK, I_SINK_ID, 1,
        ),
        listOf(
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.I(40)), 1)),
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.I(36)), 1)),
        ),
        1,
      ),
      produced.getValue("StoredValueIf"),
    )
  }

  /** `ISink(if (large) 40 else 36)`: a value-if directly as a leaf arg. */
  @Test
  fun leafValueIf_matchesGolden() {
    val (ok, msg, produced) = compileAndProduce(freshWorkDir("condLeaf"))
    assertTrue("compile failed: $msg", ok)
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_IF_VALUE, 0, 1, OP_INVOKE_COMPOSABLE_STACK, I_SINK_ID, 1),
        listOf(
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.I(40)), 1)),
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.I(36)), 1)),
        ),
        1,
      ),
      produced.getValue("LeafValueIf"),
    )
  }

  /** `SSink(if (isDark) partner.logoUrlDark else partner.logoUrlLight)`: branches read an enclosing param. */
  @Test
  fun paramBranchIf_matchesGolden() {
    val (ok, msg, produced) = compileAndProduce(freshWorkDir("condParam"))
    assertTrue("compile failed: $msg", ok)
    // cond = isDark (param 0). Each branch: LOAD_PARAM 1 (partner), INVOKE_GETTER <logoUrl*>.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_IF_VALUE, 0, 1, OP_INVOKE_COMPOSABLE_STACK, S_SINK_ID, 1),
        listOf(
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_PARAM, 1, OP_INVOKE_GETTER, LOGO_URL_DARK_ID), emptyList(), 2)),
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_PARAM, 1, OP_INVOKE_GETTER, LOGO_URL_LIGHT_ID), emptyList(), 2)),
        ),
        2,
      ),
      produced.getValue("ParamBranchIf"),
    )
  }

  /** `ISink(if (!large) 1 else 2)`: a negated condition (OP_NOT). */
  @Test
  fun negatedIf_matchesGolden() {
    val (ok, msg, produced) = compileAndProduce(freshWorkDir("condNot"))
    assertTrue("compile failed: $msg", ok)
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_NOT, OP_IF_VALUE, 0, 1, OP_INVOKE_COMPOSABLE_STACK, I_SINK_ID, 1),
        listOf(
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.I(1)), 1)),
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.I(2)), 1)),
        ),
        1,
      ),
      produced.getValue("NegatedIf"),
    )
  }

  /** `when { n==0 -> 10; n==1 -> 20; else -> 30 }`: a 3-branch when folds into nested op-22s. */
  @Test
  fun whenExpr_matchesGolden() {
    val (ok, msg, produced) = compileAndProduce(freshWorkDir("condWhen"))
    assertTrue("compile failed: $msg", ok)
    // Outer: [n==0]? then=10 : (inner else). Inner: [n==1]? then=20 : else=30.
    // n==0 → LOAD_PARAM 0, LOAD_CONST 0(=0), CMP_EQ.
    val inner = OpStreamModel(
      intArrayOf(
        OP_LOAD_PARAM,
        0,
        OP_LOAD_CONST,
        0,
        OP_CMP_EQ,
        OP_IF_VALUE,
        1,
        2,
      ),
      listOf(
        Const.I(1),
        Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.I(20)), 1)),
        Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.I(30)), 1)),
      ),
      1,
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0, OP_LOAD_CONST, 0, OP_CMP_EQ,
          OP_IF_VALUE, 1, 2,
          OP_STORE_LOCAL, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_COMPOSABLE_STACK, I_SINK_ID, 1,
        ),
        listOf(
          Const.I(0),
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.I(10)), 1)),
          Const.Nested(inner),
        ),
        1,
      ),
      produced.getValue("WhenExpr"),
    )
  }

  /** `SSink(if (name != null) "has" else "none")`: a null-check condition (OP_PUSH_NULL + OP_CMP_NE). */
  @Test
  fun nullCheckIf_matchesGolden() {
    val (ok, msg, produced) = compileAndProduce(freshWorkDir("condNull"))
    assertTrue("compile failed: $msg", ok)
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0, OP_PUSH_NULL, OP_CMP_NE,
          OP_IF_VALUE, 0, 1,
          OP_INVOKE_COMPOSABLE_STACK, S_SINK_ID, 1,
        ),
        listOf(
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.S("has")), 1)),
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.S("none")), 1)),
        ),
        1,
      ),
      produced.getValue("NullCheckIf"),
    )
  }

  /** `SSink(name ?: "fallback")`: elvis pushes a, then OP_ELVIS with the else fallback substream. */
  @Test
  fun elvisArg_matchesGolden() {
    val (ok, msg, produced) = compileAndProduce(freshWorkDir("condElvis"))
    assertTrue("compile failed: $msg", ok)
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_ELVIS, 0, OP_INVOKE_COMPOSABLE_STACK, S_SINK_ID, 1),
        listOf(
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.S("fallback")), 1)),
        ),
        1,
      ),
      produced.getValue("ElvisArg"),
    )
  }

  /** `Badge(if (large) 40 else 36, large)`: a value-if arg alongside a sibling plain-param arg. */
  @Test
  fun valueIfWithSibling_matchesGolden() {
    val (ok, msg, produced) = compileAndProduce(freshWorkDir("condSibling"))
    assertTrue("compile failed: $msg", ok)
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0, OP_IF_VALUE, 0, 1,
          OP_LOAD_PARAM, 0,
          OP_INVOKE_COMPOSABLE_STACK, BADGE_ID, 2,
        ),
        listOf(
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.I(40)), 1)),
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_CONST, 0), listOf(Const.I(36)), 1)),
        ),
        1,
      ),
      produced.getValue("ValueIfWithSibling"),
    )
  }

  /** Braces around an arm change nothing: each braced shape encodes op-for-op as its unbraced twin. */
  @Test
  fun bracedArms_encodeAsTheirUnbracedTwins() {
    val (ok, msg, produced) = compileAndProduce(freshWorkDir("condBraced"))
    assertTrue("compile failed: $msg", ok)
    val leaf = produced.getValue("LeafValueIf")
    assertTrue("the unbraced control must convert", leaf != null)
    assertEquals("then-arm braced", leaf, produced.getValue("BracedThenIf"))
    assertEquals("both arms braced", leaf, produced.getValue("BracedBothIf"))
    val unbracedWhen = produced.getValue("UnbracedWhen")
    assertTrue("the unbraced `when` control must convert", unbracedWhen != null)
    assertEquals("a `when` with braced arms, the else among them", unbracedWhen, produced.getValue("BracedWhen"))
    assertNull("a block that runs a statement before its value is not braces", produced["BailBlockArm"])
  }

  /**
   * A subject `when` in value position binds its subject once (push + STORE_LOCAL), then folds its arms like a
   * subject-less `when`; an exhaustive one's synthetic else pushes null, a value no input the check admitted reads.
   */
  @Test
  fun subjectWhen_bindsItsSubjectOnceAndFoldsLikeAnyValueWhen() {
    val (ok, msg, produced) = compileAndProduce(freshWorkDir("condSubject"))
    assertTrue("compile failed: $msg", ok)
    for (fn in listOf("SubjectWhenElse", "SubjectWhenExhaustive")) {
      val model = produced.getValue(fn)
      assertTrue("$fn must convert", model != null)
      val ops = model!!.ops
      assertEquals("$fn binds the subject first: ${ops.toList()}", listOf(OP_LOAD_PARAM, 0, OP_STORE_LOCAL), ops.take(3))
      assertTrue("$fn folds through op-22: ${ops.toList()}", ops.contains(OP_IF_VALUE))
    }
    // The innermost else of the exhaustive one is the synthetic arm: one null, nothing else.
    var level = produced.getValue("SubjectWhenExhaustive")!!
    while (true) {
      val elseArm = (level.consts.lastOrNull() as? Const.Nested)?.stream ?: break
      if (!elseArm.ops.contains(OP_IF_VALUE)) {
        assertEquals("the synthetic else pushes null", listOf(OP_PUSH_NULL), elseArm.ops.toList())
        break
      }
      level = elseArm
    }
    // The explicit else of the other is its own value.
    val lastElse = generateSequence(produced.getValue("SubjectWhenElse")!!) { m ->
      (m.consts.lastOrNull() as? Const.Nested)?.stream?.takeIf { it.ops.contains(OP_IF_VALUE) }
    }.last().consts.last() as Const.Nested
    assertEquals(listOf(OP_LOAD_CONST, 0), lastElse.stream.ops.toList())
  }

  private val IMAGES_DARK_ID = "p.Images.dark".hashCode()
  private val IMAGES_LIGHT_ID = "p.Images.light".hashCode()
  private val N_SINK_ID = "p.NSink(kotlin.String)".hashCode()

  /** `NSink(images?.dark)`: the receiver bound once, a null check, the getter on the bound value. */
  @Test
  fun safeCallArg_bindsItsReceiverAndReadsThroughIt() {
    val (ok, msg, produced) = compileAndProduce(freshWorkDir("condSafeCall"))
    assertTrue("compile failed: $msg", ok)
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0, OP_STORE_LOCAL, 0,
          OP_LOAD_LOCAL, 0, OP_PUSH_NULL, OP_CMP_EQ,
          OP_IF_VALUE, 0, 1,
          OP_INVOKE_COMPOSABLE_STACK, N_SINK_ID, 1,
        ),
        listOf(
          Const.Nested(OpStreamModel(intArrayOf(OP_PUSH_NULL), emptyList(), 1)),
          Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_LOCAL, 0, OP_INVOKE_GETTER, IMAGES_DARK_ID), emptyList(), 1)),
        ),
        1,
      ),
      produced.getValue("SafeCallArg"),
    )
    // Two safe calls as the arms of an `if`: each arm binds its own receiver.
    val arms = produced.getValue("SafeCallArms")
    assertTrue("the safe-call arms shape converts: $arms", arms != null && arms.ops.contains(OP_IF_VALUE))
  }

  /** `images.let { it.dark }` binds `it` to a slot; behind `?.` the let runs in the non-null arm. */
  @Test
  fun letValue_bindsItsParameterAndReadsTheBody() {
    val (ok, msg, produced) = compileAndProduce(freshWorkDir("condLet"))
    assertTrue("compile failed: $msg", ok)
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_STORE_LOCAL, 0, OP_LOAD_LOCAL, 0, OP_INVOKE_GETTER, IMAGES_DARK_ID, OP_INVOKE_COMPOSABLE_STACK, S_SINK_ID, 1),
        emptyList(),
        1,
      ),
      produced.getValue("LetGetter"),
    )
    val safeLet = produced.getValue("SafeLet")!!
    val nonNullArm = (safeLet.consts[1] as Const.Nested).stream
    assertEquals(
      "the let's parameter gets a slot of its own after the safe call's",
      listOf(OP_LOAD_LOCAL, 0, OP_STORE_LOCAL, 1, OP_LOAD_LOCAL, 1, OP_INVOKE_GETTER, IMAGES_LIGHT_ID),
      nonNullArm.ops.toList(),
    )
    assertNull("a let body with a statement before its value is not one value", produced["LetWithStatement"])
    assertNull("a return out of the enclosing function is not the let's value", produced["letReturnsOuter"])
    assertNull("only kotlin.let is inline with a block that runs once, here", produced["NotKotlinLet"])
  }

  @Test
  fun negatives_bail() {
    val (ok, msg, produced) = compileAndProduce(freshWorkDir("condBail"))
    assertTrue("compile failed: $msg", ok)
    for (fn in listOf("BailStatementIf")) {
      assertNull("$fn is unsupported → must BAIL (null), saw ${produced[fn]}", produced[fn])
    }
    val lambdaArm = produced.getValue("LambdaArmIf")
    assertTrue("a lambda-valued arm converts through op-22: $lambdaArm", lambdaArm != null && lambdaArm.ops.contains(OP_IF_VALUE))
    for (arm in lambdaArm!!.consts) {
      assertTrue("each arm pushes its lambda with op-47: $arm", ((arm as Const.Nested).stream.ops.firstOrNull()) == 47)
    }
    // A statement `if` is not converted by the value path (op-22); it goes to op-29 instead.
    val statementIf = produced.getValue("StatementIf")!!
    assertTrue(
      "a statement `if` must convert through the COMPOSABLE conditional (op-29), not op-22 — saw $statementIf",
      statementIf.ops.contains(29) && !statementIf.ops.contains(OP_IF_VALUE),
    )
  }

  // ── In-process K2 harness (same as the other producer goldens) ──

  private data class Compiled(val ok: Boolean, val messages: List<String>, val produced: Map<String, OpStreamModel?>)

  private fun compileAndProduce(workDir: File): Compiled {
    val srcDir = File(workDir, "src").apply { mkdirs() }
    val outDir = File(workDir, "classes").apply { mkdirs() }
    fixtures.forEach { (name, text) -> File(srcDir, name).writeText(text) }
    val messages = mutableListOf<String>()
    val collector = object : MessageCollector {
      override fun clear() {}
      override fun hasErrors(): Boolean = messages.any { it.startsWith("ERROR:") }
      override fun report(s: CompilerMessageSeverity, m: String, l: CompilerMessageSourceLocation?) {
        messages += "${s.name}: $m"
      }
    }
    val produced = LinkedHashMap<String, OpStreamModel?>()
    val disposable = Disposer.newDisposable("OpStreamProducerConditionalGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-producer-conditional-test-module")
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
      configuration.registerIrExtensionsForTest(ConditionalCaptureExtension(produced))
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
private class ConditionalCaptureExtension(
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
