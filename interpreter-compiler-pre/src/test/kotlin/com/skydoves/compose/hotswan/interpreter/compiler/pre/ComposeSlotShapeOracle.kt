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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.objectweb.asm.ClassReader
import org.objectweb.asm.Handle
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TypeInsnNode
import java.io.File

/**
 * # Differential oracle: the producer's model vs. what Compose actually emits
 *
 * The Android leg pushes bytecode emitted by the same Compose compiler that produced the baseline, so its
 * slot sequence is correct by construction. The iOS leg's [OpStreamProducer] runs in a pre-Compose-lowering
 * IR pass and therefore re-implements a subset of what Compose will emit. This oracle compares the two.
 * Over a corpus it:
 *  1. compiles each source with the real Compose compiler and extracts the actual group/slot sequence the
 *     lowering emits ([actualShapeOf]);
 *  2. computes what the producer predicts for the same declaration, by replaying the emitted op-stream
 *     through the runtime interpreter's documented composer contract ([predictedShapeOf]);
 *  3. diffs them ([diff]) and reports every divergence with the declaration, the index and both sequences.
 *
 * ## The comparison is static-vs-static
 *
 * Both inputs are static artifacts: a `.class` method body and an `IntArray`. A compiled `if` puts both
 * arms' replace-groups in the instruction stream; the op-stream's `OP_IF` likewise carries both arms' keys
 * and nested sub-streams. Comparing the static shapes therefore compares like with like and needs no path
 * enumeration. (At runtime exactly one arm of each executes, identically on both sides.)
 *
 * ## The alphabet ([Kind])
 *
 * Reduced to the operations that move the slot table. Everything else (`sourceInformation*`,
 * `traceEventStart/End`, `skipToGroupEnd`, arithmetic, locals) is dropped on both sides, so the sequences
 * stay short enough to read by eye.
 *
 * ## What the two sides are read from
 *
 *  * **actual**: ASM over the Compose-lowered `.class`. Every `Composer`/`ComposerKt` member call is mapped
 *    to a token; every other call whose descriptor carries a `Composer` is a [Kind.CALL] (a child group in
 *    this group's slot table). Compose's own memoization helpers are split out as [Kind.MEMO] because the
 *    producer structurally cannot see them.
 *  * **predicted**: the op-stream from `op-stream-manifest.json`, walked with the operand widths and the
 *    composer contract of the Kotlin/Native interpreter (`OpStreamInterpreter.execOps`). The mapping is
 *    recorded in [predictedShapeOf]'s table, each entry annotated with the interpreter behaviour it mirrors.
 *
 * ## Limits
 *
 *  * A [Kind.CALL] carries a name on the actual side and a funKey hash on the predicted side, so calls are
 *    compared by position and kind only, never by identity. A wrong callee at the right position is not
 *    caught here (the exit registry gates that at install time instead).
 *  * Slot counts behind a non-inline helper are invisible: `rememberComposableLambda` writes into the
 *    caller's group from inside its own body, so the caller's bytecode shows the call, not the slot. That is
 *    why [Kind.MEMO] exists: the oracle reports the memoizing construct and its position, and leaves the
 *    per-shape slot count to `ComposeMemoizationSlotCensusTest`.
 *  * Group keys are reported but never diffed: Compose derives replace-group keys from source position and
 *    the producer derives them from `"HotSwanIf|<ordinal>"`, so they are designed to differ.
 *  * A declaration the producer bailed on has no prediction at all; that is coverage, not divergence, and is
 *    reported separately.
 *
 * ## Content descent
 *
 * Stopping at a content lambda on both sides would be symmetric and therefore quiet, but blind exactly where
 * real Compose code lives: a loop inside a content sub-stream (`Column { events.forEachIndexed { … } }`)
 * would read `MATCH` because neither side said anything. So both sides walk into the content:
 *
 *  * **predicted**: after the `CALL<…>content` token for ops 6/18/37/38/39/40, [appendPredicted] recurses
 *    into the nested sub-stream(s) named by that op's operands.
 *  * **actual**: [actualShapeOf] resolves the `@Composable` lambda the caller builds for that call and
 *    splices its body window in after the call token. The creation shapes are resolved from the bytecode,
 *    not by name: an `invokedynamic` (Kotlin 2.x's default lambda codegen; the impl method is `bsmArgs[1]`),
 *    a `ComposableSingletons$<File>Kt.getLambda…()` read (the capture-free hoisted shape, resolved through
 *    that class's `<clinit>`), and a `NEW` of a lambda class (`-Xlambdas=class`). A `@Composable` lambda
 *    whose body cannot be resolved becomes [Kind.LAMBDA_UNRESOLVED], loud rather than silent, because a
 *    missed body on the actual side turns the predicted side's content into phantom `PREDICTED_ONLY` noise.
 *
 * An inline callee (`Column`/`Row`/`Box`, every foundation layout) builds no lambda at all: Compose inlines
 * the content into the caller's method, so the actual side already carries those tokens in place and only
 * the predicted side has to descend.
 *
 * Descent is opt-in at the call site ([analyze] takes the [BodyLookup]; a null one keeps the shallow
 * behaviour) so a caller can measure both and report how much of a shallow `MATCH` was agreement and how
 * much was blindness.
 */
internal object ComposeSlotShapeOracle {

  // ─────────────────────────────── the alphabet ───────────────────────────────

  /** One slot-table-moving operation. The whole comparison alphabet; see the class KDoc. */
  internal enum class Kind {
    /** `Composer.startRestartGroup`: the function's own shell, stripped from the body window. */
    START_RESTART,
    END_RESTART,
    START_REPLACE,
    END_REPLACE,
    START_MOVABLE,
    END_MOVABLE,

    /** `Composer.startDefaults`: opened for a `@Composable`/CompositionLocal-valued default parameter. */
    START_DEFAULTS,
    END_DEFAULTS,
    START_REUSABLE,
    END_REUSABLE,

    /** One slot unit: an inline `rememberedValue()` (+ its `updateRememberedValue`) or a `cache`. */
    SLOT,

    /** `Composer.changed`/`changedInstance`: a slot the interpreter provably never writes. */
    CHANGED,

    /** A Compose-inserted memoization helper (`rememberComposableLambda`, `composableLambda`, …). */
    MEMO,

    /** A call to another composable: a child group in this group's slot table. */
    CALL,

    /** `Composer.consume`: group- and slot-neutral on both sides. */
    CONSUME,

    /** Node emission (`startNode`/`createNode`/`useNode`/`endNode`). */
    NODE,

    /**
     * `Composer.endToMarker` closes 1..N groups at once (compiler-generated for a non-local return out of
     * a body with open groups). The reduced alphabet cannot express "close N", so it gets its own token
     * rather than being dropped: a reader must know that group balance is unreadable from that point on.
     */
    END_TO_MARKER,

    /**
     * `Composer.shouldExecute` (Compose 1.9+) / `Composer.getSkipping`: the restart-group shell's skip gate.
     * It is emitted exactly once, immediately after the `$dirty` prologue and immediately before the body,
     * which makes it the precise boundary marker [bodyWindow] needs.
     */
    SHELL_GATE,

    /** The op-stream inlines a private callee's body where the baseline calls it. */
    INLINE_EXPANSION,

    /**
     * A `@Composable` lambda the caller demonstrably builds, whose body the oracle could not resolve back to
     * bytecode. Emitted on the actual side during content descent so the gap is loud: the predicted side
     * descends into that content unconditionally, so a silently missing actual body would read as phantom
     * `PREDICTED_ONLY` tokens, an invented divergence.
     */
    LAMBDA_UNRESOLVED,

    /** The op-stream could not be decoded (an opcode with no known operand width). */
    UNDECODABLE,
  }

  /** One token. [key] is informational only (see the class KDoc on group keys); [detail] names the source. */
  internal data class Tok(val kind: Kind, val key: Int? = null, val detail: String? = null) {
    override fun toString(): String = buildString {
      append(
        when (kind) {
          Kind.START_RESTART -> "SRestart"
          Kind.END_RESTART -> "ERestart"
          Kind.START_REPLACE -> "SReplace"
          Kind.END_REPLACE -> "EReplace"
          Kind.START_MOVABLE -> "SMovable"
          Kind.END_MOVABLE -> "EMovable"
          Kind.START_DEFAULTS -> "SDefaults"
          Kind.END_DEFAULTS -> "EDefaults"
          Kind.START_REUSABLE -> "SReusable"
          Kind.END_REUSABLE -> "EReusable"
          Kind.SLOT -> "SLOT"
          Kind.CHANGED -> "CHANGED"
          Kind.MEMO -> "MEMO"
          Kind.CALL -> "CALL"
          Kind.CONSUME -> "CONSUME"
          Kind.NODE -> "NODE"
          Kind.END_TO_MARKER -> "E→MARKER"
          Kind.SHELL_GATE -> "GATE"
          Kind.INLINE_EXPANSION -> "INLINE"
          Kind.LAMBDA_UNRESOLVED -> "λ-UNREAD"
          Kind.UNDECODABLE -> "UNDECODABLE"
        },
      )
      if (detail != null) append('<').append(detail).append('>')
      if (key != null) append('(').append(key).append(')')
    }
  }

  // ─────────────────────────── the actual side (ASM) ───────────────────────────

  private const val COMPOSER = "androidx/compose/runtime/Composer"
  private const val COMPOSER_KT = "androidx/compose/runtime/ComposerKt"
  private const val COMPOSER_DESC = "Landroidx/compose/runtime/Composer;"

  /** The class Compose hoists every capture-free `@Composable` lambda of one file into. */
  private const val SINGLETONS_MARK = "ComposableSingletons$"

  /** The descriptor fragment that separates a hoisted-lambda field from the singleton's own `INSTANCE`. */
  private const val FUNCTION_DESC = "Lkotlin/jvm/functions/Function"

  /**
   * Bytecode the oracle may descend into: the class output the declaration under analysis was read from.
   *
   * An interface rather than a concrete index so a caller decides whether descent happens at all: a null
   * [BodyLookup] gives the shallow instrument, which makes "how much of a shallow `MATCH` was blindness"
   * measurable.
   */
  internal interface BodyLookup {
    fun clazz(internalName: String): ClassNode?
    fun method(owner: String, name: String, desc: String): MethodNode? =
      clazz(owner)?.methods?.firstOrNull { it.name == name && it.desc == desc }
  }

  /**
   * The Compose-inserted memoization helpers. These are the constructs `ComposerLambdaMemoization` adds
   * around a lambda in argument position, which the producer, running before that lowering, cannot see.
   * Recognised by simple name so a package move does not silently blind the oracle.
   */
  private val MEMO_CALLEES = setOf(
    "rememberComposableLambda",
    "composableLambda",
    "composableLambdaInstance",
    "rememberComposableLambdaN",
    "composableLambdaN",
  )

  /**
   * `Composer`/`ComposerKt` members verified slot- and group-neutral on Compose 1.11, the only members that
   * may be dropped silently. Everything else on those owners becomes [Kind.UNDECODABLE] (see [actualShapeOf]),
   * so a member that moves the slot table can never vanish from a shape unnoticed.
   *
   * `skipToGroupEnd`/`skipCurrentGroup` are the one nuance: they advance the reader past existing groups but
   * write nothing, and they appear only on skip paths (the restart shell's, and `startDefaults`') that an
   * interpreted body never takes.
   */
  private val IGNORED_COMPOSER_MEMBERS = setOf(
    "sourceInformation", "sourceInformationMarkerStart", "sourceInformationMarkerEnd",
    "skipToGroupEnd", "skipCurrentGroup", "getInserting", "getApplier",
    "getCurrentMarker", "getCompositionData", "recordSideEffect",
    "getCompoundKeyHash", "getCompositeKeyHashCode", "getRecomposeScope",
    "collectParameterInformation", "disableReusing", "enableReusing", "getDefaultsInvalid",
    // composition tracing: a side channel, never the slot table
    "isTraceInProgress", "traceEventStart", "traceEventEnd",
    // a `@ReadOnlyComposable` read of the ambient local map; opens no group and consumes no slot
    "getCurrentCompositionLocalMap",
  )

  /**
   * `ComposablesKt` accessors that thread a `Composer` but are `@ReadOnlyComposable`/`@ExplicitGroupsComposable`,
   * so group- and slot-neutral. They must be suppressed by owner + name: they are statics whose descriptor
   * carries a `Composer`, so the generic "any call with a Composer is a composable call" rule would otherwise
   * report each one as a phantom child group.
   */
  private const val COMPOSABLES_KT = "androidx/compose/runtime/ComposablesKt"
  private val IGNORED_COMPOSABLES_KT_MEMBERS = setOf(
    "getCurrentCompositeKeyHash",
    "getCurrentCompositeKeyHashCode",
    "getCurrentRecomposeScope",
    "getCurrentComposer",
    "getCurrentCompositionLocalContext",
  )

  /**
   * The token sequence of one Compose-lowered method, in bytecode order.
   *
   * A linear scan on purpose: Compose brackets each branch arm with its own replace group, so the linear
   * order already is the static group tree (see the class KDoc on static-vs-static).
   *
   * With a non-null [bodies] the scan also descends into every `@Composable` lambda the method builds (see
   * the class KDoc on content descent): each pending lambda body is spliced in directly after the call token
   * that consumes it, which is where the predicted side puts the matching content sub-stream. Pending
   * lambdas that no call consumes (the restart lambda Compose builds after `endRestartGroup` always is one)
   * are dropped, never flushed at the end.
   */
  fun actualShapeOf(m: MethodNode, bodies: BodyLookup? = null): List<Tok> =
    actualShapeOf(m, bodies, depth = 0, seen = mutableSetOf())

  private fun actualShapeOf(
    m: MethodNode,
    bodies: BodyLookup?,
    depth: Int,
    seen: MutableSet<String>,
  ): List<Tok> {
    val out = mutableListOf<Tok>()
    val insns = m.instructions.toList()
    // `@Composable` lambda bodies built but not yet consumed by a call, in creation order.
    val pending = mutableListOf<LambdaBody>()
    fun drainInto(target: MutableList<Tok>) {
      if (bodies == null || pending.isEmpty()) return
      val taken = pending.toList()
      pending.clear()
      for (body in taken) target += expandLambda(body, bodies, depth, seen)
    }
    for ((i, insn) in insns.withIndex()) {
      if (bodies != null) {
        lambdaBuiltAt(insn, bodies)?.let { pending += it }
      }
      val call = insn as? MethodInsnNode ?: continue
      when {
        call.owner == COMPOSER || call.owner == COMPOSER_KT -> {
          if (call.name in IGNORED_COMPOSER_MEMBERS) continue
          val tok = when (call.name) {
            "startRestartGroup" -> Tok(Kind.START_RESTART, precedingIntConst(insns, i))
            "endRestartGroup" -> Tok(Kind.END_RESTART)
            "startReplaceGroup", "startReplaceableGroup" ->
              Tok(Kind.START_REPLACE, precedingIntConst(insns, i))
            "endReplaceGroup", "endReplaceableGroup" -> Tok(Kind.END_REPLACE)
            "startMovableGroup" -> Tok(Kind.START_MOVABLE, precedingIntConst(insns, i))
            "endMovableGroup" -> Tok(Kind.END_MOVABLE)
            "startDefaults" -> Tok(Kind.START_DEFAULTS)
            "endDefaults" -> Tok(Kind.END_DEFAULTS)
            "startReusableGroup" -> Tok(Kind.START_REUSABLE, precedingIntConst(insns, i))
            "endReusableGroup" -> Tok(Kind.END_REUSABLE)
            // `rememberedValue()` is the slot read; the `updateRememberedValue()` that may follow is the
            // write half of the same slot, so it is folded in rather than counted twice. [lambdaMemoAt]
            // attributes the slot to its cause, which separates a producer-modellable `remember` from
            // `ComposerLambdaMemoization`'s output.
            "rememberedValue" -> Tok(Kind.SLOT, detail = lambdaMemoAt(insns, i))
            "updateRememberedValue" -> null
            "cache" -> Tok(Kind.SLOT, detail = "cache")
            "changed", "changedInstance" -> Tok(Kind.CHANGED)
            "consume" -> Tok(Kind.CONSUME)
            "startNode", "startReusableNode", "createNode", "useNode", "endNode" -> Tok(Kind.NODE)
            "shouldExecute", "getSkipping" -> Tok(Kind.SHELL_GATE)
            "endToMarker" -> Tok(Kind.END_TO_MARKER)
            // Fail loudly. `deactivateToEndGroup` (blanks every `cache` slot), `startProviders`/`endProviders`,
            // `buildContext`, `insertMovableContent` all move the slot table; dropping an unrecognized member
            // would understate a shape exactly where it matters most.
            else -> Tok(Kind.UNDECODABLE, detail = "Composer.${call.name}")
          }
          if (tok != null) out += tok
        }

        call.owner == COMPOSABLES_KT && call.name in IGNORED_COMPOSABLES_KT_MEMBERS -> Unit

        call.name in MEMO_CALLEES -> out += Tok(Kind.MEMO, detail = call.name)

        // Any other call that threads a `Composer` is a composable call: a child group here.
        COMPOSER_DESC in call.desc -> {
          out += Tok(Kind.CALL, detail = call.name)
          drainInto(out)
        }

        // Invoking a `@Composable` function-type parameter (`content()`). Compose lowers the param to a
        // `Function{N+2}` whose `invoke` is erased, so the descriptor carries no `Composer` and the branch
        // above cannot see it. Tagged distinctly because this owner cannot distinguish a composable content
        // invoke from a plain-lambda invoke; a reader must discount `fn-invoke` accordingly.
        call.name == "invoke" && (
          call.owner.startsWith("kotlin/jvm/functions/Function") ||
            call.owner.startsWith("androidx/compose/runtime/internal/ComposableLambda")
          ) -> {
          out += Tok(Kind.CALL, detail = "fn-invoke")
          drainInto(out)
        }
      }
    }
    return out
  }

  // ─────────────── the actual side, part 2: descending into a `@Composable` lambda ───────────────

  /** A `@Composable` lambda the caller builds: either a resolved body, or the fact that it could not be. */
  private data class LambdaBody(val method: MethodNode?, val id: String)

  /** How deep content descent may go before it is treated as a cycle. Real nesting in the corpus is ≤ 5. */
  private const val MAX_DESCENT_DEPTH = 10

  /**
   * Resolve a `@Composable` lambda built at [insn], or null when [insn] builds no such lambda.
   *
   * Four creation shapes, all read out of the bytecode rather than matched by name:
   *  * `invokedynamic`: Kotlin 2.x's default lambda codegen. The implementation method is the second
   *    bootstrap argument (`LambdaMetafactory`'s `implMethod`), so the body is exact, never guessed.
   *  * `ComposableSingletons$<File>Kt.getLambda…()`: the capture-free shape Compose hoists to a static,
   *    as a caller in another class reads it.
   *  * a direct `GETSTATIC` of one of that class's `Function…`-typed fields: how the same class reads its
   *    own hoisted lambdas, which is the shape a nested capture-free content lambda takes
   *    (`Container { Container { … } }`). Without it descent would stop one level early, and silently: the
   *    predicted side would keep descending and the extra tokens would read as `PREDICTED_ONLY`.
   *  * `NEW` of a lambda class: what `-Xlambdas=class` and some nested shapes still produce.
   *
   * "`@Composable`" is decided by the resolved body's descriptor carrying a `Composer`, which is what
   * separates a content lambda from an `onClick`. That test is on the body, so a plain lambda never enters
   * the pending queue and can never displace a real content splice.
   */
  private fun lambdaBuiltAt(insn: AbstractInsnNode, bodies: BodyLookup): LambdaBody? = when {
    insn is InvokeDynamicInsnNode -> {
      val impl = insn.bsmArgs.getOrNull(1) as? Handle
      if (impl == null || COMPOSER_DESC !in impl.desc) {
        null
      } else {
        LambdaBody(bodies.method(impl.owner, impl.name, impl.desc), "${impl.owner}.${impl.name}")
      }
    }

    insn is MethodInsnNode && SINGLETONS_MARK in insn.owner && insn.name.startsWith("getLambda") -> {
      val field = bodies.clazz(insn.owner)?.methods?.firstOrNull { it.name == insn.name }
        ?.instructions?.toList().orEmpty()
        .filterIsInstance<FieldInsnNode>()
        .firstOrNull { it.opcode == Opcodes.GETSTATIC && it.owner == insn.owner && FUNCTION_DESC in it.desc }
        ?.name
      val body = field?.let { singletonLambdaBody(insn.owner, it, bodies) }
      if (body != null && COMPOSER_DESC !in body.desc) null else LambdaBody(body, "${insn.owner}.${insn.name}")
    }

    insn is FieldInsnNode && insn.opcode == Opcodes.GETSTATIC &&
      SINGLETONS_MARK in insn.owner && FUNCTION_DESC in insn.desc -> {
      val body = singletonLambdaBody(insn.owner, insn.name, bodies)
      if (body != null && COMPOSER_DESC !in body.desc) null else LambdaBody(body, "${insn.owner}.${insn.name}")
    }

    insn is TypeInsnNode && insn.opcode == Opcodes.NEW -> {
      // A function type, not just any class that happens to own an `invoke`: otherwise a `new Foo()` of an
      // app class with a composable `invoke` member would enter the queue and displace a real content splice.
      val cls = bodies.clazz(insn.desc)?.takeIf { c ->
        (c.interfaces.orEmpty() + listOfNotNull(c.superName))
          .any { it.startsWith("kotlin/jvm/functions/Function") || it.startsWith("kotlin/jvm/internal/Lambda") }
      }
      val body = cls?.methods?.firstOrNull { it.name == "invoke" && COMPOSER_DESC in it.desc }
      if (body == null) null else LambdaBody(body, "${insn.desc}.invoke")
    }

    else -> null
  }

  /**
   * The body method behind `ComposableSingletons$X.<field>`.
   *
   * The field is assigned once in `<clinit>` from `composableLambdaInstance(key, tracked, <lambda>)`, so the
   * resolution is: the last lambda built before that field's `PUTSTATIC`. Both lambda codegens are followed,
   * because the singletons class is where a nested lambda most often still becomes a class of its own.
   */
  private fun singletonLambdaBody(owner: String, field: String, bodies: BodyLookup): MethodNode? {
    val cls = bodies.clazz(owner) ?: return null
    val clinit = cls.methods.firstOrNull { it.name == "<clinit>" } ?: return null
    var last: MethodNode? = null
    for (insn in clinit.instructions.toList()) {
      when {
        insn is InvokeDynamicInsnNode ->
          (insn.bsmArgs.getOrNull(1) as? Handle)?.let { last = bodies.method(it.owner, it.name, it.desc) }

        insn is TypeInsnNode && insn.opcode == Opcodes.NEW ->
          bodies.clazz(insn.desc)?.methods?.firstOrNull { it.name == "invoke" && COMPOSER_DESC in it.desc }
            ?.let { last = it }

        insn is FieldInsnNode && insn.opcode == Opcodes.PUTSTATIC && insn.name == field -> return last
      }
    }
    return null
  }

  /** One pending lambda's contribution: its body window, or the loud [Kind.LAMBDA_UNRESOLVED] marker. */
  private fun expandLambda(
    body: LambdaBody,
    bodies: BodyLookup,
    depth: Int,
    seen: MutableSet<String>,
  ): List<Tok> {
    val method = body.method
    if (method == null) return listOf(Tok(Kind.LAMBDA_UNRESOLVED, detail = body.id.substringAfterLast('/')))
    // A depth cap or a cycle is also a body the oracle did not read: reported, never silently dropped.
    if (depth >= MAX_DESCENT_DEPTH) return listOf(Tok(Kind.LAMBDA_UNRESOLVED, detail = "depth"))
    if (!seen.add(body.id)) return listOf(Tok(Kind.LAMBDA_UNRESOLVED, detail = "cycle"))
    return try {
      lambdaBodyWindow(actualShapeOf(method, bodies, depth + 1, seen))
    } finally {
      seen.remove(body.id)
    }
  }

  /**
   * The body window of a `@Composable` lambda: the analogue of [bodyWindow] for a body with no restart shell.
   *
   * `ComposableLambdaImpl.invoke` opens the group, so the lambda body itself carries only the skip gate:
   * `[checkNotNull*] [sourceInformation] [$dirty changed(scope)…] shouldExecute <body> skipToGroupEnd`. The
   * gate is the same boundary [bodyWindow] uses, for the same reason: the `$dirty` prologue belongs to the
   * calling convention, is identical on any reload, and would otherwise report a constant divergence on
   * every scoped content lambda. A body with no gate (an untracked lambda) is kept whole.
   */
  fun lambdaBodyWindow(shape: List<Tok>): List<Tok> {
    val gate = shape.indexOfFirst { it.kind == Kind.SHELL_GATE }
    val from = if (gate >= 0) gate + 1 else 0
    return shape.subList(from, shape.size).filter { it.kind != Kind.SHELL_GATE }
  }

  /** Parse one `.class` file, or null when it is not readable as one. Shared with the lambda-body probes. */
  fun readClass(file: File): ClassNode? = runCatching {
    ClassNode().also { ClassReader(file.readBytes()).accept(it, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES) }
  }.getOrNull()

  /** Every method call in [m], in order: the un-reduced view, for when a token needs to be explained. */
  fun rawCalls(m: MethodNode): List<String> =
    m.instructions.toList().filterIsInstance<MethodInsnNode>()
      .map { "${it.owner.substringAfterLast('/')}.${it.name}" }

  /**
   * The **body window** of an actual shape: what an interpreted body would have to reproduce.
   *
   * Strips the restart-group shell: the `startRestartGroup`/`endRestartGroup` pair and the `$dirty`
   * change-tracking run Compose emits immediately after the open (`if (($changed and 6) == 0) $dirty = …
   * composer.changed(p)`). That prologue belongs to the calling convention, not to the body, and is
   * identical on any reload; leaving it in would report a constant, meaningless divergence on every
   * parameterised composable.
   *
   * The boundary is the [Kind.SHELL_GATE] token (`Composer.shouldExecute`), not a count of `changed` calls.
   * Compose emits the gate exactly once, after the whole `$dirty` prologue and before the first body
   * operation. Stripping a leading `changed` run instead would also swallow the `changed(local)` slot that a
   * lambda capturing a local costs, deleting exactly what the memoization table measures: with the gate as
   * the boundary, a param-capturing lambda measures 1 and a local-capturing one measures 2.
   *
   * A composable with no restart group (`@ReadOnlyComposable`, and, as this oracle re-derives, every value
   * composable) has no shell to strip, so the window is the whole method and the absence shows up as
   * `groups == 0`.
   *
   * A leading slotted-defaults region is stripped too, because that is the injector's contract. A
   * `@Composable`/CompositionLocal-valued default makes Compose wrap every default-init in a
   * `startDefaults()…endDefaults()` group at the top of the execute branch, and
   * `ReloadableAdapterInjector`'s slotted-defaults arm keeps the native prefix through `endDefaults()`
   * byte-intact and splices after it: the interpreted body starts where the defaults group ends, reading
   * params that group has already resolved (its other arm declines the composable outright, so the
   * op-stream is never installed at all). Counting those tokens as something the prediction owes would
   * report state loss the shipped pipeline never causes. The re-derivation of the defaults group itself is
   * unaffected: it is asserted on `actualFull`, which keeps everything.
   */
  fun bodyWindow(shape: List<Tok>): List<Tok> {
    val start = shape.indexOfFirst { it.kind == Kind.START_RESTART }
    if (start < 0) return dropLeadingDefaults(shape.filter { it.kind != Kind.SHELL_GATE })
    val gate = shape.subList(start, shape.size).indexOfFirst { it.kind == Kind.SHELL_GATE }
    val from = if (gate >= 0) start + gate + 1 else start + 1
    val end = shape.indexOfLast { it.kind == Kind.END_RESTART }
    val to = if (end > from) end else shape.size
    return dropLeadingDefaults(shape.subList(from, to).filter { it.kind != Kind.SHELL_GATE })
  }

  /**
   * Drop a defaults group that opens the window, through its first `endDefaults`.
   *
   * Only a leading one, on purpose: the injector's `slottedDefaultsRegionOf` admits exactly "a
   * `shouldExecute` execute branch opening with `startDefaults()` and a single `endDefaults()`" and declines
   * anything else, so a defaults group anywhere but the front is a shape the pipeline refuses, and a
   * refusal is worth reporting, not hiding.
   */
  private fun dropLeadingDefaults(window: List<Tok>): List<Tok> {
    if (window.firstOrNull()?.kind != Kind.START_DEFAULTS) return window
    val end = window.indexOfFirst { it.kind == Kind.END_DEFAULTS }
    return if (end < 0) window else window.subList(end + 1, window.size)
  }

  /**
   * `"λ"` when the `rememberedValue()` at [index] is a **lambda-memoization** slot, else null.
   *
   * `ACTUAL_ONLY[SLOT]` reads like a producer gap (the baseline writes a slot, the op-stream does not), but
   * two very different mechanisms produce that token, with opposite consequences:
   *
   *  * a real `remember`/state slot the producer failed to model: a genuine, closeable producer defect;
   *  * a slot `ComposerLambdaMemoization` inserts for a plain (non-`@Composable`) lambda in argument
   *    position (`onClick = { }`, `Canvas { drawLine(…) }`, `Modifier.semantics { heading() }`). That pass
   *    runs after the producer's vantage, so the producer structurally cannot see it, exactly like the
   *    [Kind.MEMO] tail.
   *
   * The discriminator is exact, not a heuristic. Compose's memoization emits
   * `tmp = composer.rememberedValue(); if (invalid) { tmp = <lambda>; composer.updateRememberedValue(tmp) }`,
   * so the remembered value is built between the read and the write, and a lambda build there is
   * `invokedynamic` (Kotlin 2.x codegen) or a read of a hoisted `Function`-typed static. A plain
   * `remember { … }` cannot look like this: `remember` is inline, so its calculation is inlined into the
   * `if` and there is no lambda to build.
   */
  private fun lambdaMemoAt(insns: List<AbstractInsnNode>, index: Int): String? {
    for (i in index + 1 until minOf(insns.size, index + MEMO_WINDOW)) {
      val n = insns[i]
      when {
        // The write half: the slot's extent ends here.
        n is MethodInsnNode && n.owner == COMPOSER && n.name == "updateRememberedValue" -> return null
        // Another slot read: this one's `if` never wrote, so the extent ended without a lambda.
        n is MethodInsnNode && n.owner == COMPOSER && n.name == "rememberedValue" -> return null
        n is InvokeDynamicInsnNode -> return "λ"
        n is FieldInsnNode && n.opcode == Opcodes.GETSTATIC && FUNCTION_DESC in n.desc -> return "λ"
      }
    }
    return null
  }

  /** How far past a `rememberedValue()` its `updateRememberedValue()` may sit. Measured max in-corpus: ~30. */
  private const val MEMO_WINDOW = 80

  /** The int constant pushed nearest before [index]: a group key. */
  private fun precedingIntConst(insns: List<AbstractInsnNode>, index: Int): Int? {
    for (i in index - 1 downTo maxOf(0, index - 12)) {
      val n = insns[i]
      when {
        n is LdcInsnNode && n.cst is Int -> return n.cst as Int
        n is IntInsnNode && (n.opcode == Opcodes.BIPUSH || n.opcode == Opcodes.SIPUSH) -> return n.operand
        n is InsnNode && n.opcode in Opcodes.ICONST_M1..Opcodes.ICONST_5 -> return n.opcode - Opcodes.ICONST_0
      }
    }
    return null
  }

  // ────────────────────────── the predicted side (ops) ──────────────────────────

  /**
   * Total ints one op consumes, including its opcode, mirrored from the runtime interpreter's `execOps`
   * (`OpStreamInterpreter.kt`), which is the only authority on the encoding. Two ops are variable-width and
   * read their count from the stream: `OP_INVOKE_COMPOSABLE` (`3 + argCount`) and
   * `OP_INVOKE_COMPOSABLE_MULTI_CONTENT` (`3 + 2n`). An opcode absent from this table makes the whole
   * stream [Kind.UNDECODABLE] rather than silently mis-walked, since a mis-walk would invent divergences.
   */
  internal fun opWidth(ops: IntArray, i: Int): Int? = when (ops[i]) {
    OP_POP, OP_RETURN_VALUE, OP_PUSH_DEFAULT_OMITTED, OP_NOT, OP_CMP_EQ, OP_CMP_NE, OP_PUSH_NULL,
    OP_END_REPLACE_GROUP, OP_END_MOVABLE_GROUP, OP_RETURN,
    -> 1

    OP_REMEMBER_STATE, OP_EMIT, OP_REMEMBER_VALUE, OP_LOAD_CONST, OP_LOAD_PARAM,
    OP_CONSUME_COMPOSITION_LOCAL, OP_INVOKE_GETTER, OP_STORE_LOCAL, OP_LOAD_LOCAL,
    OP_REMEMBER_STATE_CONST, OP_ELVIS, OP_START_REPLACE_GROUP, OP_START_MOVABLE_GROUP,
    OP_INVOKE_PARAM_CONTENT, OP_REMEMBER_VALUE_SLOT, OP_BUILD_LIST, OP_BUILD_SET, OP_INVOKE_SETTER,
    OP_INVOKE_FUNCTION_VALUE, OP_INVOKE_CONTENT_VALUE,
    -> 2

    OP_INVOKE_EMIT, OP_INVOKE_COMPOSABLE_CONTENT, OP_INVOKE_COMPOSABLE_STACK, OP_INVOKE_REGISTERED,
    OP_INVOKE_COMPOSABLE_VALUE, OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, OP_MAKE_LAMBDA,
    OP_INVOKE_INLINE_COMPOSABLE, OP_IF_VALUE, OP_REMEMBER_KEYED_VALUE_SLOT, OP_PUSH_PLAIN_LAMBDA0,
    OP_CONTENT_LAMBDA_KEY,
    -> 3

    OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED, OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED,
    OP_INVOKE_COMPOSABLE_CONTENT_SCOPED2, OP_PUSH_SUSPEND_LAMBDA, OP_PUSH_PLAIN_LAMBDA_N,
    OP_REPEAT, OP_LOAD_LITERAL,
    -> 4

    OP_IF, OP_FOREACH, OP_MAKE_COMPOSABLE_LAMBDA -> 5
    OP_INVOKE_COMPOSABLE -> 3 + (ops.getOrNull(i + 2) ?: return null)
    OP_INVOKE_COMPOSABLE_MULTI_CONTENT -> 3 + 2 * (ops.getOrNull(i + 2) ?: return null)
    // `[48, n, d0 … d(n-1)]`: the memo operand names its slots, so it is variable-width, and its count
    // operand sits at i+1 rather than i+2 like ops 4/37.
    OP_MEMO_SLOTS -> 2 + (ops.getOrNull(i + 1) ?: return null)
    else -> null
  }

  /**
   * The composer operations the Kotlin/Native interpreter will perform for [stream], in order.
   *
   * Every arm below is the interpreter's observed behaviour, not an inference:
   *
   * | ops | composer effect | why |
   * |---|---|---|
   * | 1, 5, 17, 34, 36 | ONE [Kind.SLOT] | each does exactly one `rememberedValue()` (+ conditional `updateRememberedValue`) |
   * | 27/28, 31/32 | the group tokens | direct `startReplaceGroup`/`startMovableGroup` |
   * | 29 (`OP_IF`) | a replace group per arm | the runtime opens the taken arm's group; statically both arms are present |
   * | 30 (`OP_FOREACH`) | ONE replace group around the whole loop, or NONE | conditional on the key operand (see the arm) |
   * | 49 (`OP_REPEAT`) | identical to op-30 | the count driver changes nothing about groups; shares op-30's arm |
   * | 4, 9, 14, 6, 18, 33, 37, 38, 39, 40 | [Kind.CALL] | the callee's own lowering supplies its group |
   * | 20 (`OP_INVOKE_INLINE_COMPOSABLE`) | [Kind.INLINE_EXPANSION] + the nested body in this frame | `runOps(nested, …, c, …)` |
   * | 10 | [Kind.CONSUME] | `consume` opens no group |
   * | 19, 42, 46, 47 (every lambda push) | **nothing** | "no composer interaction, slot-neutral" |
   * | 53 (`OP_MAKE_COMPOSABLE_LAMBDA`) | ONE [Kind.MEMO] when cached, else nothing | a cached one writes `rememberComposableLambda`'s slot |
   * | 52 over a local an op-53 filled | [Kind.CALL], then (descending) the lambda's body | its invoke runs the body there |
   * | 48 (`OP_MEMO_SLOTS`) | one token per slot, kind from the descriptor ([Kind.CHANGED] / [Kind.SLOT] / [Kind.MEMO]) | the memoization slots the producer pays for the pushes above |
   * | everything else | nothing | pure value-stack / locals |
   *
   * Content sub-streams (ops 6/18/37/38/39/40) are walked when [descendContent]; see the class KDoc on
   * content descent, and [contentStreamsOf] for the per-op operand layout. Lambda sub-streams (19/42/46/47)
   * are never walked on either side: those are plain lambdas, slot-neutral by contract, and their bodies are
   * non-composable methods the actual side does not tokenize either.
   */
  fun predictedShapeOf(stream: OpStreamJson, descendContent: Boolean = false): List<Tok> {
    val out = mutableListOf<Tok>()
    appendPredicted(stream, out, depth = 0, descendContent = descendContent)
    return out
  }

  private fun appendPredicted(
    stream: OpStreamJson,
    out: MutableList<Tok>,
    depth: Int,
    descendContent: Boolean = false,
  ) {
    if (depth > 24) {
      out += Tok(Kind.UNDECODABLE, detail = "depth")
      return
    }
    val ops = stream.ops
    // The op-53 body a local slot holds, and the one the previous op pushed: a direct `c()` (op-52 over that local)
    // splices the body where it runs, as the actual side splices the lambda it invokes.
    val lambdaSlots = HashMap<Int, Int>()
    var pushedLambda: Int? = null
    var i = 0
    while (i < ops.size) {
      val width = opWidth(ops, i)
      if (width == null || width <= 0 || i + width > ops.size) {
        out += Tok(Kind.UNDECODABLE, detail = "op=${ops[i]}@$i")
        return
      }
      val underTop = pushedLambda
      pushedLambda = when (ops[i]) {
        OP_MAKE_COMPOSABLE_LAMBDA -> ops[i + 1]
        OP_LOAD_LOCAL -> lambdaSlots[ops[i + 1]]
        else -> null
      }
      when (val op = ops[i]) {
        OP_STORE_LOCAL -> if (underTop != null) lambdaSlots[ops[i + 1]] = underTop else lambdaSlots.remove(ops[i + 1])
        OP_REMEMBER_STATE, OP_REMEMBER_VALUE, OP_REMEMBER_STATE_CONST, OP_REMEMBER_VALUE_SLOT,
        OP_REMEMBER_KEYED_VALUE_SLOT,
        -> out += Tok(Kind.SLOT, detail = "op$op")

        // `[48, n, d0 … d(n-1)]`: the memoization slots the producer pays on behalf of
        // `ComposerLambdaMemoization`, one token per slot (not one per site). The actual side tokenizes one
        // `rememberedValue()`/`changed()` per slot, so a single token would align a 2-slot operand against
        // one actual slot and read MATCH on a body that is still one slot short.
        //
        // The kind comes from the descriptor because [diff] pairs tokens by kind, and the actual side spells
        // a memoization site with the kind of the mechanism: `Kind.CHANGED` for each
        // `Composer.changed(capture)` slot, `Kind.SLOT` (rendered `SLOT<λ>`) for a plain lambda's cache,
        // `Kind.MEMO` for a `rememberComposableLambda` cache. A count-only operand could emit only
        // `count × Kind.MEMO` and could never cancel the `SLOT<λ>` rows.
        //
        // Inert on this JVM oracle, whose conversions carry no `MemoModel`; mirrored so a stream that pays the
        // slots is measured rather than walked past.
        OP_MEMO_SLOTS -> {
          val n = ops[i + 1].coerceIn(0, 64)
          for (k in 0 until n) {
            out += when (ops.getOrNull(i + 2 + k)) {
              MEMO_SLOT_CACHE_COMPOSABLE -> Tok(Kind.MEMO, detail = "op48-memo")
              // The adapter's re-init arm is a `Composer.changed(<salt>)` slot like a capture's.
              MEMO_SLOT_ARM -> Tok(Kind.CHANGED, detail = "op48-arm")
              // A capture's `Composer.changed(...)` slot: any non-negative descriptor is a value-stack depth.
              else -> Tok(Kind.CHANGED, detail = "op48-capture")
            }
          }
        }

        OP_START_REPLACE_GROUP -> out += Tok(Kind.START_REPLACE, ops[i + 1])
        OP_END_REPLACE_GROUP -> out += Tok(Kind.END_REPLACE)
        OP_START_MOVABLE_GROUP -> out += Tok(Kind.START_MOVABLE, ops[i + 1])
        OP_END_MOVABLE_GROUP -> out += Tok(Kind.END_MOVABLE)

        OP_IF -> {
          out += Tok(Kind.START_REPLACE, ops[i + 1], "then")
          stream.nested(ops[i + 2])?.let { appendPredicted(it, out, depth + 1, descendContent) }
          out += Tok(Kind.END_REPLACE)
          out += Tok(Kind.START_REPLACE, ops[i + 3], "else")
          stream.nested(ops[i + 4])?.let { appendPredicted(it, out, depth + 1, descendContent) }
          out += Tok(Kind.END_REPLACE)
        }

        // The loop's enclosing group is coalescable on both sides: the producer writes
        // `OpStreamProducer.LOOP_GROUP_NONE` into the key operand for a loop Compose would leave ungrouped,
        // and the interpreter then opens neither end. Reading the operand, rather than assuming a group,
        // keeps this oracle able to report the disagreement instead of hiding it: a producer that realizes
        // a group Compose did not still shows up here as PREDICTED_ONLY[START_REPLACE,END_REPLACE].
        // op-49 is op-30 with a count driver: the same coalescable enclosing group, the same key operand
        // at the same offset, the same nested body const at the same offset. One arm, so a group divergence
        // can never be reported for one loop kind and hidden for the other.
        OP_FOREACH, OP_REPEAT -> {
          val grouped = ops[i + 1] != OpStreamProducer.LOOP_GROUP_NONE
          if (grouped) out += Tok(Kind.START_REPLACE, ops[i + 1], "loop")
          stream.nested(ops[i + 2])?.let { appendPredicted(it, out, depth + 1, descendContent) }
          if (grouped) out += Tok(Kind.END_REPLACE)
        }

        // Value conditionals run in the same frame with no group (slot-neutral by construction).
        OP_IF_VALUE -> {
          stream.nested(ops[i + 1])?.let { appendPredicted(it, out, depth + 1, descendContent) }
          stream.nested(ops[i + 2])?.let { appendPredicted(it, out, depth + 1, descendContent) }
        }
        OP_ELVIS -> stream.nested(ops[i + 1])?.let { appendPredicted(it, out, depth + 1, descendContent) }

        OP_INVOKE_INLINE_COMPOSABLE -> {
          out += Tok(Kind.INLINE_EXPANSION)
          stream.nested(ops[i + 1])?.let { appendPredicted(it, out, depth + 1, descendContent) }
        }

        OP_INVOKE_COMPOSABLE, OP_INVOKE_COMPOSABLE_STACK, OP_INVOKE_COMPOSABLE_VALUE ->
          out += Tok(Kind.CALL, ops[i + 1])

        OP_INVOKE_COMPOSABLE_CONTENT, OP_INVOKE_COMPOSABLE_CONTENT_SCOPED,
        OP_INVOKE_COMPOSABLE_MULTI_CONTENT, OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED,
        OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED, OP_INVOKE_COMPOSABLE_CONTENT_SCOPED2,
        -> {
          out += Tok(Kind.CALL, ops[i + 1], "content")
          // The content runs inside the callee's group, so it is emitted after the call token, which is
          // exactly where `actualShapeOf` splices the matching lambda body. See the class KDoc.
          if (descendContent) {
            for (idx in contentStreamsOf(op, ops, i)) {
              stream.nested(idx)?.let { appendPredicted(it, out, depth + 1, true) }
            }
          }
        }

        OP_INVOKE_PARAM_CONTENT -> out += Tok(Kind.CALL, detail = "param-content")
        OP_INVOKE_CONTENT_VALUE -> {
          out += Tok(Kind.CALL, detail = "content-value")
          if (descendContent && ops[i + 1] == 0 && underTop != null) {
            stream.nested(underTop)?.let { appendPredicted(it, out, depth + 1, true) }
          }
        }
        // A cached local lambda is `rememberComposableLambda`'s slot, which the actual side spells MEMO; an uncached
        // one is a static read. Its body runs where it is invoked, in its own restart group, so it is not walked here.
        OP_MAKE_COMPOSABLE_LAMBDA -> if (ops[i + 3] == 1) out += Tok(Kind.MEMO, detail = "op53")
        OP_CONSUME_COMPOSITION_LOCAL -> out += Tok(Kind.CONSUME)
        // Ops 2/3 (`OP_EMIT`/`OP_INVOKE_EMIT`) are testbed-only: the producer never emits them, and the
        // interpreter's arms write a sink field without touching the composer. So they map to nothing, and
        // every NODE in a diff is necessarily ACTUAL_ONLY, which is correct: the interpreter cannot emit nodes.
        else -> Unit // value-stack / locals / lambda pushes: composer-neutral by contract
      }
      i += width
    }
  }

  /**
   * The const-pool indices of the content sub-streams an op at [i] carries. The operand layouts are
   * mirrored from `OpStreamProducer`'s emission sites (the only authority; the runtime reads the same
   * positions):
   *
   * | op | encoding |
   * |---|---|
   * | 6 / 18 | `[op, calleeId, nestedConstIdx]` |
   * | 38 / 39 / 40 | `[op, calleeId, nestedConstIdx, capCount]` (the capture pushes precede the op) |
   * | 37 | `[37, calleeId, n, (slotArity, nestedConstIdx)×n]` |
   */
  private fun contentStreamsOf(op: Int, ops: IntArray, i: Int): List<Int> = when (op) {
    OP_INVOKE_COMPOSABLE_MULTI_CONTENT -> {
      val n = ops.getOrNull(i + 2) ?: 0
      (0 until n).mapNotNull { k -> ops.getOrNull(i + 4 + 2 * k) }
    }
    else -> listOfNotNull(ops.getOrNull(i + 2))
  }

  // ─────────────────────────────── the diff ───────────────────────────────

  /** One aligned edit between the two shapes. */
  internal data class Edit(val side: Side, val index: Int, val tok: Tok) {
    enum class Side { ACTUAL_ONLY, PREDICTED_ONLY }
  }

  /**
   * A classic LCS diff over token kind (keys and details are informational; see the class KDoc). [index] on
   * each edit is the position in the actual sequence, which is the coordinate a reader needs: it is where in
   * the compiled body the interpreted body starts saying something else.
   */
  fun diff(predicted: List<Tok>, actual: List<Tok>): List<Edit> {
    val n = predicted.size
    val m = actual.size
    val lcs = Array(n + 1) { IntArray(m + 1) }
    for (a in n - 1 downTo 0) {
      for (b in m - 1 downTo 0) {
        lcs[a][b] = if (predicted[a].kind == actual[b].kind) {
          lcs[a + 1][b + 1] + 1
        } else {
          maxOf(lcs[a + 1][b], lcs[a][b + 1])
        }
      }
    }
    val edits = mutableListOf<Edit>()
    var a = 0
    var b = 0
    while (a < n && b < m) {
      when {
        predicted[a].kind == actual[b].kind -> {
          a++
          b++
        }
        lcs[a + 1][b] >= lcs[a][b + 1] -> {
          edits += Edit(Edit.Side.PREDICTED_ONLY, b, predicted[a])
          a++
        }
        else -> {
          edits += Edit(Edit.Side.ACTUAL_ONLY, b, actual[b])
          b++
        }
      }
    }
    while (a < n) {
      edits += Edit(Edit.Side.PREDICTED_ONLY, m, predicted[a])
      a++
    }
    while (b < m) {
      edits += Edit(Edit.Side.ACTUAL_ONLY, b, actual[b])
      b++
    }
    return edits
  }

  // ─────────────────────────── the per-declaration finding ───────────────────────────

  /**
   * The oracle's verdict for one declaration. [label] is derived mechanically from [edits]: it names what
   * the diff found, never what the reader hoped to find, so this harness re-derives known divergences
   * instead of confirming them.
   */
  internal data class Finding(
    val key: String,
    val owner: String,
    val predicted: List<Tok>,
    val actual: List<Tok>,
    val actualFull: List<Tok>,
    val edits: List<Edit>,
    val hasRestartGroup: Boolean,
    val returnsValue: Boolean,
    val rawCalls: List<String>,
  ) {
    val actualGroupOpens: Int get() = actualFull.count { it.kind.name.startsWith("START_") }
    val diverges: Boolean get() = edits.isNotEmpty()

    /** How many leading tokens agree, kind-for-kind. */
    val commonPrefix: Int
      get() {
        var k = 0
        while (k < predicted.size && k < actual.size && predicted[k].kind == actual[k].kind) k++
        return k
      }

    /**
     * **Prefix-aligned**: one sequence is a kind-wise prefix of the other, so every divergence is a pure
     * tail. This is the relation the runtime gate uses (`SlotKeyDiffer.ownSlotsAlignWith`), so a finding
     * that is prefix-aligned is one the runtime admits; a finding that is not is one it reverts.
     */
    val prefixAligned: Boolean
      get() = edits.isNotEmpty() && (commonPrefix == predicted.size || commonPrefix == actual.size)

    /**
     * The machine-derived label: `<SIDE>[<kinds>] @<position>`, plus the structural facts (`no-group`,
     * `value`) that are properties of a single side and therefore cannot appear as an edit.
     */
    val label: String
      get() = buildString {
        if (!hasRestartGroup && actualGroupOpens == 0) {
          append("NO-GROUP")
          if (returnsValue) append("/value")
          if (edits.isNotEmpty()) append(" + ")
        }
        if (edits.isEmpty()) {
          if (isEmpty()) append("MATCH")
          return@buildString
        }
        append(labelOf(edits, prefixAligned, commonPrefix))
      }

    fun render(): String = buildString {
      append("── ").append(key).append("   [").append(owner).append("]\n")
      append("   predicted : ").append(predicted.joinToString(" ")).append('\n')
      append("   actual    : ").append(actual.joinToString(" ")).append('\n')
      if (actualFull.size != actual.size) {
        append("   actual/raw: ").append(actualFull.joinToString(" ")).append('\n')
      }
      append("   verdict   : ").append(label).append('\n')
      for (e in edits) {
        append("     · ").append(e.side).append(" @actual[").append(e.index).append("] ")
          .append(e.tok).append('\n')
      }
    }
  }

  /**
   * `<SIDE>[<kinds>] @<position>`: the machine-derived name of a divergence, from the edits alone. Shared
   * with callers that need to label a filtered edit set (for example, after separating a known provenance
   * class from the residual signal).
   */
  fun labelOf(edits: List<Edit>, prefixAligned: Boolean, commonPrefix: Int): String {
    if (edits.isEmpty()) return "MATCH"
    return editKinds(edits) + if (prefixAligned) " @tail" else " @index=$commonPrefix"
  }

  /** The `<SIDE>[<kinds>]` half of [labelOf], with no positional suffix; see [gateVerdict]'s `where`. */
  fun editKinds(edits: List<Edit>): String =
    if (edits.isEmpty()) {
      "MATCH"
    } else {
      edits.groupBy { it.side }.entries.joinToString(" & ") { (side, es) ->
        val kinds = es.groupingBy { it.tok.kind }.eachCount().entries
          .sortedBy { it.key.ordinal }
          .joinToString(",") { (k, c) -> if (c == 1) "$k" else "$k×$c" }
        "$side[$kinds]"
      }
    }

  // ────────────────── the device's verdict, re-derived statically ──────────────────

  /**
   * The four token kinds the producer structurally cannot model at its vantage, each with a named mechanism:
   *
   *  * [Kind.MEMO] / [Kind.CHANGED]: `ComposerLambdaMemoization` rewrites a lambda in argument position
   *    into `remember(captures) { … }` (+ a `Composer.changed(capture)` per capture the enclosing `$dirty`
   *    does not carry). That pass runs after the producer's IR vantage, so the producer models the slots
   *    rather than seeing them (`OpStreamProducer.lambdaMemoOps`, the adapted lowering, Kotlin/Native), and
   *    this JVM oracle's conversions carry no model at all.
   *  * [Kind.NODE]: the interpreter emits no nodes at all (ops 2/3 are testbed-only), so every node in a
   *    diff is necessarily `ACTUAL_ONLY`; it is a representation difference (the inline layout the producer
   *    models as one `CALL`), not a producer defect.
   *  * [Kind.INLINE_EXPANSION]: the producer inlines a private callee's body where the baseline calls it.
   *    Same class: one side names the construct, the other names its expansion.
   *
   * Separated so a row whose whole residual is these four is not counted as damage. They still take part in
   * [gateVerdict], because on the device those slots are physically in the table and a reloaded `remember`
   * that lands on one is displaced, which is what `MemoizedLambdaGateTest` pins.
   */
  val STRUCTURAL_KINDS: Set<Kind> = setOf(Kind.MEMO, Kind.CHANGED, Kind.NODE, Kind.INLINE_EXPANSION)

  /** The kinds that consume one of the enclosing group's own slots: the run `SlotKeyDiffer` compares. */
  private val OWN_SLOT_KINDS = setOf(Kind.SLOT, Kind.CHANGED, Kind.MEMO)

  /** What the device's install gate would do with a reload of this shape. */
  internal enum class Gate {
    /** No edits at all. */
    MATCH,

    /** `ownSlotsAlignWith` holds and the group skeletons agree: the device keeps this reload. */
    ADMITTED,

    /**
     * The interpreted body's own-slot run outlives the baseline's with an equal common prefix: the
     * canonical "remembered one time too many". Refused, and `displacesBaselineSlots` is false, so putting
     * the compiled body back is a complete restoration.
     */
    REVERTED,

    /**
     * Either the runs part company inside the baseline's extent (the reloaded body wrote over a slot the
     * compiled body reads, so the revert itself hands that read a foreign value: `displacesBaselineSlots`),
     * or the group skeletons differ, which the runtime gate cannot see at all: Compose discards the
     * re-identified subtree and every `remember` in it resets, with the gate reporting a clean reload. An
     * unconditional loop group is that second shape, and it is why `SlotKeyDiffer`'s own KDoc says a
     * construct that opens groups must be gated by a compile-time differential rather than by the runtime
     * comparison.
     */
    CORRUPTING,

    /** A body window whose group balance is unreadable (`endToMarker` closes N groups at once). */
    INCONCLUSIVE,
  }

  /** [gate] plus where it was decided, in own-slot indices (the device's `firstOwnSlotDivergence`). */
  internal data class GateVerdict(val gate: Gate, val where: String)

  /**
   * The own-slot run of one body window: the [OWN_SLOT_KINDS] tokens at nesting depth 0.
   *
   * Depth matters, which is why this is not a filter. A slot inside a nested group belongs to that group's
   * table, not this one: `SlotKeyDiffer.ownSlotSignature` compares the roots of the captured subtrees and
   * nothing below them, and its KDoc states the nested case as a known, deliberate residual.
   * Returned with [readable] false when the balance cannot be trusted ([Kind.END_TO_MARKER] closes an
   * unknowable number of groups), because a wrong depth would silently promote a nested slot into the run.
   */
  internal data class OwnSlotRun(val run: List<Kind>, val readable: Boolean)

  internal fun ownSlotRun(shape: List<Tok>): OwnSlotRun {
    val run = mutableListOf<Kind>()
    var depth = 0
    var readable = true
    for (t in shape) {
      when {
        t.kind == Kind.END_TO_MARKER -> readable = false
        t.kind.name.startsWith("START_") -> depth++
        t.kind.name.startsWith("END_") -> depth--
        depth == 0 && t.kind in OWN_SLOT_KINDS -> run += t.kind
      }
      if (depth < 0) readable = false
    }
    return OwnSlotRun(run, readable && depth == 0)
  }

  /** Every group open/close in order, at every depth: the shape the runtime gate is blind to. */
  internal fun groupSkeleton(shape: List<Tok>): List<Kind> =
    shape.map { it.kind }.filter { it.name.startsWith("START_") || it.name.startsWith("END_") }

  /**
   * **The verdict, re-derived from `SlotKeyDiffer` rather than invented here.**
   *
   * The runtime gate's rule is `ownSlotsAlignWith`: the reloaded body's own-slot run must be a prefix of the
   * baseline's. Which side is which is the entire content of the rule, so this keys on [Edit.side], not just
   * on the token kinds present: `ACTUAL_ONLY[SLOT]` (the interpreted body omits a compiler-synthesized tail
   * slot, which the gate admits) and `PREDICTED_ONLY[SLOT]` (the interpreted body invents a slot the source
   * does not own, the canonical corruption) have different severities.
   *
   * Here `predicted` is the reloaded body and `actual` is the compiled baseline, so the mapping is direct:
   *
   * | relation of the two own-slot runs | `SlotKeyDiffer` | [Gate] |
   * |---|---|---|
   * | equal at every index of the shorter, predicted no longer | `ownSlotsAlignWith` = true | [Gate.ADMITTED] |
   * | equal at every common index, predicted longer | aligns = false, `displacesBaselineSlots` = false | [Gate.REVERTED] |
   * | differs at some common index | aligns = false, `displacesBaselineSlots` = true | [Gate.CORRUPTING] |
   *
   * A group-skeleton difference under an aligned run is the runtime gate's documented blind spot, so it is
   * [Gate.CORRUPTING] too, marked `silent`.
   *
   * One weakening: the device compares slot types (`ownSlotTypes`); this compares token kinds. Two `SLOT`s
   * holding different types read equal here and diverge there, so this is a lower bound on divergence: it
   * can miss, never invent.
   */
  internal fun gateVerdict(predicted: List<Tok>, actual: List<Tok>, edits: List<Edit>): GateVerdict {
    if (edits.isEmpty()) return GateVerdict(Gate.MATCH, "")
    val p = ownSlotRun(predicted)
    val a = ownSlotRun(actual)
    if (!p.readable || !a.readable) return GateVerdict(Gate.INCONCLUSIVE, "@own-slot-balance-unreadable")
    for (k in 0 until minOf(p.run.size, a.run.size)) {
      if (p.run[k] != a.run[k]) {
        return GateVerdict(Gate.CORRUPTING, "@own-slot=$k reloaded=${p.run[k]} baseline=${a.run[k]}")
      }
    }
    if (p.run.size > a.run.size) {
      return GateVerdict(Gate.REVERTED, "@own-slot=${a.run.size} invented=${p.run.size - a.run.size}")
    }
    val ps = groupSkeleton(predicted)
    val `as` = groupSkeleton(actual)
    if (ps != `as`) {
      val at = (0..minOf(ps.size, `as`.size)).firstOrNull { it == minOf(ps.size, `as`.size) || ps[it] != `as`[it] }
      return GateVerdict(Gate.CORRUPTING, "silent group-shape @group=$at reloaded=${ps.size} baseline=${`as`.size}")
    }
    return GateVerdict(
      Gate.ADMITTED,
      if (p.run.size == a.run.size) "@own-slots-equal=${p.run.size}" else "@omits-${a.run.size - p.run.size}-tail-slot(s)",
    )
  }

  /**
   * Build the finding for one declaration; [method] is the Compose-lowered method for [key].
   *
   * A non-null [bodies] turns on content descent on both sides at once (see the class KDoc), never one side
   * alone, because a one-sided descent invents divergences rather than finding them.
   */
  fun analyze(
    key: String,
    owner: String,
    method: MethodNode,
    stream: OpStreamJson,
    bodies: BodyLookup? = null,
  ): Finding {
    val full = actualShapeOf(method, bodies)
    val window = bodyWindow(full)
    val predicted = predictedShapeOf(stream, descendContent = bodies != null)
    return Finding(
      key = key,
      owner = owner,
      predicted = predicted,
      actual = window,
      actualFull = full,
      edits = diff(predicted, window),
      hasRestartGroup = full.any { it.kind == Kind.START_RESTART },
      returnsValue = !method.desc.endsWith(")V"),
      rawCalls = rawCalls(method),
    )
  }

  // ──────────────────────── the class index (actual-side lookup) ────────────────────────

  /**
   * Every Compose-lowered method under a class-output root, indexed so a producer `stableKey`
   * (`"<fqName>(<loweredParamTypeFqns>)"`) can be resolved back to the bytecode it predicts.
   *
   * The key alone does not name the class: a top-level `fun demo.Foo` has fq-name `demo.Foo` while its
   * bytecode lives in `demo/ScreenKt`. So the index resolves by (simple name, source-param count) within the
   * key's package, and reports an ambiguity rather than guessing.
   *
   * It doubles as the [BodyLookup] for content descent: descent must read the lambda bodies of the same
   * class output the declaration was resolved in, or it would compare a body from one target against a
   * lowering from another.
   */
  internal class ClassIndex(roots: List<File>) : BodyLookup {
    /** simpleName → the composable methods with that name. */
    private val byName = mutableMapOf<String, MutableList<Entry>>()

    /** Every class under the roots, by internal name: the descent target set. */
    private val byInternalName = mutableMapOf<String, ClassNode>()

    override fun clazz(internalName: String): ClassNode? = byInternalName[internalName]

    internal data class Entry(val owner: String, val method: MethodNode) {
      val pkg: String get() = owner.substringBeforeLast('/', "").replace('/', '.')

      /** Source params = declared params minus the trailing Compose-synthetic `$composer`/`$changed`/`$default`. */
      val sourceParamCount: Int by lazy {
        val types = parseDescriptorArgs(method.desc)
        val composerAt = types.indexOfFirst { it == COMPOSER_DESC }
        if (composerAt >= 0) composerAt else types.size
      }
    }

    init {
      for (root in roots) {
        if (!root.isDirectory) continue
        root.walkTopDown().filter { it.isFile && it.extension == "class" }
          .forEach { f ->
            runCatching {
              val node = ClassNode()
              ClassReader(f.readBytes()).accept(node, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
              byInternalName[node.name] = node
              for (m in node.methods) {
                if (COMPOSER_DESC !in m.desc) continue
                // A value-class parameter mangles the JVM name to `<name>-<hash>`; index under the base name.
                byName.getOrPut(m.name.substringBefore('-')) { mutableListOf() } += Entry(node.name, m)
              }
            }
          }
      }
    }

    val size: Int get() = byName.values.sumOf { it.size }

    /** Resolve [stableKey] to its lowered method, or null with [why] filled in. */
    fun resolve(stableKey: String): Resolution {
      val fq = stableKey.substringBefore('(')
      val simple = fq.substringAfterLast('.')
      val prefix = fq.substringBeforeLast('.', "")
      val params = stableKey.substringAfter('(').removeSuffix(")")
      val paramCount = if (params.isBlank()) 0 else params.split(',').size

      val named = byName[simple].orEmpty()
      if (named.isEmpty()) return Resolution(null, "no lowered method named `$simple`")
      // A member function's owner IS the prefix; a top-level function lives in some `<File>Kt` in that package.
      val scoped = named.filter { it.owner.replace('/', '.') == prefix || it.pkg == prefix }
      val pool = scoped.ifEmpty { named }
      val exact = pool.filter { it.sourceParamCount == paramCount }
      if (exact.isEmpty()) {
        return Resolution(
          null,
          "no `$simple` with $paramCount source param(s); saw ${pool.map { it.sourceParamCount }}",
        )
      }
      if (exact.size == 1) return Resolution(exact.single(), null)

      // The instrumented-app case: `:interpreter-compiler` splits an adapted composable. The shipped
      // `<File>Kt.Foo` becomes a thin `Interpreter.dispatch(…)` stub and the real Compose-lowered body moves
      // to `<File>Kt_INTERP.Foo`. Both carry a `Composer`, so both match by name and arity, and reading the
      // stub would report an empty actual shape for every declaration in the app. Pick by content: whichever
      // copy actually carries the Compose lowering (most `Composer` interactions), tie-broken toward the
      // shipped class.
      val richest = exact.maxOf { composerDensity(it.method) }
      val best = exact.filter { composerDensity(it.method) == richest }
      return when {
        richest == 0 -> Resolution(null, "ambiguous: no candidate for `$simple`/$paramCount touches a Composer")
        best.size == 1 -> Resolution(best.single(), null)
        else -> Resolution(
          best.firstOrNull { !it.owner.endsWith(SHADOW_SUFFIX) } ?: best.first(),
          null,
        )
      }
    }

    /** How many `Composer`/`ComposerKt` calls [m] makes: the "is this the real body?" discriminator. */
    private fun composerDensity(m: MethodNode): Int =
      m.instructions.toList().count {
        it is MethodInsnNode && (it.owner == COMPOSER || it.owner == COMPOSER_KT)
      }

    internal data class Resolution(val entry: Entry?, val why: String?)

    internal companion object {
      /** `:interpreter-compiler`'s split-out body class; see the `resolve` KDoc on the instrumented case. */
      const val SHADOW_SUFFIX: String = "_INTERP"
    }
  }

  /** Split a method descriptor's argument list into JVM type descriptors. */
  private fun parseDescriptorArgs(desc: String): List<String> {
    val out = mutableListOf<String>()
    var i = 1
    while (i < desc.length && desc[i] != ')') {
      val start = i
      while (desc[i] == '[') i++
      if (desc[i] == 'L') {
        i = desc.indexOf(';', i) + 1
      } else {
        i++
      }
      out += desc.substring(start, i)
    }
    return out
  }

  // ─────────────────────────── op-stream manifest (JSON) ───────────────────────────

  /** One `composables[]` entry, with its const pool resolved enough to follow nested streams. */
  internal class OpStreamJson(
    val funKey: Int,
    val ops: IntArray,
    private val consts: List<Any?>,
    val valueParamCount: Int,
  ) {
    /** The nested sub-stream at const index [idx], or null when the operand does not name one. */
    fun nested(idx: Int): OpStreamJson? = consts.getOrNull(idx) as? OpStreamJson

    /** Every nested sub-stream in this stream's const pool, in pool order. */
    val nestedStreams: List<OpStreamJson> get() = consts.filterIsInstance<OpStreamJson>()

    /** The const at [idx] as the manifest holds it (a number, a string, a nested stream), or null. */
    fun const(idx: Int): Any? = consts.getOrNull(idx)
  }

  /** The parsed manifest: streams by funKey, plus the declaration roster. */
  internal class Manifest(
    val streams: Map<Int, OpStreamJson>,
    val decls: List<Decl>,
    val module: String,
    val status: String,
  ) {
    internal data class Decl(val key: String, val fp: String, val covered: Boolean) {
      /** `funKey = stableKey.hashCode()`: the single derivation, mirrored from `OpStreamProducer.calleeKey`. */
      val funKey: Int get() = key.hashCode()
    }

    val covered: List<Decl> get() = decls.filter { it.covered }
  }

  fun parseManifest(file: File): Manifest {
    @Suppress("UNCHECKED_CAST")
    val root = MiniJson(file.readText()).parse() as Map<String, Any?>
    val streams = mutableMapOf<Int, OpStreamJson>()
    for (raw in (root["composables"] as? List<*>).orEmpty()) {
      @Suppress("UNCHECKED_CAST")
      val obj = raw as Map<String, Any?>
      val funKey = (obj["funKey"] as Number).toInt()
      streams[funKey] = toStream(funKey, obj)
    }
    val decls = (root["reloadableDecls"] as? List<*>).orEmpty().map { raw ->
      @Suppress("UNCHECKED_CAST")
      val obj = raw as Map<String, Any?>
      Manifest.Decl(obj["key"] as String, obj["fp"] as String, obj["covered"] as Boolean)
    }

    @Suppress("UNCHECKED_CAST")
    val build = root["build"] as? Map<String, Any?>
    return Manifest(
      streams = streams,
      decls = decls,
      module = build?.get("module") as? String ?: "?",
      status = build?.get("status") as? String ?: "?",
    )
  }

  private fun toStream(funKey: Int, obj: Map<String, Any?>): OpStreamJson {
    val ops = (obj["ops"] as? List<*>).orEmpty().map { (it as Number).toInt() }.toIntArray()
    val consts = (obj["consts"] as? List<*>).orEmpty().map { raw ->
      @Suppress("UNCHECKED_CAST")
      val c = raw as Map<String, Any?>
      if (c["type"] == "NESTED") {
        @Suppress("UNCHECKED_CAST")
        toStream(funKey, c["stream"] as Map<String, Any?>)
      } else {
        c["value"]
      }
    }
    return OpStreamJson(funKey, ops, consts, (obj["valueParamCount"] as? Number)?.toInt() ?: 0)
  }

  /**
   * A small recursive-descent JSON reader. This module has no JSON library on the test classpath; the
   * manifest schema is fixed and hand-rendered, so a full parser is both sufficient and safer than regex for
   * nested op-streams.
   */
  private class MiniJson(private val s: String) {
    private var i = 0

    fun parse(): Any? {
      val v = value()
      ws()
      return v
    }

    private fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }

    private fun value(): Any? {
      ws()
      return when (s[i]) {
        '{' -> obj()
        '[' -> arr()
        '"' -> str()
        't' -> {
          i += 4
          true
        }
        'f' -> {
          i += 5
          false
        }
        'n' -> {
          i += 4
          null
        }
        else -> num()
      }
    }

    private fun obj(): Map<String, Any?> {
      val out = LinkedHashMap<String, Any?>()
      i++ // '{'
      ws()
      if (s[i] == '}') {
        i++
        return out
      }
      while (true) {
        ws()
        val k = str()
        ws()
        i++ // ':'
        out[k] = value()
        ws()
        if (s[i] == ',') { i++ } else {
          i++
          return out
        }
      }
    }

    private fun arr(): List<Any?> {
      val out = mutableListOf<Any?>()
      i++ // '['
      ws()
      if (s[i] == ']') {
        i++
        return out
      }
      while (true) {
        out += value()
        ws()
        if (s[i] == ',') { i++ } else {
          i++
          return out
        }
      }
    }

    private fun str(): String {
      val sb = StringBuilder()
      i++ // '"'
      while (s[i] != '"') {
        if (s[i] == '\\') {
          i++
          when (val c = s[i]) {
            'n' -> sb.append('\n')
            'r' -> sb.append('\r')
            't' -> sb.append('\t')
            'b' -> sb.append('\b')
            'u' -> {
              sb.append(s.substring(i + 1, i + 5).toInt(16).toChar())
              i += 4
            }
            else -> sb.append(c)
          }
          i++
        } else {
          sb.append(s[i])
          i++
        }
      }
      i++
      return sb.toString()
    }

    private fun num(): Number {
      val start = i
      while (i < s.length && (s[i].isDigit() || s[i] in "-+.eE")) i++
      val raw = s.substring(start, i)
      return raw.toLongOrNull() ?: raw.toDouble()
    }
  }

  // ── opcodes, mirrored from `OpStreamInterpreter.kt` (the runtime is the authority on the encoding) ──
  private const val OP_REMEMBER_STATE = 1
  private const val OP_EMIT = 2
  private const val OP_INVOKE_EMIT = 3
  private const val OP_INVOKE_COMPOSABLE = 4
  private const val OP_REMEMBER_VALUE = 5
  private const val OP_INVOKE_COMPOSABLE_CONTENT = 6
  private const val OP_LOAD_CONST = 7
  private const val OP_LOAD_PARAM = 8
  private const val OP_INVOKE_COMPOSABLE_STACK = 9
  private const val OP_CONSUME_COMPOSITION_LOCAL = 10
  private const val OP_INVOKE_GETTER = 11
  private const val OP_PUSH_DEFAULT_OMITTED = 12
  private const val OP_INVOKE_REGISTERED = 13
  private const val OP_INVOKE_COMPOSABLE_VALUE = 14
  private const val OP_STORE_LOCAL = 15
  private const val OP_LOAD_LOCAL = 16
  private const val OP_REMEMBER_STATE_CONST = 17
  private const val OP_INVOKE_COMPOSABLE_CONTENT_SCOPED = 18
  private const val OP_MAKE_LAMBDA = 19
  private const val OP_INVOKE_INLINE_COMPOSABLE = 20
  private const val OP_NOT = 21
  private const val OP_IF_VALUE = 22
  private const val OP_CMP_EQ = 23
  private const val OP_CMP_NE = 24
  private const val OP_PUSH_NULL = 25
  private const val OP_ELVIS = 26
  private const val OP_START_REPLACE_GROUP = 27
  private const val OP_END_REPLACE_GROUP = 28
  private const val OP_IF = 29
  private const val OP_FOREACH = 30
  private const val OP_START_MOVABLE_GROUP = 31
  private const val OP_END_MOVABLE_GROUP = 32
  private const val OP_INVOKE_PARAM_CONTENT = 33
  private const val OP_REMEMBER_VALUE_SLOT = 34
  private const val OP_BUILD_LIST = 35
  private const val OP_REMEMBER_KEYED_VALUE_SLOT = 36
  private const val OP_INVOKE_COMPOSABLE_MULTI_CONTENT = 37
  private const val OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED = 38
  private const val OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED = 39
  private const val OP_INVOKE_COMPOSABLE_CONTENT_SCOPED2 = 40
  private const val OP_BUILD_SET = 41
  private const val OP_PUSH_SUSPEND_LAMBDA = 42
  private const val OP_INVOKE_SETTER = 43
  private const val OP_POP = 44
  private const val OP_RETURN_VALUE = 45
  private const val OP_PUSH_PLAIN_LAMBDA0 = 46
  private const val OP_PUSH_PLAIN_LAMBDA_N = 47

  /**
   * `[48, n, d0 … d(n-1)]`: the memoization-slot operand, which names what each slot stores. See
   * `OpStreamProducer.OP_MEMO_SLOTS` for the descriptor table.
   */
  private const val OP_MEMO_SLOTS = 48
  private const val OP_REPEAT = 49

  /** `[50, argCount]`: calls a plain function value the stream loaded; composer-neutral like a registered call. */
  private const val OP_INVOKE_FUNCTION_VALUE = 50
  private const val OP_RETURN = 51
  private const val OP_INVOKE_CONTENT_VALUE = 52
  private const val OP_MAKE_COMPOSABLE_LAMBDA = 53
  private const val OP_CONTENT_LAMBDA_KEY = 54

  /** Mirror of the runtime's `OP_LOAD_LITERAL`: `[55, keyConstIdx, defaultConstIdx, kind]`, a pure load. */
  private const val OP_LOAD_LITERAL = 55

  /** Mirror of `OpStreamProducer.MEMO_SLOT_ARM`. */
  private const val MEMO_SLOT_ARM = -3

  /** Mirror of `OpStreamProducer.MEMO_SLOT_CACHE_COMPOSABLE`: `rememberComposableLambda`'s cache (a `MEMO`). */
  private const val MEMO_SLOT_CACHE_COMPOSABLE = -2
}
