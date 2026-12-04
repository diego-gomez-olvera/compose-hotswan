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

import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.descriptors.DescriptorVisibility
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrDeclarationParent
import org.jetbrains.kotlin.ir.declarations.IrDeclarationWithName
import org.jetbrains.kotlin.ir.declarations.IrDeclarationWithVisibility
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrLocalDelegatedProperty
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrPackageFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlock
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrBranch
import org.jetbrains.kotlin.ir.expressions.IrBreakContinue
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrClassReference
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrContainerExpression
import org.jetbrains.kotlin.ir.expressions.IrDelegatingConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrElseBranch
import org.jetbrains.kotlin.ir.expressions.IrEnumConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrExpressionBody
import org.jetbrains.kotlin.ir.expressions.IrFieldAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionReference
import org.jetbrains.kotlin.ir.expressions.IrGetEnumValue
import org.jetbrains.kotlin.ir.expressions.IrGetField
import org.jetbrains.kotlin.ir.expressions.IrGetObjectValue
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrLoop
import org.jetbrains.kotlin.ir.expressions.IrMemberAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrPropertyReference
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrReturnableBlock
import org.jetbrains.kotlin.ir.expressions.IrSetField
import org.jetbrains.kotlin.ir.expressions.IrSetValue
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrStringConcatenation
import org.jetbrains.kotlin.ir.expressions.IrThrow
import org.jetbrains.kotlin.ir.expressions.IrTry
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.IrValueAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.IrWhileLoop
import org.jetbrains.kotlin.ir.symbols.IrReturnTargetSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrTypeParameterSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.classifierOrNull
import org.jetbrains.kotlin.ir.types.isBoolean
import org.jetbrains.kotlin.ir.types.isMarkedNullable
import org.jetbrains.kotlin.ir.types.isNullable
import org.jetbrains.kotlin.ir.types.isNullableAny
import org.jetbrains.kotlin.ir.types.isPrimitiveType
import org.jetbrains.kotlin.ir.types.isUnit
import org.jetbrains.kotlin.ir.types.isUnsignedType
import org.jetbrains.kotlin.ir.types.typeOrNull
import org.jetbrains.kotlin.ir.util.dump
import org.jetbrains.kotlin.ir.util.fileOrNull
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import java.io.File
import java.security.MessageDigest

/**
 * A JVM-side model of the Kotlin/Native runtime's `OpStream(ops: IntArray, consts: Array<Any?>)`. Equality is
 * structural over [ops], [consts] and [valueParamCount], so a test can compare a produced model with an expected one.
 */
public class OpStreamModel(
  /** The opcode and operand stream, the exact int sequence the runtime's `OpStream.ops` carries. */
  public val ops: IntArray,
  /** The constant pool, indexed by the operand const-indices in [ops]. */
  public val consts: List<Const>,
  /**
   * The number of source value parameters of the converted function, excluding the Compose-synthetic
   * `$composer`/`$changed`/`$default`. Selects the runtime `interpretBlock`/`interpretBlock2` variant.
   */
  public val valueParamCount: Int,
) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is OpStreamModel) return false
    return ops.contentEquals(other.ops) &&
      consts == other.consts &&
      valueParamCount == other.valueParamCount
  }

  override fun hashCode(): Int {
    var result = ops.contentHashCode()
    result = 31 * result + consts.hashCode()
    result = 31 * result + valueParamCount
    return result
  }

  override fun toString(): String =
    "OpStreamModel(ops=${ops.toList()}, consts=$consts, valueParamCount=$valueParamCount)"
}

/**
 * A constant-pool entry, the JVM mirror of an element of the runtime's `OpStream.consts: Array<Any?>`. A value outside
 * this set makes the producer bail (return null) rather than risk a mis-typed slot.
 */
public sealed interface Const {
  /** An `Int` literal (`OP_INVOKE_COMPOSABLE` arg cast `as Int`, or the `mutableStateOf` init). */
  public data class I(val value: Int) : Const

  /** A `Boolean` literal (`OP_INVOKE_COMPOSABLE` arg cast `as Boolean`). */
  public data class B(val value: Boolean) : Const

  /** A `String` literal (`OP_INVOKE_COMPOSABLE` arg cast `as String`). */
  public data class S(val value: String) : Const

  /**
   * A raw `Float` literal (`Modifier.weight(1f)`, `alpha = 0.3f`): wire `FloatConst` (tag `0x06`, `Float.toRawBits()`
   * int32 BE), manifest `"FL"`, pushed by `OP_LOAD_CONST` as a Kotlin `Float`.
   */
  public data class F(val value: Float) : Const

  /** A raw `Long` literal: wire `LongConst` (tag `0x07`, int64 BE), manifest `"LN"`. */
  public data class L(val value: Long) : Const

  /** A raw `Double` literal: wire `DoubleConst` (tag `0x08`, `Double.toRawBits()` int64 BE), manifest `"DB"`. */
  public data class D(val value: Double) : Const

  /** A nested op-stream: the interpreted body of a `@Composable ()->Unit` content lambda. */
  public data class Nested(val stream: OpStreamModel) : Const

  /**
   * A value-class literal as `(kindTag, payloadBits)`, e.g. `Color(<ARGB Long>)`. [kindTag] selects the family
   * (`VC_COLOR`/`VC_DP`/`VC_SP`); [payloadBits] carries the literal bits (a Color's ARGB `Long`, or a `Dp`/`sp`
   * Float's raw int bits widened to `Long`). Every transport layer mirrors this pair: the wire `TAG_VALUE_CLASS`
   * payload, the manifest `"VC"` const and the runtime's `RawValueClassConst`.
   */
  public data class ValueClass(val kindTag: Int, val payloadBits: Long) : Const
}

/**
 * The literal keys of the bodies one conversion reads: each literal node with its key, each read of a top-level
 * constant `val` that the literal wrap inlines at its reader (with the literal it becomes), and every key those bodies'
 * compiled forms read. Identity-keyed because it answers for IR nodes, not values. Grows when an op-20 expansion
 * brings a callee's body into the stream ([OpStreamProducer.mergeLiteralKeys]).
 *
 * Only a literal of [homePath], the converted declaration's own file, is read through the overlay; one of another file
 * stays a constant and is reported as blind. Keys are offsets into the text a stream was compiled from, and the IDE
 * knows that text only for the stream's own file (the saved one, on which it re-bases the keys when the reload lands).
 * Another file's text may carry literal edits of other lengths, so its offsets could name other literals.
 */
internal class LiteralKeyIndex(val homePath: String?) {
  val constKeys: java.util.IdentityHashMap<IrConst, String> = java.util.IdentityHashMap()
  val valReads: java.util.IdentityHashMap<IrExpression, LiteralRead> = java.util.IdentityHashMap()

  /** The wrap's keys of [homePath]'s literals these bodies read, through the overlay or not. */
  val allKeys: LinkedHashSet<String> = LinkedHashSet()

  /** The paths of other files whose literals they read, always as constants. By path: two files can share a name. */
  val foreignPaths: LinkedHashSet<String> = LinkedHashSet()
  val indexed: MutableSet<IrFunction> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
}

/** One literal an interpreted body reads through the overlay: the wrap's key, the literal itself, and its kind. */
internal class LiteralRead(val key: String, val default: Const, val kind: Int)

/**
 * How one leaf `@Composable` call argument is sourced before Compose lowering. An all-[Literal] argument list uses
 * the inline `OP_INVOKE_COMPOSABLE` form; any other source routes the whole call through the value-stack form
 * (`OP_LOAD_CONST`/`OP_LOAD_PARAM` pushes, then `OP_INVOKE_COMPOSABLE_STACK`).
 */
private sealed interface ArgSource {
  /** A typed literal argument, pushed by `OP_LOAD_CONST` (or inlined by the all-literal form). */
  data class Literal(val const: Const) : ArgSource

  /** A forward of the enclosing function's source value parameter [index] (the runtime `params[]` index). */
  data class Param(val index: Int) : ArgSource

  /**
   * A self-contained op sequence that pushes exactly one value onto the interpreter's `Any?` stack: a theme-token
   * read chain (`LocalColors.current`, `AppTheme.typography.h2`: `[OP_CONSUME_COMPOSITION_LOCAL, localId]` then
   * zero or more `[OP_INVOKE_GETTER, getterId]` hops), a stored local (`[OP_LOAD_LOCAL, slot]`), a delegated local
   * read (`[OP_LOAD_LOCAL, slot, OP_INVOKE_GETTER, stateValueGetterId]`), or a Modifier chain. Intermediate values
   * (a `Colors`, a `TextStyle`, a `Modifier`) flow opaque; only literals live in the const pool.
   */
  data class Stacked(val ops: List<Int>) : ArgSource

  /**
   * An omitted argument for a parameter that has a default (`Text(text = text)` omitting `modifier`), encoded as a
   * bare `[OP_PUSH_DEFAULT_OMITTED]`. The runtime pushes the `HotSwanDefaultOmitted` sentinel and the generated EXIT
   * invoker turns it into the callee's `$default` mask bit, so the callee runs its own default initializer (even a
   * `@Composable` one). An omitted parameter without a usable default (a vararg, an expect/actual-hidden default)
   * has no faithful encoding, so the call bails.
   */
  data object DefaultOmitted : ArgSource
}

/** A delegated-local write: the receiver push (`[OP_LOAD_LOCAL, slot]`, holding the live `MutableState`) and the
 * setter id (`"<recvFq>.value="`, see `stateValueSetterId`). */
private class DelegatedWrite(val receiverPushOps: List<Int>, val setterId: Int)

/**
 * Turns a supported `@Composable` body into an [OpStreamModel], the reloadable op-stream the device-side interpreter
 * runs. A read-only IR pattern matcher that runs before Compose lowering; it is the first stage of the reload pipeline
 * (edited body, then op-stream, then transport to the device).
 *
 * ## Why before Compose lowering
 * Source shapes (`remember { mutableStateOf(0) }`, a `Label(..)` call, a trailing content lambda) are stable, while
 * the lowered forms (`$composer.startRestartGroup`, `rememberedValue`, `Function2<Composer,Int,Unit>`) change between
 * Compose compiler versions. The call-site key injection lives in this plugin for the same reason.
 *
 * ## Supported shapes
 * Calls to compiled `@Composable` functions (constant, parameter-forwarding, default-omitted and content-lambda
 * arguments), `remember { mutableStateOf(..) }` and other remembered values, `CompositionLocal` and theme-token reads,
 * Modifier chains and other registered plain calls, local and delegated `val`s, value and composable conditionals,
 * collection loops and `key(..)` groups, lambda literals, and inline expansion of private callees. Each opcode constant
 * below documents its encoding. Everything else bails (returns null) and the compiled baseline is kept.
 *
 * ## Callee ids
 * An EXIT id is `"<fqName>(<paramTypeFqns>)".hashCode()`, the same formula as the runtime's `hotswanFunKey(..)` and
 * the post-lowering `composableFunKey(..)`. This module does not depend on `:interpreter-compiler`, and
 * `String.hashCode()` is specified identically on the JVM and Kotlin/Native, so re-deriving it here is exact. One
 * difference from `composableFunKey`: before lowering, a `@Composable ()->Unit` parameter has the K2 function kind
 * `androidx.compose.runtime.internal.ComposableFunction0` (or, without the Compose FIR plugin, an annotated
 * `kotlin.Function0`), while Compose lowers it to `Function2<Composer,Int,Unit>`. So [loweredParamTypeName] maps
 * either shape of arity N to `kotlin.Function(N+2)` (see [composableFunctionArity]).
 *
 * ## Why bail first
 * A misclassified body installs a wrong op-stream over a live slot table and silently corrupts state. The matcher
 * admits only shapes it can prove faithful; for anything else the caller keeps the compiled baseline (no reload for
 * that function, never a wrong one).
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
public object OpStreamProducer {

  // Opcodes, mirrored from the runtime's `OpStreamInterpreter.kt`. Private constants keep this JVM-only producer
  // free of a dependency on the Kotlin/Native runtime. OP_EMIT (2), OP_INVOKE_EMIT (3) and OP_REMEMBER_VALUE (5)
  // are never produced.
  private const val OP_REMEMBER_STATE: Int = 1
  private const val OP_INVOKE_COMPOSABLE: Int = 4
  private const val OP_INVOKE_COMPOSABLE_CONTENT: Int = 6

  // `[18, calleeId, nestedConstIdx]`: the op-6 encoding for a callee whose single content parameter is
  // `@Composable ScopeT.() -> Unit` or `@Composable (T) -> Unit` (both lower to
  // `Function3<ScopeT, Composer, Int, Unit>`). The runtime runs the nested stream with `[scopeInstance] + outerParams`,
  // so inside it the scope receiver is `OP_LOAD_PARAM 0` (for example the receiver of `Modifier.weight`) and the
  // enclosing scope's parameter i is `OP_LOAD_PARAM (1+i)`. Nesting composes: an op-18 inside an op-18 prepends its
  // own scope to the already shifted list.
  private const val OP_INVOKE_COMPOSABLE_CONTENT_SCOPED: Int = 18

  // `[17, constIdx]`: `remember { mutableStateOf(consts[constIdx]) }` for a non-Int seed [constFold] can fold (a
  // String or Boolean literal, a `Color`/`Dp`/`sp` value, a stable `val` folding to one). An Int literal seed uses
  // `[1, initialInt]`; a seed without a const encoding bails the body.
  private const val OP_REMEMBER_STATE_CONST: Int = 17

  // Value-stack ops: OP_LOAD_CONST pushes a const-pool value, OP_LOAD_PARAM pushes the live `params[idx]`, and
  // OP_INVOKE_COMPOSABLE_STACK pops argCount values (push order = argument order) into the EXIT.
  private const val OP_LOAD_CONST: Int = 7
  private const val OP_LOAD_PARAM: Int = 8
  private const val OP_INVOKE_COMPOSABLE_STACK: Int = 9

  // Theme-token ops. Both operands are inline ints (no const-pool entry):
  //  - `[OP_CONSUME_COMPOSITION_LOCAL, localId]` pushes the CompositionLocal's current value;
  //    `localId = "<CompositionLocal property fqName>".hashCode()`.
  //  - `[OP_INVOKE_GETTER, getterId]` pops a receiver and pushes `getter(receiver)`;
  //    `getterId = "<declaring class fqName>.<property name>".hashCode()`.
  private const val OP_CONSUME_COMPOSITION_LOCAL: Int = 10
  private const val OP_INVOKE_GETTER: Int = 11

  // `[OP_PUSH_DEFAULT_OMITTED]` (no operand) pushes the runtime's `HotSwanDefaultOmitted` singleton where the call
  // site omitted a defaulted argument; the EXIT invoker detects it by identity and sets that parameter's `$default`
  // mask bit, so the callee's own default runs.
  private const val OP_PUSH_DEFAULT_OMITTED: Int = 12

  // Registered-function ops:
  //  - `[OP_INVOKE_REGISTERED, fnId, argCount]` pops argCount values (first pushed = args[0]; an extension or
  //    dispatch receiver is always args[0]), invokes the registered non-`@Composable` function and pushes its
  //    result. `fnId = "<fqName>(<param type fqNames comma-joined, extension receiver first>)".hashCode()`, no
  //    spaces. A member's fqName already names its class and its dispatch receiver is not in the signature (it is
  //    still pushed as args[0]). The `Modifier` chain root is the zero-argument id
  //    `"androidx.compose.ui.Modifier.Companion()"`. argCount is 1 (receiver) plus the supplied positional prefix: a
  //    trailing run of omitted defaulted parameters is simply absent (the invoker defaults everything past
  //    argCount-1, as in `.fillMaxWidth()`), while an omission followed by a supplied argument has no positional
  //    encoding and bails.
  //  - `[OP_INVOKE_COMPOSABLE_VALUE, id, argCount]`: the value-returning registered `@Composable` analogue
  //    (`flow.collectAsStateWithLifecycle()`). For the receiver-only shortlist ([CURATED_RECEIVER_VALUE_EXITS]) the
  //    id is `"<fqName>(<receiver type fqName>)".hashCode()`: the registrar (`resolveCuratedValueExits` in
  //    `ComposableThunkInjector`) registers those for the zero-user-argument shape only, masking every user
  //    parameter through `$default`, so the producer emits `[14, id, 1]` and bails a call that supplies a user
  //    argument. The argument-carrying families are described at [ANIMATE_AS_STATE_FAMILIES] and
  //    [FLOW_ARG_VALUE_EXITS].
  private const val OP_INVOKE_REGISTERED: Int = 13
  private const val OP_INVOKE_COMPOSABLE_VALUE: Int = 14

  // `[OP_STORE_LOCAL, slot]` pops into local `slot`; `[OP_LOAD_LOCAL, slot]` pushes it back. Slots are numbered
  // densely in first-binding order per body. A nested content stream runs in its own frame with its own slot space;
  // outer locals reach it only as captures (op-38/39).
  private const val OP_STORE_LOCAL: Int = 15
  private const val OP_LOAD_LOCAL: Int = 16

  // `[19, factoryId, captureCount]`: rebuilds a non-composable lambda literal from a registered baseline factory. Pops
  // captureCount captures (first pushed = args[0]), invokes the factory registered in `HotSwanLambdaRegistry` and
  // pushes the lambda for the enclosing EXIT to consume. The factory id is
  // `hotswanLambdaFingerprint(<lambda source span>, captureSig)`: an unchanged lambda yields the same id on both sides,
  // while an edited body yields an unregistered id, so the whole stream is rejected and the baseline stays.
  private const val OP_MAKE_LAMBDA: Int = 19

  // `[20, nestedConstIdx, argCount]`: inline-expands a same-module private `@Composable` callee that no registered
  // EXIT serves: a private one the registrar's file cannot reference (partial linkage stubs such a reference, "No
  // function found for symbol …Impl"), or a file-private call no EXIT path takes (see the private-callee case in
  // [appendExpression]). The callee's own body becomes a nested stream that runs with the pushed arguments as its
  // params[0..], so no private symbol is referenced. Bounded by [MAX_INLINE_DEPTH] and a cycle set of in-progress
  // callees ([inlineExpandCallee]).
  private const val OP_INVOKE_INLINE_COMPOSABLE: Int = 20

  // Conditional ops. Value conditionals (a value `if`, `when` expression or elvis whose branches are single
  // non-composable values) and the composable OP_IF are produced; OP_START/END_REPLACE_GROUP (27/28) only as the
  // wrapper around an inline callee's content.
  //  - OP_NOT (21): pop a Boolean, push `!b`.
  //  - OP_IF_VALUE (22) = [22, thenNestedConstIdx, elseNestedConstIdx]: pop a Boolean and run the chosen branch's
  //    nested value stream (net +1) in the same frame (shared params and locals), leaving its value.
  //  - OP_CMP_EQ (23) / OP_CMP_NE (24): pop 2, push `a == b` / `a != b`.
  //  - OP_PUSH_NULL (25): push null.
  //  - OP_ELVIS (26) = [26, elseNestedConstIdx]: `a ?: b` with `a` on the stack; keeps it when non-null, else runs
  //    the net +1 else stream (`a` is evaluated once).
  private const val OP_NOT: Int = 21
  private const val OP_IF_VALUE: Int = 22
  private const val OP_CMP_EQ: Int = 23
  private const val OP_CMP_NE: Int = 24
  private const val OP_PUSH_NULL: Int = 25
  private const val OP_ELVIS: Int = 26

  // OP_IF (29) = [29, thenKey, thenNestedConstIdx, elseKey, elseNestedConstIdx]: pop a Boolean and run the chosen
  // branch's nested statement stream (net 0) in the same frame, inside `startReplaceGroup(<branch key>)` /
  // `endReplaceGroup()`. The distinct per-branch key is what makes a flip slot-correct (see [branchGroupKey]).
  // OP_START_REPLACE_GROUP (27) / OP_END_REPLACE_GROUP (28) are emitted standalone only as an inline content's
  // wrapper, the first and last ops of that content's stream ([wrapInline]), so a group never leaks out of a stream
  // unbalanced.
  private const val OP_IF: Int = 29

  // The branch-group key prefix (see [branchGroupKey]); the `|then`/`|else` suffix keeps the two arms of one `if`
  // distinct. Changing it re-keys every conditional branch (state inside a branch resets once): a wire constant.
  private const val HOTSWAN_IF_KEY_PREFIX: String = "HotSwanIf|"

  /** A callee that writes nothing into any group ([writesCallerGroup]). */
  private const val READ_ONLY_COMPOSABLE_FQN: String = "androidx.compose.runtime.ReadOnlyComposable"

  /** The single-operand loads [isPureLoad] recognizes. */
  private val PURE_LOAD_OPS: Set<Int> = setOf(OP_LOAD_CONST, OP_LOAD_PARAM, OP_LOAD_LOCAL)

  /** How deep [conditionFingerprint] renders; a deeper condition is named by its outer structure. */
  private const val MAX_CONDITION_FINGERPRINT_DEPTH: Int = 24

  // Collection loops and object-keyed groups:
  //  - OP_FOREACH (30) = `[30, groupKey, bodyNestedConstIdx, itemSlot, indexSlot]`: pop the collection and run the
  //    body per element in the same frame, the element bound to `locals[itemSlot]` and, for `forEachIndexed`, the
  //    0-based index to `locals[indexSlot]` (`-1` = unbound). When [realizeLoopGroups] realizes it, the whole loop
  //    is wrapped in one `startReplaceGroup(groupKey)`/`endReplaceGroup()`. There is no per-iteration group, which
  //    is what makes an unkeyed loop positional, as in the compiled baseline.
  //
  //    The enclosing group is conditional, as in Compose, which emits it as a coalescable group
  //    (`IrExpression.asCoalescableGroup` on the loop scope): it exists only when something that touches the slot
  //    table follows the loop inside the same group (pinned by `ComposeSlotShapeOracleTest`). [realizeLoopGroups]
  //    mirrors that by writing [LOOP_GROUP_NONE] into `groupKey` when the group is not realized.
  //  - OP_START_MOVABLE_GROUP (31) = `[31, groupKey]` / OP_END_MOVABLE_GROUP (32) = `[32]`: the lowered form of
  //    `key(k) { … }`. Pops the key object and opens a movable group that Compose matches by `(groupKey, objectKey)`
  //    among the remaining siblings rather than by position. This is the only construct that makes per-row state
  //    follow its item across a reorder, insert or delete, so it is emitted only when the source says `key(…)`,
  //    never inferred for a plain loop.
  private const val OP_FOREACH: Int = 30
  private const val OP_START_MOVABLE_GROUP: Int = 31
  private const val OP_END_MOVABLE_GROUP: Int = 32

  /**
   * The [OP_FOREACH] `groupKey` value meaning "run this loop with no enclosing group"; mirrors the runtime's
   * `OP_FOREACH_NO_GROUP`.
   *
   * A sentinel value rather than a new opcode because of version skew: an older runtime calls `startReplaceGroup(0)`
   * and gets one spurious group, while a new opcode would make it decline every loop-bearing stream. A real key never
   * collides: [appendForEachLoop] perturbs a minted key that hashes to this value.
   */
  internal const val LOOP_GROUP_NONE: Int = 0

  /**
   * `[OP_INVOKE_PARAM_CONTENT, paramIndex]`: invokes a `@Composable () -> Unit` parameter (`content()`); see
   * [appendParamContentInvoke] and the runtime constant. It carries no id, so there is nothing for the registrar to
   * register and no producer/injector divergence to keep in sync.
   */
  private const val OP_INVOKE_PARAM_CONTENT: Int = 33

  // Group-key prefixes for loops and `key(..)` groups, counterparts of [HOTSWAN_IF_KEY_PREFIX]. Each construct has its
  // own prefix and its own conversion-wide ordinal space ([ConversionState]), so a loop key cannot alias a branch key
  // and adding a loop cannot shift a conditional's ordinal. Changing a prefix re-keys every group of that kind once.
  private const val HOTSWAN_LOOP_KEY_PREFIX: String = "HotSwanLoop|"
  private const val HOTSWAN_KEYED_KEY_PREFIX: String = "HotSwanKeyed|"

  /** The group an inline expansion of a restartable callee runs in ([inlineExpandCallee]). */
  private const val HOTSWAN_INLINE_CALL_KEY_PREFIX: String = "HotSwanInlineCall|"

  /** The group a compiled call that writes into its caller's group runs in ([callGroupsOf]). */
  private const val HOTSWAN_CALL_KEY_PREFIX: String = "HotSwanCall|"

  // The restart-group key of a local `@Composable` lambda (op-53), which its invoke opens; the same discipline.
  private const val HOTSWAN_LAMBDA_KEY_PREFIX: String = "HotSwanLambda|"

  // The two `kotlin.collections` loop functions the producer converts. Both are `inline`, so before lowering the call
  // is still an ordinary `IrCall` with an `IrFunctionExpression` action, and the lambda body is inlined into the
  // composable context (which is why it may contain `@Composable` calls at all).
  private const val KOTLIN_COLLECTIONS_PKG: String = "kotlin.collections"
  private const val FOR_EACH: String = "forEach"
  private const val FOR_EACH_INDEXED: String = "forEachIndexed"

  /**
   * The only `forEach`/`forEachIndexed` receiver types the runtime can iterate. `kotlin.collections` declares these
   * names on `Map`, on every primitive array (`IntArray`, …, which are not `kotlin.Array`) and on `Iterator` too.
   * The interpreter's `is Iterable<*>` / `is Array<*>` dispatch matches none of those, so such a loop would iterate
   * nothing and render an empty list while reporting success. Bailing keeps the correct compiled baseline instead.
   */
  private val FOR_EACH_RECEIVER_FQNS: Set<String> = setOf("kotlin.collections.Iterable", "kotlin.Array")

  // The `androidx.compose.runtime.key(vararg keys, block)` intrinsic (op-31/32).
  private const val KEY_FN: String = "key"

  // Recursion depth cap for OP_INVOKE_INLINE_COMPOSABLE. Real private-helper nesting is 1 to 2 deep; the cap only
  // stops a pathological chain from ballooning the stream. Over depth (or a cycle) bails the enclosing body, never a
  // truncated inline.
  private const val MAX_INLINE_DEPTH: Int = 6

  // The lambda fingerprint prefix hashed into the OP_MAKE_LAMBDA factory id. Must equal the injector's
  // `HOTSWAN_LAMBDA_FP_PREFIX` (`:interpreter-compiler`); both re-derive the same one-liner and a parity test pins it.
  private const val HOTSWAN_LAMBDA_FP_PREFIX: String = "HotSwanLambda|"

  /**
   * How far left the OP_MAKE_LAMBDA span window may grow while looking for a unique span. A window this wide means
   * many identical copies of the lambda in one file; giving up costs that lambda its fast path and bounds the scan.
   * Must match the other compiler half.
   */
  private const val MAX_SPAN_LEFT_EXTENSION: Int = 512

  // The most free variables a capturing OP_MAKE_LAMBDA lambda may carry. Each capture costs one push per emitting
  // stream and one `args[i]` rebind in the registrar; over the cap the body bails. Must equal the injector's
  // `MAX_LAMBDA_CAPTURES`, or one side emits an id the other never registers. The runtime sets no bound of its own
  // (op-19 checks the capture count only against the stack depth).
  private const val MAX_LAMBDA_CAPTURES: Int = 16

  // Per-file source text for the lambda span reader (best effort, read once). An `object`-level cache is safe:
  // source files do not change within a single compile invocation.
  private val lambdaSourceTextByFile = HashMap<String, String?>()

  private const val COMPOSABLE_FQN: String = "androidx.compose.runtime.Composable"
  private const val COMPOSER_FQN: String = "androidx.compose.runtime.Composer"
  private const val COMPOSE_RUNTIME_PKG: String = "androidx.compose.runtime"
  private const val UNIT_FQN: String = "kotlin.Unit"

  // `kotlin.Int`, the `times` parameter type that pins the `repeat` overload in [appendRepeatLoop].
  private const val INT_FQN: String = "kotlin.Int"

  /**
   * The funKey's extension-receiver marker. Must equal `FunKey.RECEIVER_TOKEN_EXTENSION` in `:interpreter-compiler`
   * and `hotswanReceiverToken`'s in the Kotlin/Native runtime; see `IrValueParameter.receiverKeyToken` for why `^`.
   */
  private const val RECEIVER_TOKEN_EXTENSION: String = "^ext:"

  /** The funKey's context-parameter marker; twin of [RECEIVER_TOKEN_EXTENSION]. */
  private const val RECEIVER_TOKEN_CONTEXT: String = "^ctx:"
  private const val FUNCTION_FQN_PREFIX: String = "kotlin.Function"

  // The K2 Compose plugin's function kind for a `@Composable (P1..Pn) -> R` type. With the Compose FIR
  // `FunctionTypeKindExtension` present (every real compile), the parameter type's classifier is
  // `androidx.compose.runtime.internal.ComposableFunction{N}`, not a `kotlin.Function{N}` with a `@Composable`
  // annotation: the kind itself is the marker. Recognition is a classFqName prefix match plus arity parse
  // ([composableFunctionArity]); the annotated shape is still accepted for vantages without the FIR plugin.
  private const val COMPOSABLE_FUNCTION_FQN_PREFIX: String =
    "androidx.compose.runtime.internal.ComposableFunction"
  private const val REMEMBER: String = "remember"
  private const val MUTABLE_STATE_OF: String = "mutableStateOf"

  // The `CompositionLocal.current` read. `current` is a member of `CompositionLocal` whose getter's package resolves
  // through the same facade/class climb as [isCall]. The receiver must read a stable CompositionLocal `val` whose type
  // ends in [COMPOSITION_LOCAL_TYPE_SUFFIX] under the runtime package, matching both `CompositionLocal` and
  // `ProvidableCompositionLocal`.
  private const val CURRENT_PROPERTY_NAME: String = "current"
  private const val COMPOSITION_LOCAL_TYPE_SUFFIX: String = "CompositionLocal"

  // Getter-hop bound for a theme-token read chain (`LocalX.current.a.b.c.d` = 4 hops). Real theme reads take 1 to 2
  // hops; beyond the cap the body bails rather than truncating the chain.
  private const val MAX_GETTER_CHAIN_HOPS: Int = 4

  // Value-class const kinds, mirrored in every layer (the protocol `TAG_VALUE_CLASS` payload, the manifest `"VC"` kind,
  // the runtime's `RawValueClassConst.kind`). VC_COLOR carries the ARGB `Long`; VC_DP and VC_SP carry the `Float`
  // value's raw int bits widened to `Long`.
  private const val VC_COLOR: Int = 1
  private const val VC_DP: Int = 2
  private const val VC_SP: Int = 3

  // The top-level `androidx.compose.ui.graphics.Color(Long)` / `Color(Int)` factory, matched by simple name and a
  // package found by climbing past a file-facade parent (`Color` lives in facade `ColorKt`; see [valueClassConst]).
  private const val COMPOSE_GRAPHICS_PKG: String = "androidx.compose.ui.graphics"
  private const val COLOR_SIMPLE_NAME: String = "Color"

  // The `<Int|Float>.dp` (`Dp`) and `<Int|Float>.sp` (`TextUnit`) extension-property getters: `12.dp` compiles to an
  // `IrCall` of the getter `<get-dp>` with the literal as extension receiver. Matched by property name, return type
  // and package ([dimensionConst]) so `.em`/`.pt` (also `TextUnit`) never match `sp`.
  private const val COMPOSE_UNIT_PKG: String = "androidx.compose.ui.unit"
  private const val DP_PROPERTY_NAME: String = "dp"
  private const val SP_PROPERTY_NAME: String = "sp"
  private const val DP_FQN: String = "androidx.compose.ui.unit.Dp"
  private const val TEXT_UNIT_FQN: String = "androidx.compose.ui.unit.TextUnit"

  // Hop bound for folding a chain of stable `val` getters (`val a = b; val b = Color(..)`). Real token `val`s fold in
  // 1 to 2 hops; the bound only stops a pathological cycle from spinning the folder.
  private const val MAX_VAL_FOLD_DEPTH: Int = 8

  // Bound on the enclosing-declaration walk in [isRegistrarVisibleChain] and the parent walk in
  // [lambdaBodyIsLinkable]; it only stops a malformed cyclic parent chain. Mirrors
  // `ComposableThunkInjector.MAX_VISIBILITY_CHAIN_HOPS`.
  private const val MAX_VISIBILITY_CHAIN_HOPS: Int = 64

  // Modifier chains: a link is a plain (non-`@Composable`) function returning `androidx.compose.ui.Modifier`; the root
  // is the `Modifier` companion (`IrGetObjectValue` of `androidx.compose.ui.Modifier.Companion`), an enclosing Modifier
  // parameter, a stored local, or another link. The companion root's registered id is the zero-argument
  // `"androidx.compose.ui.Modifier.Companion()".hashCode()`.
  private const val MODIFIER_FQN: String = "androidx.compose.ui.Modifier"
  private const val MODIFIER_COMPANION_FQN: String = "androidx.compose.ui.Modifier.Companion"
  private val MODIFIER_COMPANION_ROOT_ID: Int = "androidx.compose.ui.Modifier.Companion()".hashCode()

  // Delegated-local reads: a read of `val s by flow.collectAsStateWithLifecycle()` compiles to a local delegated getter
  // whose body is `getValue(delegate, prop)`. Only the compose-runtime `getValue` operator of the State family is
  // accepted (resolved by package, name and declared extension-receiver class), and the read is emitted as
  // `[OP_LOAD_LOCAL, slot, OP_INVOKE_GETTER, getterId]` with `getterId` derived from that receiver class, e.g.
  // `"androidx.compose.runtime.State.value".hashCode()`.
  private const val STATE_FQN: String = "androidx.compose.runtime.State"

  /** The `State` family whose `.value` read hop is a known-faithful delegate contract, primitive states included. */
  private val STATE_FAMILY_FQNS: Set<String> = setOf(
    STATE_FQN,
    "androidx.compose.runtime.IntState",
    "androidx.compose.runtime.LongState",
    "androidx.compose.runtime.FloatState",
    "androidx.compose.runtime.DoubleState",
  )

  /**
   * The curated view-model acquisition callees `(package, name)`. Must equal
   * `ComposableThunkInjector.VM_ACQUISITION_CALLEES`, the registrar half that bakes one specialized invoker per
   * call-site id; `OpStreamProducerCuratedValueExitParityTest` fails on drift. Producer ⊆ registrar is the safe
   * direction: an entry here without a registrar twin produces an id nothing registers. An entry no app calls is only
   * a dead id, never a wrong call.
   */
  private val VM_ACQUISITION_CALLEES: Set<Pair<String, String>> = setOf(
    "dev.zacsweers.metrox.viewmodel" to "metroViewModel",
    "dev.zacsweers.metrox.viewmodel" to "assistedMetroViewModel",
    "androidx.lifecycle.viewmodel.compose" to "viewModel",
    "org.koin.compose.viewmodel" to "koinViewModel",
    "androidx.hilt.navigation.compose" to "hiltViewModel",
    "androidx.hilt.lifecycle.viewmodel.compose" to "hiltViewModel",
  )

  private const val MUTABLE_STATE_FQN: String = "androidx.compose.runtime.MutableState"
  private const val GET_VALUE_NAME: String = "getValue"
  private const val SET_VALUE_NAME: String = "setValue"

  /** The write-side State family (extension receivers of compose-runtime `setValue` overloads); their ids
   * `"<fq>.value="` are primed by the runtime itself (`HotSwanSetterRegistry`). */
  private val MUTABLE_STATE_FAMILY_FQNS: Set<String> = setOf(
    "androidx.compose.runtime.MutableState",
    "androidx.compose.runtime.MutableIntState",
    "androidx.compose.runtime.MutableLongState",
    "androidx.compose.runtime.MutableFloatState",
    "androidx.compose.runtime.MutableDoubleState",
  )

  /**
   * The specialized setter property each mutable State-family class assigns through, exactly as
   * `HotSwanSetterRegistry` primes it (`MutableIntState.intValue=` etc.). Keyed by [MUTABLE_STATE_FAMILY_FQNS] so
   * [stateValueSetterId] cannot render an id the runtime never registers.
   */
  private val MUTABLE_STATE_FAMILY_SETTER_PROPS: Map<String, String> = mapOf(
    "androidx.compose.runtime.MutableState" to "value",
    "androidx.compose.runtime.MutableIntState" to "intValue",
    "androidx.compose.runtime.MutableLongState" to "longValue",
    "androidx.compose.runtime.MutableFloatState" to "floatValue",
    "androidx.compose.runtime.MutableDoubleState" to "doubleValue",
  )

  // Compose Multiplatform resource reads (`stringResource(Res.string.x)`, `painterResource(Res.drawable.y)`). The
  // overloads without formatArgs are value EXITs (op-14, the first value parameter plays the receiver role); the
  // `Res.string.*` / `Res.drawable.*` arguments are generated extension `val`s on the generated objects, read through
  // a zero-argument registered invoker (op-13, id `"<Res.string fq>.<name>()"`).
  private const val COMPOSE_RESOURCES_PKG: String = "org.jetbrains.compose.resources"
  private const val STRING_RESOURCE_FQN: String = "org.jetbrains.compose.resources.StringResource"
  private const val DRAWABLE_RESOURCE_FQN: String = "org.jetbrains.compose.resources.DrawableResource"
  private const val STRING_RESOURCE_FN: String = "stringResource"
  private const val PAINTER_RESOURCE_FN: String = "painterResource"
  private const val VECTOR_RESOURCE_FN: String = "vectorResource"

  // `animate*AsState(target)` value EXITs that forward their argument (`by animateColorAsState(if (sel) A else B)`).
  // Each family is a top-level `@Composable` returning `State<T>` whose first value parameter is the required target
  // and whose trailing parameters are all defaulted. op-14 carries the target as `args[0]`; the registrar's invoker
  // (`buildAnimateAsStateExitInvokerLambda`) masks every trailing parameter through `$default`, so the callee's own
  // defaults run. The id is `"<pkg>.<name>(<targetParamFq>)"`, matching the registrar's resolution. A supplied
  // trailing argument (a spec or label) bails because the invoker would drop it; the deprecated hidden overload
  // without `label` is excluded on both sides.
  private const val ANIMATION_PKG: String = "androidx.compose.animation"
  private const val ANIMATION_CORE_PKG: String = "androidx.compose.animation.core"
  private const val DEPRECATED_FQN: String = "kotlin.Deprecated"

  private val INTERACTION_PKG: String = "androidx.compose.foundation.interaction"
  private val INTERACTION_SOURCE_FQN: String = "androidx.compose.foundation.interaction.InteractionSource"

  /**
   * The receiver-only op-14 value-EXIT shortlist `(package, function, receiver class fq)`. Must equal
   * `ComposableThunkInjector.CURATED_VALUE_EXITS`, which registers these ids;
   * `OpStreamProducerCuratedValueExitParityTest` reads that list from the sibling module's compiled class and fails on
   * drift (the two plugins share no production dependency, so a constant cannot be shared).
   *
   * A list rather than a rule: admitting any value-returning `@Composable` extension with all-defaulted user parameters
   * would produce ids, for example for a third-party `Flow<T>.asComposableState()`, that the registrar never registers:
   * reported as covered and rejected on device. Producer ⊆ registrar is safe by construction; producer ⊃ registrar
   * never is.
   */
  private val CURATED_RECEIVER_VALUE_EXITS: List<Triple<String, String, String>> = listOf(
    Triple("androidx.lifecycle.compose", "collectAsStateWithLifecycle", CURATED_VALUE_EXIT_STATE_FLOW_FQN),
    Triple("androidx.compose.runtime", "collectAsState", CURATED_VALUE_EXIT_STATE_FLOW_FQN),
    // The InteractionSource family: zero user parameters, receiver-only. See the registrar twin.
    Triple(INTERACTION_PKG, "collectIsFocusedAsState", INTERACTION_SOURCE_FQN),
    Triple(INTERACTION_PKG, "collectIsPressedAsState", INTERACTION_SOURCE_FQN),
    Triple(INTERACTION_PKG, "collectIsHoveredAsState", INTERACTION_SOURCE_FQN),
    Triple(INTERACTION_PKG, "collectIsDraggedAsState", INTERACTION_SOURCE_FQN),
    // Decompose's `Value<T>.subscribeAsState(policy = …)`: `policy` is defaulted, so the receiver-only contract fits;
    // the registrar twin tolerates the library being absent, like every curated entry.
    Triple("com.arkivanov.decompose.extensions.compose", "subscribeAsState", DECOMPOSE_VALUE_FQN),
    // `WindowInsets.asPaddingValues()` is deliberately absent: in real code its receiver
    // (`WindowInsets.safeDrawing.only(…)`) starts with a `@Composable` extension property getter, which the op-14
    // read gates decline, so an entry here (and its registrar and parity twins) would convert nothing.
  )

  /** Mirrors `ComposableThunkInjector.STATE_FLOW_FQN`: the receiver type of the `StateFlow` value EXITs. */
  private const val CURATED_VALUE_EXIT_STATE_FLOW_FQN: String = "kotlinx.coroutines.flow.StateFlow"

  /** The Decompose reactive-handle receiver (mirrors the registrar's `VALUE_FQN`). */
  private const val DECOMPOSE_VALUE_FQN: String = "com.arkivanov.decompose.value.Value"

  /**
   * Why a type-parameter return refuses: only the callee's own and its class's parameters erase in the registrar's
   * invoker (an outer class's does not). One text for the three describers, so none can drift from the admission.
   */
  private const val NON_ERASABLE_RETURN: String =
    "its return type is a bare type parameter that is neither the callee's nor its class's non-reified one"

  /** The cold-Flow receiver of the argument-carrying collect EXITs (mirrors the registrar). */
  private const val FLOW_FQN: String = "kotlinx.coroutines.flow.Flow"

  /**
   * The curated Flow-receiver value EXITs that carry an argument, `(pkg, name, trailing declared param fqs)`:
   * `Flow<T>.collectAsStateWithLifecycle(initialValue)` and `Flow<T>.collectAsState(initial)`, the cold-Flow overloads
   * whose first source parameter (the initial value) is required. As with `animate*AsState`, op-14 carries the
   * argument and the trailing parameters are all masked. The id is
   * `"<pkg>.<name>(kotlinx.coroutines.flow.Flow,<initialParamToken>)"`, where the token is [loweredParamTypeName] over
   * the declared initial parameter: `?0` for `initialValue: T`, `?1` for `collectAsState`'s `initial: R` (its second
   * type parameter), never a shared `"?"`.
   *
   * The third element pins the overload, because the id does not: lifecycle-runtime-compose also ships a Flow-receiver
   * `collectAsStateWithLifecycle(initialValue, lifecycle: Lifecycle, minActiveState, context)` with a required
   * `lifecycle` and an identical id. Without the pin the producer could emit that id for a shape only the other
   * overload declares: an id nothing registers, or at worst a wrong-overload call with a placeholder `Lifecycle`.
   * [flowArgValueCallOps] refuses any callee whose trailing declared types differ from this list. Mirrored by the
   * registrar's `CURATED_FLOW_ARG_VALUE_EXITS` and `resolveCuratedFlowArgTarget`; a parity test pins both tables and
   * the token formula.
   */
  private val FLOW_ARG_VALUE_EXITS: List<Triple<String, String, List<String>>> = listOf(
    Triple(
      "androidx.lifecycle.compose",
      "collectAsStateWithLifecycle",
      listOf(
        "androidx.lifecycle.LifecycleOwner",
        "androidx.lifecycle.Lifecycle.State",
        "kotlin.coroutines.CoroutineContext",
      ),
    ),
    Triple(
      "androidx.compose.runtime",
      "collectAsState",
      listOf("kotlin.coroutines.CoroutineContext"),
    ),
  )

  /**
   * The curated `animate*AsState` families `(pkg, name, targetParamFq)`, mirrored by the registrar's
   * `ANIMATE_AS_STATE_EXITS`: the producer emits op-14 for a matching callee whose trailing parameters are all omitted,
   * and the registrar registers exactly these under the same `"<pkg>.<name>(<targetParamFq>)"` id.
   */
  private val ANIMATE_AS_STATE_FAMILIES: List<Triple<String, String, String>> = listOf(
    Triple(ANIMATION_PKG, "animateColorAsState", "androidx.compose.ui.graphics.Color"),
    Triple(ANIMATION_CORE_PKG, "animateDpAsState", "androidx.compose.ui.unit.Dp"),
    Triple(ANIMATION_CORE_PKG, "animateFloatAsState", "kotlin.Float"),
    Triple(ANIMATION_CORE_PKG, "animateIntAsState", "kotlin.Int"),
    Triple(ANIMATION_CORE_PKG, "animateOffsetAsState", "androidx.compose.ui.geometry.Offset"),
    Triple(ANIMATION_CORE_PKG, "animateSizeAsState", "androidx.compose.ui.geometry.Size"),
    Triple(ANIMATION_CORE_PKG, "animateRectAsState", "androidx.compose.ui.geometry.Rect"),
    Triple(ANIMATION_CORE_PKG, "animateIntOffsetAsState", "androidx.compose.ui.unit.IntOffset"),
    Triple(ANIMATION_CORE_PKG, "animateIntSizeAsState", "androidx.compose.ui.unit.IntSize"),
  )

  // Auto-registered plain factories and singleton reads, generalized getter hops, and mid-omitted defaulted arguments.
  // The admission guards below are mirrored in the registrar's auto-collection (`ComposableThunkInjector`): the
  // producer emits an op-13/op-11 id only for a declaration the registrar would register from the same compile. A
  // mismatch costs coverage (the install rejects an unregistered id), never a crash.

  /**
   * The mid-omission cap, mirrored by `ComposableThunkInjector.MAX_SENTINEL_MASKABLE_DEFAULTED`. A registered call that
   * omits a defaulted parameter before a supplied one (`padding(vertical = 1.dp)`) emits the
   * `[OP_PUSH_DEFAULT_OMITTED]` sentinel in that position only when the callee has at most this many defaulted source
   * parameters, because the registrar's sentinel-masked invoker enumerates omission subsets (up to 2^(cap-1) call
   * shapes per arity branch) and both sides must derive "sentinel-served" from the same declaration fact.
   *
   * The ladder is exponential, so the cap cannot be raised much: `TextStyle.copy(lineHeight = …)` (17 leading defaulted
   * slots) would need `2^17` shapes. Beyond the cap the call uses the omitted-slot-keyed id ([omittedSlotFnId]), which
   * pins one exact shape per id, provided the callee also passes [isAutoRegisterableFactory]; otherwise it bails. At or
   * below the cap one registration covering every subset is affordable and more robust to edits.
   */
  private const val MAX_SENTINEL_MASKABLE_DEFAULTED: Int = 4

  // Compose stability annotations that admit a factory by function or return-class marking.
  private const val STABLE_FQN: String = "androidx.compose.runtime.Stable"
  private const val IMMUTABLE_FQN: String = "androidx.compose.runtime.Immutable"
  private const val NOTHING_FQN: String = "kotlin.Nothing"

  // Bound on the transitive supertype-marker walk (`RoundedCornerShape : CornerBasedShape : Shape` is 2 levels).
  private const val MAX_STABLE_SUPERTYPE_WALK: Int = 5

  // Stdlib return types that are immutable by convention. The read-only collection interfaces are admitted (faithful
  // code never mutates `listOf`/`mapOf` results through them); kotlinx.collections.immutable is matched by package.
  private val STDLIB_STABLE_RETURN_FQNS: Set<String> = setOf(
    "kotlin.String", "kotlin.Int", "kotlin.Long", "kotlin.Float", "kotlin.Double", "kotlin.Boolean",
    "kotlin.Char", "kotlin.Short", "kotlin.Byte", "kotlin.Pair", "kotlin.Triple",
    "kotlin.collections.List", "kotlin.collections.Set", "kotlin.collections.Map",
    // kotlin.ranges: deeply immutable value carriers (`0..count`).
    "kotlin.ranges.IntRange", "kotlin.ranges.LongRange", "kotlin.ranges.CharRange",
    // compose-ui geometry/unit: @Immutable value classes over packed primitives. Listed explicitly because the
    // annotation walk keys on the pseudo-constructor functions' own @Stable marker, and klib-deserialized markers are
    // not reliable.
    "androidx.compose.ui.geometry.Offset", "androidx.compose.ui.geometry.Size",
    "androidx.compose.ui.unit.IntOffset", "androidx.compose.ui.unit.IntSize",
  )
  private const val KOTLINX_IMMUTABLE_PKG_PREFIX: String = "kotlinx.collections.immutable."

  /**
   * The curated reactive-source return types, widening [isAutoRegisterableFactory]'s stable-return gate to getters such
   * as `vm.uiState()` or `store.events()` that return a reactive handle rather than a stable value. Sound for the same
   * re-execution reason: the compiled body re-runs the getter on every recomposition and reads through the same handle,
   * the invoker replays the identical call, and a `Flow`/`StateFlow`/`SharedFlow`/Decompose `Value` is stable by
   * contract (its identity, not its content, is what the call produces). A curated type set on purpose, mirrored
   * verbatim by `ComposableThunkInjector.REACTIVE_SOURCE_RETURN_FQNS`; a one-sided widening produces ids nothing
   * registers.
   */
  private val REACTIVE_SOURCE_RETURN_FQNS: Set<String> = setOf(
    "kotlinx.coroutines.flow.Flow",
    "kotlinx.coroutines.flow.StateFlow",
    "kotlinx.coroutines.flow.SharedFlow",
    "com.arkivanov.decompose.value.Value",
  )

  /**
   * Converts [fn]'s body into an [OpStreamModel], or returns null if any part of it falls outside the supported subset
   * (the caller keeps the compiled baseline). Read-only: it mutates no IR. [fn] need not be `@Composable` itself
   * (content lambdas are converted through it); choosing which functions to convert is the caller's job.
   */
  public fun bodyToOpStream(
    fn: IrSimpleFunction,
    memo: MemoModel? = null,
    groupKeys: Boolean = false,
    wrapContent: Boolean = false,
    layoutKeys: Boolean = false,
    inlineWrap: Boolean = false,
    strongSkipping: Boolean = true,
    elementKeys: Boolean = false,
    callGroups: Boolean = false,
    installedIds: Set<Int>? = null,
    literalReads: Boolean = false,
    effectGroups: Boolean = false,
  ): OpStreamModel? {
    val body = fn.body as? IrBlockBody ?: return null // only block bodies (expression body → bail)
    if (valueCallWriterRefused(fn, memo, callGroups)) return null
    // The home module (passed below) bounds `val` const-folding: only a same-module `val` is recompiled with [fn], and
    // the iOS silent-stale gate reads only this module's manifest (see [constFold]). One ordinal space per converted
    // composable ([ConversionState]).
    val conversion = ConversionState(
      memo = memo,
      inlineLambdas = if (memo != null) inlineLambdasOf(fn) else emptySet(),
      groupKeys = groupKeysFor(fn, memo, groupKeys),
      wrapContent = wrapContent,
      layoutKeys = layoutKeys,
      inlineWrap = inlineWrapFor(fn, memo, inlineWrap),
      elementKeys = elementKeys,
      callGroups = if (callGroupsFor(fn, memo, callGroups)) callGroupsOf(fn, effectGroups) else emptyMap(),
      callGroupsOn = callGroupsFor(fn, memo, callGroups),
      effectGroups = effectGroups,
      installedIds = installedIds,
      literalKeys = if (literalReads) literalKeyIndex(fn) else null,
    )
    return statementsToStream(
      body.statements,
      // The block parameter space is receivers then source parameters ([blockParams]), the list the adapter numbers
      // its `a1..aM` slots over and the funKey publishes, so `OP_LOAD_PARAM 0` of an extension composable is its
      // receiver.
      fn.blockParams(),
      fn.fileOrNull?.module,
      conversion,
      fn.symbol,
      valueReturning = fn.isValueSubject(), // tail return via op-45
      memoSlots = memo != null,
      // Settle each loop group's coalescable realization over the finished stream (see [realizeLoopGroups]). The
      // top-level body is the restart group, and nothing of this composable follows it inside that group.
    )?.let { realizeLoopGroups(it, siblingFollows = false) }
      ?.let { rebaseCaptures(it) }
      ?.takeIf { returnsItsValue(fn, it) }
      ?.takeIf { strongSkipping || memo == null || sharedMemoSite(it, conversion.callGroupKeys) == null }
      ?.takeIf { opensEveryCallGroup(it, conversion) }
      ?.let { m ->
        if (!conversion.salts()) {
          m
        } else {
          // A wrapper under an unsalted key would be re-entered under a moved layout, the misread it exists to stop.
          keyGroupsByLayout(m, conversion)?.model ?: m.takeUnless { hasInlineWrapper(it) } ?: return null
        }
      }
  }

  /**
   * Whether [fn]'s groups are keyed for the compiled body to share. Only under the memo model with the adapter's arm:
   * a re-entered compiled group must find its interior memoization slots paid, and the adapter makes "one slot per
   * capture" exact only where it arms. Never for an inline [fn]: its body is spliced into every caller, which nothing
   * reloads, and its keys would land in their groups. Never for a value [fn]: the adapter keeps its lowered body and
   * arms and keys only the delta copy, so the body that runs has Compose's own memoization, not this model's.
   */
  private fun groupKeysFor(fn: IrSimpleFunction, memo: MemoModel?, groupKeys: Boolean): Boolean =
    groupKeys && memo?.arm == true && !fn.isInline && !fn.isValueSubject()

  /**
   * Whether [fn]'s inline contents are wrapped, for the reasons [groupKeysFor] gives: a compiled group re-entered under
   * a shared key must find its memoization slots paid as the model pays them.
   */
  private fun inlineWrapFor(fn: IrSimpleFunction, memo: MemoModel?, inlineWrap: Boolean): Boolean =
    inlineWrap && memo?.arm == true && !fn.isInline && !fn.isValueSubject()

  /**
   * Whether [fn]'s calls get their groups, where the post pass can open the same ones: it applies no anchor of an
   * inline or value function ([groupKeysFor]), and a call group only one body opened would move the call's slots out of
   * the caller's group on that body alone.
   */
  private fun callGroupsFor(fn: IrSimpleFunction, memo: MemoModel?, callGroups: Boolean): Boolean =
    callGroups && memo?.arm == true && !fn.isInline && !fn.isValueSubject()

  /**
   * With call groups on, a value composable whose body calls something that writes into its caller's group is not
   * converted. It gets no call groups (the post pass leaves a value body unarmed, and its groups would sit in its
   * caller's group), so those calls stay positional, and a line added above such a call (`rememberLazyListState()`)
   * could crash the first switch. Off with the switch.
   */
  private fun valueCallWriterRefused(fn: IrSimpleFunction, memo: MemoModel?, callGroups: Boolean): Boolean =
    callGroups && memo?.arm == true && !fn.isInline && fn.isValueSubject() && callGroupsOf(fn).isNotEmpty()

  /** True when [fn] returns something other than `Unit`: a value subject, whose tail converts via op-45. */
  private fun IrSimpleFunction.isValueSubject(): Boolean =
    returnType.classFqName?.asString() != UNIT_FQN

  /**
   * A value subject's stream must end in [OP_RETURN_VALUE], the only channel its value reaches the caller through.
   *
   * Without this guard such a stream would be published as covered: `HotSwanBlocks.install` accepts a value stream
   * that omits op-45, `runOps` falls off the end returning null, `consultValue` wraps it as a present result, and the
   * injected prologue's `return r[0] as T` hands the caller a null (a cast failure for a non-null `T`, a silently wrong
   * value for a nullable one). Every value subject that converts goes through [appendValueReturn], which appends op-45
   * last; this check keeps that true by construction. [opsEncodedFactoryOps] has the nested (op-46) twin.
   */
  private fun returnsItsValue(fn: IrSimpleFunction, model: OpStreamModel): Boolean =
    !fn.isValueSubject() || (model.ops.isNotEmpty() && model.ops.last() == OP_RETURN_VALUE)

  /**
   * [bodyToOpStream]'s result plus, when it bails, every reason it bailed, so a non-reloadable body can name its cause
   * (like the adapter's `AdapterSkipReasonCode`).
   *
   * ## Why every blocker, not just the first
   * A real body is often blocked by several independent constructs at once, so removing one of them converts nothing.
   * With the full list, the number of bodies a fix would free is a count (bodies whose list is exactly that one code)
   * rather than a projection. [collectAll] therefore keeps walking the remaining top-level statements after a failure,
   * rewinding the scope so each statement is judged independently.
   *
   * ## Why the success path matches [bodyToOpStream]
   * The collector is consulted only in [statementsToStream]'s failure branch, so a body where no statement fails
   * produces the same ops, consts and ordinals as the production entry. `ProducerDiagnosisParityTest` asserts that over
   * the golden fixture corpus.
   */
  internal fun bodyToOpStreamDiagnosed(
    fn: IrSimpleFunction,
    memo: MemoModel? = null,
    groupKeys: Boolean = false,
    wrapContent: Boolean = false,
    layoutKeys: Boolean = false,
    inlineWrap: Boolean = false,
    strongSkipping: Boolean = true,
    elementKeys: Boolean = false,
    callGroups: Boolean = false,
    installedIds: Set<Int>? = null,
    literalReads: Boolean = false,
    effectGroups: Boolean = false,
  ): Diagnosis {
    val body = fn.body as? IrBlockBody
      ?: return Diagnosis(
        null,
        listOf(
          ProducerBail(
            ProducerSkipReasonCode.NO_BLOCK_BODY,
            "no IrBlockBody (expression body, `expect`, `external` or abstract) — nothing to convert",
            sourceLineOf(fn, fn.startOffset),
          ),
        ),
      )
    if (valueCallWriterRefused(fn, memo, callGroups)) {
      return Diagnosis(
        null,
        listOf(
          ProducerBail(
            ProducerSkipReasonCode.VALUE_CALL_WRITER,
            "this value composable calls something that writes into its caller's group, and a value body gets no " +
              "call groups, so a line added above such a call would have it read another call's slots on the " +
              "first switch. Left to the compiled reload",
            sourceLineOf(fn, fn.startOffset),
          ),
        ),
      )
    }
    val conversion = ConversionState(
      fn.fileOrNull,
      diagnosing = true,
      memo = memo,
      inlineLambdas = if (memo != null) inlineLambdasOf(fn) else emptySet(),
      groupKeys = groupKeysFor(fn, memo, groupKeys),
      wrapContent = wrapContent,
      layoutKeys = layoutKeys,
      inlineWrap = inlineWrapFor(fn, memo, inlineWrap),
      elementKeys = elementKeys,
      callGroups = if (callGroupsFor(fn, memo, callGroups)) callGroupsOf(fn, effectGroups) else emptyMap(),
      callGroupsOn = callGroupsFor(fn, memo, callGroups),
      effectGroups = effectGroups,
      installedIds = installedIds,
      literalKeys = if (literalReads) literalKeyIndex(fn) else null,
    )
    val collected = ArrayList<ProducerBail>()
    val realized = statementsToStream(
      body.statements,
      fn.blockParams(), // mirrors the production entry (see [bodyToOpStream])
      fn.fileOrNull?.module,
      conversion,
      fn.symbol,
      collector = collected,
      valueReturning = fn.isValueSubject(), // mirrors the production entry
      memoSlots = memo != null,
      // …including the loop-group realization, or the diagnosed stream would differ from the produced one
      // (`ProducerDiagnosisParityTest`).
    )?.let { realizeLoopGroups(it, siblingFollows = false) }
    // …and the capture renumbering. It refuses only a stream it cannot size, which must be named, not a silent bail.
    val model = realized?.let { rebaseCaptures(it) }
    if (realized != null && model == null) {
      return Diagnosis(
        null,
        listOf(
          ProducerBail(
            ProducerSkipReasonCode.UNCLASSIFIED,
            "the converted stream holds an op the capture renumbering cannot size, so a capture load could not " +
              "be moved past its ancestors' captures — refused rather than published with a wrong index",
            sourceLineOf(fn, fn.startOffset),
          ),
        ),
      )
    }
    // …and the value-stream termination invariant ([returnsItsValue]), the one shape [NON_UNIT_SUBJECT] names.
    if (model != null && !returnsItsValue(fn, model)) {
      return Diagnosis(
        null,
        listOf(
          ProducerBail(
            ProducerSkipReasonCode.NON_UNIT_SUBJECT,
            "the composable returns ${fn.returnType.classFqName?.asString() ?: "a non-Unit value"} but its " +
              "converted stream does not end in op-45, so the value would never reach the caller — refused " +
              "rather than published as covered",
            sourceLineOf(fn, fn.startOffset),
          ),
        ),
      )
    }
    // …and the same strong-skipping refusal, at the same point.
    val shared = if (model != null && !strongSkipping && memo != null) sharedMemoSite(model, conversion.callGroupKeys) else null
    if (shared != null) {
      return Diagnosis(
        null,
        listOf(
          ProducerBail(
            ProducerSkipReasonCode.STRONG_SKIPPING_MEMO,
            "the body memoizes a capturing lambda in $shared, a group the compiled body shares, and this module's " +
              "Compose runs without strong skipping, so the compiled body may have memoized nothing there: the " +
              "first switch would read its slots off. Left to the compiled reload",
            sourceLineOf(fn, fn.startOffset),
          ),
        ),
      )
    }
    // …and a converted body must open every call group its source names, as the compiled one does.
    if (model != null && !opensEveryCallGroup(model, conversion)) {
      return Diagnosis(
        null,
        listOf(
          ProducerBail(
            ProducerSkipReasonCode.CALL_GROUP_UNOPENED,
            "a call that writes into its caller's group reached the stream without the group its compiled body opens " +
              "around it, so the two bodies would keep its slots in different groups. Left to the compiled reload",
            sourceLineOf(fn, fn.startOffset),
          ),
        ),
      )
    }
    // The classifier's last branch is UNCLASSIFIED, so `collected` is non-empty whenever the model is null; this keeps
    // a silent bail impossible even if a future path returns null without passing the funnel.
    if (model == null && collected.isEmpty()) {
      collected += ProducerBail(
        ProducerSkipReasonCode.UNCLASSIFIED,
        "the conversion bailed without reaching the classifier funnel",
        sourceLineOf(fn, fn.startOffset),
      )
    }
    // The same re-keying [bodyToOpStream] ends with, so the two stay op-identical.
    val rekeyed = if (model != null && conversion.salts()) keyGroupsByLayout(model, conversion) else null
    if (model != null && conversion.salts() && rekeyed == null && hasInlineWrapper(model)) {
      return Diagnosis(
        null,
        listOf(
          ProducerBail(
            ProducerSkipReasonCode.UNCLASSIFIED,
            "the converted stream holds an op the key salting cannot size, so an inline content's wrapper would keep a " +
              "key blind to its layout: refused rather than published",
            sourceLineOf(fn, fn.startOffset),
          ),
        ),
      )
    }
    val finished = rekeyed?.model ?: model
    val salted = rekeyed?.let { anchorsFor(conversion.anchors, it.keys, strongSkipping) } ?: IntArray(0)
    // The call groups' anchors are the source's, the same ones an unconverted body carries.
    return Diagnosis(
      finished,
      collected,
      salted + callGroupAnchorsOf(fn, memo, conversion.callGroupsOn, conversion.effectGroups),
      literalKeys = conversion.literalKeys?.allKeys?.toSet(),
      literalForeign = conversion.literalKeys?.foreignPaths?.toSet(),
    )
  }

  /**
   * [bodyToOpStreamDiagnosed]'s result: the produced stream (null when it bailed), every recorded blocker, and the
   * anchors of the groups the stream keyed (`@HotSwanGroupKeys`), [GROUP_ANCHOR_WIDTH] ints each.
   */
  internal class Diagnosis(
    val model: OpStreamModel?,
    val bails: List<ProducerBail>,
    val anchors: IntArray = IntArray(0),
    /**
     * Every key the literal wrap gives the literals of the converted body's own file that this conversion read, or
     * null when it did not read literals.
     */
    val literalKeys: Set<String>? = null,
    /** The paths of other files whose literals it read, as constants; null as for [literalKeys]. */
    val literalForeign: Set<String>? = null,
  )

  /**
   * Where [stream], run in a group the compiled body shares by construction, pays a plain or suspend lambda's
   * memoization slots (an [OP_MEMO_SLOTS] run other than a composable lambda's cache), or null. Without strong skipping
   * Compose memoizes a lambda only when every capture is stable, so the compiled body may have paid nothing there and
   * the first switch would read its slots off (a `rememberSaveable` reading another slot's value can crash natively).
   * Shared by construction: the body's own group with what runs in it (an op-20 expansion, a value arm, an ungrouped
   * loop), and a content its callee runs without a wrapper of ours. Not walked: a group only the interpreted body keys,
   * which the first switch re-creates (an arm, a grouped loop, a `key()`, a local composable lambda, a wrapped inline
   * content). A W content is walked like any content and pays nothing: its frame pays memoization only where group
   * keys anchor it, never without strong skipping.
   */
  private fun sharedMemoSite(stream: OpStreamModel, callKeys: Set<Int>, where: String = "its own group"): String? {
    val ops = stream.ops
    fun nested(ci: Int, inWhere: String = where): String? =
      (stream.consts.getOrNull(ci) as? Const.Nested)?.stream?.let { sharedMemoSite(it, callKeys, inWhere) }
    // The groups open here, each true when only the interpreted body keys it (a wrapper, a `key()`); a call group is
    // false: the compiled body opens it under the same key, so what it holds is shared.
    val open = ArrayList<Boolean>()
    var i = 0
    while (i < ops.size) {
      val width = opWidth(ops, i)?.takeIf { it > 0 && i + it <= ops.size } ?: return "$where (an op it cannot size)"
      val op = ops[i]
      if (op == OP_START_REPLACE_GROUP_CODE) open += true
      if (op == OP_START_MOVABLE_GROUP) open += ops[i + 1] !in callKeys
      if (op == OP_END_REPLACE_GROUP_CODE || op == OP_END_MOVABLE_GROUP) open.removeLastOrNull()
      val found = if (open.any { it }) {
        null
      } else {
        when (op) {
          OP_MEMO_SLOTS -> where.takeIf { (0 until ops[i + 1]).any { k -> ops[i + 2 + k] != MEMO_SLOT_CACHE_COMPOSABLE } }
          OP_INVOKE_INLINE_COMPOSABLE, OP_ELVIS -> nested(ops[i + 1])
          OP_IF_VALUE -> nested(ops[i + 1]) ?: nested(ops[i + 2])
          OP_FOREACH, OP_REPEAT -> if (ops[i + 1] == LOOP_GROUP_NONE) nested(ops[i + 2]) else null
          else -> contentsBuiltAt(ops, i).firstNotNullOfOrNull { nested(it, "a content its callee runs without a wrapper of ours") }
        }
      }
      if (found != null) return found
      i += width
    }
    return null
  }

  /**
   * [anchors] with the keys [keyGroupsByLayout] gave their groups, cut to the ones the compiled body may share.
   * Dropped: a key the finished stream opens no group with (a loop group [realizeLoopGroups] left unrealized, an anchor
   * recorded in a discarded sub-conversion), a group whose layout the model does not know exactly, a key two anchors
   * claim, and every group key when [shareKeys] is false (without strong skipping no layout of the model's can be
   * promised as Compose's). Each of those would hand a compiled group a key its interpreted twin does not use, or one
   * whose slots it would misread. An inline wrapper is never dropped: one that cannot be promised goes on as
   * [GROUP_ANCHOR_INLINE_UNSHARED].
   */
  private fun anchorsFor(anchors: List<Int>, keys: Map<Long, GroupKey>, shareKeys: Boolean): IntArray {
    val claims = HashMap<Long, Int>()
    for (a in anchors.indices step GROUP_ANCHOR_WIDTH) {
      val id = groupKeyId(anchors[a], anchors[a + GROUP_ANCHOR_WIDTH - 1])
      claims[id] = (claims[id] ?: 0) + 1
    }
    val out = ArrayList<Int>(anchors.size)
    for (a in anchors.indices step GROUP_ANCHOR_WIDTH) {
      val id = groupKeyId(anchors[a], anchors[a + GROUP_ANCHOR_WIDTH - 1])
      val group = keys[id] ?: continue
      // An inline wrapper sits in the stream whether or not the model can promise its layout, so the compiled lambda
      // must open one too: around a callee that opens no group of its own, a wrapper only the interpreted body opened
      // would shift every later slot of the caller. One it cannot promise goes on as [GROUP_ANCHOR_INLINE_UNSHARED].
      out += when {
        shareKeys && group.exact && claims[id] == 1 -> anchors[a]
        anchors[a] == GROUP_ANCHOR_INLINE -> GROUP_ANCHOR_INLINE_UNSHARED
        else -> continue
      }
      for (k in 1 until GROUP_ANCHOR_WIDTH - 1) out += anchors[a + k]
      out += group.key
    }
    return out.toIntArray()
  }

  /**
   * The reload dispatch funKey of [fn] itself, `"<fqName>(<loweredParamTypeFqns>)".hashCode()`, identical to the
   * runtime's `hotswanFunKey`/`composableFunKey`. The manifest keys each produced stream by it so the device routes an
   * installed stream to its composable. Null when [fn] has no resolvable fq-name. Shares [calleeKey]'s derivation.
   */
  public fun funKeyFor(fn: IrSimpleFunction): Int? = calleeKey(fn)

  /**
   * True if [fn] is an eligible manifest subject, a `@Composable`. Whether it yields a stream is decided by
   * [bodyToOpStream]; this is only the coarse gate.
   */
  public fun isEligibleComposable(fn: IrSimpleFunction): Boolean = fn.isComposable()

  /**
   * The state shared by one whole conversion: exactly one instance per top-level [bodyToOpStream], threaded through
   * every nested scope it builds (a conditional branch, a content lambda, an inline-expanded callee). It makes
   * [nextBranchOrdinal], and so every branch group key, unique across the whole stream: an op-20 expansion and a
   * content stream can place their groups as siblings of the enclosing body's in one composer, and two sibling replace
   * groups sharing a key would silently reuse the wrong slots.
   */
  private class ConversionState(
    /**
     * The converted composable's source file, used only to resolve a bail's line number ([classifyBail], [lineOf]).
     * Null on the production path, so it cannot influence an emitted op.
     */
    val file: IrFile? = null,
    /**
     * True only for a [bodyToOpStreamDiagnosed] conversion. [statementsToStream]'s failure branch skips [classifyBail]
     * when it is false, so the reason machinery costs the production path nothing. It lives here rather than on the
     * `collector` parameter because a nested `statementsToStream` inside a diagnosed conversion has no collector of its
     * own yet must still classify; that is how the deepest reason reaches the top.
     */
    val diagnosing: Boolean = false,
    /** What this conversion pays for Compose's lambda memoization, or null to pay nothing ([OP_MEMO_SLOTS]). */
    val memo: MemoModel? = null,
    /**
     * The lambdas of the converted body that are arguments of an `inline` callee's inlined parameter
     * ([inlineLambdasOf]): Compose splices them into the caller instead of memoizing them.
     */
    val inlineLambdas: Set<IrFunction> = emptySet(),
    /**
     * Salt the keys of the groups this body re-opens with their own-slot layout ([keyGroupsByLayout]) and record which
     * element each exact one belongs to ([anchors]), so the compiled body can carry the same keys; a content the
     * compiled body can share is keyed too. Only under the memo model: a re-entered compiled group must find its
     * interior slots paid.
     */
    val groupKeys: Boolean = false,
    /**
     * Build every content a callee does not inline as a `ComposableLambdaImpl` ([OP_CONTENT_LAMBDA_KEY]), anchored or
     * not. A bare content runs in its callee's group among the callee's own slots, where a `remember` of its reads the
     * slot the callee's next own value owns (`ContentWrapTest`); a compiled content never does, since Compose wraps
     * each one in a lambda whose invoke opens a group of its own.
     */
    val wrapContent: Boolean = false,
    /**
     * Salt every group key with its own-slot layout ([keyGroupsByLayout]) even without group keys. A key that ignores
     * the layout re-enters a group an edit gave one more own slot with every later slot one off: the inserted
     * `remember` adopts its neighbour's value, or casts one of another type. Group keys salt already.
     */
    val layoutKeys: Boolean = false,
    /**
     * Bracket each inline callee's content with a replace group keyed by the content's own-slot layout, anchored so the
     * compiled lambda opens the same group ([GROUP_ANCHOR_INLINE]). Compose opens none around such a content, so both
     * bodies write its slots straight into whatever group the inline callee runs it in (for `Column`,
     * `ReusableComposeNode`'s, under a constant key): an edit that moves those slots would re-enter that group and read
     * them one off. With the wrapper a moved layout moves the key and re-creates only that content.
     */
    val inlineWrap: Boolean = false,
    /**
     * Key each composable conditional's arms by its condition ([elementBranchKey]) instead of its ordinal among the
     * function's conditionals. An ordinal names a position, so an arm inserted above same-layout siblings would take
     * the first one's key and every moved arm would re-enter its neighbour's group and state.
     */
    val elementKeys: Boolean = false,
    /**
     * The group each compiled call that writes into its caller's group runs in, by call ([callGroupsOf]); empty when
     * call groups are off.
     */
    val callGroups: Map<IrCall, CallGroup> = emptyMap(),
    /**
     * Whether this body's calls get their groups ([callGroupsFor]); an op-20 expansion then opens its callee's too
     * ([expandedCallGroups]), since the callee's compiled body carries them.
     */
    val callGroupsOn: Boolean = false,
    /** Whether the effect calls get call groups too ([callGroupsOf]). */
    val effectGroups: Boolean = false,
    /**
     * Every id the running app registered, when this compile is a resident save against the installed build; null
     * otherwise. A file-private callee outside it is expanded instead of called ([appendCompiledCall]).
     */
    val installedIds: Set<Int>? = null,
    /** The literals the literal wrap keys in the converted body, when this compile reads them ([literalReadOps]). */
    val literalKeys: LiteralKeyIndex? = null,
  ) {
    /**
     * The call groups of each callee an op-20 expansion converted, by call. Its calls sit in its own IR, so they never
     * collide with [callGroups]; its compiled body opens these groups under its own anchors.
     */
    val expandedCallGroups = HashMap<IrCall, CallGroup>()

    /**
     * Each lambda an op-19 rebuilds from its compiled factory, by fingerprint. Its body is the compiled one in both
     * bodies, so the call groups in it are opened there, never by the stream ([opensEveryCallGroup]).
     */
    val compiledLambdas = HashMap<Int, IrFunction>()

    /** The keys of every call group, which the layout pass leaves as they are: a call group is named by its call. */
    val callGroupKeys: Set<Int> get() = callGroups.values.mapTo(HashSet()) { it.key } + expandedCallGroups.values.map { it.key }

    /** Whether the finished stream's group keys are salted with their own-slot layouts. */
    fun keysByLayout(): Boolean = groupKeys || layoutKeys

    /** Whether any key of the finished stream is salted: every one ([keysByLayout]), or the inline wrappers alone. */
    fun salts(): Boolean = keysByLayout() || inlineWrap

    /** How many inline contents of each callee this conversion has wrapped or passed over, in pre-order. */
    val inlineOccurrences = HashMap<Int, Int>()

    /**
     * Each inline wrapper's bookkeeping id (callee, occurrence, slot: unique, so its anchor is claimed once) to the
     * base its runtime key is salted from (callee and slot only). An id names one element, so an entry left by a
     * rolled-back attempt can only describe the same element again.
     */
    val inlineBases = HashMap<Int, Int>()

    /**
     * `[kind, startOffset, endOffset, index, key]` per element whose group this conversion keyed, for
     * `@HotSwanGroupKeys` ([GROUP_ANCHOR_WIDTH] ints each). Rolled back with the ops that carry the keys.
     */
    val anchors = ArrayList<Int>()

    /** How many content lambdas of each callee id this conversion has keyed, in pre-order: a content key's occurrence. */
    val contentOccurrences = HashMap<Int, Int>()

    /**
     * The ids of the unit callees this conversion called that may write into the caller's group
     * ([mayWriteCallerSlots]). An id names one callee, so an entry left by a rolled-back attempt can only describe the
     * same callee again.
     */
    val callerSlotCallees = HashSet<Int>()

    /** The next composable-conditional ordinal. Advanced only by an [OP_IF] site (a value `if` opens no group, so
     *  adding one never shifts a composable branch's key). */
    var nextBranchOrdinal: Int = 0

    /** Under [elementKeys]: how many conditionals of each condition fingerprint this conversion has keyed, pre-order. */
    val branchOccurrences = HashMap<String, Int>()

    /**
     * The next loop ordinal (shared by [OP_FOREACH] and [OP_REPEAT], so sibling `repeat` and `forEach` loops never mint
     * the same group key) and the next `key(…)` movable-group ordinal. Separate from [nextBranchOrdinal] and from each
     * other so an ordinal moves only when a construct of its own kind is added or removed above it. Conversion-wide
     * because an op-20 expansion and a content stream place their groups as siblings of the enclosing body's, where
     * Compose looks groups up by key: a per-stream counter would let two sibling loops both take ordinal 0.
     */
    var nextLoopOrdinal: Int = 0
    var nextKeyedOrdinal: Int = 0

    /** The next local `@Composable` lambda ordinal ([OP_MAKE_COMPOSABLE_LAMBDA]'s key), its own space for the same reason. */
    var nextLambdaOrdinal: Int = 0

    /**
     * The bail funnel (see [bodyToOpStreamDiagnosed]): the reason the conversion is currently failing, or null when no
     * abort boundary has reported one yet. Two rules keep the reported reason the right one:
     *  1. [statementsToStream]'s failure branch fills it by [classifyBail]ing the failing statement only if it is still
     *     null, so a nested stream (a content lambda, an inlined callee, a conditional branch) that aborts first keeps
     *     its more specific reason instead of the enclosing "the whole call failed";
     *  2. [appendStatement] returning `true` clears it, so a reason left by a nested abort inside a speculative
     *     alternative that later recovered (the `val x = …` EXIT-then-stored-local fallback) is never attributed to a
     *     later, unrelated failure.
     */
    var pending: ProducerBail? = null
  }

  /**
   * The `OP_STORE_LOCAL`/`OP_LOAD_LOCAL` slot allocator, shared by exactly the scopes that share the runtime frame
   * (`execOps`'s single `locals` list): a body and its conditional-branch streams. A content lambda (op-6/18) and an
   * op-20 expansion each run in a fresh `runOps` frame and get a fresh allocator. Branches must share it: a branch may
   * declare its own `val`, and a per-branch counter restarting at 0 would overwrite the enclosing body's slot 0.
   */
  private class SlotSpace {
    var next: Int = 0
  }

  /**
   * The outer-slot capture registry, shared by exactly the scopes that share the runtime frame, like [SlotSpace]; a
   * fresh frame (a content lambda, an op-42 plain lambda, an inline expansion) gets its own through the [BodyScope]
   * default. A conditional arm (`Container { if (c) Sink(outerLocal) }`) runs in its content body's frame, so a capture
   * it allocates must land in the content scope's registry and be pushed at that op-38/39/40 call site; a per-branch
   * registry would be dropped, and the arm's `OP_LOAD_PARAM (params.size + k)` would collide with the parent's capture
   * k or fall out of bounds.
   *
   * Not rewound by [BodyScope.mark]/[BodyScope.restore]: a failed attempt leaves an unused entry, costing one pushed
   * parameter nobody reads, while every emitted load, `capCount` and the widened `valueParamCount` derive from the same
   * append-only, slot-deduplicated registry. Truncating it would reassign an index an already-emitted load holds.
   */
  private class CaptureSpace {
    /** How the invoking frame loads each capture, in first-use order (index k = extra param k). */
    val sources = ArrayList<CaptureSource>()

    /** Dedup: source → its capture index k in [sources]. */
    val idxBySource = HashMap<CaptureSource, Int>()
  }

  /**
   * A capture's load in the invoking frame: [OP_LOAD_LOCAL] of the slot that binds it, or [OP_LOAD_PARAM] of a param
   * of that frame or of a capture it took itself, when the value lives two or more frames out
   * ([BodyScope.captureOfValue]).
   */
  private data class CaptureSource(val op: Int, val operand: Int)

  /**
   * The per-body conversion scope: the emitted [ops] and [consts], the enclosing function's source value parameters
   * ([enclosingParams], which `OP_LOAD_PARAM` forwards; its size is the model's [OpStreamModel.valueParamCount]), the
   * [home] module for `val` folding, and the local state: [localSlots] (a stored `val`'s symbol to its slot, assigned
   * in first-binding order) and [delegatedReadOps] (a delegated local's getter symbol to its read sequence
   * `[OP_LOAD_LOCAL, slot, OP_INVOKE_GETTER, stateValueGetterId]`).
   *
   * Staged consts: a Modifier-chain classification must embed const-pool indices in its ops while it can still fail
   * midway, so it stages its consts ([stageConst] hands out the index the entry will occupy after [commitStaged]) and a
   * failed attempt drops them ([dropStagedTo]). The commit happens at each emission unit's success point, before its
   * own emission, so direct appends (a [pushArg] literal) land after every staged entry, where the staged indices
   * assumed.
   */
  private class BodyScope(
    val enclosingParams: List<IrValueParameter>,
    val home: IrModuleFragment?,
    /** Shared across the whole conversion (see [ConversionState]). */
    val conversion: ConversionState,
    /** Shared with the scopes that share the runtime frame (see [SlotSpace]). */
    val slots: SlotSpace = SlotSpace(),
    /** Shared with the scopes that share the runtime frame, exactly like [slots] (see [CaptureSpace]). */
    val captures: CaptureSpace = CaptureSpace(),
    // Inline-expansion recursion state, propagated into every nested `statementsToStream` (an inlined callee body and a
    // content stream): [inlineDepth] counts the inline frames above this body (capped by [MAX_INLINE_DEPTH]), and
    // [inProgressInlineKeys] holds the [stableKey]s of the callees being inlined on the path here (a callee already in
    // it bails as a cycle). A content recursion forwards both unchanged: it is not a new inline frame, but a private
    // callee reached inside it must still see them.
    val inlineDepth: Int = 0,
    val inProgressInlineKeys: Set<String> = emptySet(),
    /**
     * The enclosing body's scope, for nested-content capture resolution (op-38/39): a read the nested walk cannot
     * resolve locally may resolve to an outer local or delegate slot (or, from a lambda's fresh frame, an outer
     * parameter), which then rides the stream as a capture (the outer stream pushes the value; the nested stream reads
     * it as an extra parameter past [enclosingParams]). Null at the top level, for inline-expansion frames (they share
     * nothing) and for branch and loop streams (they share the frame). A value two or more frames out is relayed: each
     * frame in between captures the capture of the frame beyond it ([captureOfValue]), which is sound only because
     * [rebaseCaptures] numbers every frame's captures past its ancestors'.
     */
    val outer: BodyScope? = null,
    /**
     * This scope is a plain (suspend-lambda) body: only the composer-free grammar may emit ([appendPlainStatement]
     * replaces the statement dispatcher; [stackablePushOps] gates every composer-needing value ladder), mirroring the
     * runtime validator's `plainMode` allowlist.
     */
    val plainLambda: Boolean = false,
    /** The enclosing function returns a value: its tail `return <expr>` may convert to `[…push…, 45]`. */
    val valueReturning: Boolean = false,
    /**
     * The function a `return` in this frame may exit early ([OP_RETURN]): the frame's own, when it returns Unit; null
     * in a frame that owes a value. Shared with the scopes that share the frame.
     */
    val exitTarget: IrReturnTargetSymbol? = null,
    /**
     * Whether this frame lays its slots out as the compiled body does, so its lambda sites pay their memoization slots
     * ([OP_MEMO_SLOTS]). True for the body and for the content of an `inline` callee, whose groups both bodies share
     * under the same keys (the adapter's restart group, the inlined callee's node group): there the slots decide
     * alignment on the first switch. True for a branch or loop too, which the interpreter keys with its own ordinals so
     * the first switch re-creates them either way; paying keeps the compiled layout and costs nothing. False for a
     * plain lambda (Compose memoizes nothing outside a composable context), for the content of a non-inline callee and
     * for an op-53 body (the compiled slots sit inside a `ComposableLambdaImpl` restart group the interpreter does not
     * open), and for an op-20 expansion (the compiled callee writes them in its own group, the interpreter's would land
     * in the caller's). Shared with the frame.
     */
    val memoSlots: Boolean = false,
  ) {
    val ops = ArrayList<Int>()
    val consts = ArrayList<Const>()
    val localSlots = HashMap<IrValueSymbol, Int>()
    val delegatedReadOps = HashMap<IrSimpleFunctionSymbol, List<Int>>()

    /** Delegated-local write resolution: local setter symbol to receiver push prefix and setter id. */
    val delegatedWriteOps = HashMap<IrSimpleFunctionSymbol, DelegatedWrite>()

    /**
     * How the invoking frame loads each capture of this nested stream, in capture order (index k = extra parameter k).
     * A view over the frame-shared [captures] registry, so a branch sub-scope's allocations appear on the frame-owning
     * scope too (see [CaptureSpace]).
     */
    val captureSources: List<CaptureSource> get() = captures.sources

    /**
     * The nested-stream parameter index for a capture of [outerSlot], allocated on first use in the frame-shared
     * [captures] registry. `enclosingParams` is forwarded unchanged into every branch sub-scope ([childBranchScope]),
     * so `enclosingParams.size + k` is the same whether the frame-owning scope or one of its arms allocates.
     */
    fun captureParamIndex(outerSlot: Int): Int = captureParamIndex(CaptureSource(OP_LOAD_LOCAL, outerSlot))

    fun captureParamIndex(source: CaptureSource): Int {
      val k = captures.idxBySource.getOrPut(source) {
        captures.sources += source
        captures.sources.size - 1
      }
      return enclosingParams.size + k
    }

    /**
     * The param index through which [sym], a value an enclosing frame binds in a slot or takes as a param, reaches
     * this frame: a capture of that slot or param, or, two or more frames out, a capture of the capture each frame
     * between takes of it. Allocates along the way; null when no enclosing frame holds it (a `var`, an inline body's
     * caller, nothing). Correct at any depth only because [rebaseCaptures] numbers each frame's captures past its
     * ancestors' (a param load sits below them and never moves).
     */
    fun captureOfValue(sym: IrValueSymbol): Int? {
      val o = outer ?: return null
      o.ownLoad(sym)?.let { return captureParamIndex(it) }
      val p = o.captureOfValue(sym) ?: return null
      return captureParamIndex(CaptureSource(OP_LOAD_PARAM, p))
    }

    /**
     * How this frame loads [sym] itself: the slot binding it, or its parameter. A content frame finds the parameters
     * of the frames it runs in among its own, so only a lambda's fresh frame reaches an outer parameter by capture.
     */
    fun ownLoad(sym: IrValueSymbol): CaptureSource? {
      localSlots[sym]?.let { return CaptureSource(OP_LOAD_LOCAL, it) }
      val param = enclosingParams.indexOfFirst { it.symbol == sym }
      return if (param >= 0) CaptureSource(OP_LOAD_PARAM, param) else null
    }

    /**
     * Whether [captureOfValue] would resolve [sym], without allocating. It walks the same [ownLoad] so the two cannot
     * drift, even where its caller cannot tell: op-19 runs only in composable frames, which hold every outer param as
     * their own.
     */
    fun enclosingFrameAddresses(sym: IrValueSymbol): Boolean {
      var o = outer
      while (o != null) {
        if (o.ownLoad(sym) != null) return true
        o = o.outer
      }
      return false
    }

    /**
     * The read ops, in this frame, of a delegated local an enclosing frame declares: its read hop with the head
     * `[OP_LOAD_LOCAL, slot]` replaced by this frame's capture of that slot, relayed as [captureOfValue] relays a
     * value. The captured slot holds the live `State`, so the read stays live. Null when no enclosing frame declares
     * it, or its hop has another head.
     */
    fun captureOfDelegateRead(getter: IrSimpleFunctionSymbol): List<Int>? {
      val o = outer ?: return null
      val ops = o.delegatedReadOps[getter] ?: o.captureOfDelegateRead(getter) ?: return null
      val source = relayedHead(ops) ?: return null
      return listOf(OP_LOAD_PARAM, captureParamIndex(source)) + ops.drop(2)
    }

    /** [captureOfDelegateRead]'s write twin: the setter recipe with its receiver loaded from this frame's capture. */
    fun captureOfDelegateWrite(setter: IrSimpleFunctionSymbol): DelegatedWrite? {
      val o = outer ?: return null
      val write = o.delegatedWriteOps[setter] ?: o.captureOfDelegateWrite(setter) ?: return null
      val prefix = write.receiverPushOps
      if (prefix.size != 2) return null
      val source = relayedHead(prefix) ?: return null
      return DelegatedWrite(listOf(OP_LOAD_PARAM, captureParamIndex(source)), write.setterId)
    }

    /** Whether an enclosing frame declares the delegated local [setter] writes, without allocating. */
    fun enclosingFrameWrites(setter: IrSimpleFunctionSymbol): Boolean {
      var o = outer
      while (o != null) {
        if (o.delegatedWriteOps[setter] != null) return true
        o = o.outer
      }
      return false
    }

    /** The capture a hop's head load becomes one frame in: a slot, or the enclosing frame's own capture. */
    private fun relayedHead(ops: List<Int>): CaptureSource? = when {
      ops.size < 2 -> null
      ops[0] == OP_LOAD_LOCAL -> CaptureSource(OP_LOAD_LOCAL, ops[1])
      ops[0] == OP_LOAD_PARAM -> CaptureSource(OP_LOAD_PARAM, ops[1])
      else -> null
    }
    private val staged = ArrayList<Const>()

    fun allocSlot(): Int = slots.next++

    /** Stage [c] for the pool and return the index it will occupy once [commitStaged] runs. */
    fun stageConst(c: Const): Int {
      staged += c
      return consts.size + staged.size - 1
    }

    fun stagedMark(): Int = staged.size

    fun dropStagedTo(mark: Int) {
      while (staged.size > mark) staged.removeAt(staged.size - 1)
    }

    fun commitStaged() {
      consts += staged
      staged.clear()
    }

    /**
     * An atomic emission mark. A construct that appends directly into this scope can still fail partway (`key(k) { … }`
     * emits its group ops, then converts the block in place); everything it appended sits at the end of each list, so
     * [restore] truncates it exactly. It also rewinds the shared [SlotSpace] and [ConversionState] ordinals: a burned
     * sibling ordinal would re-key every later sibling's subtree, and a leaked slot would widen the frame.
     */
    fun mark(): Rollback = Rollback(
      ops = ops.size,
      consts = consts.size,
      // The staged contents, not just the size: a nested `commitStaged()` flushes them into [consts], which the
      // truncation then removes, destroying entries an outer in-flight chain still holds a [stageConst] index for.
      staged = ArrayList(staged),
      localSlots = HashMap(localSlots),
      delegatedReadOps = HashMap(delegatedReadOps),
      delegatedWriteOps = HashMap(delegatedWriteOps),
      slot = slots.next,
      branchOrdinal = conversion.nextBranchOrdinal,
      loopOrdinal = conversion.nextLoopOrdinal,
      keyedOrdinal = conversion.nextKeyedOrdinal,
      lambdaOrdinal = conversion.nextLambdaOrdinal,
      anchors = conversion.anchors.size,
      contentOccurrences = HashMap(conversion.contentOccurrences),
      inlineOccurrences = HashMap(conversion.inlineOccurrences),
      branchOccurrences = HashMap(conversion.branchOccurrences),
    )

    fun restore(m: Rollback) {
      while (ops.size > m.ops) ops.removeAt(ops.size - 1)
      while (consts.size > m.consts) consts.removeAt(consts.size - 1)
      staged.clear()
      staged.addAll(m.staged)
      localSlots.clear()
      localSlots.putAll(m.localSlots)
      delegatedReadOps.clear()
      delegatedReadOps.putAll(m.delegatedReadOps)
      delegatedWriteOps.clear()
      delegatedWriteOps.putAll(m.delegatedWriteOps)
      slots.next = m.slot
      conversion.nextBranchOrdinal = m.branchOrdinal
      conversion.nextLoopOrdinal = m.loopOrdinal
      conversion.nextKeyedOrdinal = m.keyedOrdinal
      conversion.nextLambdaOrdinal = m.lambdaOrdinal
      while (conversion.anchors.size > m.anchors) conversion.anchors.removeAt(conversion.anchors.size - 1)
      conversion.contentOccurrences.clear()
      conversion.contentOccurrences.putAll(m.contentOccurrences)
      conversion.inlineOccurrences.clear()
      conversion.inlineOccurrences.putAll(m.inlineOccurrences)
      conversion.branchOccurrences.clear()
      conversion.branchOccurrences.putAll(m.branchOccurrences)
    }

    class Rollback(
      val ops: Int,
      val consts: Int,
      val staged: List<Const>,
      val localSlots: Map<IrValueSymbol, Int>,
      val delegatedReadOps: Map<IrSimpleFunctionSymbol, List<Int>>,
      val delegatedWriteOps: Map<IrSimpleFunctionSymbol, DelegatedWrite>,
      val slot: Int,
      val branchOrdinal: Int,
      val loopOrdinal: Int,
      val keyedOrdinal: Int,
      val lambdaOrdinal: Int,
      val anchors: Int,
      val contentOccurrences: Map<Int, Int>,
      val inlineOccurrences: Map<Int, Int>,
      val branchOccurrences: Map<String, Int>,
    )

    /** Records that [key] is the group key of the element at [start]..[end] ([index] picks a `when` arm). */
    fun anchor(kind: Int, start: Int, end: Int, index: Int, key: Int) {
      // An op-20 expansion's elements belong to the callee's lowered body, which carries its own anchors; a
      // synthetic element has no source offsets to be found by.
      val anchoring = conversion.groupKeys || (kind == GROUP_ANCHOR_INLINE && conversion.inlineWrap)
      if (!anchoring || inlineDepth > 0 || start < 0 || end < start) return
      conversion.anchors += kind
      conversion.anchors += start
      conversion.anchors += end
      conversion.anchors += index
      conversion.anchors += key
    }
  }

  /**
   * Builds a model from a list of body statements, for [bodyToOpStream] and every nested stream. [enclosingParams] are
   * the source value parameters of the function these statements belong to, which `OP_LOAD_PARAM` forwards; their
   * count plus the captures is the model's [OpStreamModel.valueParamCount]. Each call is a fresh runtime frame with a
   * fresh [BodyScope].
   */
  private fun statementsToStream(
    statements: List<IrStatement>,
    enclosingParams: List<IrValueParameter>,
    home: IrModuleFragment?,
    // Explicit at every call site so a new nested-stream path cannot start a second ordinal space and mint duplicate
    // group keys.
    conversion: ConversionState,
    // The function these statements are the body of: only a `return` aimed at it, as the last statement, is the
    // implicit tail. Explicit for the same reason as [conversion].
    returnTarget: IrReturnTargetSymbol,
    inlineDepth: Int = 0,
    inProgressInlineKeys: Set<String> = emptySet(),
    // The diagnostic collector (see [bodyToOpStreamDiagnosed]); non-null only at the top-level diagnosed entry.
    collector: MutableList<ProducerBail>? = null,
    // The enclosing scope for nested-content conversions (op-38/39 capture resolution) and the sink the resolved outer
    // captures flow back through (the caller pushes them and picks the captured opcode). Null except at content sites.
    outerScope: BodyScope? = null,
    captureSink: MutableList<CaptureSource>? = null,
    // Convert these statements as a plain (composer-free) suspend-lambda body.
    plainLambda: Boolean = false,
    // The enclosing function returns a value (its tail return converts via op-45).
    valueReturning: Boolean = false,
    // Whether this new frame pays memoization slots (see [BodyScope.memoSlots]).
    memoSlots: Boolean = false,
  ): OpStreamModel? {
    // A fresh runtime frame (`runOps` allocates its own `locals`), so it owns fresh local slots and a fresh capture
    // registry (its captures surface at this frame's op-38/39/40 call site). A conditional branch shares its frame.
    val scope = BodyScope(
      enclosingParams, home, conversion, SlotSpace(),
      inlineDepth = inlineDepth, inProgressInlineKeys = inProgressInlineKeys,
      outer = outerScope, plainLambda = plainLambda, valueReturning = valueReturning,
      exitTarget = returnTarget.takeIf { (it.owner as? IrFunction)?.returnType?.isUnit() == true },
      memoSlots = memoSlots && !plainLambda,
    )
    var failed = false
    for ((index, stmt) in statements.withIndex()) {
      // The single bail boundary: every unsupported statement bails the whole body here, so a silent bail is
      // impossible by construction. The note a deeper guard left wins; otherwise [classifyBail] classifies the
      // statement, and its last branch is UNCLASSIFIED, so a reason is always produced.
      val mark = if (collector != null) scope.mark() else null
      if (stmt is IrReturn && index != statements.lastIndex && exitsFrame(stmt, scope)) {
        scope.ops += OP_RETURN
        break // what follows the return never runs
      }
      val early = earlyReturnOf(stmt, index == statements.lastIndex, returnTarget)
      if (early != null && conversion.diagnosing) {
        conversion.pending = ProducerBail(ProducerSkipReasonCode.EARLY_RETURN, early, lineOf(scope, stmt))
      }
      if (early != null || !appendStatement(stmt, scope)) {
        // Production (`diagnosing == false`) skips classification, so the funnel costs nothing there.
        val bail = if (conversion.diagnosing) conversion.pending ?: classifyBail(stmt, scope) else null
        if (bail != null) conversion.pending = bail
        if (collector == null) return null
        // Diagnostic mode only: record this blocker and keep walking so the full blocker set is reported, rewinding the
        // scope so the next statement is judged independently; `failed` discards the model. A collector implies
        // `diagnosing`, so `bail` is non-null; the fallback still records something if a future caller sets one alone.
        collector += bail ?: ProducerBail(
          ProducerSkipReasonCode.UNCLASSIFIED,
          "a collector was supplied without `diagnosing` — the bail was never classified",
          null,
        )
        conversion.pending = null
        failed = true
        mark?.let { scope.restore(it) }
      }
    }
    if (failed) return null
    // Hand the resolved outer captures back to the content site (which pushes them and picks op-38/39). The model's
    // valueParamCount covers the widened space (params plus captures), consistent with the wire's per-op bound.
    captureSink?.addAll(scope.captureSources)
    return OpStreamModel(
      scope.ops.toIntArray(),
      scope.consts,
      enclosingParams.size + scope.captureSources.size,
    )
  }

  /**
   * @return true if [stmt] matched a supported shape and appended its ops and consts; false means bail.
   *
   * Clears [ConversionState.pending] on success (rule 2 of the funnel): a reason left by a nested abort inside a
   * recovered speculative alternative must not be attributed to a later, unrelated failure.
   */
  private fun appendStatement(stmt: IrStatement, scope: BodyScope): Boolean =
    appendStatementUnnoted(stmt, scope).also { if (it) scope.conversion.pending = null }

  /**
   * Records why an inner statement of a container construct failed. `forEach` bodies ([appendForEachLoop]), `key(k)`
   * blocks ([appendKeyGroup]) and composable `when` branches ([composableBranchStream]) drive [appendStatement]
   * directly; without this the enclosing boundary would classify the container and report `LOOP_UNSUPPORTED`,
   * `KEY_GROUP_UNSUPPORTED` or `CONDITIONAL_UNSUPPORTED` for a body whose real blocker was, say, a plain call inside
   * the loop. Deepest wins and it is diagnosing-gated, like [statementsToStream]'s funnel.
   */
  private fun noteInnerBail(stmt: IrStatement, scope: BodyScope) {
    val conversion = scope.conversion
    if (!conversion.diagnosing || conversion.pending != null) return
    conversion.pending = classifyBail(stmt, scope)
  }

  private fun appendStatementUnnoted(stmt: IrStatement, scope: BodyScope): Boolean {
    // A plain (suspend-lambda) body has its own statement grammar; nothing below may emit for it.
    if (scope.plainLambda) return appendPlainStatement(stmt, scope)
    return when (stmt) {
      // `val s by <delegate>`: a value-returning registered `@Composable` delegate read through `State.getValue`
      // ([appendDelegatedLocal]).
      is IrLocalDelegatedProperty -> appendDelegatedLocal(stmt, scope)
      // `val x = <init>`: first the statement-position conversion (a `remember { mutableStateOf(..) }` or `@Composable`
      // EXIT init, where the binding itself is inert), then the stored-local form ([appendStoredLocal]). Since
      // [appendExpression] appends nothing when it returns false, the fallback starts from a clean stream.
      is IrVariable -> {
        val init = stmt.initializer
        val lambda = init?.let { composableLambdaOf(it) }
        when {
          init == null -> false
          // A `@Composable` lambda has one form, op-53; nothing below builds one.
          lambda != null -> appendComposableLambdaLocal(stmt, lambda, scope)
          else ->
            appendExpression(init, scope) || appendStoredLocal(stmt, init, scope) ||
              // `val x = remember { <op-19-able> }`, which both paths above decline ([appendRememberedStoredLocal]).
              appendRememberedStoredLocal(stmt, init, scope)
        }
      }
      // A trailing `return` in a lambda/expression tail: `return Unit` is a no-op skip; `return <call>`
      // unwraps to its value (a Unit-returning `@Composable` call reached via the lambda's implicit return).
      is IrReturn ->
        if (stmt.value.isUnitValue()) {
          true
        } else if (scope.valueReturning && appendValueReturn(stmt.value, scope)) {
          // A value subject's tail `return <expr>` becomes `[…push…, OP_RETURN_VALUE]`, tried first because such a
          // tail is never a Unit composable statement.
          true
        } else {
          appendStatementExpression(stmt.value, scope)
        }
      is IrExpression -> appendStatementExpression(stmt, scope)
      else -> false // declarations, loops as statements, anything unrecognized: bail
    }
  }

  // ───────────────────────────── the bail classifier (see [bodyToOpStreamDiagnosed]) ─────────────────────

  /**
   * Classifies the statement that just bailed into a stable [ProducerSkipReasonCode]. Reached only from
   * [statementsToStream]'s failure branch, when no deeper guard left a [ConversionState.pending] reason.
   *
   * It re-applies the conversion's own predicates in [appendExpression]'s order rather than restating them, so it
   * cannot drift into a second model of what the producer supports. Probes with side effects ([argSourceFor] stages
   * consts) are bracketed by [BodyScope.mark]/[BodyScope.restore]. The last branch is
   * [ProducerSkipReasonCode.UNCLASSIFIED]: an unmodelled bail must surface naming its IR node, never silently.
   */
  private fun classifyBail(stmt: IrStatement, scope: BodyScope): ProducerBail {
    val line = lineOf(scope, stmt)
    fun bail(code: ProducerSkipReasonCode, detail: String) = ProducerBail(code, detail, line)
    // Before any probe: probing the rest with the exit's temps unbound blames whatever trips first.
    if (stmt !is IrReturn && returnsEarlyFrom(stmt, scope)) {
      return bail(
        ProducerSkipReasonCode.EARLY_RETURN,
        "a `return` from inside the statement that is not this body's own exit: it leaves a body that returns a " +
          "value, jumps to an inline lambda's label (`return@forEach`), or leaves the enclosing function from " +
          "inline content",
      )
    }
    plainConditionalCause(stmt, scope)?.let { return bail(ProducerSkipReasonCode.CONDITIONAL_UNSUPPORTED, it) }
    return when (stmt) {
      is IrLocalDelegatedProperty -> bail(ProducerSkipReasonCode.DELEGATED_LOCAL_UNSUPPORTED, delegatedLocalRefusal(stmt, scope))
      is IrVariable ->
        if (stmt.isVar) {
          bail(ProducerSkipReasonCode.LOCAL_VAR, "`var ${stmt.name.asString()}` — a reassignable local has no single-assignment slot")
        } else {
          val init = stmt.initializer
          val lambda = init?.let { composableLambdaOf(it) }
          val lambdaRefusal = lambda?.let { composableLambdaLocalRefusal(stmt, it) }
          if (init == null) {
            bail(ProducerSkipReasonCode.LOCAL_VAL_UNSUPPORTED, "`val ${stmt.name.asString()}` has no initializer")
          } else if (lambda != null) {
            // Its body's own failure, when that is what refused, left a note the funnel reports instead of this.
            bail(
              ProducerSkipReasonCode.LOCAL_VAL_UNSUPPORTED,
              "`val ${stmt.name.asString()} = @Composable { … }`: " +
                (lambdaRefusal ?: "its body does not convert, and no deeper cause was recorded"),
            )
          } else {
            // The initializer is what failed: report it under the local's code unless it produced a specific reason.
            val inner = classifyExpression(init.unwrapImplicit(), scope, line)
            if (inner.reasonCode == ProducerSkipReasonCode.UNCLASSIFIED) {
              bail(
                ProducerSkipReasonCode.LOCAL_VAL_UNSUPPORTED,
                "`val ${stmt.name.asString()} = …` initializer is neither a statement-position conversion " +
                  "nor a stackable value (${init.unwrapImplicit()::class.simpleName})",
              )
            } else {
              // [classifyCall]'s NON_COMPOSABLE_CALL branch already descends a plain-call chain for every position, so
              // `inner.detail` needs nothing appended.
              inner
            }
          }
        }
      is IrReturn -> classifyReturn(stmt.value.unwrapImplicit(), scope, line)
      is IrExpression -> classifyExpression(stmt.unwrapImplicit(), scope, line)
      is IrClass, is IrFunction, is IrProperty -> bail(
        ProducerSkipReasonCode.LOCAL_DECLARATION,
        "a local ${stmt::class.simpleName?.removePrefix("Ir")?.removeSuffix("Impl")} declaration in the body",
      )
      else -> bail(
        ProducerSkipReasonCode.UNSUPPORTED_STATEMENT,
        "unsupported statement node ${stmt::class.simpleName}",
      )
    }
  }

  /**
   * Why a statement conditional in a data lambda did not convert ([appendPlainConditional]), found by converting its
   * parts in a throwaway frame: the subject temp, the first condition, or the first arm statement that refuses. The
   * composable classifier below would name the first branch statement that classifies, which in a data lambda is any
   * plain call, even one that converts (`LaunchedEffect { if (…) onNoticeNeeded() }` would blame the call). Null when
   * [stmt] is not such a conditional.
   */
  private fun plainConditionalCause(stmt: IrStatement, scope: BodyScope): String? {
    if (!scope.plainLambda) return null
    val expr = (stmt as? IrExpression)?.unwrapImplicit() ?: return null
    val whenExpr = plainConditionalOf(expr) ?: return null
    fun cause(sub: String) = "an `if`/`when` in a data lambda ($sub)"
    val mark = scope.mark()
    try {
      if (expr is IrBlock) {
        for (st in expr.statements.dropLast(1)) {
          if (st !is IrVariable || !appendPlainStatement(st, scope)) {
            val inner = classifyBail(st, scope)
            return cause("its subject did not bind — ${inner.reasonCode}: ${inner.detail}")
          }
        }
      }
      for (br in whenExpr.branches) {
        if (br !is IrElseBranch && conditionPushOps(br.condition.unwrapImplicit(), scope) == null) {
          val deep = runCatching { deepestUnsupportedCause(br.condition.unwrapImplicit(), scope) }.getOrNull()
          return cause("a CONDITION outside the grammar" + (deep?.let { " — deepest cause: $it" } ?: ""))
        }
        val arm = childBranchScope(scope)
        for (st in plainArmStatements(br.result)) {
          if (st is IrExpression && st.unwrapImplicit().let { it is IrConst || it.isUnitValue() }) continue
          if (!appendPlainStatement(st, arm)) {
            val inner = classifyBail(st, arm)
            return cause("a BRANCH statement did not convert — ${inner.reasonCode}: ${inner.detail}")
          }
        }
      }
    } finally {
      scope.restore(mark)
    }
    return cause("every condition and branch converts, so what refuses is around it")
  }

  /**
   * [classifyBail]'s `return` half. A value subject's tail is converted by [appendValueReturn] through the push grammar
   * ([stackablePushOps]), not the statement grammar [classifyExpression] mirrors. Where both model the shape their
   * answers agree and the statement ladder's carries sub-cause probes; where they diverge the statement ladder answers
   * `UNCLASSIFIED`, naming an IR node instead of the user's code, so the value-side describer
   * ([deepestUnsupportedCause]) is asked instead (for example for `fun rememberHandler(): Handler = <object>`).
   */
  private fun classifyReturn(expr: IrExpression, scope: BodyScope, line: Int?): ProducerBail {
    val byStatementLadder = classifyExpression(expr, scope, line)
    if (!scope.valueReturning || byStatementLadder.reasonCode != ProducerSkipReasonCode.UNCLASSIFIED) {
      return byStatementLadder
    }
    // `ARG_UNSUPPORTED` is the catch-all for the value side, and a tail that will not push is exactly that. Bracketed:
    // [deepestUnsupportedCause] stages ops, and a leaked one would corrupt a stream.
    val mark = scope.mark()
    val deep = try {
      deepestUnsupportedCause(expr, scope)
    } finally {
      scope.restore(mark)
    }
    return if (deep == null) {
      byStatementLadder
    } else {
      ProducerBail(
        ProducerSkipReasonCode.ARG_UNSUPPORTED,
        "the value subject's tail `return <${expr::class.simpleName?.removeSuffix("Impl") ?: "?"}>` does " +
          "not push — deepest cause: $deep",
        line,
      )
    }
  }

  /** [classifyBail]'s expression half, mirroring [appendExpression]'s guard ladder in the same order. */
  private fun classifyExpression(expr: IrExpression, scope: BodyScope, line: Int?): ProducerBail {
    fun bail(code: ProducerSkipReasonCode, detail: String) = ProducerBail(code, detail, line)
    when (expr) {
      is IrSetValue, is IrSetField -> return bail(
        ProducerSkipReasonCode.VAR_ASSIGNMENT,
        "a mutation (`x = …`) — the op-stream's local slots are single-assignment",
      )
      is IrLoop -> return bail(
        ProducerSkipReasonCode.IMPERATIVE_LOOP,
        "an imperative loop (`while` / `do-while`, or a `for` over what op-30 cannot iterate); the loops with " +
          "an encoding are `for`, `forEach` and `forEachIndexed` over an Iterable or an object Array " +
          "(OP_FOREACH) and `repeat(n) { … }` (OP_REPEAT)",
      )
      is IrBreakContinue -> return bail(ProducerSkipReasonCode.BREAK_CONTINUE, "a `break`/`continue`")
      is IrTry -> return bail(ProducerSkipReasonCode.TRY_CATCH, "a `try`/`catch`/`finally`")
      is IrThrow -> return bail(ProducerSkipReasonCode.THROW, "a `throw`")
      is IrWhen -> {
        // Name the sub-cause: probe each branch's condition through the real grammar (staging dropped, so diagnosis
        // does not pollute the pool), then attribute the first branch statement that classifies.
        val mark = scope.stagedMark()
        var sub: String? = null
        outer@ for (br in expr.branches) {
          if (br !is IrElseBranch && conditionPushOps(br.condition.unwrapImplicit(), scope) == null) {
            val deep = runCatching { deepestUnsupportedCause(br.condition.unwrapImplicit(), scope) }.getOrNull()
            sub = "a CONDITION outside the grammar" + (deep?.let { " — deepest cause: $it" } ?: "")
            break@outer
          }
          val stmts = (br.result.unwrapImplicit() as? IrBlock)?.statements ?: listOf(br.result)
          for (st in stmts) {
            val inner = classifyBail(st, scope)
            if (inner.reasonCode != ProducerSkipReasonCode.UNCLASSIFIED &&
              inner.reasonCode != ProducerSkipReasonCode.CONDITIONAL_UNSUPPORTED
            ) {
              sub = "a BRANCH statement did not convert — ${inner.reasonCode}: ${inner.detail}"
              break@outer
            }
          }
        }
        scope.dropStagedTo(mark)
        return bail(
          ProducerSkipReasonCode.CONDITIONAL_UNSUPPORTED,
          "an `if`/`when` outside the supported conditional grammar" + (sub?.let { " ($it)" } ?: ""),
        )
      }
      // `symbol.owner` is a deref the production path never performs on this node (it bails at `as? IrCall`), so an
      // unbound constructor symbol would throw from inside the classifier; it stays inside the guard (see
      // [parentAsClassFqNameOrNull]).
      is IrConstructorCall -> return bail(
        ProducerSkipReasonCode.CONSTRUCTOR_CALL,
        "a constructor call `${runCatching { expr.symbol.owner.parentAsClassFqNameOrNull() }.getOrNull() ?: "?"}(…)` — " +
          "deepest cause: ${ctorRefusalReason(expr, scope)}",
      )
      is IrBlock -> {
        // A named-argument reordering block binds its temps first, in evaluation order: see [classifyReorderBlock].
        if (expr.origin == IrStatementOrigin.ARGUMENTS_REORDERING_FOR_CALL) {
          return classifyReorderBlock(expr, scope, line)
        }
        // An inline-lowered block: the payload is its last statement.
        val last = expr.statements.lastOrNull()
        if (last != null) return classifyBail(last, scope)
        return bail(ProducerSkipReasonCode.UNSUPPORTED_STATEMENT, "an empty IrBlock")
      }
      is IrCall -> return classifyCall(expr, scope, line)
      else -> return bail(
        ProducerSkipReasonCode.UNCLASSIFIED,
        "unmodelled expression node ${expr::class.simpleName}",
      )
    }
  }

  /**
   * A named-argument reordering block, classified as [appendReorderedArgsCallBlock] converts it: its temps bind in
   * evaluation order, so the first that does not bind is the reason, named by the parameter it feeds. Only when every
   * temp binds is the call itself examined, with them bound. Classifying by the last statement alone would blame the
   * first unbound argument in parameter order instead. Bracketed: the probe's bindings leave no trace.
   */
  private fun classifyReorderBlock(block: IrBlock, scope: BodyScope, line: Int?): ProducerBail {
    val call = (block.statements.lastOrNull() as? IrExpression)?.unwrapImplicit() as? IrCall
    val mark = scope.mark()
    try {
      for (st in block.statements.dropLast(1)) {
        val tmp = st as? IrVariable ?: break
        val init = tmp.initializer ?: break
        if (appendStoredLocal(tmp, init, scope)) continue
        val param = call?.let { c ->
          c.symbol.owner.parameters.firstOrNull { p ->
            (c.argumentFor(p)?.unwrapImplicit() as? IrGetValue)?.symbol == tmp.symbol
          }
        }
        val deep = runCatching { deepestUnsupportedCause(init.unwrapImplicit(), scope) }.getOrNull()
        val name = param?.name?.asString() ?: tmp.name.asString()
        val type = (param?.type ?: init.type).classFqName?.asString() ?: "?"
        return ProducerBail(
          ProducerSkipReasonCode.ARG_UNSUPPORTED,
          "argument `$name: $type` (a reordered named argument) does not push" +
            (deep?.let { " — deepest cause: $it" } ?: ""),
          line,
        )
      }
      val last = block.statements.lastOrNull()
        ?: return ProducerBail(ProducerSkipReasonCode.UNSUPPORTED_STATEMENT, "an empty IrBlock", line)
      return classifyBail(last, scope)
    } finally {
      scope.restore(mark)
    }
  }

  /** [classifyBail]'s call half, walked in [appendExpression]'s guard order so the code names the guard that fired. */
  private fun classifyCall(call: IrCall, scope: BodyScope, line: Int?): ProducerBail {
    val callee = call.symbol.owner
    val name = runCatching { callee.fqNameWhenAvailable?.asString() }.getOrNull() ?: callee.name.asString()
    fun bail(code: ProducerSkipReasonCode, detail: String) = ProducerBail(code, detail, line)

    if (callee.isCall(REMEMBER)) {
      return bail(
        ProducerSkipReasonCode.REMEMBER_SHAPE,
        "`remember` outside the supported `remember { mutableStateOf(<const-foldable seed>) }` shape " +
          "(a keyed `remember(a, b) { … }`, a non-`mutableStateOf` producer, or a seed with no const encoding)",
      )
    }
    if (callee.isCollectionsCall(FOR_EACH) || callee.isCollectionsCall(FOR_EACH_INDEXED)) {
      return bail(ProducerSkipReasonCode.LOOP_UNSUPPORTED, "`$name { … }` could not convert to OP_FOREACH")
    }
    // A `repeat` the loop converter admitted but could not finish is LOOP_UNSUPPORTED, not a plain call.
    if (callee.isKotlinRootCall(REPEAT)) {
      return bail(ProducerSkipReasonCode.LOOP_UNSUPPORTED, "`$name(n) { … }` could not convert to OP_REPEAT")
    }
    if (callee.isCall(KEY_FN)) {
      return bail(ProducerSkipReasonCode.KEY_GROUP_UNSUPPORTED, "`key(…) { … }` could not convert to a movable group")
    }
    if (!callee.isComposable()) {
      // A suspend call has its own code: op-13 invokers are non-suspend bridges, so admitting it would run the
      // function wrong, and filing it under NON_COMPOSABLE_CALL would hide awaiting bodies in the largest bucket.
      if (callee.isSuspend) {
        return bail(
          ProducerSkipReasonCode.ARG_UNSUPPORTED,
          "`$name(…)` is a `suspend` call — deepest cause: suspend call with no non-suspend bridge " +
            "(op-42 converts suspension-FREE bodies; one that awaits rides op-19 as compiled code where op-19 admits it)",
        )
      }
      // A property setter (`counter = 1`, `state.value = x` lower to `<set-counter>(1)`) is a mutation, not a call.
      if (callee.correspondingPropertySymbol != null && callee.name.asString().startsWith("<set-")) {
        return bail(
          ProducerSkipReasonCode.VAR_ASSIGNMENT,
          "a mutation (`$name`) — the op-stream's local slots are single-assignment and it has no store op",
        )
      }
      // Everything else gets the deepest cause ([plainCallDeepCause]): the outermost callee of a chain is often not
      // what failed.
      return bail(
        ProducerSkipReasonCode.NON_COMPOSABLE_CALL,
        "`$name(…)` is a plain (non-`@Composable`) call — a side effect the op-stream cannot reproduce" +
          " — deepest cause: ${plainCallDeepCause(call, scope)}",
      )
    }
    if (callee.isFunctionTypeInvoke()) {
      val refusal = contentValueInvokeRefusal(call)
      val detail = if (refusal != null) {
        "invoking a `@Composable` lambda VALUE op-52 cannot carry: $refusal"
      } else {
        val parts = listOfNotNull(call.dispatchReceiverArgument()) +
          call.symbol.owner.sourceValueParams().mapNotNull { call.argumentFor(it) }
        val deep = parts.firstNotNullOfOrNull { deepestUnsupportedCause(it.unwrapImplicit(), scope) }
        "invoking a `@Composable` lambda VALUE whose receiver or scope does not push — deepest cause: ${deep.orEmpty()}"
      }
      return bail(ProducerSkipReasonCode.COMPOSABLE_LAMBDA_INVOKE, detail)
    }
    val visible = isRegistrarVisible(callee.visibility)
    // A file-private callee the converter could not inline goes on to the EXIT paths, so an inline cause is not why
    // its call refused; it is described as a visible callee's.
    val exitable = visible || (isFilePrivate(callee) && filePrivateExitAdmissible(callee))
    if (visible && callee.returnType.classFqName?.asString() != UNIT_FQN) {
      return bail(
        ProducerSkipReasonCode.NON_UNIT_COMPOSABLE,
        "`$name(…)` is a value-returning `@Composable`, which the Unit-EXIT gates refuse; " +
          valueExitRefusal(callee, call, scope),
      )
    }
    if (visible && !calleeTypeParamsErasable(callee)) {
      return bail(
        ProducerSkipReasonCode.GENERIC_CALLEE,
        "`$name(…)` is generic with a non-erasable type parameter (reified / intersection or " +
          "self-referential bound / bare-`T` value param)",
      )
    }
    if (visible && callee.parameters.any { it.kind == IrParameterKind.DispatchReceiver }) {
      return bail(
        ProducerSkipReasonCode.MEMBER_COMPOSABLE_CALLEE,
        "`$name(…)` is a MEMBER `@Composable` (declared in a class/`object`/companion); the registrar's " +
          "composable-EXIT invoker is a receiverless static call, so no EXIT is ever registered for it and " +
          "an op-stream referencing it would install-reject on device",
      )
    }
    // The converter inlines a private callee before trying any content path, so one that neither inlines nor rides an
    // EXIT is refused by the inline, whatever its content shape.
    if (!exitable) {
      val body = callee.body as? IrBlockBody
      return when {
        body == null -> bail(
          ProducerSkipReasonCode.INLINE_CALLEE_NO_BODY,
          "private callee `$name(…)` has no IrBlockBody to inline-expand (expect/external, or a cross-module private)",
        )
        scope.inlineDepth + 1 > MAX_INLINE_DEPTH -> bail(
          ProducerSkipReasonCode.INLINE_DEPTH,
          "inline-expanding private callee `$name(…)` would exceed the depth cap ($MAX_INLINE_DEPTH)",
        )
        stableKey(callee) in scope.inProgressInlineKeys -> bail(
          ProducerSkipReasonCode.INLINE_CYCLE,
          "private callee `$name(…)` is already on the in-progress inline path (a recursive private `@Composable`)",
        )
        else -> bail(
          ProducerSkipReasonCode.INLINE_CALLEE_UNSUPPORTED,
          "private callee `$name(…)` inline-expands, but its own body (or an omitted defaulted arg at this " +
            "site) is unsupported",
        )
      }
    }
    val sourceParams = callee.sourceValueParams()
    val contentParams = sourceParams.filter { it.isComposableFunctionType() }
    if (contentParams.size > 1) {
      // op-37 converts multi-content calls whose slots are arity 0/1 with supplied-literal or omitted-defaulted
      // arguments; what bails here is the rest: an arity-2+ slot, a forwarded content, an omitted non-defaulted slot,
      // or an unconvertible body or argument.
      return bail(
        ProducerSkipReasonCode.MULTIPLE_CONTENT_SLOTS,
        "`$name(…)` takes ${contentParams.size} `@Composable` lambda parameters and is outside op-37's " +
          "shape (an arity-2+ slot, a forwarded content, an omitted non-defaulted slot, or an " +
          "unconvertible body/arg)",
      )
    }
    val contentParam = contentParams.singleOrNull()
    val contentOmitted = contentParam != null &&
      call.argumentFor(contentParam) == null && contentParam.hasDefaultValueCompat()
    if (contentOmitted && contentParam!!.composableFunctionArity() !in 0..2) {
      return bail(
        ProducerSkipReasonCode.CONTENT_ARITY,
        "`$name(…)` omits a content lambda of arity ${contentParam.composableFunctionArity()}; the registrar " +
          "registers no callee with a 3+ content slot, so the omitted form would call an id nothing registers",
      )
    }
    if (contentParam != null && !contentOmitted) {
      val arity = contentParam.composableFunctionArity()
      // Must match the converter's bound: [appendContentCall] converts arity 0 (op-6), 1 (op-18) and 2 (op-40).
      if (arity !in 0..2) {
        return bail(
          ProducerSkipReasonCode.CONTENT_ARITY,
          "`$name(…)`'s content lambda has arity $arity; 0 (op-6), 1 (op-18) and 2 (op-40) convert, 3+ has no encoding",
        )
      }
      val contentLambda = call.argumentFor(contentParam)?.asContentLambda()
      if (contentLambda == null) {
        return bail(
          ProducerSkipReasonCode.CONTENT_NOT_LITERAL,
          "`$name(…)`'s content argument is FORWARDED, not a lambda literal — no body at this call site",
        )
      }
      // The binder gate, mirrored by calling it rather than describing it: [appendContentCall] resolves the nested
      // `params'` prefix through [contentLambdaBinders] and refuses there before walking the body, so no
      // `conversion.pending` is set and the container label alone would be reported.
      if (contentLambdaBinders(contentLambda, arity) == null) {
        val declared = contentLambda.function.parameters
          .joinToString(", ") { "${it.kind}:${it.type.classFqName?.asString() ?: "?"}" }
          .ifEmpty { "nothing" }
        return bail(
          ProducerSkipReasonCode.CONTENT_BINDER_SHAPE,
          "`$name { … }`'s content lambda binds $declared, which the nested `params'` layout cannot " +
            "place: an arity-$arity slot needs ${if (arity == 2) {
              "exactly TWO binders (op-40's `[scope, item]`)"
            } else {
              "ONE binder at `params'[0]` (op-18)"
            }}, taken as the lambda's FIRST extension-receiver-or-CONTEXT parameter followed by its " +
            "regular value params, so a lambda that binds neither, or one whose SECOND CONTEXT " +
            "parameter has nowhere to land, refuses here. The body was never walked, so the refusal is " +
            "the slot's SHAPE, not anything the lambda contains",
        )
      }
      val argCode = firstUnsupportedArg(call, sourceParams, contentParam, scope, line)
      return argCode ?: bail(
        ProducerSkipReasonCode.CONTENT_BODY_UNSUPPORTED,
        "`$name { … }`'s content lambda body did not convert",
      )
    }
    return firstUnsupportedArg(call, sourceParams, null, scope, line)
      ?: bail(ProducerSkipReasonCode.UNCLASSIFIED, "`$name(…)` bailed with no guard matched by the classifier")
  }

  /**
   * Re-runs [argSourceFor] over [call]'s parameters to find the first one no `ArgSource` classifier accepts.
   * Bracketed by [BodyScope.mark]/[BodyScope.restore] so the probe's const staging leaves no trace.
   */
  private fun firstUnsupportedArg(
    call: IrCall,
    sourceParams: List<IrValueParameter>,
    skip: IrValueParameter?,
    scope: BodyScope,
    line: Int?,
  ): ProducerBail? {
    val mark = scope.mark()
    try {
      for (p in sourceParams) {
        if (p === skip) continue
        if (argSourceFor(call, p, scope) != null) continue
        val arg = call.argumentFor(p)?.unwrapImplicit()
        val shape = when {
          arg == null -> "omitted with no default"
          else -> arg::class.simpleName?.removeSuffix("Impl") ?: "?"
        }
        return ProducerBail(
          ProducerSkipReasonCode.ARG_UNSUPPORTED,
          "argument `${p.name.asString()}: ${p.type.classFqName?.asString() ?: "?"}` " +
            "($shape) matches no ArgSource classifier" +
            // Name the deepest failing sub-expression ([deepestUnsupportedCause]), not just the parameter.
            (arg?.let { a -> deepestUnsupportedCause(a, scope)?.let { " — deepest cause: $it" } } ?: ""),
          line,
        )
      }
      return null
    } finally {
      scope.restore(mark)
    }
  }

  /**
   * The `deepest cause` half of `NON_COMPOSABLE_CALL`. The flat message names the outermost callee of a chain, which is
   * often not what failed (`rememberUpdatedState(x).value` would blame `State.<get-value>`, although the refusal was
   * the hop's receiver). So this walks the call's parts in [deepestUnsupportedCauseOrThrow]'s order (receivers, then
   * supplied arguments) and hands the first that cannot push to [deepestUnsupportedCause]; only when every part pushes
   * is the call frame itself named, by [plainCallAdmissionRefusal]. Each part is labelled: a receiver and an argument
   * need different fixes.
   *
   * The frame is asked first for a plain function, because the auto-factory route consults [isAutoRegisterableFactory]
   * before [registeredCallOps] looks at any part (`repeat(2) { … }` would otherwise blame its lambda), and last for an
   * accessor, whose read hops push the receiver first. Diagnostics only: also reached from [noteInnerBail] on nested
   * conversions that can still ship, so the probe is bracketed by [BodyScope.mark]/[BodyScope.restore].
   */
  private fun plainCallDeepCause(call: IrCall, scope: BodyScope): String = runCatching {
    val callee = call.symbol.owner
    if (callee.isFunctionTypeInvoke()) return@runCatching functionValueInvokeCause(call, scope)
    // The frame is asked first (see the KDoc): a plain function its admission guard refuses is refused before any
    // argument is encoded.
    val accessor = callee.correspondingPropertySymbol != null
    if (!accessor && !isAutoRegisterableFactory(callee, allowUnitReturn = true)) {
      return@runCatching "the callee is refused BEFORE its arguments are ever encoded — " +
        plainCallAdmissionRefusal(callee)
    }
    val parts = buildList<Pair<String, IrExpression>> {
      call.dispatchReceiver?.let { add("its receiver" to it) }
      call.extensionReceiverArgument()?.let { add("its extension receiver" to it) }
      for (p in callee.sourceValueParams()) {
        call.argumentFor(p)?.let { add("argument `${p.name.asString()}`" to it) }
      }
    }
    val mark = scope.mark()
    val nested = try {
      parts.firstNotNullOfOrNull { (label, part) ->
        val inner = part.unwrapImplicit()
        if (canPush(inner, scope)) {
          null
        } else {
          val cause = deepestUnsupportedCause(inner, scope)
          if (cause == null) {
            "$label did not push, and its own cause could not be determined"
          } else {
            "$label did not push — $cause"
          }
        }
      }
    } finally {
      scope.restore(mark)
    }
    nested ?: (
      "every receiver/argument pushes, so the call FRAME is the blocker — " +
        plainCallAdmissionRefusal(callee)
      )
  }.getOrDefault("the deepest cause could not be determined")

  /**
   * Which gate of the plain-call admission guard refuses [callee]: the frame half of [plainCallDeepCause].
   *
   * It does not reuse [calleeEncodingRefusal], which mirrors the op-14 and value-push gates. A plain call goes through
   * [isAutoRegisterableFactory] instead (from [appendStatementExpression] and [pureFactoryCallOps]), which waives the
   * Unit refusal and the stable-return gate for a statement-position call (`allowUnitReturn`); blaming "it returns
   * Unit" on `focusRequester.requestFocus()` would name a gate this route does not have.
   *
   * The verdict comes from the production guard itself, never from the enumeration below, so this cannot claim an
   * admission the producer does not grant, and when the two disagree it says so instead of inventing a cause. Every
   * failing gate is listed (`ALSO blocked by`, like [accessorEncodingRefusal]), because a first-match report makes N
   * callees behind N different second gates look like one fix.
   */
  private fun plainCallAdmissionRefusal(callee: IrSimpleFunction): String = runCatching {
    if (isAutoRegisterableFactory(callee, allowUnitReturn = true)) {
      return@runCatching "the auto-factory guard ADMITS the callee, so what refused is the arg/receiver " +
        "ENCODING inside `registeredCallOps` (or, in a value position, the stricter non-Unit guard) — " +
        "not admission"
    }
    val retFq = callee.returnType.classFqName?.asString()
    val gates = buildList {
      // In [isAutoRegisterableFactory]'s own order, so a reader can follow one against the other.
      if (callee.correspondingPropertySymbol != null) {
        add(
          "it is a property ACCESSOR, which the auto-factory guard refuses outright — the READ paths own " +
            "this shape, and ${accessorEncodingRefusal(callee)}",
        )
      }
      if (callee.isSuspend) add("it is a suspend function")
      if (callee.isInline && callee.typeParameters.any { it.isReified }) {
        add("it is inline with a reified type parameter")
      }
      if (callee.parameters.any { it.kind == IrParameterKind.Context }) add("it has a context parameter")
      var receivers = 0
      for (p in callee.parameters) {
        when (p.kind) {
          IrParameterKind.DispatchReceiver, IrParameterKind.ExtensionReceiver -> {
            receivers++
            if (p.type.classFqName == null) {
              add("its ${p.kind} type is a bare type parameter, so the invoker's cast is underivable")
            }
          }
          else -> {
            if (p.varargElementType != null) {
              add("`${p.name.asString()}` is a VARARG parameter, which no opcode carries")
            } else if (p.type.classFqName == null && !isErasableBareTypeParam(p.type, callee)) {
              add("`${p.name.asString()}`'s type is a non-erasable bare type parameter")
            } else if (p.isComposableFunctionType()) {
              add(
                "`${p.name.asString()}` is a `@Composable` function type, whose pre/post-lowering " +
                  "renderings diverge across the two halves",
              )
            }
          }
        }
      }
      if (receivers > 1) add("it has two receivers")
      when {
        retFq == null ->
          if (!isErasableBareTypeParam(callee.returnType, callee)) {
            add(NON_ERASABLE_RETURN)
          } else if (!isRegistrable(callee)) {
            add("it is ${callee.visibility.name}, not registrar-visible")
          }
        retFq == NOTHING_FQN -> add("it returns Nothing")
        // Unit is admissible on the statement route, so the only gate left for it is visibility; the stability gate is
        // waived with it and must not be reported.
        retFq == UNIT_FQN ->
          if (!isRegistrable(callee)) {
            add("it is ${callee.visibility.name}, not registrar-visible")
          }
        else -> {
          if (!isRegistrable(callee)) {
            add("it is ${callee.visibility.name}, not registrar-visible")
          }
          if (!(
              callee.hasStabilityAnnotation() || isStableAutoReturnType(callee.returnType) ||
                retFq in REACTIVE_SOURCE_RETURN_FQNS
              )
          ) {
            add("its return type `$retFq` carries no @Stable/@Immutable contract")
          }
        }
      }
    }
    when {
      // The guard refused and nothing below matched it: say so. A fabricated cause is the defect.
      gates.isEmpty() ->
        "the auto-factory guard refuses it, but no enumerated gate matched — this describer and " +
          "`isAutoRegisterableFactory` have drifted, so the real gate is UNKNOWN"
      gates.size == 1 -> gates[0]
      else -> "${gates[0]} — ALSO blocked by: ${gates.drop(1).joinToString("; ")}"
    }
  }.getOrDefault("the refusing plain-call admission gate could not be determined")

  /**
   * The deepest sub-expression of a failing argument that this producer cannot push, phrased so a reader can act on
   * it, or null when nothing more specific than the argument itself can be said.
   *
   * Stopping at the argument (``argument `modifier: Modifier` (IrCall) matches no ArgSource classifier``) collapses
   * many unrelated causes into one bucket: a `null` literal, a deep Modifier chain, an `IrVararg`, a suspend lambda,
   * `remember` in value position. So this descends into the argument, asking [stackablePushOps] at each level which
   * part fails, and reports the innermost one: in `Modifier.a().b(x)` it reports `x`. When every part pushes but the
   * whole does not, the callee is named instead (it is not registered), which calls for a different fix. K2 reorder
   * temporaries are resolved to their initializers ([resolveTemporaryInitializer]) so the user's code is named, not a
   * `GetValue`.
   *
   * Diagnostics only: it runs on a body that already bails, and each probe is wrapped in
   * [BodyScope.mark]/[BodyScope.restore] because `stackablePushOps` stages ops. It never throws and never loops:
   * depth-bounded, and any failure degrades to null, since a diagnostic that can break a build is worse than a vague
   * one.
   */
  private fun deepestUnsupportedCause(arg: IrExpression, scope: BodyScope, depth: Int = 0): String? =
    runCatching { deepestUnsupportedCauseOrThrow(arg, scope, depth) }.getOrNull()

  private fun deepestUnsupportedCauseOrThrow(arg: IrExpression, scope: BodyScope, depth: Int): String? {
    if (depth > MAX_ARG_DIAGNOSIS_DEPTH) return "nested deeper than the diagnosis cap"
    val expr = resolveTemporaryInitializer(arg)?.unwrapImplicit() ?: arg
    // A block's value is its last statement; K2 wraps chains with named or reordered arguments in one.
    if (expr is IrContainerExpression) {
      val value = expr.statements.lastOrNull() as? IrExpression
        ?: return "block with no value expression"
      return deepestUnsupportedCauseOrThrow(value.unwrapImplicit(), scope, depth + 1)
    }
    // A `when`/`if` in value position (how real code often selects a theme). The value-if path exists, so what matters
    // is which branch it could not encode.
    if (expr is IrWhen) {
      for (branch in expr.branches) {
        val result = branch.result.unwrapImplicit().unwrapBracedArm()
        if (!canPush(result, scope)) {
          return "in a `when`/`if` branch: " + deepestUnsupportedCauseOrThrow(result, scope, depth + 1)
        }
        // A condition can be the blocker as well as a result.
        val condition = branch.condition.unwrapImplicit()
        if (!canPush(condition, scope)) {
          return "in a `when`/`if` CONDITION: " + deepestUnsupportedCauseOrThrow(condition, scope, depth + 1)
        }
      }
      // Every branch and condition pushes on its own, so the `when` itself has no encoding here, for example a subject
      // `when` or a branch type the value-if opcodes do not cover.
      return "`when`/`if` in value position whose branches all push individually — the CONDITIONAL " +
        "encoding itself does not cover this shape (subject-ful `when`, or a non-Unit branch type)"
    }
    if (expr is IrCall) {
      // A call's parts are its receivers and its supplied value arguments. If one of them cannot be pushed,
      // that part is the real cause and this call is just the frame around it.
      val callee = expr.symbol.owner
      val parts = buildList {
        expr.dispatchReceiver?.let { add(it) }
        expr.extensionReceiverArgument()?.let { add(it) }
        for (p in callee.sourceValueParams()) {
          val a = expr.argumentFor(p) ?: continue
          // The arg-carrying path pushes the promoter's enum saver as its bundle ([promoterEnumSaverBundle]).
          if (promoterEnumSaverBundle(callee, p, a) != null) continue
          // A vararg's parts are its elements: the callee's path builds or refuses the list (a spread, a primitive
          // element type), and naming the vararg itself would hide which.
          if (a is IrVararg) a.elements.forEach { (it as? IrExpression)?.let(::add) } else add(a)
        }
      }
      for (part in parts) {
        val inner = part.unwrapImplicit()
        if (!canPush(inner, scope)) return deepestUnsupportedCauseOrThrow(inner, scope, depth + 1)
      }
      // A property read is a frame too: when the property is a singleton-container `val` with an initializer visible
      // in this IR, the actionable cause is inside that initializer (`private val Palette = Colors(…)` should blame
      // the `Colors(…)` constructor, not the getter). Only top-level and `object`-member `val`s qualify, as in
      // [stableValInitializer]: a class member's initializer is evaluated in the constructor's scope and would read a
      // constructor parameter, reported as a cause the reader cannot act on.
      val initializer = runCatching {
        callee.correspondingPropertySymbol?.owner
          ?.takeIf { it.isInStableSingletonContainer() }
          ?.backingField?.initializer?.expression
      }.getOrNull()
      if (initializer != null && !canPush(initializer.unwrapImplicit(), scope)) {
        val propertyName = callee.correspondingPropertySymbol?.owner?.name?.asString() ?: callee.name.asString()
        return "in the initializer of `$propertyName`: " +
          deepestUnsupportedCauseOrThrow(initializer.unwrapImplicit(), scope, depth + 1)
      }
      // Every part pushes, so the callee itself is what this producer has no encoding for.
      val name = callee.packageFqName()?.let { pkg ->
        if (pkg.isEmpty()) callee.name.asString() else "$pkg.${callee.name.asString()}"
      } ?: callee.name.asString()
      return "callee `$name` has no op encoding (its arguments are all pushable; " +
        "${calleeEncodingRefusal(callee, expr)})"
    }
    // A constructor is a frame too. [ctorRefusalReason] walks [ctorCallOps]' gates in order, so the class-level gate
    // that really fired is named before any argument, and an argument that did not push is named by its own cause.
    if (expr is IrConstructorCall) {
      return "constructor `${expr.symbol.owner.parentAsClassFqNameOrNull() ?: "?"}(…)`: " +
        ctorRefusalReason(expr, scope, depth + 1)
    }
    return describeUnsupportedLeaf(expr)
  }

  /**
   * Which admission gate refuses [callee], for the "callee has no op encoding" bucket. A `@Composable` value call, a
   * property accessor, an inline builder taking a lambda and a plain factory without a stability contract need
   * different fixes in different halves: the `@Composable` families need a registrar invoker that can carry user
   * arguments (emitting the op without it produces an id nothing registers), while a stability or visibility refusal
   * is a producer-side widening. The first actionable refusal is reported, phrased as a fact about the declaration;
   * an `admissible …` result means the auto-factory guard accepted the callee and the argument or receiver encoding in
   * [registeredCallOps] refused instead. Diagnostics only, and wrapped so a lazy-IR failure degrades to a neutral
   * phrase.
   */
  private fun calleeEncodingRefusal(callee: IrSimpleFunction, call: IrCall): String = runCatching {
    val primary = primaryCalleeRefusal(callee, call)
    val also = otherCalleeRefusals(callee, primary)
    if (also.isEmpty()) primary else "$primary; ALSO blocked by: ${also.joinToString("; ")}"
  }.getOrDefault("the refusing gate could not be determined")

  /**
   * Every other gate that also refuses [callee]. [primaryCalleeRefusal] reports only the first gate that fires, which
   * suits a message but misprices a fix: N callees reporting one cause may each sit behind a different second gate.
   * Only independent gates are listed; the `@Composable` and accessor branches of [primaryCalleeRefusal] are
   * alternatives, not co-blockers. The primary itself is filtered out. An estimate, not a measurement; diagnostics
   * only, wrapped by the caller.
   */
  private fun otherCalleeRefusals(callee: IrSimpleFunction, primary: String): List<String> {
    val out = ArrayList<String>(2)
    val retFq = callee.returnType.classFqName?.asString()
    // `@Composable` value callees take the arg-carrying path ([composableArgValueCallOps]), which accepts a receiver,
    // no receiver and any registrar-visible callee; its own refusal is the primary ([argValueCallRefusal]), so the
    // receiver-only and shortlist gates are not listed here.
    if (callee.parameters.any { it.kind == IrParameterKind.Context }) out += "it has a context parameter"
    // A file-private plain callee (a function, or a val's getter) is registered from its own file; a `@Composable`
    // value callee still needs the registrar's own reach.
    if (!(if (callee.isComposable()) isRegistrarVisible(callee.visibility) else isRegistrable(callee))) {
      out += "it is ${callee.visibility.name}, not registrar-visible"
    }
    if (callee.parameters.any { it.varargElementType != null }) out += "it has a vararg parameter"
    if (callee.isSuspend) out += "it is a suspend function"
    if (callee.isInline && callee.typeParameters.any { it.isReified }) {
      out += "it is inline with a reified type parameter"
    }
    if (retFq == null && !isErasableBareTypeParam(callee.returnType, callee)) out += NON_ERASABLE_RETURN
    return out.filter { !primary.contains(it) }
  }

  /**
   * Why no value-EXIT (op-14) path covers [callee]: the op-14 half of [primaryCalleeRefusal]. Only the two Unit-EXIT
   * gates refuse value-returning `@Composable`s outright; the registrar does register value EXITs, so this names the
   * gate that fired, in [composableZeroArgFnCallOps]'s order, in the primary-plus-ALSO shape of [otherCalleeRefusals].
   * A callee that passes every gate here had its argument fail a level up (the resource, `animate*AsState` and Flow
   * families carry arguments), which is said plainly: "admission refused it" and "its argument would not push" point
   * at opposite ends of the code.
   */
  private fun valueExitRefusal(callee: IrSimpleFunction, call: IrCall, scope: BodyScope): String = runCatching {
    // A callee on a curated list is admitted, so every gate below would be a red herring: the blocker is the receiver
    // expression it hangs on.
    val extRecvFq = callee.parameters.firstOrNull { it.kind == IrParameterKind.ExtensionReceiver }
      ?.type?.classFqName?.asString()
    val shortlisted = extRecvFq != null && CURATED_RECEIVER_VALUE_EXITS.any { (pkg, name, recv) ->
      callee.packageFqName() == pkg && callee.name.asString() == name && extRecvFq == recv
    }
    // The receiver is an independent gate: even a shortlisted callee bails when its receiver will not push. Probed in
    // both branches so that removing a curated entry never hides this finding.
    val receiverCause = call.extensionReceiverArgument()?.unwrapImplicit()?.let { receiver ->
      val mark = scope.mark()
      try {
        deepestUnsupportedCause(receiver, scope)
      } finally {
        scope.restore(mark)
      }
    }
    if (shortlisted) {
      return@runCatching "it IS on the curated receiver value-EXIT shortlist, so admission is not the " +
        "blocker — its RECEIVER expression did not push" + (receiverCause?.let { ": $it" } ?: "")
    }
    // A call with a receiver or a supplied argument belongs to the arg-carrying path, so its verdict is that path's own
    // ([argValueCallRefusal]); the `(#fn)` gates below describe the all-omitted call only.
    val argCarrying = extRecvFq != null || callee.sourceValueParams().any { call.argumentFor(it) != null }
    val gates = buildList {
      if (callee.correspondingPropertySymbol != null) {
        add("it is a property accessor — the op-14 READ gates ([composableSingletonGetterOps]) decline it")
      }
      if (argCarrying) {
        argValueCallRefusal(callee, call)?.let { add("the arg-carrying op-14 path declines it: $it") }
        receiverCause?.let { add("its receiver would not push: $it") }
      } else {
        if (callee.parameters.any { it.kind == IrParameterKind.Context }) add("it has a context parameter")
        for (p in callee.sourceValueParams()) {
          if (p.varargElementType != null) {
            add("`${p.name.asString()}` is a vararg, which is materialized at call sites, not masked")
          } else if (!p.hasDefaultValueCompat()) {
            add("`${p.name.asString()}` is omitted but has no default, so the invoker cannot mask it")
          }
        }
        if (callee.isInline && callee.fileOrNull != null) {
          add("it is a MODULE-SOURCE inline `@Composable` (admitting one ICEs the registrar)")
        }
        if (callee.isInline && callee.typeParameters.any { it.isReified }) {
          add("it is inline with a reified type parameter")
        }
        val dispatch = callee.parameters.indexOfFirst { it.kind == IrParameterKind.DispatchReceiver }
        if (dispatch >= 0 && call.arguments.getOrNull(dispatch)?.unwrapImplicit() !is IrGetObjectValue) {
          add("its dispatch receiver is not an `object` singleton the invoker could reconstruct")
        }
      }
    }
    when {
      gates.isEmpty() ->
        "no value-EXIT gate refuses it, so the blocker is one level up — its ARGUMENT did not push"
      gates.size == 1 -> "no value-EXIT path covers it: ${gates[0]}"
      else -> "no value-EXIT path covers it: ${gates[0]} — ALSO blocked by: ${gates.drop(1).joinToString("; ")}"
    }
  }.getOrElse { "no value-EXIT path covers it" }

  /**
   * True when [callee] is in the view-model acquisition family, which has its own op-14 path ([vmAcquisitionCallOps])
   * that forwards supplied arguments through per-call-site specialization. Diagnostics only: keeps
   * [otherCalleeRefusals] from listing gates that do not govern that path.
   */
  private fun isVmAcquisitionCallee(callee: IrSimpleFunction): Boolean =
    (callee.packageFqName() to callee.name.asString()) in VM_ACQUISITION_CALLEES

  /**
   * True when [callee] is served by an op-14 path that forwards a supplied argument: the resource reads
   * ([resourceValueCallOps]) and the `animate*AsState` families ([animateAsStateValueCallOps]). Diagnostics only, so a
   * decline from those paths is not blamed on the all-masked invoker. Name and package based: it answers who owns the
   * callee, not whether it would have converted.
   */
  private fun hasDedicatedValueExitPath(callee: IrSimpleFunction): Boolean {
    val pkg = callee.packageFqName() ?: return false
    val name = callee.name.asString()
    if (pkg == COMPOSE_RESOURCES_PKG &&
      (name == STRING_RESOURCE_FN || name == PAINTER_RESOURCE_FN || name == VECTOR_RESOURCE_FN)
    ) {
      return true
    }
    return ANIMATE_AS_STATE_FAMILIES.any { (famPkg, famName, _) -> pkg == famPkg && name == famName }
  }

  private fun primaryCalleeRefusal(callee: IrSimpleFunction, call: IrCall): String {
    val retFq = callee.returnType.classFqName?.asString()
    val receivers = callee.parameters.count {
      it.kind == IrParameterKind.DispatchReceiver || it.kind == IrParameterKind.ExtensionReceiver
    }
    return when {
      callee.isComposable() && callee.correspondingPropertySymbol != null ->
        "it is a @Composable property getter the op-14 read gates decline"
      // Order matters: a callee with a dedicated arg-carrying op-14 path (the resource pair, `animate*AsState`) also
      // matches the supplied-arguments shape below, so name the path that owns it first.
      callee.isComposable() && hasDedicatedValueExitPath(callee) ->
        "it has a dedicated op-14 value path (${callee.name.asString()}), so the decline came from that " +
          "path's own gates — its argument push, its required-param shape, or its curated admission — " +
          "and NOT from op-14's all-masked invoker contract"
      // A call that supplies arguments or has a receiver belongs to the arg-carrying path; name the gate it declined
      // on.
      callee.isComposable() &&
        (callee.parameters.any { it.kind == IrParameterKind.ExtensionReceiver } || callee.sourceValueParams().any { call.argumentFor(it) != null }) ->
        argValueCallRefusal(callee, call)?.let { "the arg-carrying op-14 path declines it: $it" }
          ?: "it is a @Composable value call every arg-carrying gate admits, so an ARGUMENT did not push"
      callee.isComposable() -> "it is a @Composable value call the op-14 gates decline"
      callee.correspondingPropertySymbol != null -> accessorEncodingRefusal(callee)
      callee.isSuspend -> "it is a suspend function"
      callee.isInline && callee.typeParameters.any { it.isReified } ->
        "it is inline with a reified type parameter"
      callee.isInline && callee.parameters.any {
        it.type.classFqName?.asString()?.startsWith("kotlin.Function") == true
      } -> "it is inline with a function-typed parameter"
      callee.parameters.any { it.varargElementType != null } -> "it has a vararg parameter"
      callee.parameters.any { it.kind == IrParameterKind.Context } -> "it has a context parameter"
      receivers > 1 -> "it has two receivers"
      retFq == null && !isErasableBareTypeParam(callee.returnType, callee) -> NON_ERASABLE_RETURN
      retFq == NOTHING_FQN -> "it returns Nothing"
      retFq == UNIT_FQN -> "it returns Unit — no value to push"
      !isRegistrable(callee) -> "it is ${callee.visibility.name}, not registrar-visible"
      // An erased type-parameter return has no stability contract to hold, and needs none.
      retFq != null && !(
        callee.hasStabilityAnnotation() || isStableAutoReturnType(callee.returnType) ||
          retFq in REACTIVE_SOURCE_RETURN_FQNS
        ) -> "its return type `$retFq` carries no @Stable/@Immutable contract"
      else -> "admissible as an auto-factory — the arg/receiver encoding refused, not the admission"
    }
  }

  /**
   * The accessor half of [calleeEncodingRefusal]: which of the read paths' gates ([memberGetterHopOps]' op-11 hop,
   * [singletonReadOps]' op-13 token read, [privateValReadOps]' file-private read) refuses this property. A `var`, a
   * private declaring class and an extension property are unrelated fixes, so every failing gate is listed in the
   * `ALSO blocked by` shape of [otherCalleeRefusals] (a top-level extension `val` such as `Icons.Filled.Event` fails
   * several at once).
   */
  private fun accessorEncodingRefusal(getter: IrSimpleFunction): String = runCatching {
    val property = getter.correspondingPropertySymbol?.owner
      ?: return@runCatching "it is an accessor with no property symbol"
    val gates = buildList {
      if (property.isVar) add("the property is a `var` — the registrar's auto-getter guard is `val`-only")
      if (!isRegistrarVisible(property.visibility) && !isFilePrivate(property)) {
        add("the property is ${property.visibility.name}, not registrar-visible")
      }
      if (getter.typeParameters.isNotEmpty()) {
        add("its getter declares type parameters — the stored invoker supplies no type arguments")
      }
      val receiverParam = getter.parameters.singleOrNull()
      val receiverClass = (receiverParam?.type as? IrSimpleType)?.classOrNull?.owner
      val receiverFq = receiverClass?.fqNameWhenAvailable?.asString()
      when {
        receiverParam == null -> add(
          "its getter takes ${getter.parameters.size} parameters, not the ONE receiver a `(Any?) -> Any?` " +
            "invoker can pass (a value param, a context param, or a lowered `@Composable`'s composer)",
        )
        receiverParam.kind == IrParameterKind.DispatchReceiver -> {
          val declaringClass = property.parent as? IrClass
          when {
            declaringClass == null -> add(
              "it is a top-level property whose container is not a stable singleton (and whose " +
                "initializer, if any, is not inlinable here)",
            )
            !isRegistrarVisibleChain(declaringClass) -> add(
              "its declaring class `${declaringClass.fqNameWhenAvailable?.asString()}` is not " +
                "registrar-visible",
            )
          }
        }
        receiverParam.kind == IrParameterKind.ExtensionReceiver -> {
          val type = receiverParam.type as? IrSimpleType
          if (type == null || receiverClass == null) {
            add("its extension receiver is not a resolvable class — nothing to anchor the getter id on")
          } else {
            // Sequential, not a `when`: these gates are independent (a nullable receiver on a non-`object` class fails
            // both).
            if (type.isMarkedNullable()) {
              add(
                "its extension receiver type `$receiverFq?` is NULLABLE — the stored invoker's cast is " +
                  "unconditional, so a null receiver would throw inside it",
              )
            }
            if (receiverClass.kind != ClassKind.OBJECT) {
              add(
                "its extension receiver type `$receiverFq` is a ${receiverClass.kind}, not an `object` — " +
                  "the op-11 hop admits the extension form only where the anchor pins the receiver totally",
              )
            }
            if (!isRegistrarVisibleChain(receiverClass)) {
              add("its extension receiver class `$receiverFq` is not registrar-visible")
            }
          }
        }
        else -> add(
          "its single parameter is a ${receiverParam.kind} receiver, which anchors no getter id",
        )
      }
    }
    when {
      gates.isEmpty() ->
        "the op-11 getter hop's own gates all ADMIT it, so the refusal is the hop DEPTH bound " +
          "(MAX_GETTER_CHAIN_HOPS) or its receiver failing to push inside the hop — not this accessor"
      gates.size == 1 -> gates[0]
      else -> "${gates[0]} — ALSO blocked by: ${gates.drop(1).joinToString("; ")}"
    }
  }.getOrDefault("the refusing accessor gate could not be determined")

  /** True when [expr] can be pushed on its own. Probe only: every staged op is rolled back. */
  private fun canPush(expr: IrExpression, scope: BodyScope): Boolean {
    val mark = scope.mark()
    return try {
      stackablePushOps(expr, scope) != null
    } catch (@Suppress("SwallowedException", "TooGenericExceptionCaught") e: Exception) {
      false // an exception while probing is a "cannot push" for diagnosis purposes, never a build failure
    } finally {
      scope.restore(mark)
    }
  }

  /** Why [typeOperatorOps] refuses [expr]: the operator, or the tested type. */
  private fun typeOperatorRefusal(expr: IrTypeOperatorCall): String {
    val type = expr.typeOperand.classFqName?.asString() ?: "a type parameter"
    return when (expr.operator) {
      IrTypeOperator.INSTANCEOF, IrTypeOperator.NOT_INSTANCEOF, IrTypeOperator.SAFE_CAST ->
        if (typeTestId(expr.typeOperand) == null) {
          "type test against `$type`, which the registrar cannot name (a type parameter or a file-local class)"
        } else {
          "type test against `$type` — its operand did not push"
        }
      else -> "type operator `${expr.operator.name}` — only `is`, `!is` and `as?` have an encoding"
    }
  }

  /** A leaf's cause in the user's terms (the construct that was written), not the IR class name. */
  private fun describeUnsupportedLeaf(expr: IrExpression): String = when {
    expr is IrVararg -> "a vararg outside the argument list of a call this producer encodes"
    expr is IrFunctionExpression && expr.function.isSuspend ->
      "suspend lambda (e.g. a `LaunchedEffect` body) — suspension cannot be interpreted"
    expr is IrFunctionExpression -> "lambda literal that is neither a baseline nor a content lambda"
    expr is IrGetValue -> "read of `${expr.symbol.owner.name.asString()}` — not a param, local slot or const"
    expr is IrConst -> "constant of an unsupported type `${expr.type.classFqName?.asString() ?: "?"}`"
    expr is IrGetObjectValue -> objectReadRefusal(expr)
    expr is IrStringConcatenation ->
      "string template with a live (non-constant) part — no opcode joins values at runtime"
    expr is IrTypeOperatorCall -> typeOperatorRefusal(expr)
    expr is IrGetField -> "direct field read — only property GETTERS have an opcode (op-11)"
    else -> "${expr::class.simpleName?.removeSuffix("Impl") ?: "?"} of type " +
      "`${expr.type.classFqName?.asString() ?: "?"}`"
  }

  /**
   * Which gate of the op-13 singleton read ([objectInstanceOps]) refuses this `object` read: a non-`object` classifier,
   * a container the registrar cannot see, or a bare `Unit` in value position. The last branch means
   * [objectInstanceOps] would accept the read and the refusal came from elsewhere on the ladder.
   */
  private fun objectReadRefusal(expr: IrGetObjectValue): String = runCatching {
    val cls = expr.symbol.owner
    val fq = cls.fqNameWhenAvailable?.asString()
    val shown = fq ?: expr.type.classFqName?.asString() ?: "?"
    when {
      cls.kind != ClassKind.OBJECT -> "object read `$shown` — its classifier is ${cls.kind}, not an `object`"
      fq == null -> "object read of a classifier with no fq name"
      !isRegistrarVisibleChain(cls) -> "object read `$shown` — not registrar-visible through its chain"
      fq == UNIT_FQN -> "a bare `Unit` object read in a position that refuses it"
      else -> "object read `$shown` — the op-13 singleton read accepts it, so the refusal is further up"
    }
  }.getOrDefault("object read `${expr.type.classFqName?.asString() ?: "?"}` (gate undetermined)")

  /**
   * The initializer behind a read of a compiler-introduced temporary, or null when [expr] is not one. K2 lowers a named
   * or reordered argument into `val tmp = <expression>` plus a read of `tmp`; naming the read would name the compiler's
   * plumbing. Only immutable temporaries are followed: a `var` may have been reassigned.
   */
  private fun resolveTemporaryInitializer(expr: IrExpression): IrExpression? {
    val getValue = expr as? IrGetValue ?: return null
    val variable = getValue.symbol.owner as? IrVariable ?: return null
    if (variable.isVar) return null
    return variable.initializer
  }

  /** Depth bound for [deepestUnsupportedCause]. Real argument trees are shallow; this only stops a runaway. */
  private val MAX_ARG_DIAGNOSIS_DEPTH: Int = 8

  /** The 1-based source line of [element], or null when the file/offset is unavailable. Never throws. */
  private fun lineOf(scope: BodyScope, element: IrElement): Int? = runCatching {
    val entry = scope.conversion.file?.fileEntry ?: return null
    if (element.startOffset < 0) return null
    entry.getLineNumber(element.startOffset) + 1
  }.getOrNull()

  /** The 1-based source line of [offset] within [fn]'s file, or null. Never throws. */
  private fun sourceLineOf(fn: IrSimpleFunction, offset: Int): Int? = runCatching {
    if (offset < 0) return null
    fn.fileOrNull?.fileEntry?.getLineNumber(offset)?.plus(1)
  }.getOrNull()

  /** The FQN of the class this constructor builds, best-effort. */
  private fun IrFunction.parentAsClassFqNameOrNull(): String? =
    runCatching { (parent as? IrClass)?.fqNameWhenAvailable?.asString() }.getOrNull()

  /**
   * A statement-position expression: first the K2 named-argument reordering block ([appendReorderedArgsCallBlock]; an
   * [IrBlock] is not an [IrCall]), then the plain conversion ([appendExpression]).
   */
  private fun appendStatementExpression(expr: IrExpression, scope: BodyScope): Boolean {
    val e = expr.unwrapImplicit()
    if (e is IrBlock && e.origin == IrStatementOrigin.ARGUMENTS_REORDERING_FOR_CALL) {
      return appendReorderedArgsCallBlock(e, scope)
    }
    // A statement `if`/`when` conditionally emits composables (it is not a value), so it converts to the slot-faithful
    // op-29, never through the value path.
    if (e is IrWhen && appendExitIf(e, scope)) return true
    if (e is IrWhen) return appendComposableWhen(e, scope)
    if (e is IrBlock && e.origin == IrStatementOrigin.FOR_LOOP) return appendForLoop(e, scope)
    // The subject form `when (subject) { A -> … }` lowers to `IrBlock(origin = WHEN) { val tmp0_subject = …; IrWhen }`.
    // Bind the temps through the stored-local path (so the lowered `tmp0_subject == A` conditions read them), then the
    // trailing `IrWhen` takes the ordinary op-29 path.
    if (e is IrBlock && e.origin == IrStatementOrigin.WHEN) {
      return appendWhenSubjectBlock(e, scope)
    }
    // An exhaustive `when`'s synthetic `else -> noWhenBranchMatchedException()` is unreachable for every input the
    // exhaustiveness check admitted, so it encodes as an empty statement.
    if (isNoWhenBranchMatched(e)) return true
    if (appendExpression(expr, scope)) return true
    // A statement-position plain call (`focusRequester.requestFocus()`): fire and forget, faithful because the compiled
    // body also re-executes it on every recomposition. Tried only after [appendExpression] declined. Unit returns are
    // admitted (nothing to coerce) and the result is popped (op-44).
    if (e is IrCall) {
      val callee = e.symbol.owner
      if (!callee.isComposable() && !callee.isSuspend && isAutoRegisterableFactory(callee, allowUnitReturn = true)) {
        val mark = scope.stagedMark()
        val push = registeredCallOps(e, OP_INVOKE_REGISTERED, scope, allowReceiverless = true)
        if (push != null) {
          scope.commitStaged()
          scope.ops += push
          scope.ops += OP_POP
          return true
        }
        scope.dropStagedTo(mark)
      }
      // A function value called for its effect (`onDismiss()` straight in the body): op-50, on the same faithfulness
      // argument as the registered form above.
      if (!callee.isComposable()) {
        functionValueInvokeOps(e, scope)?.let {
          scope.commitStaged()
          scope.ops += it
          scope.ops += OP_POP
          return true
        }
      }
    }
    return false
  }

  /** The frontend's `noWhenBranchMatchedException()`, the else arm it plants on every exhaustive enum/sealed `when`. */
  private fun isNoWhenBranchMatched(e: IrExpression): Boolean =
    e is IrCall &&
      e.symbol.owner.name.asString() == "noWhenBranchMatchedException" &&
      e.symbol.owner.packageFqName() == "kotlin.internal.ir"

  /** The subject-form `when` block (see the dispatch comment); bails on a non-temp leading statement or a failed bind. */
  private fun appendWhenSubjectBlock(block: IrBlock, scope: BodyScope): Boolean {
    val statements = block.statements
    if (statements.isEmpty()) return false
    val mark = scope.stagedMark()
    for (i in 0 until statements.size - 1) {
      val tmp = statements[i] as? IrVariable ?: return false
      val init = tmp.initializer ?: return false
      if (!appendStoredLocal(tmp, init, scope)) {
        scope.dropStagedTo(mark)
        return false
      }
    }
    val whenExpr = statements.last() as? IrWhen ?: run {
      scope.dropStagedTo(mark)
      return false
    }
    return appendComposableWhen(whenExpr, scope)
  }

  /**
   * The K2 named-argument reordering block. A call whose named arguments are out of declared order compiles to
   * `IrBlock(origin = ARGUMENTS_REORDERING_FOR_CALL) { val tmp_i = <arg>; …; call(…, p = tmp_j, …) }`: the
   * evaluation-order-sensitive arguments are hoisted into temporaries in source order, and the call reads them in
   * parameter order (trivial arguments stay inline; a call whose reordered arguments are all trivial gets no block).
   * No new ops: each temp binds through [appendStoredLocal] (registering it in [BodyScope.localSlots]) and the inner
   * call's reads resolve to `[OP_LOAD_LOCAL, slot]`, so the interpreter evaluates in source order and pops in parameter
   * order, like the compiled code. Bails on an unsupported temp initializer, a non-temporary leading statement or an
   * unsupported call.
   */
  private fun appendReorderedArgsCallBlock(block: IrBlock, scope: BodyScope): Boolean {
    val statements = block.statements
    if (statements.isEmpty()) return false
    for (i in 0 until statements.size - 1) {
      val tmp = statements[i] as? IrVariable ?: return false
      val init = tmp.initializer ?: return false
      if (!appendStoredLocal(tmp, init, scope)) return false // unsupported tmp initializer: bail
    }
    val call = statements.last() as? IrExpression ?: return false
    return appendExpression(call, scope)
  }

  /**
   * @return true if [expr] matched a supported shape. Appends nothing on a false return (every bail precedes the first
   * emission), which lets [appendStatement] fall back to the stored-local form for a `val` initializer.
   */
  private fun appendExpression(expr: IrExpression, scope: BodyScope): Boolean {
    val ops = scope.ops
    val consts = scope.consts
    // A bare `remember { … }` statement is wrapped in an IMPLICIT_COERCION_TO_UNIT type operator; unwrap it (and
    // implicit casts) to reach the call.
    val call = expr.unwrapImplicit() as? IrCall ?: return false // only calls convert
    val callee = call.symbol.owner

    // `remember { mutableStateOf(<seed>) }`: an Int literal seed emits `OP_REMEMBER_STATE, <int>`, any other
    // [constFold]-able seed `OP_REMEMBER_STATE_CONST, <constIdx>`. A `remember` of any other shape bails here rather
    // than being mistaken for an EXIT below.
    if (callee.isCall(REMEMBER)) {
      val init = rememberStateInitExpr(call) ?: return false
      val intLiteral = (init as? IrConst)?.value as? Int
      if (intLiteral != null) {
        ops += OP_REMEMBER_STATE
        ops += intLiteral
        return true
      }
      val const = constFold(init, 0, scope.home) ?: return false // no const encoding for the seed: bail
      ops += OP_REMEMBER_STATE_CONST
      ops += consts.size.also { consts += const }
      return true
    }

    // A collection loop (`items.forEach { Row(it) }`, `forEachIndexed`). `forEach` is a plain function, so without this
    // it would fail the `isComposable()` gate below. The result is final: a loop that cannot convert must bail, not
    // fall through to a path that would mistake it for something else.
    if (callee.isCollectionsCall(FOR_EACH) || callee.isCollectionsCall(FOR_EACH_INDEXED)) {
      return appendForEachLoop(call, callee, scope)
    }

    // A count loop (`repeat(7) { Card(it) }`), final for the same reason as the collection loop.
    if (callee.isKotlinRootCall(REPEAT)) return appendRepeatLoop(call, callee, scope)

    // `key(k) { … }` asks for item identity. It must be recognized before the generic content EXIT path, which would
    // emit an EXIT id nothing registers for the `key` intrinsic. Final as well.
    if (callee.isCall(KEY_FN)) return appendKeyGroup(call, callee, scope)

    if (!callee.isComposable()) return false

    // Invoking a `@Composable` lambda value (`content()`). K2 resolves it to `ComposableFunction{N}.invoke`, so it is
    // `@Composable`, but it is not an EXIT: an id over `invoke` is one nothing can register (the registrar admits only
    // callees without a dispatch receiver, and post-lowering it is keyed differently again). It converts through
    // [appendParamContentInvoke] to `[OP_INVOKE_PARAM_CONTENT, paramIdx]`, which carries no id: the runtime invokes the
    // live `params[paramIdx]`. The result is final, so an unsupported shape is never mistaken for an EXIT below. A
    // content lambda supplied at a call site is different and converts through the callee's content parameter.
    if (callee.isFunctionTypeInvoke()) return appendParamContentInvoke(call, scope) || appendContentValueInvoke(call, scope)

    // A non-Unit `@Composable`: the registrar's Unit-EXIT gates (`isEligibleThunk`, `isEligibleExternalExit`) refuse
    // it, so an EXIT id for one would be unregistered and reject its whole stream at install. Only for
    // registrar-visible callees: a non-visible one is inline-expanded below (op-20 carries no id).
    if (isRegistrarVisible(callee.visibility) &&
      callee.returnType.classFqName?.asString() != UNIT_FQN
    ) {
      return false
    }

    // An extension receiver is served: the stream pushes it as the EXIT's first argument ([receiverSources]) and both
    // registrar gates bind it from `args[0]`. Known gap: `isEligibleThunk` also refuses an inline `@Composable`, and
    // nothing here mirrors that, so such a callee can still take a stream down at install. A naive mirror changed a
    // registrar-side count for an unexplained reason and was not kept; the sound fix mirrors the registrar's effective
    // admission across every registration path.

    // A generic `@Composable`, scoped to registrar-visible callees like the Unit check. A stream carries no type
    // arguments, but the registrar's invoker is a statically typed call baked at build time that picks each type
    // argument from the parameter's declared bound, so a generic callee is still dispatchable. What stays refused,
    // mirrored exactly by `ComposableThunkInjector.typeParamsErasable` ([calleeTypeParamsErasable]) because each is
    // unsound: a reified parameter, an intersection or self-referential bound, and a bare-`T` value parameter. Erring
    // permissive yields a stream the device rejects on every reload (`UIKitView<T : UIView>` did), so a shared golden
    // pins both predicates.
    if (isRegistrarVisible(callee.visibility) && !calleeTypeParamsErasable(callee)) return false

    // A member `@Composable` (a dispatch receiver: declared in a class, `object` or companion). The registrar's
    // composable-EXIT invoker is a receiverless static call whose target pool excludes dispatch and context receivers,
    // so no EXIT is registered for it and its id would resolve to nothing at install: pushed and rejected on every
    // reload. Extension receivers are a different set, served by the curated two-receiver invokers. Scoped to
    // registrar-visible callees: a private member callee is inline-expanded instead (no id, nothing to register).
    if (isRegistrarVisible(callee.visibility) &&
      callee.parameters.any { it.kind == IrParameterKind.DispatchReceiver }
    ) {
      return false
    }

    // A private callee. A file-private one is registered by its own file under a salted id
    // (`ComposableThunkInjector.buildFilePrivateRegistrars`), and its call takes the EXIT paths first: the compiled
    // callee opens its own restart group, so the interpreted caller writes the compiled caller's layout and the callee
    // reloads under its own key. Inline expansion (op-20) splices the body into this frame without that group, which
    // would discard the callee's state on the caller's first install and hide its slots from the gate; it is the
    // fallback for a shape no EXIT path takes, and the only path for any other private callee, whose symbol the
    // registrar's file cannot reference (partial linkage would stub it). This runs before the content paths, which
    // would otherwise call a private content-taking callee by an id nothing registers. Either way the call runs in its
    // call group when its callee writes into this one.
    return withCallGroup(call, scope) { appendCompiledCall(call, callee, scope) }
  }

  /** The tail of [appendExpression]: [call] as an EXIT, or as an inline expansion where no EXIT takes it. */
  private fun appendCompiledCall(call: IrCall, callee: IrSimpleFunction, scope: BodyScope): Boolean {
    if (!isRegistrarVisible(callee.visibility)) {
      if (!isFilePrivate(callee) || !filePrivateExitAdmissible(callee)) return inlineExpandCallee(call, callee, scope)
      // A callee the running app never registered (added since its install) is expanded, not called by an id the
      // device cannot resolve. Known only to a resident save, which compiles against the installed build.
      val installed = scope.conversion.installedIds
      if (installed != null && exitId(callee)?.let { it in installed } != true) return inlineExpandCallee(call, callee, scope)
      val before = scope.mark()
      val noteBefore = scope.conversion.pending
      if (appendExitCall(call, callee, scope)) return true
      // A refused EXIT names this call's reason, as it does for a public callee; the inline fallback's own blocker is
      // in a body the EXIT would never interpret, so it must not outlive the fallback (the deepest note wins).
      val exitNote = scope.conversion.pending
      scope.restore(before)
      scope.conversion.pending = noteBefore
      if (inlineExpandCallee(call, callee, scope)) return true
      scope.restore(before)
      scope.conversion.pending = exitNote
      return false
    }
    return appendExitCall(call, callee, scope)
  }

  /**
   * The EXIT paths of [appendExpression]: a call to a compiled `@Composable` by its registered id, through the content
   * paths (op-6/18/37/39/40) or the leaf paths (op-4/9). Every callee reaching this is registrar-visible or
   * file-private.
   */
  private fun appendExitCall(call: IrCall, callee: IrSimpleFunction, scope: BodyScope): Boolean {
    val ops = scope.ops
    val consts = scope.consts

    val sourceParams = callee.sourceValueParams()
    val id = exitId(callee) ?: return false
    if (mayWriteCallerSlots(callee)) scope.conversion.callerSlotCallees += id

    // A content-taking `@Composable`: recurse into the content lambda. The other source parameters are classified like
    // leaf arguments ([argSource]) and pushed in source order before the content invoke; the runtime pops them as the
    // callee's non-content arguments (`args[0]` first, the `OP_INVOKE_COMPOSABLE_STACK` contract).
    val contentParams = sourceParams.filter { it.isComposableFunctionType() }
    if (contentParams.size > 1) {
      // Multiple content slots (`Header(titleContent, searchContent)`, `BasicTooltipBox(tooltip, content)`), op-37:
      // non-content pushes, then `[37, id, n, (arity, constIdx) per slot]` in declared order. Arity 0 follows the op-6
      // rule, arity 1 the op-18 rule (`params' = [binder] + enclosing`); arity 2+ bails.
      val slotArities = contentParams.map { p ->
        val a = p.composableFunctionArity()
        if (a != 0 && a != 1) return false
        a
      }
      // A supplied literal becomes a nested stream; an omitted defaulted slot emits const -1 (the runtime hands the
      // invoker the sentinel, which it masks through the callee's `$default`). A forwarded content, or an omitted
      // non-defaulted one, bails.
      val lambdas: List<IrFunctionExpression?> = contentParams.map { p ->
        val arg = call.argumentFor(p)
        when {
          arg == null && p.hasDefaultValueCompat() -> null
          else -> arg?.asContentLambda() ?: return false
        }
      }
      val otherSources = ArrayList<ArgSource>(receiverSources(call, callee, scope) ?: return false)
      val receiverCount = otherSources.size
      for (p in sourceParams) {
        if (p in contentParams) continue
        otherSources += argSourceFor(call, p, scope) ?: return false
      }
      // Nested parameter space per slot: plain content sees the enclosing parameters unshifted (op-6); scoped content
      // sees `[binder] + enclosing` (op-18). Each nested stream has its own local-slot space.
      val contentKeys = contentKeysFor(id, callee, contentParams, lambdas, slotArities, scope)
      val inlineKeys = inlineContentKeysFor(id, callee, contentParams, lambdas, scope)
      val nestedStreams: List<OpStreamModel?> = lambdas.mapIndexed { k, lambda ->
        if (lambda == null) return@mapIndexed null
        val body = lambda.function.body as? IrBlockBody ?: return false
        val nestedEnclosing = if (slotArities[k] == 0) {
          scope.enclosingParams
        } else {
          (contentLambdaBinders(lambda, slotArities[k]) ?: return false) + scope.enclosingParams
        }
        statementsToStream(
          body.statements, nestedEnclosing, scope.home, scope.conversion, lambda.function.symbol,
          scope.inlineDepth, scope.inProgressInlineKeys,
          memoSlots = scope.memoSlots && (lambda.function in scope.conversion.inlineLambdas || contentKeys[k]?.anchored == true),
        )?.let { s -> inlineKeys[k]?.let { wrapInline(s, it, lambda, scope) } ?: s } ?: return false
      }
      scope.commitStaged()
      pushArgsWithContentMemo(otherSources, receiverCount, sourceParams, contentParams.zip(lambdas).toMap(), scope)
      // Once one slot is keyed, every slot the op builds takes a key op, a bare marker for the rest: the runtime pairs
      // the n-th key with the n-th lambda built, and the validator counts one per lambda.
      if (contentKeys.any { it != null }) {
        for ((k, lambda) in lambdas.withIndex()) {
          if (lambda == null) continue
          ops += contentKeys[k]?.let { contentKeyOps(lambda, it, scope) }
            ?: listOf(OP_CONTENT_LAMBDA_KEY, 0, CONTENT_LAMBDA_BARE)
        }
      }
      ops += OP_INVOKE_COMPOSABLE_MULTI_CONTENT
      ops += id
      ops += nestedStreams.size
      for ((k, nested) in nestedStreams.withIndex()) {
        ops += slotArities[k]
        ops += if (nested == null) -1 else consts.size.also { consts += Const.Nested(nested) }
      }
      return true
    }
    val contentParam = contentParams.singleOrNull()
    // An omitted defaulted content lambda takes the leaf path below (there is no body to recurse into): it classifies
    // to the sentinel like any omitted defaulted argument, and the callee runs its own default content.
    val contentOmitted = contentParam != null &&
      call.argumentFor(contentParam) == null && contentParam.hasDefaultValueCompat()
    // An omitted content of arity 3+ has no invoker to reach: the registrar refuses such a callee outright
    // (`isEligibleThunk`), so the leaf form would name an id nothing registers.
    if (contentOmitted && contentParam!!.composableFunctionArity() !in 0..2) return false
    if (contentParam != null && !contentOmitted) {
      // Arity 0 (`@Composable () -> Unit`) converts via op-6; arity 1 (`ScopeT.() -> Unit`, which K2 counts as
      // `ComposableFunction1`, or `(T) -> Unit`) via op-18; arity 2 (`AnimatedContentScope.(S) -> Unit`) via op-40 with
      // `params' = [scope, item] + params + caps`. Arity 3+ has no encoding.
      val contentArity = contentParam.composableFunctionArity()
      if (contentArity !in 0..2) return false
      // Only a lambda literal converts (its body is the nested stream); a forwarded content parameter has no body here.
      val lambda = call.argumentFor(contentParam)?.asContentLambda() ?: return false
      val nestedBody = lambda.function.body as? IrBlockBody ?: return false
      // The nested stream's parameter space is the runtime's `params'` layout. For arity 1 (op-18) it is
      // `[binder] + scope.enclosingParams`: the binder (the lambda's extension receiver for `ScopeT.() -> Unit`, or its
      // value parameter for `(T) -> Unit`) is the runtime's prepended scope at index 0 and every enclosing parameter
      // shifts to 1+i. Nesting composes, since an inner content's enclosing list is already shifted.
      val nestedEnclosing: List<IrValueParameter> = if (contentArity == 0) {
        // Arity 0: the runtime runs op-6 content with the enclosing frame's `params` unshifted
        // (`runOps(nested, params, c2)`) and validates it against the same `valueParamCount`, so an outer parameter is
        // addressable at its own index. An arity-0 lambda declares no parameters, so this only lets references that found no match resolve:
        // the wrapper shape `Theme { content() }` and plain forwards such as `Card(title) { Text(subtitle) }`. The
        // nested model's valueParamCount is the enclosing arity; it is wire-inert (`OpStreamReloadCodec` discards a
        // nested stream's count).
        scope.enclosingParams
      } else {
        // Arity 1 (op-18) `[scope]` and arity 2 (op-40) `[scope, item]`: the binders are the nested `params'` prefix
        // and every enclosing parameter shifts behind them. A lambda whose binders the layout cannot place bails here,
        // before the body walk, which is why [classifyCall] calls the same function.
        (contentLambdaBinders(lambda, contentArity) ?: return false) + scope.enclosingParams
      }
      // Classify every non-content argument first (an unsupported one bails the call); an omitted defaulted one
      // classifies to the sentinel.
      val otherSources = ArrayList<ArgSource>(receiverSources(call, callee, scope) ?: return false)
      val receiverCount = otherSources.size
      for (p in sourceParams) {
        if (p === contentParam) continue
        otherSources += argSourceFor(call, p, scope) ?: return false
      }
      // The recursion builds its own scope (a fresh local-slot space). The inline depth and cycle set forward
      // unchanged: a content lambda is not a new inline frame, but a private callee inside it must still respect them.
      val captures = ArrayList<CaptureSource>()
      // An anchored content runs in its own `ComposableLambdaImpl` group, which the compiled one shares, so its body
      // pays its memoization slots as a compiled lambda body writes them.
      val contentKey = contentKeysFor(id, callee, listOf(contentParam), listOf(lambda), listOf(contentArity), scope).single()
      val inlineKey = inlineContentKeysFor(id, callee, listOf(contentParam), listOf(lambda), scope).single()
      val nested = statementsToStream(
        nestedBody.statements, nestedEnclosing, scope.home, scope.conversion, lambda.function.symbol,
        scope.inlineDepth, scope.inProgressInlineKeys,
        outerScope = scope, captureSink = captures,
        memoSlots = scope.memoSlots && (lambda.function in scope.conversion.inlineLambdas || contentKey?.anchored == true),
      )?.let { s -> inlineKey?.let { wrapInline(s, it, lambda, scope) } ?: s } ?: return false
      // Land chain-staged consts before emission so the staged indices hold.
      scope.commitStaged()
      // Push the non-content arguments in source order, then `[op, id, nestedConstIdx]` (op-6 for plain content, op-18
      // for scoped). Const-pool order: the pushed literals' consts first, the nested stream's last.
      pushArgsWithContentMemo(otherSources, receiverCount, sourceParams, mapOf(contentParam to lambda), scope)
      val keyOps = contentKey?.let { contentKeyOps(lambda, it, scope) }.orEmpty()
      if (contentArity == 2) {
        // op-40 carries its capCount inline.
        for (c in captures) {
          ops += c.op
          ops += c.operand
        }
        ops += keyOps
        ops += OP_INVOKE_COMPOSABLE_CONTENT_SCOPED2
        ops += id
        ops += consts.size.also { consts += Const.Nested(nested) }
        ops += captures.size
      } else if (captures.isEmpty()) {
        ops += keyOps
        ops += if (contentArity == 0) OP_INVOKE_COMPOSABLE_CONTENT else OP_INVOKE_COMPOSABLE_CONTENT_SCOPED
        ops += id
        ops += consts.size.also { consts += Const.Nested(nested) }
      } else {
        // The nested body read outer slots: push their live values after the arguments (capture order = extra-param
        // order) and use the captured variant (op-38/39). A captured delegate's slot holds the `MutableState` itself,
        // so nested reads stay live across recompositions.
        for (c in captures) {
          ops += c.op
          ops += c.operand
        }
        ops += keyOps
        ops += if (contentArity == 0) {
          OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED
        } else {
          OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED
        }
        ops += id
        ops += consts.size.also { consts += Const.Nested(nested) }
        ops += captures.size
      }
      return true
    }

    // A leaf `@Composable`: each argument is a literal, a forward of an enclosing parameter, a stacked value (a
    // theme-token chain, a local, a Modifier chain) or an omitted defaulted slot (the sentinel; an omitted defaulted
    // content lambda routes here too). Classify all arguments, then choose the encoding.
    val argSources = ArrayList<ArgSource>(receiverSources(call, callee, scope) ?: return false)
    for (p in sourceParams) {
      argSources += argSourceFor(call, p, scope) ?: return false // no supported source: bail
    }
    // Land chain-staged consts before emission so the staged indices hold (a no-op for the all-literal form).
    scope.commitStaged()

    if (argSources.all { it is ArgSource.Literal }) {
      // All-literal EXIT: OP_INVOKE_COMPOSABLE with inline const-pool indices.
      val argConstIndices = ArrayList<Int>(argSources.size)
      for (src in argSources) {
        argConstIndices += consts.size
        consts += (src as ArgSource.Literal).const
      }
      ops += OP_INVOKE_COMPOSABLE
      ops += id
      ops += argSources.size
      argConstIndices.forEach { ops += it }
    } else {
      // Value-stack EXIT: push each argument in order (a literal as OP_LOAD_CONST, a parameter as OP_LOAD_PARAM, a
      // stacked value as its own ops netting one push), then OP_INVOKE_COMPOSABLE_STACK pops them (`args[0]` first)
      // into the same EXIT dispatch as OP_INVOKE_COMPOSABLE.
      for (src in argSources) pushArg(src, scope)
      ops += OP_INVOKE_COMPOSABLE_STACK
      ops += id
      ops += argSources.size
    }
    return true
  }

  /** An EXIT callee's id: its key, plus its file's salt when it is file-private (then registered from that file). */
  private fun exitId(callee: IrSimpleFunction): Int? {
    val key = stableKey(callee) ?: return null
    val suffix = filePrivateIdSuffix(callee) ?: return null
    return (key + suffix).hashCode()
  }

  /**
   * The registrar's EXIT shape bars for a file-private callee, the ones the checks above apply only to
   * registrar-visible callees: Unit-returning, not inline, no dispatch or context receiver, type parameters it can
   * erase. Mirrors `ComposableThunkInjector.isEligibleThunk(allowFilePrivate = true)`.
   */
  private fun filePrivateExitAdmissible(callee: IrSimpleFunction): Boolean =
    !callee.isInline &&
      callee.returnType.isUnit() &&
      callee.parameters.none { it.kind == IrParameterKind.DispatchReceiver || it.kind == IrParameterKind.Context } &&
      calleeTypeParamsErasable(callee)

  /**
   * An EXIT callee's extension receiver as its first arg (`ColumnScope.AnimatedVisibility`'s scope, usually the
   * enclosing content's binder), an empty list for a callee with none, or null when the receiver does not push. The
   * registrar binds it from `args[0]`, the invoker's first slot, and a callee id already names it (`^ext:`).
   */
  private fun receiverSources(call: IrCall, callee: IrSimpleFunction, scope: BodyScope): List<ArgSource>? {
    if (callee.parameters.none { it.kind == IrParameterKind.ExtensionReceiver }) return emptyList()
    val receiver = call.extensionReceiverArgument() ?: return null
    return listOf(argSource(receiver.unwrapImplicit(), scope) ?: return null)
  }

  /**
   * `content()`: invokes a `@Composable () -> Unit` parameter of the enclosing composable
   * (`@Composable fun Tooltip(content: @Composable () -> Unit) { content() }`, the top of every theme, wrapper and slot
   * composable). Emits `[OP_INVOKE_PARAM_CONTENT, paramIndex]`: no callee id, no nested stream, nothing to register;
   * the runtime invokes `params[paramIndex]` directly on the block's composer.
   *
   * Final for the statement; bails when the receiver is not one of [BodyScope.enclosingParams] (a local `val`, a `var`
   * or a captured value: the op carries a parameter index), or when the type is not arity 0 (a scoped
   * `ScopeT.() -> Unit` or `(T) -> Unit` needs the receiver value, see [appendContentValueInvoke]). Inside arity-0
   * content an outer parameter is addressable because the runtime threads the same `params` array, which is what makes
   * the `Theme { content() }` wrapper convert.
   */
  private fun appendParamContentInvoke(call: IrCall, scope: BodyScope): Boolean {
    val recv = call.dispatchReceiverArgument()?.unwrapImplicit() as? IrGetValue ?: return false
    val idx = scope.enclosingParams.indexOfFirst { it.symbol == recv.symbol }
    if (idx < 0) return false // a local or captured lambda is not addressable as params[i]
    if (scope.enclosingParams[idx].composableFunctionArity() != 0) return false // scoped or one-argument content
    // Defensive: `ComposableFunction0.invoke` is nullary by construction, so a non-empty source param list
    // means the shape is not what this op models.
    if (call.symbol.owner.sourceValueParams().isNotEmpty()) return false
    scope.ops += OP_INVOKE_PARAM_CONTENT
    scope.ops += idx
    return true
  }

  /**
   * `content()` on a `@Composable` lambda value [appendParamContentInvoke] cannot address, as
   * `[<lambda push>, <scope push>?, OP_INVOKE_CONTENT_VALUE, argCount]`: a receiver-scoped slot invoked with its scope
   * (`content: @Composable ColumnScope.() -> Unit` called inside the `Column`, one argument), or an arity-0 value that
   * is not an enclosing param (a local `val`, a capture). The value is the caller's own lambda, whose invoke opens the
   * restart group the compiled call opens, so no group is emitted here. Self-cleaning.
   */
  private fun appendContentValueInvoke(call: IrCall, scope: BodyScope): Boolean {
    if (contentValueInvokeRefusal(call) != null) return false
    val params = call.symbol.owner.sourceValueParams()
    val parts = listOf(call.dispatchReceiverArgument() ?: return false) + params.map { call.argumentFor(it) ?: return false }
    val mark = scope.stagedMark()
    val pushes = ArrayList<Int>()
    for (part in parts) {
      pushes += stackablePushOps(part.unwrapImplicit(), scope) ?: run {
        scope.dropStagedTo(mark)
        return false
      }
    }
    scope.commitStaged()
    scope.ops += pushes
    scope.ops += OP_INVOKE_CONTENT_VALUE
    scope.ops += params.size
    return true
  }

  /** Why op-52 cannot carry [call]'s shape, or null when it can (then only a part's push can still fail). */
  private fun contentValueInvokeRefusal(call: IrCall): String? {
    val recv = call.dispatchReceiverArgument()?.unwrapImplicit() ?: return "it has no receiver"
    val arity = recv.type.composableFunctionArity() ?: return "its receiver is not a `@Composable` function type"
    if (arity > 1) return "its content type takes $arity arguments, and op-52 carries at most one (a scope)"
    // A nullable receiver is admitted, as for op-50: Kotlin reaches `invoke` on one only through `?.`, whose null check
    // the stream keeps. A function type's `invoke` takes exactly its arity with no defaults, so no argument check.
    return null
  }

  /**
   * Emits the value-stack push for one classified argument, shared by the leaf value-stack EXIT and the content EXITs:
   * a literal pushes its const-pool entry, a parameter forward the live `params[idx]`, a stacked value its own ops
   * (netting one push), and an omitted default the sentinel.
   */
  private fun pushArg(src: ArgSource, scope: BodyScope) {
    when (src) {
      is ArgSource.Literal -> {
        scope.ops += OP_LOAD_CONST
        scope.ops += scope.consts.size.also { scope.consts += src.const }
      }
      is ArgSource.Param -> {
        scope.ops += OP_LOAD_PARAM
        scope.ops += src.index
      }
      is ArgSource.Stacked -> scope.ops += src.ops
      is ArgSource.DefaultOmitted -> scope.ops += OP_PUSH_DEFAULT_OMITTED
    }
  }

  /**
   * [pushArg]s [otherSources] (the [receiverCount] receivers, then each non-content param of [sourceParams]) with each
   * supplied content lambda of [contents] paying its memoization slot at its own place among them: the compiled call
   * evaluates its arguments in declared order, so a content declared before a value argument is memoized first.
   */
  private fun pushArgsWithContentMemo(
    otherSources: List<ArgSource>,
    receiverCount: Int,
    sourceParams: List<IrValueParameter>,
    contents: Map<IrValueParameter, IrFunctionExpression?>,
    scope: BodyScope,
  ) {
    var next = 0
    repeat(receiverCount) { pushArg(otherSources[next++], scope) }
    for (p in sourceParams) {
      if (p in contents) scope.ops += contentMemoOps(contents[p], scope) else pushArg(otherSources[next++], scope)
    }
  }

  /**
   * The [OP_MEMO_SLOTS] a `@Composable` content lambda argument pays in the calling frame: one
   * [MEMO_SLOT_CACHE_COMPOSABLE] (`rememberComposableLambda`'s) when it captures anything and its callee does not
   * inline it; nothing for an omitted, capture-free (hoisted to a singleton) or inlined one. It takes no arm: it is not
   * a `Composer.cache` site.
   */
  private fun contentMemoOps(lambda: IrFunctionExpression?, scope: BodyScope): List<Int> =
    if (lambda == null || !scope.memoSlots || lambda.function in scope.conversion.inlineLambdas ||
      !readsOuterValue(lambda.function)
    ) {
      emptyList()
    } else {
      memoSlotOps(listOf(MEMO_SLOT_CACHE_COMPOSABLE))
    }

  /**
   * Whether a group this frame opens is keyed and anchored, so the compiled body opens it under the same key and the
   * first switch re-enters it. An op-20 expansion is not: its elements live in the callee's own body.
   */
  private fun BodyScope.keysGroups(): Boolean = conversion.groupKeys && inlineDepth == 0

  /**
   * Whether this frame wraps its inline contents. An op-20 expansion does not: its elements live in the callee's own
   * lowered body, which the post pass cannot reach through this function's anchors.
   */
  private fun BodyScope.wrapsInline(): Boolean = conversion.inlineWrap && inlineDepth == 0

  /**
   * The raw wrapper key of each content in [lambdas] its callee inlines and Compose leaves group-less, or null (not
   * inline, omitted, or a shape the post pass would not wrap: [escapesItsBody]). Every inline content call takes an
   * occurrence of its callee, wrapped or not, so a content that starts or stops being wrappable never re-keys the ones
   * after it.
   */
  private fun inlineContentKeysFor(
    calleeId: Int,
    callee: IrFunction,
    params: List<IrValueParameter>,
    lambdas: List<IrFunctionExpression?>,
    scope: BodyScope,
  ): List<Int?> {
    if (!scope.wrapsInline()) return lambdas.map { null }
    val inline = lambdas.mapIndexed { k, it ->
      it != null && (it.function in scope.conversion.inlineLambdas || (callee.isInline && !params[k].isNoinline))
    }
    if (inline.none { it }) return lambdas.map { null }
    val occurrence = scope.conversion.inlineOccurrences.getOrDefault(calleeId, 0)
    scope.conversion.inlineOccurrences[calleeId] = occurrence + 1
    return lambdas.mapIndexed { slot, lambda ->
      if (!inline[slot] || lambda == null || escapesItsBody(lambda.function)) {
        null
      } else {
        val id = "$HOTSWAN_INLINE_KEY_PREFIX$calleeId|$occurrence|$slot".hashCode().let { if (it == 0) 1 else it }
        // The key a wrapper opens names only its callee and slot (then its layout): a wrapper is the only child of the
        // group the callee runs its content in, so an occurrence would buy no distinction there and would re-key it,
        // resetting the content, whenever a content of the same callee anywhere earlier in the body came or went.
        scope.conversion.inlineBases[id] = "$HOTSWAN_INLINE_KEY_PREFIX$calleeId|$slot".hashCode()
        id
      }
    }
  }

  /**
   * Whether control can leave [fn]'s body anywhere but its end: a `return` to it before its last statement, a `return`
   * to an enclosing function, or a `break`/`continue` to a loop outside it. Compose wraps such an inline lambda in a
   * group of its own and ends it on every exit, while the post pass closes its wrapper only at the end, so neither side
   * wraps one.
   */
  private fun escapesItsBody(fn: IrFunction): Boolean {
    val body = fn.body as? IrBlockBody ?: return true
    val last = body.statements.lastOrNull()
    val targets = HashSet<IrReturnTargetSymbol>()
    val loops = HashSet<IrLoop>()
    fn.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        when (element) {
          is IrFunction -> targets += element.symbol
          is IrReturnableBlock -> targets += element.symbol
          is IrLoop -> loops += element
        }
        element.acceptChildrenVoid(this)
      }
    })
    targets += fn.symbol
    var escapes = false
    fn.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        when (element) {
          is IrReturn -> if (element.returnTargetSymbol !in targets ||
            (element.returnTargetSymbol == fn.symbol && element !== last)
          ) {
            escapes = true
          }
          is IrBreakContinue -> if (element.loop !in loops) escapes = true
        }
        element.acceptChildrenVoid(this)
      }
    })
    return escapes
  }

  /** Whether [model] or any stream nested in it opens an inline content's wrapper (op-27). */
  private fun hasInlineWrapper(model: OpStreamModel): Boolean {
    var i = 0
    while (i < model.ops.size) {
      if (model.ops[i] == OP_START_REPLACE_GROUP_CODE) return true
      i += opWidth(model.ops, i)?.takeIf { it > 0 } ?: return true
    }
    return model.consts.any { it is Const.Nested && hasInlineWrapper(it.stream) }
  }

  /** [nested] bracketed by the inline wrapper group under [key], anchored on [lambda]'s own offsets. */
  private fun wrapInline(nested: OpStreamModel, key: Int, lambda: IrFunctionExpression, scope: BodyScope): OpStreamModel {
    scope.anchor(GROUP_ANCHOR_INLINE, lambda.function.startOffset, lambda.function.endOffset, 0, key)
    return OpStreamModel(
      intArrayOf(OP_START_REPLACE_GROUP_CODE, key) + nested.ops + intArrayOf(OP_END_REPLACE_GROUP_CODE),
      nested.consts,
      nested.valueParamCount,
    )
  }

  /** A content's [OP_CONTENT_LAMBDA_KEY] key, and whether the compiled body takes it too ([anchored]). */
  private class ContentKey(val key: Int, val anchored: Boolean)

  /**
   * The key of each content in [lambdas] (one call's content slots, taking [params], null for an omitted one), or null
   * where it stays the bare function. Compose passes a `ComposableLambdaImpl` for every content its callee does not
   * inline, so under [ConversionState.wrapContent] each such content is built as one; one an inline callee takes is
   * spliced into the caller and opens no group, compiled or interpreted.
   */
  private fun contentKeysFor(
    calleeId: Int,
    callee: IrFunction,
    params: List<IrValueParameter>,
    lambdas: List<IrFunctionExpression?>,
    arities: List<Int?>,
    scope: BodyScope,
  ): List<ContentKey?> {
    // Read off the call, not [ConversionState.inlineLambdas]: that set is taken only under the memo model, and over the
    // converted function's own body, so it misses a private callee's lambdas that an op-20 expansion converts.
    val wrapped = lambdas.mapIndexed { k, it ->
      it != null && it.function !in scope.conversion.inlineLambdas && !(callee.isInline && !params[k].isNoinline)
    }
    val anchoring = scope.keysGroups()
    if (!(scope.conversion.wrapContent || anchoring) || wrapped.none { it }) return lambdas.map { null }
    // An anchored key carries the call's occurrence of its callee, so two anchors never claim one key. Only frames that
    // anchor take one, and every wrapped call there does, anchored or not, so a content that starts or stops capturing
    // never re-keys the anchored ones after it. The call takes it before its lambdas' bodies convert, so a content
    // nested inside one never shifts the key of the one that holds it.
    val occurrence = if (anchoring) {
      scope.conversion.contentOccurrences.getOrDefault(calleeId, 0).also { scope.conversion.contentOccurrences[calleeId] = it + 1 }
    } else {
      0
    }
    return wrapped.mapIndexed { slot, w ->
      // Anchored only where the compiled lambda's interior is ours to match: built in the adapted baseline (it
      // captures, so it is `rememberComposableLambda`'d there, where the adapter arms and keys its memo sites; a
      // capture-free one is hoisted to `ComposableSingletons`, which nothing walks), and arity 0 (a binder's `changed`
      // slots, which a compiled lambda body's prologue writes on the callee's bits, have no interpreted counterpart).
      val anchored = w && anchoring && arities[slot] == 0 && readsOuterValue(lambdas[slot]!!.function)
      // An unanchored key names only its callee and slot. Its group opens inside the group of the call that runs it,
      // where no other call's content is a sibling, so an occurrence would buy no distinction and would re-key it (and
      // reset its state) whenever an earlier content of the same callee anywhere in the body came or went.
      val raw = when {
        anchored -> "$HOTSWAN_CONTENT_KEY_PREFIX$calleeId|$occurrence|$slot"
        w && scope.conversion.wrapContent -> "$HOTSWAN_CONTENT_KEY_PREFIX$calleeId|$slot"
        else -> null
      }
      // Off 0, the runtime placeholder lambda's key, which no group may open.
      raw?.let { ContentKey(it.hashCode().let { k -> if (k == 0) 1 else k }, anchored) }
    }
  }

  /**
   * [OP_CONTENT_LAMBDA_KEY] for [lambda] under [key], and its anchor when the compiled body shares it. `tracked` is
   * Compose's: a capturing lambda is `rememberComposableLambda(key, true, …)`, a capture-free one a hoisted
   * `composableLambdaInstance(key, false, …)`.
   */
  private fun contentKeyOps(lambda: IrFunctionExpression, key: ContentKey, scope: BodyScope): List<Int> {
    if (key.anchored) scope.anchor(GROUP_ANCHOR_LAMBDA, lambda.function.startOffset, lambda.function.endOffset, 0, key.key)
    return listOf(OP_CONTENT_LAMBDA_KEY, key.key, if (readsOuterValue(lambda.function)) 1 else 0)
  }

  /**
   * The slot a capture of [type] takes: its stack depth, unless Compose compares it unboxed. Compose passes a non-null
   * value class to `changed` as its innermost underlying value (`unboxValueIfInline`: a `Dp` as its `Float`, a `Color`
   * through `ULong` as its `Long`; see `MemoReinitArmSaltTest`), while the value stack holds the box, so such a slot is
   * paid with that primitive's zero ([MEMO_SLOT_UNBOXED_INT]…). Null when the innermost value is not a non-null
   * primitive (a nullable or reference underlying value, whose slot type depends on the value itself).
   */
  private fun memoCaptureSlot(type: IrType, depth: Int): Int? {
    var t = type
    var unboxed = false
    while (!t.isNullable()) {
      val cls = t.classOrNull?.owner?.takeIf { it.isValue } ?: break
      t = cls.primaryConstructor?.parameters?.singleOrNull { it.kind == IrParameterKind.Regular }?.type ?: return null
      unboxed = true
    }
    if (!unboxed) return depth
    if (t.isNullable()) return null
    return when (t.classFqName?.asString()) {
      "kotlin.Int" -> MEMO_SLOT_UNBOXED_INT
      "kotlin.Long" -> MEMO_SLOT_UNBOXED_LONG
      "kotlin.Float" -> MEMO_SLOT_UNBOXED_FLOAT
      "kotlin.Double" -> MEMO_SLOT_UNBOXED_DOUBLE
      "kotlin.Boolean" -> MEMO_SLOT_UNBOXED_BOOLEAN
      "kotlin.Char" -> MEMO_SLOT_UNBOXED_CHAR
      "kotlin.Short" -> MEMO_SLOT_UNBOXED_SHORT
      "kotlin.Byte" -> MEMO_SLOT_UNBOXED_BYTE
      else -> null
    }
  }

  /**
   * Why a paying lambda's slots cannot be written as the compiled body writes them, or null: a value-class capture
   * whose unboxed value is not a primitive ([memoCaptureSlot]). Such a site is refused and its body rides the delta,
   * rather than installing a stream the gate would revert.
   */
  private fun memoCaptureRefusal(fn: IrFunction, captures: List<IrValueDeclaration>, scope: BodyScope): String? {
    if (!paysLambdaMemo(fn, captures.size, scope)) return null
    // The runtime rejects a whole stream carrying a longer run, so the site is refused here, named, instead.
    if (captures.size + 1 > MAX_MEMO_SLOTS) {
      return "it captures ${captures.size} values, more than one memoization run of $MAX_MEMO_SLOTS slots holds"
    }
    val opaque = captures.firstOrNull { memoCaptureSlot(it.type, 0) == null } ?: return null
    return "it captures `${opaque.name.asString()}`, a value class Compose memoizes by an unboxed value that is not a " +
      "primitive, which the interpreter's memoization slot cannot type"
  }

  /**
   * Whether a plain or suspend lambda built here pays memoization slots: it captures something (Kotlin/Native hands a
   * capture-free one on as a static), no callee inlines it, it is not `@DontMemoize`, and it is built in a
   * [BodyScope.memoSlots] frame.
   */
  private fun paysLambdaMemo(fn: IrFunction, captureCount: Int, scope: BodyScope): Boolean =
    scope.conversion.memo != null && scope.memoSlots && captureCount > 0 && fn !in scope.conversion.inlineLambdas &&
      fn.annotations.none { it.type.classFqName?.asString() == DONT_MEMOIZE_FQN }

  /**
   * The [OP_MEMO_SLOTS] ahead of a paying lambda's opcode, after its capture pushes: the adapter's arm when
   * [MemoModel.arm], then one `changed` per capture in push order ([captures] is that order: the k-th push is the k-th
   * capture Compose compares, first use in the body, so it reads depth `captures.size - 1 - k`, or is paid unboxed).
   */
  private fun lambdaMemoBefore(fn: IrFunction, captures: List<IrValueDeclaration>, scope: BodyScope): List<Int> {
    if (!paysLambdaMemo(fn, captures.size, scope)) return emptyList()
    val descriptors = ArrayList<Int>(captures.size + 1)
    if (scope.conversion.memo!!.arm) descriptors += MEMO_SLOT_ARM
    // memoCaptureRefusal has already refused a capture with no slot, so every one here has one.
    for ((k, c) in captures.withIndex()) descriptors += memoCaptureSlot(c.type, captures.size - 1 - k)!!
    return memoSlotOps(descriptors)
  }

  /**
   * The cache slot, right after the paying lambda's opcode: `changed` of the lambda it pushed. The compiled cache holds
   * the lambda the body uses, and so does this one, so a revert to the compiled body is safe with or without the
   * adapter's arm: with it the body re-memoizes, without it the body finds its captures unchanged and reuses a lambda
   * over those same captures. A placeholder (a `null`) would there hand the compiled body a lambda it cannot call.
   */
  private fun lambdaMemoAfter(fn: IrFunction, captureCount: Int, scope: BodyScope): List<Int> =
    if (paysLambdaMemo(fn, captureCount, scope)) memoSlotOps(listOf(0)) else emptyList()

  /** A data lambda's captures as declarations, for [lambdaMemoBefore]: [capturesMatchCompose] vouched they are its pushes. */
  private fun memoCapturesOf(fn: IrSimpleFunction, count: Int, scope: BodyScope): List<IrValueDeclaration> =
    if (paysLambdaMemo(fn, count, scope)) lambdaCaptures(fn)!! else emptyList()

  /**
   * Whether a data lambda's [captures] (its nested conversion's, in push order) are exactly Compose's captures of [fn]
   * in Compose's order, so [lambdaMemoBefore] names the right value in each slot. The reference is [lambdaCaptures],
   * the first-use free variables op-19 pushes; a lambda it cannot analyse, a different count (a read the conversion
   * folded) or a capture resolving to another load fails, and the caller leaves the site to op-19. Trivially true where
   * nothing is paid (outside a [BodyScope.memoSlots] frame, or an inlined lambda). An empty [captures] is checked too,
   * since a folded capture still costs Compose a slot.
   */
  private fun capturesMatchCompose(fn: IrSimpleFunction, captures: List<CaptureSource>, scope: BodyScope): Boolean {
    if (scope.conversion.memo == null || !scope.memoSlots || fn in scope.conversion.inlineLambdas) return true
    val expected = lambdaCaptures(fn) ?: return false
    if (expected.size != captures.size) return false
    if (memoCaptureRefusal(fn, expected, scope) != null) return false
    for ((k, v) in expected.withIndex()) {
      val own = scope.ownLoad(v.symbol) ?: continue // a relayed or delegate capture: the count vouches for it
      if (own != captures[k]) return false
    }
    return true
  }

  /**
   * Every lambda in [fn]'s body passed to an `inline` callee's parameter that is not `noinline`: Compose's
   * `isInlineLambda`, which exempts a lambda from memoization because the callee splices it in. Computed once per
   * conversion, the way Compose computes it once per body.
   */
  private fun inlineLambdasOf(fn: IrFunction): Set<IrFunction> {
    val out = HashSet<IrFunction>()
    fn.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        element.acceptChildrenVoid(this)
      }

      override fun visitCall(expression: IrCall) {
        val callee = expression.symbol.owner
        if (callee.isInline) {
          for (p in callee.parameters) {
            if (p.isNoinline) continue
            val arg = expression.argumentFor(p)?.unwrapImplicit() ?: continue
            val lambda = arg as? IrFunctionExpression
              ?: (
                (arg as? IrTypeOperatorCall)?.takeIf { it.operator == IrTypeOperator.SAM_CONVERSION }
                  ?.argument?.unwrapImplicit() as? IrFunctionExpression
                )
            lambda?.let { out += it.function }
          }
        }
        expression.acceptChildrenVoid(this)
      }
    })
    return out
  }

  /**
   * Inline-expands a private `@Composable` callee no EXIT serves: pushes the call-site arguments like the leaf
   * value-stack EXIT, converts the callee's own body into a nested stream whose enclosing parameters are the callee's
   * (so `OP_LOAD_PARAM i` reads the popped `args[i]`), and emits
   * `[OP_INVOKE_INLINE_COMPOSABLE, nestedConstIdx, argCount]`. Reached only for a callee that is not [isRegistrarVisible] (see the private-callee case in
   * [appendExpression]). op-20 carries no callee id, so no private symbol is referenced.
   *
   * Any failed guard bails the whole enclosing body: the depth cap ([MAX_INLINE_DEPTH]), a cycle (the callee's
   * [stableKey] already in [BodyScope.inProgressInlineKeys]), a callee without an [IrBlockBody], an omitted defaulted
   * argument whose default expression cannot be pushed from the caller's context, or a callee body that does not
   * convert.
   */
  private fun inlineExpandCallee(
    call: IrCall,
    callee: IrSimpleFunction,
    scope: BodyScope,
  ): Boolean {
    if (scope.inlineDepth + 1 > MAX_INLINE_DEPTH) return false // depth cap
    val calleeKeyString = stableKey(callee) ?: return false
    if (calleeKeyString in scope.inProgressInlineKeys) return false // cycle
    val body = callee.body as? IrBlockBody ?: return false // nothing to inline
    scope.conversion.literalKeys?.let { mergeLiteralKeys(it, callee, withDefaults = true) }
    val calleeParams = callee.sourceValueParams()
    // Classify every argument like the leaf value-stack EXIT. An omitted defaulted argument pushes the callee's own
    // default expression when it is stackable in the caller's context (a const, `Modifier`, an enum entry, a theme
    // read), matching what the compiled `$default` prologue computes for a pure default; a default that reads the
    // callee's other parameters (`b = a + 1`) resolves nothing here and bails.
    val argSources = ArrayList<ArgSource>(calleeParams.size)
    val defaulted = HashSet<Int>()
    val mark = scope.stagedMark()
    for (p in calleeParams) {
      val src = argSourceFor(call, p, scope)
      if (src == null) {
        scope.dropStagedTo(mark) // a Stacked arg may have staged consts before the bail
        return false
      }
      if (src is ArgSource.DefaultOmitted) {
        val defExpr = p.defaultValue?.expression?.unwrapImplicit()
        val push = defExpr?.let { stackablePushOps(it, scope) }
        if (push == null) {
          scope.dropStagedTo(mark)
          return false
        }
        defaulted += argSources.size
        argSources += ArgSource.Stacked(push)
        continue
      }
      argSources += src
    }
    // The callee's compiled body opens its own call groups (from its source anchors), so its expansion opens the same.
    if (scope.conversion.callGroupsOn && callGroupsFor(callee, scope.conversion.memo, true)) {
      scope.conversion.expandedCallGroups.putAll(callGroupsOf(callee, scope.conversion.effectGroups))
    }
    // A fresh inline frame (depth + 1, this callee added to the cycle set) with its own BodyScope, so this scope's
    // staged consts are untouched.
    val nested = statementsToStream(
      body.statements,
      calleeParams,
      scope.home,
      scope.conversion,
      callee.symbol,
      scope.inlineDepth + 1,
      scope.inProgressInlineKeys + calleeKeyString,
    ) ?: run {
      scope.dropStagedTo(mark) // callee body bailed: drop the args' staged consts
      return false
    }
    // Land the args' staged consts, push the args (`args[0]` first), then the terminator with the nested stream as the
    // last const, like op-6.
    scope.commitStaged()
    // A restartable callee runs in a group of its own in the compiled body, its omitted defaults included (evaluated in
    // that group's `startDefaults`), so a default or body that writes slots would otherwise land among the caller's own
    // (an omitted `rememberLazyListState()` default re-entering the caller's state can crash natively). The expansion
    // and its default pushes therefore run in a movable group keyed by the callee, which a switch re-creates rather
    // than misreads. Explicit arguments stay in the caller's group, where the compiled call evaluates them before the
    // callee opens its own; one that can write (a `remember`, a memoized lambda, a value call) is evaluated first into
    // a local. A callee that opens no group of its own writes into the caller's group on both sides and gets none here
    // (its call group brackets the whole call on both bodies).
    val grouped = !mayWriteCallerSlots(callee)
    val pushes = if (!grouped) {
      argSources
    } else {
      argSources.mapIndexed { i, src ->
        if (i in defaulted || src !is ArgSource.Stacked || isPureLoad(src.ops)) return@mapIndexed src
        pushArg(src, scope)
        val slot = scope.allocSlot()
        scope.ops += OP_STORE_LOCAL
        scope.ops += slot
        ArgSource.Stacked(listOf(OP_LOAD_LOCAL, slot))
      }
    }
    if (grouped) {
      val groupName = HOTSWAN_INLINE_CALL_KEY_PREFIX + calleeKeyString
      scope.ops += OP_LOAD_CONST
      scope.ops += scope.consts.size.also { scope.consts += Const.S(groupName) }
      scope.ops += OP_START_MOVABLE_GROUP
      scope.ops += groupName.hashCode().let { if (it == 0) 1 else it }
    }
    for (src in pushes) pushArg(src, scope)
    scope.ops += OP_INVOKE_INLINE_COMPOSABLE
    scope.ops += scope.consts.size.also { scope.consts += Const.Nested(nested) }
    scope.ops += calleeParams.size
    if (grouped) scope.ops += OP_END_MOVABLE_GROUP
    return true
  }

  /** A push that only reads a value already held (a const, a param, a local, `null`), so it writes no slot. */
  private fun isPureLoad(ops: List<Int>): Boolean =
    (ops.size == 2 && ops[0] in PURE_LOAD_OPS) || (ops.size == 4 && ops[0] == OP_LOAD_LITERAL) ||
      ops == listOf(OP_PUSH_NULL)

  /**
   * The movable group a compiled call runs in on both bodies. [key] is its group key, [objectKey] its object key (boxed
   * on both sides): two hashes of one name, so two calls whose keys collide still differ.
   */
  internal class CallGroup(val key: Int, val objectKey: Int)

  /**
   * Every compiled call that writes into its caller's group, named. A value composable, an inline one and a
   * non-restartable Unit one ([mayWriteCallerSlots]) open no group of their own, so their slots sit in the caller's
   * group by position: a statement inserted ahead of such a call (`rememberScrollState()` above
   * `rememberLazyListState()`) would make the first switch read another call's slots and can crash natively. Each such
   * call therefore runs in a movable group on both bodies, named by the call, so an inserted call meets no group of its
   * name and Compose moves every other one into place by key.
   *
   * The name is the callee, the parameters the call omits (supplying a defaulted argument re-creates the group rather
   * than misreading the default's slots), and the variable the call initializes, else its occurrence among that
   * callee's unnamed calls in its scope; assigned once, in source order. Left out: `remember` and `key` (the
   * interpreter reads those slots itself), a `@ReadOnlyComposable` callee, and a call control can leave early (an open
   * group would unbalance the composer). With [effectGroups] an effect call ([isEffectCall]) is named by its keys and
   * block ([effectCallSalt]): Compose keeps a `LaunchedEffect` whose keys did not change, so a reload that edits only
   * its block would leave the old one running, while a name that moves with the block makes Compose replace it.
   */
  private fun callGroupsOf(fn: IrSimpleFunction, effectGroups: Boolean = false): Map<IrCall, CallGroup> {
    val body = fn.body ?: return emptyMap()
    val names = HashMap<IrCall, String>()
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        element.acceptChildrenVoid(this)
      }

      override fun visitVariable(declaration: IrVariable) {
        // A compiler temporary (`tmp0_subject`, an argument-reorder temporary) is numbered per function, so an edit
        // above renumbers it: such a call is named by its occurrence instead.
        if (declaration.origin != IrDeclarationOrigin.IR_TEMPORARY_VARIABLE) {
          (declaration.initializer?.unwrapImplicit() as? IrCall)?.let { names[it] = declaration.name.asString() }
        }
        super.visitVariable(declaration)
      }
    })
    val out = LinkedHashMap<IrCall, CallGroup>()
    // Occurrences count within one scope, the group a call's group sits in (the body, a lambda, an arm, a loop): a key
    // only has to differ from its siblings', and a count across the whole body renamed a call when another scope
    // gained one.
    val occurrences = HashMap<Pair<IrElement?, String>, Int>()
    val scopes = ArrayList<IrElement>()
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        val scoping = element is IrFunction || element is IrBranch || element is IrLoop
        if (scoping) scopes += element
        element.acceptChildrenVoid(this)
        if (scoping) scopes.removeAt(scopes.size - 1)
      }

      override fun visitCall(expression: IrCall) {
        val callee = expression.symbol.owner
        // Synthetic offsets name nothing the post pass can find, so neither body groups such a call.
        val placed = expression.startOffset >= 0 && expression.endOffset >= expression.startOffset
        val effect = effectGroups && callee.isEffectCall()
        if (placed && (effect || writesCallerGroup(callee)) && !leavesEarly(expression)) {
          val signature = stableKey(callee)
          if (signature != null) {
            val omitted = callee.sourceValueParams().withIndex()
              .filter { (_, p) -> expression.argumentFor(p) == null }.joinToString(",") { it.index.toString() }
            val base = "$signature|$omitted|" + (names[expression]?.let { "v:$it" } ?: "c") +
              (if (effect) "|e:" + effectCallSalt(expression) else "")
            val at = scopes.lastOrNull() to base
            val n = occurrences.getOrDefault(at, 0).also { occurrences[at] = it + 1 }
            val name = HOTSWAN_CALL_KEY_PREFIX + base + "#" + n
            out[expression] = CallGroup(name.hashCode().nonZero(), (name + "|object").hashCode())
          }
        }
        super.visitCall(expression)
      }
    })
    return out
  }

  /**
   * [fn]'s call-group anchors from its source alone, whether or not its body converts: the compiled layout must not
   * depend on coverage, which an unrelated edit can flip (a save that then rides a delta over the installed table would
   * restart every grouped call's state). A converted stream opens exactly these groups or is refused
   * ([CALL_GROUP_UNOPENED]). Empty where [fn] gets none ([callGroupsFor]).
   */
  internal fun callGroupAnchorsOf(
    fn: IrSimpleFunction,
    memo: MemoModel?,
    callGroups: Boolean,
    effectGroups: Boolean = false,
  ): IntArray {
    if (!callGroupsFor(fn, memo, callGroups)) return IntArray(0)
    val out = ArrayList<Int>()
    for ((call, group) in callGroupsOf(fn, effectGroups)) {
      out += GROUP_ANCHOR_CALL
      out += call.startOffset
      out += call.endOffset
      out += group.objectKey
      out += group.key
    }
    return out.toIntArray()
  }

  /** The (object key, key) of every call group [model] opens, nested streams included. */
  private fun openedCallGroups(model: OpStreamModel): Set<Long> {
    val opened = HashSet<Long>()
    fun walk(m: OpStreamModel) {
      val ops = m.ops
      var previous = -1
      var i = 0
      while (i < ops.size) {
        val width = opWidth(ops, i)?.takeIf { it > 0 } ?: return
        if (ops[i] == OP_START_MOVABLE_GROUP && previous >= 0 && ops[previous] == OP_LOAD_CONST) {
          (m.consts.getOrNull(ops[previous + 1]) as? Const.I)?.let { opened += groupKeyId(it.value, ops[i + 1]) }
        }
        previous = i
        i += width
      }
      for (c in m.consts) if (c is Const.Nested) walk(c.stream)
    }
    walk(model)
    return opened
  }

  /**
   * Whether [model] opens every group [groups] names, as the compiled body will. A call inside a lambda the stream
   * rebuilds from its compiled factory (op-19) is exempt: that body runs compiled on both sides and opens the group
   * itself (`LazyColumn { item { … } }`). Only an op-19 the finished stream holds counts, so a discarded attempt
   * exempts nothing.
   */
  private fun opensEveryCallGroup(model: OpStreamModel, conversion: ConversionState): Boolean {
    val groups = conversion.callGroups
    if (groups.isEmpty()) return true
    val opened = openedCallGroups(model)
    val compiled = HashSet<IrCall>()
    for (fp in compiledLambdaFingerprints(model)) {
      conversion.compiledLambdas[fp]?.acceptChildrenVoid(object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) {
          if (element is IrCall) compiled += element
          element.acceptChildrenVoid(this)
        }
      })
    }
    return groups.all { (call, group) -> call in compiled || groupKeyId(group.objectKey, group.key) in opened }
  }

  /** The fingerprint of every op-19 [model] holds, nested streams included. */
  private fun compiledLambdaFingerprints(model: OpStreamModel): Set<Int> {
    val out = HashSet<Int>()
    fun walk(m: OpStreamModel) {
      val ops = m.ops
      var i = 0
      while (i < ops.size) {
        val width = opWidth(ops, i)?.takeIf { it > 0 } ?: return
        if (ops[i] == OP_MAKE_LAMBDA) out += ops[i + 1]
        i += width
      }
      for (c in m.consts) if (c is Const.Nested) walk(c.stream)
    }
    walk(model)
    return out
  }

  /**
   * A Compose runtime effect call (every overload of [EFFECT_CALLEES]). Each remembers its effect in the caller's
   * group, which [mayWriteCallerSlots] cannot see: they are `@NonRestartableComposable`, a SOURCE-retention annotation
   * no library declaration carries.
   */
  private fun IrSimpleFunction.isEffectCall(): Boolean =
    name.asString() in EFFECT_CALLEES && packageFqName() == COMPOSE_RUNTIME_PKG && isComposable()

  /**
   * A hash of [call]'s arguments (its keys and its block): the `dump()` of their IR, as the adapter salts a memo arm.
   * Taken from the code being compiled (never the file on disk, which a save can change mid-compile) and blind to
   * whitespace, comments and position. The keys are included so effects running the same block under different keys
   * (`LaunchedEffect(sort) { scrollToItem(0) }` beside `LaunchedEffect(filter) { … }`) are not told apart by place
   * alone, which an effect added above would shift, restarting both. Empty when the dump fails.
   *
   * The dump renders the origin of a declaration read from a library
   * (`CLASS IR_EXTERNAL_DECLARATION_STUB OBJECT name:Settings`) but not of one compiled from source. A resident save compiles one file against the installed klib,
   * so an effect naming an object of another file in its module would get a different name than in the install build
   * and restart on the first resident save; the origin is therefore removed from the text.
   * `DumpIrTreeOptions.renderOriginForExternalDeclarations` would do the same, but its constructor differs between the
   * supported Kotlin lines.
   */
  private fun effectCallSalt(call: IrCall): String =
    runCatching {
      call.arguments.joinToString("\n") { it?.dump().orEmpty() }.replace(EXTERNAL_DECLARATION_ORIGIN, "").hashCode().toString()
    }.getOrDefault("")

  /** Whether a call to [callee] writes into its caller's group, so its call gets a group of its own. */
  private fun writesCallerGroup(callee: IrSimpleFunction): Boolean =
    callee.isComposable() && !callee.isFunctionTypeInvoke() && mayWriteCallerSlots(callee) &&
      !callee.isCall(REMEMBER) && !callee.isCall(KEY_FN) && !callee.isRuntimePropertyRead() &&
      callee.annotationsCompat.none { it.type.classFqName?.asString() == READ_ONLY_COMPOSABLE_FQN }

  /**
   * A property of the Compose runtime read through its getter (`currentCompositeKeyHash`, `currentRecomposeScope`): a
   * query of the composer that writes no slot. Some are `@ExplicitGroupsComposable` rather than read-only, and a group
   * around one would change what it answers.
   */
  private fun IrSimpleFunction.isRuntimePropertyRead(): Boolean =
    correspondingPropertySymbol != null && packageFqName() == COMPOSE_RUNTIME_PKG

  /**
   * Whether control can leave [call] other than by completing it: a `return` to a function or block outside it, or a
   * `break`/`continue` of a loop outside it. The post pass declines the same calls ([GROUP_ANCHOR_CALL]).
   */
  private fun leavesEarly(call: IrCall): Boolean {
    val targets = HashSet<IrReturnTargetSymbol>()
    val loops = HashSet<IrLoop>()
    call.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        when (element) {
          is IrFunction -> targets += element.symbol
          is IrReturnableBlock -> targets += element.symbol
          is IrLoop -> loops += element
        }
        element.acceptChildrenVoid(this)
      }
    })
    var leaves = false
    call.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        when (element) {
          is IrReturn -> if (element.returnTargetSymbol !in targets) leaves = true
          is IrBreakContinue -> if (element.loop !in loops) leaves = true
        }
        element.acceptChildrenVoid(this)
      }
    })
    return leaves
  }

  private fun Int.nonZero(): Int = if (this == 0) 1 else this

  /**
   * The call group [expr] runs in, or null when it is no named call: of this body, or of a callee an op-20 expansion
   * converts (named by the callee's own source, as its compiled body is).
   */
  private fun callGroupOf(expr: IrExpression, scope: BodyScope): CallGroup? {
    val call = expr.unwrapImplicit() as? IrCall ?: return null
    return scope.conversion.callGroups[call] ?: scope.conversion.expandedCallGroups[call]
  }

  /**
   * [ops], the push of [expr], bracketed in its call group when it ends in the compiled call (its op-14). A push
   * bracketed already ends in the group's close, so a result that reaches the value ladder twice is bracketed once, and
   * a push the interpreter serves itself (an op-19 or op-36 `remember`) is left alone, as the compiled body then is
   * (the source names only the calls the conversion brackets: [opensEveryCallGroup]).
   */
  private fun callGrouped(expr: IrExpression, ops: List<Int>, scope: BodyScope): List<Int> {
    val group = callGroupOf(expr, scope) ?: return ops
    // The call's own op-14 ends its push; one bracketed already ends in the group's close.
    if (topLevelOps(ops).lastOrNull()?.let { ops[it] } != OP_INVOKE_COMPOSABLE_VALUE) return ops
    val objectKey = scope.stageConst(Const.I(group.objectKey))
    return listOf(OP_LOAD_CONST, objectKey, OP_START_MOVABLE_GROUP, group.key) + ops + OP_END_MOVABLE_GROUP
  }

  /** The indices [ops] starts an op at, walked by [opWidth]; stops at an op it cannot size. */
  private fun topLevelOps(ops: List<Int>): List<Int> {
    val arr = ops.toIntArray()
    val out = ArrayList<Int>()
    var i = 0
    while (i < arr.size) {
      out += i
      val width = opWidth(arr, i)?.takeIf { it > 0 } ?: break
      i += width
    }
    return out
  }

  /** Closes a call's group, opened in [scope]'s stream by its caller; no-op for null. */
  private fun closeCallGroup(group: CallGroup?, scope: BodyScope) {
    if (group != null) scope.ops += OP_END_MOVABLE_GROUP
  }

  /**
   * Runs [emit], which appends the statement [call] to [scope], inside its call group, or [emit] alone when the call
   * has none. The group closes after everything [emit] appended; a refused [emit] leaves nothing.
   */
  private inline fun withCallGroup(call: IrCall, scope: BodyScope, emit: () -> Boolean): Boolean {
    // A pending staged const would take its index after the group's: open no group there (the anchor follows the
    // stream).
    val group = callGroupOf(call, scope)?.takeIf { scope.stagedMark() == 0 } ?: return emit()
    val before = scope.mark()
    scope.ops += OP_LOAD_CONST
    scope.ops += scope.consts.size.also { scope.consts += Const.I(group.objectKey) }
    scope.ops += OP_START_MOVABLE_GROUP
    scope.ops += group.key
    if (!emit()) {
      scope.restore(before)
      return false
    }
    closeCallGroup(group, scope)
    return true
  }

  // ───────────────────────────── collection loops (op 30) + `key(…)` groups (ops 31/32) ─────────────────────

  /**
   * `items.forEach { … }` / `items.forEachIndexed { i, x -> … }` whose body emits composables. Emits
   * `[<receiver push>] [OP_FOREACH, groupKey, bodyNestedConstIdx, itemSlot, indexSlot]`, or false (bail). The
   * `groupKey` is provisional: [realizeLoopGroups] replaces it with [LOOP_GROUP_NONE] when Compose would not
   * materialize the loop's coalescable group, which depends on what the rest of the scope emits.
   *
   * No per-item key is invented: the compiled baseline's unkeyed loop is positional (reordering `[a,b,c]` to `[c,b,a]`
   * leaves every `remember` with its position, see `LoopOpsTest`), and per-item keys would silently change that. Source
   * that wants item identity writes `key(…)`, which [appendKeyGroup] converts.
   *
   * `forEach` is `inline`, so the runtime runs the body in the enclosing frame. It converts in a [childBranchScope],
   * like a conditional arm: shared parameters, a copy of the outer local bindings and the parent's shared [SlotSpace],
   * so loop variables and body-local `val`s cannot collide with outer slots. Loop variables bind to fresh slots the
   * runtime writes before each iteration.
   *
   * Guards: an iterable receiver overload ([FOR_EACH_RECEIVER_FQNS]), a stackable receiver expression, a lambda literal
   * with a block body of the expected arity, no early or non-local `return`, and a body that converts.
   */
  private fun appendForEachLoop(call: IrCall, callee: IrSimpleFunction, scope: BodyScope): Boolean {
    val indexed = callee.name.asString() == FOR_EACH_INDEXED
    // Only the `Iterable` / `Array` overloads, which the runtime's `is Iterable<*>` / `is Array<*>` dispatch iterates.
    val receiverParam = callee.parameters.firstOrNull {
      it.kind == IrParameterKind.ExtensionReceiver || it.kind == IrParameterKind.DispatchReceiver
    } ?: return false
    if (receiverParam.type.classFqName?.asString() !in FOR_EACH_RECEIVER_FQNS) return false
    val calleeParams = callee.sourceValueParams()
    val actionParam = calleeParams.singleOrNull() ?: return false // exactly `action`; the receiver is separate
    val lambda = call.argumentFor(actionParam)?.asContentLambda() ?: return false
    val lambdaParams = lambda.function.sourceValueParams()
    if (lambdaParams.size != if (indexed) 2 else 1) return false
    val bodyStatements = (lambda.function.body as? IrBlockBody)?.statements ?: return false
    // Returns: an early `return@forEach` is a per-iteration `continue` the linear stream cannot express, and a
    // non-local `return` (legal because `forEach` is `inline`) aborts the enclosing composable yet carries the same
    // `Unit` as the implicit tail, so it would be dropped silently. Only a trailing return that targets this lambda is
    // the tail.
    for ((i, st) in bodyStatements.withIndex()) {
      if (st !is IrReturn) continue
      if (i != bodyStatements.lastIndex) return false
      if (st.returnTargetSymbol != lambda.function.symbol) return false
    }
    val receiver = call.receiverArgument()?.unwrapImplicit() ?: return false

    val mark = scope.mark()
    val receiverPush = stackablePushOps(receiver, scope) ?: run {
      scope.restore(mark)
      return false
    }
    // Slot order mirrors the lambda's own parameter order (`forEachIndexed { index, item -> }`), so a reader
    // comparing the op-stream against the source sees the same left-to-right binding.
    val indexSlot = if (indexed) scope.allocSlot() else -1
    val itemSlot = scope.allocSlot()

    val bodyScope = childBranchScope(scope)
    if (indexed) bodyScope.localSlots[lambdaParams[0].symbol] = indexSlot
    bodyScope.localSlots[lambdaParams.last().symbol] = itemSlot
    for (stmt in bodyStatements) {
      if (!appendStatement(stmt, bodyScope)) {
        noteInnerBail(stmt, bodyScope) // else this reports LOOP_UNSUPPORTED for the inner statement's cause
        scope.restore(mark)
        return false
      }
    }
    bodyScope.commitStaged()
    val body = OpStreamModel(bodyScope.ops.toIntArray(), bodyScope.consts, scope.enclosingParams.size)

    // Land the receiver push's staged consts, then emit with the nested body last so the staged indices hold. The
    // ordinal is taken last so a bail above never burns one (see [BodyScope.mark]).
    scope.commitStaged()
    scope.ops += receiverPush
    scope.ops += OP_FOREACH
    // The ordinal is burned whether or not [realizeLoopGroups] later realizes this group, so an edit that changes only
    // realization cannot shift a sibling loop's key.
    val loopKey = loopGroupKey(scope.conversion.nextLoopOrdinal++)
    scope.ops += loopKey
    scope.anchor(GROUP_ANCHOR_LOOP, call.startOffset, call.endOffset, 0, loopKey)
    scope.ops += scope.consts.size.also { scope.consts += Const.Nested(body) }
    scope.ops += itemSlot
    scope.ops += indexSlot
    return true
  }

  /**
   * A plain `for (x in xs) { … }` over an `Iterable` or an `Array`, emitted as op-30 like [appendForEachLoop]: an
   * inlined `forEach` is this loop, and Compose lowers both alike. The frontend's shape is
   * `{ val it = xs.iterator(); while (it.hasNext()) { val x = it.next(); <body> } }`; `xs` is pushed, `x` binds the
   * item slot, and the body converts in the loop's frame. A `return` directly in the body is refused, because the
   * statement grammar would read it as a no-op tail and render every later iteration; `break`/`continue` need no check,
   * since no statement grammar converts them. Anything but an `Iterable` or an object `Array` (an `IntArray`, a
   * `String`) is refused: op-30 iterates nothing else.
   */
  private fun appendForLoop(block: IrBlock, scope: BodyScope): Boolean {
    val iteratorVar = block.statements.getOrNull(0) as? IrVariable ?: return false
    val loop = block.statements.getOrNull(1) as? IrWhileLoop ?: return false
    if (block.statements.size != 2) return false
    val iteratorCall = iteratorVar.initializer?.unwrapImplicit() as? IrCall ?: return false
    if (iteratorCall.symbol.owner.name.asString() != "iterator") return false
    val collection = iteratorCall.dispatchReceiver?.unwrapImplicit() ?: return false
    if (!isIterableOrObjectArray(collection.type)) return false
    val body = loop.body as? IrBlock ?: return false
    val itemVar = body.statements.firstOrNull() as? IrVariable ?: return false
    val next = itemVar.initializer?.unwrapImplicit() as? IrCall ?: return false
    if (next.symbol.owner.name.asString() != "next") return false
    val bodyStatements = body.statements.drop(1).flatMap { st ->
      if (st is IrBlock && st.origin == null && st !is IrReturnableBlock) st.statements else listOf(st)
    }
    if (bodyStatements.any { it is IrReturn }) return false

    val mark = scope.mark()
    val receiverPush = stackablePushOps(collection, scope) ?: run {
      scope.restore(mark)
      return false
    }
    val itemSlot = scope.allocSlot()
    val bodyScope = childBranchScope(scope)
    bodyScope.localSlots[itemVar.symbol] = itemSlot
    for (stmt in bodyStatements) {
      if (!appendStatement(stmt, bodyScope)) {
        noteInnerBail(stmt, bodyScope)
        scope.restore(mark)
        return false
      }
    }
    bodyScope.commitStaged()
    val loopBody = OpStreamModel(bodyScope.ops.toIntArray(), bodyScope.consts, scope.enclosingParams.size)
    scope.commitStaged()
    scope.ops += receiverPush
    scope.ops += OP_FOREACH
    // Compose wraps the `for`'s block but keys it by the `while` inside, which carries the statement's offsets.
    val loopKey = loopGroupKey(scope.conversion.nextLoopOrdinal++)
    scope.ops += loopKey
    scope.anchor(GROUP_ANCHOR_LOOP, loop.startOffset, loop.endOffset, 0, loopKey)
    scope.ops += scope.consts.size.also { scope.consts += Const.Nested(loopBody) }
    scope.ops += itemSlot
    scope.ops += -1
    return true
  }

  /** Whether [type] is an `Iterable` (through its supertypes) or an object `Array`: what op-30 iterates. */
  private fun isIterableOrObjectArray(type: IrType): Boolean {
    val cls = type.classOrNull?.owner ?: return false
    if (cls.fqNameWhenAvailable?.asString() == "kotlin.Array") return true
    val seen = HashSet<IrClass>()
    fun reaches(c: IrClass): Boolean {
      if (!seen.add(c)) return false
      if (c.fqNameWhenAvailable?.asString() == "kotlin.collections.Iterable") return true
      return c.superTypes.any { st -> st.classOrNull?.owner?.let(::reaches) == true }
    }
    return runCatching { reaches(cls) }.getOrDefault(false)
  }

  /**
   * `repeat(n) { i -> … }` whose body emits composables. Emits
   * `[<count push>] [OP_REPEAT, groupKey, bodyNestedConstIdx, indexSlot]`, or false (bail).
   *
   * `kotlin.repeat` is `for (index in 0 until times) action(index)`: the same inline lambda, enclosing-frame scoping,
   * coalescable enclosing group and lack of a per-iteration group as [appendForEachLoop], with a count instead of a
   * collection (so no item slot). The two share [realizeLoopGroups], [loopGroupKey]'s ordinal space and the runtime's
   * group contract, so the group decision cannot diverge between loop kinds. `times` may be any stackable value
   * ([stackablePushOps]); a negative count iterates zero times, as `repeat` itself does.
   *
   * Guards, as in [appendForEachLoop]: no receivers and the stdlib's two parameters (so an app-local `repeat` is never
   * mistaken for it), a lambda literal with a block body and one parameter, no early or non-local `return`, and a body
   * that converts.
   */
  private fun appendRepeatLoop(call: IrCall, callee: IrSimpleFunction, scope: BodyScope): Boolean {
    // `kotlin.repeat` is a top-level two-parameter function with no receiver; anything else is not what op-49 models.
    if (callee.parameters.any {
        it.kind == IrParameterKind.ExtensionReceiver ||
          it.kind == IrParameterKind.DispatchReceiver ||
          it.kind == IrParameterKind.Context
      }
    ) {
      return false
    }
    // op-49 is a statement encoding and drops the call's value, so only a Unit-returning `repeat` is admitted.
    if (callee.returnType.classFqName?.asString() != UNIT_FQN) return false
    val calleeParams = callee.sourceValueParams()
    if (calleeParams.size != 2) return false
    val timesParam = calleeParams[0]
    val actionParam = calleeParams[1]
    if (timesParam.type.classFqName?.asString() != INT_FQN) return false
    val lambda = call.argumentFor(actionParam)?.asContentLambda() ?: return false
    val lambdaParams = lambda.function.sourceValueParams()
    if (lambdaParams.size != 1) return false
    // The loop-variable type: unlike op-30, which binds an existing element, op-49 synthesizes a boxed `Int`, so an
    // action taking another type would read an `Int` as something else instead of being rejected.
    if (lambdaParams[0].type.classFqName?.asString() != INT_FQN) return false
    val bodyStatements = (lambda.function.body as? IrBlockBody)?.statements ?: return false
    // Returns, as in [appendForEachLoop]: only a trailing return that targets this lambda is the implicit tail.
    for ((i, st) in bodyStatements.withIndex()) {
      if (st !is IrReturn) continue
      if (i != bodyStatements.lastIndex) return false
      if (st.returnTargetSymbol != lambda.function.symbol) return false
    }
    val times = call.argumentFor(timesParam)?.unwrapImplicit() ?: return false

    val mark = scope.mark()
    val countPush = stackablePushOps(times, scope) ?: run {
      scope.restore(mark)
      return false
    }
    val indexSlot = scope.allocSlot()

    val bodyScope = childBranchScope(scope)
    bodyScope.localSlots[lambdaParams[0].symbol] = indexSlot
    for (stmt in bodyStatements) {
      if (!appendStatement(stmt, bodyScope)) {
        noteInnerBail(stmt, bodyScope) // else this reports LOOP_UNSUPPORTED for the inner statement's cause
        scope.restore(mark)
        return false
      }
    }
    bodyScope.commitStaged()
    val body = OpStreamModel(bodyScope.ops.toIntArray(), bodyScope.consts, scope.enclosingParams.size)

    // Emission order as in [appendForEachLoop]: staged consts first, nested body last, ordinal last. The ordinal space
    // is shared with op-30, so sibling `repeat` and `forEach` loops never mint the same key.
    scope.commitStaged()
    scope.ops += countPush
    scope.ops += OP_REPEAT
    val loopKey = loopGroupKey(scope.conversion.nextLoopOrdinal++)
    scope.ops += loopKey
    scope.anchor(GROUP_ANCHOR_LOOP, call.startOffset, call.endOffset, 0, loopKey)
    scope.ops += scope.consts.size.also { scope.consts += Const.Nested(body) }
    scope.ops += indexSlot
    return true
  }

  /**
   * The loop group key for [ordinal], `"HotSwanLoop|<ordinal>".hashCode()`, nudged off [LOOP_GROUP_NONE] on the
   * improbable collision that would make a realized group read as an unrealized one.
   */
  private fun loopGroupKey(ordinal: Int): Int =
    (HOTSWAN_LOOP_KEY_PREFIX + ordinal).hashCode().let { if (it == LOOP_GROUP_NONE) it + 1 else it }

  // ───────────────────────────── the loop group is coalescable, as Compose's is ─────────────────────────────

  /**
   * Decides, per [OP_FOREACH]/[OP_REPEAT] site, whether Compose would materialize the loop's enclosing group, and
   * writes [LOOP_GROUP_NONE] into the `groupKey` operand where it would not.
   *
   * Compose marks a loop's wrapping group coalescable (`asCoalescableGroup` in `ComposableFunctionBodyTransformer`): it
   * appears only if something that touches the slot table follows the loop inside the same group (another composable
   * call, a bare `remember`, a value composable, or another group). Slots written inside the loop body do not count.
   * `ComposeSlotShapeOracleTest` pins this over nine positional shapes. An extra group would re-identify the loop's
   * whole subtree and reset every `remember` in the body on each reload, which `SlotKeyDiffer` does not catch because
   * it ignores the group dimension.
   *
   * A post-pass because the decision depends on what the rest of the scope emits, and reading the finished stream
   * counts what was actually produced (a statement that converts to nothing counts as nothing).
   *
   * [siblingFollows] is what follows this stream inside its enclosing group, threaded into nested streams:
   *  * an [OP_IF] arm gets `false`: the arm is its own replace group;
   *  * a bare content stream (op 6/18/37/38/39/40) gets `true`, a wrapped one `false` (see below);
   *  * a plain-lambda stream gets `false`: it is not composed, so it writes into no group;
   *  * an [OP_INVOKE_INLINE_COMPOSABLE] expansion inherits the call site's answer, since op-20 splices the callee body
   *    into this group;
   *  * a loop body gets `true`, a deliberate over-approximation: the body repeats, so iteration n's tail is followed by
   *    iteration n+1's head, and a loop nested directly in a loop keeps its group.
   *
   * A bare content stream opens no Compose group of its own: compiled content is a `ComposableLambdaImpl` whose
   * `invoke` opens a restart group, but the interpreter hands the callee a raw `(Composer, Int) -> Unit`. Its ops are
   * therefore direct children of the callee's group, which the producer cannot see and which may emit siblings after
   * `content()`, so the answer is `true` (a wrong `false` loses the callee's trailing sibling group). Under
   * [ConversionState.wrapContent] (the default) every content its callee does not inline is built as a
   * `ComposableLambdaImpl` ([OP_CONTENT_LAMBDA_KEY]), whose group ends right after the content's ops, so it gets
   * `false`, the compiled shape. A content stays bare (and `true`) where its callee inlines it, which matches Compose
   * (it realizes a loop group in inline content unconditionally), or under the kill switch. Top-level bodies keep
   * `siblingFollows = false`: the adapter puts the compiled baseline and the interpreted body in the same restart
   * group, where the nine-shape rule applies.
   *
   * An op the walker cannot size leaves the whole stream unchanged (every group realized), so a drift between this
   * width table and the runtime's can only cost the fix, never correctness
   * (`OpStreamProducerLoopGroupRealizationTest`).
   */
  private fun realizeLoopGroups(model: OpStreamModel, siblingFollows: Boolean): OpStreamModel {
    val ops = model.ops.copyOf()
    val nestedFollows = HashMap<Int, Boolean>()
    // The `tracked` operand of each [OP_CONTENT_LAMBDA_KEY] right before the op being walked, one per lambda it builds:
    // a keyed content runs in its own lambda group, as compiled content does, so only what follows inside its own
    // stream is a sibling there. A bare marker's lambda runs in the callee's group.
    val markers = ArrayList<Int>()
    var i = 0
    while (i < ops.size) {
      val width = opWidth(ops, i)
      if (width == null || width <= 0 || i + width > ops.size) return model // undecodable: leave as emitted
      val keyedHere = markers.toList()
      if (ops[i] == OP_CONTENT_LAMBDA_KEY) markers += ops[i + 2] else markers.clear()
      fun keyed(built: Int) = keyedHere.getOrNull(built).let { it != null && it != CONTENT_LAMBDA_BARE }
      when (ops[i]) {
        // op-30 and op-49 are the same decision; the group key and nested body sit at the same offsets in both.
        OP_FOREACH, OP_REPEAT -> {
          if (!(siblingFollows || slotTouchFollows(ops, i + width))) ops[i + 1] = LOOP_GROUP_NONE
          nestedFollows[ops[i + 2]] = true // the body repeats (see the KDoc)
        }
        OP_IF -> {
          nestedFollows[ops[i + 2]] = false
          nestedFollows[ops[i + 4]] = false
        }
        // A bare content stream runs directly in the callee's group, a wrapped one in its own. The nested const index
        // is operand 2 for all five single-slot shapes (`[op, id, nestedConstIdx(, capCount)]`).
        OP_INVOKE_COMPOSABLE_CONTENT, OP_INVOKE_COMPOSABLE_CONTENT_SCOPED,
        OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED, OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED,
        OP_INVOKE_COMPOSABLE_CONTENT_SCOPED2,
        -> nestedFollows[ops[i + 2]] = !keyed(0)
        // op-37 is op-6 n-wide (`[37, id, n, (arity, nestedConstIdx) * n]`); an omitted defaulted slot carries -1, has
        // no stream to mark and takes no key op.
        OP_INVOKE_COMPOSABLE_MULTI_CONTENT -> {
          var built = 0
          for (k in 0 until ops[i + 2]) {
            val ci = ops[i + 4 + 2 * k]
            if (ci >= 0) nestedFollows[ci] = !keyed(built++)
          }
        }
        OP_INVOKE_INLINE_COMPOSABLE ->
          nestedFollows[ops[i + 1]] = siblingFollows || slotTouchFollows(ops, i + width)
        // Value conditionals open no group and run in this frame, so their arms are spliced in right here.
        OP_IF_VALUE -> {
          val follows = siblingFollows || slotTouchFollows(ops, i + width)
          nestedFollows[ops[i + 1]] = follows
          nestedFollows[ops[i + 2]] = follows
        }
        OP_ELVIS -> nestedFollows[ops[i + 1]] = siblingFollows || slotTouchFollows(ops, i + width)
      }
      i += width
    }
    return OpStreamModel(
      ops,
      model.consts.mapIndexed { idx, c ->
        if (c is Const.Nested) Const.Nested(realizeLoopGroups(c.stream, nestedFollows[idx] == true)) else c
      },
      model.valueParamCount,
    )
  }

  /**
   * Whether anything from [from] onward touches the enclosing group's slot table before that group closes. A group open
   * counts (a nested group is itself an entry a length change would displace). A group close this scan did not open
   * ends the search: what follows belongs to an outer group. An op with no known width counts as touching, so an
   * encoding drift keeps a group rather than dropping a needed one.
   */
  private fun slotTouchFollows(ops: IntArray, from: Int): Boolean {
    var i = from
    while (i < ops.size) {
      val op = ops[i]
      if (op == OP_END_REPLACE_GROUP_CODE || op == OP_END_MOVABLE_GROUP) return false
      if (op in SLOT_TABLE_TOUCHING_OPS) return true
      // A cached local lambda is `rememberComposableLambda`'s slot; an uncached one is a static and writes nothing.
      if (op == OP_MAKE_COMPOSABLE_LAMBDA && ops.getOrNull(i + 3) == 1) return true
      val width = opWidth(ops, i) ?: return true
      if (width <= 0) return true
      i += width
    }
    return false
  }

  /**
   * Keys each group by what it holds, and anchors only a group the model knows exactly.
   *
   * Re-entering a group is safe only if the body reading its slots expects the layout the writing body left. Compose's
   * key moves with every edit inside the group, but an ordinal key does not: an edit that adds a `remember` to an arm
   * would re-enter it with every later slot one off, and after a revert compiled code would read the interpreter's
   * values (a native crash, see `FirstSwitchGroupKeyTest`). So each keyed group's key mixes its ordinal key with its
   * own-slot layout ([frameLayout]): unchanged by an edit that leaves the layout alone (a label, an added `Text`, which
   * opens its own group), changed otherwise, so the group is re-created as Compose would.
   *
   * The compiled body takes an anchored key, so an anchor claims the compiled group's layout is the model's. That holds
   * only where every own slot is modelled one to one ([Layout.exact]); any other anchor is dropped, and that compiled
   * group keeps Compose's key and is re-created on the first switch.
   *
   * Returns the re-keyed model and, per [groupKeyId], the new key and whether it may be anchored; null for a stream
   * this pass cannot walk, which then keeps its ordinal keys and anchors nothing.
   */
  private fun keyGroupsByLayout(model: OpStreamModel, conversion: ConversionState): Rekeyed? {
    val keys = HashMap<Long, GroupKey>()
    // An inline wrapper's key is salted whenever it exists: a wrapper keyed by its ordinal alone would be re-entered
    // under a moved layout, which is the misread it is there to stop. Every other key only under its own switch.
    val salted = rekeyFrames(
      model, conversion.callerSlotCallees, keys, all = conversion.keysByLayout(), conversion.inlineBases, conversion.callGroupKeys,
    ) ?: return null
    return Rekeyed(salted, keys)
  }

  private class Rekeyed(val model: OpStreamModel, val keys: Map<Long, GroupKey>)

  private class GroupKey(val key: Int, val exact: Boolean)

  private fun groupKeyId(kind: Int, key: Int): Long = (kind.toLong() shl 32) or (key.toLong() and 0xffffffffL)

  /** [keyGroupsByLayout] over [model] and every stream nested in it. */
  private fun rekeyFrames(
    model: OpStreamModel,
    callees: Set<Int>,
    keys: HashMap<Long, GroupKey>,
    all: Boolean,
    inlineBases: Map<Int, Int>,
    callKeys: Set<Int>,
  ): OpStreamModel? {
    val ops = model.ops.copyOf()
    fun nested(ci: Int): OpStreamModel? = (model.consts.getOrNull(ci) as? Const.Nested)?.stream
    fun rekey(kind: Int, at: Int, layout: Layout) {
      if (!all && kind != GROUP_ANCHOR_INLINE) return
      val ordinal = ops[at]
      val base = if (kind == GROUP_ANCHOR_INLINE) inlineBases[ordinal] ?: ordinal else ordinal
      var key = 31 * base + layout.sig.hashCode()
      // Off 0 for every kind: 0 is a loop's "no group" and the runtime's placeholder lambda key, which no group may
      // use.
      if (key == 0) key++
      ops[at] = key
      keys[groupKeyId(kind, ordinal)] = GroupKey(key, layout.exact)
    }
    val markers = ArrayList<Int>() // the op-54s right before the op being walked
    var i = 0
    while (i < ops.size) {
      val width = opWidth(ops, i)?.takeIf { it > 0 && i + it <= ops.size } ?: return null
      when (ops[i]) {
        OP_IF -> {
          rekey(GROUP_ANCHOR_ARM, i + 1, layoutOf(nested(ops[i + 2]) ?: return null, callees))
          rekey(GROUP_ANCHOR_ARM, i + 3, layoutOf(nested(ops[i + 4]) ?: return null, callees))
        }
        OP_FOREACH, OP_REPEAT -> if (ops[i + 1] != LOOP_GROUP_NONE) {
          rekey(GROUP_ANCHOR_LOOP, i + 1, layoutOf(nested(ops[i + 2]) ?: return null, callees))
        }
        // A call group keeps its name: its slots are the compiled callee's, on both bodies.
        OP_START_MOVABLE_GROUP -> if (ops[i + 1] !in callKeys) {
          val end = movableGroupEnd(ops, i) ?: return null
          rekey(GROUP_ANCHOR_MOVABLE, i + 1, Layout().also { frameLayout(model, i + width, end, callees, it) })
        }
        // The producer opens a standalone replace group only around an inline callee's content.
        OP_START_REPLACE_GROUP_CODE -> {
          val end = replaceGroupEnd(ops, i) ?: return null
          rekey(GROUP_ANCHOR_INLINE, i + 1, Layout().also { frameLayout(model, i + width, end, callees, it) })
        }
        OP_MAKE_COMPOSABLE_LAMBDA ->
          rekey(GROUP_ANCHOR_LAMBDA, i + 4, layoutOf(nested(ops[i + 1]) ?: return null, callees))
        OP_CONTENT_LAMBDA_KEY -> {}
        else -> if (markers.isNotEmpty()) {
          val built = contentsBuiltAt(ops, i)
          if (built.size != markers.size) return null
          for ((k, m) in markers.withIndex()) {
            if (ops[m + 2] == CONTENT_LAMBDA_BARE) continue
            rekey(GROUP_ANCHOR_LAMBDA, m + 1, layoutOf(nested(built[k]) ?: return null, callees))
          }
        }
      }
      if (ops[i] == OP_CONTENT_LAMBDA_KEY) markers += i else markers.clear()
      i += width
    }
    val consts = model.consts.map { c ->
      if (c is Const.Nested) Const.Nested(rekeyFrames(c.stream, callees, keys, all, inlineBases, callKeys) ?: return null) else c
    }
    return OpStreamModel(ops, consts, model.valueParamCount)
  }

  /** The const indices of the content streams the op at [i] builds, in its content order; empty for any other op. */
  private fun contentsBuiltAt(ops: IntArray, i: Int): List<Int> = when (ops[i]) {
    OP_INVOKE_COMPOSABLE_CONTENT, OP_INVOKE_COMPOSABLE_CONTENT_SCOPED,
    OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED, OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED,
    OP_INVOKE_COMPOSABLE_CONTENT_SCOPED2,
    -> listOf(ops[i + 2])
    OP_INVOKE_COMPOSABLE_MULTI_CONTENT -> (0 until ops[i + 2]).map { k -> ops[i + 4 + 2 * k] }.filter { it >= 0 }
    else -> emptyList()
  }

  /** The index of the op-28 closing the op-27 opened at [start], or null when the stream never does. */
  private fun replaceGroupEnd(ops: IntArray, start: Int): Int? {
    var depth = 0
    var i = start
    while (i < ops.size) {
      when (ops[i]) {
        OP_START_REPLACE_GROUP_CODE -> depth++
        OP_END_REPLACE_GROUP_CODE -> if (--depth == 0) return i
      }
      i += opWidth(ops, i)?.takeIf { it > 0 } ?: return null
    }
    return null
  }

  /** The index of the [OP_END_MOVABLE_GROUP] closing the one opened at [start], or null when the stream never does. */
  private fun movableGroupEnd(ops: IntArray, start: Int): Int? {
    var depth = 0
    var i = start
    while (i < ops.size) {
      when (ops[i]) {
        OP_START_MOVABLE_GROUP -> depth++
        OP_END_MOVABLE_GROUP -> if (--depth == 0) return i
      }
      i += opWidth(ops, i)?.takeIf { it > 0 } ?: return null
    }
    return null
  }

  /**
   * One frame's own-slot layout: [sig] in the order its body writes, and whether the producer's model of each entry is
   * the compiled body's one to one ([exact]).
   */
  private class Layout {
    val sig = ArrayList<Int>()
    var exact = true
  }

  private fun layoutOf(stream: OpStreamModel, callees: Set<Int>): Layout =
    Layout().also { frameLayout(stream, 0, stream.ops.size, callees, it) }

  /**
   * Appends to [out] what `[from, to)` of [stream]'s ops write into the group they run in. A child group (an arm, a
   * grouped loop, a `key()`, a content or a local lambda's body, a restartable callee) is an entry the reconciler
   * matches by key, so it adds nothing; everything else that takes a slot does:
   *  - a `remember` one value; a keyed one is marked, and inexact: the interpreter keeps one holder slot where Compose
   *    writes one `changed` per key and the cache;
   *  - a memoization slot ([OP_MEMO_SLOTS]) and a cached local lambda ([OP_MAKE_COMPOSABLE_LAMBDA]), one each;
   *  - a call to a callee that writes into its caller's group: every value composable, and each unit callee the
   *    conversion recorded ([mayWriteCallerSlots]), by its id, since the callee decides what it writes;
   *  - what runs in this same frame: an op-20 expansion, the arms of a value conditional, an ungrouped loop's body,
   *    bracketed so a move between them shows. The first two are exact only while empty: compiled, the callee opens
   *    its own group, and Compose groups a conditional arm that writes. An ungrouped loop is Compose's own decision,
   *    mirrored by [realizeLoopGroups].
   * An op this cannot size ends the walk inexact.
   */
  private fun frameLayout(stream: OpStreamModel, from: Int, to: Int, callees: Set<Int>, out: Layout) {
    val ops = stream.ops
    fun inFrame(ci: Int, open: Int, exactOnlyEmpty: Boolean) {
      val body = (stream.consts.getOrNull(ci) as? Const.Nested)?.stream
      if (body == null) {
        out.exact = false
        out.sig += LAYOUT_UNKNOWN
        return
      }
      val inner = layoutOf(body, callees)
      out.sig += open
      out.sig += inner.sig
      out.sig += LAYOUT_CLOSE
      if (!inner.exact || (exactOnlyEmpty && inner.sig.isNotEmpty())) out.exact = false
    }
    var childGroups = 0 // `key()` groups open inside this span: their bodies are child frames
    var i = from
    while (i < to) {
      val width = opWidth(ops, i)?.takeIf { it > 0 }
      if (width == null) {
        out.exact = false
        out.sig += LAYOUT_UNKNOWN
        return
      }
      val op = ops[i]
      if (op == OP_START_MOVABLE_GROUP || op == OP_START_REPLACE_GROUP_CODE) childGroups++
      if (op == OP_END_MOVABLE_GROUP || op == OP_END_REPLACE_GROUP_CODE) childGroups--
      if (childGroups == 0 && op != OP_END_MOVABLE_GROUP && op != OP_END_REPLACE_GROUP_CODE) {
        when (op) {
          OP_REMEMBER_STATE, OP_REMEMBER_STATE_CONST, OP_REMEMBER_VALUE_SLOT -> out.sig += LAYOUT_VALUE
          OP_REMEMBER_KEYED_VALUE_SLOT -> {
            out.sig += LAYOUT_KEYED_VALUE
            out.exact = false
          }
          OP_MEMO_SLOTS -> for (k in 0 until ops[i + 1]) {
            out.sig += if (ops[i + 2 + k] == MEMO_SLOT_CACHE_COMPOSABLE) LAYOUT_COMPOSABLE_CACHE else LAYOUT_CHANGED
          }
          OP_MAKE_COMPOSABLE_LAMBDA -> if (ops[i + 3] == 1) out.sig += LAYOUT_COMPOSABLE_CACHE
          OP_INVOKE_COMPOSABLE_VALUE -> {
            out.sig += LAYOUT_CALL
            out.sig += ops[i + 1]
          }
          OP_INVOKE_COMPOSABLE, OP_INVOKE_COMPOSABLE_STACK, OP_INVOKE_COMPOSABLE_CONTENT,
          OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED,
          OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED, OP_INVOKE_COMPOSABLE_CONTENT_SCOPED2,
          OP_INVOKE_COMPOSABLE_MULTI_CONTENT,
          -> if (ops[i + 1] in callees) {
            out.sig += LAYOUT_CALL
            out.sig += ops[i + 1]
          }
          OP_INVOKE_INLINE_COMPOSABLE -> inFrame(ops[i + 1], LAYOUT_INLINE, exactOnlyEmpty = true)
          OP_IF_VALUE -> {
            inFrame(ops[i + 1], LAYOUT_VALUE_ARM, exactOnlyEmpty = true)
            inFrame(ops[i + 2], LAYOUT_VALUE_ARM, exactOnlyEmpty = true)
          }
          OP_ELVIS -> inFrame(ops[i + 1], LAYOUT_VALUE_ARM, exactOnlyEmpty = true)
          OP_FOREACH, OP_REPEAT -> if (ops[i + 1] == LOOP_GROUP_NONE) inFrame(ops[i + 2], LAYOUT_LOOP, exactOnlyEmpty = false)
        }
      }
      i += width
    }
  }

  /**
   * Whether a call to [callee] may write into the caller's group, so a frame's layout must name it. Compose gives a
   * restartable composable its own restart group and calls anything else in place: an inline one (spliced in), a value
   * one, a `@NonRestartableComposable` or `@ExplicitGroupsComposable` one (`rememberScrollState` writes its `changed`
   * and cache into the caller's group). An open or overriding callee counts too: which body runs is decided at run
   * time.
   */
  private fun mayWriteCallerSlots(callee: IrSimpleFunction): Boolean =
    callee.isInline ||
      // Compose restarts no local function (`shouldBeRestartable` refuses `isLocal`), so it writes in its caller's
      // group.
      callee.visibility == DescriptorVisibilities.LOCAL ||
      callee.returnType.classFqName?.asString() != UNIT_FQN ||
      callee.modality != Modality.FINAL ||
      callee.overriddenSymbols.isNotEmpty() ||
      callee.annotationsCompat.any { it.type.classFqName?.asString() in GROUPLESS_COMPOSABLE_ANNOTATIONS }

  /**
   * Numbers each content stream's own captures past the captures its ancestors hold. The runtime runs captured content
   * with `params + caps`, where `params` is the invoking frame's whole array, so a stream under a capturing ancestor
   * finds that ancestor's captures ahead of its own; [BodyScope.captureParamIndex] cannot account for them because an
   * ancestor's capture count is final only after its whole body converted. This pass runs over the finished tree and
   * moves each such load up by the captures ahead of it; a tree without nested captures comes back unchanged.
   *
   * Frames: a content stream (op 6/18/37/38/39/40) inherits the invoking frame's parameters; an op-20 inline body and a
   * lambda body (op 42/46/47) start fresh; a branch arm or loop body (op 22/26/29/30/49) shares the enclosing frame.
   * Null (refuse the body) when an op cannot be sized or a nested stream is reached through no known op.
   */
  private fun rebaseCaptures(model: OpStreamModel): OpStreamModel? =
    rebaseFrame(model, base = model.valueParamCount, caps = 0, ahead = 0, owner = true)

  /**
   * [model] runs in a frame whose own captures the producer numbered `[base, base + caps)` and whose params hold
   * [ahead] ancestor captures before them. [owner] is false for a branch arm or loop body, which shares the frame
   * of the stream it sits in and keeps that stream's count.
   */
  private fun rebaseFrame(model: OpStreamModel, base: Int, caps: Int, ahead: Int, owner: Boolean): OpStreamModel? {
    val ops = model.ops.copyOf()
    var moved = false
    // Per nested const index: `[base, caps, ahead, owner]` of the frame its stream runs in.
    val frames = HashMap<Int, IntArray>()
    fun sameFrame(ci: Int) {
      frames[ci] = intArrayOf(base, caps, ahead, 0)
    }
    fun content(ci: Int, binders: Int, ownCaps: Int) {
      frames[ci] = intArrayOf(binders + base, ownCaps, ahead + caps, 1)
    }
    fun fresh(ci: Int, params: Int, ownCaps: Int) {
      frames[ci] = intArrayOf(params, ownCaps, 0, 1)
    }
    var i = 0
    while (i < ops.size) {
      val width = opWidth(ops, i) ?: return null
      if (width <= 0 || i + width > ops.size) return null
      when (ops[i]) {
        OP_LOAD_PARAM -> if (ahead > 0 && ops[i + 1] >= base && ops[i + 1] < base + caps) {
          ops[i + 1] += ahead
          moved = true
        }
        OP_IF -> {
          sameFrame(ops[i + 2])
          sameFrame(ops[i + 4])
        }
        OP_IF_VALUE -> {
          sameFrame(ops[i + 1])
          sameFrame(ops[i + 2])
        }
        OP_ELVIS -> sameFrame(ops[i + 1])
        OP_FOREACH, OP_REPEAT -> sameFrame(ops[i + 2])
        OP_INVOKE_COMPOSABLE_CONTENT -> content(ops[i + 2], binders = 0, ownCaps = 0)
        OP_INVOKE_COMPOSABLE_CONTENT_SCOPED -> content(ops[i + 2], binders = 1, ownCaps = 0)
        OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED -> content(ops[i + 2], binders = 0, ownCaps = ops[i + 3])
        // op-53's body closes over the declaring frame's params, then its own captures: op-38's layout.
        OP_MAKE_COMPOSABLE_LAMBDA -> content(ops[i + 1], binders = 0, ownCaps = ops[i + 2])
        OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED -> content(ops[i + 2], binders = 1, ownCaps = ops[i + 3])
        OP_INVOKE_COMPOSABLE_CONTENT_SCOPED2 -> content(ops[i + 2], binders = 2, ownCaps = ops[i + 3])
        // `[37, id, n, (arity, nestedConstIdx) * n]`: arity 1 prepends the scope; an omitted slot carries -1.
        OP_INVOKE_COMPOSABLE_MULTI_CONTENT -> for (k in 0 until ops[i + 2]) {
          val ci = ops[i + 4 + 2 * k]
          if (ci >= 0) content(ci, binders = if (ops[i + 3 + 2 * k] == 1) 1 else 0, ownCaps = 0)
        }
        OP_INVOKE_INLINE_COMPOSABLE -> fresh(ops[i + 1], params = ops[i + 2], ownCaps = 0)
        OP_PUSH_SUSPEND_LAMBDA, OP_PUSH_PLAIN_LAMBDA_N -> fresh(ops[i + 1], params = ops[i + 2], ownCaps = ops[i + 3])
        OP_PUSH_PLAIN_LAMBDA0 -> fresh(ops[i + 1], params = 0, ownCaps = ops[i + 2])
      }
      i += width
    }
    var nestedMoved = false
    val consts = model.consts.mapIndexed { idx, c ->
      if (c !is Const.Nested) return@mapIndexed c
      val f = frames[idx] ?: return null
      val rebased = rebaseFrame(c.stream, base = f[0], caps = f[1], ahead = f[2], owner = f[3] == 1) ?: return null
      if (rebased !== c.stream) nestedMoved = true
      if (rebased === c.stream) c else Const.Nested(rebased)
    }
    // A frame owner with captures of its own states the ancestors' captures ahead of them in its count, whether its
    // loads sit in its own ops or only in its arms. An arm keeps the convention it was emitted with (the enclosing
    // params only).
    val count = if (owner && ahead > 0 && caps > 0) model.valueParamCount + ahead else model.valueParamCount
    if (!moved && !nestedMoved && count == model.valueParamCount) return model
    return OpStreamModel(ops, consts, count)
  }

  /**
   * `OP_START_REPLACE_GROUP` / `OP_END_REPLACE_GROUP`: emitted standalone only as the wrapper around an inline callee's
   * content; op-29 opens and closes its arms itself.
   */
  private const val OP_START_REPLACE_GROUP_CODE: Int = 27
  private const val OP_END_REPLACE_GROUP_CODE: Int = 28

  /**
   * The ops that write into, or add a keyed child to, the group they run in: their presence after a loop is what makes
   * Compose materialize the loop's coalescable group.
   *  * the `remember` family (1/5/17/34/36) and [OP_MEMO_SLOTS]: a bare slot in the enclosing group;
   *  * every composable invoke (4/6/9/14/18/20/33/37/38/39/40/52): the callee's own group is a child entry here, and a
   *    value composable (14) also writes its slots straight into this group; op-52's lambda invoke opens its restart
   *    group here as op-33's does;
   *  * a cached op-53 (`rememberComposableLambda`'s slot), special-cased in [slotTouchFollows] because only an operand
   *    tells it from the uncached form, which writes nothing;
   *  * every group open (27/29/30/31), including another loop, so of two sibling loops the first gets a group.
   * Ops 2/3 (`OP_EMIT`/`OP_INVOKE_EMIT`) are never produced but count as touching, so a hand-written stream keeps its
   * group. Deliberately absent, being group- and slot-neutral: `OP_CONSUME_COMPOSITION_LOCAL` (10), the plain
   * call/getter/setter ops (11/13/43), the value-stack and local ops, and the lambda pushes (19/42/46/47), whose
   * memoization slots are paid by a separate [OP_MEMO_SLOTS].
   *
   * Bare numbers are opcodes without a constant here: 2 = OP_EMIT, 3 = OP_INVOKE_EMIT, 5 = OP_REMEMBER_VALUE,
   * 27 = OP_START_REPLACE_GROUP. They are not annotated inline because a block comment inside a value-argument list
   * crashes ktlint's formatter.
   */
  private val SLOT_TABLE_TOUCHING_OPS: Set<Int> = setOf(
    OP_REMEMBER_STATE, 5, OP_REMEMBER_STATE_CONST,
    OP_REMEMBER_VALUE_SLOT, OP_REMEMBER_KEYED_VALUE_SLOT, OP_MEMO_SLOTS,
    OP_INVOKE_COMPOSABLE, OP_INVOKE_COMPOSABLE_CONTENT, OP_INVOKE_COMPOSABLE_STACK,
    OP_INVOKE_COMPOSABLE_VALUE, OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, OP_INVOKE_INLINE_COMPOSABLE,
    OP_INVOKE_PARAM_CONTENT, OP_INVOKE_CONTENT_VALUE, OP_INVOKE_COMPOSABLE_MULTI_CONTENT,
    OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED,
    OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED, OP_INVOKE_COMPOSABLE_CONTENT_SCOPED2,
    27, OP_IF, OP_FOREACH, OP_REPEAT, OP_START_MOVABLE_GROUP,
    2, 3,
  )

  /**
   * Total ints one op occupies including its opcode, or null when the opcode is unknown to this build. A copy of the
   * operand widths (the runtime's `execOps` is the authority), needed because [realizeLoopGroups] walks streams the
   * producer only writes; `OpStreamProducerLoopGroupRealizationTest` checks it against the oracle's mirror. Each
   * variable-width op reads its count from the stream, so a truncated stream returns null rather than reading past the
   * end.
   */
  internal fun opWidth(ops: IntArray, i: Int): Int? = when (ops[i]) {
    OP_POP, OP_RETURN_VALUE, OP_PUSH_DEFAULT_OMITTED, OP_NOT, OP_CMP_EQ, OP_CMP_NE, OP_PUSH_NULL,
    OP_END_REPLACE_GROUP_CODE, OP_END_MOVABLE_GROUP, OP_RETURN,
    -> 1

    OP_REMEMBER_STATE, 2, 5, OP_LOAD_CONST, OP_LOAD_PARAM,
    OP_CONSUME_COMPOSITION_LOCAL, OP_INVOKE_GETTER, OP_STORE_LOCAL, OP_LOAD_LOCAL,
    OP_REMEMBER_STATE_CONST, OP_ELVIS, 27, OP_START_MOVABLE_GROUP,
    OP_INVOKE_PARAM_CONTENT, OP_REMEMBER_VALUE_SLOT, OP_BUILD_LIST, OP_BUILD_SET, OP_INVOKE_SETTER,
    OP_INVOKE_FUNCTION_VALUE, OP_INVOKE_CONTENT_VALUE,
    -> 2

    3, OP_INVOKE_COMPOSABLE_CONTENT, OP_INVOKE_COMPOSABLE_STACK, OP_INVOKE_REGISTERED,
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
    // `[48, n, d0 … d(n-1)]`: its count operand sits at i+1, not i+2 as for ops 4 and 37.
    OP_MEMO_SLOTS -> 2 + (ops.getOrNull(i + 1) ?: return null)
    else -> null
  }

  /**
   * `key(k) { … }`, the Compose intrinsic that gives its content item identity. Emits
   * `[<key push>] [OP_START_MOVABLE_GROUP, groupKey] <block ops> [OP_END_MOVABLE_GROUP]`, or false (bail). The block's
   * ops go inline in this scope because `key` is `inline`: the block reads the enclosing parameters and locals directly
   * and shares the enclosing group level, like the compiler's `startMovableGroup` lowering. A failure partway would
   * leave a half-open group, so the attempt is bracketed by [BodyScope.mark]/[BodyScope.restore]. Guards: exactly one
   * key (`key(a, b)` needs the compiler's `joinKey`, which has no op), stackable as a single value, and a zero-arity
   * `@Composable` block literal with a block body.
   */
  private fun appendKeyGroup(call: IrCall, callee: IrSimpleFunction, scope: BodyScope): Boolean {
    val calleeParams = callee.sourceValueParams()
    val keysParam = calleeParams.firstOrNull { it.varargElementType != null } ?: return false
    val blockParam = calleeParams.lastOrNull()?.takeIf { it.isComposableFunctionType() } ?: return false
    if (blockParam.composableFunctionArity() != 0) return false
    val keyExpr = (call.argumentFor(keysParam) as? IrVararg)
      ?.elements?.singleOrNull() as? IrExpression ?: return false // 0 or 2+ keys: bail (needs joinKey)
    val block = call.argumentFor(blockParam)?.asContentLambda() ?: return false
    val blockStatements = (block.function.body as? IrBlockBody)?.statements ?: return false

    val mark = scope.mark()
    val keyPush = stackablePushOps(keyExpr.unwrapImplicit(), scope) ?: run {
      scope.restore(mark)
      return false
    }
    scope.commitStaged()
    scope.ops += keyPush
    scope.ops += OP_START_MOVABLE_GROUP
    val movableKey = (HOTSWAN_KEYED_KEY_PREFIX + scope.conversion.nextKeyedOrdinal++).hashCode()
    scope.ops += movableKey
    scope.anchor(GROUP_ANCHOR_MOVABLE, call.startOffset, call.endOffset, 0, movableKey)
    for ((index, stmt) in blockStatements.withIndex()) {
      // `key` is inline, so a plain `return` in its block exits the enclosing composable: only the last statement's
      // `return`, aimed at the block itself, is the implicit tail ([earlyReturnOf]).
      val early = earlyReturnOf(stmt, index == blockStatements.lastIndex, block.function.symbol)
      if (early != null && scope.conversion.diagnosing && scope.conversion.pending == null) {
        scope.conversion.pending = ProducerBail(ProducerSkipReasonCode.EARLY_RETURN, early, lineOf(scope, stmt))
      }
      if (early != null || !appendStatement(stmt, scope)) {
        noteInnerBail(stmt, scope) // else this reports KEY_GROUP_UNSUPPORTED for the inner statement's cause
        scope.restore(mark) // truncate the half-open group
        return false
      }
    }
    scope.ops += OP_END_MOVABLE_GROUP
    return true
  }

  /**
   * The per-parameter classification shared by the leaf and content argument loops: a supplied argument classifies
   * through [argSource]; an omitted one classifies to [ArgSource.DefaultOmitted] if the parameter has a default, else
   * null and the call bails (a vararg, an expect/actual-hidden default). [hasDefaultValueCompat] works across modules too:
   * FIR2IR materializes a stub `IrExpressionBody` for a deserialized defaulted parameter.
   */
  private fun argSourceFor(call: IrCall, p: IrValueParameter, scope: BodyScope): ArgSource? {
    val arg = call.argumentFor(p)
      ?: return if (p.hasDefaultValueCompat()) ArgSource.DefaultOmitted else null
    return argSource(arg.unwrapImplicit(), scope)
  }

  /**
   * Classifies a call argument (already [unwrapImplicit]-ed): a typed literal ([ArgSource.Literal]), a forward of an
   * enclosing source parameter at its source index ([ArgSource.Param]), or a stacked value ([ArgSource.Stacked]): a
   * theme-token chain ([stackedChainOps]), a stored or delegated local read, a Modifier chain ([modifierChainOps]), a
   * lambda literal, and the other value forms below. Null means bail.
   *
   * A parameter forward has no type filter: a function-typed parameter (`onClick = onBack`) flows as an opaque live
   * value like a `String`. A non-composable lambda literal is tried by [plainLambdaNOps] first (op-47, when its body
   * converts under the plain grammar) and by [makeLambdaOps] last (op-19,
   * `[…capture pushes…, OP_MAKE_LAMBDA, fp, captureCount]`), which is sound because the fingerprint covers the lambda's source span and capture signature: an
   * edited lambda hashes to an unregistered id and the stream bails. Classifier order matters: earlier classifiers see
   * every shape first.
   */
  private fun argSource(arg: IrExpression, scope: BodyScope): ArgSource? =
    when (val src = argSourceOf(arg, scope)) {
      is ArgSource.Stacked -> ArgSource.Stacked(callGrouped(arg, src.ops, scope))
      else -> src
    }

  /** [argSource] before its call group ([callGrouped]). */
  private fun argSourceOf(arg: IrExpression, scope: BodyScope): ArgSource? {
    // A named-argument reordering block in argument position (`Foo(bar = mod.clickable(onClick = x, role = y))`): bind
    // the temps and push the final call ([reorderBlockPushOps]).
    reorderBlockPushOps(arg, scope, 0)?.let { return ArgSource.Stacked(it) }
    literalReadOps(arg, scope)?.let { return ArgSource.Stacked(it) }
    constFold(arg, 0, scope.home)?.let { return ArgSource.Literal(it) }
    // The `null` literal (`contentDescription = null`), which [constFold] has no `Const` for ([nullPushOps]).
    nullPushOps(arg)?.let { return ArgSource.Stacked(it) }
    if (arg is IrGetValue) {
      val idx = scope.enclosingParams.indexOfFirst { it.symbol == arg.symbol }
      if (idx >= 0) return ArgSource.Param(idx)
      // A read of a stored local `val` bound earlier in this body loads its slot.
      scope.localSlots[arg.symbol]?.let { return ArgSource.Stacked(listOf(OP_LOAD_LOCAL, it)) }
      // A bare outer stored-local read (`Container { Sink(state) }` with the `val` in the enclosing body): capture the
      // outer slot and load it as an extra parameter (`params + caps`, op-38/39/40), as [stackablePushOps] does. No
      // classifier below matches a bare [IrGetValue], so this only converts reads that would otherwise bail.
      scope.captureOfValue(arg.symbol)?.let { return ArgSource.Stacked(listOf(OP_LOAD_PARAM, it)) }
    }
    stackedChainOps(arg, hops = 0)?.let { return ArgSource.Stacked(it) }
    // A read of a delegated local (`val s by …`): its local getter's call becomes a load plus the value hop.
    if (arg is IrCall) {
      scope.delegatedReadOps[arg.symbol]?.let { return ArgSource.Stacked(it) }
      // An outer delegated read (`Container { Sink(tone) }` with `val tone by …` in the enclosing body): capture the
      // delegate slot (the live State, never a `.value` snapshot) and load it as an extra parameter, as
      // [stackablePushOps] does; a delegate further out is relayed frame by frame.
      scope.captureOfDelegateRead(arg.symbol)?.let { return ArgSource.Stacked(it) }
    }
    // A singleton token read (object, enum entry, stable-container `val`) as a zero-argument op-13, before the getter
    // hop so `Alignment.Companion.CenterVertically` takes one op and one registration.
    singletonReadOps(arg, allowUnit = true)?.let { return ArgSource.Stacked(it) }
    // A file-private top-level `val` (its constant, or a read through its file's registration), then `listOf`/`setOf`
    // literals (op-35/41).
    privateValReadOps(arg)?.let { return ArgSource.Stacked(it) }
    listOfLiteralOps(arg, scope, getterHops = 0)?.let { return ArgSource.Stacked(it) }
    setOfLiteralOps(arg, scope, getterHops = 0)?.let { return ArgSource.Stacked(it) }
    // A cross-module `@Composable` theme accessor (`AppTheme.colors`) as a zero-argument op-14 value EXIT.
    composableSingletonGetterOps(arg)?.let { return ArgSource.Stacked(it) }
    // A curated receiver-only value EXIT (a direct `collectAsState` chain).
    composableValueCallOps(arg, scope)?.let { return ArgSource.Stacked(it) }
    // A Boolean comparison (the same guard as in [stackablePushOps]).
    if (arg is IrCall && (eqOperands(arg) != null || isBooleanNot(arg))) {
      conditionPushOps(arg, scope)?.let { return ArgSource.Stacked(it) }
    }
    // A constructor call (the rules of [stackablePushOps]).
    ctorCallOps(arg, scope)?.let { return ArgSource.Stacked(it) }
    composableZeroArgFnCallOps(arg)?.let { return ArgSource.Stacked(it) }
    // `remember { … }` / `rememberSaveable { … }` (`interactionSource = remember { MutableInteractionSource() }`).
    rememberedValuePushOps(arg, scope)?.let { return ArgSource.Stacked(it) }
    // A member-getter hop off any stackable root (`uiState.title`, `state.value.x`), before the Modifier-chain
    // classifier so a Modifier-typed property read becomes a registered op-11 hop (the chain path would emit an op-13
    // over the accessor name, which nothing registers).
    stateValueGetterHopOps(arg, scope)?.let { return ArgSource.Stacked(it) }
    memberGetterHopOps(arg, scope, getterHops = 0)?.let { return ArgSource.Stacked(it) }
    // A Modifier chain (self-cleaning: a failed attempt drops its own staged consts).
    modifierChainOps(arg, scope)?.let { return ArgSource.Stacked(it) }
    functionValueInvokeOps(arg, scope)?.let { return ArgSource.Stacked(it) }
    typeOperatorOps(arg, scope, getterHops = 0)?.let { return ArgSource.Stacked(it) }
    // An auto-registrable pure factory call (`Arrangement.spacedBy(8.dp)`, `tween(…)`).
    pureFactoryCallOps(arg, scope)?.let { return ArgSource.Stacked(it) }
    // A Compose Multiplatform resource read (`stringResource(Res.string.x)`, `painterResource(…)`) as a value EXIT.
    resourceValueCallOps(arg, scope)?.let { return ArgSource.Stacked(it) }
    // Any other `@Composable` value call with arguments or a receiver, after every path that owns one.
    composableArgValueCallOps(arg, scope)?.let { return ArgSource.Stacked(it) }
    // A value conditional as an argument (`Badge(if (large) 40 else 36)`) or an elvis (`Text(name ?: "")`).
    letValueOps(arg, scope, getterHops = 0)?.let { return ArgSource.Stacked(it) }
    ifValueOps(arg, scope, getterHops = 0)?.let { return ArgSource.Stacked(it) }
    elvisOps(arg, scope)?.let { return ArgSource.Stacked(it) }
    // Non-composable lambda literals (`onClick = { … }`). A suspend lambda (`LaunchedEffect(Unit) { … }`'s block)
    // becomes an ops-encoded op-42 value when its body fits the plain grammar; one that awaits falls to op-19 below.
    // The note is saved first, so a body op-19 recovers does not leave op-42's refusal behind as a cause.
    val noteBeforeData = scope.conversion.pending
    suspendLambdaOps(arg, scope)?.let { return ArgSource.Stacked(it) }
    // An n-ary non-suspend lambda as data (op-47), before the registered op-19 form: an edited plain-convertible body
    // re-encodes as fresh data (no fingerprint, no foreign id). Refusals fall through to op-19.
    plainLambdaNOps(arg, scope)?.let { return ArgSource.Stacked(it) }
    // op-19: rebuilt from its registered baseline factory, with captured free variables pushed ahead of the op. Last,
    // since every other source (including a forwarded function parameter) has been tried.
    makeLambdaOps(arg, scope)?.let {
      // op-19 recovered what op-47 refused, so op-47's note is no cause of anything this statement does next.
      scope.conversion.pending = noteBeforeData
      return ArgSource.Stacked(it)
    }
    noteLambdaRefusal(arg, scope, noteBeforeData)
    return null
  }

  // ───────────────────────────── locals (ops 15/16), Modifier chains + registered fns (op 13),
  // ─────────────────────────────      delegated locals (op 14 + the State.value hop) ─────────────────────────────

  /**
   * A stored local `val x = <stackable expression>`: the initializer's pushes and `[OP_STORE_LOCAL, slot]`, with later
   * reads of `x` emitting `[OP_LOAD_LOCAL, slot]` (via [argSource] / [stackablePushOps]). Reached only after the
   * statement conversion ([appendExpression]) rejected the initializer. A `var` bails: slots are single-assignment.
   */
  private fun appendStoredLocal(v: IrVariable, init: IrExpression, scope: BodyScope): Boolean {
    if (v.isVar) return false // a reassignable local: single-assignment slots only
    val mark = scope.stagedMark()
    val push = stackablePushOps(init.unwrapImplicit(), scope)
    if (push == null) {
      scope.dropStagedTo(mark)
      return false
    }
    scope.commitStaged()
    scope.ops += push
    scope.ops += OP_STORE_LOCAL
    val slot = scope.allocSlot()
    scope.ops += slot
    scope.localSlots[v.symbol] = slot
    return true
  }

  /** [init] as a `@Composable` lambda literal, or null. */
  private fun composableLambdaOf(init: IrExpression): IrFunctionExpression? =
    (init.unwrapImplicit() as? IrFunctionExpression)?.takeIf { it.isComposableFunctionExpressionType() }

  /**
   * `val content = @Composable { … }`, a local `@Composable` lambda value: its body converts as a content stream over
   * this frame's parameters and its own captures (op-38's contract), built by
   * `[…capture pushes…, OP_MAKE_COMPOSABLE_LAMBDA, nestedConstIdx, capCount, cached, key]` and stored in a local slot,
   * so `content()` ([appendContentValueInvoke]) and a content lambda that captures `content` reach it.
   *
   * `cached` is Compose's own decision ([readsOuterValue]): a lambda that reads a value declared outside it is
   * `rememberComposableLambda`'d into the declaring group (one slot), a capture-free one is hoisted into a static
   * (none). A wrong answer shifts every later slot of the declaring group, so it follows the real lowering
   * (`LocalComposableLambdaSlotCensusTest`) rather than the capture list, which holds only outer locals (a read of an
   * enclosing parameter is a capture to Compose and a parameter load to the stream).
   */
  private fun appendComposableLambdaLocal(v: IrVariable, lambda: IrFunctionExpression, scope: BodyScope): Boolean {
    if (composableLambdaLocalRefusal(v, lambda) != null) return false
    val fn = lambda.function
    val body = fn.body as? IrBlockBody ?: return false
    val captures = ArrayList<CaptureSource>()
    val nested = statementsToStream(
      body.statements, scope.enclosingParams, scope.home, scope.conversion, fn.symbol,
      scope.inlineDepth, scope.inProgressInlineKeys,
      outerScope = scope, captureSink = captures,
      // An anchored lambda's group is the compiled one's, so its body pays what a compiled lambda body writes. Only a
      // capturing one is anchored: a capture-free one is hoisted, where nothing arms or keys its interior.
      memoSlots = scope.keysGroups() && readsOuterValue(fn),
    ) ?: return false
    scope.commitStaged()
    for (c in captures) {
      scope.ops += c.op
      scope.ops += c.operand
    }
    scope.ops += OP_MAKE_COMPOSABLE_LAMBDA
    scope.ops += scope.consts.size.also { scope.consts += Const.Nested(nested) }
    scope.ops += captures.size
    scope.ops += if (readsOuterValue(fn)) 1 else 0
    // Taken last, so a refused body never burns an ordinal (the loop keys' rule).
    val lambdaKey = (HOTSWAN_LAMBDA_KEY_PREFIX + scope.conversion.nextLambdaOrdinal++).hashCode()
    scope.ops += lambdaKey
    if (readsOuterValue(fn)) scope.anchor(GROUP_ANCHOR_LAMBDA, fn.startOffset, fn.endOffset, 0, lambdaKey)
    scope.ops += OP_STORE_LOCAL
    val slot = scope.allocSlot()
    scope.ops += slot
    scope.localSlots[v.symbol] = slot
    return true
  }

  /** Why op-53 cannot build [lambda] for [v], or null when it can (then only its body can still fail). */
  private fun composableLambdaLocalRefusal(v: IrVariable, lambda: IrFunctionExpression): String? {
    val fn = lambda.function
    // No data-lambda case: a data lambda's statements never reach the composable grammar that calls this.
    return when {
      v.isVar -> "a reassignable local has no single-assignment slot"
      fn.parameters.isNotEmpty() -> "it takes a receiver or arguments, and op-53 builds an arity-0 lambda"
      !fn.returnType.isUnit() -> "it returns a value, and op-53 builds a Unit lambda"
      else -> null
    }
  }

  /**
   * Whether [fn] reads a value declared outside it, directly or through a call to a local function declared outside it
   * that does (a delegated local's getter reads its delegate). This is the capture test Compose's
   * `ComposerLambdaMemoization` applies to a `@Composable` lambda: a value access to a declaration the lambda does not
   * own, and a local function's own captures at its call.
   */
  private fun readsOuterValue(fn: IrFunction, visiting: MutableSet<IrFunction> = HashSet()): Boolean {
    if (!visiting.add(fn)) return false
    val ownValues = HashSet<IrValueSymbol>()
    val ownFunctions = HashSet<IrFunction>().apply { add(fn) }
    fn.parameters.forEach { ownValues += it.symbol }
    fn.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)
      override fun visitVariable(declaration: IrVariable) {
        ownValues += declaration.symbol
        declaration.acceptChildrenVoid(this)
      }
      override fun visitSimpleFunction(declaration: IrSimpleFunction) {
        ownFunctions += declaration
        declaration.parameters.forEach { ownValues += it.symbol }
        declaration.acceptChildrenVoid(this)
      }
    })
    var reads = false
    fn.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (!reads) element.acceptChildrenVoid(this)
      }
      override fun visitValueAccess(expression: IrValueAccessExpression) {
        if (expression.symbol !in ownValues) reads = true
        super.visitValueAccess(expression)
      }
      override fun visitCall(expression: IrCall) {
        val callee = expression.symbol.owner
        if (callee !in ownFunctions && callee.parent is IrFunction && readsOuterValue(callee, visiting)) reads = true
        super.visitCall(expression)
      }
    })
    return reads
  }

  /**
   * Why [appendDelegatedLocal] refused [decl], in its gate order: the `getValue` contract, a `var`'s `setValue`
   * contract, then the initializer by its deepest cause.
   */
  private fun delegatedLocalRefusal(decl: IrLocalDelegatedProperty, scope: BodyScope): String {
    val keyword = if (decl.isVar) "var" else "val"
    val head = "`$keyword ${decl.delegate?.name?.asString()?.removeSuffix("\$delegate") ?: "?"} by …`"
    val getter = decl.getter
    if (getter == null || stateValueGetterId(getter) == null) {
      return "$head: its `getValue` is not the compose-runtime `State.getValue`"
    }
    val setter = decl.setter
    if (setter != null && stateValueSetterId(setter) == null) {
      return "$head: its `setValue` is not the compose-runtime `MutableState.setValue`"
    }
    val init = decl.delegate?.initializer?.unwrapImplicit() ?: return "$head has no delegate initializer"
    val cause = deepestUnsupportedCause(init, scope) ?: "initializer shape `${init::class.simpleName?.removeSuffix("Impl")}`"
    return "$head: the delegate initializer does not push — deepest cause: $cause"
  }

  /**
   * A delegated local `val s by flow.collectAsStateWithLifecycle()`. Emits the delegate initializer (a value-returning
   * registered `@Composable` call or another pushable value) and stores the produced `State` in a local slot. Each read
   * of `s` (a call of the local delegated getter, registered in [BodyScope.delegatedReadOps]) emits
   * `[OP_LOAD_LOCAL, slot, OP_INVOKE_GETTER, stateValueGetterId]`, the live `State.value` hop, re-executed on every
   * recomposition like compiled `by` sugar. Gates: a `var` only when its setter is the compose-runtime `setValue`
   * ([stateValueSetterId]); the delegate's `getValue` must resolve to the compose-runtime `State.getValue`
   * ([stateValueGetterId], read from the local getter's body); and the initializer must push (`remember { … }` is
   * handled by [appendRememberedDelegatedLocal]).
   */
  private fun appendDelegatedLocal(decl: IrLocalDelegatedProperty, scope: BodyScope): Boolean {
    // `va[lr] x by remember { … }`, Compose's most common local-state idiom, tried first: `remember` is inline, so only
    // its op-34/op-36 binding can carry it, and the curated `rememberSaveable { … }` invoker keeps its deployed ids.
    if (appendRememberedDelegatedLocal(decl, scope)) return true
    val init = decl.delegate?.initializer?.unwrapImplicit() ?: return false
    val getter = decl.getter ?: return false
    val getterId = stateValueGetterId(getter) ?: return false
    // A `var` converts on the remember path's terms: its setter is the compose-runtime `setValue`, so a write rides
    // this slot (a plain lambda's op-43, an op-19 capture); a write in body position still refuses at that statement.
    val setter = decl.setter
    val setterId = setter?.let { stateValueSetterId(it) ?: return false }
    val mark = scope.stagedMark()
    // The delegate initializer: the receiver-only `flow.collectAsState*()`, the argument-carrying
    // `animate*AsState(target)`, the Flow-receiver `collectAsStateWithLifecycle(initial)`, then anything else the value
    // ladder pushes (`rememberSaveable(k) { … }`, `derivedStateOf { … }`). Each nets exactly one `State<T>` for
    // OP_STORE_LOCAL; the curated three stay first so their established encodings do not change.
    val callOps = (
      composableValueCallOps(init, scope) ?: animateAsStateValueCallOps(init, scope)
        ?: flowArgValueCallOps(init, scope) ?: stackablePushOps(init, scope)
      )?.let { callGrouped(init, it, scope) }
    if (callOps == null) {
      scope.dropStagedTo(mark)
      return false
    }
    scope.commitStaged()
    scope.ops += callOps
    scope.ops += OP_STORE_LOCAL
    val slot = scope.allocSlot()
    scope.ops += slot
    scope.delegatedReadOps[getter.symbol] =
      listOf(OP_LOAD_LOCAL, slot, OP_INVOKE_GETTER, getterId)
    // The delegate variable is addressable, as on the remember path: an op-19 lambda that reads `x`
    // (`graphicsLayer { this.alpha = alpha }` over `val alpha by animateFloatAsState(…)`) captures this variable, which
    // the injector rebinds to `State.value`, and its push is this slot's live State.
    decl.delegate?.let { scope.localSlots[it.symbol] = slot }
    if (setter != null && setterId != null) {
      scope.delegatedWriteOps[setter.symbol] = DelegatedWrite(listOf(OP_LOAD_LOCAL, slot), setterId)
    }
    return true
  }

  /**
   * `va[lr] x by remember { <calculation> }`:
   * `[<capture pushes…>, OP_MAKE_LAMBDA, fp, n, OP_REMEMBER_VALUE_SLOT, slot]`, with each read hopping
   * `[OP_LOAD_LOCAL, slot, OP_INVOKE_GETTER, hash(State.value)]`, or false (the value-EXIT delegate path, or bail).
   *
   * `remember` is inline, so there is no runtime symbol to register, but its expansion is only
   * `rememberedValue()`/`updateRememberedValue()` on the live composer, which the runtime performs directly
   * ([OP_REMEMBER_VALUE_SLOT]), and the calculation is an ordinary lambda that op-19 rebuilds as compiled code. So
   * `mutableStateOf(v)` runs natively (snapshot semantics are never emulated) and only the remember plumbing is
   * interpreted; state survives a reload by the usual slot re-entry.
   *
   * `var` is admitted: the delegate variable is registered in [BodyScope.localSlots], so an event lambda that writes
   * `x` (`onClick = { x = !x }`) captures the live `MutableState` and runs its compiled `setValue`. A write in body
   * position lowers to a local-setter call the composable grammar does not recognize, so such a body still bails at
   * that statement.
   *
   * Gates: a supported `remember`/`rememberSaveable` form ([rememberedFactoryOps]), an op-19-able calculation
   * ([makeLambdaOps]' gates), and the known `State.getValue` hop ([stateValueGetterId], which covers `MutableState`).
   */
  private fun appendRememberedDelegatedLocal(decl: IrLocalDelegatedProperty, scope: BodyScope): Boolean {
    val init = decl.delegate?.initializer?.unwrapImplicit() as? IrCall ?: return false
    val getter = decl.getter ?: return false
    val getterId = stateValueGetterId(getter) ?: return false
    val delegateVar = decl.delegate ?: return false
    val slot = appendRememberedSlotBinding(init, scope) ?: return false
    scope.delegatedReadOps[getter.symbol] = listOf(OP_LOAD_LOCAL, slot, OP_INVOKE_GETTER, getterId)
    // The delegate variable itself is addressable: an op-19 lambda capturing `x` captures this variable,
    // and its capture push resolves to the slot holding the live MutableState.
    scope.localSlots[delegateVar.symbol] = slot
    // A `var x by …` write: when the local setter's body is the compose-runtime `setValue` contract, its id is the
    // runtime-primed `"<recvFq>.value="`, and writes inside a plain suspend-lambda body (`focusRequested = true`) emit
    // `[<receiver push>, <value push>, OP_INVOKE_SETTER, id]` ([appendPlainDelegatedWrite]).
    decl.setter?.let { setter ->
      stateValueSetterId(setter)?.let { sid ->
        scope.delegatedWriteOps[setter.symbol] = DelegatedWrite(listOf(OP_LOAD_LOCAL, slot), sid)
      }
    }
    return true
  }

  /**
   * The shared core of the `remember` forms: recognizes a `remember { … }` or `rememberSaveable { … }` call whose
   * calculation is supported, emits the ops that leave the remembered value in a fresh local slot, and returns that
   * slot (or null, and the caller bails untouched). Shared by the delegated form ([appendRememberedDelegatedLocal]) and
   * the statement form `val x = remember { … }` ([appendRememberedStoredLocal]); they differ only in what is bound to
   * the slot afterwards.
   */
  private fun appendRememberedSlotBinding(init: IrCall, scope: BodyScope): Int? {
    val factory = rememberedFactoryOps(init, scope) ?: return null
    val (factoryOps, isRememberSaveable, keyCount) = factory
    // The two op-14 forms run the compiled `rememberSaveable`, so they run in its call's group. The factory committed
    // its staged consts, so the group's own const goes straight in.
    val group = callGroupOf(init, scope)?.takeIf { factory.enumSaverId != null || (keyCount == 0 && isRememberSaveable) }
    if (group != null) {
      scope.ops += OP_LOAD_CONST
      scope.ops += scope.consts.size.also { scope.consts += Const.I(group.objectKey) }
      scope.ops += OP_START_MOVABLE_GROUP
      scope.ops += group.key
    }
    scope.ops += factoryOps
    if (factory.enumSaverId != null) {
      // Push the promoter's enum saver through its registered bundle, then the saver-carrying op-14: args[0] = factory,
      // args[1] = saver. The id is mirrored in `resolveRememberSaveableExit`.
      scope.ops += OP_INVOKE_REGISTERED
      scope.ops += factory.enumSaverId
      scope.ops += 0
      scope.ops += OP_INVOKE_COMPOSABLE_VALUE
      scope.ops += REMEMBER_SAVEABLE_HSAVER_EXIT_ID
      scope.ops += 2
      closeCallGroup(group, scope)
      scope.ops += OP_STORE_LOCAL
      val slot = scope.allocSlot()
      scope.ops += slot
      return slot
    }
    if (keyCount > 0) {
      // The keyed binding `[36, n, slot]` re-runs the factory only when a key changed.
      scope.ops += OP_REMEMBER_KEYED_VALUE_SLOT
      scope.ops += keyCount
      val slot = scope.allocSlot()
      scope.ops += slot
      return slot
    }
    if (isRememberSaveable) {
      // The calculation rides op-14 into the real `rememberSaveable` (registration, save and restore all native); op-14
      // pushes the remembered value and STORE_LOCAL binds it. The id is per resolved overload and mirrored in the
      // registrar's `resolveRememberSaveableExit`, so the invoker calls the overload the compiled code would.
      scope.ops += OP_INVOKE_COMPOSABLE_VALUE
      scope.ops += rememberSaveableExitId(init.symbol.owner)
      scope.ops += 1
      closeCallGroup(group, scope)
      scope.ops += OP_STORE_LOCAL
    } else {
      // A plain `remember` is inline (no callable symbol), so the runtime performs the remember and binds the slot.
      scope.ops += OP_REMEMBER_VALUE_SLOT
    }
    val slot = scope.allocSlot()
    scope.ops += slot
    return slot
  }

  /**
   * [rememberedFactoryOps]'s result: the factory ops, the family flag, the pushed key count, and the per-enum
   * saver-bundle id when the call is the [RememberSaveablePromoter]'s promoted shape
   * (`saver = hotswanEnumStateSaver(E.values())`), else null.
   */
  private data class RememberedFactory(
    val ops: List<Int>,
    val isRememberSaveable: Boolean,
    val keyCount: Int,
    val enumSaverId: Int? = null,
  )

  /**
   * Gates a `remember { … }` / `rememberSaveable { … }` call and produces the factory ops for its calculation, or null
   * (the caller bails untouched). Shared by the statement and delegate form ([appendRememberedSlotBinding], which binds
   * a slot) and the value form ([rememberedValuePushOps], which leaves the value on the stack).
   */
  private fun rememberedFactoryOps(init: IrCall, scope: BodyScope): RememberedFactory? {
    val callee = init.symbol.owner
    val isRememberSaveable = callee.name.asString() == "rememberSaveable" &&
      callee.packageFqName() == "androidx.compose.runtime.saveable"
    if (!callee.isCall(REMEMBER) && !isRememberSaveable) return null
    // `rememberSaveable`: only the no-inputs, no-extras shape. The invoker bakes an empty `inputs` vararg and masks
    // every middle parameter through `$default`, so a supplied one would be dropped. The gate is structural over the
    // overload set (Compose 1.11 has five overloads, and `rememberSaveable { … }` resolves to the two-parameter
    // `(vararg inputs, init)`): a leading vararg, a trailing function-type `init`, and every other argument unsupplied
    // (which at a type-checked call site proves it has a default) or an empty vararg.
    var enumSaverId: Int? = null
    var recognizedSaverArg: IrExpression? = null
    if (isRememberSaveable) {
      val srcParams = callee.sourceValueParams()
      if (srcParams.size < 2) return null
      if (srcParams.first().varargElementType == null) return null
      if (srcParams.last().type.classFqName?.asString()?.startsWith("kotlin.Function") != true) return null
      for (p in srcParams.dropLast(1)) {
        val arg = init.argumentFor(p) ?: continue
        if (p.varargElementType != null && arg is IrVararg && arg.elements.isEmpty()) continue
        // The one supplied middle argument allowed: [RememberSaveablePromoter]'s injected enum saver,
        // `saver = hotswanEnumStateSaver(E.values())` (masking it would downgrade the enum state to autoSaver, which
        // the codec drops). It rides the stream as a registered-function push (`[13, <per-enum bundle id>, 0]`, the
        // registrar registering `{ hotswanEnumStateSaver(E.values()) }` under the same id) into a saver-carrying op-14.
        if (p.name.asString() == "saver") {
          enumStateSaverId(arg)?.let {
            enumSaverId = it
            recognizedSaverArg = arg
            continue
          }
        }
        return null // a supplied input, saver or key would be dropped by the invoker
      }
    }
    // The calculation literal is the last supplied argument; anything before it is a key (plain `remember(k1..kn)`
    // only: a keyed `rememberSaveable` was refused above, its keys riding the `inputs` vararg the invoker cannot
    // thread). Fixed-arity overloads supply keys as plain arguments, the vararg overload as an `IrVararg` whose
    // elements are flattened (a spread element bails: no opcode carries an unpacked array).
    val supplied = callee.sourceValueParams().mapNotNull { init.argumentFor(it) }
      .filterNot { it is IrVararg && it.elements.isEmpty() }
    val calculation = (supplied.lastOrNull()?.unwrapImplicit() as? IrFunctionExpression) ?: return null
    val keyExprs = ArrayList<IrExpression>()
    for (arg in supplied.dropLast(1)) {
      if (arg === recognizedSaverArg) continue // the promoter's saver is not a key
      if (isRememberSaveable) return null // defensive: the saveable gate above already refused extras
      when (val a = arg.unwrapImplicit()) {
        is IrVararg -> for (el in a.elements) keyExprs += (el as? IrExpression) ?: return null
        else -> keyExprs += a
      }
    }
    val mark = scope.stagedMark()
    // The ops-encoded factory first: the calculation body as a nested plain value stream (op-46) carries no registered
    // fingerprint, so a factory introduced by an edit installs on a running app, where op-19's span-derived id would be
    // rejected. Opaque bodies fall back to op-19.
    val lambdaOps = opsEncodedFactoryOps(calculation, scope) ?: makeLambdaOps(calculation, scope)
    if (lambdaOps == null) {
      scope.dropStagedTo(mark)
      return null
    }
    // Keys push after the factory (op-36's stack contract: […, factory, k1..kn]), each a stackable single value; an
    // unsupported key drops the whole attempt's staged consts.
    val keyOps = ArrayList<Int>()
    for (k in keyExprs) {
      val push = stackablePushOps(k, scope)
      if (push == null) {
        scope.dropStagedTo(mark)
        return null
      }
      keyOps += push
    }
    scope.commitStaged()
    // A plain `remember` of a lambda is a `Composer.cache` of a lambda once Compose makes it intrinsic, so the adapter
    // arms it (`memoReinitArmFor`): the compiled body writes the arm ahead of the keys' slots and the cache, which is
    // where op-34/36 comes right after these ops. A `rememberSaveable` keeps its cache inside the call, unarmed.
    val armOps = if (!isRememberSaveable && scope.memoSlots && scope.conversion.memo?.arm == true &&
      remembersALambda(calculation)
    ) {
      memoSlotOps(listOf(MEMO_SLOT_ARM))
    } else {
      emptyList()
    }
    return RememberedFactory(lambdaOps + keyOps + armOps, isRememberSaveable, keyExprs.size, enumSaverId)
  }

  /**
   * The bundle id of [arg] when it is the promoter's enum saver passed as `rememberSaveable`'s `saver`, else null. A
   * promoted call with a key rides the arg-carrying value call ([composableArgValueCallOps]), which pushes this saver
   * as its registered bundle, exactly where the registrar registers one (`promotedSaverEnum`).
   */
  private fun promoterEnumSaverBundle(callee: IrSimpleFunction, param: IrValueParameter, arg: IrExpression): Int? {
    if (param.name.asString() != "saver" || callee.name.asString() != "rememberSaveable" ||
      callee.packageFqName() != "androidx.compose.runtime.saveable"
    ) {
      return null
    }
    return enumStateSaverId(arg)
  }

  /**
   * The per-enum saver-bundle id of [arg] when it is the promoter's `hotswanEnumStateSaver(E.values())`, else null. The
   * saver rides the stream as a registered-function push (`[13, <id>, 0]`), the registrar registering
   * `{ hotswanEnumStateSaver(E.values()) }` under the same id. Recognition is exact: the HotSwan saver function with
   * the enum's own synthetic `values()` as argument.
   */
  private fun enumStateSaverId(arg: IrExpression): Int? {
    val saverCall = arg.unwrapImplicit() as? IrCall ?: return null
    val saverCallee = saverCall.symbol.owner
    if (saverCallee.name.asString() != "hotswanEnumStateSaver" ||
      saverCallee.packageFqName() != "com.skydoves.compose.hotswan.ios"
    ) {
      return null
    }
    val valuesCall = saverCall.arguments.filterIsInstance<IrCall>().singleOrNull() ?: return null
    val enumClass = (valuesCall.symbol.owner.parent as? IrClass)?.takeIf { it.kind == ClassKind.ENUM_CLASS } ?: return null
    val enumFq = enumClass.fqNameWhenAvailable?.asString() ?: return null
    if (valuesCall.symbol.owner.name.asString() != "values") return null
    return "com.skydoves.compose.hotswan.ios.hotswanEnumStateSaver($enumFq)".hashCode()
  }

  /**
   * Whether [calculation] returns a lambda: the adapter's `cachesALambda` for the `Composer.cache` a plain `remember`
   * becomes, its last returned value with every type operator peeled (a SAM conversion included).
   */
  private fun remembersALambda(calculation: IrFunctionExpression): Boolean {
    val body = calculation.function.body as? IrBlockBody ?: return false
    var value: IrExpression = body.statements.filterIsInstance<IrReturn>().lastOrNull()?.value
      ?: body.statements.lastOrNull() as? IrExpression
      ?: return false
    while (value is IrTypeOperatorCall) value = value.argument
    return value is IrFunctionExpression
  }

  /**
   * `remember { … }` / `rememberSaveable { … }` in value position (an argument or a chain receiver), such as
   * `interactionSource = remember { MutableInteractionSource() }`. Admission is the statement form's; the suffix
   * differs: `rememberSaveable`'s op-14 leaves the value on the stack, while a plain `remember` binds a fresh slot
   * through op-34 and immediately re-pushes it with `[OP_LOAD_LOCAL, slot]`, so recomposition returns the
   * slot-table-cached value like the compiled `remember`. No other ladder step matches either callee. Self-cleaning
   * through [rememberedFactoryOps]'s staging.
   */
  private fun rememberedValuePushOps(expr: IrExpression, scope: BodyScope): List<Int>? {
    val call = (expr as? IrCall) ?: return null
    val factory = rememberedFactoryOps(call, scope) ?: return null
    val (factoryOps, isRememberSaveable, keyCount) = factory
    return when {
      factory.enumSaverId != null ->
        // The promoter's saver form: op-14 leaves the remembered value on the stack, saver threaded.
        factoryOps + listOf(
          OP_INVOKE_REGISTERED, factory.enumSaverId, 0,
          OP_INVOKE_COMPOSABLE_VALUE, REMEMBER_SAVEABLE_HSAVER_EXIT_ID, 2,
        )
      keyCount > 0 -> {
        // Keyed: bind through op-36 and re-push the slot, as for op-34.
        val slot = scope.allocSlot()
        factoryOps + listOf(OP_REMEMBER_KEYED_VALUE_SLOT, keyCount, slot, OP_LOAD_LOCAL, slot)
      }
      isRememberSaveable ->
        factoryOps + listOf(OP_INVOKE_COMPOSABLE_VALUE, rememberSaveableExitId(call.symbol.owner), 1)
      else -> {
        val slot = scope.allocSlot()
        factoryOps + listOf(OP_REMEMBER_VALUE_SLOT, slot, OP_LOAD_LOCAL, slot)
      }
    }
  }

  /**
   * The statement form `val x = remember { … }` / `val x = rememberSaveable { … }`: `x` is the remembered value, so the
   * slot binds straight into [BodyScope.localSlots] and every read is a plain `[OP_LOAD_LOCAL, slot]`. The caller tries
   * the const-seed path ([appendExpression]'s op-1/op-17) first; this takes what that path declines, such as
   * `remember { ScrollState(0) }` or `remember { FocusRequester() }`.
   */
  private fun appendRememberedStoredLocal(decl: IrVariable, init: IrExpression, scope: BodyScope): Boolean {
    if (decl.isVar) return false // a reassignable local has no single-assignment slot
    val call = init.unwrapImplicit() as? IrCall ?: return false
    val slot = appendRememberedSlotBinding(call, scope) ?: return false
    scope.localSlots[decl.symbol] = slot
    return true
  }

  /** The `rememberSaveable` EXIT id, mirrored in `resolveRememberSaveableExit`. */
  private val REMEMBER_SAVEABLE_EXIT_ID: Int =
    "androidx.compose.runtime.saveable.rememberSaveable(kotlin.Function0)".hashCode()

  /**
   * The id for the resolved `rememberSaveable` overload, a wire contract mirrored in the registrar's
   * `resolveRememberSaveableExit`. The four-parameter `(vararg inputs, saver, key, init)` with a plain `init` keeps the
   * id `"…rememberSaveable(kotlin.Function0)"` so installed builds keep resolving; every other overload gets
   * `"…rememberSaveable(kotlin.Function0,#<srcParamCount>[,#state])"`, with `#state` when `init` returns `MutableState`
   * (Compose 1.11 has a plain-init and a state-init four-parameter overload, and one id serving both would let the last
   * registered invoker serve both shapes). `#` cannot occur in a type fqName, so these ids cannot collide.
   */
  private fun rememberSaveableExitId(callee: IrSimpleFunction): Int {
    val srcParams = callee.sourceValueParams()
    val stateInit = (srcParams.last().type as? IrSimpleType)
      ?.arguments?.lastOrNull()?.typeOrNull?.classFqName?.asString() == "androidx.compose.runtime.MutableState"
    val base = "androidx.compose.runtime.saveable.rememberSaveable(kotlin.Function0"
    return when {
      srcParams.size == 4 && !stateInit -> REMEMBER_SAVEABLE_EXIT_ID
      stateInit -> "$base,#${srcParams.size},#state)".hashCode()
      else -> "$base,#${srcParams.size})".hashCode()
    }
  }

  /** Mirror of the runtime's `OP_REMEMBER_VALUE_SLOT`: `[34, slot]`, net stack −1. */
  private const val OP_REMEMBER_VALUE_SLOT: Int = 34

  /** Mirror of the runtime's `OP_BUILD_LIST`: `[35, n]`, net stack −n+1. */
  private const val OP_BUILD_LIST: Int = 35

  /** Mirror of the runtime's `OP_REMEMBER_KEYED_VALUE_SLOT`: `[36, n, slot]`, net stack −(n+1). */
  private const val OP_REMEMBER_KEYED_VALUE_SLOT: Int = 36

  /** Mirror of the runtime's `OP_INVOKE_COMPOSABLE_MULTI_CONTENT`: `[37, id, n, (arity, constIdx) * n]`, op-6 n-wide. */
  private const val OP_INVOKE_COMPOSABLE_MULTI_CONTENT: Int = 37

  /** Op-6/18 with outer-slot captures: `[38|39, id, nestedConstIdx, capCount]`. */
  private const val OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED: Int = 38
  private const val OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED: Int = 39

  /** Arity-2 scoped content: `[40, id, nestedConstIdx, capCount]`, `params' = [scope, item] + …`. */
  private const val OP_INVOKE_COMPOSABLE_CONTENT_SCOPED2: Int = 40

  /** `[41, n]`: the `setOf` twin of OP_BUILD_LIST. */
  private const val OP_BUILD_SET: Int = 41

  /**
   * The suspend-lambda ops. `[…capture pushes…, 42, nestedConstIdx, arity, capCount]` pushes a real suspend function
   * whose invocation runs the nested plain stream (`params' = [lambda params] + caps`); `[43, setterId]` pops value
   * then receiver and applies a registered setter (the State-family ids `"<classFq>.value=".hashCode()` are primed by
   * the runtime, mirrored in `HotSwanSetterRegistry` and `OpStreamWireTable.UNIVERSAL_SETTER_IDS`); `[44]` pops and
   * discards (the unused result of a statement-position plain call).
   */
  private const val OP_PUSH_SUSPEND_LAMBDA: Int = 42
  private const val OP_INVOKE_SETTER: Int = 43
  private const val OP_POP: Int = 44

  /** `[45]`: pops the top as the stream's return value (the value-returning block ABI). */
  private const val OP_RETURN_VALUE: Int = 45

  /** `[…caps…, 46, nestedConstIdx, capCount]`: pushes a `() -> Any?` running the nested plain value stream (ending in
   * op-45), the ops-encoded remember factory (no registered fingerprint). */
  private const val OP_PUSH_PLAIN_LAMBDA0: Int = 46

  /** `[…caps…, 47, nestedConstIdx, arity, capCount]`: pushes a plain `Function0..2` running the nested plain stream
   * (`params' = [invocation args] + caps`, op-45 tail optional), an event lambda as data, so an edited body re-encodes
   * without foreign ids. */
  private const val OP_PUSH_PLAIN_LAMBDA_N: Int = 47

  // ───────────────────────────── the memoization slot model ─────────────────────────────

  /**
   * `[48, n, d0 … d(n-1)]`: pays Compose's lambda-memoization slots, naming what each one stores. Emitted when the
   * conversion carries a [MemoModel].
   *
   * `ComposerLambdaMemoization` runs after the producer's vantage and turns a lambda in argument position into memoized
   * storage written into the enclosing group. The interpreter writes no slot for the lambda ops (19/42/46/47) or the
   * content ops (6/18/37/38/39/40), so without this an interpreted body falls short of its compiled baseline at the
   * tail of its own-slot run.
   *
   * The operand names slot kinds rather than giving a count because the install gate compares slot value types
   * (`CompositionShape.ownSlotSignature`, `ownSlotsAlignWith`): a count could only fill those slots with the wrong
   * types and turn admitted reloads into reverted ones (`ComposeMemoizationSlotCensusNativeTest`). Each `dk` names what
   * the k-th slot stores, in the order the compiled (adapted) body writes them:
   *
   * | `dk` | slot | value written | baseline type it reproduces |
   * |---|---|---|---|
   * | [MEMO_SLOT_ARM] (-3) | the adapter's re-init arm, `changed(<salt>)` | the runtime's even `MEMO_ARM_INTERPRETED` | `"Int"` |
   * | `>= 0` | `Composer.changed(v)` | the value at value-stack depth `dk` (0 = top), left in place | the value's own type |
   * | [MEMO_SLOT_UNBOXED_INT]…(-4…-11) | `changed(<unboxed value-class capture>)` | that primitive's zero | `"Float"`, `"Long"`, … |
   * | [MEMO_SLOT_CACHE_COMPOSABLE] (-2) | `rememberComposableLambda`'s cache | the compiled `ComposableLambdaImpl`, or a minted one | `"ComposableLambdaImpl"` |
   *
   * A plain or suspend lambda pays two runs: `[ARM, captures…]` after its capture pushes and before its opcode (a depth
   * descriptor reads a pushed capture), then `[0]` right after it, writing the lambda it pushed into the cache slot
   * (see [lambdaMemoAfter]). A content op pays only [MEMO_SLOT_CACHE_COMPOSABLE], at the content lambda's place among
   * its call's argument pushes. A zero-cost site emits nothing, so inlined and capture-free lambdas are unaffected.
   *
   * A new opcode rather than a wider operand on existing ops: widening an op is unversioned and an older runtime would
   * mis-walk every stream using it, while an unknown opcode is rejected by `validateOpStream` at install and the device
   * keeps its baseline. It also serves every lambda and content site with one mechanism.
   */
  private const val OP_MEMO_SLOTS: Int = 48

  /**
   * [OP_MEMO_SLOTS] descriptor for a `@Composable` lambda's `rememberComposableLambda` cache slot, whose baseline value
   * is a `ComposableLambdaImpl` (see `MemoSlotOperandEncodingTest`).
   */
  internal const val MEMO_SLOT_CACHE_COMPOSABLE: Int = -2

  // OP_REPEAT (49) = `[49, groupKey, bodyNestedConstIdx, indexSlot]`, the count-driven sibling of [OP_FOREACH]: pop an
  // `Int` count and run the body that many times in the same frame with the 0-based index bound to `locals[indexSlot]`,
  // wrapped in one `startReplaceGroup(groupKey)`/`endReplaceGroup()` when [realizeLoopGroups] realizes it. Groups work
  // as for [OP_FOREACH]: no per-iteration group, and a coalescable enclosing one encoded as [LOOP_GROUP_NONE] when
  // Compose would emit nothing.
  //
  // A new opcode rather than an `Int` pushed into op-30: op-30 renders nothing on a receiver it cannot iterate, so an
  // older runtime would install the stream and render an empty loop, while an unknown opcode is rejected at install and
  // the baseline stays. Not desugared to `(0 until n).forEach { … }` either: the stream would grow with the iteration
  // count and need an invisible cap, and a non-constant count would not fit.
  private const val OP_REPEAT: Int = 49

  /**
   * `[…function push…, …arg pushes…, OP_INVOKE_FUNCTION_VALUE, argCount]`: invoking a plain function value
   * (`onBack()`, `onSelect(item)`), the runtime's op-50. It has no id: a registered call cannot name
   * `FunctionN.invoke`'s class-typed return, and the receiver is a live lambda, not a declaration
   * ([functionValueInvokeOps]).
   */
  private const val OP_INVOKE_FUNCTION_VALUE: Int = 50

  /**
   * `[OP_RETURN]`: an early `return` from a Unit body, the runtime's op-51. It ends the frame, and the runtime closes
   * every group the frame's interpreter opened on the way out, as the compiled `return` ends every scope it leaves
   * ([exitsFrame]).
   */
  private const val OP_RETURN: Int = 51

  /**
   * `[<lambda push>, <scope push>?, OP_INVOKE_CONTENT_VALUE, argCount]`: invoking a `@Composable` lambda value that
   * [OP_INVOKE_PARAM_CONTENT] cannot address, the runtime's op-52 ([appendContentValueInvoke]).
   */
  private const val OP_INVOKE_CONTENT_VALUE: Int = 52

  /**
   * `[…capture pushes…, OP_MAKE_COMPOSABLE_LAMBDA, nestedConstIdx, capCount, cached, key]`: the `@Composable` lambda
   * value a local declares, the runtime's op-53 ([appendComposableLambdaLocal]).
   */
  private const val OP_MAKE_COMPOSABLE_LAMBDA: Int = 53

  /** Mirror of the runtime's `OP_CONTENT_LAMBDA_KEY`: `[54, key, tracked]` before a content op, one per lambda it builds. */
  private const val OP_CONTENT_LAMBDA_KEY: Int = 54

  /**
   * `[55, keyConstIdx, defaultConstIdx, kind]`: a literal read through the patch overlay, as the compiled wrapper reads
   * it. See the runtime's `OP_LOAD_LITERAL`. [kind] is [LITERAL_KIND_PLAIN] or a value-class `VC_*`.
   */
  private const val OP_LOAD_LITERAL: Int = 55

  /** [OP_LOAD_LITERAL]'s kind for a literal pushed as itself; the value-class kinds are the `VC_*` numbers. */
  private const val LITERAL_KIND_PLAIN: Int = 0

  /** Mirror of the runtime's `INTERPRETED_LITERAL_KEY_PREFIX`: every [OP_LOAD_LITERAL] key is carried behind it. */
  internal const val INTERPRETED_LITERAL_KEY_PREFIX: String = "i:"

  /** Mirror of the runtime's `CONTENT_LAMBDA_BARE`: an op-54 `tracked` that leaves its lambda the bare function. */
  private const val CONTENT_LAMBDA_BARE: Int = -1

  // [frameLayout] entries. Only equality matters: they are hashed into a group's key.
  private const val LAYOUT_VALUE: Int = 1
  private const val LAYOUT_KEYED_VALUE: Int = 2
  private const val LAYOUT_CHANGED: Int = 3
  private const val LAYOUT_COMPOSABLE_CACHE: Int = 4
  private const val LAYOUT_CALL: Int = 5
  private const val LAYOUT_INLINE: Int = 6
  private const val LAYOUT_VALUE_ARM: Int = 7
  private const val LAYOUT_LOOP: Int = 8
  private const val LAYOUT_CLOSE: Int = 9
  private const val LAYOUT_UNKNOWN: Int = 10

  /**
   * The Compose runtime effect calls [callGroupsOf] groups under a key salted with their keys and block. Also
   * `LiteralWrapTransformer.EFFECT_NAMES`, whose block literals the wrap leaves alone
   * (`LiteralWrapMirrorContractTest`).
   */
  internal val EFFECT_CALLEES: Set<String> = setOf("LaunchedEffect", "DisposableEffect")

  /** The origin `dump()` prints for a declaration read from a library ([effectCallSalt]). */
  private val EXTERNAL_DECLARATION_ORIGIN = Regex("""\bIR_EXTERNAL(_JAVA)?_DECLARATION_STUB """)

  /** The annotations under which Compose calls a unit composable without a restart group of its own. */
  private val GROUPLESS_COMPOSABLE_ANNOTATIONS: Set<String> = setOf(
    "androidx.compose.runtime.NonRestartableComposable",
    "androidx.compose.runtime.ExplicitGroupsComposable",
    "androidx.compose.runtime.ReadOnlyComposable",
  )

  // Anchor kinds, mirrored by the compiler plugin's `GroupKeyStabilizer` (the post-Compose half).
  internal const val GROUP_ANCHOR_ARM: Int = 1
  internal const val GROUP_ANCHOR_LOOP: Int = 2
  internal const val GROUP_ANCHOR_MOVABLE: Int = 3
  internal const val GROUP_ANCHOR_LAMBDA: Int = 4

  /** The group both bodies open around an inline callee's content (the post pass inserts the compiled one). */
  internal const val GROUP_ANCHOR_INLINE: Int = 5

  /**
   * A [GROUP_ANCHOR_INLINE] wrapper whose layout the model cannot promise, which the compiled lambda opens under a key
   * the interpreted body never uses. Only [anchorsFor] hands it on; the anchor carries the interpreted key and the post
   * pass derives the compiled one.
   */
  internal const val GROUP_ANCHOR_INLINE_UNSHARED: Int = 6

  /**
   * The movable group both bodies open around a compiled call that writes into its caller's group ([callGroupsOf]). Its
   * index slot carries the group's object key, and the post pass inserts the compiled group.
   */
  internal const val GROUP_ANCHOR_CALL: Int = 7
  internal const val GROUP_ANCHOR_WIDTH: Int = 5

  // An inline callee's content wrapper key: its callee, the how-manyth inline content of that callee this body wraps,
  // and its slot, salted with the content's own-slot layout ([keyGroupsByLayout]).
  private const val HOTSWAN_INLINE_KEY_PREFIX: String = "HotSwanInline|"

  // A content lambda's group key: its callee, the how-manyth content of that callee this body keys (pre-order), and
  // its slot. Keyed by callee rather than by one conversion-wide ordinal so that wrapping something in a new `Card`
  // does not re-key the unrelated contents after it.
  private const val HOTSWAN_CONTENT_KEY_PREFIX: String = "HotSwanContent|"

  /** The runtime's `MAX_FUNCTION_VALUE_ARITY`: the widest call op-50 makes. */
  private const val MAX_FUNCTION_VALUE_ARITY: Int = 3

  // `kotlin.repeat(times: Int, action: (Int) -> Unit)`, the stdlib function op-49 converts. It lives in the root
  // `kotlin` package (under the `LibraryKt` facade, hence the package climb as in [isCollectionsCall]); the package
  // check keeps `kotlin.text.repeat` and any app-local `repeat` out.
  private const val KOTLIN_ROOT_PKG: String = "kotlin"
  private const val REPEAT: String = "repeat"

  /**
   * [OP_MEMO_SLOTS] descriptor: the adapter's memo re-init arm, `changed(<body salt>)`, an `Int` that leads every
   * lambda `Composer.cache` site of an adapted body when the compile arms them
   * (`ReloadableAdapterInjector.memoSaltFor`).
   */
  internal const val MEMO_SLOT_ARM: Int = -3

  /** The runtime's `MAX_MEMO_SLOTS`: the most slots one [OP_MEMO_SLOTS] may write before the stream is rejected. */
  private const val MAX_MEMO_SLOTS: Int = 32

  /** `@DontMemoize` on a lambda: Compose leaves it unmemoized (no cache, no captures compared), so it pays nothing. */
  private const val DONT_MEMOIZE_FQN: String = "androidx.compose.runtime.DontMemoize"

  /**
   * [OP_MEMO_SLOTS] descriptors: a value-class capture's slot, paid with its innermost underlying primitive's zero
   * ([memoCaptureSlot]). Mirrors of the runtime's `MEMO_SLOT_UNBOXED_*`.
   */
  internal const val MEMO_SLOT_UNBOXED_INT: Int = -4
  internal const val MEMO_SLOT_UNBOXED_LONG: Int = -5
  internal const val MEMO_SLOT_UNBOXED_FLOAT: Int = -6
  internal const val MEMO_SLOT_UNBOXED_DOUBLE: Int = -7
  internal const val MEMO_SLOT_UNBOXED_BOOLEAN: Int = -8
  internal const val MEMO_SLOT_UNBOXED_CHAR: Int = -9
  internal const val MEMO_SLOT_UNBOXED_SHORT: Int = -10
  internal const val MEMO_SLOT_UNBOXED_BYTE: Int = -11

  /**
   * What a conversion pays for Compose's lambda memoization. Passed by the Gradle plugin for the iOS-simulator reload
   * leg only (`memoSlots`): those streams run on the Kotlin/Native interpreter and pay the adapted lowering's slots.
   * Null (every other compile, and the kill switch `-PhotswanIosMemoSlots=false`) pays nothing.
   *
   * [arm] is whether this compile's adapter arms each lambda cache site with its memo re-init slot (on exactly when it
   * promotes file-locals, `promoteFileLocalRefs`); it must agree with the adapter or every paid site is one slot off.
   */
  public class MemoModel(public val arm: Boolean)

  /**
   * The ops one site contributes for its memoization slots: `[48, n, d0 … d(n-1)]`, or nothing for a site that pays
   * none (every inlined or capture-free lambda). The only place the operand is built. [descriptors] has one entry per
   * slot in the order the compiled body writes them, so its size is the count. The caller emits it after a lambda's
   * capture pushes, right before its opcode (19/42/46/47), since a depth descriptor names a pushed capture, and at a
   * content lambda's own place among its call's argument pushes (6/18/37/38/39/40).
   */
  internal fun memoSlotOps(descriptors: List<Int>): List<Int> =
    if (descriptors.isEmpty()) emptyList() else listOf(OP_MEMO_SLOTS, descriptors.size) + descriptors

  /**
   * What one lambda argument costs in own-slots of the enclosing group. Every row is pinned by
   * `ComposeMemoizationSlotModelTest` (the subject naming each row is beside it) and by `ComposeSlotShapeOracleTest`.
   * The inputs, in the order they decide:
   *
   *  1. [calleeIsInline]: a lambda passed to an `inline` callee is spliced into the caller and never becomes a
   *     `Function` object, so it pays nothing (`Column`, `Row`, `Box` and the modifier factories are inline). Unlike
   *     [realizeLoopGroups], which models the interpreted path, this models the compiled baseline's own-slot run, which
   *     depends on callee inlineness.
   *  2. [isComposableLambda]: a capture-free `@Composable` lambda is hoisted to a `ComposableSingletons` static (0); a
   *     capturing one costs exactly one, `rememberComposableLambda`'s cache, however many captures it has.
   *  3. [capturesAnything]: for a plain lambda the one platform-aware row: the JVM pays one cache slot, Kotlin/Native
   *     none (it hands the capture-free lambda on as a static).
   *  4. [uncoveredCaptures]: each capture the enclosing function's `$dirty` bits do not carry adds a
   *     `Composer.changed(capture)` slot ahead of the cache; captured value parameters cost nothing extra. Hence
   *     `1 + uncovered`.
   *
   * A `suspend` lambda (op-42) costs what a plain lambda costs. [uncoveredCaptures] is relative to the lowered function
   * the capture site sits in: a `@Composable` content lambda is lowered to its own method whose `$dirty` carries only
   * its own binders, so inside it an enclosing composable's parameter is uncovered, and an arity-0 content lambda
   * covers nothing.
   */
  internal fun memoizationSlotCost(
    calleeIsInline: Boolean,
    isComposableLambda: Boolean,
    capturesAnything: Boolean,
    uncoveredCaptures: Int,
    targetIsNative: Boolean,
  ): Int = when {
    // `InlineZeroCapture` / `InlineOneLocalCapture` / `InlineTwoLocalCapture` / `InlineCapturingContent` = 0
    calleeIsInline -> 0
    // `HoistedContent` = 0 · `CapturingContent` = 1 (one cache, whatever it captures)
    isComposableLambda -> if (capturesAnything) 1 else 0
    // `ZeroCapture` = 1 on the JVM, 0 on Kotlin/Native: the one platform-aware row.
    !capturesAnything -> if (targetIsNative) 0 else 1
    // `OneParamCapture` / `TwoParamCapture` = 1 · `OneLocalCapture` = 2 · `TwoLocalCapture` = 3
    else -> 1 + uncoveredCaptures
  }

  /**
   * The saver-carrying `rememberSaveable` EXIT id (`args[0] = init`, `args[1] = saver`, the promoted-call form), a wire
   * contract mirrored in the registrar's `resolveRememberSaveableExit`. `#` cannot occur in a type fqName.
   */
  private val REMEMBER_SAVEABLE_HSAVER_EXIT_ID: Int =
    "androidx.compose.runtime.saveable.rememberSaveable(kotlin.Function0,#hsaver)".hashCode()

  /**
   * A direct `.value` read on a State-family expression (`vm.uiState.value`): `[<receiver push>, 11, id]`, or null. The
   * getter id (`"<StateFamilyFq>.value"`) is already registered by the delegate read hop's formula; this only routes
   * the read, which [memberGetterHopOps]' auto-getter admission refuses on an interface receiver.
   */
  private fun stateValueGetterHopOps(expr: IrExpression, scope: BodyScope): List<Int>? {
    val call = expr as? IrCall ?: return null
    val callee = call.symbol.owner
    if (callee.name.asString() != "<get-value>") return null
    val parentFq = (callee.parent as? IrClass)?.fqNameWhenAvailable?.asString() ?: return null
    if (parentFq !in STATE_FAMILY_FQNS) return null
    val recvIdx = callee.parameters.indexOfFirst { it.kind == IrParameterKind.DispatchReceiver }
    val receiver = call.arguments.getOrNull(recvIdx)?.unwrapImplicit() ?: return null
    val mark = scope.stagedMark()
    val recvPush = stackablePushOps(receiver, scope)
    if (recvPush == null) {
      scope.dropStagedTo(mark)
      return null
    }
    return recvPush + listOf(OP_INVOKE_GETTER, "$parentFq.value".hashCode())
  }

  /**
   * The `State.value` getter id for a delegated local's read hop, or null (bail) when the delegate is not the
   * compose-runtime `State` one. [getter] is the local delegated-property accessor, whose body must be a single
   * `return getValue(delegate, …)` resolving to the compose-runtime `getValue` operator on a State-family receiver; the
   * id is `"<receiverFq>.value".hashCode()`, the getter registry's formula.
   */
  private fun stateValueGetterId(getter: IrSimpleFunction): Int? {
    val returned = singleReturnedExpression(getter) ?: return null
    val call = returned.unwrapImplicit() as? IrCall ?: return null
    val callee = call.symbol.owner
    if (callee.name.asString() != GET_VALUE_NAME) return null
    if (callee.packageFqName() != COMPOSE_RUNTIME_PKG) return null
    val receiverParam = callee.parameters.firstOrNull { it.kind == IrParameterKind.ExtensionReceiver }
      ?: return null
    val ownerFq = receiverParam.type.classFqName?.asString() ?: return null
    // The compose-runtime `State` family, including the primitive specializations (`mutableIntStateOf` gives a
    // `MutableIntState : IntState` whose `getValue` receiver is `IntState`). Any other `getValue` (a `Map`, a custom
    // operator) bails. Each variant keys its own registrar entry through the formula.
    if (ownerFq !in STATE_FAMILY_FQNS) return null
    return "$ownerFq.value".hashCode()
  }

  /**
   * The write mirror of [stateValueGetterId]: the local delegated setter's body must be a single call of the
   * compose-runtime `setValue` operator on a mutable State-family receiver. The id is
   * `"<receiverFq>.<setterProp>=".hashCode()`, where `<setterProp>` is the specialized member the runtime assigns
   * (`value` for `MutableState`, `intValue`/`longValue`/`floatValue`/`doubleValue` for the primitive ones), mirrored by
   * the runtime's `HotSwanSetterRegistry` priming and `OpStreamWireTable.UNIVERSAL_SETTER_IDS`. A uniform `.value=`
   * would name ids no runtime registers. Any other `setValue` gives null.
   */
  private fun stateValueSetterId(setter: IrSimpleFunction): Int? {
    val stmts = (setter.body as? IrBlockBody)?.statements ?: return null
    val call = stmts.mapNotNull { st ->
      st as? IrCall ?: ((st as? IrReturn)?.value?.unwrapImplicit() as? IrCall)
    }.singleOrNull() ?: return null
    val callee = call.symbol.owner
    if (callee.name.asString() != SET_VALUE_NAME) return null
    if (callee.packageFqName() != COMPOSE_RUNTIME_PKG) return null
    val receiverParam = callee.parameters.firstOrNull { it.kind == IrParameterKind.ExtensionReceiver }
      ?: return null
    val ownerFq = receiverParam.type.classFqName?.asString() ?: return null
    val setterProp = MUTABLE_STATE_FAMILY_SETTER_PROPS[ownerFq] ?: return null
    return "$ownerFq.$setterProp=".hashCode()
  }

  /**
   * A suspend lambda literal as the ops-encoded op-42 value
   * (`[…capture pushes…, 42, nestedConstIdx, arity, capCount]`), or null. The body converts under the plain grammar
   * ([BodyScope.plainLambda]): registered plain calls (result discarded by op-44), stored locals, value conditionals
   * and delegated-local writes through captured live States (op-43), with outer reads riding the capture machinery. A
   * body that awaits (calls a suspend function) has no route here, since the op-13 paths refuse suspend callees.
   * `params' = [extension receiver? + value params] + caps`, at most arity 2. Self-cleaning: the nested conversion runs
   * first and the const is staged only on success.
   */
  private fun suspendLambdaOps(arg: IrExpression, scope: BodyScope): List<Int>? {
    val lambda = arg as? IrFunctionExpression ?: return null
    val fn = lambda.function
    if (!fn.isSuspend) return null
    if (leavesItsLambda(fn)) return null
    val binders = ArrayList<IrValueParameter>(2)
    fn.parameters.firstOrNull { it.kind == IrParameterKind.ExtensionReceiver }?.let { binders += it }
    binders += fn.sourceValueParams()
    if (binders.size > 2) return null
    val body = fn.body as? IrBlockBody ?: return null
    val captures = ArrayList<CaptureSource>()
    val nested = statementsToStream(
      body.statements, binders, scope.home, scope.conversion, fn.symbol,
      scope.inlineDepth, scope.inProgressInlineKeys,
      outerScope = scope, captureSink = captures, plainLambda = true,
    ) ?: return null
    if (!capturesMatchCompose(fn, captures, scope)) return null
    val ops = ArrayList<Int>(2 * captures.size + 4)
    for (c in captures) {
      ops += c.op
      ops += c.operand
    }
    ops += lambdaMemoBefore(fn, memoCapturesOf(fn, captures.size, scope), scope)
    ops += OP_PUSH_SUSPEND_LAMBDA
    ops += scope.stageConst(Const.Nested(nested))
    ops += binders.size
    ops += captures.size
    ops += lambdaMemoAfter(fn, captures.size, scope)
    return ops
  }

  /**
   * The plain statement grammar, which replaces [appendStatementUnnoted]'s composable grammar in a
   * [BodyScope.plainLambda] body. Supported: `val x = <plain-stackable>`, a delegated-local write
   * ([appendPlainDelegatedWrite], own frame or captured outer State), a statement-position plain call whose expression
   * is stackable (result discarded by op-44), and statement conditionals. Anything else (try/catch, loops, suspend
   * calls, `remember`, composable calls) bails the lambda and so the enclosing argument, never a partial body.
   */
  private fun appendPlainStatement(stmt: IrStatement, scope: BodyScope): Boolean {
    // A value-returning call in statement position sits inside K2's IMPLICIT_COERCION_TO_UNIT wrapper (a Unit call is a
    // bare IrCall); peel it, or a Boolean-returning fire-and-forget such as `requestFocus()` would miss the call route.
    val unwrapped = (stmt as? IrExpression)?.unwrapImplicit() ?: stmt
    when (unwrapped) {
      is IrVariable -> {
        val init = unwrapped.initializer?.unwrapImplicit() ?: return false
        return appendStoredLocal(unwrapped, init, scope)
      }
      is IrCall -> {
        appendPlainDelegatedWrite(unwrapped, scope)?.let { return it }
        val callee = unwrapped.symbol.owner
        if (callee.isComposable() || callee.isSuspend) return false
        val mark = scope.stagedMark()
        // The fire-and-forget form first: a Unit-returning plain callee (stability waived, nothing to coerce) with
        // stackable receiver and arguments; the value ladder covers everything else.
        val push =
          if (isAutoRegisterableFactory(callee, allowUnitReturn = true)) {
            registeredCallOps(unwrapped, OP_INVOKE_REGISTERED, scope, allowReceiverless = true)
          } else {
            stackablePushOps(unwrapped, scope)
          }
        if (push == null) {
          scope.dropStagedTo(mark)
          return false
        }
        scope.commitStaged()
        scope.ops += push
        scope.ops += OP_POP
        return true
      }
      is IrReturn -> return if (unwrapped.value.isUnitValue()) {
        true // a trailing `return Unit` is a no-op
      } else {
        // A value-returning plain body (an op-46 factory): the tail rides op-45.
        scope.valueReturning && appendValueReturn(unwrapped.value, scope)
      }
      // A statement conditional. The frontend puts no `return` on a Unit lambda's last statement (`{ if (c) a() }`), so
      // only an explicit `return@l if …` stays out.
      is IrWhen -> return appendPlainConditional(unwrapped, scope)
      is IrBlock -> return plainConditionalOf(unwrapped) != null && appendPlainConditionalBlock(unwrapped, scope)
      else -> return false
    }
  }

  /**
   * The `when` of a statement conditional in a data lambda: an `if`/`when` itself, or the block the frontend wraps
   * around a subject `when (x)` or a safe call `x?.f()` (temps, then the `when`); null for anything else.
   */
  private fun plainConditionalOf(expr: IrExpression): IrWhen? = when {
    expr is IrWhen -> expr
    expr is IrBlock && (expr.origin == IrStatementOrigin.WHEN || expr.origin == IrStatementOrigin.SAFE_CALL) ->
      expr.statements.lastOrNull() as? IrWhen
    else -> null
  }

  /**
   * A statement `if`/`when` in a data lambda (`LaunchedEffect(k) { if (ready) { onDone(); vm.ack() } }`):
   * `[<condition>, OP_IF_VALUE, then, else, OP_POP]`, each arm its statements followed by `OP_PUSH_NULL`, so it pushes
   * the one value op-22's arms owe and the pop discards it. A missing `else` is an arm of just that push, and a `when`
   * folds into op-22s nested in the else arm. No new opcode: op-22, op-25 and op-44 are in the runtime's plain
   * allowlist, and an arm runs in its enclosing frame, as every op-22 arm does.
   */
  private fun appendPlainConditional(expr: IrWhen, scope: BodyScope): Boolean {
    val mark = scope.mark()
    if (appendPlainChain(expr.branches, 0, scope)) {
      scope.ops += OP_POP
      return true
    }
    scope.restore(mark)
    return false
  }

  /** [appendPlainConditional] behind the temps a subject `when` or a safe call binds first (the stored-local path). */
  private fun appendPlainConditionalBlock(block: IrBlock, scope: BodyScope): Boolean {
    val whenExpr = plainConditionalOf(block) ?: return false
    val mark = scope.mark()
    val bound = block.statements.dropLast(1).all { it is IrVariable && appendPlainStatement(it, scope) }
    if (bound && appendPlainConditional(whenExpr, scope)) return true
    scope.restore(mark)
    return false
  }

  /** Appends ops that run branches [from].. of a statement `when` and push exactly one value. */
  private fun appendPlainChain(branches: List<IrBranch>, from: Int, scope: BodyScope): Boolean {
    if (from == branches.size) {
      scope.ops += OP_PUSH_NULL
      return true
    }
    val branch = branches[from]
    // An else takes every case that reaches it, so no branch after it could run.
    if (branch is IrElseBranch) return appendPlainArm(branch.result, scope)
    val mark = scope.stagedMark()
    val cond = conditionPushOps(branch.condition.unwrapImplicit(), scope)
    val thenArm = childBranchScope(scope)
    val elseArm = childBranchScope(scope)
    if (cond == null || !appendPlainArm(branch.result, thenArm) || !appendPlainChain(branches, from + 1, elseArm)) {
      scope.dropStagedTo(mark)
      return false
    }
    val thenIdx = scope.stageConst(Const.Nested(armModel(thenArm, scope)))
    val elseIdx = scope.stageConst(Const.Nested(armModel(elseArm, scope)))
    scope.commitStaged()
    scope.ops += cond
    scope.ops += OP_IF_VALUE
    scope.ops += thenIdx
    scope.ops += elseIdx
    return true
  }

  /** An arm's statements, then the value op-22 owes. A bare value in statement position (`null`, `Unit`) does nothing. */
  private fun appendPlainArm(result: IrExpression, arm: BodyScope): Boolean {
    for (st in plainArmStatements(result)) {
      // The arm's first `return` ends it, as in [composableBranchStream]: aimed at the frame it ends the frame and the
      // arm owes no value; aimed anywhere else it refuses.
      if (st is IrReturn) {
        if (!exitsFrame(st, arm)) return false
        arm.ops += OP_RETURN
        return true
      }
      if (st is IrExpression && st.unwrapImplicit().let { it is IrConst || it.isUnitValue() }) continue
      if (!appendPlainStatement(st, arm)) return false
    }
    arm.ops += OP_PUSH_NULL
    return true
  }

  /** The statements of an arm: a braced arm's own block (no origin), or the arm as one statement. */
  private fun plainArmStatements(result: IrExpression): List<IrStatement> {
    val body = result.unwrapImplicit()
    return if (body is IrBlock && body.origin == null && body !is IrReturnableBlock) body.statements else listOf(body)
  }

  private fun armModel(arm: BodyScope, scope: BodyScope): OpStreamModel {
    arm.commitStaged()
    return OpStreamModel(arm.ops.toIntArray(), arm.consts, scope.enclosingParams.size)
  }

  /**
   * The ops-encoded remember factory: the calculation lambda's body as a nested plain value stream,
   * `[…capture pushes…, OP_PUSH_PLAIN_LAMBDA0, nestedConstIdx, capCount]`, or null (the op-19 fallback). Zero-parameter
   * non-suspend literals only; the body converts under the plain grammar with a value-return tail
   * (`{ mutableStateOf(false) }` gives `[7 false, 13 mutableStateOf-id, 1, 45]`) and outer reads ride the captures. Its
   * ids are ordinary call-site-collected op-13 ids, with no span-derived fingerprint, so a factory introduced by an
   * edit still installs.
   */
  private fun opsEncodedFactoryOps(calculation: IrFunctionExpression, scope: BodyScope): List<Int>? {
    val fn = calculation.function
    if (fn.isSuspend) return null
    if (fn.sourceValueParams().isNotEmpty()) return null
    if (fn.parameters.any { it.kind != IrParameterKind.Regular }) return null
    val body = fn.body as? IrBlockBody ?: return null
    val captures = ArrayList<CaptureSource>()
    val nested = statementsToStream(
      body.statements, emptyList(), scope.home, scope.conversion, fn.symbol,
      scope.inlineDepth, scope.inProgressInlineKeys,
      outerScope = scope, captureSink = captures, plainLambda = true, valueReturning = true,
    ) ?: return null
    // The runtime's install gate requires the nested stream to end in op-45 (a factory must produce); mirrored here so
    // a body whose tail did not convert falls back to op-19 instead of being rejected.
    if (nested.ops.isEmpty() || nested.ops.last() != OP_RETURN_VALUE) return null
    if (!capturesMatchCompose(fn, captures, scope)) return null
    val ops = ArrayList<Int>(2 * captures.size + 3)
    for (c in captures) {
      ops += c.op
      ops += c.operand
    }
    ops += lambdaMemoBefore(fn, memoCapturesOf(fn, captures.size, scope), scope)
    ops += OP_PUSH_PLAIN_LAMBDA0
    ops += scope.stageConst(Const.Nested(nested))
    ops += captures.size
    ops += lambdaMemoAfter(fn, captures.size, scope)
    return ops
  }

  /**
   * A non-composable, non-suspend lambda literal as the ops-encoded op-47 value
   * (`[…capture pushes…, 47, nestedConstIdx, arity, capCount]`), or null (the op-19 fallback, or bail). op-19 keys a
   * lambda by its body fingerprint, so editing the body moves the id off the installed registry and the stream is
   * rejected. When the body converts under the plain grammar (registered plain calls, value conditionals, stored
   * locals, delegated reads and writes through captured live States) it crosses as data whose only ids are ordinary
   * baseline ids, so an edited body installs. Runs before [makeLambdaOps] in both ladders.
   *
   * Parameter order, mirrored by the runtime's `buildPlainLambdaN` and validator bound: the binders
   * (`[extension receiver?] + source value params`) are the nested stream's leading parameters
   * (`OP_LOAD_PARAM 0..arity-1`) and the captures follow (`arity..arity+capCount-1`), pushed by the outer stream in
   * capture order, as for op-42.
   *
   * Gates: a suspend literal stays op-42 ([suspendLambdaOps] runs first), a `@Composable` literal stays op-6/18, and
   * arity is at most 2. Captures reach what the plain grammar's routes reach (stored locals, delegate slots and
   * enclosing-frame parameters). Self-cleaning: the nested conversion runs first and the const is staged only on
   * success.
   */
  private fun plainLambdaNOps(arg: IrExpression, scope: BodyScope): List<Int>? {
    val lambda = arg as? IrFunctionExpression ?: return null
    val fn = lambda.function
    if (fn.isSuspend) return null // suspend stays op-42
    if (lambda.isComposableFunctionExpressionType()) return null // content stays op-6/18
    if (fn.parameters.any { it.kind == IrParameterKind.Context }) return null // context params: no binder slot
    if (leavesItsLambda(fn)) return null
    val binders = ArrayList<IrValueParameter>(2)
    fn.parameters.firstOrNull { it.kind == IrParameterKind.ExtensionReceiver }?.let { binders += it }
    binders += fn.sourceValueParams()
    if (binders.size > 2) return null // the runtime's literal-shape band (buildPlainLambdaN: 0..2)
    val body = fn.body as? IrBlockBody ?: return null
    // Bodies with delegate writes convert as data too, for every mutable State-family class, since the setter id
    // renders the registry's specialized member ([stateValueSetterId]).
    val captures = ArrayList<CaptureSource>()
    val nested = statementsToStream(
      body.statements, binders, scope.home, scope.conversion, fn.symbol,
      scope.inlineDepth, scope.inProgressInlineKeys,
      outerScope = scope, captureSink = captures, plainLambda = true, valueReturning = true,
    ) ?: return null
    if (!capturesMatchCompose(fn, captures, scope)) return null
    val ops = ArrayList<Int>(2 * captures.size + 4)
    for (c in captures) {
      ops += c.op
      ops += c.operand
    }
    ops += lambdaMemoBefore(fn, memoCapturesOf(fn, captures.size, scope), scope)
    ops += OP_PUSH_PLAIN_LAMBDA_N
    ops += scope.stageConst(Const.Nested(nested))
    ops += binders.size
    ops += captures.size
    ops += lambdaMemoAfter(fn, captures.size, scope)
    return ops
  }

  /**
   * A value subject's tail return (`return <expr>`, or an expression body): push the value through the full value
   * grammar ([stackablePushOps]) and emit `[OP_RETURN_VALUE]`. Self-cleaning. The runtime returns the popped top from
   * the block, and the adapter casts it to the declared type (`interpret(...) as T`).
   */
  private fun appendValueReturn(value: IrExpression, scope: BodyScope): Boolean {
    val mark = scope.stagedMark()
    val push = stackablePushOps(value.unwrapImplicit(), scope)
    if (push == null) {
      scope.dropStagedTo(mark)
      return false
    }
    scope.commitStaged()
    scope.ops += push
    scope.ops += OP_RETURN_VALUE
    return true
  }

  /**
   * A delegated-local write (`x = v` for `var x by remember { mutableStateOf(…) }`, lowered to the local setter call):
   * `[<receiver push>, <value push>, OP_INVOKE_SETTER, setterId]`. The receiver is the live `MutableState`: an
   * own-frame write loads its slot; an outer delegate's slot rides as a capture. Null when [call] is not a known
   * delegated setter (the plain-call route takes it), false when it is one but cannot convert (bail, never a partial
   * write).
   */
  private fun appendPlainDelegatedWrite(call: IrCall, scope: BodyScope): Boolean? {
    val own = scope.delegatedWriteOps[call.symbol]
    if (own == null && !scope.enclosingFrameWrites(call.symbol)) return null
    // An enclosing delegate's slot (the live MutableState, never a `.value` snapshot) rides as a capture, relayed frame
    // by frame; known but not relayable bails.
    val write = own ?: scope.captureOfDelegateWrite(call.symbol) ?: return false
    val receiverOps: List<Int> = write.receiverPushOps
    val valueParam = call.symbol.owner.parameters.filter { it.kind == IrParameterKind.Regular }
      .singleOrNull() ?: return false
    val valueArg = call.argumentFor(valueParam)?.unwrapImplicit() ?: return false
    val mark = scope.stagedMark()
    val valuePush = stackablePushOps(valueArg, scope)
    if (valuePush == null) {
      scope.dropStagedTo(mark)
      return false
    }
    scope.commitStaged()
    scope.ops += receiverOps
    scope.ops += valuePush
    scope.ops += OP_INVOKE_SETTER
    scope.ops += write.setterId
    return true
  }

  /**
   * A named-argument reordering block in value position, the counterpart of [appendReorderedArgsCallBlock] for a
   * Modifier-chain link (`Modifier.clickable(onClick = onClick, role = Role.Button)`) or an argument. Returns ops
   * netting exactly one pushed value: each temp's push and `[OP_STORE_LOCAL, slot]`, then the final call's push through
   * [stackablePushOps], whose temp reads resolve to `[OP_LOAD_LOCAL, slot]`; or null. Evaluates in source order and
   * pops in parameter order, like the compiled code. Self-cleaning: a failed temp or call drops the consts staged so
   * far. Temp slots are allocated in this scope; one left unused by a later bail is harmless.
   */
  private fun reorderBlockPushOps(expr: IrExpression, scope: BodyScope, getterHops: Int): List<Int>? {
    if (expr !is IrBlock || expr.origin != IrStatementOrigin.ARGUMENTS_REORDERING_FOR_CALL) return null
    val statements = expr.statements
    if (statements.size < 2) return null
    val mark = scope.stagedMark()
    val ops = ArrayList<Int>()
    // Bind each leading temp `val` (initializer push and STORE_LOCAL), registering it in localSlots.
    for (i in 0 until statements.size - 1) {
      val tmp = statements[i] as? IrVariable ?: run {
        scope.dropStagedTo(mark)
        return null
      }
      val init = tmp.initializer ?: run {
        scope.dropStagedTo(mark)
        return null
      }
      val push = stackablePushOps(init.unwrapImplicit(), scope) ?: run {
        scope.dropStagedTo(mark)
        return null
      }
      ops += push
      ops += OP_STORE_LOCAL
      val slot = scope.allocSlot()
      ops += slot
      scope.localSlots[tmp.symbol] = slot
    }
    // The trailing call now reads the bound tmps (via LOAD_LOCAL through [stackablePushOps]).
    val call = statements.last() as? IrExpression ?: run {
      scope.dropStagedTo(mark)
      return null
    }
    val callPush = stackablePushOps(call.unwrapImplicit(), scope, getterHops)
      ?: run {
        scope.dropStagedTo(mark)
        return null
      }
    ops += callPush
    return ops
  }

  /**
   * The single-value push resolver for stack positions (a stored-local initializer, a registered call's receiver or
   * argument, and so on). Returns ops netting exactly one pushed value, or null (bail): a foldable const
   * (`[OP_LOAD_CONST, idx]`, staged, see [BodyScope.stageConst]), a parameter forward (`[OP_LOAD_PARAM, idx]`), a
   * stored local (`[OP_LOAD_LOCAL, slot]`), a theme-token chain, a delegated-local read, a Modifier chain (which may
   * recurse here for its own receiver and arguments, on strictly smaller subtrees), and the other forms below. The
   * vocabulary of [argSource] without the literal/stacked distinction and without the default sentinel (an omitted
   * defaulted argument of a registered call shortens argCount instead, see [registeredCallOps]).
   */
  private fun stackablePushOps(expr: IrExpression, scope: BodyScope, getterHops: Int = 0): List<Int>? =
    stackablePushOpsOf(expr, scope, getterHops)?.let { callGrouped(expr, it, scope) }

  /** [stackablePushOps] before its call group ([callGrouped]). */
  private fun stackablePushOpsOf(expr: IrExpression, scope: BodyScope, getterHops: Int): List<Int>? {
    // A named-argument reordering block in value position
    // (`Modifier.clickable(onClick = onClick, role = Role.Button)`): bind each temp through the local-slot ops, then
    // push the final call ([reorderBlockPushOps]).
    reorderBlockPushOps(expr, scope, getterHops)?.let { return it }
    literalReadOps(expr, scope)?.let { return it }
    constFold(expr, 0, scope.home)?.let { return listOf(OP_LOAD_CONST, scope.stageConst(it)) }
    // The `null` literal (`clip(shape = null)`, a null branch of a value `if`), right after the const fold that cannot
    // carry it ([nullPushOps]).
    nullPushOps(expr)?.let { return it }
    if (expr is IrGetValue) {
      val idx = scope.enclosingParams.indexOfFirst { it.symbol == expr.symbol }
      if (idx >= 0) return listOf(OP_LOAD_PARAM, idx)
      scope.localSlots[expr.symbol]?.let { return listOf(OP_LOAD_LOCAL, it) }
      // An outer stored local read from nested content: capture the outer slot (relayed from further out) and load it
      // as an extra parameter (`params + caps`, op-38/39).
      scope.captureOfValue(expr.symbol)?.let { return listOf(OP_LOAD_PARAM, it) }
      return null // a `var`, or a value no enclosing frame binds
    }
    // Theme-token chains open with OP_CONSUME_COMPOSITION_LOCAL, which needs the composer: not in plain bodies.
    if (!scope.plainLambda) stackedChainOps(expr, hops = 0)?.let { return it }
    if (expr is IrCall) {
      scope.delegatedReadOps[expr.symbol]?.let { return it }
      // An outer delegated read (`textColor` where `val textColor by animateColorAsState(…)` is in the enclosing body):
      // capture the delegate slot (the live State, never a `.value` snapshot) and rewrite the hop's head to the
      // extra-param load. Both delegate paths pin the hop shape `[OP_LOAD_LOCAL, slot, OP_INVOKE_GETTER, id]`.
      scope.captureOfDelegateRead(expr.symbol)?.let { return it }
    }
    // Singleton token reads first (the short zero-argument form), then the generalized getter hop, the Modifier chain
    // and factories, in [argSource]'s order. [getterHops] threads the consecutive-hop bound through receiver recursion.
    singletonReadOps(expr)?.let { return it }
    privateValReadOps(expr)?.let { return it }
    listOfLiteralOps(expr, scope, getterHops)?.let { return it }
    setOfLiteralOps(expr, scope, getterHops)?.let { return it }
    // The `@Composable` twin of the singleton `val` read (`AppTheme.colors`) as a zero-argument op-14 value EXIT, right
    // after its non-composable twin and before the op-11 hop that dereferences its result. op-14 value EXITs and
    // remember slots need the live composer, so they are gated out of plain bodies (mirroring the runtime validator's
    // `plainMode` allowlist).
    if (!scope.plainLambda) composableSingletonGetterOps(expr)?.let { return it }
    if (!scope.plainLambda) composableZeroArgFnCallOps(expr)?.let { return it }
    // A remembered value in value position (chain receiver or nested argument).
    if (!scope.plainLambda) rememberedValuePushOps(expr, scope)?.let { return it }
    stateValueGetterHopOps(expr, scope)?.let { return it } // direct State.value reads
    memberGetterHopOps(expr, scope, getterHops)?.let { return it }
    modifierChainOps(expr, scope)?.let { return it }
    functionValueInvokeOps(expr, scope)?.let { return it }
    pureFactoryCallOps(expr, scope)?.let { return it }
    // A curated receiver-only value EXIT as a nested value: the direct `.value` read of
    // `flow.collectAsStateWithLifecycle()`, whose `.value` hop recurses back here through memberGetterHopOps' receiver.
    if (!scope.plainLambda) composableValueCallOps(expr, scope)?.let { return it }
    // A Compose Multiplatform resource read as a nested value (`Text(stringResource(Res.string.x))`); its accessor
    // argument resolves through singletonReadOps, so it does not recurse here.
    if (!scope.plainLambda) resourceValueCallOps(expr, scope)?.let { return it }
    // An `animate*AsState(target)` read as a nested value (`Text(color = animateColorAsState(…).value)`, or the
    // delegate init in [appendDelegatedLocal]), grouped with the other value EXITs.
    if (!scope.plainLambda) animateAsStateValueCallOps(expr, scope)?.let { return it }
    // The Flow-receiver argument-carrying collect EXIT as a nested value (a direct `.value` read of
    // `flow.collectAsStateWithLifecycle(initial)`).
    if (!scope.plainLambda) flowArgValueCallOps(expr, scope)?.let { return it }
    // Any other `@Composable` value call with arguments or a receiver, after every path that owns one.
    if (!scope.plainLambda) composableArgValueCallOps(expr, scope)?.let { return it }
    // A value conditional (`if (c) A else B`, a `when` expression, an elvis) whose branches are single non-composable
    // values. Self-cleaning: a failed attempt drops its own staged consts.
    letValueOps(expr, scope, getterHops)?.let { return it }
    ifValueOps(expr, scope, getterHops)?.let { return it }
    elvisOps(expr, scope)?.let { return it }
    // A Boolean comparison as a value (`selected == item` as an argument), reusing the condition grammar's compare ops.
    // Limited to the `==`/`!` shapes so conditionPushOps' bare-Boolean fall-through (which calls stackablePushOps)
    // cannot recurse.
    if (expr is IrCall && (eqOperands(expr) != null || isBooleanNot(expr))) {
      conditionPushOps(expr, scope)?.let { return it }
    }
    // A constructor call (`SolidColor(c)`, `AnnotatedString(t)`), registered like an op-13 factory under
    // `"<classFq>.<init>(<tokens>)"` (`<` cannot occur in an identifier, so the ids are disjoint from function ids).
    // Mirrored by the registrar's constructor collection.
    ctorCallOps(expr, scope)?.let { return it }
    typeOperatorOps(expr, scope, getterHops)?.let { return it }
    // A suspend lambda literal (`LaunchedEffect`'s block, or a suspend-taking plain call's argument) as op-42, before
    // makeLambdaOps, which takes one that awaits; the note is saved first, as in the argument ladder.
    val noteBeforeData = scope.conversion.pending
    suspendLambdaOps(expr, scope)?.let { return it }
    // An n-ary non-suspend lambda as data (op-47), superseding op-19 when the body converts under the plain grammar (an
    // edited body then re-encodes without foreign ids). Refusals fall through to op-19. Legal inside plain bodies too:
    // op-47 is in the runtime's plain allowlist, unlike op-19.
    plainLambdaNOps(expr, scope)?.let { return it }
    // op-19 for a non-composable lambda literal in a stack position (`Modifier.clickable(onClick = { … })`). Last, and
    // staging-neutral (the fingerprint is an inline operand and capture pushes are loads only). Plain bodies skip it:
    // op-19 is outside the runtime's plain allowlist.
    if (scope.plainLambda) return null
    makeLambdaOps(expr, scope)?.let {
      // op-19 recovered what op-47 refused (see the arg ladder's twin).
      scope.conversion.pending = noteBeforeData
      return it
    }
    noteLambdaRefusal(expr, scope, noteBeforeData)
    return null
  }

  // ───────────────────────────── value conditionals (if/when/elvis) ─────────────────────────────

  /**
   * A value conditional in single-value position (`if (c) A else B`, or a `when` expression) whose branches are all
   * stackable single values, emitted as `[<condition push>, OP_IF_VALUE, thenNestedConstIdx, elseNestedConstIdx]`; or
   * null. A two-branch `if`/`else` maps to one op-22; a longer `when` folds right-associatively into nested op-22s
   * (`when { a -> X; b -> Y; else -> Z }` = `if (a) X else (if (b) Y else Z)`).
   *
   * Each branch value becomes a nested value stream ([branchValueStream]) that the runtime runs in the same frame, so
   * it may read the enclosing parameters and locals (`if (isDark) partner.logoUrlDark else partner.logoUrlLight`). The
   * condition is pushed by [conditionPushOps]. Self-cleaning on failure.
   */
  private fun ifValueOps(expr: IrExpression, scope: BodyScope, getterHops: Int): List<Int>? {
    // `x?.y` lowers to the same shape as a subject `when`:
    // `{ val tmp = x; when { tmp == null -> null; else -> tmp.y } }`.
    if (expr is IrBlock && (expr.origin == IrStatementOrigin.WHEN || expr.origin == IrStatementOrigin.SAFE_CALL)) {
      return whenSubjectValueOps(expr, scope, getterHops)
    }
    val whenExpr = expr as? IrWhen ?: return null
    // An `if`/`when` expression always has an else (its type is non-Unit); a statement `if` with no else has
    // Unit type and is not in a value position, so it never reaches here. Require ≥ 2 branches, last = else.
    val branches = whenExpr.branches
    if (branches.size < 2) return null
    if (branches.last() !is IrElseBranch) return null // no else: not a value expression
    return whenChainOps(branches, 0, scope, getterHops)
  }

  /**
   * The subject form `when (subject) { A -> … }` in value position (`painterResource(when (theme) { … })`): K2's
   * `IrBlock(origin = WHEN) { val tmp0_subject = <subject>; IrWhen }`, bound as the statement path binds it
   * ([appendWhenSubjectBlock]): each temp's push and `[OP_STORE_LOCAL, slot]`, registered in [BodyScope.localSlots] so
   * the lowered `tmp0_subject == A` conditions read it, then the trailing IrWhen's op-22 chain. Net one value.
   * Self-cleaning, like [reorderBlockPushOps].
   */
  private fun whenSubjectValueOps(block: IrBlock, scope: BodyScope, getterHops: Int): List<Int>? {
    val statements = block.statements
    if (statements.size < 2) return null
    val mark = scope.stagedMark()
    val ops = ArrayList<Int>()
    for (i in 0 until statements.size - 1) {
      val tmp = statements[i] as? IrVariable
      val push = tmp?.initializer?.let { stackablePushOps(it.unwrapImplicit(), scope) }
      if (tmp == null || push == null) {
        scope.dropStagedTo(mark)
        return null
      }
      val slot = scope.allocSlot()
      ops += push
      ops += OP_STORE_LOCAL
      ops += slot
      scope.localSlots[tmp.symbol] = slot
    }
    val chain = (statements.last() as? IrWhen)?.let { ifValueOps(it, scope, getterHops) } ?: run {
      scope.dropStagedTo(mark)
      return null
    }
    return ops + chain
  }

  /**
   * `x.let { v -> <value> }` in value position (`session.startsInMinutes?.let { count -> … }`). `let` is inline, so its
   * lambda runs in the caller's frame: the receiver's push and `[OP_STORE_LOCAL, slot]` bind the lambda's parameter,
   * whose reads become `OP_LOAD_LOCAL slot`, then the body's value. Only a body that is one value (a single
   * `return <expr>` to the lambda itself); statements before it bail. Self-cleaning.
   */
  private fun letValueOps(expr: IrExpression, scope: BodyScope, getterHops: Int): List<Int>? {
    val call = expr as? IrCall ?: return null
    val fn = call.symbol.owner
    if (fn.name.asString() != "let" || fn.packageFqName() != "kotlin" || !fn.isInline) return null
    val receiver = call.extensionReceiverArgument()?.unwrapImplicit() ?: return null
    val block = fn.sourceValueParams().singleOrNull()?.let { call.argumentFor(it) }?.unwrapImplicit() as? IrFunctionExpression
      ?: return null
    val lambda = block.function
    val param = lambda.parameters.singleOrNull { it.kind == IrParameterKind.Regular } ?: return null
    if (lambda.parameters.size != 1) return null
    val ret = (lambda.body as? IrBlockBody)?.statements?.singleOrNull() as? IrReturn ?: return null
    if (ret.returnTargetSymbol != lambda.symbol) return null
    val mark = scope.stagedMark()
    val receiverOps = stackablePushOps(receiver, scope, getterHops) ?: run {
      scope.dropStagedTo(mark)
      return null
    }
    val slot = scope.allocSlot()
    scope.localSlots[param.symbol] = slot
    val valueOps = stackablePushOps(ret.value.unwrapImplicit(), scope, getterHops) ?: run {
      scope.localSlots.remove(param.symbol)
      scope.dropStagedTo(mark)
      return null
    }
    return receiverOps + listOf(OP_STORE_LOCAL, slot) + valueOps
  }

  /**
   * Folds [branches] from index [from] into a right-associative op-22 chain. The branch at [from] is a real
   * condition/result pair; everything after it is this level's else (the tail chain, or the final [IrElseBranch]'s
   * result). Returns the push ops (condition, op-22 and branch const indices), or null. Consts are staged, so a partial
   * fold leaves no residue.
   */
  private fun whenChainOps(
    branches: List<IrBranch>,
    from: Int,
    scope: BodyScope,
    getterHops: Int,
  ): List<Int>? {
    // Only the final else branch remains: its result is the value.
    if (from == branches.size - 1) {
      val elseBranch = branches[from]
      if (elseBranch !is IrElseBranch) return null
      val result = elseBranch.result.unwrapImplicit().unwrapBracedArm()
      // An exhaustive `when`'s synthetic else is unreachable for every input the check admitted (the statement path
      // encodes it as nothing, [isNoWhenBranchMatched]); in value position it still owes one value, never read.
      if (isNoWhenBranchMatched(result)) return listOf(OP_PUSH_NULL)
      return stackablePushOps(result, scope, getterHops)
    }
    val branch = branches[from]
    if (branch is IrElseBranch) return null // an else before the last branch is malformed
    val condOps = conditionPushOps(branch.condition.unwrapImplicit(), scope) ?: return null
    val mark = scope.stagedMark()
    // The then value becomes its own nested value stream (shared parameter and local space).
    val thenStream = branchValueStream(branch.result.unwrapImplicit().unwrapBracedArm(), scope)
      ?: run {
        scope.dropStagedTo(mark)
        return null
      }
    // The else is the rest of the chain, converted to a net +1 value stream.
    val elseStream = branchChainStream(branches, from + 1, scope, getterHops)
      ?: run {
        scope.dropStagedTo(mark)
        return null
      }
    val thenIdx = scope.stageConst(Const.Nested(thenStream))
    val elseIdx = scope.stageConst(Const.Nested(elseStream))
    return condOps + listOf(OP_IF_VALUE, thenIdx, elseIdx)
  }

  /**
   * The else of a `when`-chain level (branches [from] onward) as a net +1 value stream sharing the enclosing parameter
   * and local space: the final [IrElseBranch]'s result, or a nested op-22 chain. Null means bail.
   */
  private fun branchChainStream(
    branches: List<IrBranch>,
    from: Int,
    scope: BodyScope,
    getterHops: Int,
  ): OpStreamModel? {
    val branchScope = childBranchScope(scope)
    val ops = whenChainOps(branches, from, branchScope, getterHops) ?: return null
    branchScope.commitStaged()
    branchScope.ops += ops
    return OpStreamModel(branchScope.ops.toIntArray(), branchScope.consts, scope.enclosingParams.size)
  }

  /**
   * Converts one branch's value [expr] into a nested value stream that pushes exactly one value, or null. The branch
   * runs in the same frame (`execOps` with the enclosing stack, locals and parameters), so its `OP_LOAD_PARAM i` and
   * `OP_LOAD_LOCAL slot` indices are the enclosing body's, hence [childBranchScope].
   */
  private fun branchValueStream(expr: IrExpression, scope: BodyScope): OpStreamModel? {
    val branchScope = childBranchScope(scope)
    val push = stackablePushOps(expr, branchScope) ?: return null
    branchScope.commitStaged()
    branchScope.ops += push
    return OpStreamModel(branchScope.ops.toIntArray(), branchScope.consts, scope.enclosingParams.size)
  }

  /**
   * A child [BodyScope] for a conditional branch stream (value or composable): the same enclosing parameters, home and
   * inline state, a copy of the parent's local bindings (so an outer stored local reads the slot the runtime's shared
   * `locals` holds), and the parent's shared [SlotSpace], [CaptureSpace] and [ConversionState]. Its own [BodyScope.ops]
   * and [consts] make it a separate nested stream.
   *
   * The shared [SlotSpace] makes a composable branch safe: it may declare `val x = …` and runs in the same frame, so a
   * per-branch allocator restarting at 0 would overwrite the enclosing body's slot 0. The shared [CaptureSpace] applies
   * the same argument to outer captures resolved inside an arm (`Container { if (c) Sink(outerLocal) }`), which must be
   * pushed at the frame-owning content scope's call site with frame-consistent indices (see [CaptureSpace]).
   */
  private fun childBranchScope(scope: BodyScope): BodyScope =
    BodyScope(
      scope.enclosingParams,
      scope.home,
      scope.conversion,
      scope.slots, // same runtime frame ⇒ same slot space
      scope.captures, // same runtime frame ⇒ same capture registry (see [CaptureSpace])
      scope.inlineDepth,
      scope.inProgressInlineKeys,
      // A branch inside a plain suspend-lambda body stays plain (mirroring the validator's `plainMode` in branches).
      // The outer link is forwarded so a lambda nested in the arm, and the arm's own outer reads, resolve captures into
      // the shared registry.
      outer = scope.outer,
      plainLambda = scope.plainLambda,
      exitTarget = scope.exitTarget,
      memoSlots = scope.memoSlots,
    ).also {
      it.localSlots.putAll(scope.localSlots)
      it.delegatedReadOps.putAll(scope.delegatedReadOps)
      // Write recipes fork with the frame like the read hops, so an arm-nested suspend lambda writing an enclosing
      // delegate (`if (!requested) { Effect { requested = true } }`) resolves through this copy.
      it.delegatedWriteOps.putAll(scope.delegatedWriteOps)
    }

  // ───────────────────────────── composable conditionals (`if`/`when` that emit composables) ─────────────────────

  /**
   * The branch group key. Compose identifies a replace group by its key, so a branch key must be:
   *  1. distinct between the two arms of one `if`: on a condition flip the composer sees a different key at that
   *     position, so it removes the old arm's slots and inserts the new arm's instead of reusing them;
   *  2. distinct from every other conditional in the stream: an op-20 expansion or a content stream can place its
   *     groups as siblings of the enclosing body's, and Compose's sibling lookup is key-based;
   *  3. stable across an edit, or the reload discards the state inside the branch. So the key comes from neither the
   *     branch content (any edit would move it) nor the source offset (whitespace would), but from the branch's ordinal
   *     in the conversion walk.
   *
   * [ordinal] is allocated pre-order from [ConversionState.nextBranchOrdinal] and advanced only by a composable
   * conditional, so editing literals, adding or removing calls, adding a value `if` or reformatting leaves every key
   * alone. Adding or removing a composable conditional shifts the ordinals after it, and a moved arm with the same
   * own-slot layout would then re-enter its neighbour's group and state; [elementBranchKey] fixes that, and this
   * ordinal form remains what `elementKeys` off emits.
   */
  private fun branchGroupKey(ordinal: Int, thenArm: Boolean): Int =
    (HOTSWAN_IF_KEY_PREFIX + ordinal + if (thenArm) "|then" else "|else").hashCode()

  /**
   * The branch group key named by the element (the arm's condition, [conditionFingerprint], and its [occurrence] among
   * the conversion's conditionals with that condition) instead of a position. An arm inserted above others takes a key
   * of its own, so Compose re-creates the arms below instead of handing each its neighbour's state (a reset, never a
   * transfer), and an unchanged arm keeps its key wherever it moves. The occurrence keeps requirement 2 above; editing
   * an arm's condition re-creates that arm, the price of naming it by its condition.
   */
  private fun elementBranchKey(element: String, occurrence: Int, thenArm: Boolean): Int =
    (HOTSWAN_IF_KEY_PREFIX + "e:" + element + "#" + occurrence + if (thenArm) "|then" else "|else").hashCode()

  /**
   * [expression] rendered by its structure: callees by name, constants by value, variables by name, type tests, and the
   * `when`s that `&&`/`||`/`?.` lower to. It reads IR, not source text, because an op-20 expansion converts a callee
   * from another file, and it ignores formatting and comments. Depth-bounded; never a compiler type's `toString()` (the
   * oldest supported Kotlin has none).
   */
  private fun conditionFingerprint(expression: IrExpression?, depth: Int = 0): String {
    if (expression == null) return "_"
    if (depth > MAX_CONDITION_FINGERPRINT_DEPTH) return "~"
    fun sub(e: IrExpression?) = conditionFingerprint(e, depth + 1)

    // A compiler temporary (`tmp0_subject` of `when (x)`, `tmp0_safe_receiver` of `?.`) is named by what it holds: its
    // name is a per-function counter, which would make `when (a)` and `when (b)` one element and renumber every later
    // one when a temporary is added above.
    fun temporary(v: IrVariable?): IrExpression? =
      v?.takeIf { it.origin == IrDeclarationOrigin.IR_TEMPORARY_VARIABLE && !it.isVar }?.initializer
    return when (val e = expression.unwrapImplicit()) {
      is IrConst -> "k:" + (e.value?.let { v -> v::class.simpleName + "=" + v } ?: "null")
      is IrGetValue -> temporary(e.symbol.owner as? IrVariable)?.let { "tmp(" + sub(it) + ")" }
        ?: ("v:" + e.symbol.owner.name.asString())
      is IrGetObjectValue -> "o:" + e.symbol.owner.fqNameWhenAvailable?.asString()
      is IrGetEnumValue ->
        "e:" + (e.symbol.owner.parent as? IrClass)?.fqNameWhenAvailable?.asString() + "." + e.symbol.owner.name.asString()
      is IrGetField -> "f:" + e.symbol.owner.name.asString() + "(" + sub(e.receiver) + ")"
      is IrCall ->
        "c:" + (e.symbol.owner.fqNameWhenAvailable?.asString() ?: e.symbol.owner.name.asString()) +
          e.arguments.joinToString(",", "(", ")") { sub(it) }
      is IrTypeOperatorCall ->
        "t:" + e.operator.name + ":" + e.typeOperand.classFqName?.asString() + "(" + sub(e.argument) + ")"
      is IrWhen -> "w:" + e.branches.joinToString(";") { sub(it.condition) + "->" + sub(it.result) }
      is IrBlock -> "b:" + e.statements.joinToString(";") { st ->
        when (st) {
          is IrVariable -> if (temporary(st) != null) "let=" + sub(st.initializer) else "let:" + st.name.asString() + "=" + sub(st.initializer)
          is IrExpression -> sub(st)
          else -> "s"
        }
      }
      else -> "?"
    }
  }

  /**
   * A statement `if`/`when` that conditionally emits composables (`if (expanded) Details() else Summary()`,
   * `if (loading) Spinner()`): `[<condition push>, OP_IF, thenKey, thenNestedConstIdx, elseKey, elseNestedConstIdx]`.
   * The runtime brackets the chosen arm in `startReplaceGroup(key)`/`endReplaceGroup()`, as the Compose compiler lowers
   * such an `if`. Each arm is a nested net-0 statement stream ([composableBranchStream]) with the full statement
   * vocabulary; a multi-arm `when` folds right-associatively into nested op-29s, and a one-armed `if` gets an empty
   * else stream (still its own keyed group, like the compiler's), so flipping the condition off removes the arm
   * cleanly.
   *
   * @return false means bail (self-cleaning: a failed attempt drops the consts it staged).
   */
  private fun appendComposableWhen(whenExpr: IrWhen, scope: BodyScope): Boolean {
    if (whenExpr.branches.isEmpty()) return false
    val mark = scope.stagedMark()
    val ops = composableWhenChainOps(whenExpr.branches, 0, scope, whenExpr)
    if (ops == null) {
      scope.dropStagedTo(mark)
      return false
    }
    scope.commitStaged()
    scope.ops += ops
    return true
  }

  /**
   * Folds [branches] from index [from] into a right-associative op-29 chain (`when { a -> A(); b -> B(); else -> C() }`
   * = `if (a) A() else (if (b) B() else C())`). The branch at [from] is a real condition/result pair; everything after
   * is this level's else. Returns the ops (condition push, op-29, keys and branch const indices), or null. Consts are
   * staged; the caller drops them on failure.
   */
  private fun composableWhenChainOps(
    branches: List<IrBranch>,
    from: Int,
    scope: BodyScope,
    whenExpr: IrWhen? = null,
  ): List<Int>? {
    val branch = branches[from]
    if (branch is IrElseBranch) return null // a bare `else` with no preceding condition is malformed
    val condOps = conditionPushOps(branch.condition.unwrapImplicit(), scope) ?: return null
    // Pre-order ordinal: this conditional is numbered before its arms, so numbering follows source order.
    val ordinal = scope.conversion.nextBranchOrdinal++
    // Under elementKeys the arm is named by its condition, also allocated pre-order.
    val element = if (scope.conversion.elementKeys) conditionFingerprint(branch.condition) else null
    val occurrence = element?.let { e -> (scope.conversion.branchOccurrences[e] ?: 0).also { scope.conversion.branchOccurrences[e] = it + 1 } }
    fun armKey(thenArm: Boolean): Int =
      if (element != null && occurrence != null) elementBranchKey(element, occurrence, thenArm) else branchGroupKey(ordinal, thenArm)
    val thenStream = composableBranchStream(branchStatements(branch.result), scope) ?: return null
    val elseStream = composableElseStream(branches, from + 1, scope) ?: return null
    val thenIdx = scope.stageConst(Const.Nested(thenStream))
    val elseIdx = scope.stageConst(Const.Nested(elseStream))
    if (whenExpr != null) {
      // Compose lowers the whole `when` to one group per arm, siblings. The fold matches that for the first arm, and
      // for the else when there is no second condition (the source's own `else`, or the empty one Compose appends to a
      // one-armed `if`). Past that the fold nests where Compose does not, so nothing is anchored.
      scope.anchor(GROUP_ANCHOR_ARM, whenExpr.startOffset, whenExpr.endOffset, 0, armKey(true))
      val elseMatches = branches.size == 1 || (branches.size == 2 && branches[1] is IrElseBranch)
      if (elseMatches) {
        scope.anchor(GROUP_ANCHOR_ARM, whenExpr.startOffset, whenExpr.endOffset, 1, armKey(false))
      }
    }
    return condOps +
      listOf(OP_IF, armKey(true), thenIdx, armKey(false), elseIdx)
  }

  /**
   * This level's else stream: the final `else` arm's statements, the rest of the `when` chain as a nested op-29, or,
   * when the source has no `else` at all (`if (c) A()`, or a `when` whose arms are all conditional), an empty stream,
   * which the runtime still wraps in its own keyed replace group so flipping the condition off removes the arm cleanly.
   * Null means bail.
   */
  private fun composableElseStream(
    branches: List<IrBranch>,
    from: Int,
    scope: BodyScope,
  ): OpStreamModel? {
    if (from >= branches.size) {
      return OpStreamModel(IntArray(0), emptyList(), scope.enclosingParams.size)
    }
    val branch = branches[from]
    if (branch is IrElseBranch && from == branches.size - 1) {
      return composableBranchStream(branchStatements(branch.result), scope)
    }
    val branchScope = childBranchScope(scope)
    val ops = composableWhenChainOps(branches, from, branchScope) ?: return null
    branchScope.commitStaged()
    branchScope.ops += ops
    return OpStreamModel(branchScope.ops.toIntArray(), branchScope.consts, scope.enclosingParams.size)
  }

  /**
   * One arm's statements as a net-0 nested stream sharing the enclosing parameter, local and slot space
   * ([childBranchScope]), since the runtime runs an arm in the same frame. Null means bail.
   *
   * A `return` in an arm is an early return, never the tail `appendStatement` drops: read as one, the interpreter would
   * run the arm and continue after the conditional, rendering what the real body skips (`if (…) return`). As the arm's
   * last statement, aimed at the frame ([exitsFrame]), it becomes [OP_RETURN]; anywhere else it bails.
   */
  private fun composableBranchStream(statements: List<IrStatement>, scope: BodyScope): OpStreamModel? {
    val branchScope = childBranchScope(scope)
    for (stmt in statements) {
      // The arm's first `return` ends it (what follows is unreachable): aimed at the frame it becomes [OP_RETURN], and
      // the runtime closes this arm's group on the way out; aimed anywhere else it refuses.
      if (stmt is IrReturn) {
        if (!exitsFrame(stmt, scope)) return null
        branchScope.ops += OP_RETURN
        break
      }
      if (!appendStatement(stmt, branchScope)) {
        // else this reports CONDITIONAL_UNSUPPORTED for the branch statement's actual cause
        noteInnerBail(stmt, branchScope)
        return null
      }
    }
    branchScope.commitStaged()
    return OpStreamModel(branchScope.ops.toIntArray(), branchScope.consts, scope.enclosingParams.size)
  }

  /**
   * The statements of one arm. A braced arm (`if (c) { A(); B() }`) lowers to an [IrBlock] without origin; a
   * single-expression arm is the expression itself. A block with an origin (an elvis, a reordering block, a safe call)
   * is one expression, never a statement list, so it passes through whole to the [appendStatement] walk.
   */
  private fun branchStatements(result: IrExpression): List<IrStatement> {
    val e = result.unwrapImplicit()
    if (e is IrBlock && e.origin == null) return e.statements
    return listOf(e)
  }

  /**
   * Pushes a Boolean condition, or null (bail). Matched by the lowered callee, not the source origin, which the
   * frontend varies:
   *  - `!x` (`kotlin.Boolean.not()`): the receiver's push and `[OP_NOT]`. Kotlin lowers `a != b` to `not(EQEQ(a, b))`,
   *    which collapses to `[OP_CMP_NE]` (so `x != null` is `[push x, OP_PUSH_NULL, OP_CMP_NE]`);
   *  - `a == b` (the `kotlin.internal.ir.EQEQ` intrinsic): both operands' pushes and `[OP_CMP_EQ]`, a `null` operand as
   *    `[OP_PUSH_NULL]`;
   *  - a bare Boolean value (a parameter, local or stackable `Boolean`, such as `n > 0`): its [stackablePushOps].
   * Consts are staged by the operand pushes; the caller drops them on a later failure.
   */
  private fun conditionPushOps(cond: IrExpression, scope: BodyScope): List<Int>? {
    if (cond is IrCall) {
      // `!x` is Boolean.not(); its receiver is the negated condition.
      if (isBooleanNot(cond)) {
        val receiver = cond.dispatchReceiver?.unwrapImplicit() ?: return null
        // `a != b` = not(EQEQ(a, b)): collapse to OP_CMP_NE rather than CMP_EQ + NOT.
        eqOperands(receiver)?.let { (lhs, rhs) ->
          enumOrdinalEqOps(lhs, rhs, scope)?.let { return it + OP_CMP_NE } // see the CMP_EQ twin
          val lPush = comparandPushOps(lhs, scope) ?: return null
          val rPush = comparandPushOps(rhs, scope) ?: return null
          return lPush + rPush + OP_CMP_NE
        }
        val inner = conditionPushOps(receiver, scope) ?: return null
        return inner + OP_NOT
      }
      // `a == b`: the EQEQ intrinsic.
      eqOperands(cond)?.let { (lhs, rhs) ->
        // A private enum entry as one comparand (`when (ornament) { Dots -> … }` on a file-private enum):
        // [enumEntryOps] refuses the entry (no registrar in another file can reference it), so the pair becomes an
        // ordinal compare: the other side hops through the runtime-primed `kotlin.Enum.ordinal` getter and the entry
        // becomes its compile-time ordinal. Sound within an edit cycle: reordering the enum recompiles this module.
        enumOrdinalEqOps(lhs, rhs, scope)?.let { return it + OP_CMP_EQ }
        val lPush = comparandPushOps(lhs, scope) ?: return null
        val rPush = comparandPushOps(rhs, scope) ?: return null
        return lPush + rPush + OP_CMP_EQ
      }
    }
    // A bare Boolean value (a param/local/stackable single value). Only admit a Boolean-typed expression so a
    // non-Boolean stackable can't be mistaken for a condition.
    if (cond.type.isBoolean()) {
      return stackablePushOps(cond, scope)
    }
    return null
  }

  /** One comparand of an equality condition: `null` → [OP_PUSH_NULL], else the value's [stackablePushOps]. */
  private fun comparandPushOps(expr: IrExpression, scope: BodyScope): List<Int>? {
    val e = expr.unwrapImplicit()
    return nullPushOps(e) ?: stackablePushOps(e, scope)
  }

  /**
   * The ordinal-compare rewrite for an equality where one side is a private enum entry:
   * `[<other side>, OP_INVOKE_GETTER kotlin.Enum.ordinal, OP_LOAD_CONST <entry ordinal>]` (the caller appends
   * CMP_EQ/CMP_NE), or null when the shape does not apply (a public entry keeps the id route; two entries or a
   * non-stackable other side fall through).
   */
  private fun enumOrdinalEqOps(lhs: IrExpression, rhs: IrExpression, scope: BodyScope): List<Int>? {
    val l = lhs.unwrapImplicit()
    val r = rhs.unwrapImplicit()
    val (entrySide, otherSide) = when {
      l is IrGetEnumValue && r !is IrGetEnumValue -> l to r
      r is IrGetEnumValue && l !is IrGetEnumValue -> r to l
      else -> return null
    }
    if (enumEntryOps(entrySide) != null) return null // a public entry keeps the id route
    val ordinal = enumOrdinalOf(entrySide) ?: return null
    val mark = scope.stagedMark()
    val otherPush = stackablePushOps(otherSide, scope)
    if (otherPush == null) {
      scope.dropStagedTo(mark)
      return null
    }
    return otherPush +
      listOf(OP_INVOKE_GETTER, ENUM_ORDINAL_GETTER_ID) +
      listOf(OP_LOAD_CONST, scope.stageConst(Const.I(ordinal)))
  }

  /** Mirror of the runtime's primed universal getter (`HotSwanGetterRegistry.ENUM_ORDINAL`). */
  private val ENUM_ORDINAL_GETTER_ID: Int = "kotlin.Enum.ordinal".hashCode()

  /** The compile-time ordinal of [e]'s entry, or null (defensive: a detached entry). */
  private fun enumOrdinalOf(e: IrGetEnumValue): Int? {
    val entry = e.symbol.owner
    val enumClass = entry.parent as? IrClass ?: return null
    return enumClass.declarations.filterIsInstance<org.jetbrains.kotlin.ir.declarations.IrEnumEntry>()
      .indexOfFirst { it.symbol == e.symbol }
      .takeIf { it >= 0 }
  }

  /**
   * The `null` literal as a pushed value, `[OP_PUSH_NULL]`, or null when [expr] is not the literal. The const pool
   * models only typed literals ([literalConst] has no `Const` for null), so this is what makes
   * `Icon(icon, contentDescription = null)` convertible. The op has no operand and no id, so there is nothing for the
   * registrar to resolve and nothing staged in the const pool.
   *
   * Type soundness is the frontend's: an invoker slot is `args[i] as <declared param type>`, and Kotlin admits a `null`
   * literal only where that type is nullable. The one slot whose type is not the declared one is a generic callee's
   * (`T` erased to its bound), and a bare-`T` value parameter is not erasable, so such a call never converts
   * (`OpStreamProducerNullArgGoldenTest.BailGenericNullHost`). No later classifier in either ladder matches a bare
   * `IrConst`.
   */
  private fun nullPushOps(expr: IrExpression): List<Int>? {
    val e = expr.unwrapImplicit()
    return if (e is IrConst && e.value == null) listOf(OP_PUSH_NULL) else null
  }

  /** True iff [call] is the `kotlin.Boolean.not()` operator (the `!x` / `a != b` negation the frontend emits). */
  private fun isBooleanNot(call: IrCall): Boolean {
    val callee = call.symbol.owner
    if (callee.name.asString() != "not") return false
    val recv = callee.parameters.firstOrNull { it.kind == IrParameterKind.DispatchReceiver } ?: return false
    return recv.type.isBoolean()
  }

  /**
   * If [expr] is the `kotlin.internal.ir.EQEQ` structural-equality intrinsic, returns its `(lhs, rhs)` operands, else
   * null. `==`, `!=`, `== null` and `!= null` all lower through this two-argument intrinsic (a `!=` is wrapped in a
   * `not(...)` the caller unwraps). Matched by the intrinsic's simple name, independent of origin.
   */
  private fun eqOperands(expr: IrExpression): Pair<IrExpression, IrExpression>? {
    val call = expr.unwrapImplicit() as? IrCall ?: return null
    if (call.symbol.owner.name.asString() != "EQEQ") return null
    val args = call.symbol.owner.sourceValueParams()
    if (args.size != 2) return null
    val lhs = call.argumentFor(args[0]) ?: return null
    val rhs = call.argumentFor(args[1]) ?: return null
    return lhs to rhs
  }

  /**
   * The elvis operator `a ?: b` in single-value position, lowered to
   * `IrBlock(origin = ELVIS) { val tmp = a; when { tmp == null -> b; else -> tmp } }`. Emitted as
   * `[<push a>, OP_ELVIS, elseNestedConstIdx]`, the else stream pushing `b` (or ending the frame for `x ?: return`);
   * `a` is evaluated once (the runtime peeks the stack top). Null means bail.
   */
  private fun elvisOps(expr: IrExpression, scope: BodyScope): List<Int>? {
    if (expr !is IrBlock || expr.origin != IrStatementOrigin.ELVIS) return null
    val statements = expr.statements
    if (statements.size != 2) return null
    val tmp = statements[0] as? IrVariable ?: return null
    val lhs = tmp.initializer?.unwrapImplicit() ?: return null // `a`
    val whenExpr = statements[1] as? IrWhen ?: return null
    // The first branch's result is `b` (the fallback when `a == null`).
    val firstBranch = whenExpr.branches.firstOrNull() ?: return null
    val fallback = firstBranch.result.unwrapImplicit() // `b`
    if (fallback is IrReturn && !exitsFrame(fallback, scope)) return null
    val aPush = stackablePushOps(lhs, scope) ?: return null
    val mark = scope.stagedMark()
    // `x ?: return` exits instead of pushing a fallback.
    val elseStream = if (fallback is IrReturn) {
      OpStreamModel(intArrayOf(OP_RETURN), emptyList(), scope.enclosingParams.size)
    } else {
      branchValueStream(fallback, scope)
    } ?: run {
      scope.dropStagedTo(mark)
      return null
    }
    val elseIdx = scope.stageConst(Const.Nested(elseStream))
    return aPush + listOf(OP_ELVIS, elseIdx)
  }

  /**
   * A Modifier chain (`Modifier.padding(16.dp).fillMaxWidth()`, `modifier.then(…)`, or the bare `Modifier` companion)
   * as ops netting one pushed `Modifier`, or null (bail). The root companion (an [IrGetObjectValue] of
   * `androidx.compose.ui.Modifier.Companion`) emits the zero-argument registered invoke
   * `[OP_INVOKE_REGISTERED, hash("androidx.compose.ui.Modifier.Companion()"), 0]`; each link, a plain call returning
   * `androidx.compose.ui.Modifier` (op-13 threads no composer), emits its receiver, supplied arguments and
   * `[OP_INVOKE_REGISTERED, fnId, argCount]` through [registeredCallOps]. Self-cleaning: a failed attempt drops the
   * consts it staged.
   */
  private fun modifierChainOps(expr: IrExpression, scope: BodyScope): List<Int>? {
    if (expr is IrGetObjectValue && expr.type.classFqName?.asString() == MODIFIER_COMPANION_FQN) {
      return listOf(OP_INVOKE_REGISTERED, MODIFIER_COMPANION_ROOT_ID, 0)
    }
    val call = expr as? IrCall ?: return null
    val callee = call.symbol.owner
    if (callee.isComposable()) return null // op-13 threads no composer
    if (callee.returnType.classFqName?.asString() != MODIFIER_FQN) return null // Modifier factories only
    val mark = scope.stagedMark()
    val ops = registeredCallOps(call, OP_INVOKE_REGISTERED, scope)
    if (ops == null) scope.dropStagedTo(mark)
    return ops
  }

  /**
   * A view-model acquisition call ([VM_ACQUISITION_CALLEES]: `metroViewModel<VM>()`, `viewModel<VM>(…)`,
   * `koinViewModel<VM>()`, `hiltViewModel<VM>()`, …) as a per-call-site specialized op-14 value EXIT. The id mirrors
   * the registrar: `"<fqName><t1[,t2]>(<supplied source indices ascending>)"`; the reified type arguments are concrete
   * at every site, so both halves key the same specialization. Supplied arguments push in ascending source order (an
   * initializer or factory lambda rides op-19 with its captures); omitted parameters must have defaults, masked by bits
   * derived from the same indices on both halves. Null lets the curated ladder continue.
   */
  private fun vmAcquisitionCallOps(call: IrCall, scope: BodyScope): List<Int>? {
    val callee = call.symbol.owner
    val pkg = callee.packageFqName() ?: return null
    if ((pkg to callee.name.asString()) !in VM_ACQUISITION_CALLEES) return null
    val typeFqs = ArrayList<String>(call.typeArguments.size)
    for (t in call.typeArguments) {
      val tt = t ?: return null // a non-concrete type argument: no specialization
      typeFqs += tt.classFqName?.asString() ?: return null
      // The registrar bakes the full concrete type argument (nested arguments included) into its generated file, so any
      // classifier in the type tree that is not registrar-visible (a file-private view-model class, or
      // `Wrap<PrivateThing>`) is declined there; mirror that here or the id would be unregistered.
      if (!isRegistrarVisibleTypeTree(tt)) return null
    }
    val source = callee.sourceValueParams()
    val supplied = ArrayList<Int>()
    for ((i, p) in source.withIndex()) {
      if (call.argumentFor(p) != null) {
        supplied += i
      } else if (!p.hasDefaultValueCompat()) {
        return null // an omitted non-defaulted parameter cannot be masked
      }
    }
    val pkgName = "$pkg.${callee.name.asString()}"
    val id = "$pkgName<${typeFqs.joinToString(",")}>(${supplied.joinToString(",")})".hashCode()
    val mark = scope.stagedMark()
    val ops = ArrayList<Int>()
    for (i in supplied) {
      val push = stackablePushOps(call.argumentFor(source[i])!!.unwrapImplicit(), scope)
      if (push == null) {
        scope.dropStagedTo(mark)
        return null
      }
      ops += push
    }
    ops += OP_INVOKE_COMPOSABLE_VALUE
    ops += id
    ops += supplied.size
    return ops
  }

  /**
   * A value-returning registered `@Composable` call with a receiver only (`flow.collectAsStateWithLifecycle()`): the
   * receiver push and `[OP_INVOKE_COMPOSABLE_VALUE, id, 1]`, or null. The contract is the registrar's
   * (`ComposableThunkInjector.resolveCuratedValueExits`): `id = "<fqName>(<receiver type fqName>)".hashCode()`, and the
   * invoker serves the zero-user-argument shape only, masking every declared user parameter through `$default` so the
   * callee's own defaults (even `@Composable` ones such as `LocalLifecycleOwner.current`) run. Gates: a value-returning
   * `@Composable` other than `remember`; a top-level extension (no dispatch receiver), whose receiver class feeds the
   * id; every user parameter omitted and defaulted (a supplied one would be dropped); and membership in
   * [CURATED_RECEIVER_VALUE_EXITS]. The view-model acquisition family ([vmAcquisitionCallOps]) is tried first.
   */
  private fun composableValueCallOps(expr: IrExpression, scope: BodyScope): List<Int>? {
    val call = expr as? IrCall ?: return null
    val callee = call.symbol.owner
    if (!callee.isComposable()) return null
    if (callee.isCall(REMEMBER)) return null
    if (callee.returnType.classFqName?.asString() == UNIT_FQN) return null // value-returning only
    if (callee.parameters.any { it.kind == IrParameterKind.DispatchReceiver }) return null // top-level extension only
    // The view-model acquisition family, before the extension-receiver gate: these are receiverless top-level
    // functions.
    vmAcquisitionCallOps(call, scope)?.let { return it }
    val receiverParam = callee.parameters.firstOrNull { it.kind == IrParameterKind.ExtensionReceiver }
      ?: return null
    val receiverFq = receiverParam.type.classFqName?.asString() ?: return null
    // The shortlist gate: the registrar registers a curated list, so admitting any value-returning extension with
    // defaulted user parameters would emit ids nothing registers (see [CURATED_RECEIVER_VALUE_EXITS]). Every sibling
    // op-14 path is curated on both sides too.
    if (CURATED_RECEIVER_VALUE_EXITS.none { (pkg, name, recv) ->
        callee.packageFqName() == pkg && callee.name.asString() == name && receiverFq == recv
      }
    ) {
      return null
    }
    // The all-masked invoker contract: every declared user param must be omitted (and omittable).
    for (p in callee.sourceValueParams()) {
      if (call.argumentFor(p) != null) return null // a supplied user argument would be dropped
      if (!p.hasDefaultValueCompat()) return null // an omitted non-defaulted parameter cannot be masked
    }
    val pkg = callee.packageFqName() ?: return null
    val name = callee.name.asString()
    val id = "${if (pkg.isEmpty()) name else "$pkg.$name"}($receiverFq)".hashCode()
    val receiver = call.extensionReceiverArgument() ?: return null
    val mark = scope.stagedMark()
    val recvOps = stackablePushOps(receiver.unwrapImplicit(), scope)
    if (recvOps == null) {
      scope.dropStagedTo(mark)
      return null
    }
    return recvOps + listOf(OP_INVOKE_COMPOSABLE_VALUE, id, 1)
  }

  /**
   * A Compose Multiplatform resource read (`stringResource(Res.string.foo)`, `painterResource(Res.drawable.foo)`) as
   * the accessor push and `[OP_INVOKE_COMPOSABLE_VALUE, id, 1]`, or null. The op-14 value EXIT for a callee whose
   * resource is a regular value parameter rather than a receiver: that parameter plays the receiver role, so the id is
   * `"<fq>(<firstValueParamFq>)".hashCode()` and the registrar's value-param invoker feeds `args[0]` into it. Gates,
   * mirrored in the registrar's `CURATED_VALUE_PARAM_EXITS`: a curated callee below, exactly one source value parameter
   * and no vararg (so the `stringResource(resource, vararg formatArgs)` overload bails), and an argument that pushes as
   * a recognizable `Res.*` accessor ([resAccessorReadOps]). Self-cleaning.
   */
  private fun resourceValueCallOps(expr: IrExpression, scope: BodyScope): List<Int>? {
    val call = expr as? IrCall ?: return null
    val callee = call.symbol.owner
    if (!callee.isComposable()) return null
    val name = callee.name.asString()
    val pkg = callee.packageFqName()
    val resourceFq = when {
      pkg == COMPOSE_RESOURCES_PKG && name == STRING_RESOURCE_FN -> STRING_RESOURCE_FQN
      pkg == COMPOSE_RESOURCES_PKG && name == PAINTER_RESOURCE_FN -> DRAWABLE_RESOURCE_FQN
      // vectorResource(DrawableResource): ImageVector, the same single-required-parameter shape.
      pkg == COMPOSE_RESOURCES_PKG && name == VECTOR_RESOURCE_FN -> DRAWABLE_RESOURCE_FQN
      // rememberVectorPainter(image: ImageVector), the icon-render partner; registered alongside by the registrar.
      pkg == "androidx.compose.ui.graphics.vector" && name == "rememberVectorPainter" ->
        "androidx.compose.ui.graphics.vector.ImageVector"
      else -> return null
    }
    // No receiver, exactly one source value parameter and no vararg: the no-formatArgs overload only.
    if (callee.parameters.any { it.kind == IrParameterKind.DispatchReceiver || it.kind == IrParameterKind.ExtensionReceiver }) {
      return null
    }
    val valueParam = callee.sourceValueParams().singleOrNull() ?: return null
    if (valueParam.varargElementType != null) return null
    if (valueParam.type.classFqName?.asString() != resourceFq) return null
    val id = "$pkg.$name($resourceFq)".hashCode()
    val arg = call.argumentFor(valueParam)?.unwrapImplicit() ?: return null
    val mark = scope.stagedMark()
    val argOps = stackablePushOps(arg, scope)
    if (argOps == null) {
      scope.dropStagedTo(mark)
      return null
    }
    return argOps + listOf(OP_INVOKE_COMPOSABLE_VALUE, id, 1)
  }

  /**
   * An `animate*AsState(target)` read (`animateColorAsState(if (sel) A else B)`): the target push and
   * `[OP_INVOKE_COMPOSABLE_VALUE, id, 1]`, or null. The argument-carrying value EXIT: the supplied target travels as
   * `args[0]` while the trailing parameters (`animationSpec`, `label`, `finishedListener`, Float's
   * `visibilityThreshold`) are omitted and masked by the registrar's invoker. Gates, mirrored in the registrar's
   * `ANIMATE_AS_STATE_EXITS` resolution: a curated family ([ANIMATE_AS_STATE_FAMILIES]), `@Composable`, not
   * `@Deprecated` (the hidden label-less overload), no receiver; the first parameter is the curated target type and is
   * supplied; every later parameter is omitted and defaulted, except `animationSpec`, which may be supplied (the
   * two-argument variant `[target push][spec push][14, id2, 2]`); and the target pushes. The id is
   * `"<pkg>.<name>(<targetParamFq>)".hashCode()`. Self-cleaning.
   */
  private fun animateAsStateValueCallOps(expr: IrExpression, scope: BodyScope): List<Int>? {
    val call = expr as? IrCall ?: return null
    val callee = call.symbol.owner
    if (!callee.isComposable()) return null
    if (callee.annotations.any { it.type.classFqName?.asString() == DEPRECATED_FQN }) return null // the hidden overload
    if (callee.parameters.any {
        it.kind == IrParameterKind.DispatchReceiver || it.kind == IrParameterKind.ExtensionReceiver
      }
    ) {
      return null
    }
    val name = callee.name.asString()
    val pkg = callee.packageFqName() ?: return null
    val targetFq = ANIMATE_AS_STATE_FAMILIES
      .firstOrNull { it.first == pkg && it.second == name }?.third ?: return null
    val params = callee.sourceValueParams()
    val targetParam = params.firstOrNull() ?: return null
    if (targetParam.type.classFqName?.asString() != targetFq) return null // wrong target type
    if (call.argumentFor(targetParam) == null) return null // the target must be supplied
    // Every trailing parameter must be omitted and defaulted, except `animationSpec`, which may be supplied
    // (`animateColorAsState(target, animationSpec = tween(1000))`); any other supplied one would be dropped.
    var specArg: IrExpression? = null
    for (p in params.drop(1)) {
      val arg = call.argumentFor(p)
      if (arg != null) {
        if (p.name.asString() == "animationSpec" && specArg == null) {
          specArg = arg.unwrapImplicit()
          continue
        }
        return null // any other supplied trailing argument (label, finishedListener) would be dropped
      }
      if (!p.hasDefaultValueCompat()) return null // an omitted non-defaulted trailing parameter cannot be masked
    }
    val targetArg = call.argumentFor(targetParam)?.unwrapImplicit() ?: return null
    val mark = scope.stagedMark()
    val targetOps = stackablePushOps(targetArg, scope)
    if (targetOps == null) {
      scope.dropStagedTo(mark)
      return null
    }
    if (specArg == null) {
      val id = "${if (pkg.isEmpty()) name else "$pkg.$name"}($targetFq)".hashCode()
      return targetOps + listOf(OP_INVOKE_COMPOSABLE_VALUE, id, 1)
    }
    // The two-argument variant `[target push][spec push][14, id2, 2]`. The id folds the spec parameter's declared type,
    // mirrored in the registrar's spec-variant resolution, so the variants never collide.
    val specParam = params.first { it.name.asString() == "animationSpec" }
    val specFq = specParam.type.classFqName?.asString() ?: run {
      scope.dropStagedTo(mark)
      return null
    }
    val specOps = stackablePushOps(specArg, scope)
    if (specOps == null) {
      scope.dropStagedTo(mark)
      return null
    }
    val id2 = "${if (pkg.isEmpty()) name else "$pkg.$name"}($targetFq,$specFq)".hashCode()
    return targetOps + specOps + listOf(OP_INVOKE_COMPOSABLE_VALUE, id2, 2)
  }

  /**
   * A Flow-receiver argument-carrying collect EXIT (`flow.collectAsStateWithLifecycle(0f)`,
   * `flow.collectAsState(initial = x)`, [FLOW_ARG_VALUE_EXITS]):
   * `[receiver push][initial push][OP_INVOKE_COMPOSABLE_VALUE, id, 2]`, or null. `args[0]` is the Flow and `args[1]`
   * the initial value; every trailing parameter must be omitted and defaulted (a supplied `minActiveState` or `context`
   * would be dropped). Disjoint from the receiver-only path by receiver type (`Flow` here, `StateFlow` there). The id
   * folds the declared initial parameter's token ([loweredParamTypeName], `?<idx>` for a bare type parameter), mirrored
   * in the registrar's `resolveCuratedFlowArgValueExits`.
   *
   * The trailing declared parameter types must equal the pinned list (the third element of [FLOW_ARG_VALUE_EXITS]): the
   * id does not tell same-name overloads apart, so a call resolving to a non-curated overload must refuse here, as the
   * registrar's `resolveCuratedFlowArgTarget` does. Self-cleaning.
   */
  private fun flowArgValueCallOps(expr: IrExpression, scope: BodyScope): List<Int>? {
    val call = expr as? IrCall ?: return null
    val callee = call.symbol.owner
    if (!callee.isComposable()) return null
    if (callee.parameters.any { it.kind == IrParameterKind.DispatchReceiver }) return null
    val receiverParam = callee.parameters.firstOrNull { it.kind == IrParameterKind.ExtensionReceiver }
      ?: return null
    if (receiverParam.type.classFqName?.asString() != FLOW_FQN) return null
    val pkg = callee.packageFqName() ?: return null
    val name = callee.name.asString()
    val spec = FLOW_ARG_VALUE_EXITS.firstOrNull { it.first == pkg && it.second == name } ?: return null
    val params = callee.sourceValueParams()
    val initialParam = params.firstOrNull() ?: return null
    // The overload pin: the declared trailing parameter types must be exactly the curated list.
    if (params.drop(1).map { it.type.classFqName?.asString() } != spec.third) return null
    if (call.argumentFor(initialParam) == null) return null // the initial value must be supplied
    for (p in params.drop(1)) {
      if (call.argumentFor(p) != null) return null // a supplied trailing argument would be dropped
      if (!p.hasDefaultValueCompat()) return null // an omitted non-defaulted trailing parameter cannot be masked
    }
    val receiver = call.extensionReceiverArgument() ?: return null
    val initialArg = call.argumentFor(initialParam)?.unwrapImplicit() ?: return null
    val mark = scope.stagedMark()
    val recvOps = stackablePushOps(receiver.unwrapImplicit(), scope)
    if (recvOps == null) {
      scope.dropStagedTo(mark)
      return null
    }
    val initOps = stackablePushOps(initialArg, scope)
    if (initOps == null) {
      scope.dropStagedTo(mark)
      return null
    }
    val id = "$pkg.$name($FLOW_FQN,${initialParam.loweredParamTypeName()})".hashCode()
    return recvOps + initOps + listOf(OP_INVOKE_COMPOSABLE_VALUE, id, 2)
  }

  /**
   * The registered-factory call emitter (op-13 for [modifierChainOps] links and auto factories; op-14 receiver-only
   * calls use [composableValueCallOps]): `[receiver push?] [arg pushes…] [opcode, fnId, receiverCount + pushed]`, or
   * null.
   *  - Receivers push first (`args[0]`, then `args[1]` for a member extension) via [stackablePushOps]. A receiverless
   *    top-level factory (`tween(300)`) is admitted only under [allowReceiverless], with `args[0]` the first supplied
   *    argument.
   *  - Arguments push a positional prefix of the declared source parameters ending at the last supplied one; a trailing
   *    run of omitted defaulted parameters is absent (a shorter argCount; the invoker runs the callee's defaults, as in
   *    `.fillMaxWidth()`).
   *  - An omitted defaulted parameter followed by a supplied one (`padding(vertical = 1.dp)`) pushes the
   *    `[OP_PUSH_DEFAULT_OMITTED]` sentinel in its position, which the registrar's sentinel-masked invoker turns into
   *    an omitted slot. Only when the callee has at most [MAX_SENTINEL_MASKABLE_DEFAULTED] defaulted parameters (the
   *    registrar derives its ladder the same way); an omitted non-defaulted parameter (a vararg) bails.
   *  - Beyond that cap a mid omission takes the omitted-slot-keyed id ([omittedSlotFnId]) and pushes only the supplied
   *    arguments: the id names the exact omitted set, so the registrar serves it with one static call
   *    (`TextStyle.copy(lineHeight = …)` would otherwise need `2^17` subsets).
   *  - `fnId` is [registeredFnId], the declared-signature, receiver-first contract hash, or [omittedSlotFnId] over the
   *    same contract string on the omitted-slot path.
   */
  private fun registeredCallOps(
    call: IrCall,
    opcode: Int,
    scope: BodyScope,
    allowReceiverless: Boolean = false,
  ): List<Int>? {
    val callee = call.symbol.owner
    val fnId = registeredFnId(callee) ?: return null
    val dispatchIdx = callee.parameters.indexOfFirst { it.kind == IrParameterKind.DispatchReceiver }
    val extensionIdx = callee.parameters.indexOfFirst { it.kind == IrParameterKind.ExtensionReceiver }
    val ops = ArrayList<Int>()
    var receiverCount = 0
    // Dispatch receiver first, then extension receiver: either alone is `args[0]`; a member extension (`RowScope`'s
    // `Modifier.weight(…)`, whose dispatch receiver is the scope from the nested stream's `params[0]`) pushes both,
    // matching the registrar invoker's two-receiver layout (`buildFactoryInvokerLambda`). A non-curated
    // member-extension id resolves to nothing at install: coverage loss only, never a wrong call.
    for (receiverIdx in intArrayOf(dispatchIdx, extensionIdx)) {
      if (receiverIdx < 0) continue
      val receiver = call.arguments.getOrNull(receiverIdx) ?: return null
      ops += stackablePushOps(receiver.unwrapImplicit(), scope) ?: return null
      receiverCount++
    }
    if (receiverCount == 0 && !allowReceiverless) {
      return null // the chain-link contract requires a receiver
    }
    val params = callee.sourceValueParams()
    // The prefix ends at the last supplied argument; anything after it is dropped from argCount.
    var lastSupplied = -1
    for ((i, p) in params.withIndex()) if (call.argumentFor(p) != null) lastSupplied = i
    val defaultedCount = params.count { it.hasDefaultValueCompat() }
    // Beyond the sentinel cap a mid omission takes the omitted-slot-keyed id instead of bailing, gated on
    // [isAutoRegisterableFactory] because the registrar collects these shapes from that admission
    // ([omittedSlotShapes]). At or below the cap nothing changes.
    val hasMidOmission = params.withIndex().any { (i, p) -> i < lastSupplied && call.argumentFor(p) == null }
    val omittedSlotKeyed =
      hasMidOmission && defaultedCount > MAX_SENTINEL_MASKABLE_DEFAULTED && isAutoRegisterableFactory(callee)
    val omitted = ArrayList<Int>()
    var pushed = 0
    for ((i, p) in params.withIndex()) {
      val arg = call.argumentFor(p)
      if (arg == null) {
        if (!p.hasDefaultValueCompat()) return null // an omitted non-defaulted parameter (vararg)
        if (omittedSlotKeyed) {
          omitted += i // recorded in the id, nothing pushed (mid and trailing alike)
          continue
        }
        if (i > lastSupplied) continue // trailing omitted defaulted run: shorter argCount
        // Mid omission: sentinel-encodable only under the registrar's masked-ladder cap.
        if (defaultedCount > MAX_SENTINEL_MASKABLE_DEFAULTED) return null
        ops += OP_PUSH_DEFAULT_OMITTED
        pushed++
        continue
      }
      ops += stackablePushOps(arg.unwrapImplicit(), scope) ?: return null
      pushed++
    }
    ops += opcode
    ops += if (omittedSlotKeyed) {
      omittedSlotFnId(registeredContractString(callee) ?: return null, omitted)
    } else {
      fnId
    }
    ops += receiverCount + pushed
    return ops
  }

  /**
   * The registered-function id, `"<fqName>(<declared param type fqNames comma-joined, extension receiver first>)"`
   * hashed, without spaces, or null when unresolvable.
   *  - A top-level function's fqName is `<package>.<name>` from the [packageFqName] facade climb (its
   *    `fqNameWhenAvailable` carries the JVM file facade, `…layout.PaddingKt.padding`, which the contract must not
   *    contain; a klib has no facade).
   *  - A member (`Modifier.then`) uses its declaring class; the dispatch receiver type is not in the signature, though
   *    it is pushed as `args[0]`.
   *  - The extension receiver type leads; then the source value parameters, each through [loweredParamTypeName].
   * Examples: `"androidx.compose.foundation.layout.padding(androidx.compose.ui.Modifier,androidx.compose.ui.unit.Dp)"`,
   * `"androidx.compose.ui.Modifier.then(androidx.compose.ui.Modifier)"`.
   */
  private fun registeredFnId(callee: IrSimpleFunction): Int? =
    registeredContractString(callee)?.hashCode()

  /**
   * The unhashed contract string behind [registeredFnId], also the base of [omittedSlotFnId]. Mirrors
   * `ComposableThunkInjector.registeredContractIdString`.
   */
  private fun registeredContractString(callee: IrSimpleFunction): String? {
    val name = callee.name.asString()
    val hasDispatch = callee.parameters.any { it.kind == IrParameterKind.DispatchReceiver }
    val fq = if (hasDispatch) {
      val cls = (callee.parent as? IrClass)?.fqNameWhenAvailable?.asString() ?: return null
      "$cls.$name"
    } else {
      val pkg = callee.packageFqName() ?: return null
      if (pkg.isEmpty()) name else "$pkg.$name"
    }
    val types = ArrayList<String>()
    callee.parameters.firstOrNull { it.kind == IrParameterKind.ExtensionReceiver }
      ?.let { types += it.loweredParamTypeName() }
    callee.sourceValueParams().forEach { types += it.loweredParamTypeName() }
    return "$fq(${types.joinToString(",")})" + (filePrivateIdSuffix(callee) ?: return null)
  }

  /**
   * The omitted-slot-keyed registered id, `"<contract>@3,4,5,…".hashCode()`, the cap-free counterpart of the sentinel
   * mask. [omitted] lists every omitted source parameter index (mid and trailing) in ascending order, so the id pins
   * one exact call shape and the registrar emits one static call per shape
   * (`ComposableThunkInjector.buildOmittedSlotInvokerLambda` derives the same id from the same call site).
   */
  private fun omittedSlotFnId(contract: String, omitted: List<Int>): Int =
    "$contract@${omitted.joinToString(",")}".hashCode()

  // ───────────────────────────── member-getter hops off any stackable root ─────────────────────────────

  /**
   * A member-property read on any stackable receiver (`uiState.title`, `state.value.x`): the receiver's push and
   * `[OP_INVOKE_GETTER, getterId]`, or null. The receiver resolves through the full stackable vocabulary
   * ([stackablePushOps]), and the real getter re-executes on every recomposition through `HotSwanGetterRegistry`.
   * CompositionLocal-rooted chains are still classified first by [stackedChainOps].
   *
   * Admission mirrors the registrar's auto-getter collection in `ComposableThunkInjector` (a divergence is an
   * unregistered id, rejected at install): the getter takes exactly one receiver and is not `@Composable` (a composable
   * getter such as `AppTheme.colors` needs a composer the op-11 invoker lacks); the property is an immutable
   * public/internal `val`; and the receiver resolves to an anchor class ([getterHopAnchorClass]), the id owner and cast
   * target, visible through its whole enclosing chain. The receiver may be a dispatch receiver (anchored on the
   * declaring class) or an extension receiver (anchored on the receiver type, as for `Icons.Filled.Event`). A member
   * and an extension cannot collide on `"<anchor fq>.<name>"`: a member shadows a same-named extension at the call
   * site, and both halves collect from the same sites.
   *
   * [getterHops] bounds consecutive hops at [MAX_GETTER_CHAIN_HOPS]. Self-cleaning.
   */
  private fun memberGetterHopOps(expr: IrExpression, scope: BodyScope, getterHops: Int): List<Int>? {
    if (getterHops >= MAX_GETTER_CHAIN_HOPS) return null
    val call = expr as? IrCall ?: return null
    val getter = call.symbol.owner
    val property = getter.correspondingPropertySymbol?.owner ?: return null
    if (property.isVar) return null // mirrors the registrar's `val`-only auto-getter guard
    if (getter.isComposable()) return null
    if (!isRegistrarVisible(property.visibility)) return null
    val anchor = getterHopAnchorClass(getter, property) ?: return null
    if (!isRegistrarVisibleChain(anchor)) return null
    val classFq = anchor.fqNameWhenAvailable?.asString() ?: return null
    val getterId = "$classFq.${property.name.asString()}".hashCode()
    // The single parameter IS the receiver ([getterHopAnchorClass] admitted nothing else), so index 0 of the
    // unified argument array is it, for the dispatch and the extension form alike.
    val receiver = call.arguments.getOrNull(0) ?: return null
    val mark = scope.stagedMark()
    val receiverOps = stackablePushOps(receiver.unwrapImplicit(), scope, getterHops + 1)
    if (receiverOps == null) {
      scope.dropStagedTo(mark)
      return null
    }
    return receiverOps + listOf(OP_INVOKE_GETTER, getterId)
  }

  /**
   * The op-11 hop's anchor class for [getter], which owns the getter id (`"<fq>.<prop>"`) and is the `recv as C` cast
   * target in the registrar's invoker, or null. Mirrored by `ComposableThunkInjector.getterHopAnchorClass`: widening
   * only this side emits ids nothing registers.
   *
   * The getter must take exactly one parameter, a receiver (a value parameter, a context parameter or a lowered
   * composable's `$composer` takes the arity past one). A dispatch receiver anchors on the declaring class
   * (`uiState.title`); an extension receiver anchors on the receiver type (`Icons.Filled.Event`), since a top-level
   * extension property has no declaring class.
   *
   * The extension form admits only an `object` receiver type, deliberately: an `object` has one instance, so the cast
   * cannot fail and the id fully describes the read (`Icons.Default.Event` and `Icons.Filled.Event` are one read).
   * Dropping the bound would admit every extension property (`val Int.dp`, `val <T> List<T>.lastIndex`), which
   * `OpStreamProducerGoldenTest.BailVarDp` pins as a negative. The receiver type must also be non-null (the cast is
   * unconditional) and the getter must declare no type parameters (the invoker supplies no type arguments).
   */
  private fun getterHopAnchorClass(getter: IrSimpleFunction, property: IrProperty): IrClass? {
    if (getter.typeParameters.isNotEmpty()) return null
    val receiverParam = getter.parameters.singleOrNull() ?: return null
    return when (receiverParam.kind) {
      IrParameterKind.DispatchReceiver -> property.parent as? IrClass
      IrParameterKind.ExtensionReceiver -> {
        val type = receiverParam.type as? IrSimpleType ?: return null
        if (type.isMarkedNullable()) return null
        type.classOrNull?.owner?.takeIf { it.kind == ClassKind.OBJECT }
      }
      else -> null
    }
  }

  // ───────────────────────────── auto factories + singleton token reads ─────────────────────────────

  /**
   * `listOf(a, b, …)` as `[<element pushes…>, OP_BUILD_LIST, n]`, or null (`titleHighlights = listOf(0..5, 7..9)`).
   * Only the `kotlin.collections.listOf` intrinsic with a single vararg parameter: the runtime builds an immutable
   * `List` in push order, as the compiled intrinsic does, so a registered callee sees the same runtime type. `listOf()`
   * is n = 0. A non-pushable element bails the whole literal (self-cleaning).
   */
  private fun listOfLiteralOps(expr: IrExpression, scope: BodyScope, getterHops: Int): List<Int>? {
    val call = expr as? IrCall ?: return null
    val callee = call.symbol.owner
    if (callee.name.asString() != "listOf") return null
    if (callee.packageFqName() != "kotlin.collections") return null
    val varargParam = callee.sourceValueParams().singleOrNull()?.takeIf { it.varargElementType != null }
      ?: return null // the single-element `listOf(e)` overload has a plain parameter and is not admitted
    val arg = call.argumentFor(varargParam)
    val elements: List<IrExpression> = when {
      arg == null -> emptyList()
      arg is IrVararg -> arg.elements.map { it as? IrExpression ?: return null } // no spread admitted
      else -> return null
    }
    val mark = scope.stagedMark()
    val ops = ArrayList<Int>()
    for (e in elements) {
      val push = stackablePushOps(e.unwrapImplicit(), scope, getterHops)
      if (push == null) {
        scope.dropStagedTo(mark)
        return null
      }
      ops += push
    }
    ops += OP_BUILD_LIST
    ops += elements.size
    return ops
  }

  /** The `setOf(a, b)` twin of [listOfLiteralOps]: same admission, `[pushes…, 41, n]`. */
  private fun setOfLiteralOps(expr: IrExpression, scope: BodyScope, getterHops: Int): List<Int>? {
    val call = expr as? IrCall ?: return null
    val callee = call.symbol.owner
    if (callee.name.asString() != "setOf") return null
    if (callee.packageFqName() != "kotlin.collections") return null
    val varargParam = callee.sourceValueParams().singleOrNull()?.takeIf { it.varargElementType != null }
      ?: return null
    val arg = call.argumentFor(varargParam)
    val elements: List<IrExpression> = when {
      arg == null -> emptyList()
      arg is IrVararg -> arg.elements.map { it as? IrExpression ?: return null } // no spread admitted
      else -> return null
    }
    val mark = scope.stagedMark()
    val ops = ArrayList<Int>()
    for (e in elements) {
      val push = stackablePushOps(e.unwrapImplicit(), scope, getterHops)
      if (push == null) {
        scope.dropStagedTo(mark)
        return null
      }
      ops += push
    }
    ops += OP_BUILD_SET
    ops += elements.size
    return ops
  }

  /**
   * A file-private top-level `val` read as `[13, hash("<pkg>.<name>()@<file salt>"), 0]`: the val itself, read through
   * the registration the registrar generates in its file ([filePrivateIdSuffix]), never its initializer re-run (for
   * `private val counter = mutableStateOf(0)` that would hand every composition a new state). A val whose initializer
   * folds never gets here: both ladders fold the read first ([constFold] follows a same-module val).
   */
  private fun privateValReadOps(expr: IrExpression): List<Int>? {
    val call = expr as? IrCall ?: return null
    val getter = call.symbol.owner
    val property = getter.correspondingPropertySymbol?.owner ?: return null
    if (property.isVar) return null
    if (getter.isComposable()) return null
    if (!isFilePrivate(property)) return null // a registrable one is read by [singletonValReadOps]
    if (getter.parameters.isNotEmpty()) return null // receiverless, zero-arg reads only
    val pkg = getter.packageFqName() ?: return null
    val suffix = filePrivateIdSuffix(property) ?: return null
    val name = property.name.asString()
    return listOf(OP_INVOKE_REGISTERED, ((if (pkg.isEmpty()) name else "$pkg.$name") + "()" + suffix).hashCode(), 0)
  }

  /**
   * `@<file salt>` for a file-private top-level declaration, "" for any other, null when its file cannot be named.
   * Its klib signature is anchored to its file, so the registrar reaches it only from a function generated in that
   * file, and two files may each declare one of a name (`private val Charcoal`), so the id names the file: the first
   * [FILE_SALT_BYTES] bytes of SHA-256 of its path, as `DeltaFileLocalPromotion` salts promoted privates. Mirrored by
   * `ComposableThunkInjector.filePrivateIdSuffix`.
   */
  private fun filePrivateIdSuffix(decl: IrDeclaration): String? {
    if (!isFilePrivate(decl)) return ""
    val path = runCatching { decl.fileOrNull?.fileEntry?.name }.getOrNull() ?: return null
    return "@" + MessageDigest.getInstance("SHA-256").digest(path.toByteArray(Charsets.UTF_8))
      .take(FILE_SALT_BYTES).joinToString("") { "%02x".format(it) }
  }

  /** A `private` declaration whose parent is its file: the one visibility whose signature is file-anchored. */
  private fun isFilePrivate(decl: IrDeclaration): Boolean =
    (decl as? IrDeclarationWithVisibility)?.visibility == DescriptorVisibilities.PRIVATE &&
      runCatching { decl.parent }.getOrNull() is IrPackageFragment

  private const val FILE_SALT_BYTES: Int = 8

  /**
   * A singleton token read as a zero-argument registered invoke `[OP_INVOKE_REGISTERED, id, 0]` (the
   * `Modifier.Companion()` pattern generalized), or null: an `object` instance (`Arrangement`, a companion), id over
   * `"<object fqName>()"`; an enum entry, id over `"<enum class fqName>.<entry>()"`; or a stable-container `val` read
   * (`CircleShape`, `Alignment.Companion.CenterVertically`), id over `"<container fqName>.<name>()"` where the
   * container is the declaring `object` or companion (member) or the package (top level). Reached only for values
   * [constFold] could not encode. The invoker performs the same read on every recomposition, so nothing is baked.
   * Admission mirrors the registrar.
   */
  private fun singletonReadOps(expr: IrExpression, allowUnit: Boolean = false): List<Int>? = when (expr) {
    is IrGetObjectValue -> objectInstanceOps(expr, allowUnit)
    is IrGetEnumValue -> enumEntryOps(expr)
    // A `Res.string.foo` / `Res.drawable.foo` accessor (an extension property, which `singletonValReadOps` rejects) as
    // a zero-argument registered invoker, tried before the plain singleton `val` read.
    is IrCall -> resAccessorReadOps(expr) ?: singletonValReadOps(expr)
    else -> null
  }

  /** An `object` instance push: `[13, hash("<fq>()"), 0]` (the Modifier-companion formula). */
  private fun objectInstanceOps(expr: IrGetObjectValue, allowUnit: Boolean = false): List<Int>? {
    val cls = expr.symbol.owner
    if (cls.kind != ClassKind.OBJECT) return null
    if (!isRegistrarVisibleChain(cls)) return null
    val fq = cls.fqNameWhenAvailable?.asString() ?: return null
    // `Unit` is a value source in argument position (`LaunchedEffect(Unit)`'s key); the statement and stackable routes
    // refuse it, since a bare `Unit` statement pushed onto the stack would break the whole-stack argument convention.
    if (fq == UNIT_FQN && !allowUnit) return null
    return listOf(OP_INVOKE_REGISTERED, "$fq()".hashCode(), 0)
  }

  /** An enum-entry push: `[13, hash("<enum fq>.<entry>()"), 0]`. */
  private fun enumEntryOps(expr: IrGetEnumValue): List<Int>? {
    val entry = expr.symbol.owner
    val enumClass = entry.parent as? IrClass ?: return null
    if (!isRegistrarVisibleChain(enumClass)) return null
    val fq = enumClass.fqNameWhenAvailable?.asString() ?: return null
    return listOf(OP_INVOKE_REGISTERED, "$fq.${entry.name.asString()}()".hashCode(), 0)
  }

  /**
   * A read of a stable-container `val` (top level, or an `object`/companion member) as the zero-argument
   * `[13, hash("<owner>.<name>()"), 0]`. Gates, mirrored in the registrar's auto collection: an immutable
   * public/internal `val` in a stable singleton container, a plain getter (no extension receiver, no value parameters,
   * not `@Composable`), and for a member a receiver that is the object read itself.
   */
  private fun singletonValReadOps(call: IrCall): List<Int>? {
    val getter = call.symbol.owner
    val property = getter.correspondingPropertySymbol?.owner ?: return null
    if (property.isVar) return null
    if (getter.isComposable()) return null
    if (!property.isInStableSingletonContainer()) return null
    if (!isRegistrarVisible(property.visibility)) return null
    if (getter.parameters.any { it.kind == IrParameterKind.ExtensionReceiver || it.kind == IrParameterKind.Regular }) {
      return null // extension properties and getters with parameters are not zero-argument reads
    }
    val dispatchIdx = getter.parameters.indexOfFirst { it.kind == IrParameterKind.DispatchReceiver }
    val idString = if (dispatchIdx >= 0) {
      // An `object`/companion member: the receiver must be the object instance push (safe to discard).
      if (call.arguments.getOrNull(dispatchIdx)?.unwrapImplicit() !is IrGetObjectValue) return null
      val owner = property.parent as? IrClass ?: return null
      if (owner.kind != ClassKind.OBJECT) return null
      if (!isRegistrarVisibleChain(owner)) return null
      val ownerFq = owner.fqNameWhenAvailable?.asString() ?: return null
      "$ownerFq.${property.name.asString()}()"
    } else {
      // A top-level `val`: the id is scoped by the package (the getter's facade-climbed package).
      val pkg = getter.packageFqName() ?: return null
      val name = property.name.asString()
      (if (pkg.isEmpty()) name else "$pkg.$name") + "()"
    }
    return listOf(OP_INVOKE_REGISTERED, idString.hashCode(), 0)
  }

  /**
   * A `@Composable` singleton `val` getter read (`MaterialTheme.colorScheme`, any design-system theme accessor) as the
   * zero-argument composable value EXIT `[OP_INVOKE_COMPOSABLE_VALUE, hash("<owner>.<name>()"), 0]`, or null.
   *
   * The `@Composable` twin of [singletonValReadOps], with the same admission and id string, except that the read
   * threads a composer, so it registers in `HotSwanValueExitRegistry` (op-14) rather than `HotSwanFunctionRegistry`
   * (op-13). Those namespaces are disjoint and the two predicates exclusive on `isComposable()`. The empty `()` keeps
   * the string clear of the other value-EXIT formulas, which all interpolate a non-empty receiver or parameter type.
   *
   * [inlinedCurrentLocalId] collapses `val colors: C @Composable get() = LocalColors.current` to one op-10 consume, but
   * only when the getter's IR body is readable, and a getter from another module never has one: a lazy IR function
   * loads bodies only for `inline` functions, on every target. Without this every cross-module theme read would bail
   * its composable. Invoking the real getter through op-14 needs no body: the registrar resolves the lowered call-site
   * symbol and re-executes the accessor on every recomposition, so a `CompositionLocalProvider` swap is observed as in
   * compiled code, and an id the runtime has not registered is rejected at install.
   *
   * Beyond [singletonValReadOps]'s gates the getter must take nothing but its dispatch receiver (a context parameter
   * would change the invoker's arity).
   */
  private fun composableSingletonGetterOps(expr: IrExpression): List<Int>? {
    val call = expr as? IrCall ?: return null
    val getter = call.symbol.owner
    if (!getter.isComposable()) return null // the non-composable twin is [singletonValReadOps]
    val property = getter.correspondingPropertySymbol?.owner ?: return null
    if (property.isVar) return null
    if (!property.isInStableSingletonContainer()) return null
    if (!isRegistrarVisible(property.visibility)) return null
    // Dispatch receiver only: an extension, context or value parameter is not a zero-argument composable read.
    if (getter.parameters.any { it.kind != IrParameterKind.DispatchReceiver }) return null
    val dispatchIdx = getter.parameters.indexOfFirst { it.kind == IrParameterKind.DispatchReceiver }
    val idString = if (dispatchIdx >= 0) {
      // An `object`/companion member: the receiver must be the object instance push (safe to discard).
      if (call.arguments.getOrNull(dispatchIdx)?.unwrapImplicit() !is IrGetObjectValue) return null
      val owner = property.parent as? IrClass ?: return null
      if (owner.kind != ClassKind.OBJECT) return null
      if (!isRegistrarVisibleChain(owner)) return null
      val ownerFq = owner.fqNameWhenAvailable?.asString() ?: return null
      "$ownerFq.${property.name.asString()}()"
    } else {
      // A top-level `@Composable val`: the id is scoped by the package (the getter's facade-climbed package).
      val pkg = getter.packageFqName() ?: return null
      val name = property.name.asString()
      (if (pkg.isEmpty()) name else "$pkg.$name") + "()"
    }
    return listOf(OP_INVOKE_COMPOSABLE_VALUE, idString.hashCode(), 0)
  }

  /**
   * A `@Composable` value call that supplies arguments or has an extension receiver
   * (`PaddingValues(16.dp) + bottomInsetPadding()`, `g(b = 9)`): the receiver push if any, the supplied pushes in
   * ascending source order, then `[OP_INVOKE_COMPOSABLE_VALUE, id, count]`; or null. The id is the declared-signature
   * contract with the omitted-slot suffix ([registeredContractString], [omittedSlotFnId]): overloads differ in their
   * declared list, and the suffix names which parameters were left to their defaults, so `g(a = 9)` and `g(b = 9)`
   * never share an invoker (an id over the supplied types would collide both ways).
   *
   * Tried after every other value-call path, and declines any callee one of them owns ([argValueCallRefusal] lists the
   * gates: inline, `remember`, a dispatch or context receiver, a primitive or spread vararg, a non-erasable type
   * parameter, a callee the registrar cannot see). The registrar's `autoComposableArgValueExitEntry` registers every
   * call shape it collects under the same id and gates.
   */
  private fun composableArgValueCallOps(expr: IrExpression, scope: BodyScope): List<Int>? {
    val call = expr as? IrCall ?: return null
    val fn = call.symbol.owner
    if (!fn.isComposable() || argValueCallRefusal(fn, call) != null) return null
    val hasReceiver = fn.parameters.any { it.kind == IrParameterKind.ExtensionReceiver }
    val source = fn.sourceValueParams()
    // A vararg is always supplied, with as many elements as the call writes (none included): it has no default to omit.
    val omitted = source.indices.filter { source[it].varargElementType == null && call.argumentFor(source[it]) == null }
    val contract = registeredContractString(fn) ?: return null
    val mark = scope.stagedMark()
    val ops = ArrayList<Int>()
    var count = 0
    fun push(e: IrExpression): Boolean = stackablePushOps(e.unwrapImplicit(), scope)?.also { ops += it } != null
    fun pushArg(p: IrValueParameter, e: IrExpression): Boolean {
      val bundle = promoterEnumSaverBundle(fn, p, e)
      return if (bundle != null) ops.addAll(listOf(OP_INVOKE_REGISTERED, bundle, 0)) else push(e)
    }
    if (hasReceiver && !push(call.extensionReceiverArgument() ?: return null)) {
      scope.dropStagedTo(mark)
      return null
    }
    if (hasReceiver) count++
    for (p in source) {
      val arg = call.argumentFor(p)
      if (p.varargElementType != null) {
        val elements = (arg as? IrVararg)?.elements?.map { it as IrExpression }.orEmpty()
        if (!elements.all(::push)) {
          scope.dropStagedTo(mark)
          return null
        }
        ops += OP_BUILD_LIST
        ops += elements.size
        count++
      } else if (arg != null) {
        if (!pushArg(p, arg)) {
          scope.dropStagedTo(mark)
          return null
        }
        count++
      }
    }
    val id = if (omitted.isEmpty()) contract.hashCode() else omittedSlotFnId(contract, omitted)
    return ops + listOf(OP_INVOKE_COMPOSABLE_VALUE, id, count)
  }

  /**
   * Why [composableArgValueCallOps] declines a `@Composable` value call, or null when every admission gate passes (then
   * only an argument's push can fail). The classifier and the diagnostics ([primaryCalleeRefusal], [valueExitRefusal])
   * share this function, so the reported gate is the one that fired. Each gate is mirrored in the registrar's
   * `autoComposableArgValueExitEntry`.
   */
  private fun argValueCallRefusal(fn: IrSimpleFunction, call: IrCall): String? {
    if (fn.correspondingPropertySymbol != null) return "it is a property accessor, which the op-14 read gates own"
    if (fn.isInline) return "it is inline, so there is no symbol an invoker can call"
    if (fn.isCall(REMEMBER)) return "it is `remember`, whose identity must never ride an invoker"
    // The resource path owns `stringResource(res)`; its `formatArgs` overload (a vararg) is this path's.
    val ownedByResourcePath = hasDedicatedValueExitPath(fn) && fn.sourceValueParams().none { it.varargElementType != null }
    if (ownedByResourcePath || isVmAcquisitionCallee(fn) || hasCuratedValueCallPath(fn)) {
      return "a dedicated op-14 path owns it (${fn.name.asString()}), and its own gates declined"
    }
    val ret = fn.returnType.classFqName?.asString()
    if (ret == UNIT_FQN) return "it returns Unit, so there is no value to push"
    if (ret == NOTHING_FQN) return "it returns Nothing"
    if (!isRegistrarVisible(fn.visibility)) return "it is ${fn.visibility.name}, not registrar-visible"
    if (fn.parameters.any { it.kind == IrParameterKind.DispatchReceiver }) {
      return "it is a member function, and its dispatch receiver is not an argument the invoker takes"
    }
    if (fn.parameters.any { it.kind == IrParameterKind.Context }) return "it has a context parameter"
    if (!calleeTypeParamsErasable(fn)) return "a type parameter of it cannot be erased for the invoker"
    val source = fn.sourceValueParams()
    for (p in source) {
      val element = p.varargElementType
      if (element != null) {
        // A vararg rides as one list (op-35) that the invoker turns back into the array; a primitive one would need its
        // own array class, and a spread has no elements to push.
        if (element.isPrimitiveType() || element.isUnsignedType()) {
          return "`${p.name.asString()}` is a vararg of a primitive type, whose array class the invoker does not build"
        }
        val arg = call.argumentFor(p)
        if (arg != null && (arg !is IrVararg || arg.elements.any { it !is IrExpression })) {
          return "`${p.name.asString()}` is spread from an array, which no opcode carries"
        }
        continue
      }
      if (call.argumentFor(p) == null && !p.hasDefaultValueCompat()) {
        return "`${p.name.asString()}` is omitted and has no default the invoker could mask"
      }
    }
    if (fn.parameters.none { it.kind == IrParameterKind.ExtensionReceiver } && source.none { call.argumentFor(it) != null }) {
      return "it supplies nothing and has no receiver, which the zero-arg `(#fn)` family owns"
    }
    return null
  }

  /** The receiver-only and Flow-arg shortlists own their callees ([composableValueCallOps], [flowArgValueCallOps]). */
  private fun hasCuratedValueCallPath(callee: IrSimpleFunction): Boolean {
    val pkg = callee.packageFqName() ?: return false
    val name = callee.name.asString()
    return CURATED_RECEIVER_VALUE_EXITS.any { it.first == pkg && it.second == name } ||
      FLOW_ARG_VALUE_EXITS.any { it.first == pkg && it.second == name }
  }

  /**
   * A zero-argument `@Composable` value function call (`isSystemInDarkTheme()`, an app-local `topInsetPadding()`) as
   * `[OP_INVOKE_COMPOSABLE_VALUE, hash("<fq>(#fn)"), 0]`, or null. The function twin of [composableSingletonGetterOps]:
   * the same invoker shape on the registrar side (live composer, `$changed`/`$default` 0, no user arguments) and the
   * same container and visibility gates.
   *
   * The id is `<fq>(#fn)` rather than the getter's `<fq>()` because `@Composable val foo` and `@Composable fun foo()`
   * can coexist in one package, and one id for both would let one invoker serve streams meant for the other, a silently
   * wrong value. `#` cannot occur in a type fqName, so `(#fn)` is disjoint from every other value-EXIT formula.
   * Mirrored in the registrar's `autoComposableZeroArgFnExitEntry` and pinned by
   * `OpStreamProducerCuratedValueExitParityTest.op14IdFormulaIsPinned`.
   *
   * Gates, each mirrored: `@Composable`, value-returning and a real function (accessors stay on the getter path);
   * inline only for external non-reified callees (the registrar's call inlines at the backend); not `remember`; every
   * source parameter omitted and defaulted (the invoker masks them through `$default`, so a supplied one would be
   * dropped) and no vararg; any dispatch receiver an `IrGetObjectValue` of a visible `object` (the invoker rebuilds it
   * with `irGetObject`); and registrar-visible through the whole chain.
   */
  private fun composableZeroArgFnCallOps(expr: IrExpression): List<Int>? {
    val call = expr as? IrCall ?: return null
    val fn = call.symbol.owner
    if (!fn.isComposable()) return null
    if (fn.correspondingPropertySymbol != null) return null // accessors: [composableSingletonGetterOps]
    // Inline is admitted for external (classpath or klib) callees only, non-reified (`rememberCoroutineScope`): the
    // registrar's generated call is ordinary IR emitted before inlining, so the backend inlines the body into the
    // invoker. A module-source inline composable stays out, as on the registrar side (it crashes the compiler there).
    // The invoker masks omitted defaulted parameters through the callee's `$default` word, which inline composables
    // have too.
    if (fn.isInline) {
      if (fn.fileOrNull != null) return null
      if (fn.typeParameters.any { it.isReified }) return null
    }
    if (fn.isCall(REMEMBER)) return null
    if (fn.returnType.classFqName?.asString() == UNIT_FQN) return null // value-returning only
    if (!isRegistrarVisible(fn.visibility)) return null
    // Shape: [dispatch?] + $composer + $changed/$default + source parameters that are all defaulted and all omitted
    // here (`rememberScrollState()`: the invoker masks every one through `$default`, so a supplied one would be
    // dropped). Extension and context receivers are a different arity contract.
    for (p in fn.sourceValueParams()) {
      if (call.argumentFor(p) != null) return null // a supplied argument would be dropped by the all-masked invoker
      if (!p.hasDefaultValueCompat()) return null // an omitted non-defaulted parameter cannot be masked
      if (p.varargElementType != null) return null // a vararg is materialized at call sites, not masked
    }
    for (p in fn.parameters) {
      val synthesized = p.type.classFqName?.asString() == COMPOSER_FQN || p.name.asString().startsWith("\$")
      if (p.kind != IrParameterKind.DispatchReceiver && p.kind != IrParameterKind.Regular && !synthesized) return null
    }
    val dispatchIdx = fn.parameters.indexOfFirst { it.kind == IrParameterKind.DispatchReceiver }
    val idString = if (dispatchIdx >= 0) {
      if (call.arguments.getOrNull(dispatchIdx)?.unwrapImplicit() !is IrGetObjectValue) return null
      val owner = fn.parent as? IrClass ?: return null
      if (owner.kind != ClassKind.OBJECT) return null
      if (!isRegistrarVisibleChain(owner)) return null
      val ownerFq = owner.fqNameWhenAvailable?.asString() ?: return null
      "$ownerFq.${fn.name.asString()}(#fn)"
    } else {
      val pkg = fn.packageFqName() ?: return null
      val name = fn.name.asString()
      (if (pkg.isEmpty()) name else "$pkg.$name") + "(#fn)"
    }
    return listOf(OP_INVOKE_COMPOSABLE_VALUE, idString.hashCode(), 0)
  }

  /**
   * A Compose Multiplatform resource-accessor read (`Res.string.foo`, `Res.drawable.foo`) as the zero-argument
   * registered invoke `[OP_INVOKE_REGISTERED, hash("<Res.string fq>.<name>()"), 0]`, or null. These are generated
   * extension `val`s on the generated `Res.string`/`Res.drawable` objects, so the read becomes one registered invoker
   * `{ _ -> Res.string.foo }` that reconstructs the receiver with `irGetObject` and runs the real accessor each time.
   * Admission, mirrored in the registrar's `resAccessorEntry`: a non-`@Composable` extension-property getter with no
   * dispatch receiver, an `IrGetObjectValue` receiver at this call, a `StringResource`/`DrawableResource` return type,
   * and public/internal visibility (the generated accessors are `internal`). The id is owned by the receiver object, so
   * `Res.string.foo` and `Res.drawable.foo` never collide.
   */
  private fun resAccessorReadOps(call: IrCall): List<Int>? {
    val getter = call.symbol.owner
    val property = getter.correspondingPropertySymbol?.owner ?: return null
    if (getter.isComposable()) return null
    if (!isRegistrarVisible(property.visibility)) return null
    // A zero-dispatch, single-extension-receiver accessor (the generated `val Res.string.foo` shape).
    if (getter.parameters.any { it.kind == IrParameterKind.DispatchReceiver }) return null
    val extParams = getter.parameters.filter { it.kind == IrParameterKind.ExtensionReceiver }
    if (extParams.size != 1) return null
    if (getter.parameters.any { it.kind == IrParameterKind.Regular || it.kind == IrParameterKind.Context }) return null
    // The resource-accessor return-type pin (StringResource / DrawableResource).
    val retFq = getter.returnType.classFqName?.asString()
    if (retFq != STRING_RESOURCE_FQN && retFq != DRAWABLE_RESOURCE_FQN) return null
    // The extension receiver at this call must be the generated object push (a stable singleton).
    val recvObj = call.extensionReceiverArgument()?.unwrapImplicit() as? IrGetObjectValue ?: return null
    val ownerCls = recvObj.symbol.owner
    if (ownerCls.kind != ClassKind.OBJECT) return null
    val ownerFq = ownerCls.fqNameWhenAvailable?.asString() ?: return null
    val idString = "$ownerFq.${property.name.asString()}()"
    return listOf(OP_INVOKE_REGISTERED, idString.hashCode(), 0)
  }

  /**
   * `x is Foo`, `x !is Foo` and `x as? Foo` through a registered type test, or null: the registrar registers
   * `{ args -> args[0] is Foo }` under [typeTestId] for every such operator in a composable body
   * (`ComposableThunkInjector.autoTypeTestEntry`, mirrored), so no opcode is needed. `!is` negates it with op-21; `as?`
   * keeps its operand in a slot and yields it or null through op-22. A smart cast after the test needs nothing:
   * [unwrapImplicit] already reads through the frontend's implicit casts.
   */
  private fun typeOperatorOps(expr: IrExpression, scope: BodyScope, getterHops: Int): List<Int>? {
    val op = expr as? IrTypeOperatorCall ?: return null
    if (op.operator != IrTypeOperator.INSTANCEOF && op.operator != IrTypeOperator.NOT_INSTANCEOF &&
      op.operator != IrTypeOperator.SAFE_CAST
    ) {
      return null
    }
    val test = typeTestId(op.typeOperand) ?: return null
    val mark = scope.stagedMark()
    val operand = stackablePushOps(op.argument.unwrapImplicit(), scope, getterHops) ?: run {
      scope.dropStagedTo(mark)
      return null
    }
    return when (op.operator) {
      IrTypeOperator.INSTANCEOF -> operand + listOf(OP_INVOKE_REGISTERED, test, 1)
      IrTypeOperator.NOT_INSTANCEOF -> operand + listOf(OP_INVOKE_REGISTERED, test, 1, OP_NOT)
      else -> {
        val slot = scope.allocSlot()
        val params = scope.enclosingParams.size
        val keep = scope.stageConst(Const.Nested(OpStreamModel(intArrayOf(OP_LOAD_LOCAL, slot), emptyList(), params)))
        val none = scope.stageConst(Const.Nested(OpStreamModel(intArrayOf(OP_PUSH_NULL), emptyList(), params)))
        operand + listOf(OP_STORE_LOCAL, slot, OP_LOAD_LOCAL, slot, OP_INVOKE_REGISTERED, test, 1, OP_IF_VALUE, keep, none)
      }
    }
  }

  /**
   * The registered type test for [type], `"<classFq>.<is>()"` with `?` before the dot when nullable, or null when the
   * registrar cannot name the class (a type parameter, a file-local class). Byte-identical to the registrar's id.
   */
  private fun typeTestId(type: IrType): Int? {
    val cls = type.classOrNull?.owner ?: return null
    if (!isRegistrarVisibleChain(cls)) return null
    val fq = cls.fqNameWhenAvailable?.asString() ?: return null
    return "$fq${if (type.isMarkedNullable()) "?" else ""}.<is>()".hashCode()
  }

  /**
   * A constructor call as a registered-invoker value. Admission, mirrored by the registrar's `autoCtorEntry` (a
   * divergence is an unregistered id, rejected at install): a non-generic class (not an enum, object or annotation)
   * visible through its chain, a visible constructor without receivers, vararg or `@Composable`-typed parameters, and
   * every supplied argument pushable. No stability bar applies (see the body). The id is
   * `"<classFq>.<init>(<param tokens>)"` over the full declared parameter list, so a short call reuses the registration
   * a full call opened.
   *
   * Omitted defaults follow [registeredCallOps]' positional-prefix contract, because the registrar serves both from one
   * emitter (`ComposableThunkInjector.emitPrefixLadder`): a trailing omitted run shortens `argCount`; a mid omission
   * pushes [OP_PUSH_DEFAULT_OMITTED] while the constructor has at most [MAX_SENTINEL_MASKABLE_DEFAULTED] defaulted
   * parameters, and bails beyond that (the registrar collects omitted-slot shapes only for auto factories, so an
   * omitted-slot-keyed constructor id would name nothing); an omitted non-defaulted parameter bails, which keeps
   * `argCount` at or above the registrar's `ctorRequiredCount`.
   */
  private fun ctorCallOps(expr: IrExpression, scope: BodyScope): List<Int>? {
    val call = expr as? IrConstructorCall ?: return null
    val ctor = call.symbol.owner
    val cls = ctor.parent as? IrClass ?: return null
    if (cls.typeParameters.isNotEmpty() || ctor.typeParameters.isNotEmpty()) return null
    if (cls.kind != ClassKind.CLASS) return null // enums, objects and annotations have their own paths
    if (!isRegistrarVisibleChain(cls)) return null
    if (!isRegistrarVisible(ctor.visibility)) return null
    // No stability bar: the compiled body runs this constructor at the same point on every composition, so the
    // registered call is the same call (the op-13 bar bounds which factories register). A `@Composable`-typed parameter
    // renders differently before and after lowering, so it stays out.
    val params = ctor.parameters.filter { it.kind == IrParameterKind.Regular }
    if (ctor.parameters.size != params.size) return null // receivers or context on a constructor: a foreign shape
    if (params.any { it.varargElementType != null }) return null
    if (params.any { it.isComposableFunctionType() }) return null
    // The prefix ends at the last supplied argument; the run after it is shortened, never sentinelled.
    var lastSupplied = -1
    for ((i, p) in params.withIndex()) {
      if (call.arguments.getOrNull(p.indexInParameters) != null) lastSupplied = i
    }
    val defaultedCount = params.count { it.hasDefaultValueCompat() }
    val mark = scope.stagedMark()
    val ops = ArrayList<Int>()
    var pushed = 0
    for ((i, p) in params.withIndex()) {
      val arg = call.arguments.getOrNull(p.indexInParameters)
      if (arg == null) {
        if (!p.hasDefaultValueCompat()) {
          scope.dropStagedTo(mark)
          return null // an omitted non-defaulted parameter
        }
        if (i > lastSupplied) continue // trailing omitted defaulted run: shorter argCount
        if (defaultedCount > MAX_SENTINEL_MASKABLE_DEFAULTED) {
          scope.dropStagedTo(mark)
          return null // mid omission past the registrar's masked-ladder cap
        }
        ops += OP_PUSH_DEFAULT_OMITTED
        pushed++
        continue
      }
      val push = stackablePushOps(arg.unwrapImplicit(), scope)
      if (push == null) {
        scope.dropStagedTo(mark)
        return null
      }
      ops += push
      pushed++
    }
    scope.commitStaged()
    val id = ctorContractString(cls, params) ?: run { return null }
    ops += OP_INVOKE_REGISTERED
    ops += id.hashCode()
    ops += pushed
    return ops
  }

  /**
   * Which [ctorCallOps] gate refused this constructor call, walked in [ctorCallOps]' order so the reported cause is the
   * one that fired; naming the gate keeps a refusal from reading as a missing feature. Best effort: a lazy-IR failure
   * on a classpath symbol degrades to the generic sentence rather than throwing out of a diagnostic.
   */
  private fun ctorRefusalReason(call: IrConstructorCall, scope: BodyScope, depth: Int = 0): String = runCatching {
    val ctor = call.symbol.owner
    val cls = ctor.parent as? IrClass ?: return@runCatching "its constructor has no enclosing class"
    val params = ctor.parameters.filter { it.kind == IrParameterKind.Regular }
    when {
      cls.typeParameters.isNotEmpty() || ctor.typeParameters.isNotEmpty() ->
        "the class is GENERIC; the registrar's invoker cast has no type to bind"
      cls.kind != ClassKind.CLASS ->
        "it is a ${cls.kind.name.lowercase()}, which rides its own path rather than the ctor one"
      !isRegistrarVisibleChain(cls) ->
        "the class is not registrar-visible through its enclosing chain"
      !isRegistrarVisible(ctor.visibility) -> "the constructor is ${ctor.visibility.name}"
      ctor.parameters.size != params.size -> "the constructor takes a receiver or a context parameter"
      params.any { it.varargElementType != null } -> "a vararg constructor param, which the constructor path does not build"
      params.any { it.isComposableFunctionType() } ->
        "a `@Composable` function-typed constructor param, whose type renders differently on the two halves"
      else -> ctorArgRefusalReason(call, params, scope, depth)
    }
  }.getOrNull() ?: "an IrConstructorCall the ctor rung declined"

  /**
   * The per-argument half of [ctorRefusalReason], reached once every class-level gate has passed: the first
   * omitted param no default covers, the first mid omission past the sentinel cap, or the first supplied arg
   * with no pushable encoding. Bracketed by [BodyScope.mark]/[BodyScope.restore] exactly as
   * [firstUnsupportedArg] is, so probing leaves no staged const behind.
   */
  private fun ctorArgRefusalReason(
    call: IrConstructorCall,
    params: List<IrValueParameter>,
    scope: BodyScope,
    depth: Int,
  ): String {
    var lastSupplied = -1
    for ((i, p) in params.withIndex()) {
      if (call.arguments.getOrNull(p.indexInParameters) != null) lastSupplied = i
    }
    val defaultedCount = params.count { it.hasDefaultValueCompat() }
    val mark = scope.mark()
    try {
      for ((i, p) in params.withIndex()) {
        val name = p.name.asString()
        val arg = call.arguments.getOrNull(p.indexInParameters)
        if (arg == null) {
          if (!p.hasDefaultValueCompat()) return "param `$name` is omitted and has no visible default"
          if (i > lastSupplied) continue
          if (defaultedCount > MAX_SENTINEL_MASKABLE_DEFAULTED) {
            return "param `$name` is omitted BEFORE a supplied one and the ctor has $defaultedCount " +
              "defaulted params, past the sentinel-mask parity cap of $MAX_SENTINEL_MASKABLE_DEFAULTED " +
              "(the ctor path has no omitted-slot-keyed id, so this shape has no encoding)"
          }
          continue
        }
        val inner = arg.unwrapImplicit()
        if (stackablePushOps(inner, scope) == null) {
          return "arg `$name: ${arg.type.classFqName?.asString() ?: "?"}` has no pushable encoding" +
            (deepestUnsupportedCause(inner, scope, depth)?.let { ": $it" } ?: "")
        }
      }
    } finally {
      scope.restore(mark)
    }
    return "every gate passed, so the refusal is above the ctor rung"
  }

  /** The constructor contract string, mirrored by the registrar: `"<classFq>.<init>(<tokens>)"`. */
  private fun ctorContractString(cls: IrClass, params: List<IrValueParameter>): String? {
    val fq = cls.fqNameWhenAvailable?.asString() ?: return null
    return "$fq.<init>(${params.joinToString(",") { it.loweredParamTypeName() }})"
  }

  /**
   * `[…function push…, …arg pushes…, OP_INVOKE_FUNCTION_VALUE, argCount]` for invoking a plain function value
   * (`onBack()`, `onSelect(item)`), or null. The receiver is the lambda itself, a param, a capture or a stored local,
   * and the runtime calls it by arity. In statement position the caller discards the result with op-44.
   */
  private fun functionValueInvokeOps(expr: IrExpression, scope: BodyScope): List<Int>? {
    val call = expr as? IrCall ?: return null
    if (functionValueInvokeRefusal(call) != null) return null
    val receiver = call.dispatchReceiver ?: return null
    val args = call.symbol.owner.sourceValueParams().map { call.argumentFor(it) ?: return null }
    val mark = scope.stagedMark()
    val ops = ArrayList<Int>()
    for (part in listOf(receiver) + args) {
      val push = stackablePushOps(part.unwrapImplicit(), scope)
      if (push == null) {
        scope.dropStagedTo(mark)
        return null
      }
      ops += push
    }
    ops += OP_INVOKE_FUNCTION_VALUE
    ops += args.size
    return ops
  }

  /**
   * Why op-50 cannot carry [call], or null when it can (its parts may still fail to push). The runtime casts the
   * receiver to `Function{N}` unchecked, so everything that makes that cast wrong refuses here: a `@Composable`
   * function type (op-33's, and only as content), a receiver typed other than `kotlin.Function{N}`, and an arity past
   * [MAX_FUNCTION_VALUE_ARITY]. A suspend function type never gets here: [isFunctionTypeInvoke] matches no
   * `kotlin.coroutines.SuspendFunction{N}`, which is how an awaiting call keeps its own refusal. A nullable receiver is
   * admitted: Kotlin reaches `invoke` on one only through `?.`, whose lowered null check the stream keeps
   * (`tmp == null -> null`), as it does for every other member call there.
   */
  private fun functionValueInvokeRefusal(call: IrCall): String? {
    val callee = call.symbol.owner
    if (!callee.isFunctionTypeInvoke()) return "it is not `invoke` on a function type"
    if (callee.isComposable()) return "the function type is `@Composable`"
    val type = call.dispatchReceiver?.type ?: return "it has no function value to call"
    val fq = type.classFqName?.asString() ?: return "the function value's type names no class"
    val arity = fq.takeIf { it.startsWith(FUNCTION_FQN_PREFIX) }?.removePrefix(FUNCTION_FQN_PREFIX)?.toIntOrNull()
      ?: return "the function value is a `$fq`, not a `kotlin.Function{N}`"
    if (type.annotations.any { it.type.classFqName?.asString() == COMPOSABLE_FQN }) {
      return "the function type is `@Composable`"
    }
    if (arity > MAX_FUNCTION_VALUE_ARITY) {
      return "it takes $arity arguments, more than the $MAX_FUNCTION_VALUE_ARITY op-50 calls"
    }
    return null
  }

  /** [plainCallDeepCause] for a function-value invoke: op-50's refusal, or the first part that does not push. */
  private fun functionValueInvokeCause(call: IrCall, scope: BodyScope): String {
    functionValueInvokeRefusal(call)?.let { return "op-50 refuses it: $it" }
    val parts = buildList<Pair<String, IrExpression>> {
      call.dispatchReceiver?.let { add("the function value" to it) }
      for (p in call.symbol.owner.sourceValueParams()) {
        call.argumentFor(p)?.let { add("argument `${p.name.asString()}`" to it) }
      }
    }
    val mark = scope.mark()
    try {
      for ((label, part) in parts) {
        val inner = part.unwrapImplicit()
        if (!canPush(inner, scope)) {
          return "$label did not push — " + (deepestUnsupportedCause(inner, scope) ?: "its own cause could not be determined")
        }
      }
    } finally {
      scope.restore(mark)
    }
    return "every part pushes, so op-50 carries the call; what refuses is around it"
  }

  /**
   * An auto-registrable pure factory call (`Arrangement.spacedBy(8.dp)`, `RoundedCornerShape(4.dp)`, `tween(300)`) as
   * registered-call ops (op-13, receiverless allowed), or null. Self-cleaning; the [isAutoRegisterableFactory]
   * admission is mirrored in the registrar's auto collection.
   */
  private fun pureFactoryCallOps(expr: IrExpression, scope: BodyScope): List<Int>? {
    val call = expr as? IrCall ?: return null
    if (!isAutoRegisterableFactory(call.symbol.owner)) return null
    val mark = scope.stagedMark()
    val ops = registeredCallOps(call, OP_INVOKE_REGISTERED, scope, allowReceiverless = true)
    if (ops == null) scope.dropStagedTo(mark)
    return ops
  }

  /**
   * The auto-factory admission guard, mirrored after lowering by `ComposableThunkInjector.isAutoRegisterableFactory`.
   * Admits a plain function the registrar can wrap as an `(Array<Any?>) -> Any?` invoker with an id both halves derive
   * identically:
   *  - not `@Composable` (op-13 threads no composer), not a property accessor (the read paths serve those), not
   *    suspend, not a construct with its own encoding (`forEach`, `repeat`, `remember`, `key`) or a function-value
   *    `invoke`; inline only when no type parameter is reified;
   *  - no context parameters, at most one receiver (with a class type), no vararg, no `@Composable` function-typed
   *    parameter, and every value parameter either class-typed or an erasable bare type parameter;
   *  - public or internal, and a return that is not `Nothing`; `Unit` only under [allowUnitReturn];
   *  - a stable result: the function or its return class is `@Stable`/`@Immutable`, the return class is a value class
   *    or enum, a stdlib-stable type ([STDLIB_STABLE_RETURN_FQNS], kotlinx.collections.immutable), a curated reactive
   *    source ([REACTIVE_SOURCE_RETURN_FQNS]), or an erasable bare type parameter. Faithfulness does not need purity
   *    (compiled bodies re-execute these calls too); the gate bounds admission to value factories and keeps registrar
   *    output small.
   * Best effort: any lazy-IR failure on a classpath symbol means "not admissible".
   */
  private fun isAutoRegisterableFactory(
    callee: IrSimpleFunction,
    // Statement-position fire-and-forget admission (`focusRequester.requestFocus()`): a Unit return has nothing to
    // coerce, so the Unit refusal and the stable-return gate are waived together. Value positions keep the strict
    // guard. The registrar may register a superset, never a subset.
    allowUnitReturn: Boolean = false,
  ): Boolean = runCatching {
    if (callee.isComposable()) return@runCatching false
    // The constructs with an encoding of their own: when that encoding refuses, the refusal is final. With inline
    // functions taking lambdas admitted below, `items.forEach { … }` would otherwise re-enter here as a registered
    // call carrying its body as a lambda value. (The registrar may register them anyway: a spare id is dead code.)
    if (callee.isCollectionsCall(FOR_EACH) || callee.isCollectionsCall(FOR_EACH_INDEXED) ||
      callee.isKotlinRootCall(REPEAT) || callee.isCall(REMEMBER) || callee.isCall(KEY_FN)
    ) {
      return@runCatching false
    }
    if (callee.correspondingPropertySymbol != null) return@runCatching false
    if (callee.isSuspend) return@runCatching false
    // Calling a function value is op-50's, which needs no registration: as a registered call (`Function1.invoke`
    // returns its class's `R`, admitted below) it would work only for an arity some call site had registered.
    if (callee.isFunctionTypeInvoke()) return@runCatching false
    if (callee.isInline) {
      // A non-reified inline function (`kotlin.text.isNotEmpty` in a condition): the registrar's generated call is
      // ordinary IR emitted before inlining, so the backend inlines it like a source call. A function-typed parameter
      // (`find { … }`, `buildAnnotatedString { … }`) takes the lambda value the stream pushes (op-47 data or the op-19
      // baseline); a lambda that returns or jumps out of itself has no value form ([leavesItsLambda]).
      if (callee.typeParameters.any { it.isReified }) return@runCatching false
    }
    var receivers = 0
    for (p in callee.parameters) {
      when (p.kind) {
        IrParameterKind.Context -> return@runCatching false
        IrParameterKind.DispatchReceiver, IrParameterKind.ExtensionReceiver -> {
          receivers++
          if (p.type.classFqName == null) return@runCatching false
        }
        else -> {
          if (p.varargElementType != null) return@runCatching false
          // A bare type-parameter parameter (`Set.contains(element: T)`) is admissible: the invoker casts `args[i]` to
          // the erasure, which is what the compiled generic call does. Mirrored in the registrar's admission.
          if (p.type.classFqName == null && !isErasableBareTypeParam(p.type, callee)) return@runCatching false
          if (p.isComposableFunctionType()) return@runCatching false
        }
      }
    }
    if (receivers > 1) return@runCatching false
    // A return typed by a non-reified type parameter, the callee's own (`find`'s `T?`) or, for a member of a generic
    // class, the class's (`Map.get`'s `V?`, `List.get`'s `E`): the invoker's call is typed by the erasure, so it
    // returns the value the compiled generic call produces. It has no class to hold a stability contract; that gate
    // bounds which class-typed factories register, not faithfulness. Mirrored in the registrar's admission, whose
    // invoker erases the class's parameters in the call's type too.
    if (callee.returnType.classFqName == null) {
      return@runCatching isErasableBareTypeParam(callee.returnType, callee) && isRegistrable(callee)
    }
    val retFq = callee.returnType.classFqName?.asString() ?: return@runCatching false
    if (retFq == NOTHING_FQN) return@runCatching false
    if (retFq == UNIT_FQN) {
      // Unit is admissible only on the statement route; nothing to coerce, so no stability gate.
      return@runCatching allowUnitReturn && isRegistrable(callee)
    }
    if (!isRegistrable(callee)) return@runCatching false
    // A curated reactive-source return (`fun uiState(): StateFlow<T>`) is admitted alongside stable values; see
    // [REACTIVE_SOURCE_RETURN_FQNS].
    callee.hasStabilityAnnotation() || isStableAutoReturnType(callee.returnType) ||
      retFq in REACTIVE_SOURCE_RETURN_FQNS
  }.getOrDefault(false)

  /**
   * Whether [type] is a plain reference to a non-reified type parameter of [callee] or, for a member of a generic
   * class, of that class (`element: T`, not `List<T>`, which keeps its container's classFqName). An outer class's
   * parameter is neither, and the registrar's erasure could not name it. Mirrored in the registrar's admission; such a
   * parameter's id token is its identity, `?<idx>` or `?c<idx>` ([loweredParamTypeName]).
   */
  private fun isErasableBareTypeParam(type: IrType, callee: IrSimpleFunction): Boolean {
    val tp = (type.classifierOrNull as? IrTypeParameterSymbol)?.owner ?: return false
    if (tp.isReified) return false
    if (callee.typeParameters.any { it.symbol == tp.symbol }) return true
    // A dispatch member of a generic class references the CLASS's params (`Set.contains(element: T)`).
    return (callee.parent as? IrClass)?.typeParameters?.any { it.symbol == tp.symbol } == true
  }

  /** True iff [this] carries the Compose `@Stable` / `@Immutable` marker (the factory-function admission). */
  private fun IrSimpleFunction.hasStabilityAnnotation(): Boolean =
    annotations.any {
      val fq = it.type.classFqName?.asString()
      fq == STABLE_FQN || fq == IMMUTABLE_FQN
    }

  /**
   * The stable-return-type admission: a value class, enum, `@Stable`/`@Immutable` class or stdlib-stable type, with the
   * marker searched up the supertype chain, since Compose puts stability on base interfaces
   * (`@Stable interface Shape`), so `RoundedCornerShape : CornerBasedShape : Shape` inherits it. Depth-capped and
   * visited-set bounded.
   */
  private fun isStableAutoReturnType(type: IrType): Boolean {
    val fq = type.classFqName?.asString() ?: return false
    if (fq in STDLIB_STABLE_RETURN_FQNS || fq.startsWith(KOTLINX_IMMUTABLE_PKG_PREFIX)) return true
    val cls = type.classOrNull?.owner ?: return false
    return hasStableClassContract(cls, HashSet(), 0)
  }

  /** The transitive stable-marker walk behind [isStableAutoReturnType] (mirrored in the registrar half). */
  private fun hasStableClassContract(cls: IrClass, visited: MutableSet<IrClass>, depth: Int): Boolean {
    if (!visited.add(cls)) return false
    if (cls.isValue) return true
    if (cls.kind == ClassKind.ENUM_CLASS) return true
    if (cls.annotations.any {
        val annoFq = it.type.classFqName?.asString()
        annoFq == STABLE_FQN || annoFq == IMMUTABLE_FQN
      }
    ) {
      return true
    }
    if (depth >= MAX_STABLE_SUPERTYPE_WALK) return false
    return cls.superTypes.any { st ->
      st.classOrNull?.owner?.let { hasStableClassContract(it, visited, depth + 1) } == true
    }
  }

  /**
   * The visibility bar for anything the module's registrar must reference (call, cast or read): public or internal,
   * since a `private`/`protected` symbol cannot be referenced from the generated registrar. Mirrored by the registrar's
   * auto-collection guard.
   */
  private fun isRegistrarVisible(visibility: DescriptorVisibility): Boolean =
    visibility == DescriptorVisibilities.PUBLIC || visibility == DescriptorVisibilities.INTERNAL

  /** A callee some registration can reach: [isRegistrarVisible], or file-private and registered from its file. */
  private fun isRegistrable(callee: IrSimpleFunction): Boolean =
    isRegistrarVisible(callee.visibility) || isFilePrivate(callee)

  /**
   * [isRegistrarVisible] applied to a container declaration and its whole enclosing chain. A declaration's own modifier
   * is not its reachability: in `private object Outer { object Inner }`, `Inner` is public but its effective
   * visibility, and so its klib `IdSignature`, is file-local. Admitting it would make the registrar reference it, and
   * on Kotlin/Native partial linkage would turn that reference into a throwing `IrLinkageError` inside the registrar
   * body: registration succeeds and the throw fires at render. Both halves must apply the walk (a stricter registrar
   * alone would leave an unregistered id).
   *
   * A `protected` link also ends the walk as not visible: the generated registrar is not a subclass. Over-rejection
   * costs only coverage; under-rejection costs a render-time crash. Bounded by [MAX_VISIBILITY_CHAIN_HOPS]. Mirrored by
   * `ComposableThunkInjector.isAutoVisible(IrClass)`.
   */
  private fun isRegistrarVisibleChain(cls: IrClass?): Boolean {
    var node: IrDeclarationWithVisibility? = cls ?: return false
    var hops = 0
    while (node != null && hops++ < MAX_VISIBILITY_CHAIN_HOPS) {
      if (!isRegistrarVisible(node.visibility)) return false
      // An IrFile or IrPackageFragment parent is not an IrDeclarationWithVisibility, so it ends the walk cleanly (a
      // top-level declaration). A local declaration's parent is one (an IrFunction with LOCAL visibility), so it is
      // rejected on the next iteration rather than escaping.
      node = node.parent as? IrDeclarationWithVisibility
    }
    return node == null // ran off the top cleanly; an overrun counts as not visible
  }

  /**
   * [isRegistrarVisibleChain] applied to a full type tree: the head classifier and every nested type argument. Needed
   * where the registrar bakes the whole `IrType` into its generated file (the view-model specialization's type
   * arguments): `viewModel<Wrap<PrivateThing>>()` has a visible head but a file-private nested classifier whose klib
   * signature is file-local, which would break the framework link. A star projection names no classifier and is fine; a
   * bare type parameter anywhere is declined. Mirrored by `ComposableThunkInjector.isAutoVisibleTypeTree`.
   */
  private fun isRegistrarVisibleTypeTree(type: IrType): Boolean {
    if (!isRegistrarVisibleChain(type.classOrNull?.owner)) return false
    val simple = type as? IrSimpleType ?: return true // no arguments to carry a hidden classifier
    return simple.arguments.all { a ->
      val nested = (a as? IrTypeProjection)?.type ?: return@all true // a star projection is fine
      isRegistrarVisibleTypeTree(nested)
    }
  }

  // ───────────────────────────── theme-token read chains (ops 10/11) ─────────────────────────────

  /**
   * A theme-token read chain as stacked ops netting exactly one pushed value, or null. Recognized outside in:
   *  1. a direct `SomeLocal.current` read ([directCurrentLocalId]): `[OP_CONSUME_COMPOSITION_LOCAL, localId]`;
   *  2. a computed singleton getter that inlines to a `.current` read ([inlinedCurrentLocalId], the `AppTheme.colors`
   *     case): the same op;
   *  3. a member-property read `.p` on a value produced by 1 to 3: the receiver's ops then
   *     `[OP_INVOKE_GETTER, getterId]`, at most [MAX_GETTER_CHAIN_HOPS] getter hops ([hops] counts the getter frames
   *     above this one).
   * Anything else gives null. The chain re-executes on every recomposition (consume plus real getters through the
   * runtime registries), so nothing is baked; an id the runtime has not registered is rejected at install.
   */
  private fun stackedChainOps(expr: IrExpression, hops: Int): List<Int>? {
    val call = expr.unwrapImplicit() as? IrCall ?: return null
    consumedLocalId(call)?.let { return listOf(OP_CONSUME_COMPOSITION_LOCAL, it) }
    if (hops >= MAX_GETTER_CHAIN_HOPS) return null // deeper than the cap: bail, never truncate
    val getterId = memberPropertyGetterId(call) ?: return null
    val receiver = call.dispatchReceiverArgument() ?: return null
    val receiverOps = stackedChainOps(receiver, hops + 1) ?: return null
    return receiverOps + listOf(OP_INVOKE_GETTER, getterId)
  }

  /**
   * The `localId` if [call] consumes a CompositionLocal, directly (`SomeLocal.current`) or through a one-level
   * computed-getter inline; null otherwise. `localId = "<local val property fqName>".hashCode()`, the formula the
   * runtime's `HotSwanCompositionLocalRegistry` keys by.
   */
  private fun consumedLocalId(call: IrCall): Int? =
    directCurrentLocalId(call) ?: inlinedCurrentLocalId(call)

  /**
   * A direct `SomeLocal.current` read: [call] is the getter of the compose-runtime property `current` (a member of
   * `CompositionLocal`, the package found through the [packageFqName] facade/class climb) whose receiver reads a stable
   * CompositionLocal `val` ([compositionLocalValFqName]). Returns that val's fqName hash, else null.
   */
  private fun directCurrentLocalId(call: IrCall): Int? {
    val callee = call.symbol.owner
    val property = callee.correspondingPropertySymbol?.owner ?: return null
    if (property.name.asString() != CURRENT_PROPERTY_NAME) return null
    if (callee.packageFqName() != COMPOSE_RUNTIME_PKG) return null
    val receiver = call.receiverArgument()?.unwrapImplicit() as? IrCall ?: return null
    return compositionLocalValFqName(receiver)?.hashCode()
  }

  /**
   * A computed singleton getter that inlines to a `.current` read, such as
   * `val colors: Colors @Composable get() = LocalColors.current`, returning the consumed local's id, else null. Gates:
   *  - the property is an immutable `val` in a top-level or `object` container ([isInStableSingletonContainer]), and
   *    the discarded receiver is null or an [IrGetObjectValue];
   *  - the getter body is present in IR ([singleReturnedExpression]), which means a same-module getter: a lazy IR
   *    function from another module loads a body only when it is `inline`, on every target, and a theme accessor is
   *    not. Cross-module accessors are served by [composableSingletonGetterOps], which invokes them through op-14; this
   *    cheaper same-module encoding is tried first;
   *  - the body is a single returned direct `.current` read ([directCurrentLocalId]): one level of inlining only.
   */
  private fun inlinedCurrentLocalId(call: IrCall): Int? {
    val callee = call.symbol.owner
    val property = callee.correspondingPropertySymbol?.owner ?: return null
    if (property.isVar || !property.isInStableSingletonContainer()) return null
    val receiver = call.receiverArgument()
    if (receiver != null && receiver.unwrapImplicit() !is IrGetObjectValue) return null
    val returned = singleReturnedExpression(callee) ?: return null // body absent (another module): bail
    val inner = returned.unwrapImplicit() as? IrCall ?: return null
    return directCurrentLocalId(inner) // one inlining level only: the body must be a direct `.current` read
  }

  /**
   * If [call] reads a stable CompositionLocal `val` (an immutable top-level or `object`-member property whose declared
   * type is the runtime's `CompositionLocal` or `ProvidableCompositionLocal`, matched by package prefix and
   * [COMPOSITION_LOCAL_TYPE_SUFFIX] so nothing outside the runtime package can spoof it), returns the property's
   * fqName, the `localId` hash subject; else null.
   */
  private fun compositionLocalValFqName(call: IrCall): String? {
    val getter = call.symbol.owner
    val property = getter.correspondingPropertySymbol?.owner ?: return null
    if (property.isVar || !property.isInStableSingletonContainer()) return null
    val typeFq = getter.returnType.classFqName?.asString() ?: return null
    if (!typeFq.startsWith("$COMPOSE_RUNTIME_PKG.") || !typeFq.endsWith(COMPOSITION_LOCAL_TYPE_SUFFIX)) {
      return null
    }
    return property.fqNameWhenAvailable?.asString()
  }

  /**
   * The `getterId` for a member-property read hop, `"<declaring class fqName>.<property name>".hashCode()` (the runtime
   * getter registry's formula), or null if [call] is not a member-property getter. The declaring class anchors the id;
   * an extension property and a top-level `val` fall outside the formula. Mutability is not gated: the hop re-executes
   * the real getter on every recomposition, as compiled code does.
   */
  private fun memberPropertyGetterId(call: IrCall): Int? {
    val property = call.symbol.owner.correspondingPropertySymbol?.owner ?: return null
    val declaringClass = property.parent as? IrClass ?: return null // member properties only
    val classFq = declaringClass.fqNameWhenAvailable?.asString() ?: return null
    return "$classFq.${property.name.asString()}".hashCode()
  }

  /**
   * The single expression a getter or function body returns (`get() = expr` as an [IrExpressionBody], or a block body
   * whose only statement is `return expr` or a bare tail expression); null for anything else (several statements, a
   * synthetic body, or no body, as for a declaration read from a library).
   */
  private fun singleReturnedExpression(fn: IrSimpleFunction): IrExpression? = when (val b = fn.body) {
    is IrExpressionBody -> b.expression
    is IrBlockBody -> when (val s = b.statements.singleOrNull()) {
      is IrReturn -> s.value
      is IrExpression -> s
      else -> null
    }
    else -> null
  }

  /** The argument in this call's dispatch-receiver slot, or null if it has none. */
  private fun IrCall.dispatchReceiverArgument(): IrExpression? {
    val idx = symbol.owner.parameters.indexOfFirst { it.kind == IrParameterKind.DispatchReceiver }
    return if (idx >= 0) arguments.getOrNull(idx) else null
  }

  /** The argument in this call's receiver slot (dispatch first, else extension), or null if neither exists. */
  private fun IrCall.receiverArgument(): IrExpression? =
    dispatchReceiverArgument() ?: extensionReceiverArgument()

  /**
   * Folds [expr] to a representable [Const] (a typed literal, a `VC_*` value class or a constant string template),
   * resolving through same-module top-level or `object` immutable `val` getters (a palette
   * `val Accent = Color(0xFF..)`, `val CornerPad = 8.dp`), bounded by [MAX_VAL_FOLD_DEPTH]. Anything not provably a
   * stable representable constant gives null: a `var`, a computed getter without a backing field (theme tokens such as
   * `LocalColors.current` convert live through [stackedChainOps] instead), a cross-module `val`, a non-value-class
   * object, or an arithmetic or foreign expression.
   *
   * Sound for the reload differ: a converted composable is fingerprinted by its produced model, which embeds the folded
   * const, so editing a same-module `val` changes the dependent model and re-pushes it. [stableValInitializer] limits
   * the fold to [home]-module `val`s because the iOS silent-stale gate reads only this module's manifest: a folded
   * cross-module `val` could go stale unnoticed.
   */
  private fun constFold(expr: IrExpression, depth: Int, home: IrModuleFragment?): Const? {
    val e = expr.unwrapImplicit()
    literalConst(e)?.let { return it }
    valueClassConst(e)?.let { return it }
    stringTemplateConst(e, depth, home)?.let { return it }
    if (depth < MAX_VAL_FOLD_DEPTH) {
      stableValInitializer(e, home)?.let { init -> return constFold(init, depth + 1, home) }
    }
    return null
  }

  /**
   * A string template whose every part folds to a constant (`"v$MAJOR.$MINOR"`) as one [Const.S], or null. Templates
   * lower to [IrStringConcatenation]; a template with a live part would need an opcode that joins runtime values, which
   * does not exist, and emitting one from this half alone would produce streams the device rejects.
   *
   * Only parts whose `toString()` is exactly specified on every platform are joined: `String`, `Int`/`Long` (decimal)
   * and `Boolean`. `Float`/`Double` are refused (their rendering differs between the JVM and Kotlin/Native), as are
   * value classes (`Dp.toString()` is not modelled); a refused part fails the whole template rather than producing a
   * wrong string. Recursion shares the [MAX_VAL_FOLD_DEPTH] budget.
   */
  private fun stringTemplateConst(expr: IrExpression, depth: Int, home: IrModuleFragment?): Const? {
    val concat = expr as? IrStringConcatenation ?: return null
    if (depth >= MAX_VAL_FOLD_DEPTH) return null
    val sb = StringBuilder()
    for (part in concat.arguments) {
      val rendered = when (val const = constFold(part.unwrapImplicit(), depth + 1, home)) {
        is Const.S -> const.value
        is Const.I -> const.value.toString()
        is Const.L -> const.value.toString()
        is Const.B -> const.value.toString()
        else -> return null // Float/Double/value class/nested/unfoldable (see the KDoc)
      }
      sb.append(rendered)
    }
    return Const.S(sb.toString())
  }

  /**
   * If [expr] calls the getter of a same-module ([home]) top-level or `object`-member immutable `val` with an in-IR
   * backing-field initializer, returns that initializer; else null. Gates: the same module as [home] (a cross-module
   * `val`'s edit would not re-derive this stream, and a klib does carry its initializer, so the check is needed); not a
   * `var`; a present backing-field initializer (excluding computed getters such as `get() = LocalColors.current` and
   * delegated `val`s); and a top-level or `object` container ([isInStableSingletonContainer]), so the value is not
   * per-instance.
   */
  private fun stableValInitializer(expr: IrExpression, home: IrModuleFragment?): IrExpression? {
    val call = expr as? IrCall ?: return null
    val property = call.symbol.owner.correspondingPropertySymbol?.owner ?: return null
    if (home == null || property.fileOrNull?.module !== home) return null // same-module only (see KDoc)
    if (property.isVar || !property.isInStableSingletonContainer()) return null
    return property.backingField?.initializer?.expression
  }

  /** True iff this property is declared at the top level or as an `object` member (a single, stable instance). */
  private fun IrProperty.isInStableSingletonContainer(): Boolean {
    val p = parent
    return p is IrPackageFragment || (p is IrClass && p.kind == ClassKind.OBJECT)
  }

  /**
   * Matches `remember { mutableStateOf(<seed>) }` and returns the seed, else null. Only the keyless
   * `remember(calculation)` overload whose lambda body is a single one-argument `mutableStateOf(..)`. The caller
   * classifies the seed: an Int literal emits `OP_REMEMBER_STATE`, another [constFold]-able seed
   * `OP_REMEMBER_STATE_CONST`, and anything else bails.
   */
  private fun rememberStateInitExpr(rememberCall: IrCall): IrExpression? {
    val params = rememberCall.symbol.owner.sourceValueParams()
    if (params.size != 1) return null // only `remember { … }` (no explicit keys) is supported
    val calc = rememberCall.argumentFor(params[0]) as? IrFunctionExpression ?: return null
    val calcBody = calc.function.body as? IrBlockBody ?: return null
    val single = calcBody.statements.singleOrNull() ?: return null
    val inner = when (single) {
      is IrReturn -> single.value
      is IrExpression -> single
      else -> return null
    }
    val ms = inner.unwrapImplicit() as? IrCall ?: return null
    if (!ms.symbol.owner.isCall(MUTABLE_STATE_OF)) return null
    val msParams = ms.symbol.owner.sourceValueParams()
    if (msParams.size != 1) return null
    return ms.argumentFor(msParams[0])?.unwrapImplicit()
  }

  /** A typed literal const, or null (not a const, or an unsupported const type). */
  private fun literalConst(expr: IrExpression): Const? {
    val const = expr as? IrConst ?: return null
    return when (val v = const.value) {
      is Int -> Const.I(v)
      is Boolean -> Const.B(v)
      is String -> Const.S(v)
      // Float, Long and Double have their own const-pool tags end to end (wire FloatConst/LongConst/DoubleConst,
      // manifest FL/LN/DB), so bare Float arguments (`Modifier.weight(1f)`) and Long/Double seeds convert.
      is Float -> Const.F(v)
      is Long -> Const.L(v)
      is Double -> Const.D(v)
      else -> null // Char and others have no const encoding
    }
  }

  /**
   * A value-class literal the interpreter can carry as `(kind, bits)`: `Color(<Long|Int literal>)` as
   * `Const.ValueClass(VC_COLOR, argbBits)` ([colorConst]), or `<literal>.dp` / `.sp` as
   * `Const.ValueClass(VC_DP|VC_SP, floatBits)` ([dimensionConst]). Anything else gives null rather than risk a
   * mis-typed value-class slot.
   */
  private fun valueClassConst(arg: IrExpression): Const? {
    val call = arg as? IrCall ?: return null
    return colorConst(call) ?: dimensionConst(call)
  }

  /**
   * `androidx.compose.ui.graphics.Color(<Long|Int literal>)` as `Const.ValueClass(VC_COLOR, argbBits)`, else null.
   * `Color(...)` is a top-level factory function (the constructor takes `ULong`), so its IR is an [IrCall]. Matched by
   * simple name and package, climbing past a file facade (a classpath `Color` has `fqNameWhenAvailable`
   * `…graphics.ColorKt.Color`). Exactly one source value parameter (a multi-argument `Color(r, g, b, a)` bails) whose
   * argument is an `IrConst` `Long` (the ARGB) or `Int` (widened).
   */
  private fun colorConst(call: IrCall): Const? {
    val callee = call.symbol.owner
    if (callee.name.asString() != COLOR_SIMPLE_NAME || callee.packageFqName() != COMPOSE_GRAPHICS_PKG) {
      return null
    }
    val param = callee.sourceValueParams().singleOrNull() ?: return null // multi-argument Color(r, g, b, a): bail
    val const = call.argumentFor(param)?.unwrapImplicit() as? IrConst ?: return null
    val bits: Long = when (val v = const.value) {
      is Long -> v
      is Int -> v.toLong()
      else -> return null // a non-Int/Long Color argument is not a supported literal
    }
    return Const.ValueClass(VC_COLOR, bits)
  }

  /**
   * `<Int|Float|Double literal>.dp` as `Const.ValueClass(VC_DP, floatBits)`, or `.sp` as the `VC_SP` equivalent, else
   * null. `12.dp` compiles to an [IrCall] of the extension-property getter with the literal as its extension receiver;
   * matched by property name, return type ([DP_FQN]/[TEXT_UNIT_FQN]) and package, so `.em`/`.pt` (also `TextUnit`) fail
   * the `sp` check and the match survives deserialization. `Int` and `Double` literals are converted with `.toFloat()`,
   * as androidx's own `Int.dp`/`Double.dp` getters do, so the value is bit-identical to the compiled one; only a
   * non-literal receiver bails. Carries only the `Float` bits (`floatToRawIntBits(value).toLong()`), not the packed
   * `Dp`/`TextUnit` `Long`; the device rebuilds the value.
   */
  private fun dimensionConst(call: IrCall): Const? {
    val callee = call.symbol.owner
    if (callee.packageFqName() != COMPOSE_UNIT_PKG) return null
    val kind = when {
      callee.isDimensionProperty(DP_PROPERTY_NAME, DP_FQN) -> VC_DP
      callee.isDimensionProperty(SP_PROPERTY_NAME, TEXT_UNIT_FQN) -> VC_SP
      else -> return null // another `androidx.compose.ui.unit` property (`.em`, `.pt`, …)
    }
    val receiver = call.extensionReceiverArgument()?.unwrapImplicit() as? IrConst ?: return null
    val floatValue: Float = when (val v = receiver.value) {
      is Int -> v.toFloat()
      is Float -> v
      // androidx defines `Double.dp`/`Double.sp` as `Dp(this.toFloat())` / `pack(UNIT_TYPE_SP, this.toFloat())`, so the
      // same narrowing reproduces the compiled value bit for bit.
      is Double -> v.toFloat()
      else -> return null // androidx declares no `.dp` on Long or Char
    }
    return Const.ValueClass(kind, java.lang.Float.floatToRawIntBits(floatValue).toLong())
  }

  /**
   * Whether this callee is the `androidx.compose.ui.unit` extension-property getter of [propertyName] returning
   * [returnFqn] (`<get-dp>` for `dp: Dp`). Matches the property name through
   * [IrSimpleFunction.correspondingPropertySymbol], which is deserialization-stable, rather than the raw getter name.
   */
  private fun IrSimpleFunction.isDimensionProperty(propertyName: String, returnFqn: String): Boolean =
    correspondingPropertySymbol?.owner?.name?.asString() == propertyName &&
      returnType.classFqName?.asString() == returnFqn

  // ───────────────────────────── literals an interpreted body reads through the patch overlay ─────────────────────

  /**
   * `[OP_LOAD_LITERAL, key, default, kind]` for a literal the literal wrap keys, or null (the ladder pushes a
   * constant). Only when this compile reads literals ([ConversionState.literalKeys]), so a build with literal patching
   * off keeps its streams.
   *
   * Three shapes, each one the wrap rewrites: a literal, the one literal a `Color(…)`, `.dp` or `.sp` is built from,
   * and a read of a top-level constant `val` the wrap inlines at its reader, under the key of its declaring file when
   * that is this body's own file ([LiteralKeyIndex.homePath]). The key is the wrap's `"<file name>:<start offset>"`
   * behind [INTERPRETED_LITERAL_KEY_PREFIX], so the IDE sends an edit's patch to this body under a key no compiled
   * reader shares and need not route such edits to the structural reload.
   */
  private fun literalReadOps(expr: IrExpression, scope: BodyScope): List<Int>? {
    val index = scope.conversion.literalKeys ?: return null
    val e = expr.unwrapImplicit()
    val read = index.valReads[e] ?: literalReadOf(e, index.constKeys) ?: return null
    val key = scope.stageConst(Const.S(INTERPRETED_LITERAL_KEY_PREFIX + read.key))
    return listOf(OP_LOAD_LITERAL, key, scope.stageConst(read.default), read.kind)
  }

  /** The read of [e] when it is a keyed literal or a value-class literal built from one, else null. */
  private fun literalReadOf(e: IrExpression, keys: Map<IrConst, String>): LiteralRead? {
    if (e is IrConst) return keys[e]?.let { key -> literalConst(e)?.let { LiteralRead(key, it, LITERAL_KIND_PLAIN) } }
    val (kind, literal) = valueClassLiteral(e) ?: return null
    val key = keys[literal] ?: return null
    return literalConst(literal)?.let { LiteralRead(key, it, kind) }
  }

  /** A fresh index of what the literal wrap keys in [fn]'s body ([mergeLiteralKeys]). */
  internal fun literalKeyIndex(fn: IrSimpleFunction): LiteralKeyIndex =
    LiteralKeyIndex(fn.fileOrNull?.fileEntry?.name).also { mergeLiteralKeys(it, fn, withDefaults = false) }

  /**
   * Adds what the literal wrap keys in [fn] to [index], found the way `LiteralWrapTransformer` finds it: every literal
   * under a composable except inside a `remember`-like call's arguments or an annotation, skipping 0, 1, booleans and
   * chars, of type String, Int, Long, Float or Double; and, at each read of a top-level constant `val` the wrap
   * inlines, that initializer's literals under the declaring file's name.
   *
   * [withDefaults] adds the parameters' default expressions: an op-20 expansion evaluates an omitted argument's default
   * in the stream, while a converted body's own defaults stay in its compiled shell, which reads them through the
   * wrapper.
   *
   * It errs toward more keys where the two passes could part: a key found here that the stream does not read is
   * reported blind and costs one literal edit the structural reload, while a key the wrap has and this missed would be
   * a patch no interpreted reader sees.
   */
  internal fun mergeLiteralKeys(index: LiteralKeyIndex, fn: IrSimpleFunction, withDefaults: Boolean) {
    if (!index.indexed.add(fn)) return
    val filePath = fn.fileOrNull?.fileEntry?.name ?: return
    val fileName = filePath.substringAfterLast('/')
    val homeFile = index.homePath != null && filePath == index.homePath
    val visitor = object : IrVisitorVoid() {
      var rememberDepth = 0
      var annotationDepth = 0

      override fun visitElement(element: IrElement) {
        element.acceptChildrenVoid(this)
      }

      override fun visitCall(expression: IrCall) {
        val owner = expression.symbol.owner
        val property = owner.correspondingPropertySymbol?.owner
        if (property != null && owner == property.getter) inlinedValRead(expression, property)
        val rememberLike = isWrapRememberLike(owner)
        if (rememberLike) rememberDepth++
        try {
          if (!rememberLike && isWrapEffect(owner)) visitEffectArguments(expression) else expression.acceptChildrenVoid(this)
        } finally {
          if (rememberLike) rememberDepth--
        }
      }

      // `LiteralWrapTransformer.visitEffectCall`, mirrored: an effect's block runs once per launch, so its literals are
      // not keys; its other arguments are read every composition and stay keys.
      private fun visitEffectArguments(expression: IrCall) {
        val block = expression.arguments.indexOfLast { arg ->
          arg is IrFunctionExpression || (arg as? IrTypeOperatorCall)?.argument is IrFunctionExpression
        }
        for ((i, arg) in expression.arguments.withIndex()) {
          if (arg == null) continue
          if (i == block) rememberDepth++
          try {
            arg.acceptVoid(this)
          } finally {
            if (i == block) rememberDepth--
          }
        }
      }

      override fun visitGetField(expression: IrGetField) {
        expression.symbol.owner.correspondingPropertySymbol?.owner?.let { inlinedValRead(expression, it) }
        expression.acceptChildrenVoid(this)
      }

      override fun visitConstructorCall(expression: IrConstructorCall) {
        val annotation = (expression.symbol.owner.parent as? IrClass)?.kind == ClassKind.ANNOTATION_CLASS
        if (annotation) annotationDepth++
        try {
          expression.acceptChildrenVoid(this)
        } finally {
          if (annotation) annotationDepth--
        }
      }

      override fun visitConst(expression: IrConst) {
        if (rememberDepth > 0 || annotationDepth > 0) return
        val key = wrappedLiteralKey(expression, fileName) ?: return
        if (homeFile) {
          index.constKeys[expression] = key
          index.allKeys += key
        } else {
          index.foreignPaths += filePath
        }
      }

      private fun inlinedValRead(read: IrExpression, property: IrProperty) {
        if (rememberDepth > 0 || annotationDepth > 0) return
        val initializer = inlinedConstValInitializer(property) ?: return
        val declaringPath = (property.parent as? IrFile)?.fileEntry?.name ?: return
        val declaringFile = declaringPath.substringAfterLast('/')
        val keys = java.util.IdentityHashMap<IrConst, String>()
        initializer.acceptVoid(object : IrVisitorVoid() {
          override fun visitElement(element: IrElement) {
            element.acceptChildrenVoid(this)
          }

          override fun visitConst(expression: IrConst) {
            wrappedLiteralKey(expression, declaringFile)?.let { keys[expression] = it }
          }
        })
        if (keys.isEmpty()) return
        if (declaringPath != index.homePath) {
          index.foreignPaths += declaringPath
          return
        }
        index.allKeys += keys.values
        literalReadOf(initializer.unwrapImplicit(), keys)?.let { index.valReads[read] = it }
      }
    }
    if (withDefaults) fn.parameters.forEach { it.defaultValue?.acceptVoid(visitor) }
    fn.body?.acceptVoid(visitor)
  }

  /**
   * The wrap keys [model] reads through the overlay ([OP_LOAD_LITERAL]), nested streams included, without the
   * [INTERPRETED_LITERAL_KEY_PREFIX] the stream carries them under.
   */
  internal fun literalReadKeysOf(model: OpStreamModel): Set<String> {
    val keys = LinkedHashSet<String>()
    fun walk(m: OpStreamModel) {
      var i = 0
      while (i < m.ops.size) {
        val width = opWidth(m.ops, i) ?: break
        if (m.ops[i] == OP_LOAD_LITERAL) {
          (m.consts.getOrNull(m.ops[i + 1]) as? Const.S)?.let { keys += it.value.removePrefix(INTERPRETED_LITERAL_KEY_PREFIX) }
        }
        i += width
      }
      for (c in m.consts) if (c is Const.Nested) walk(c.stream)
    }
    walk(model)
    return keys
  }

  /**
   * [model] with every [OP_LOAD_LITERAL] key replaced by an empty string, nested streams included: what a covered
   * fingerprint digests. A key is an offset into its file, so a line added above the body moves it, and the fingerprint
   * promises that an edit which changes nothing the body does moves nothing. A body whose keys moved while it runs
   * installed is still re-pushed: the session record compares key lists ([literalReadKeysOf]), not fingerprints.
   * A stream this cannot walk is returned as it is, which only costs a push.
   */
  internal fun withoutLiteralKeys(model: OpStreamModel): OpStreamModel {
    val keyIndices = HashSet<Int>()
    var i = 0
    while (i < model.ops.size) {
      val width = opWidth(model.ops, i) ?: return model
      if (model.ops[i] == OP_LOAD_LITERAL) keyIndices += model.ops[i + 1]
      i += width
    }
    var changed = keyIndices.isNotEmpty()
    val consts = model.consts.mapIndexed { idx, c ->
      when {
        idx in keyIndices -> Const.S("")
        c is Const.Nested -> {
          val nested = withoutLiteralKeys(c.stream)
          if (nested === c.stream) c else Const.Nested(nested).also { changed = true }
        }
        else -> c
      }
    }
    return if (changed) OpStreamModel(model.ops, consts, model.valueParamCount) else model
  }

  /**
   * The [readKeys] of [fn]'s stream that name a literal of [fn]'s own body: in its own file, inside the body's span.
   * While [fn] runs installed, no compiled code reads one of these, since every call reaches the stream through its
   * reload site; a default expression is outside the span because the compiled shell evaluates it. An `inline` function
   * is left out, since callers compiled against it carry copies of its body.
   */
  internal fun ownLiteralKeysOf(fn: IrFunction, readKeys: Collection<String>): List<String> {
    if (fn.isInline) return emptyList()
    val body = fn.body ?: return emptyList()
    val fileName = fn.fileOrNull?.fileEntry?.name?.substringAfterLast('/') ?: return emptyList()
    if (body.startOffset < 0 || body.endOffset < body.startOffset) return emptyList()
    val prefix = "$fileName:"
    return readKeys.filter { key ->
      key.startsWith(prefix) &&
        key.substring(prefix.length).toIntOrNull()?.let { it >= body.startOffset && it < body.endOffset } == true
    }.sorted()
  }

  /** The wrap's key for [c] in [fileName], or null for a literal it leaves alone ([mergeLiteralKeys]). */
  private fun wrappedLiteralKey(c: IrConst, fileName: String): String? {
    if (c.startOffset < 0) return null
    when (val v = c.value) {
      is Int -> if (v == 0 || v == 1) return null
      is Long -> if (v == 0L || v == 1L) return null
      is String, is Float, is Double -> Unit
      else -> return null // null, Boolean, Char and the rest: never wrapped
    }
    return "$fileName:${c.startOffset}"
  }

  /** The initializer the wrap inlines at a read of [property], or null when it keeps the field read. */
  private fun inlinedConstValInitializer(property: IrProperty): IrExpression? {
    if (property.parent !is IrFile) return null
    if (property.isVar || property.isConst || property.isLateinit || property.isExpect || property.isDelegated) return null
    val initializer = property.backingField?.initializer?.expression ?: return null
    return initializer.takeIf { isCheapConstantInitializer(it) }
  }

  /** The wrap's inlining admission, mirrored: a literal, or a value-class result built only from such (depth 3). */
  private fun isCheapConstantInitializer(expression: IrExpression, depth: Int = 0): Boolean {
    if (depth > 3) return false
    if (expression is IrConst) return true
    val isValueClassResult = expression.type.classOrNull?.owner?.isValue == true
    val args = when (expression) {
      is IrConstructorCall -> if (isValueClassResult) expression.arguments else return false
      is IrCall -> if (isValueClassResult) expression.arguments else return false
      else -> return false
    }
    if (args.none { it is IrConst }) return false
    return args.all { it == null || isCheapConstantInitializer(it, depth + 1) }
  }

  /** The wrap's `remember`-like callees, mirrored: their arguments are never wrapped (a cached slot never re-reads). */
  private fun isWrapRememberLike(callee: IrSimpleFunction): Boolean {
    if (callee.name.asString() !in WRAP_REMEMBER_LIKE_NAMES) return false
    var p = callee.parent
    if (p is IrClass) p = p.parent
    val pkg = (p as? IrPackageFragment)?.packageFqName?.asString() ?: return false
    return pkg == "androidx.compose.runtime" || pkg == "androidx.compose.runtime.internal" ||
      pkg == "androidx.compose.runtime.saveable"
  }

  /** The wrap's effect callees, mirrored ([EFFECT_CALLEES]): an effect's block is never wrapped, its keys are. */
  private fun isWrapEffect(callee: IrSimpleFunction): Boolean =
    callee.name.asString() in EFFECT_CALLEES &&
      (callee.parent as? IrPackageFragment)?.packageFqName?.asString() == COMPOSE_RUNTIME_PKG

  /** `LiteralWrapTransformer.REMEMBER_LIKE_NAMES`, mirrored and pinned by `LiteralWrapMirrorContractTest`. */
  internal val WRAP_REMEMBER_LIKE_NAMES: Set<String> = setOf(
    "remember", "cache", "rememberSaveable", "rememberCoroutineScope", "rememberUpdatedState",
    "rememberInfiniteTransition", "produceState", "derivedStateOf", "mutableStateOf", "mutableStateListOf",
    "mutableStateMapOf", "key", "movableContentOf",
  )

  /** The literal a value-class literal (`Color(…)`, `12.dp`, `14.sp`) is built from, with its `VC_*` kind; else null. */
  private fun valueClassLiteral(expr: IrExpression): Pair<Int, IrConst>? {
    val call = expr as? IrCall ?: return null
    val callee = call.symbol.owner
    if (callee.name.asString() == COLOR_SIMPLE_NAME && callee.packageFqName() == COMPOSE_GRAPHICS_PKG) {
      val param = callee.sourceValueParams().singleOrNull() ?: return null
      val const = call.argumentFor(param)?.unwrapImplicit() as? IrConst ?: return null
      return if (const.value is Long || const.value is Int) VC_COLOR to const else null
    }
    if (callee.packageFqName() != COMPOSE_UNIT_PKG) return null
    val kind = when {
      callee.isDimensionProperty(DP_PROPERTY_NAME, DP_FQN) -> VC_DP
      callee.isDimensionProperty(SP_PROPERTY_NAME, TEXT_UNIT_FQN) -> VC_SP
      else -> return null
    }
    val receiver = call.extensionReceiverArgument()?.unwrapImplicit() as? IrConst ?: return null
    return if (receiver.value is Int || receiver.value is Float || receiver.value is Double) kind to receiver else null
  }

  /** The argument in this call's extension-receiver slot, or null if it has none. */
  private fun IrCall.extensionReceiverArgument(): IrExpression? {
    val idx = symbol.owner.parameters.indexOfFirst { it.kind == IrParameterKind.ExtensionReceiver }
    return if (idx >= 0) arguments.getOrNull(idx) else null
  }

  /**
   * The unhashed, collision-free stable key for [fn] itself: the exact `"<fqName>(<loweredSig>)"` string that
   * [calleeKey] and [funKeyFor] hash into the 32-bit funKey. The silent-stale gate keys per-declaration fingerprints by
   * this string rather than the funKey, since a hash collision would let a changed declaration pass as unchanged. Null
   * when [fn] has no resolvable fq-name.
   */
  public fun stableKey(fn: IrSimpleFunction): String? {
    val fqName = fn.fqNameWhenAvailable?.asString() ?: return null
    val signature = (
      fn.receiverParams().map { it.receiverKeyToken() } +
        fn.sourceValueParams().map { it.loweredParamTypeName() }
      ).joinToString(",")
    return "$fqName($signature)"
  }

  /**
   * The dispatch id of a callee `@Composable`, `"<fqName>(<loweredParamTypeFqns>)".hashCode()`, identical to the
   * runtime's `hotswanFunKey(...)` and the post-lowering `composableFunKey(...)`. Null without a resolvable fq-name.
   * Derived from [stableKey], so the key string has one derivation in this module.
   */
  private fun calleeKey(callee: IrSimpleFunction): Int? = stableKey(callee)?.hashCode()

  /**
   * The parameter's lowered type fq-name, what `composableFunKey` sees after Compose lowering. Regular types are
   * unchanged, but a `@Composable` function type (a K2 `ComposableFunction{N}` kind, or an annotated
   * `kotlin.Function{N}`, see [composableFunctionArity]) lowers to `Function{N+2}` (Compose appends `$composer` and
   * `$changed`), so the component must be `kotlin.Function{N+2}` to match the runtime key and the post-lowering
   * `composableFunKeyString` (FunKey.kt). Rendering the raw `ComposableFunction{N}` would fork every id involving a
   * content parameter.
   */
  private fun IrValueParameter.loweredParamTypeName(): String {
    composableFunctionArity()?.let { arity -> return "$FUNCTION_FQN_PREFIX${arity + 2}" }
    type.classFqName?.asString()?.let { return it }
    // A bare type-parameter reference renders its identity (`?<idx>` for the owning function's parameter, `?c<idx>` for
    // the owning class's): Kotlin/Native allows `<A, B> F(a: A, b: B)` beside `<A> F(a: A, b: A)`, and one shared `"?"`
    // would map both overloads to one key. Mirrored by the registrar's `bareTpTokenOrFq`.
    val tp = (type.classifierOrNull as? IrTypeParameterSymbol)?.owner ?: return "?"
    val fn = parent as? IrSimpleFunction
    fn?.typeParameters?.indexOfFirst { it.symbol == tp.symbol }?.takeIf { it >= 0 }?.let { return "?$it" }
    (fn?.parent as? IrClass)?.typeParameters?.indexOfFirst { it.symbol == tp.symbol }
      ?.takeIf { it >= 0 }?.let { return "?c$it" }
    return "?"
  }

  /** True iff this param is a `@Composable` function type (`@Composable ()->Unit` = a content lambda). */
  private fun IrValueParameter.isComposableFunctionType(): Boolean = composableFunctionArity() != null

  /**
   * The arity (source parameter count, receiver included) of this parameter's `@Composable` function type, or null. The
   * single derivation behind [isComposableFunctionType] and [loweredParamTypeName], recognizing two shapes:
   *  - K2 (every real compile): the Compose FIR plugin's function-type kind, classifier
   *    `androidx.compose.runtime.internal.ComposableFunction{N}` (a receiver-scoped `@Composable T.() -> Unit` counts
   *    its receiver, so plain content is N = 0). The kind is the marker; no `@Composable` type annotation is present;
   *  - without the Compose FIR extension (the golden-stub vantage): a `kotlin.Function{N}` with the `@Composable` type
   *    annotation.
   * The arity parse doubles as the gate: a same-prefix classifier without trailing digits is not recognized.
   */
  private fun IrValueParameter.composableFunctionArity(): Int? = type.composableFunctionArity()

  /** [IrValueParameter.composableFunctionArity] of any type, so a value's function type is read the same way. */
  private fun IrType.composableFunctionArity(): Int? {
    val fq = classFqName?.asString() ?: return null
    if (fq.startsWith(COMPOSABLE_FUNCTION_FQN_PREFIX)) {
      return fq.removePrefix(COMPOSABLE_FUNCTION_FQN_PREFIX).toIntOrNull()
    }
    if (fq.startsWith(FUNCTION_FQN_PREFIX) &&
      annotations.any { it.type.classFqName?.asString() == COMPOSABLE_FQN }
    ) {
      return fq.removePrefix(FUNCTION_FQN_PREFIX).toIntOrNull()
    }
    return null
  }

  /**
   * The parameters a content-lambda literal binds, in the order the nested stream's `params'` layout places them:
   * op-6's none, op-18's `[scope]`, op-40's `[scope, item]`. Null means the lambda binds nothing that layout can carry,
   * a refusal on the slot's shape before the body is walked. [classifyCall] calls this too, so the diagnostic and the
   * converter cannot disagree.
   *
   * A context parameter binds exactly as an extension receiver does: `@Composable context(Ctx) () -> Unit` and
   * `@Composable Ctx.() -> Unit` compile to the same `Function3<Ctx, Composer, Int, Unit>`, a callee's
   * `with(ctx) { content() }` lowers to the same `invoke(ctx, composer, changed)`, and the interpreter's op-18 handler
   * puts whatever it is handed at `params'[0]` without a type check.
   *
   * Shapes: `Ctx.() -> Unit` gives `[ext]`, `(T) -> Unit` `[value]`, `context(Ctx) () -> Unit` `[ctx]`;
   * `Ctx.(T) -> Unit`, `(A, B) -> Unit` and `context(Ctx) (T) -> Unit` give the pair in IR order, op-40's
   * `[scope, item]`. `context(A, B) () -> Unit` and `context(A) B.() -> Unit` are refused (`firstOrNull`, then the size
   * check): op-40's two slots are `scope` and `item` in a contract the runtime pins, and no callee of either shape has
   * been verified. They refuse by name ([ProducerSkipReasonCode.CONTENT_BINDER_SHAPE]).
   */
  private fun contentLambdaBinders(lambda: IrFunctionExpression, arity: Int?): List<IrValueParameter>? {
    val fn = lambda.function
    // The op-18/op-40 scope binder: the extension receiver or the first context parameter, which the callee's `invoke`
    // passes in the same leading position. `firstOrNull`, not `filter`: a second context parameter has nowhere to land,
    // so the size check below refuses the call rather than dropping it.
    val scopeBinder = fn.parameters.firstOrNull {
      it.kind == IrParameterKind.ExtensionReceiver || it.kind == IrParameterKind.Context
    }
    return when (arity) {
      0 -> emptyList()
      // op-18: one binder at `params'[0]`, the receiver for `ScopeT.() -> Unit`, else the value parameter of
      // `(T) -> Unit`.
      1 -> listOf(scopeBinder ?: fn.sourceValueParams().singleOrNull() ?: return null)
      // op-40: `[scope, item]`; a lambda with two value parameters and no receiver (`(A, B) -> Unit`) binds them in
      // order.
      2 -> (listOfNotNull(scopeBinder) + fn.sourceValueParams()).takeIf { it.size == 2 }
      // arity 3+ (and an unrecognized function type) has no `params'` layout at all.
      else -> null
    }
  }

  /** The Compose-source value params: Regular, non-`$composer`, non-`$`-synthetic (mirrors `hotswanSourceValueParams`). */
  private fun IrSimpleFunction.sourceValueParams(): List<IrValueParameter> =
    parameters.filter {
      it.kind == IrParameterKind.Regular &&
        it.type.classFqName?.asString() != COMPOSER_FQN &&
        !it.name.asString().startsWith("\$")
    }

  /**
   * The composable's context parameters and extension receiver, in IR order (dispatch, context…, extension, regular…).
   * Mirrors `FunKey.hotswanReceiverParams` in `:interpreter-compiler`; the dispatch receiver is excluded because a
   * member's `fqName` already names its class, so it enters neither the key nor the block parameter space.
   */
  private fun IrSimpleFunction.receiverParams(): List<IrValueParameter> =
    parameters.filter { it.kind == IrParameterKind.Context || it.kind == IrParameterKind.ExtensionReceiver }

  /**
   * The reload block's parameter space: [receiverParams] then [sourceValueParams]. Mirrors `FunKey.hotswanBlockParams`:
   * `OP_LOAD_PARAM <i>` indexes these and their count becomes [OpStreamModel.valueParamCount], while the adapter
   * numbers the block's `a1..aM` slots over its own copy of the list. A divergence would cast the installed body to the
   * wrong `FunctionN` and every read would land on the wrong slot.
   */
  private fun IrSimpleFunction.blockParams(): List<IrValueParameter> = receiverParams() + sourceValueParams()

  /**
   * The receiver key token, identical to `FunKey.receiverKeyToken`: the `^ext:`/`^ctx:` marker plus the parameter's
   * [loweredParamTypeName]. `^` is reserved: no class fq-name, bare type-parameter token (`?0`, `?c0`) or other marker
   * in this module (`@` for omitted slots, `#` for masking and arity markers, `<`/`>` for generic factory ids) contains
   * it, so a signature carrying one cannot equal an id any other formula mints, in particular the op-14 curated
   * value-EXIT id `"<fqName>(<receiverFq>)"`.
   */
  private fun IrValueParameter.receiverKeyToken(): String =
    if (kind == IrParameterKind.ExtensionReceiver) {
      RECEIVER_TOKEN_EXTENSION + loweredParamTypeName()
    } else {
      RECEIVER_TOKEN_CONTEXT + loweredParamTypeName()
    }

  /**
   * Whether the registrar may generate a statically typed call to this generic [callee]. The producer half of
   * `ComposableThunkInjector.typeParamsErasable`, re-derived because the modules share no dependency; the two must
   * agree, or the producer emits a stream that is pushed and rejected on every reload. Pinned by
   * [GenericErasureAdmissionMirror]'s shared golden.
   *
   * Refused, each for a concrete unsoundness:
   *  - reified: the callee compiles `value is T` / `T::class` against the call site's argument, so any erasure makes
   *    `is T` always true;
   *  - an intersection bound (`where T : A, T : B`): no single type denotes `A & B`;
   *  - a self-referential or dependent bound (`T : Comparable<T>`, `where S : T`): substituting it leaves the callee's
   *    own type-parameter symbol dangling in the registrar's file, which Kotlin/Native partial linkage turns into a
   *    `throw IrLinkageError` inside a registered invoker.
   * Everything else erases to its bound (`Any?` when unbounded), including a bare-`T` value parameter, whose id token
   * is its type-parameter identity ([loweredParamTypeName]).
   */
  private fun calleeTypeParamsErasable(callee: IrSimpleFunction): Boolean {
    if (callee.typeParameters.isEmpty()) return true
    for (tp in callee.typeParameters) {
      if (tp.isReified) return false
      // `Any?` is the implicit default bound and carries no information; dropping it makes a plain `<T>` unbounded.
      val declared = tp.superTypes.filter { !it.isNullableAny() }
      if (declared.size > 1) return false
      if (declared.size == 1 && declared[0].mentionsTypeParameter()) return false
    }
    // A bare type-parameter value parameter (`AnimatedContent(targetState: S)`) is erasable: the invoker casts to the
    // bound (`Any?` when unbounded), as for op-13 factories. Mirrored in `ComposableThunkInjector.typeParamsErasable`.
    return true
  }

  /** True if this type references a type parameter anywhere (head classifier or any nested argument). */
  private fun IrType.mentionsTypeParameter(): Boolean {
    if (classifierOrNull is IrTypeParameterSymbol) return true
    val simple = this as? IrSimpleType ?: return false
    return simple.arguments.any { a ->
      (a as? IrTypeProjection)?.type?.mentionsTypeParameter() == true
    }
  }

  /** True iff `@Composable`-annotated (the EXIT-target marker at this pre-lowering vantage). */
  private fun IrSimpleFunction.isComposable(): Boolean =
    annotations.any { it.type.classFqName?.asString() == COMPOSABLE_FQN }

  /**
   * True if this callee is `invoke` on a function type: the call invokes a lambda value (`content()`), not a compiled
   * `@Composable` declaration. On K2 a `@Composable` lambda's `invoke` carries the `@Composable` annotation, so
   * [isComposable] cannot tell them apart. Matched by the dispatch receiver's classifier (or the declaring class)
   * against `kotlin.Function{N}` and `ComposableFunction{N}`.
   */
  private fun IrSimpleFunction.isFunctionTypeInvoke(): Boolean {
    if (name.asString() != "invoke") return false
    val ownerFq = parameters.firstOrNull { it.kind == IrParameterKind.DispatchReceiver }
      ?.type?.classFqName?.asString()
      ?: (parent as? IrClass)?.fqNameWhenAvailable?.asString()
      ?: return false
    return ownerFq.startsWith(FUNCTION_FQN_PREFIX) || ownerFq.startsWith(COMPOSABLE_FUNCTION_FQN_PREFIX)
  }

  /**
   * True if this is the `androidx.compose.runtime.<simpleName>` top-level callable (`remember`, `mutableStateOf`),
   * matched by simple name and package, climbing past a file-facade parent: a classpath-deserialized callable's parent
   * is its facade class (so `fqNameWhenAvailable` names the facade), while an in-module one sits directly in its
   * `IrFile`. As `LiteralWrapTransformer.isRememberLikeCall` does.
   */
  private fun IrSimpleFunction.isCall(simpleName: String): Boolean =
    name.asString() == simpleName && packageFqName() == COMPOSE_RUNTIME_PKG

  /**
   * True if this is the `kotlin.collections.<simpleName>` top-level callable (`forEach`, `forEachIndexed`), with the
   * same package climb as [isCall] (the stdlib versions sit under the `CollectionsKt` facade); a user-defined `forEach`
   * is not matched.
   */
  private fun IrSimpleFunction.isCollectionsCall(simpleName: String): Boolean =
    name.asString() == simpleName && packageFqName() == KOTLIN_COLLECTIONS_PKG

  /**
   * True if this is the root `kotlin` package's top-level callable named [simpleName] (`repeat`), with the same package
   * climb (under the `LibraryKt` facade); `kotlin.text.repeat` and an app-local `repeat` are not matched.
   */
  private fun IrSimpleFunction.isKotlinRootCall(simpleName: String): Boolean =
    name.asString() == simpleName && packageFqName() == KOTLIN_ROOT_PKG

  /** The enclosing package fq-name, climbing past a file-facade / class parent (see [isCall]). */
  private fun IrSimpleFunction.packageFqName(): String? {
    var p: IrDeclarationParent = parent
    if (p is IrClass) p = p.parent
    return (p as? IrPackageFragment)?.packageFqName?.asString()
  }

  /** The value argument bound to [param] on this call (parallel `arguments`/`parameters` indexing), or null. */
  private fun IrCall.argumentFor(param: IrValueParameter): IrExpression? {
    val idx = symbol.owner.parameters.indexOf(param)
    return if (idx >= 0) arguments.getOrNull(idx) else null
  }

  /** True iff this expression is the trivial `Unit` value (an implicit lambda tail), which is a no-op skip. */
  private fun IrExpression.isUnitValue(): Boolean =
    this is IrGetObjectValue && type.classFqName?.asString() == UNIT_FQN

  /**
   * The content-lambda literal carried by a content argument, or null. On real compiles the argument is the
   * [IrFunctionExpression] itself (the K2 `ComposableFunction{N}` kinds are true function types, so a literal never
   * SAM-wraps). The [IrTypeOperator.SAM_CONVERSION] peel exists for the golden fixtures only, whose stand-in
   * `ComposableFunction0` is an ordinary `fun interface`; it is inert outside them.
   */
  private fun IrExpression.asContentLambda(): IrFunctionExpression? {
    val e = unwrapImplicit()
    if (e is IrFunctionExpression) return e
    if (e is IrTypeOperatorCall && e.operator == IrTypeOperator.SAM_CONVERSION) {
      return e.argument.unwrapImplicit() as? IrFunctionExpression
    }
    return null
  }

  /**
   * Peels compiler-inserted implicit type operators (`IMPLICIT_COERCION_TO_UNIT`, as for a bare `remember { … }`
   * statement, and `IMPLICIT_CAST`) to reach the underlying expression. An explicit `as` (`IrTypeOperator.CAST`) is a
   * real operation and is not peeled.
   */
  private fun IrExpression.unwrapImplicit(): IrExpression {
    var e: IrExpression = this
    while (e is IrTypeOperatorCall &&
      (e.operator == IrTypeOperator.IMPLICIT_COERCION_TO_UNIT || e.operator == IrTypeOperator.IMPLICIT_CAST)
    ) {
      e = e.argument
    }
    return e
  }

  /**
   * A braced value arm, `if (c) { x } else y`: an origin-less block whose one statement is its value, so the arm is `x`
   * (`{ Modifier.border(…) }`). Only the braces: a block with statements before its value, or one the compiler built
   * for something else (it carries an origin), stays a block.
   */
  private fun IrExpression.unwrapBracedArm(): IrExpression {
    val block = this as? IrBlock ?: return this
    if (block.origin != null || block is IrReturnableBlock) return this
    return (block.statements.singleOrNull() as? IrExpression)?.unwrapImplicit() ?: this
  }

  // ───────────────────────────── OP_MAKE_LAMBDA: the baseline-lambda emission ─────────────────────────────

  /**
   * Diagnosis only: an event lambda that converted neither as data (op-47) nor from its compiled baseline (op-19). An
   * unedited lambda rides op-19, so op-19's refusal is what decides the body's coverage: it becomes the note, with
   * op-47's cause kept after it (op-47's cause alone only says why an edited lambda cannot ride). [noteBefore] is the
   * note from before op-47 ran, so a note op-47 did not leave is not quoted as its cause.
   */
  private fun noteLambdaRefusal(arg: IrExpression, scope: BodyScope, noteBefore: ProducerBail?) {
    val conversion = scope.conversion
    if (!conversion.diagnosing) return
    val lambda = arg as? IrFunctionExpression ?: return
    if (lambda.isComposableFunctionExpressionType()) return
    val baseline = runCatching { makeLambdaRefusal(lambda, scope) }.getOrNull() ?: return
    val asData = conversion.pending?.takeIf { it !== noteBefore }
    val (what, dataOp) = if (lambda.function.isSuspend) "a suspend lambda" to "op-42" else "an event lambda" to "op-47"
    conversion.pending = ProducerBail(
      ProducerSkipReasonCode.ARG_UNSUPPORTED,
      "$what converts neither from its compiled baseline nor as data — deepest cause: op-19 refuses it: " +
        // One `deepest cause:` per record, which diagnostics group on: the data form's own is quoted as a plain cause.
        baseline + (asData?.let { "; as data ($dataOp): ${it.reasonCode}: ${it.detail.replace("deepest cause:", "cause:")}" } ?: ""),
      lineOf(scope, lambda),
    )
  }

  /** Why [makeLambdaOps] refuses [lambda] in [scope], its gates in its order; null when it would convert. */
  private fun makeLambdaRefusal(lambda: IrFunctionExpression, scope: BodyScope): String? {
    val fn = lambda.function
    var escape: String? = null
    val captures = lambdaCaptures(fn) { escape = it }
      ?: return "its body ${escape ?: "does something a copy hoisted into the registrar's file cannot carry"}"
    if (captures.size > MAX_LAMBDA_CAPTURES) {
      return "it captures ${captures.size} values, more than the $MAX_LAMBDA_CAPTURES a baseline factory takes"
    }
    memoCaptureRefusal(fn, captures, scope)?.let { return it }
    lambdaLinkRefusal(fn)?.let { return it }
    if (lambdaSourceSpanText(lambda) == null) return "no unique source span keys its baseline factory"
    val unreachable = captures.firstOrNull { c ->
      scope.ownLoad(c.symbol) == null && !scope.enclosingFrameAddresses(c.symbol)
    } ?: return null
    return "it captures `${unreachable.name.asString()}`, which no frame out to the composable's body holds in a " +
      "param or a slot"
  }

  /**
   * `<capture pushes> + [OP_MAKE_LAMBDA, fp, captureCount]` for a non-composable lambda literal ([arg] already
   * [unwrapImplicit]-ed), or null. A capture-free literal (`onClick = {}`) pushes nothing; a capturing one
   * (`onClick = { viewModel.select(id) }`) pushes its free variables in [lambdaCaptures] order, so the runtime factory
   * closes the rebuilt lambda over the current values.
   *
   * Eligibility mirrors the injector's `lambdaFingerprintOf` and `rebuiltBodyIsClosed` exactly (the producer emits if
   * and only if the injector registers; otherwise the runtime rejects the whole stream at install):
   *  - a literal `{ … }` (a forwarded function parameter is an [IrGetValue] handled earlier);
   *  - not `@Composable` (content lambdas use op-6/18); a `suspend` one only when op-42 refused it (a body that
   *    awaits);
   *  - [lambdaCaptures] admits the body and yields at most [MAX_LAMBDA_CAPTURES] free variables;
   *  - linkable ([lambdaBodyIsLinkable]): no file-local declaration that would stop resolving once hoisted into the
   *    registrar's file (the injector's `rebuiltBodyIsLinkable`);
   *  - every free variable loads from this frame or, through a capture, an enclosing one; a `var` bails.
   * The fp is [hotswanLambdaFingerprint] over the source span plus [lambdaCaptureSig], identical to the injector's, so
   * an unchanged lambda finds its registered factory while an edited one is rejected.
   *
   * Staging-neutral: captures are only parameter and slot loads, never folded consts. Net stack effect +1.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun makeLambdaOps(arg: IrExpression, scope: BodyScope): List<Int>? {
    val lambda = arg as? IrFunctionExpression ?: return null
    val fn = lambda.function
    // A suspend lambda hoists like any other: the copy is compiled code and the backend builds its state machine. Both
    // ladders try op-42 first, so only a body that awaits reaches here.
    if (lambda.isComposableFunctionExpressionType()) return null // content lambda: op-6/18, not op-19
    val captures = lambdaCaptures(fn) ?: return null // an escape no `args[i]` rebinding can reconstruct
    if (captures.size > MAX_LAMBDA_CAPTURES) return null
    if (memoCaptureRefusal(fn, captures, scope) != null) return null
    if (!lambdaBodyIsLinkable(fn)) return null // nothing file-local, which would not survive the hoist
    val span = lambdaSourceSpanText(lambda) ?: return null
    // Push the captures in capture order; the runtime reads the first pushed as `args[0]`.
    val ops = ArrayList<Int>(captures.size * 2 + 3)
    for (capture in captures) {
      val own = scope.ownLoad(capture.symbol)
      if (own != null) {
        ops += own.op
        ops += own.operand
        continue
      }
      // A value an enclosing frame binds or takes as a parameter (a lambda in nested content writing the body's
      // `var x by remember`) rides this frame's capture of it, as a content read does. A `var` or nothing at all bails.
      val cap = scope.captureOfValue(capture.symbol) ?: return null
      ops += OP_LOAD_PARAM
      ops += cap
    }
    val fp = hotswanLambdaFingerprint(span, lambdaCaptureSig(captures)).hashCode()
    // Its body runs compiled, so the calls in it open their groups there, on both bodies.
    scope.conversion.compiledLambdas[fp] = fn
    ops += lambdaMemoBefore(fn, captures, scope)
    ops += OP_MAKE_LAMBDA
    ops += fp
    ops += captures.size
    ops += lambdaMemoAfter(fn, captures.size, scope)
    return ops
  }

  /**
   * The shared lambda fingerprint, identical to the injector's `hotswanLambdaFingerprint` (`:interpreter-compiler`) and
   * pinned by a parity test. [span] is `"<filePath>|<sourceText>"` ([lambdaSourceSpanText]); [captureSig] is `""` for a
   * capture-free lambda, else [lambdaCaptureSig]'s ordered `name:typeFqn` list.
   */
  private fun hotswanLambdaFingerprint(span: String, captureSig: String): String =
    "$HOTSWAN_LAMBDA_FP_PREFIX$span|$captureSig"

  /**
   * The lambda's span key `"<filePath>|<uniqueSpanText>"`, or null (bail). Reads the file once, slices
   * `[startOffset, endOffset)` and widens the window leftwards until it is unique ([uniqueSpanText]). Before Compose
   * lowering a non-composable lambda has its original offsets, as the post-Compose injector sees them, so both sides
   * slice the same window.
   *
   * The key carries no source position, so an edit elsewhere in the file never re-keys an untouched lambda, while an
   * edited lambda moves its own id (its characters are in the window) and misses its baseline factory. A rank among
   * identical spans would not survive a reorder, and an enclosing-declaration component is not shared (Compose and the
   * adapter re-parent lambdas). Residual: a duplicated text's window includes preceding characters, so an edit just
   * before it re-keys it (a safe refusal); and one edit that replaces a lambda with an identical-looking one whose
   * window matches lets the newcomer inherit the id.
   */
  private fun lambdaSourceSpanText(lambda: IrFunctionExpression): String? {
    val filePath = runCatching { lambda.function.fileOrNull?.fileEntry?.name }.getOrNull() ?: return null
    val start = lambda.startOffset
    val end = lambda.endOffset
    // Synthetic or degenerate offsets bail; an empty span is not a lambda body and could never be unique.
    if (start < 0 || end <= start) return null
    val text = lambdaSourceTextByFile.getOrPut(filePath) { runCatching { File(filePath).readText() }.getOrNull() }
      ?: return null
    if (end > text.length) return null
    val span = uniqueSpanText(text, start, end) ?: return null
    return "$filePath|$span"
  }

  /**
   * The lambda's `[start, end)` characters, extended leftwards by the smallest step of the doubling sequence 0, 1, 2,
   * 4, … up to [MAX_SPAN_LEFT_EXTENSION] (clamped at the file start) that makes the result occur exactly once in
   * [text], or null when even the widest window is ambiguous (the lambda is not keyed and its composable falls back).
   *
   * A substring that occurs once names exactly one position, so two different lambdas can never share the key. That
   * matters because identical text does not imply an equivalent compiled body: [lambdaCaptureSig] renders only a
   * capture's classifier (`{ b.tap() }` over `Box<Int>` and over `Box<String>` agree), and `{}` stands for any arity.
   * Most lambdas are already unique and extend by 0. Identical to the other half's `uniqueSpanText`; growth by doubling
   * keeps the scan cheap and the chosen window a deterministic function of the inputs.
   */
  private fun uniqueSpanText(text: String, start: Int, end: Int): String? {
    var k = 0
    while (true) {
      val from = start - k
      val candidate = text.substring(from, end)
      if (spanTextIsUniqueInFile(text, candidate)) return candidate
      if (from == 0 || k >= MAX_SPAN_LEFT_EXTENSION) return null
      k = if (k == 0) 1 else k * 2
      if (start - k < 0) k = start
    }
  }

  /**
   * True if [spanText] occurs exactly once in [text]. Identical to the other half's; occurrences are counted textually,
   * so a `{…}` in a comment or string counts too, which is conservative (an over-count only widens the window). The
   * same-span wrapper Compose's `ComposerLambdaMemoization` emits shares the wrapped lambda's offsets, so it slices the
   * same window and hashes to the same fingerprint.
   */
  private fun spanTextIsUniqueInFile(text: String, spanText: String): Boolean {
    val first = text.indexOf(spanText)
    return first >= 0 && text.indexOf(spanText, first + 1) < 0
  }

  /**
   * True if this lambda expression is `@Composable`-function-typed: a content lambda for op-6/18, not op-19. Recognizes
   * the K2 `ComposableFunction{N}` kind and, for the golden-stub vantage, a `kotlin.Function{N}` with a `Composer` type
   * argument or the `@Composable` type annotation.
   */
  private fun IrFunctionExpression.isComposableFunctionExpressionType(): Boolean {
    val fq = type.classFqName?.asString() ?: return false
    if (fq.startsWith(COMPOSABLE_FUNCTION_FQN_PREFIX)) return true // K2 ComposableFunction{N} kind
    if (!fq.startsWith(FUNCTION_FQN_PREFIX)) return false
    val simple = type as? IrSimpleType ?: return false
    // A `Composer` type argument (post-lowering) or the `@Composable` type annotation (stub) means composable.
    if (simple.arguments.any { (it as? IrTypeProjection)?.type?.classFqName?.asString() == COMPOSER_FQN }) {
      return true
    }
    return type.annotations.any { it.type.classFqName?.asString() == COMPOSABLE_FQN }
  }

  @OptIn(UnsafeDuringIrConstructionAPI::class)
  /**
   * Whether [callee] is a local delegated-property accessor over a rebindable `State` delegate: returns the delegate
   * variable and whether [callee] is the setter, or null. `var expanded by remember { mutableStateOf(false) }` declares
   * local accessors (`<get-expanded>`/`<set-expanded>`) in the enclosing body, which an event lambda writing `expanded`
   * calls.
   *
   * Exempting them is sound because the accessor is rebound, not hoisted: the injector rewrites the call into a
   * `State.value`/`MutableState.value` access on the captured delegate (public, non-inline interface members), and this
   * side records the delegate variable as the capture, so the runtime pushes the live `MutableState`. Only for a
   * delegate declared as compose-runtime `State`/`MutableState`. Mirrored in `ComposableThunkInjector`; the capture
   * signature folds the delegate (`expanded$delegate:androidx.compose.runtime.MutableState`), so a one-sided change
   * moves the op-19 id and fails safe at install.
   */
  private fun delegatedAccessorDelegate(callee: IrSimpleFunction): Pair<IrVariable, Boolean>? {
    val host = callee.parent as? IrSimpleFunction ?: return null
    val body = host.body ?: return null
    var out: Pair<IrVariable, Boolean>? = null
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (out == null) element.acceptChildrenVoid(this)
      }
      override fun visitLocalDelegatedProperty(declaration: IrLocalDelegatedProperty) {
        val delegate = declaration.delegate
        val fq = delegate?.type?.classFqName?.asString()
        if (delegate != null && (fq == STATE_FQN || fq == MUTABLE_STATE_FQN)) {
          if (declaration.getter === callee) out = delegate to false
          if (declaration.setter === callee) out = delegate to true
        }
        if (out == null) declaration.acceptChildrenVoid(this)
      }
    })
    return out
  }

  /**
   * Capture analysis, the pre-lowering mirror of the injector's `lambdaCaptures` (`ComposableThunkInjector`). Returns
   * [fn]'s free variables in first-read order (empty for a capture-free lambda), or null when the body has an escape
   * the op-19 factory cannot rebuild. The injector rebinds each free variable to `args[i]` and re-verifies the result
   * is closed (`rebuiltBodyIsClosed`); the producer pushes one value per free variable in this order. The order is part
   * of the fingerprint ([lambdaCaptureSig]), so a disagreement moves the id and the reload is rejected, never
   * mis-bound.
   *
   * Null for:
   *  - any [IrGetField]: a `this.x` read implies a captured receiver, which cannot be pushed;
   *  - any write to a foreign value ([IrSetValue] outside [fn]'s tree): `args[i]` is a by-value copy, so the write
   *    would miss the enclosing variable;
   *  - a call to an enclosing local function, a delegated local's accessor whose delegate is not a compose-runtime
   *    State ([delegatedAccessorDelegate]) or a `ComposableSingletons` accessor; none of these surfaces as an
   *    [IrGetValue];
   *  - a declared local or anonymous class: its klib signature is anchored to its original top-level declaration, so a
   *    hoisted copy corrupts the whole module klib (`Not found Idx for …`); the injector refuses it in
   *    `rebuiltBodyIsLinkable`;
   *  - a non-local `return@outer` or a `break`/`continue` to a loop outside [fn]: the hoist retargets only returns
   *    aimed at the lambda it copies, so such a jump would point at an uncopied file-local declaration, with the same
   *    klib damage.
   * A false bail only costs coverage; it never admits a lambda the injector will not register.
   */
  private fun lambdaCaptures(fn: IrSimpleFunction, why: ((String) -> Unit)? = null): List<IrValueDeclaration>? {
    val body = fn.body ?: return emptyList()
    // The value symbols and functions owned by the lambda's tree (its parameters, those of nested functions and every
    // variable declared within); anything read or called outside is a capture or a foreign hop.
    val ownValues = HashSet<IrValueSymbol>()
    val ownFunctions = HashSet<IrSimpleFunction>().apply { add(fn) }
    // Every return target the lambda's tree owns: its own functions plus any `IrReturnableBlock` within it.
    val ownReturnTargets = HashSet<IrReturnTargetSymbol>().apply { add(fn.symbol) }
    // Every loop the lambda's tree owns; an `IrBreakContinue` naming any other escapes it.
    val ownLoops = HashSet<IrLoop>()
    fn.parameters.forEach { ownValues.add(it.symbol) }
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (element is IrReturnableBlock) ownReturnTargets.add(element.symbol)
        if (element is IrLoop) ownLoops.add(element)
        element.acceptChildrenVoid(this)
      }
      override fun visitVariable(declaration: IrVariable) {
        ownValues.add(declaration.symbol)
        declaration.acceptChildrenVoid(this)
      }
      override fun visitSimpleFunction(declaration: IrSimpleFunction) {
        ownFunctions.add(declaration)
        ownReturnTargets.add(declaration.symbol)
        declaration.parameters.forEach { ownValues.add(it.symbol) }
        declaration.acceptChildrenVoid(this)
      }
    })
    fun calleeIsForeignLocal(callee: IrSimpleFunction): Boolean {
      if (callee in ownFunctions) return false
      var p: IrDeclarationParent? = callee.parent
      var hops = 0
      while (p != null && hops++ < 64) {
        when (p) {
          is IrClass -> return false
          is IrSimpleFunction -> if (p !in ownFunctions) return true
          is IrFile, is IrPackageFragment -> return false
        }
        p = (p as? IrDeclaration)?.parent ?: return true
      }
      return true
    }
    var ok = true

    // [why] hears the first refusal only: one cause per lambda.
    fun refuse(reason: String) {
      if (ok) why?.invoke(reason)
      ok = false
    }
    // LinkedHashMap: first-read order, deduplicated by symbol, the capture order both sides re-derive.
    val free = LinkedHashMap<IrValueSymbol, IrValueDeclaration>()
    // How many `@Composable` lambdas enclose the node being visited: a composable call inside one runs on that
    // lambda's own composer, so only a call at depth 0 needs the enclosing body's.
    var composableLambdas = 0
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) { if (ok) element.acceptChildrenVoid(this) }
      override fun visitFunctionExpression(expression: IrFunctionExpression) {
        val composable = expression.isComposableFunctionExpressionType()
        if (composable) composableLambdas++
        if (ok) expression.acceptChildrenVoid(this)
        if (composable) composableLambdas--
      }
      override fun visitGetValue(expression: IrGetValue) {
        if (expression.symbol !in ownValues) free.putIfAbsent(expression.symbol, expression.symbol.owner)
      }
      override fun visitGetField(expression: IrGetField) {
        refuse("reads a field directly")
      }
      override fun visitSetValue(expression: IrSetValue) {
        // A by-value capture cannot carry a write back.
        if (expression.symbol !in ownValues) {
          refuse("writes `${expression.symbol.owner.name.asString()}`, a captured value, which a copy cannot write back")
        }
        if (ok) expression.acceptChildrenVoid(this)
      }
      override fun visitSetField(expression: IrSetField) {
        refuse("writes a field")
      }

      // A local or anonymous class cannot be relocated: its klib signature is anchored to the original top-level
      // parent, and hoisting it corrupts the whole module klib (see the KDoc).
      override fun visitClass(declaration: IrClass) {
        refuse("declares a local class")
      }

      // A `return@outerLambda` names a function outside this tree: the same anchored-signature corruption.
      override fun visitReturn(expression: IrReturn) {
        if (expression.returnTargetSymbol !in ownReturnTargets) refuse("returns from an enclosing function")
        if (ok) expression.acceptChildrenVoid(this)
      }

      // A `break`/`continue` naming an enclosing loop is the same cross-tree pointer: the hoisted copy serializes
      // `loopId = -1`, and the reader throws "break clause before loop header".
      override fun visitBreakContinue(jump: IrBreakContinue) {
        if (jump.loop !in ownLoops) refuse("jumps to a loop outside it")
        if (ok) jump.acceptChildrenVoid(this)
      }
      override fun visitCall(expression: IrCall) {
        // A delegated-local accessor call captures its delegate rather than calling a foreign local: the injector
        // rebinds it to `caps[i].value` ([delegatedAccessorDelegate]). The setter's argument may read other captures,
        // so the descent continues.
        delegatedAccessorDelegate(expression.symbol.owner)?.let { (delegateVar, _) ->
          // A delegate declared inside [fn] itself is its own local, not a capture (mirrors `LambdaCaptures.of`).
          if (delegateVar.symbol !in ownValues) free.putIfAbsent(delegateVar.symbol, delegateVar)
          expression.acceptChildrenVoid(this)
          return
        }
        if (calleeIsForeignLocal(expression.symbol.owner)) {
          refuse("calls `${expression.symbol.owner.name.asString()}`, a local function of the enclosing body")
        }
        // Only a lambda passed to an inline function can call a composable in its own body (it is inlined into the
        // composable); a hoisted copy has no composer for it. A call inside a nested `@Composable` lambda
        // (`item { Text(…) }`) uses that lambda's composer and is fine.
        if (composableLambdas == 0 && expression.symbol.owner.isComposable()) {
          refuse("calls `${expression.symbol.owner.name.asString()}`, a `@Composable` only its inline caller's body can host")
        }
        if (ok) expression.acceptChildrenVoid(this)
      }
    })
    return if (ok) free.values.toList() else null
  }

  /**
   * Whether a `return` or `break`/`continue` in [fn]'s tree leaves the lambda. Kotlin allows it only in a lambda passed
   * to an inline function, where it returns from, or jumps in, the enclosing function
   * (`find { if (it.bad) return; … }`). The plain grammar reads every return as the lambda's own, so the data forms
   * (op-42/47) refuse such a body; op-19 refuses it in [lambdaCaptures].
   */
  private fun leavesItsLambda(fn: IrSimpleFunction): Boolean {
    val body = fn.body ?: return false
    val ownTargets = HashSet<IrReturnTargetSymbol>().apply { add(fn.symbol) }
    val ownLoops = HashSet<IrLoop>()
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (element is IrReturnableBlock) ownTargets.add(element.symbol)
        if (element is IrSimpleFunction) ownTargets.add(element.symbol)
        if (element is IrLoop) ownLoops.add(element)
        element.acceptChildrenVoid(this)
      }
    })
    var leaves = false
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (!leaves) element.acceptChildrenVoid(this)
      }
      override fun visitReturn(expression: IrReturn) {
        if (expression.returnTargetSymbol !in ownTargets) leaves = true
        visitElement(expression)
      }
      override fun visitBreakContinue(jump: IrBreakContinue) {
        if (jump.loop !in ownLoops) leaves = true
        visitElement(jump)
      }
    })
    return leaves
  }

  /**
   * Why [stmt] is a `return` the statement grammars must not drop, or null. Both read a `return Unit` as the implicit
   * tail, which is only true of the last statement's `return` aimed at the body's own function; any other exits early
   * (or, from inline content, exits the enclosing function), and dropping it would run what the compiled body skips.
   * `forEach` and `repeat` bodies apply the same rule themselves.
   */
  private fun earlyReturnOf(stmt: IrStatement, last: Boolean, returnTarget: IrReturnTargetSymbol): String? {
    if (stmt !is IrReturn) return null
    return when {
      stmt.returnTargetSymbol != returnTarget ->
        "a `return` that leaves the enclosing function from inside this lambda (a non-local return)"
      !last ->
        "a `return` before the end of its body that op-51 cannot carry: the body returns a value, or " +
          "the `return` sits in a `key` block, where more of the stream follows it"
      else -> null
    }
  }

  /**
   * Whether [stmt] leaves its body from inside itself in a way [OP_RETURN] cannot: a `return` in it aimed at no
   * function nested in it and not the frame's own exit ([exitsFrame]).
   */
  private fun returnsEarlyFrom(stmt: IrStatement, scope: BodyScope): Boolean {
    val nestedTargets = HashSet<IrReturnTargetSymbol>()
    stmt.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (element is IrReturnableBlock) nestedTargets.add(element.symbol)
        if (element is IrSimpleFunction) nestedTargets.add(element.symbol)
        element.acceptChildrenVoid(this)
      }
    })
    var early = false
    stmt.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (!early) element.acceptChildrenVoid(this)
      }
      override fun visitReturn(expression: IrReturn) {
        if (expression.returnTargetSymbol !in nestedTargets && !exitsFrame(expression, scope)) early = true
        visitElement(expression)
      }
    })
    return early
  }

  /**
   * Whether [ret] may convert to [OP_RETURN]: a `return Unit` aimed at the frame's own function, in a frame that
   * returns Unit. The runtime ends the frame there and closes each group its interpreter opened in it, as the compiled
   * `return` ends every scope it leaves (see `EarlyReturnOpsTest` for a branch, a loop, a `key` block and a content
   * lambda).
   */
  private fun exitsFrame(ret: IrReturn, scope: BodyScope): Boolean =
    scope.exitTarget != null && ret.returnTargetSymbol == scope.exitTarget && ret.value.isUnitValue()

  /**
   * `if (cond) return` with no else (or an empty one) as `[cond, OP_IF_VALUE, [OP_RETURN], [OP_PUSH_NULL], OP_POP]`:
   * no branch calls a composable, so the compiled `if` opens no group and neither may the stream (an op-29 would).
   * Self-cleaning: false leaves nothing staged.
   */
  private fun appendExitIf(whenExpr: IrWhen, scope: BodyScope): Boolean {
    val branch = whenExpr.branches.firstOrNull()?.takeIf { it !is IrElseBranch } ?: return false
    val ret = branchStatements(branch.result).singleOrNull() as? IrReturn ?: return false
    if (!exitsFrame(ret, scope)) return false
    val rest = whenExpr.branches.drop(1)
    if (rest.size > 1 || rest.any { it !is IrElseBranch || branchStatements(it.result).any { st -> !st.isUnitValueStatement() } }) {
      return false
    }
    val mark = scope.stagedMark()
    val cond = conditionPushOps(branch.condition.unwrapImplicit(), scope) ?: run {
      scope.dropStagedTo(mark)
      return false
    }
    val thenIdx = scope.stageConst(Const.Nested(OpStreamModel(intArrayOf(OP_RETURN), emptyList(), scope.enclosingParams.size)))
    val elseIdx = scope.stageConst(Const.Nested(OpStreamModel(intArrayOf(OP_PUSH_NULL), emptyList(), scope.enclosingParams.size)))
    scope.commitStaged()
    scope.ops += cond
    scope.ops += listOf(OP_IF_VALUE, thenIdx, elseIdx, OP_POP)
    return true
  }

  /** A statement that does nothing: `Unit`, or an empty block (the frontend's missing else). */
  private fun IrStatement.isUnitValueStatement(): Boolean =
    this is IrExpression && unwrapImplicit().let { it.isUnitValue() || (it is IrBlock && it.statements.isEmpty()) }

  /**
   * The shared capture signature, identical to the injector's `lambdaCaptureSig`: `""` for a capture-free lambda,
   * otherwise `name:typeFqn` per free variable, comma-joined in capture order. Folding it into the fingerprint makes an
   * order or shape disagreement fail safe (the id moves and the stream is rejected). The name is included because a
   * type-only signature would collide for `(Int, Int)` captures, where a permuted order would mis-bind; two captures
   * can never share a name, since an inner declaration shadows the outer one.
   */
  private fun lambdaCaptureSig(captures: List<IrValueDeclaration>): String =
    captures.joinToString(",") { "${it.name.asString()}:${it.type.classFqName?.asString() ?: "?"}" }

  /**
   * Linkability, the pre-lowering mirror of the injector's post-hoist `rebuiltBodyIsLinkable` and the companion of
   * [lambdaCaptures]: capture analysis proves the hoisted body has no dangling value reference, this proves it has no
   * dangling symbol reference.
   *
   * True if every declaration [fn]'s body references still resolves after the injector moves a copy into the
   * EXIT-registrar's file. A `private`/`private_to_this`/`local` declaration is not a module-wide klib symbol: it
   * serializes under a file-local `IdSignature` bound to its declaring file, so a hoisted reference would point at the
   * registrar's file, and Kotlin/Native partial linkage would patch it into a `throw IrLinkageError` inside the factory
   * body. The injector therefore drops such a lambda, and the producer must agree.
   *
   * A referenced declaration is linkable if it is (a) declared inside [fn]'s own tree (a nested lambda travels with the
   * copy), or (b) reachable through a parent chain with no `private`/`private_to_this`/`local` link (a public member of
   * a private class is file-local too), except a top-level private of the lambda's own file, which the registrar hoists
   * into that file. Every declaration reference and every mentioned type is checked. Clause (a) does not cover a local
   * class, which [lambdaCaptures] refuses first. This cannot fold into [lambdaCaptures]: `remember { PrivateObject }`,
   * a file-private `object`, is a lone [IrGetObjectValue] with no capture at all. A false "not linkable" only costs
   * coverage.
   */
  private fun lambdaBodyIsLinkable(fn: IrSimpleFunction): Boolean = lambdaLinkRefusal(fn) == null

  /** [lambdaBodyIsLinkable]'s walk, returning what it refused on, or null when linkable. */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun lambdaLinkRefusal(fn: IrSimpleFunction): String? {
    val body = fn.body ?: return null
    // A top-level private of the lambda's own file resolves from that file's registration function, where the registrar
    // hoists such a lambda (`ComposableThunkInjector.ownFileHomeOf`); a class-private or local one resolves nowhere
    // else.
    val homeFile = fn.fileOrNull
    // (a) Everything declared inside the lambda's own tree travels with the injector's deep copy, so a file-local
    // signature on it is harmless. Identity-keyed, like [lambdaCaptures]'s `ownFunctions`.
    val ownDeclarations = HashSet<IrDeclaration>().apply { add(fn) }
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (element is IrDeclaration) ownDeclarations.add(element)
        element.acceptChildrenVoid(this)
      }
    })

    /** (b) Walks [decl]'s parent chain: own is linkable, a file-local link is not, a file or package ends the walk. */
    fun linkable(decl: IrDeclaration?): Boolean {
      var node: IrDeclaration? = decl ?: return true
      var hops = 0
      while (node != null && hops++ < 64) {
        if (node in ownDeclarations) return true
        if (node is IrDeclarationWithVisibility && isFileLocalVisibility(node.visibility)) {
          val homePrivate = homeFile != null && node.visibility == DescriptorVisibilities.PRIVATE && node.parent === homeFile
          if (!homePrivate) return false
        }
        node = node.parent as? IrDeclaration // an IrFile / IrPackageFragment parent ends the walk
      }
      return node == null // ran off the top cleanly; an overrun counts as unlinkable
    }

    var refusal: String? = null
    fun checkDecl(decl: IrDeclaration?) {
      if (refusal == null && !linkable(decl)) {
        val name = (decl as? IrDeclarationWithName)?.name?.asString() ?: decl?.let { it::class.simpleName } ?: "?"
        refusal = "it references `$name`, which is or sits in a class-private or local declaration, " +
          "so no hoisted copy resolves it"
      }
    }
    fun checkType(type: IrType?) {
      if (refusal != null || type == null) return
      // A type parameter is not a class, so the declaration walk would wave it through, but a lambda declares none: one
      // here belongs to an enclosing generic function or class and would dangle after the hoist (the injector's capture
      // rebind materializes `args[i] as T`). Mirrors `ComposableThunkInjector.rebuiltBodyIsLinkable`.
      (type.classifierOrNull as? IrTypeParameterSymbol)?.let { tp ->
        if (tp.owner !in ownDeclarations) {
          refusal = "it mentions `${tp.owner.name.asString()}`, a type parameter of an enclosing declaration, which " +
            "the registrar's file cannot name"
          return
        }
      }
      checkDecl(type.classOrNull?.owner)
      (type as? IrSimpleType)?.arguments?.forEach { checkType((it as? IrTypeProjection)?.type) }
    }

    /**
     * A member-access node: its callee's linkability plus the call's own type arguments (`foo<PrivateThing>(x)`), which
     * neither `element.type` nor `typeOperand` covers but the deep copy carries into the registrar's file. Mirrored in
     * the injector.
     */
    fun checkAccess(expression: IrMemberAccessExpression<*>, decl: IrDeclaration?) {
      checkDecl(decl)
      expression.typeArguments.forEach { checkType(it) }
    }

    // The lambda's own signature is copied into the registrar's file too (`normalize(src.returnType)`,
    // `addValueParameter { type = p.type }`), and the body walk never reaches it. Mirrors the injector's `rebuiltFn`
    // pre-check.
    checkType(fn.returnType)
    fn.parameters.forEach { checkType(it.type) }

    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (refusal != null) return
        if (element is IrExpression) checkType(element.type)
        element.acceptChildrenVoid(this)
      }
      override fun visitGetObjectValue(expression: IrGetObjectValue) {
        checkDecl(expression.symbol.owner)
        visitElement(expression)
      }
      override fun visitGetEnumValue(expression: IrGetEnumValue) {
        checkDecl(expression.symbol.owner)
        visitElement(expression)
      }
      override fun visitClassReference(expression: IrClassReference) {
        checkDecl(expression.symbol.owner as? IrDeclaration)
        visitElement(expression)
      }
      override fun visitCall(expression: IrCall) {
        // A delegated-local accessor is rebound (to `caps[i].value`), never hoisted, so its file-local visibility is
        // exempt; the rebound target (`State`/`MutableState.value`) is a public klib member. Mirrors [lambdaCaptures]'s
        // exemption: the two gates must agree.
        if (delegatedAccessorDelegate(expression.symbol.owner) != null) {
          expression.typeArguments.forEach { checkType(it) }
          visitElement(expression)
          return
        }
        checkAccess(expression, expression.symbol.owner)
        visitElement(expression)
      }
      override fun visitConstructorCall(expression: IrConstructorCall) {
        checkAccess(expression, expression.symbol.owner)
        visitElement(expression)
      }
      override fun visitDelegatingConstructorCall(expression: IrDelegatingConstructorCall) {
        checkAccess(expression, expression.symbol.owner)
        visitElement(expression)
      }
      override fun visitEnumConstructorCall(expression: IrEnumConstructorCall) {
        checkAccess(expression, expression.symbol.owner)
        visitElement(expression)
      }
      override fun visitFunctionReference(expression: IrFunctionReference) {
        checkAccess(expression, expression.symbol.owner)
        visitElement(expression)
      }
      override fun visitPropertyReference(expression: IrPropertyReference) {
        checkAccess(expression, expression.symbol.owner)
        visitElement(expression)
      }
      override fun visitFieldAccess(expression: IrFieldAccessExpression) {
        checkDecl(expression.symbol.owner)
        visitElement(expression)
      }
      override fun visitTypeOperator(expression: IrTypeOperatorCall) {
        checkType(expression.typeOperand)
        visitElement(expression)
      }
      override fun visitVariable(declaration: IrVariable) {
        checkType(declaration.type)
        visitElement(declaration)
      }
      override fun visitValueParameter(declaration: IrValueParameter) {
        checkType(declaration.type)
        visitElement(declaration)
      }
      override fun visitFunction(declaration: IrFunction) {
        checkType(declaration.returnType)
        visitElement(declaration)
      }
    })
    return refusal
  }

  /**
   * True for the visibilities that do not survive the injector's hoist into another file of the same module: Kotlin
   * serializes such a declaration under a file-local `IdSignature` (rendered `…|null[0]`). Identical to
   * `ComposableThunkInjector.isFileLocalVisibility`, and deliberately not the complement of [isRegistrarVisible], which
   * also bars `protected`: a `protected` declaration is a module-wide klib symbol and hoists cleanly; it merely cannot
   * be called from the registrar.
   */
  private fun isFileLocalVisibility(visibility: DescriptorVisibility): Boolean =
    visibility == DescriptorVisibilities.PRIVATE ||
      visibility == DescriptorVisibilities.PRIVATE_TO_THIS ||
      visibility == DescriptorVisibilities.LOCAL
}
