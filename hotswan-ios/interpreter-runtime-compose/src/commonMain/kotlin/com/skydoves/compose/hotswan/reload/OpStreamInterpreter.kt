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

import androidx.compose.runtime.ComposeCompilerApi
import androidx.compose.runtime.Composer
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.internal.ComposableLambda
import androidx.compose.runtime.internal.composableLambdaInstance
import androidx.compose.runtime.mutableStateOf
import kotlin.coroutines.cancellation.CancellationException

// `OpStream` (the data type) lives in the `:interpreter-runtime-native` transport module. This file
// holds the interpreter that executes it and the opcode vocabulary. Sample op-streams that
// reference fixture ids stay in `:interpreter-testbed`.
//
// Contracts shared by every opcode: a runtime that does not know an opcode rejects the whole stream
// at install and keeps the compiled baseline, and every id an op resolves with `lookup(id)!!` was
// checked by [validateOpStream] at install.

/** ops: `[OP_REMEMBER_STATE, initialInt]`: `remember { mutableStateOf(initialInt) }`. */
const val OP_REMEMBER_STATE: Int = 1

/** ops: `[OP_EMIT, prefixConstIndex]`: `sink.text = "$prefix ${state.value}"`. */
const val OP_EMIT: Int = 2

/**
 * ops: `[OP_INVOKE_EMIT, thunkId, prefixConstIndex]`:
 * `sink.text = HotSwanThunks.invoke(thunkId, [prefix, state])`.
 */
const val OP_INVOKE_EMIT: Int = 3

/**
 * ops: `[OP_INVOKE_COMPOSABLE, composableId, argCount, argConst0, …]`: invokes a compiled
 * `@Composable` by id through [HotSwanComposableThunks.invokeComposable] with `argCount` args from
 * the const pool, threading the block's composer so the callee's own slots live in the composition.
 */
const val OP_INVOKE_COMPOSABLE: Int = 4

/**
 * ops: `[OP_REMEMBER_VALUE, constIndex]`: `remember { consts[constIndex] }`, a raw constant rather
 * than a `mutableStateOf`, so a reload can land a slot with the same count but a different type
 * than [OP_REMEMBER_STATE] (which `SlotKeyDiffer` detects).
 */
const val OP_REMEMBER_VALUE: Int = 5

/**
 * ops: `[OP_INVOKE_COMPOSABLE_CONTENT, composableId, contentStreamConstIndex]`: invokes a compiled
 * `@Composable` whose `content: @Composable () -> Unit` is the nested op-stream at
 * `contentStreamConstIndex`, run via [runOps] with the same live `params`. The whole current value
 * stack is the call's leading (non-content) args, in push order.
 */
const val OP_INVOKE_COMPOSABLE_CONTENT: Int = 6

/** ops: `[OP_LOAD_CONST, constIndex]`: pushes `consts[constIndex]`. */
const val OP_LOAD_CONST: Int = 7

/**
 * ops: `[OP_LOAD_PARAM, paramIndex]`: pushes the live `params[paramIndex]`, an incoming value param
 * of the enclosing `@Composable`. The index is bounds-checked at install.
 */
const val OP_LOAD_PARAM: Int = 8

/**
 * ops: `[OP_INVOKE_COMPOSABLE_STACK, composableId, argCount]`: like [OP_INVOKE_COMPOSABLE], but
 * pops its `argCount` args from the value stack (the first pushed is `args[0]`), so const and
 * live-param args can be mixed.
 */
const val OP_INVOKE_COMPOSABLE_STACK: Int = 9

/**
 * ops: `[OP_CONSUME_COMPOSITION_LOCAL, localId]`: pushes `c.consume(local)` for the local
 * registered in [HotSwanCompositionLocalRegistry]. Consuming through the live composer, rather than
 * shipping a snapshot, subscribes the body to the current provider like a compiled `LocalX.current`
 * read. Opens no group.
 */
const val OP_CONSUME_COMPOSITION_LOCAL: Int = 10

/**
 * ops: `[OP_INVOKE_GETTER, getterId]`: pops a receiver and pushes the result of the getter
 * registered in [HotSwanGetterRegistry], for example `(theme as AppTheme).h2`. Net stack 0.
 */
const val OP_INVOKE_GETTER: Int = 11

/**
 * ops: `[OP_PUSH_DEFAULT_OMITTED]`: pushes [HotSwanDefaultOmitted] for a defaulted param the call
 * site omitted. The generated invoker recognizes it by identity and sets the param's `$default`
 * bit, so the callee runs its own default initializer.
 */
const val OP_PUSH_DEFAULT_OMITTED: Int = 12

/**
 * ops: `[OP_INVOKE_REGISTERED, fnId, argCount]`: pops `argCount` args in push order (an extension
 * receiver first, so `Modifier.padding(8.dp)` pops `[Modifier, 8.dp]`) and pushes the result of the
 * plain function registered in [HotSwanFunctionRegistry]. Net stack `1 - argCount`.
 */
const val OP_INVOKE_REGISTERED: Int = 13

/**
 * ops: `[OP_INVOKE_COMPOSABLE_VALUE, id, argCount]`: invokes a value-returning registered
 * `@Composable` (`collectAsStateWithLifecycle()`, `stringResource(res)`, `animateColorAsState(t)`)
 * with the live composer and pushes the result; its own slots land in the interpreted block's
 * group. Only the generated invoker knows what `args` hold (an extension receiver, a required
 * param, or an `animate*AsState` target with the trailing defaults masked).
 * Net stack `1 - argCount`.
 */
const val OP_INVOKE_COMPOSABLE_VALUE: Int = 14

/**
 * ops: `[OP_STORE_LOCAL, slot]`: pops into `locals[slot]`, for `val x by …` style bindings. Locals
 * are per [runOps] call: a nested content stream gets fresh locals and sees outer values only
 * through `params`, and [validateOpStream] enforces the same scoping.
 */
const val OP_STORE_LOCAL: Int = 15

/**
 * ops: `[OP_LOAD_LOCAL, slot]`: pushes `locals[slot]`. Loading a slot that no earlier store in the
 * same stream wrote is rejected at install.
 */
const val OP_LOAD_LOCAL: Int = 16

/**
 * ops: `[OP_REMEMBER_STATE_CONST, constIdx]`: `remember { mutableStateOf(consts[constIdx]) }`, the
 * non-`Int` form of [OP_REMEMBER_STATE], with the same slot shape as a compiled `remember`, so the
 * live value survives a same-shape reload. Hands the state to a [Sink] first param when present
 * (the testbed's observation channel).
 */
const val OP_REMEMBER_STATE_CONST: Int = 17

/**
 * ops: `[OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, composableId, contentStreamConstIndex]`: like
 * [OP_INVOKE_COMPOSABLE_CONTENT] for a receiver-scoped content (`Row { … }`,
 * `content: @Composable ScopeT.() -> Unit`, lowered to `Function3<ScopeT, Composer, Int, Unit>`; a
 * one-param `@Composable (T) -> Unit` lowers the same way).
 *
 * The nested stream runs with `params' = [scope] + params`: `OP_LOAD_PARAM 0` is the scope and
 * `OP_LOAD_PARAM (1 + i)` the enclosing `params[i]`; nesting prepends again. The producer emits
 * indices in this space and [validateOpStream] bounds the nested stream by `valueParamCount + 1`.
 * Dispatch is registry-only ([HotSwanExitRegistry.lookupScopedContent]): an unregistered id is a
 * no-op before startup and rejected at install after it.
 */
const val OP_INVOKE_COMPOSABLE_CONTENT_SCOPED: Int = 18

/**
 * ops: `[OP_MAKE_LAMBDA, factoryId, captureCount]`: pops the captures and pushes the lambda literal
 * (`onClick = { }`) built by the baseline factory registered in [HotSwanLambdaRegistry].
 * `factoryId` is a fingerprint of the lambda body: an unchanged lambda reloads with the same id and
 * fresh captures, while an edited one has an unregistered id and the stream is rejected. Net stack
 * `1 - captureCount`.
 */
const val OP_MAKE_LAMBDA: Int = 19

/**
 * ops: `[OP_INVOKE_INLINE_COMPOSABLE, nestedConstIdx, argCount]`: runs a same-module `@Composable`
 * that has no stable symbol (a `private` one) inline. A reference by id would be stubbed by partial
 * linkage, so the producer converts the callee's body into the nested stream instead; this op pops
 * `argCount` args and runs it with them as its only `params`, in the current composer. Net stack
 * `-argCount`.
 */
const val OP_INVOKE_INLINE_COMPOSABLE: Int = 20

// Conditional execution. Value conditionals (`if`/`when`/elvis producing values) need no group:
// only the chosen branch's value is pushed. Composable conditionals need a replace-group with a
// distinct key per branch, as the Compose compiler lowers `if`, so a flip swaps the branches'
// slots.

/** ops: `[OP_NOT]`: pops a Boolean and pushes its negation. */
const val OP_NOT: Int = 21

/**
 * ops: `[OP_IF_VALUE, thenNestedConstIdx, elseNestedConstIdx]`: the value form of `if`/`when`. Pops
 * a Boolean and runs the chosen nested stream, which pushes exactly one value. It runs in the same
 * frame (stack, locals, params) because a value branch is an inline expression of the enclosing
 * scope. Opens no group. Net stack 0.
 */
const val OP_IF_VALUE: Int = 22

/** ops: `[OP_CMP_EQ]`: pops `b`, then `a`, and pushes `a == b` (structural). Net stack -1. */
const val OP_CMP_EQ: Int = 23

/** ops: `[OP_CMP_NE]`: pops `b`, then `a`, and pushes `a != b`. Net stack -1. */
const val OP_CMP_NE: Int = 24

/** ops: `[OP_PUSH_NULL]` (no operand): pushes `null`, the right-hand side of a null check. */
const val OP_PUSH_NULL: Int = 25

/**
 * ops: `[OP_ELVIS, elseNestedConstIdx]`: `a ?: b` with `a` on the stack; a null `a` is replaced by
 * the nested stream's value. A dedicated op so `a` is evaluated once. Net stack 0.
 */
const val OP_ELVIS: Int = 26

/**
 * ops: `[OP_START_REPLACE_GROUP, key]`: `composer.startReplaceGroup(key)`. [OP_IF] opens its arms'
 * groups itself; the producer emits a standalone pair only around an inline callee's content, keyed
 * with a salt the post pass also gives the compiled lambda.
 */
const val OP_START_REPLACE_GROUP: Int = 27

/** ops: `[OP_END_REPLACE_GROUP]`: `composer.endReplaceGroup()`. */
const val OP_END_REPLACE_GROUP: Int = 28

/**
 * ops: `[OP_IF, thenKey, thenNestedConstIdx, elseKey, elseNestedConstIdx]`: the composable `if`.
 * Pops a Boolean and runs the chosen nested stream in the same frame inside
 * `startReplaceGroup(branchKey)`/`endReplaceGroup()`, as the Compose compiler lowers it. The
 * distinct key per branch makes Compose drop the old branch's slots on a flip instead of reusing
 * them for the new branch, which would corrupt the slot table. A missing `else` is an empty stream,
 * still wrapped in its own group. Net stack -1.
 */
const val OP_IF: Int = 29

/**
 * ops: `[OP_FOREACH, groupKey, bodyNestedConstIdx, itemSlot, indexSlot]`: a collection loop whose
 * body emits composables (`items.forEach { … }`, `forEachIndexed`). Pops the collection and runs
 * the body per element in the same frame, with the element in `locals[itemSlot]` and, when
 * `indexSlot >= 0`, the index in `locals[indexSlot]`. Net stack -1.
 *
 * Group shape, matching the compiled slot table:
 *  - No per-iteration group: identity is positional, which is what an unkeyed loop means in
 *    Compose. Item identity comes from `key(...)`, which rides [OP_START_MOVABLE_GROUP].
 *  - One group around the whole loop keeps a length change local: Compose folds a group's ordinal
 *    among unkeyed siblings into `currentCompositeKeyHash`, so without it an appended item would
 *    re-key every later sibling's `rememberSaveable`.
 *  - That group is coalescable: Compose emits it only when something touching the slot table
 *    follows the loop in the same group. The producer decides per site
 *    (`OpStreamProducer.realizeLoopGroups`) and otherwise sends [OP_FOREACH_NO_GROUP]; an
 *    unconditional group would re-key the loop's subtree and reset each row's `remember` on every
 *    reload.
 *
 * A value that is neither an [Iterable] nor an [Array] renders nothing but keeps the group
 * balanced.
 */
const val OP_FOREACH: Int = 30

/**
 * The [OP_FOREACH]/[OP_REPEAT] `groupKey` meaning "no enclosing group". A sentinel rather than a
 * new opcode, so an older runtime still runs the loop (with one spurious group) instead of
 * rejecting every loop-bearing stream.
 */
const val OP_FOREACH_NO_GROUP: Int = 0

/**
 * ops: `[OP_START_MOVABLE_GROUP, groupKey]`: pops the key object and calls
 * `composer.startMovableGroup(groupKey, objectKey)`, the lowered `key(k) { … }`. Compose matches a
 * movable group by its key pair rather than by position, so its slots move with the item across a
 * reorder and its `currentCompositeKeyHash` is position-independent. Net stack -1.
 */
const val OP_START_MOVABLE_GROUP: Int = 31

/** ops: `[OP_END_MOVABLE_GROUP]` (no operand): `composer.endMovableGroup()`. */
const val OP_END_MOVABLE_GROUP: Int = 32

/**
 * ops: `[OP_INVOKE_PARAM_CONTENT, paramIndex]`: invokes a `@Composable () -> Unit` parameter of the
 * reloaded composable (`content()` in a theme or wrapper). `params[paramIndex]` is the caller's own
 * `ComposableLambdaImpl`, so no id is needed. Stack-neutral.
 *
 * No group is opened: the lambda's `invoke` opens its own restart group, as at the compiled call
 * site. `changed = 0` is exact here because slot 0 is the lambda itself: `invoke` adds
 * `sameBits`/`differentBits` from `c.changed(this)`, the compiled call site never sets a force bit
 * either (it passes `0b1110 and %dirty`), and a content that really changed is a new instance. So
 * an unchanged content may skip, as in the baseline.
 *
 * The `as?` below is not a safety net: `ComposableLambda` implements `Function2` through
 * `Function21`, so the cast succeeds for a scoped lambda too and the arity-0 `invoke` would throw.
 * The producer's arity guard keeps that unreachable; scoped content goes through
 * [OP_INVOKE_CONTENT_VALUE], never through a relaxed guard here.
 */
const val OP_INVOKE_PARAM_CONTENT: Int = 33

/**
 * ops: `[OP_REMEMBER_VALUE_SLOT, slot]`: `val x by remember { … }`. Pops a factory `Function0`,
 * performs the compiled `remember` expansion (`rememberedValue()`/`updateRememberedValue()`,
 * invoking the factory only on first composition) and stores the remembered value in
 * `locals[slot]`. On reload the slot re-enters the same group, so the live state survives. The cast
 * is unchecked on purpose: the producer emits this only right after pushing a `Function0`. Net
 * stack -1.
 */
const val OP_REMEMBER_VALUE_SLOT: Int = 34

/** ops: `[OP_BUILD_LIST, n]`: pops `n` values and pushes them as a `List` in push order. */
const val OP_BUILD_LIST: Int = 35

/**
 * ops: `[OP_REMEMBER_KEYED_VALUE_SLOT, n, slot]`: `remember(k1..kn) { … }`, with the stack (top
 * last) `[…, factory, k1, …, kn]`. The slot holds the key snapshot and the product; the factory
 * re-runs on first composition or when any key differs by `==`, as `changed()` compares. The
 * product binds `locals[slot]`. Net stack `-(n + 1)`.
 */
const val OP_REMEMBER_KEYED_VALUE_SLOT: Int = 36

/** [OP_REMEMBER_KEYED_VALUE_SLOT]'s slot-table entry: the key snapshot + the remembered product. */
private class KeyedRememberHolder(val keys: Array<Any?>, val value: Any?)

/**
 * ops: `[OP_INVOKE_COMPOSABLE_MULTI_CONTENT, id, n, s1, c1, …, sn, cn]`: invokes a registered call
 * with `n >= 2` content params (`BasicTooltipBox(tooltip, content)`). Per slot, `sk = 0` builds a
 * plain lambda (as op 6), `sk = 1` a scoped one (as op 18), and `ck = -1` passes
 * [HotSwanDefaultOmitted] for an omitted defaulted slot. The contents reach the
 * [HotSwanExitMultiContentInvoker] in declared order; leading args as for op 6.
 */
const val OP_INVOKE_COMPOSABLE_MULTI_CONTENT: Int = 37

/**
 * ops: `[OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED, id, nestedConstIdx, capCount]`: op 6 whose content
 * reads the enclosing body's locals. The outer stream pushes the captures after the leading args,
 * and the content runs with `params' = params + caps`. A captured delegate is its live
 * `MutableState`, so reads stay live as in compiled code. `capCount` is at least 1.
 */
const val OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED: Int = 38

/**
 * ops: `[OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED, id, nestedConstIdx, capCount]`: the op 18
 * twin of [OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED], with `params' = [scope] + params + caps`.
 */
const val OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED: Int = 39

/**
 * ops: `[OP_INVOKE_COMPOSABLE_CONTENT_SCOPED2, id, nestedConstIdx, capCount]`: an arity-2 scoped
 * content (`AnimatedContentScope.(S) -> Unit`), run with `params' = [scope, item] + params + caps`.
 */
const val OP_INVOKE_COMPOSABLE_CONTENT_SCOPED2: Int = 40

/** ops: `[OP_BUILD_SET, n]`: pops `n` values and pushes them as an insertion-ordered `Set`. */
const val OP_BUILD_SET: Int = 41

/**
 * ops: `[…captures…, OP_PUSH_SUSPEND_LAMBDA, nestedConstIdx, arity, capCount]`: pushes a real
 * `suspend` function (arity 0..2) whose invocation runs the nested plain stream via [execPlainOps]
 * with `params' = [lambda params] + caps` (for `LaunchedEffect`'s block the receiver is param 0). A
 * Kotlin/Native suspend lambda implements the erased `SuspendFunctionN`, so the invoker's cast to
 * `suspend CoroutineScope.() -> Unit` succeeds. The body travels as data and cannot actually
 * suspend. Net stack `1 - capCount`.
 */
const val OP_PUSH_SUSPEND_LAMBDA: Int = 42

/**
 * ops: `[OP_INVOKE_SETTER, setterId]`: pops the value, then the receiver, and applies the
 * registered setter (`receiver.prop = value`), typically a write through a captured `MutableState`.
 * State-family setter ids are pre-registered by [HotSwanSetterRegistry], so an edit-introduced
 * write always resolves. Net stack -2.
 */
const val OP_INVOKE_SETTER: Int = 43

/** ops: `[OP_POP]`: discards the stack top (a plain call in statement position). */
const val OP_POP: Int = 44

/**
 * ops: `[OP_RETURN_VALUE]`: pops the stream's return value, for a value-returning `@Composable`
 * (`interpret(...) as T` in the adapter). Only valid as the last op; a Unit stream returns null.
 */
const val OP_RETURN_VALUE: Int = 45

/**
 * ops: `[…captures…, OP_PUSH_PLAIN_LAMBDA0, nestedConstIdx, capCount]`: pushes a `() -> Any?`
 * running the nested plain value stream with `params' = caps`. This is the remember factory for an
 * edit-introduced `remember { mutableStateOf(x) }`, whose body has no registered op 19 factory on
 * the installed binary; ops 34/36 consume it. Net stack `1 - capCount`.
 */
const val OP_PUSH_PLAIN_LAMBDA0: Int = 46

/**
 * ops: `[…captures…, OP_PUSH_PLAIN_LAMBDA_N, nestedConstIdx, arity, capCount]`: pushes a plain
 * `Function0..Function2` running the nested plain stream, so an edited event lambda body
 * (`onClick = { … }`), which has no registered op 19 factory, still installs. The nested stream
 * runs with `params' = [invocation args] + [captures]` (an extension receiver is arg 0), as for
 * op 42, and may end in [OP_RETURN_VALUE] or return null for Unit. Net stack `1 - capCount`.
 *
 * The invocation is deliberately not wrapped in a catch: it runs outside composition, and a
 * throwing compiled `onClick` terminates a Kotlin/Native app too, so swallowing it would hide bugs
 * that compiled screens surface.
 */
const val OP_PUSH_PLAIN_LAMBDA_N: Int = 47

/**
 * ops: `[…, OP_MEMO_SLOTS, n, d0 … d(n-1)]`: writes the `n` slots Compose's lambda memoization
 * writes at this point of the compiled body, each with a value of the compiled slot's type.
 *
 * The interpreter memoizes nothing, but shares its groups' slots with the compiled body it stands
 * in for, so a skipped slot would shift every later one and the next `remember` would read a
 * foreign value. Descriptors, in compiled order:
 *  - [MEMO_SLOT_ARM]: the adapter's re-init arm, written as [MEMO_ARM_INTERPRETED], which no (odd)
 *    salt equals, so a revert to the compiled body re-memoizes.
 *  - `>= 0`: `changed(v)` for the value at that stack depth (0 = top), left in place.
 *  - [MEMO_SLOT_CACHE_COMPOSABLE]: `rememberComposableLambda`'s cache ([holdComposableLambdaSlot]).
 *  - [MEMO_SLOT_UNBOXED_INT] … [MEMO_SLOT_UNBOXED_BYTE]: a value-class capture, which Compose
 *    compares by its underlying primitive. The slot gets that primitive's zero, whose value never
 *    decides anything because a revert re-memoizes.
 *
 * Opens no group and leaves the stack unchanged.
 */
const val OP_MEMO_SLOTS: Int = 48

/** [OP_MEMO_SLOTS] descriptor: a `@Composable` lambda's `rememberComposableLambda` slot. */
const val MEMO_SLOT_CACHE_COMPOSABLE: Int = -2

/** [OP_MEMO_SLOTS] descriptor: the adapter's memo re-init arm slot. */
const val MEMO_SLOT_ARM: Int = -3

/** [OP_MEMO_SLOTS] descriptors: a value-class capture's unboxed slot, typed by its underlying primitive. */
const val MEMO_SLOT_UNBOXED_INT: Int = -4
const val MEMO_SLOT_UNBOXED_LONG: Int = -5
const val MEMO_SLOT_UNBOXED_FLOAT: Int = -6
const val MEMO_SLOT_UNBOXED_DOUBLE: Int = -7
const val MEMO_SLOT_UNBOXED_BOOLEAN: Int = -8
const val MEMO_SLOT_UNBOXED_CHAR: Int = -9
const val MEMO_SLOT_UNBOXED_SHORT: Int = -10
const val MEMO_SLOT_UNBOXED_BYTE: Int = -11

/** What an interpreted body leaves in an arm slot: even, while every adapter salt is odd. */
const val MEMO_ARM_INTERPRETED: Int = 0

/** The most slots one [OP_MEMO_SLOTS] may write; the producer's capture cap keeps a site far below it. */
const val MAX_MEMO_SLOTS: Int = 32

/**
 * ops: `[OP_REPEAT, groupKey, bodyNestedConstIdx, indexSlot]`: `repeat(n) { i -> … }`. Pops an
 * `Int` count and runs the body that many times in the same frame with the index in
 * `locals[indexSlot]`, under [OP_FOREACH]'s group rules. A non-`Int` or negative count renders
 * nothing; the count is not capped, as in compiled code. A separate opcode because an older runtime
 * would render an `Int` fed to op 30 as an empty loop instead of rejecting it. Net stack -1.
 */
const val OP_REPEAT: Int = 49

/**
 * ops: `[…function…, …args…, OP_INVOKE_FUNCTION_VALUE, argCount]`: invokes a plain function value
 * (`onBack()`, `onSelect(item)`) and pushes the result. No registered invoker can name
 * `FunctionN.invoke`'s generic return type, so the op calls the loaded lambda directly. The cast is
 * unchecked on purpose: the producer emits this only for a non-suspend, non-`@Composable` function
 * type, and erasure accepts any param types. Arity `0..`[MAX_FUNCTION_VALUE_ARITY]. Net stack
 * `-argCount`.
 */
const val OP_INVOKE_FUNCTION_VALUE: Int = 50

/**
 * ops: `[OP_RETURN]`: an early `return` from a Unit body. Ends the frame at once, closing every
 * group its same-frame sub-runs and open replace or movable groups still hold, as a compiled
 * `return` does. The last op of its stream; never valid in a frame that owes a value.
 */
const val OP_RETURN: Int = 51

/**
 * ops: `[…lambda…, …arg…, OP_INVOKE_CONTENT_VALUE, argCount]`: invokes a `@Composable` lambda value
 * the stream loaded: a scoped slot invoked with the enclosing scope (`argCount = 1`), or a local or
 * captured lambda (`argCount = 0`). As for [OP_INVOKE_PARAM_CONTENT], the lambda opens its own
 * group and `changed = 0` is exact.
 */
const val OP_INVOKE_CONTENT_VALUE: Int = 52

/**
 * ops: `[…captures…, OP_MAKE_COMPOSABLE_LAMBDA, nestedConstIdx, capCount, cached, key]`: pushes the
 * `@Composable () -> Unit` a local declares (`val content = @Composable { … }`) as a real
 * `composableLambdaInstance(key, cached, block)` running the nested stream with `params + caps`.
 * `cached = 1` mirrors `rememberComposableLambda` (a capturing lambda, which takes the next slot);
 * `cached = 0` a hoisted singleton.
 *
 * The slot never holds the interpreted instance (see [holdComposableLambdaSlot]). A new instance is
 * created per run, since `ComposableLambdaImpl.update` is internal, so it never skips.
 */
const val OP_MAKE_COMPOSABLE_LAMBDA: Int = 53

/**
 * ops: `[OP_CONTENT_LAMBDA_KEY, key, tracked]`, one per lambda the next content op (6, 18, 37 to
 * 40) builds, in its content order: builds that content as
 * `composableLambdaInstance(key, tracked, block)` instead of a bare function.
 *
 * A compiled caller passes such an instance, whose `invoke` opens a restart group and writes one
 * slot; a bare function would run in the callee's own group, and a `remember` in it would read the
 * callee's next slot. For content the compiled body shares, the post plugin gives the compiled
 * lambda this same key, so the two groups are one. `tracked` mirrors the compiled lambda (1 for
 * `rememberComposableLambda`, 0 for a singleton); [CONTENT_LAMBDA_BARE] keeps a lambda bare, so a
 * multi-content op can key only some slots. Keys must directly precede their op and match its
 * lambda count.
 */
const val OP_CONTENT_LAMBDA_KEY: Int = 54

/** [OP_CONTENT_LAMBDA_KEY]'s `tracked` for a lambda that stays the bare function. */
const val CONTENT_LAMBDA_BARE: Int = -1

/**
 * ops: `[OP_LOAD_LITERAL, keyConstIdx, defaultConstIdx, kind]`: pushes the patched value of a
 * source literal, read through [HotSwanLiteralReads] like a compiled wrapper's
 * `Interpreter.literalXxx` and converted to the `Color`, `Dp` or `TextUnit` that `kind` names. This
 * gives instant-installed bodies a literal reader, so literal edits in their file can take the
 * literal patch path.
 *
 * The key is `"<file>:<offset>"` behind [INTERPRETED_LITERAL_KEY_PREFIX]. Its offset is into the
 * text this stream was compiled from, which differs from the compiled bodies' once an instant save
 * moves code, so interpreted readers get their own key space.
 */
const val OP_LOAD_LITERAL: Int = 55

/**
 * [OP_LOAD_LITERAL]'s `kind` for a literal pushed as itself. The value-class kinds share the const
 * pool's numbering.
 */
const val LITERAL_KIND_PLAIN: Int = 0

/**
 * The prefix of every [OP_LOAD_LITERAL] key, so an interpreted reader's overlay entries never share
 * a key with a compiled reader's. Mirrored by the producer and the IDE, which send an interpreted
 * reader's patch under it.
 */
const val INTERPRETED_LITERAL_KEY_PREFIX: String = "i:"

/** [OP_LOAD_LITERAL]'s `kind` for a `Color` built from its ARGB literal. */
const val LITERAL_KIND_COLOR: Int = 1

/** [OP_LOAD_LITERAL]'s `kind` for a `Dp` built from its literal (`12.dp`). */
const val LITERAL_KIND_DP: Int = 2

/** [OP_LOAD_LITERAL]'s `kind` for a `TextUnit` built from its literal (`14.sp`). */
const val LITERAL_KIND_SP: Int = 3

/**
 * Where an interpreted body reads a patched literal ([OP_LOAD_LITERAL]). This module cannot see the
 * iOS runtime's `Interpreter`, so the runtime installs [reader] when its reload server starts.
 * Main-thread confined; until it is set, the validator rejects streams that need it.
 */
object HotSwanLiteralReads {
    var reader: ((key: String, default: Any, kind: Int) -> Any?)? = null

    /**
     * Called with interpreted keys no installed stream reads any more, so the runtime stops
     * counting them as read sites and a later patch of one falls back to the structural reload.
     * Runs on the main thread, possibly inside a composition, so it must change no state.
     */
    var retire: ((keys: Collection<String>) -> Unit)? = null
}

/** The [INTERPRETED_LITERAL_KEY_PREFIX] keys [stream] reads: its const pool's, nested streams included. */
fun interpretedLiteralKeysOf(stream: OpStream): Set<String> {
    val keys = LinkedHashSet<String>()
    fun collect(s: OpStream) {
        for (c in s.consts) {
            when (c) {
                is String -> if (c.startsWith(INTERPRETED_LITERAL_KEY_PREFIX)) keys += c
                is OpStream -> collect(c)
            }
        }
    }
    collect(stream)
    return keys
}

/**
 * The [OP_LOAD_LITERAL] at [i]; the validator has checked every operand and that
 * [HotSwanLiteralReads.reader] is set.
 */
private fun loadLiteral(ops: IntArray, consts: Array<Any?>, i: Int): Any? =
    HotSwanLiteralReads.reader!!.invoke(consts[ops[i + 1]] as String, consts[ops[i + 2]]!!, ops[i + 3])

/**
 * What an exec loop returns when [OP_RETURN] ended its frame; the frame's root then answers as a
 * Unit body does.
 */
private object EarlyExit

/** The widest call [OP_INVOKE_FUNCTION_VALUE] makes; the producer refuses a wider one. */
private const val MAX_FUNCTION_VALUE_ARITY: Int = 3

/**
 * Returned by a keyed block when [runContained] caught a runtime throw and reverted the key, so
 * [HotSwanBlocks.consultValue] can treat a failed value composable as absent and run the original
 * body. Distinct from every legitimate result, including `null`.
 */
internal object ContainedFailure

/**
 * Per-key runtime crash containment (the iOS counterpart of Android's per-dispatch degrade): one
 * `try` around a keyed block's whole stream for a composition pass. Streams that pass
 * [validateOpStream] can still throw at runtime, and an uncaught throw would unwind the whole
 * recomposition and, on Kotlin/Native, kill the app. A null [key] (direct or test calls) propagates
 * throws unchanged.
 *
 * On a throw: a [CancellationException] is rethrown untouched; `endToMarker` closes every group the
 * failed body left open, so the pass completes; and [HotSwanBlocks.containInterpretedFailure]
 * reverts the key to its compiled baseline until the next reload and records the failure.
 *
 * Not covered: a runaway loop never throws, and a spinning main thread cannot be interrupted on
 * Kotlin/Native (`IosMainThreadStallWatchdog` only reports such freezes). A content lambda composed
 * later in a deferred subcomposition (a lazy-list item) runs outside this boundary and is left to
 * [IosReloadCrashBackstop].
 */
internal fun runContained(key: Int?, stream: OpStream, params: Array<Any?>, c: Composer): Any? {
    if (key == null) return runOps(stream, params, c) // direct or test call: no containment
    val marker = c.currentMarker // block entry inside the shell's restart group: the unwind anchor
    // A re-init arm lives for one composition pass; scheduling its removal here, before the body
    // can throw, guarantees no path leaves it armed.
    HotSwanBlocks.scheduleReinitDisarm(key, stream, c)
    return try {
        runOps(stream, params, c, key)
    } catch (t: Throwable) {
        if (t is CancellationException) throw t // never swallow cancellation
        c.endToMarker(marker) // close every group the failed body left open (slot table balanced again)
        // `bashVia = c`: the composer is still open, so the containment's group bash must wait for
        // the apply phase (see [HotSwanBlocks.revertToBaseline]).
        HotSwanBlocks.containInterpretedFailure(key, t, bashVia = c) // revert + ledger + NSLog (per-key net)
        ContainedFailure
    }
}

/**
 * Builds a Compose-lowered block (`(param, Composer, changed) -> Any?`) that runs [stream] by
 * driving the composer directly. Installed via `ComposableLambda.update`, it re-enters the same
 * slots on reload, so state is preserved. A non-null [key] (the installed funKey) enables
 * [runContained]'s crash containment.
 */
fun interpretBlock(stream: OpStream, key: Int? = null): (Any?, Composer, Int) -> Any? = { p1, c, _ ->
    runContained(key, stream, arrayOf(p1), c)
}

/**
 * Two-value-param variant: the `(Any?, Any?, Composer, Int) -> Any?` shape that
 * `ComposableLambdaImpl.invoke(p1, p2, c, changed)` casts `_block` to.
 */
fun interpretBlock2(stream: OpStream, key: Int? = null): (Any?, Any?, Composer, Int) -> Any? = { p1, p2, c, _ ->
    runContained(key, stream, arrayOf(p1, p2), c)
}

/**
 * Zero-value-param variant (`@Composable Screen()`): the `(Composer, Int) -> Any?` shape that
 * `ComposableLambdaImpl.invoke(c, changed)` casts `_block` to.
 */
fun interpretBlock0(stream: OpStream, key: Int? = null): (Composer, Int) -> Any? = { c, _ ->
    runContained(key, stream, emptyArray(), c)
}

// Blocks for 3 to 18 value params. `ComposableLambdaImpl.invoke` casts `_block` to the exact
// function type of its arity (one `changed` up to 9 params, two from 10, and no Function12
// overload), so each arity needs its own block. The trailing `changed` ints are ignored: op-streams
// re-run on their key's reload generation.

/** 3-value-param interpreter block: the `ComposableLambda.invoke(p1..p3, c, changed)` shape. */
fun interpretBlock3(stream: OpStream, key: Int? = null): (Any?, Any?, Any?, Composer, Int) -> Any? =
    { p1, p2, p3, c, _ -> runContained(key, stream, arrayOf(p1, p2, p3), c) }

/** 4-value-param interpreter block: the `ComposableLambda.invoke(p1..p4, c, changed)` shape. */
fun interpretBlock4(stream: OpStream, key: Int? = null): (Any?, Any?, Any?, Any?, Composer, Int) -> Any? =
    { p1, p2, p3, p4, c, _ -> runContained(key, stream, arrayOf(p1, p2, p3, p4), c) }

/** 5-value-param interpreter block: the `ComposableLambda.invoke(p1..p5, c, changed)` shape. */
fun interpretBlock5(stream: OpStream, key: Int? = null): (Any?, Any?, Any?, Any?, Any?, Composer, Int) -> Any? =
    { p1, p2, p3, p4, p5, c, _ -> runContained(key, stream, arrayOf(p1, p2, p3, p4, p5), c) }

/** 6-value-param interpreter block: the `ComposableLambda.invoke(p1..p6, c, changed)` shape. */
fun interpretBlock6(stream: OpStream, key: Int? = null): (Any?, Any?, Any?, Any?, Any?, Any?, Composer, Int) -> Any? =
    { p1, p2, p3, p4, p5, p6, c, _ -> runContained(key, stream, arrayOf(p1, p2, p3, p4, p5, p6), c) }

/** 7-value-param interpreter block: the `ComposableLambda.invoke(p1..p7, c, changed)` shape. */
fun interpretBlock7(
    stream: OpStream,
    key: Int? = null,
): (Any?, Any?, Any?, Any?, Any?, Any?, Any?, Composer, Int) -> Any? =
    { p1, p2, p3, p4, p5, p6, p7, c, _ -> runContained(key, stream, arrayOf(p1, p2, p3, p4, p5, p6, p7), c) }

/** 8-value-param interpreter block: the `ComposableLambda.invoke(p1..p8, c, changed)` shape. */
fun interpretBlock8(
    stream: OpStream,
    key: Int? = null,
): (Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Composer, Int) -> Any? =
    { p1, p2, p3, p4, p5, p6, p7, p8, c, _ ->
        runContained(key, stream, arrayOf(p1, p2, p3, p4, p5, p6, p7, p8), c)
    }

/** 9-value-param block: the last single-`changed` shape, `invoke(p1..p9, c, changed)`. */
fun interpretBlock9(
    stream: OpStream,
    key: Int? = null,
): (Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Composer, Int) -> Any? =
    { p1, p2, p3, p4, p5, p6, p7, p8, p9, c, _ ->
        runContained(key, stream, arrayOf(p1, p2, p3, p4, p5, p6, p7, p8, p9), c)
    }

/** 10-value-param block: the first two-`changed` shape, `invoke(p1..p10, c, changed, changed1)`. */
fun interpretBlock10(
    stream: OpStream,
    key: Int? = null,
): (Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Composer, Int, Int) -> Any? =
    { p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, c, _, _ ->
        runContained(key, stream, arrayOf(p1, p2, p3, p4, p5, p6, p7, p8, p9, p10), c)
    }

/** 11-value-param block: `invoke(p1..p11, c, changed, changed1)` (Function14). */
fun interpretBlock11(
    stream: OpStream,
    key: Int? = null,
): (Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Composer, Int, Int) -> Any? =
    { p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, c, _, _ ->
        runContained(key, stream, arrayOf(p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11), c)
    }

/** 12-value-param block: `invoke(p1..p12, c, changed, changed1)` (Function15). */
fun interpretBlock12(
    stream: OpStream,
    key: Int? = null,
): (Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Composer, Int, Int) -> Any? =
    { p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, c, _, _ ->
        runContained(key, stream, arrayOf(p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12), c)
    }

/** 13-value-param block: `invoke(p1..p13, c, changed, changed1)` (Function16). */
fun interpretBlock13(
    stream: OpStream,
    key: Int? = null,
): (Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Composer, Int, Int) -> Any? =
    { p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, c, _, _ ->
        runContained(key, stream, arrayOf(p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13), c)
    }

/** 14-value-param block: `invoke(p1..p14, c, changed, changed1)` (Function17). */
fun interpretBlock14(
    stream: OpStream,
    key: Int? = null,
): (Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Composer, Int, Int) -> Any? =
    { p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14, c, _, _ ->
        runContained(key, stream, arrayOf(p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14), c)
    }

/** 15-value-param block: `invoke(p1..p15, c, changed, changed1)` (Function18). */
fun interpretBlock15(
    stream: OpStream,
    key: Int? = null,
): (
    Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?,
    Composer, Int, Int,
) -> Any? =
    { p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14, p15, c, _, _ ->
        runContained(key, stream, arrayOf(p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14, p15), c)
    }

/** 16-value-param block: `invoke(p1..p16, c, changed, changed1)` (Function19). */
fun interpretBlock16(
    stream: OpStream,
    key: Int? = null,
): (
    Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?,
    Composer, Int, Int,
) -> Any? =
    { p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14, p15, p16, c, _, _ ->
        runContained(
            key,
            stream,
            arrayOf(p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14, p15, p16),
            c,
        )
    }

/** 17-value-param block: `invoke(p1..p17, c, changed, changed1)` (Function20). */
fun interpretBlock17(
    stream: OpStream,
    key: Int? = null,
): (
    Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?,
    Composer, Int, Int,
) -> Any? =
    { p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14, p15, p16, p17, c, _, _ ->
        runContained(
            key,
            stream,
            arrayOf(p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14, p15, p16, p17),
            c,
        )
    }

/** 18-value-param block: the ceiling, `invoke(p1..p18, c, changed, changed1)` (Function21). */
fun interpretBlock18(
    stream: OpStream,
    key: Int? = null,
): (
    Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?,
    Composer, Int, Int,
) -> Any? =
    { p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14, p15, p16, p17, p18, c, _, _ ->
        runContained(
            key,
            stream,
            arrayOf(p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14, p15, p16, p17, p18),
            c,
        )
    }

/**
 * The testbed [Sink] in `params[0]`, or `null` (a zero-param block or a real first param). Only the
 * Sink-specific test ops use it.
 */
private val Array<Any?>.sink: Sink? get() = getOrNull(0) as? Sink

/**
 * Call dispatch for [OP_INVOKE_COMPOSABLE]/[OP_INVOKE_COMPOSABLE_STACK]: the cross-module invoker
 * in [HotSwanExitRegistry] first, else the injected single-module bridge a testbed wires via
 * `installBridgeFallback`. An unknown id is a no-op.
 */
private fun dispatchComposable(composableId: Int, args: Array<Any?>, c: Composer) {
    val invoker = HotSwanExitRegistry.lookup(composableId)
    if (invoker != null) invoker(args, c, 0)
    else HotSwanExitRegistry.invokeBridgeFallback(composableId, args, c, 0)
}

/**
 * Runs [stream] with the block's live [params], for every `interpretBlockN` and nested content.
 * [ownerKey] is the installed funKey (null for direct or test calls); the loop never branches on
 * it, but escaped work ([buildSuspendLambda]) uses it to check whether its stream was reverted.
 */
private fun runOps(stream: OpStream, params: Array<Any?>, c: Composer, ownerKey: Int? = null): Any? {
    // Test side channel; a no-op unless params[0] is a [Sink].
    (params.getOrNull(0) as? Sink)?.recomposeCount++
    // The value stack, fresh per run (a nested content stream gets its own).
    val stack = ArrayList<Any?>()
    // Locals are fresh per run too; validateOpStream mirrors this scoping.
    val locals = ArrayList<Any?>()
    // A one-element holder so same-frame branch sub-runs share the counter by reference.
    val counterHolder = arrayOfNulls<MutableState<Int>?>(1)
    // `reinit` is present only for a stream an install armed; steady-state runs see `null`.
    val reinit = reinitCtxFor(stream, null)
    val result = execOps(stream.ops, stream.consts, params, c, stack, locals, counterHolder, ownerKey, reinit)
    return if (result === EarlyExit) null else result
}

@Suppress("UNCHECKED_CAST")
/**
 * The re-init context for a branch sub-stream: armed sets from [sub]'s own const pool, factory
 * lists shared with [outer] because a branch shares the enclosing value stack.
 */
private fun reinitCtxFor(sub: OpStream, outer: ReinitCtx?): ReinitCtx? {
    val armed = sub.reinitConsts
    val checked = sub.reinitCheckedConsts
    if (armed == null && checked == null) return null // the steady state: no re-init context
    return ReinitCtx(
        armed ?: NO_CONSTS,
        checked ?: NO_CONSTS,
        outer?.freshFactories ?: ArrayList(),
        outer?.checkedFactories ?: ArrayList(),
        outer?.checkedValues ?: ArrayList(),
    )
}

/** The empty operand array for a context that carries only one of the two arms. */
private val NO_CONSTS = IntArray(0)

/**
 * The op loop. Branches and loop bodies call it recursively to run in the same frame (stack,
 * locals, params, composer, counter), since they are inline code of the enclosing composable;
 * content lambdas get a fresh [runOps] instead.
 */
private fun execOps(
    ops: IntArray,
    consts: Array<Any?>,
    params: Array<Any?>,
    c: Composer,
    stack: ArrayList<Any?>,
    locals: ArrayList<Any?>,
    counterHolder: Array<MutableState<Int>?>,
    ownerKey: Int? = null,
    reinit: ReinitCtx? = null,
): Any? {
    var i = 0
    // Linear groups (op 27, op 31) this run holds open, innermost last, for an early exit to close.
    var linearOpen: IntArray? = null
    var linearDepth = 0
    // [OP_CONTENT_LAMBDA_KEY] pairs (key, tracked) waiting for the content op right after them.
    var contentKeys: IntArray? = null
    var contentKeyCount = 0
    while (i < ops.size) {
        when (ops[i]) {
            OP_CONTENT_LAMBDA_KEY -> {
                val keys = contentKeys?.takeIf { it.size >= 2 * (contentKeyCount + 1) }
                    ?: (contentKeys?.copyOf(2 * (contentKeyCount + 1)) ?: IntArray(2)).also { contentKeys = it }
                keys[2 * contentKeyCount] = ops[i + 1]
                keys[2 * contentKeyCount + 1] = ops[i + 2]
                contentKeyCount++
                i += 3
            }
            OP_RETURN_VALUE -> {
                // The last op of a value stream (validated).
                return stack.removeAt(stack.size - 1)
            }
            OP_RETURN -> {
                closeLinearGroups(c, linearOpen, linearDepth)
                return EarlyExit
            }
            OP_INVOKE_CONTENT_VALUE -> {
                invokeContentValue(c, stack, ops[i + 1])
                i += 2
            }
            OP_MAKE_COMPOSABLE_LAMBDA -> {
                stack.add(makeComposableLambda(c, ops, consts, stack, i, params, ownerKey))
                i += 5
            }
            OP_MEMO_SLOTS -> {
                val n = ops[i + 1]
                for (k in 0 until n) payMemoSlot(c, stack, ops[i + 2 + k])
                i += 2 + n
            }
            OP_REMEMBER_STATE -> {
                val init = ops[i + 1]
                val existing = c.rememberedValue()
                val counter =
                    if (existing === Composer.Empty) {
                        mutableStateOf(init).also { c.updateRememberedValue(it) }
                    } else {
                        existing as MutableState<Int>
                    }
                counterHolder[0] = counter // shared by reference with any conditional-branch sub-run in this frame
                // No Sink for a zero-param or real composable; the slot is still remembered.
                params.sink?.counter = counter
                i += 2
            }
            OP_EMIT -> {
                val prefix = consts[ops[i + 1]] as String
                params.sink?.text = "$prefix ${counterHolder[0]!!.value}"
                i += 2
            }
            OP_INVOKE_EMIT -> {
                val thunkId = ops[i + 1]
                val prefix = consts[ops[i + 2]] as String
                params.sink?.text =
                    HotSwanThunks.invoke(thunkId, arrayOf(prefix, counterHolder[0]!!.value)) as String
                i += 3
            }
            OP_INVOKE_COMPOSABLE -> {
                val composableId = ops[i + 1]
                val argCount = ops[i + 2]
                val args = Array<Any?>(argCount) { consts[ops[i + 3 + it]] }
                dispatchComposable(composableId, args, c)
                i += 3 + argCount
            }
            OP_LOAD_CONST -> {
                stack.add(consts[ops[i + 1]]) // push a const-pool value
                i += 2
            }
            OP_LOAD_LITERAL -> {
                stack.add(loadLiteral(ops, consts, i))
                i += 4
            }
            OP_LOAD_PARAM -> {
                stack.add(params[ops[i + 1]]) // push a live incoming value param
                i += 2
            }
            OP_INVOKE_PARAM_CONTENT -> {
                // The caller's own ComposableLambdaImpl; see the opcode KDoc for `changed = 0` and
                // the arity guard this `as?` relies on.
                @Suppress("UNCHECKED_CAST")
                (params[ops[i + 1]] as? Function2<Composer, Int, Any?>)?.invoke(c, 0)
                i += 2
            }
            OP_PUSH_DEFAULT_OMITTED -> {
                stack.add(HotSwanDefaultOmitted)
                i += 1
            }
            OP_CONSUME_COMPOSITION_LOCAL -> {
                // Through the live composer, so a provider change invalidates this body.
                stack.add(c.consume(HotSwanCompositionLocalRegistry.lookup(ops[i + 1])!!))
                i += 2
            }
            OP_INVOKE_GETTER -> {
                val receiver = stack.removeAt(stack.size - 1)
                stack.add(HotSwanGetterRegistry.lookup(ops[i + 1])!!.invoke(receiver))
                i += 2
            }
            OP_INVOKE_COMPOSABLE_STACK -> {
                val composableId = ops[i + 1]
                val argCount = ops[i + 2]
                val base = stack.size - argCount
                val args = Array<Any?>(argCount) { stack[base + it] }
                repeat(argCount) { stack.removeAt(stack.size - 1) }
                dispatchComposable(composableId, args, c)
                i += 3
            }
            OP_INVOKE_REGISTERED -> {
                val fnId = ops[i + 1]
                val argCount = ops[i + 2]
                val base = stack.size - argCount
                val args = Array<Any?>(argCount) { stack[base + it] }
                repeat(argCount) { stack.removeAt(stack.size - 1) }
                stack.add(HotSwanFunctionRegistry.lookup(fnId)!!.invoke(args))
                i += 3
            }
            OP_INVOKE_FUNCTION_VALUE -> {
                stack.add(invokeFunctionValue(stack, ops[i + 1]))
                i += 2
            }
            OP_MAKE_LAMBDA -> {
                val factoryId = ops[i + 1]
                val captureCount = ops[i + 2]
                val base = stack.size - captureCount
                val args = Array<Any?>(captureCount) { stack[base + it] }
                repeat(captureCount) { stack.removeAt(stack.size - 1) }
                stack.add(HotSwanLambdaRegistry.lookup(factoryId)!!.invoke(args))
                i += 3
            }
            OP_INVOKE_INLINE_COMPOSABLE -> {
                val nested = consts[ops[i + 1]] as OpStream
                val argCount = ops[i + 2]
                val base = stack.size - argCount
                val nestedParams = Array<Any?>(argCount) { stack[base + it] }
                repeat(argCount) { stack.removeAt(stack.size - 1) }
                runOps(nested, nestedParams, c, ownerKey)
                i += 3
            }
            OP_INVOKE_COMPOSABLE_VALUE -> {
                val composableId = ops[i + 1]
                val argCount = ops[i + 2]
                val base = stack.size - argCount
                val args = Array<Any?>(argCount) { stack[base + it] }
                repeat(argCount) { stack.removeAt(stack.size - 1) }
                stack.add(HotSwanValueExitRegistry.lookup(composableId)!!.invoke(args, c, 0))
                i += 3
            }
            OP_STORE_LOCAL -> {
                val slot = ops[i + 1]
                val value = stack.removeAt(stack.size - 1)
                while (locals.size <= slot) locals.add(null)
                locals[slot] = value
                i += 2
            }
            OP_REMEMBER_VALUE_SLOT -> {
                val slot = ops[i + 1]
                val factory = stack.removeAt(stack.size - 1)
                // An occupied slot whose factory moved reads as empty for this one pass, so the
                // edited initializer re-runs (Android's `changedCacheOrdinals`). Always call
                // rememberedValue(): it also advances the slot pointer.
                val read = c.rememberedValue()
                // A declared-constant factory says what the slot must hold, so any other content is
                // stale even without a predecessor. See [RememberFactoryReinit.armChecked].
                val existing = when {
                    reinit == null -> read
                    reinit.isFresh(factory) -> Composer.Empty
                    reinit.slotIsStale(factory, read) -> Composer.Empty
                    else -> read
                }
                val value =
                    if (existing === Composer.Empty) {
                        @Suppress("UNCHECKED_CAST")
                        (factory as Function0<Any?>).invoke().also { c.updateRememberedValue(it) }
                    } else {
                        existing
                    }
                while (locals.size <= slot) locals.add(null)
                locals[slot] = value
                i += 2
            }
            OP_BUILD_LIST -> {
                // Pop n in push order (the deepest of the n is element 0), push the immutable list.
                val n = ops[i + 1]
                val from = stack.size - n
                val list = ArrayList<Any?>(n)
                for (k in 0 until n) list.add(stack[from + k])
                repeat(n) { stack.removeAt(stack.size - 1) }
                stack.add(list.toList())
                i += 2
            }
            OP_BUILD_SET -> {
                // Pop n in push order, push the insertion-ordered set (the compiled setOf's shape).
                val n = ops[i + 1]
                val from = stack.size - n
                val set = LinkedHashSet<Any?>(n * 2)
                for (k in 0 until n) set.add(stack[from + k])
                repeat(n) { stack.removeAt(stack.size - 1) }
                stack.add(set)
                i += 2
            }
            OP_PUSH_SUSPEND_LAMBDA -> {
                stack.add(buildSuspendLambda(ops, consts, stack, i, ownerKey))
                i += 4
            }
            OP_PUSH_PLAIN_LAMBDA0 -> {
                val nested = consts[ops[i + 1]] as OpStream
                val capCount = ops[i + 2]
                val from = stack.size - capCount
                val caps = Array<Any?>(capCount) { stack[from + it] }
                repeat(capCount) { stack.removeAt(stack.size - 1) }
                // Built from a const the install found moved: mark it, so the `remember` consuming
                // it (which sees only the stack value) re-runs the edited initializer.
                val f: () -> Any? = { execPlainValue(nested, caps) }
                if (reinit != null) {
                    if (reinit.isArmed(ops[i + 1])) {
                        reinit.markFresh(f)
                    } else if (reinit.isChecked(ops[i + 1])) {
                        // The factory returns one literal: record it so the remember op can
                        // compare it with the slot's content ([ReinitCtx.slotIsStale]).
                        reinit.markChecked(f, RememberFactoryReinit.declaredConstOf(nested))
                    }
                }
                stack.add(f)
                i += 3
            }
            OP_PUSH_PLAIN_LAMBDA_N -> {
                stack.add(buildPlainLambdaN(ops, consts, stack, i))
                i += 4
            }
            OP_INVOKE_SETTER -> {
                val value = stack.removeAt(stack.size - 1)
                val receiver = stack.removeAt(stack.size - 1)
                HotSwanSetterRegistry.lookup(ops[i + 1])!!.invoke(receiver, value)
                i += 2
            }
            OP_POP -> {
                stack.removeAt(stack.size - 1) // statement-position discard
                i += 1
            }
            OP_REMEMBER_KEYED_VALUE_SLOT -> {
                // The keys were pushed after the factory; the deepest of the n is k1.
                val n = ops[i + 1]
                val slot = ops[i + 2]
                val keys = arrayOfNulls<Any?>(n)
                for (k in n - 1 downTo 0) keys[k] = stack.removeAt(stack.size - 1)
                val factory = stack.removeAt(stack.size - 1)
                // The re-init check is ORed into the key comparison: an edited factory under a
                // stable key is stale too.
                val read = c.rememberedValue() as? KeyedRememberHolder // always read: it advances the slot pointer
                // The two arms of op 34, inside the key check's single branch; `null` = re-run.
                val existing = when {
                    reinit == null -> read
                    reinit.isFresh(factory) -> null
                    read != null && reinit.slotIsStale(factory, read.value) -> null
                    else -> read
                }
                val value =
                    if (existing != null && existing.keys.contentEquals(keys)) {
                        existing.value
                    } else {
                        @Suppress("UNCHECKED_CAST")
                        (factory as Function0<Any?>).invoke().also {
                            c.updateRememberedValue(KeyedRememberHolder(keys, it))
                        }
                    }
                while (locals.size <= slot) locals.add(null)
                locals[slot] = value
                i += 3
            }
            OP_LOAD_LOCAL -> {
                stack.add(locals[ops[i + 1]])
                i += 2
            }
            OP_NOT -> {
                stack.add(!(stack.removeAt(stack.size - 1) as Boolean))
                i += 1
            }
            OP_CMP_EQ -> {
                val b = stack.removeAt(stack.size - 1)
                val a = stack.removeAt(stack.size - 1)
                stack.add(a == b)
                i += 1
            }
            OP_CMP_NE -> {
                val b = stack.removeAt(stack.size - 1)
                val a = stack.removeAt(stack.size - 1)
                stack.add(a != b)
                i += 1
            }
            OP_PUSH_NULL -> {
                stack.add(null)
                i += 1
            }
            OP_IF_VALUE -> {
                val cond = stack.removeAt(stack.size - 1) as Boolean
                val branch = consts[ops[if (cond) i + 1 else i + 2]] as OpStream
                if (execOps(branch.ops, branch.consts, params, c, stack, locals, counterHolder, ownerKey, reinitCtxFor(branch, reinit)) === EarlyExit) {
                    closeLinearGroups(c, linearOpen, linearDepth)
                    return EarlyExit
                }
                i += 3
            }
            OP_ELVIS -> {
                if (stack[stack.size - 1] == null) {
                    stack.removeAt(stack.size - 1)
                    val elseBranch = consts[ops[i + 1]] as OpStream
                    if (execOps(elseBranch.ops, elseBranch.consts, params, c, stack, locals, counterHolder, ownerKey, reinitCtxFor(elseBranch, reinit)) === EarlyExit) {
                        closeLinearGroups(c, linearOpen, linearDepth)
                        return EarlyExit
                    }
                }
                i += 2
            }
            OP_START_REPLACE_GROUP -> {
                c.startReplaceGroup(ops[i + 1])
                linearOpen = pushGroupKind(linearOpen, linearDepth++, GROUP_REPLACE)
                i += 2
            }
            OP_END_REPLACE_GROUP -> {
                c.endReplaceGroup() // close the group opened by OP_START_REPLACE_GROUP
                linearDepth--
                i += 1
            }
            OP_IF -> {
                val cond = stack.removeAt(stack.size - 1) as Boolean
                val key = if (cond) ops[i + 1] else ops[i + 3]
                val branch = consts[ops[if (cond) i + 2 else i + 4]] as OpStream
                c.startReplaceGroup(key)
                val result = execOps(branch.ops, branch.consts, params, c, stack, locals, counterHolder, ownerKey, reinitCtxFor(branch, reinit))
                c.endReplaceGroup()
                if (result === EarlyExit) {
                    closeLinearGroups(c, linearOpen, linearDepth)
                    return EarlyExit
                }
                i += 5
            }
            OP_FOREACH -> {
                // Group rules: see the OP_FOREACH KDoc. One condition guards both ends.
                val collection = stack.removeAt(stack.size - 1)
                val groupKey = ops[i + 1]
                val grouped = groupKey != OP_FOREACH_NO_GROUP
                val body = consts[ops[i + 2]] as OpStream
                val itemSlot = ops[i + 3]
                val indexSlot = ops[i + 4]
                if (grouped) c.startReplaceGroup(groupKey)
                // Defensive floor: a non-collection renders nothing, and the group still closes.
                val elements: Iterable<Any?>? = when (collection) {
                    is Iterable<*> -> collection
                    is Array<*> -> collection.asIterable()
                    else -> null
                }
                var exited = false
                if (elements != null) {
                    var index = 0
                    for (element in elements) {
                        while (locals.size <= itemSlot) locals.add(null)
                        locals[itemSlot] = element
                        if (indexSlot >= 0) {
                            while (locals.size <= indexSlot) locals.add(null)
                            locals[indexSlot] = index
                        }
                        if (execOps(body.ops, body.consts, params, c, stack, locals, counterHolder, ownerKey, reinitCtxFor(body, reinit)) === EarlyExit) {
                            exited = true
                            break
                        }
                        index++
                    }
                }
                if (grouped) c.endReplaceGroup()
                if (exited) {
                    closeLinearGroups(c, linearOpen, linearDepth)
                    return EarlyExit
                }
                i += 5
            }
            OP_REPEAT -> {
                // The op 30 arm with a counter instead of a collection; keep the two arms textually
                // parallel so they cannot drift apart.
                val count = stack.removeAt(stack.size - 1)
                val groupKey = ops[i + 1]
                val grouped = groupKey != OP_FOREACH_NO_GROUP
                val body = consts[ops[i + 2]] as OpStream
                val indexSlot = ops[i + 3]
                if (grouped) c.startReplaceGroup(groupKey)
                // A non-Int or negative count iterates zero times, as `repeat` does.
                val times = (count as? Int) ?: 0
                var index = 0
                var exited = false
                while (index < times) {
                    while (locals.size <= indexSlot) locals.add(null)
                    locals[indexSlot] = index
                    if (execOps(body.ops, body.consts, params, c, stack, locals, counterHolder, ownerKey, reinitCtxFor(body, reinit)) === EarlyExit) {
                        exited = true
                        break
                    }
                    index++
                }
                if (grouped) c.endReplaceGroup()
                if (exited) {
                    closeLinearGroups(c, linearOpen, linearDepth)
                    return EarlyExit
                }
                i += 4
            }
            OP_START_MOVABLE_GROUP -> {
                val objectKey = stack.removeAt(stack.size - 1)
                c.startMovableGroup(ops[i + 1], objectKey)
                linearOpen = pushGroupKind(linearOpen, linearDepth++, GROUP_MOVABLE)
                i += 2
            }
            OP_END_MOVABLE_GROUP -> {
                c.endMovableGroup() // close the group opened by OP_START_MOVABLE_GROUP
                linearDepth--
                i += 1
            }
            OP_INVOKE_COMPOSABLE_CONTENT -> {
                val composableId = ops[i + 1]
                val nested = consts[ops[i + 2]] as OpStream
                // Wrapped in its own group when an OP_CONTENT_LAMBDA_KEY precedes the op.
                val bare: (Composer, Int) -> Unit = { c2, _ -> runOps(nested, params, c2, ownerKey) }
                val content = keyedContent(contentKeys, contentKeyCount, 0, bare) as (Composer, Int) -> Unit
                contentKeyCount = 0
                // Leading args are the whole current stack: the producer pushes args right before
                // their invoke.
                val args: Array<Any?> = if (stack.isEmpty()) emptyArray() else stack.toTypedArray()
                stack.clear()
                // Cross-module registry first, the injected bridge as the fallback.
                val contentInvoker = HotSwanExitRegistry.lookupContent(composableId)
                if (contentInvoker != null) contentInvoker(args, content, c, 0)
                else HotSwanExitRegistry.invokeContentBridgeFallback(composableId, args, content, c, 0)
                i += 3
            }
            OP_INVOKE_COMPOSABLE_CONTENT_SCOPED -> {
                val composableId = ops[i + 1]
                val nested = consts[ops[i + 2]] as OpStream
                // params' = [scope] + params (see the opcode KDoc).
                val bare: (Any?, Composer, Int) -> Unit = { scope, c2, _ ->
                    val nestedParams = Array<Any?>(params.size + 1) { idx ->
                        if (idx == 0) scope else params[idx - 1]
                    }
                    runOps(nested, nestedParams, c2, ownerKey)
                }
                val content = keyedContent(contentKeys, contentKeyCount, 0, bare) as (Any?, Composer, Int) -> Unit
                contentKeyCount = 0
                val args: Array<Any?> = if (stack.isEmpty()) emptyArray() else stack.toTypedArray()
                stack.clear()
                // Scoped content has no bridge fallback; an unknown id is a no-op.
                HotSwanExitRegistry.lookupScopedContent(composableId)?.invoke(args, content, c, 0)
                i += 3
            }
            OP_INVOKE_COMPOSABLE_MULTI_CONTENT -> {
                val composableId = ops[i + 1]
                val n = ops[i + 2]
                // Per slot: shape 0 plain, shape 1 scoped, const -1 the omitted-default sentinel.
                // Keys belong to the built lambdas in order (an omitted slot builds none).
                var built = 0
                val contents = Array<Any?>(n) { k ->
                    val shape = ops[i + 3 + 2 * k]
                    val ci = ops[i + 4 + 2 * k]
                    when {
                        ci == -1 -> HotSwanDefaultOmitted
                        shape == 1 -> {
                            val nested = consts[ci] as OpStream
                            val scoped: (Any?, Composer, Int) -> Unit = { scope, c2, _ ->
                                val nestedParams = Array<Any?>(params.size + 1) { idx ->
                                    if (idx == 0) scope else params[idx - 1]
                                }
                                runOps(nested, nestedParams, c2, ownerKey)
                            }
                            keyedContent(contentKeys, contentKeyCount, built++, scoped)
                        }
                        else -> {
                            val nested = consts[ci] as OpStream
                            val plain: (Composer, Int) -> Unit = { c2, _ -> runOps(nested, params, c2, ownerKey) }
                            keyedContent(contentKeys, contentKeyCount, built++, plain)
                        }
                    }
                }
                contentKeyCount = 0
                val args: Array<Any?> = if (stack.isEmpty()) emptyArray() else stack.toTypedArray()
                stack.clear()
                HotSwanExitRegistry.lookupMultiContent(composableId)?.invoke(args, contents, c, 0)
                i += 3 + 2 * n
            }
            OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED -> {
                val composableId = ops[i + 1]
                val nested = consts[ops[i + 2]] as OpStream
                val capCount = ops[i + 3]
                // The captures were pushed after the leading args; pop them in reverse.
                val caps = arrayOfNulls<Any?>(capCount)
                for (k in capCount - 1 downTo 0) caps[k] = stack.removeAt(stack.size - 1)
                val bare: (Composer, Int) -> Unit = { c2, _ ->
                    val nestedParams = Array<Any?>(params.size + capCount) { idx ->
                        if (idx < params.size) params[idx] else caps[idx - params.size]
                    }
                    runOps(nested, nestedParams, c2, ownerKey)
                }
                val content = keyedContent(contentKeys, contentKeyCount, 0, bare) as (Composer, Int) -> Unit
                contentKeyCount = 0
                val args: Array<Any?> = if (stack.isEmpty()) emptyArray() else stack.toTypedArray()
                stack.clear()
                val contentInvoker = HotSwanExitRegistry.lookupContent(composableId)
                if (contentInvoker != null) contentInvoker(args, content, c, 0)
                else HotSwanExitRegistry.invokeContentBridgeFallback(composableId, args, content, c, 0)
                i += 4
            }
            OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED -> {
                val composableId = ops[i + 1]
                val nested = consts[ops[i + 2]] as OpStream
                val capCount = ops[i + 3]
                val caps = arrayOfNulls<Any?>(capCount)
                for (k in capCount - 1 downTo 0) caps[k] = stack.removeAt(stack.size - 1)
                val bare: (Any?, Composer, Int) -> Unit = { scope, c2, _ ->
                    val nestedParams = Array<Any?>(1 + params.size + capCount) { idx ->
                        when {
                            idx == 0 -> scope
                            idx <= params.size -> params[idx - 1]
                            else -> caps[idx - 1 - params.size]
                        }
                    }
                    runOps(nested, nestedParams, c2, ownerKey)
                }
                val content = keyedContent(contentKeys, contentKeyCount, 0, bare) as (Any?, Composer, Int) -> Unit
                contentKeyCount = 0
                val args: Array<Any?> = if (stack.isEmpty()) emptyArray() else stack.toTypedArray()
                stack.clear()
                HotSwanExitRegistry.lookupScopedContent(composableId)?.invoke(args, content, c, 0)
                i += 4
            }
            OP_INVOKE_COMPOSABLE_CONTENT_SCOPED2 -> {
                val composableId = ops[i + 1]
                val nested = consts[ops[i + 2]] as OpStream
                val capCount = ops[i + 3]
                val caps = arrayOfNulls<Any?>(capCount)
                for (k in capCount - 1 downTo 0) caps[k] = stack.removeAt(stack.size - 1)
                val bare: (Any?, Any?, Composer, Int) -> Unit = { scope, item, c2, _ ->
                    val nestedParams = Array<Any?>(2 + params.size + capCount) { idx ->
                        when {
                            idx == 0 -> scope
                            idx == 1 -> item
                            idx < 2 + params.size -> params[idx - 2]
                            else -> caps[idx - 2 - params.size]
                        }
                    }
                    runOps(nested, nestedParams, c2, ownerKey)
                }
                val content = keyedContent(contentKeys, contentKeyCount, 0, bare) as (Any?, Any?, Composer, Int) -> Unit
                contentKeyCount = 0
                val args: Array<Any?> = if (stack.isEmpty()) emptyArray() else stack.toTypedArray()
                stack.clear()
                HotSwanExitRegistry.lookupScoped2Content(composableId)?.invoke(args, content, c, 0)
                i += 4
            }
            OP_REMEMBER_VALUE -> {
                // A raw value slot, typed differently from OP_REMEMBER_STATE's, for SlotKeyDiffer.
                val value = consts[ops[i + 1]]
                // The seed is the const itself, so an armed const means re-seed.
                val read = c.rememberedValue() // always read: it advances the composer's slot pointer
                val occupied = if (reinit != null && reinit.isArmed(ops[i + 1])) Composer.Empty else read
                if (occupied === Composer.Empty) c.updateRememberedValue(value)
                i += 2
            }
            OP_REMEMBER_STATE_CONST -> {
                // An edit to the literal seed moves only consts[idx], so an armed const re-seeds
                // the state once.
                val read = c.rememberedValue() // always read: it advances the composer's slot pointer
                val existing = if (reinit != null && reinit.isArmed(ops[i + 1])) Composer.Empty else read
                val state =
                    if (existing === Composer.Empty) {
                        mutableStateOf<Any?>(consts[ops[i + 1]])
                            .also { c.updateRememberedValue(it) }
                    } else {
                        existing as MutableState<Any?>
                    }
                params.sink?.stateConst = state
                i += 2
            }
            else -> i++
        }
    }
    return null // a Unit stream (no op 45); Unit adapters discard this
}

/**
 * [OP_INVOKE_CONTENT_VALUE]: pops the scope argument (when [argCount] is 1) and the lambda under
 * it, and invokes it.
 */
@Suppress("UNCHECKED_CAST")
private fun invokeContentValue(c: Composer, stack: ArrayList<Any?>, argCount: Int) {
    val scope = if (argCount == 1) stack.removeAt(stack.size - 1) else null
    val fn = stack.removeAt(stack.size - 1)
    if (argCount == 0) {
        (fn as Function2<Composer, Int, Any?>).invoke(c, 0)
    } else {
        (fn as Function3<Any?, Composer, Int, Any?>).invoke(scope, c, 0)
    }
}

/**
 * [OP_MAKE_COMPOSABLE_LAMBDA]: pops the captures and creates the lambda over the nested stream; a
 * cached one also takes the next slot, where the compiled `rememberComposableLambda` keeps it.
 */
@OptIn(ComposeCompilerApi::class)
private fun makeComposableLambda(
    c: Composer,
    ops: IntArray,
    consts: Array<Any?>,
    stack: ArrayList<Any?>,
    i: Int,
    params: Array<Any?>,
    ownerKey: Int?,
): Any {
    val nested = consts[ops[i + 1]] as OpStream
    val capCount = ops[i + 2]
    val cached = ops[i + 3] == 1
    val caps = arrayOfNulls<Any?>(capCount)
    for (k in capCount - 1 downTo 0) caps[k] = stack.removeAt(stack.size - 1)
    val block: (Composer, Int) -> Unit = { c2, _ ->
        val nestedParams = Array(params.size + capCount) { idx ->
            if (idx < params.size) params[idx] else caps[idx - params.size]
        }
        runOps(nested, nestedParams, c2, ownerKey)
    }
    // `tracked` mirrors the compiled lambda's; a fresh instance is never `update`d, so it only
    // decides whether a restart scope that read no state is kept.
    val lambda = composableLambdaInstance(ops[i + 4], cached, block)
    if (cached) holdComposableLambdaSlot(c)
    return lambda
}

/**
 * Takes the slot a compiled `rememberComposableLambda` owns without leaving an interpreted instance
 * in it: that call reuses whatever instance its slot holds, key included, so after a revert the
 * compiled body would open the interpreted lambda's group. A `ComposableLambda` already there is
 * kept; anything else becomes a key-0 placeholder. The placeholder is still a
 * `ComposableLambdaImpl` because the install gate compares own slots by type (`SlotKeyDiffer`).
 */
@OptIn(ComposeCompilerApi::class)
private fun holdComposableLambdaSlot(c: Composer) {
    if (c.rememberedValue() !is ComposableLambda) {
        c.updateRememberedValue(composableLambdaInstance(0, true, ComposableLambdaPlaceholder))
    }
}

/**
 * The block of a [holdComposableLambdaSlot] placeholder. Never invoked: a compiled body `update`s
 * it first.
 */
private val ComposableLambdaPlaceholder: (Composer, Int) -> Unit = { _, _ -> }

/**
 * [OP_CONTENT_LAMBDA_KEY]: [block] as a compiled caller passes a content, a `ComposableLambdaImpl`
 * keyed by the [k]th of the [count] pending (key, tracked) pairs in [keys]; [block] itself when no
 * key was given or the pair is a [CONTENT_LAMBDA_BARE] marker.
 */
@OptIn(ComposeCompilerApi::class)
private fun keyedContent(keys: IntArray?, count: Int, k: Int, block: Any): Any =
    if (keys == null || k >= count || keys[2 * k + 1] == CONTENT_LAMBDA_BARE) {
        block
    } else {
        composableLambdaInstance(keys[2 * k], keys[2 * k + 1] == 1, block)
    }

/** One [OP_MEMO_SLOTS] descriptor [d]: writes the slot it names (see the opcode's KDoc). */
private fun payMemoSlot(c: Composer, stack: ArrayList<Any?>, d: Int) {
    when (d) {
        MEMO_SLOT_ARM -> c.changed(MEMO_ARM_INTERPRETED)
        MEMO_SLOT_UNBOXED_INT -> c.changed(0)
        MEMO_SLOT_UNBOXED_LONG -> c.changed(0L)
        MEMO_SLOT_UNBOXED_FLOAT -> c.changed(0f)
        MEMO_SLOT_UNBOXED_DOUBLE -> c.changed(0.0)
        MEMO_SLOT_UNBOXED_BOOLEAN -> c.changed(false)
        MEMO_SLOT_UNBOXED_CHAR -> c.changed('\u0000')
        MEMO_SLOT_UNBOXED_SHORT -> c.changed(0.toShort())
        MEMO_SLOT_UNBOXED_BYTE -> c.changed(0.toByte())
        MEMO_SLOT_CACHE_COMPOSABLE -> holdComposableLambdaSlot(c)
        else -> c.changed(stack[stack.size - 1 - d])
    }
}

/**
 * Records the kind of the linear group opened at [depth], growing [open] when needed; returns the
 * array to keep.
 */
private fun pushGroupKind(open: IntArray?, depth: Int, kind: Int): IntArray {
    val kinds = if (open == null || depth >= open.size) (open ?: IntArray(0)).copyOf(maxOf(4, 2 * depth + 2)) else open
    kinds[depth] = kind
    return kinds
}

/** Closes the linear groups an exiting [execOps] run still holds, innermost first. */
private fun closeLinearGroups(c: Composer, open: IntArray?, depth: Int) {
    for (d in depth - 1 downTo 0) {
        if (open!![d] == GROUP_MOVABLE) c.endMovableGroup() else c.endReplaceGroup()
    }
}

/**
 * Builds [OP_PUSH_SUSPEND_LAMBDA]'s suspend lambda over the nested plain stream.
 *
 * Revert guard: the lambda escapes its composition pass. Handed to `LaunchedEffect`, it is launched
 * while Compose applies changes, before `HotSwanBlocks.finishReloadGate` runs, and its body runs
 * on a later main-loop turn, possibly after a rejected reload was reverted. Compose's effect job
 * cannot be cancelled from here, so the lambda stamps `HotSwanBlocks.revertEpochOf(ownerKey)` when
 * built and does nothing if the epoch changed by the time it runs. Only a revert bumps the epoch,
 * so an accepted reload's effect always runs. A null [ownerKey] disables the guard.
 */
private fun buildSuspendLambda(
    ops: IntArray,
    consts: Array<Any?>,
    stack: ArrayList<Any?>,
    i: Int,
    ownerKey: Int? = null,
): Any {
    val nested = consts[ops[i + 1]] as OpStream
    val arity = ops[i + 2]
    val capCount = ops[i + 3]
    val from = stack.size - capCount
    val caps = Array<Any?>(capCount) { stack[from + it] }
    repeat(capCount) { stack.removeAt(stack.size - 1) }
    // Stamped at build time (inside the composition pass), compared at invoke time (see the KDoc).
    val epochAtBuild = ownerKey?.let { HotSwanBlocks.revertEpochOf(it) }
    fun superseded(): Boolean = ownerKey != null && HotSwanBlocks.revertEpochOf(ownerKey) != epochAtBuild
    return when (arity) {
        0 -> {
            val f: suspend () -> Unit = { if (!superseded()) execPlainOps(nested, caps) }
            f
        }
        1 -> {
            val f: suspend (Any?) -> Unit = { p1 ->
                if (!superseded()) {
                    execPlainOps(nested, Array(1 + capCount) { if (it == 0) p1 else caps[it - 1] })
                }
            }
            f
        }
        else -> {
            val f: suspend (Any?, Any?) -> Unit = { p1, p2 ->
                if (!superseded()) {
                    execPlainOps(
                        nested,
                        Array(2 + capCount) {
                            when (it) {
                                0 -> p1
                                1 -> p2
                                else -> caps[it - 2]
                            }
                        },
                    )
                }
            }
            f
        }
    }
}

/**
 * [OP_INVOKE_FUNCTION_VALUE]: pops [argCount] args in push order and the function under them, and
 * calls it. The validator admitted the arity and the depth, so neither is re-checked here.
 */
@Suppress("UNCHECKED_CAST")
private fun invokeFunctionValue(stack: ArrayList<Any?>, argCount: Int): Any? {
    val base = stack.size - argCount
    val args = Array<Any?>(argCount) { stack[base + it] }
    repeat(argCount) { stack.removeAt(stack.size - 1) }
    val fn = stack.removeAt(stack.size - 1)
    return when (argCount) {
        0 -> (fn as () -> Any?).invoke()
        1 -> (fn as (Any?) -> Any?).invoke(args[0])
        2 -> (fn as (Any?, Any?) -> Any?).invoke(args[0], args[1])
        else -> (fn as (Any?, Any?, Any?) -> Any?).invoke(args[0], args[1], args[2])
    }
}

/**
 * Builds [OP_PUSH_PLAIN_LAMBDA_N]'s plain lambda: the non-suspend twin of [buildSuspendLambda],
 * returning the nested stream's op 45 value or null. No catch around the invocation (see the opcode
 * KDoc).
 */
private fun buildPlainLambdaN(ops: IntArray, consts: Array<Any?>, stack: ArrayList<Any?>, i: Int): Any {
    val nested = consts[ops[i + 1]] as OpStream
    val arity = ops[i + 2]
    val capCount = ops[i + 3]
    val from = stack.size - capCount
    val caps = Array<Any?>(capCount) { stack[from + it] }
    repeat(capCount) { stack.removeAt(stack.size - 1) }
    return when (arity) {
        0 -> {
            val f: () -> Any? = { execPlainValue(nested, caps) }
            f
        }
        1 -> {
            val f: (Any?) -> Any? = { p1 ->
                execPlainValue(nested, Array(1 + capCount) { if (it == 0) p1 else caps[it - 1] })
            }
            f
        }
        else -> {
            val f: (Any?, Any?) -> Any? = { p1, p2 ->
                execPlainValue(
                    nested,
                    Array(2 + capCount) {
                        when (it) {
                            0 -> p1
                            1 -> p2
                            else -> caps[it - 2]
                        }
                    },
                )
            }
            f
        }
    }
}

/**
 * Runs a data-lambda body: the composer-free subset of the grammar. Ops that need a composer throw;
 * [validateOpStream]'s `plainMode` already rejects them at install. Runs on whatever dispatcher the
 * callee invokes the lambda on.
 */
private fun execPlainOps(stream: OpStream, params: Array<Any?>) {
    val stack = ArrayList<Any?>()
    val locals = ArrayList<Any?>()
    execPlainLoop(stream.ops, stream.consts, params, stack, locals)
}

/** The value twin of [execPlainOps]: returns the value of the stream's [OP_RETURN_VALUE]. */
private fun execPlainValue(stream: OpStream, params: Array<Any?>): Any? {
    val stack = ArrayList<Any?>()
    val locals = ArrayList<Any?>()
    val result = execPlainLoop(stream.ops, stream.consts, params, stack, locals)
    return if (result === EarlyExit) null else result
}

private fun execPlainLoop(
    ops: IntArray,
    consts: Array<Any?>,
    params: Array<Any?>,
    stack: ArrayList<Any?>,
    locals: ArrayList<Any?>,
): Any? {
    var i = 0
    while (i < ops.size) {
        when (ops[i]) {
            OP_RETURN_VALUE -> {
                return stack.removeAt(stack.size - 1)
            }
            OP_RETURN -> return EarlyExit // a plain frame holds no groups
            OP_LOAD_CONST -> { stack.add(consts[ops[i + 1]]); i += 2 }
            OP_LOAD_LITERAL -> { stack.add(loadLiteral(ops, consts, i)); i += 4 }
            OP_LOAD_PARAM -> { stack.add(params[ops[i + 1]]); i += 2 }
            OP_STORE_LOCAL -> {
                val slot = ops[i + 1]
                while (locals.size <= slot) locals.add(null)
                locals[slot] = stack.removeAt(stack.size - 1)
                i += 2
            }
            OP_LOAD_LOCAL -> { stack.add(locals[ops[i + 1]]); i += 2 }
            OP_INVOKE_GETTER -> {
                val receiver = stack.removeAt(stack.size - 1)
                stack.add(HotSwanGetterRegistry.lookup(ops[i + 1])!!.invoke(receiver))
                i += 2
            }
            OP_INVOKE_SETTER -> {
                val value = stack.removeAt(stack.size - 1)
                val receiver = stack.removeAt(stack.size - 1)
                HotSwanSetterRegistry.lookup(ops[i + 1])!!.invoke(receiver, value)
                i += 2
            }
            OP_INVOKE_REGISTERED -> {
                val fnId = ops[i + 1]
                val argCount = ops[i + 2]
                val base = stack.size - argCount
                val args = Array<Any?>(argCount) { stack[base + it] }
                repeat(argCount) { stack.removeAt(stack.size - 1) }
                stack.add(HotSwanFunctionRegistry.lookup(fnId)!!.invoke(args))
                i += 3
            }
            OP_INVOKE_FUNCTION_VALUE -> {
                stack.add(invokeFunctionValue(stack, ops[i + 1]))
                i += 2
            }
            OP_POP -> { stack.removeAt(stack.size - 1); i += 1 }
            OP_NOT -> { stack.add(!(stack.removeAt(stack.size - 1) as Boolean)); i += 1 }
            OP_CMP_EQ -> {
                val b = stack.removeAt(stack.size - 1)
                val a = stack.removeAt(stack.size - 1)
                stack.add(a == b)
                i += 1
            }
            OP_CMP_NE -> {
                val b = stack.removeAt(stack.size - 1)
                val a = stack.removeAt(stack.size - 1)
                stack.add(a != b)
                i += 1
            }
            OP_PUSH_NULL -> { stack.add(null); i += 1 }
            OP_IF_VALUE -> {
                val cond = stack.removeAt(stack.size - 1) as Boolean
                val branch = consts[ops[if (cond) i + 1 else i + 2]] as OpStream
                if (execPlainLoop(branch.ops, branch.consts, params, stack, locals) === EarlyExit) return EarlyExit
                i += 3
            }
            OP_ELVIS -> {
                if (stack[stack.size - 1] == null) {
                    stack.removeAt(stack.size - 1)
                    val elseBranch = consts[ops[i + 1]] as OpStream
                    if (execPlainLoop(elseBranch.ops, elseBranch.consts, params, stack, locals) === EarlyExit) return EarlyExit
                }
                i += 2
            }
            OP_IF -> {
                val cond = stack.removeAt(stack.size - 1) as Boolean
                val branch = consts[ops[if (cond) i + 1 else i + 2]] as OpStream
                if (execPlainLoop(branch.ops, branch.consts, params, stack, locals) === EarlyExit) return EarlyExit
                i += 3
            }
            OP_BUILD_LIST -> {
                val n = ops[i + 1]
                val from = stack.size - n
                val list = ArrayList<Any?>(n)
                for (k in 0 until n) list.add(stack[from + k])
                repeat(n) { stack.removeAt(stack.size - 1) }
                stack.add(list)
                i += 2
            }
            OP_BUILD_SET -> {
                val n = ops[i + 1]
                val from = stack.size - n
                val set = LinkedHashSet<Any?>(n * 2)
                for (k in 0 until n) set.add(stack[from + k])
                repeat(n) { stack.removeAt(stack.size - 1) }
                stack.add(set)
                i += 2
            }
            OP_PUSH_SUSPEND_LAMBDA -> {
                stack.add(buildSuspendLambda(ops, consts, stack, i))
                i += 4
            }
            OP_PUSH_PLAIN_LAMBDA0 -> {
                val nested = consts[ops[i + 1]] as OpStream
                val capCount = ops[i + 2]
                val from = stack.size - capCount
                val caps = Array<Any?>(capCount) { stack[from + it] }
                repeat(capCount) { stack.removeAt(stack.size - 1) }
                val f: () -> Any? = { execPlainValue(nested, caps) }
                stack.add(f)
                i += 3
            }
            OP_PUSH_PLAIN_LAMBDA_N -> {
                stack.add(buildPlainLambdaN(ops, consts, stack, i)) // a lambda created inside a plain body
                i += 4
            }
            else -> error(
                "HotSwan plain-op loop: opcode ${ops[i]} needs a composer — validateOpStream(plainMode) " +
                    "must reject it at install; reaching here is a validator/runtime skew bug.",
            )
        }
    }
    return null // a Unit plain stream (op 42 bodies); callers discard it
}

/**
 * Why [validateOpStream] refused a stream: the innermost op being walked (`-1` for a whole-stream
 * verdict) and a sentence naming what was wrong, so a user can tell "app older than the plugin"
 * from "edit reaches an unregistered target". Diagnostic only; it never affects the verdict.
 */
data class OpStreamRejection(
    /** Index into the innermost stream's `ops`, or -1 for a whole-stream check. */
    val opIndex: Int,
    /** The opcode at [opIndex], or -1 when [opIndex] is -1. */
    val opcode: Int,
    /** One sentence naming what was wrong. Never blank. */
    val detail: String,
) {
    /** A single user-facing line: the position (when there is one) followed by [detail]. */
    fun describe(): String =
        if (opIndex >= 0) "op #$opIndex (opcode $opcode): $detail" else detail
}

/**
 * Rejection trace, armed only inside [opStreamRejectionOf]. A holder rather than a parameter, so
 * the many recursive [validateOpStream] calls need no extra argument and the diagnostic can never
 * feed a verdict. [at] is last-writer-wins (the innermost failing op), [why] first-writer-wins (the
 * failing site's sentence survives the unwind). Main-thread confined; a race only misattributes a
 * message.
 */
internal object OpStreamValidationTrace {

    @kotlin.concurrent.Volatile
    private var armed: Boolean = false

    private var opIndex: Int = -1
    private var opcode: Int = -1
    private var detail: String? = null

    /** Begins a traced validation run, clearing any previous run's state. */
    fun arm() {
        opIndex = -1
        opcode = -1
        detail = null
        armed = true
    }

    /** End the run and return what it recorded, or null when nothing was. */
    fun disarm(): OpStreamRejection? {
        armed = false
        val why = detail
        return if (why == null && opIndex < 0) null else OpStreamRejection(opIndex, opcode, why ?: DEFAULT_DETAIL)
    }

    /** Entering op [index] of the stream being walked. No-op unless armed. */
    fun at(index: Int, op: Int) {
        if (!armed) return
        opIndex = index
        opcode = op
    }

    /** Records why the current op is being refused (first one wins). No-op unless armed. */
    fun why(text: String) {
        if (!armed) return
        if (detail == null) detail = text
    }

    /**
     * Records a whole-stream refusal that no single op owns (clears the position). No-op unless
     * armed.
     */
    fun whyWholeStream(text: String) {
        if (!armed) return
        opIndex = -1
        opcode = -1
        if (detail == null) detail = text
    }

    /**
     * The catch-all sentence for the many operand, bounds and type checks that have no
     * site-specific message. It still carries the exact op index and opcode, the half a user cannot
     * reconstruct.
     */
    const val DEFAULT_DETAIL: String =
        "its operands are malformed for this opcode (missing operand, const index out of range, a const " +
            "of the wrong type, or an operand outside its allowed range)"
}

/**
 * Runs [validate] with the trace armed and returns why it refused, or null when it accepted.
 *
 * A throwing validator is a refusal, never a rethrow: install runs inside a
 * `dispatch_sync(dispatch_get_main_queue(), …)` block, where an escaping Kotlin exception aborts
 * the app. A recorded site-specific reason wins over the throwable's message.
 */
fun opStreamRejectionOf(validate: () -> Boolean): OpStreamRejection? {
    OpStreamValidationTrace.arm()
    val accepted = try {
        validate()
    } catch (t: Throwable) {
        val recorded = OpStreamValidationTrace.disarm()
        val specific = recorded?.detail?.takeIf { it != OpStreamValidationTrace.DEFAULT_DETAIL }
        return OpStreamRejection(
            opIndex = recorded?.opIndex ?: -1,
            opcode = recorded?.opcode ?: -1,
            detail = specific
                ?: ("validating it threw ${t::class.simpleName ?: "a throwable"}" +
                    (t.message?.let { m -> " ($m)" } ?: "") +
                    " inside this app's HotSwan runtime — the stream is refused and the compiled " +
                    "baseline kept (the app is most likely older than the plugin that produced it)"),
        )
    }
    val rejection = OpStreamValidationTrace.disarm()
    // Null only for an empty op array (the loop never ran).
    return if (accepted) null else (rejection ?: OpStreamRejection(-1, -1, "the op-stream is empty or unwalkable"))
}

/** Records [kind] id [id] as unregistered and refuses: the shared tail of every registry check. */
private fun rejectUnregisteredId(kind: String, id: Int): Boolean {
    OpStreamValidationTrace.why(
        "it targets $kind id $id, which is NOT registered in this build of the app — the edit reaches a " +
            "target this app was not compiled to expose (rebuild + relaunch the app, or the edited call " +
            "is not instant-reloadable yet)",
    )
    return false
}

/**
 * Static check run at install, so a malformed or version-skewed stream from the reload transport is
 * rejected (baseline kept) instead of crashing at render. Verifies known opcodes, in-bounds
 * operands and const types, [OP_LOAD_PARAM] indices within [valueParamCount], a balanced value
 * stack and balanced groups.
 *
 * Registry predicates: a null predicate checks bounds only. Install passes [isRegistered]
 * (composable calls) only once the startup aggregator has run; an unregistered id would otherwise
 * render nothing. The other predicates guard ops the runtime resolves with `lookup(id)!!`, where an
 * unregistered id would be a certain NPE.
 *
 * Locals use a conservative in-order written-slot set (slots capped by [MAX_LOCAL_SLOTS]). Content
 * sub-streams start from an empty set (fresh locals at runtime); branches and loop bodies run in
 * the enclosing frame, so they are seeded with [seedWrittenLocals] plus any loop variables. Each
 * branch is validated recursively in isolation, with [requiredEndDepth] 1 for a value branch and 0
 * for a statement branch.
 */
@Suppress("LongParameterList")
fun validateOpStream(
    s: OpStream,
    valueParamCount: Int = Int.MAX_VALUE,
    isRegistered: ((Int) -> Boolean)? = null,
    isLocalRegistered: ((Int) -> Boolean)? = null,
    isGetterRegistered: ((Int) -> Boolean)? = null,
    isFunctionRegistered: ((Int) -> Boolean)? = null,
    isValueExitRegistered: ((Int) -> Boolean)? = null,
    isLambdaRegistered: ((Int) -> Boolean)? = null,
    requiredEndDepth: Int = 0,
    seedWrittenLocals: Set<Int> = emptySet(),
    isSetterRegistered: ((Int) -> Boolean)? = null,
    plainMode: Boolean = false,
    // Op 45 only at an installed stream's top level: nested frames discard their return value.
    allowReturn: Boolean = false,
    // Whether this frame (a Unit body) may end in [OP_RETURN]; each new frame decides.
    allowExit: Boolean = false,
): Boolean {
    var i = 0
    var depth = 0 // static value-stack depth
    // Open groups by kind, so a movable/replace mismatch (numerically balanced, but the wrong
    // close) is rejected.
    val openGroups = ArrayList<Int>()
    // In-order written slots: seeded for a branch, empty for a content sub-stream.
    val writtenLocals = HashSet<Int>(seedWrittenLocals)
    // Pending OP_CONTENT_LAMBDA_KEYs; the next other op must build exactly that many lambdas.
    var pendingContentKeys = 0
    while (i < s.ops.size) {
        // Diagnostic only: lets every bare `return false` below report its position.
        OpStreamValidationTrace.at(i, s.ops[i])
        if (pendingContentKeys > 0 && s.ops[i] != OP_CONTENT_LAMBDA_KEY) {
            val built = contentLambdasBuiltAt(s.ops, i)
            if (built != pendingContentKeys) {
                OpStreamValidationTrace.why(
                    "$pendingContentKeys content key(s) precede an op that builds ${if (built < 0) "no content" else "$built"}",
                )
                return false
            }
            pendingContentKeys = 0
        }
        // A data-lambda body may carry only the composer-free subset.
        if (plainMode && s.ops[i] !in PLAIN_MODE_OPS) {
            OpStreamValidationTrace.why(
                "this opcode is not allowed inside a `suspend` lambda body (that body runs with no " +
                    "Composer, so it may carry only the composer-free op subset)",
            )
            return false
        }
        when (s.ops[i]) {
            OP_CONTENT_LAMBDA_KEY -> {
                if (i + 2 >= s.ops.size) return false
                if (s.ops[i + 2] != 0 && s.ops[i + 2] != 1 && s.ops[i + 2] != CONTENT_LAMBDA_BARE) return false
                pendingContentKeys++
                i += 3
            }
            OP_REMEMBER_STATE -> {
                if (i + 1 >= s.ops.size) return false
                i += 2
            }
            OP_EMIT -> {
                if (i + 1 >= s.ops.size) return false
                val ci = s.ops[i + 1]
                if (ci !in s.consts.indices || s.consts[ci] !is String) return false
                i += 2
            }
            OP_INVOKE_EMIT -> {
                if (i + 2 >= s.ops.size) return false
                if (!HotSwanThunks.knows(s.ops[i + 1])) return false
                val ci = s.ops[i + 2]
                if (ci !in s.consts.indices || s.consts[ci] !is String) return false
                i += 3
            }
            OP_INVOKE_COMPOSABLE -> {
                // Bounds only: an unknown id is a safe no-op in the generated dispatch, and arg
                // types cannot be checked here.
                if (i + 2 >= s.ops.size) return false
                val argCount = s.ops[i + 2]
                if (argCount < 0 || i + 2 + argCount >= s.ops.size) return false
                for (a in 0 until argCount) {
                    if (s.ops[i + 3 + a] !in s.consts.indices) return false
                }
                // After startup, an unregistered id would silently render nothing.
                if (isRegistered != null && !isRegistered(s.ops[i + 1])) return rejectUnregisteredId("@Composable EXIT", s.ops[i + 1])
                i += 3 + argCount
            }
            OP_LOAD_CONST -> {
                if (i + 1 >= s.ops.size) return false
                if (s.ops[i + 1] !in s.consts.indices) return false // const index in bounds
                depth++
                i += 2
            }
            OP_LOAD_LITERAL -> {
                if (i + 3 >= s.ops.size) return false
                if (HotSwanLiteralReads.reader == null) return false
                val key = s.consts.getOrNull(s.ops[i + 1]) as? String ?: return false
                // A key outside the interpreted namespace would share entries with compiled readers.
                if (!key.startsWith(INTERPRETED_LITERAL_KEY_PREFIX)) return false
                if (s.ops[i + 2] !in s.consts.indices) return false
                val default = s.consts[s.ops[i + 2]]
                when (s.ops[i + 3]) {
                    LITERAL_KIND_PLAIN -> if (default !is String && default !is Number) return false
                    LITERAL_KIND_COLOR, LITERAL_KIND_DP, LITERAL_KIND_SP -> if (default !is Number) return false
                    else -> return false
                }
                depth++
                i += 4
            }
            OP_LOAD_PARAM -> {
                if (i + 1 >= s.ops.size) return false
                val pi = s.ops[i + 1]
                if (pi < 0 || pi >= valueParamCount) return false // live param index within the block's arity
                depth++
                i += 2
            }
            OP_INVOKE_PARAM_CONTENT -> {
                // Same bound as OP_LOAD_PARAM; stack-neutral and opens no group.
                if (i + 1 >= s.ops.size) return false
                val pi = s.ops[i + 1]
                if (pi < 0 || pi >= valueParamCount) return false
                i += 2
            }
            OP_PUSH_DEFAULT_OMITTED -> {
                depth++
                i += 1
            }
            OP_CONSUME_COMPOSITION_LOCAL -> {
                if (i + 1 >= s.ops.size) return false
                if (isLocalRegistered != null && !isLocalRegistered(s.ops[i + 1])) return rejectUnregisteredId("CompositionLocal", s.ops[i + 1])
                depth++ // pushes the consumed value
                i += 2
            }
            OP_INVOKE_GETTER -> {
                if (i + 1 >= s.ops.size) return false
                if (depth < 1) return false
                if (isGetterRegistered != null && !isGetterRegistered(s.ops[i + 1])) return rejectUnregisteredId("getter", s.ops[i + 1])
                i += 2
            }
            OP_INVOKE_COMPOSABLE_STACK -> {
                if (i + 2 >= s.ops.size) return false
                val argCount = s.ops[i + 2]
                if (argCount < 0 || depth < argCount) return false
                if (isRegistered != null && !isRegistered(s.ops[i + 1])) return rejectUnregisteredId("@Composable EXIT", s.ops[i + 1])
                depth -= argCount
                i += 3
            }
            OP_INVOKE_REGISTERED -> {
                if (i + 2 >= s.ops.size) return false
                val argCount = s.ops[i + 2]
                if (argCount < 0 || depth < argCount) return false
                if (isFunctionRegistered != null && !isFunctionRegistered(s.ops[i + 1])) return rejectUnregisteredId("function", s.ops[i + 1])
                depth -= argCount
                depth++ // the pushed result
                i += 3
            }
            OP_INVOKE_FUNCTION_VALUE -> {
                if (i + 1 >= s.ops.size) return false
                val argCount = s.ops[i + 1]
                if (argCount !in 0..MAX_FUNCTION_VALUE_ARITY || depth < argCount + 1) return false
                depth -= argCount
                i += 2
            }
            OP_MAKE_LAMBDA -> {
                // An unregistered factoryId is an edited lambda: reject.
                if (i + 2 >= s.ops.size) return false
                val captureCount = s.ops[i + 2]
                if (captureCount < 0 || depth < captureCount) return false
                if (isLambdaRegistered != null && !isLambdaRegistered(s.ops[i + 1])) return rejectUnregisteredId("lambda factory", s.ops[i + 1])
                depth -= captureCount
                depth++ // the pushed lambda
                i += 3
            }
            OP_INVOKE_INLINE_COMPOSABLE -> {
                // The nested stream's params are exactly the popped args, with a fresh written set.
                if (i + 2 >= s.ops.size) return false
                val argCount = s.ops[i + 2]
                if (argCount < 0 || depth < argCount) return false
                val ci = s.ops[i + 1]
                if (ci !in s.consts.indices) return false
                val nested = s.consts[ci]
                if (nested !is OpStream ||
                    !validateOpStream(
                        nested,
                        argCount,
                        isRegistered,
                        isLocalRegistered,
                        isGetterRegistered,
                        isFunctionRegistered,
                        isValueExitRegistered,
                        isLambdaRegistered,
                        isSetterRegistered = isSetterRegistered,
                        allowExit = true,
                    )
                ) {
                    return false
                }
                depth -= argCount
                i += 3
            }
            OP_INVOKE_COMPOSABLE_VALUE -> {
                if (i + 2 >= s.ops.size) return false
                val argCount = s.ops[i + 2]
                if (argCount < 0 || depth < argCount) return false
                if (isValueExitRegistered != null && !isValueExitRegistered(s.ops[i + 1])) return rejectUnregisteredId("value @Composable EXIT", s.ops[i + 1])
                depth -= argCount
                depth++ // the pushed composable result
                i += 3
            }
            OP_STORE_LOCAL -> {
                // The cap keeps a corrupt slot from exhausting memory in the runtime's auto-sizing.
                if (i + 1 >= s.ops.size) return false
                val slot = s.ops[i + 1]
                if (slot < 0 || slot >= MAX_LOCAL_SLOTS) return false
                if (depth < 1) return false
                depth--
                writtenLocals.add(slot)
                i += 2
            }
            OP_REMEMBER_VALUE_SLOT -> {
                // The OP_STORE_LOCAL contract; the factory's type is the producer's guarantee.
                if (i + 1 >= s.ops.size) return false
                val slot = s.ops[i + 1]
                if (slot < 0 || slot >= MAX_LOCAL_SLOTS) return false
                if (depth < 1) return false
                depth--
                writtenLocals.add(slot)
                i += 2
            }
            OP_BUILD_LIST -> {
                if (i + 1 >= s.ops.size) return false
                val n = s.ops[i + 1]
                if (n < 0 || n > MAX_LOCAL_SLOTS) return false
                if (depth < n) return false
                depth = depth - n + 1
                i += 2
            }
            OP_BUILD_SET -> {
                if (i + 1 >= s.ops.size) return false
                val n = s.ops[i + 1]
                if (n < 0 || n > MAX_LOCAL_SLOTS) return false
                if (depth < n) return false
                depth = depth - n + 1
                i += 2
            }
            OP_PUSH_SUSPEND_LAMBDA -> {
                // Validated in plain mode within the lambda's own param space (arity + capCount).
                if (i + 3 >= s.ops.size) return false
                val ci = s.ops[i + 1]
                val arity = s.ops[i + 2]
                val capCount = s.ops[i + 3]
                if (ci !in s.consts.indices) return false
                val nested = s.consts[ci] as? OpStream ?: return false
                if (arity < 0 || arity > 2) return false
                if (capCount < 0 || depth < capCount) return false
                if (
                    !validateOpStream(
                        nested,
                        arity + capCount,
                        isRegistered,
                        isLocalRegistered,
                        isGetterRegistered,
                        isFunctionRegistered,
                        isValueExitRegistered,
                        isLambdaRegistered,
                        isSetterRegistered = isSetterRegistered,
                        plainMode = true,
                        allowExit = true,
                    )
                ) {
                    return false
                }
                depth = depth - capCount + 1
                i += 4
            }
            OP_PUSH_PLAIN_LAMBDA0 -> {
                // A factory must produce a value; a null would poison the remember slot.
                if (i + 2 >= s.ops.size) return false
                val ci = s.ops[i + 1]
                val capCount = s.ops[i + 2]
                if (ci !in s.consts.indices) return false
                val nested = s.consts[ci] as? OpStream ?: return false
                if (capCount < 0 || depth < capCount) return false
                if (nested.ops.isEmpty() || nested.ops[nested.ops.size - 1] != OP_RETURN_VALUE) return false
                if (
                    !validateOpStream(
                        nested,
                        capCount,
                        isRegistered,
                        isLocalRegistered,
                        isGetterRegistered,
                        isFunctionRegistered,
                        isValueExitRegistered,
                        isLambdaRegistered,
                        isSetterRegistered = isSetterRegistered,
                        plainMode = true,
                        allowReturn = true,
                    )
                ) {
                    return false
                }
                depth = depth - capCount + 1
                i += 3
            }
            OP_PUSH_PLAIN_LAMBDA_N -> {
                // Plain mode, own param space; unlike op 46 the op 45 tail is optional.
                if (i + 3 >= s.ops.size) return false
                val ci = s.ops[i + 1]
                val arity = s.ops[i + 2]
                val capCount = s.ops[i + 3]
                if (ci !in s.consts.indices) return false
                val nested = s.consts[ci] as? OpStream ?: return false
                if (arity < 0 || arity > 2) return false
                if (capCount < 0 || depth < capCount) return false
                if (
                    !validateOpStream(
                        nested,
                        arity + capCount,
                        isRegistered,
                        isLocalRegistered,
                        isGetterRegistered,
                        isFunctionRegistered,
                        isValueExitRegistered,
                        isLambdaRegistered,
                        isSetterRegistered = isSetterRegistered,
                        plainMode = true,
                        allowReturn = true,
                        allowExit = nested.ops.lastOrNull() != OP_RETURN_VALUE,
                    )
                ) {
                    return false
                }
                depth = depth - capCount + 1
                i += 4
            }
            OP_INVOKE_SETTER -> {
                if (i + 1 >= s.ops.size) return false
                if (depth < 2) return false
                if (isSetterRegistered != null && !isSetterRegistered(s.ops[i + 1])) return rejectUnregisteredId("setter", s.ops[i + 1])
                depth -= 2
                i += 2
            }
            OP_POP -> {
                if (depth < 1) return false
                depth -= 1
                i += 1
            }
            OP_INVOKE_CONTENT_VALUE -> {
                if (i + 1 >= s.ops.size) return false
                val argCount = s.ops[i + 1]
                if (argCount !in 0..1 || depth < argCount + 1) return false
                depth -= argCount + 1
                i += 2
            }
            OP_MAKE_COMPOSABLE_LAMBDA -> {
                // A lambda with captures is never the uncached singleton.
                if (i + 4 >= s.ops.size) return false
                val ci = s.ops[i + 1]
                val capCount = s.ops[i + 2]
                val cached = s.ops[i + 3]
                if (capCount < 0 || capCount > MAX_LOCAL_SLOTS || cached !in 0..1) return false
                if (capCount > 0 && cached == 0) return false
                if (depth < capCount) return false
                if (ci !in s.consts.indices) return false
                val nested = s.consts[ci]
                val bound = if (valueParamCount == Int.MAX_VALUE) valueParamCount else valueParamCount + capCount
                if (nested !is OpStream ||
                    !validateOpStream(
                        nested,
                        bound,
                        isRegistered,
                        isLocalRegistered,
                        isGetterRegistered,
                        isFunctionRegistered,
                        isValueExitRegistered,
                        isLambdaRegistered,
                        isSetterRegistered = isSetterRegistered,
                        allowExit = true,
                    )
                ) {
                    return false
                }
                depth = depth - capCount + 1
                i += 5
            }
            OP_MEMO_SLOTS -> {
                // A clamped or skipped descriptor would misalign the slots, so reject instead.
                if (i + 1 >= s.ops.size) return false
                val n = s.ops[i + 1]
                if (n < 1 || n > MAX_MEMO_SLOTS || i + 1 + n >= s.ops.size) return false
                for (k in 0 until n) {
                    val d = s.ops[i + 2 + k]
                    val known = d == MEMO_SLOT_ARM || d == MEMO_SLOT_CACHE_COMPOSABLE ||
                        d in MEMO_SLOT_UNBOXED_BYTE..MEMO_SLOT_UNBOXED_INT
                    if (!known && d !in 0 until depth) return false
                }
                i += 2 + n
            }
            OP_RETURN -> {
                // The runtime closes this stream's groups, so the end checks below do not apply.
                if (!allowExit) {
                    OpStreamValidationTrace.why("an early `return` in a frame that owes a value")
                    return false
                }
                return i + 1 == s.ops.size
            }
            OP_RETURN_VALUE -> {
                if (!allowReturn) return false
                // Nothing may follow: later ops would be unreachable at render yet counted here.
                if (depth < 1) return false
                if (i + 1 != s.ops.size) return false
                depth -= 1
                i += 1
            }
            OP_REMEMBER_KEYED_VALUE_SLOT -> {
                // n >= 1: the keyless form is op 34 (one encoding per shape).
                if (i + 2 >= s.ops.size) return false
                val n = s.ops[i + 1]
                val slot = s.ops[i + 2]
                if (n < 1 || n > MAX_LOCAL_SLOTS) return false
                if (slot < 0 || slot >= MAX_LOCAL_SLOTS) return false
                if (depth < n + 1) return false
                depth -= n + 1
                writtenLocals.add(slot)
                i += 3
            }
            OP_LOAD_LOCAL -> {
                if (i + 1 >= s.ops.size) return false
                if (s.ops[i + 1] !in writtenLocals) return false
                depth++
                i += 2
            }
            OP_INVOKE_COMPOSABLE_CONTENT -> {
                if (i + 2 >= s.ops.size) return false
                // Unregistered after startup, neither the callee nor its children would render.
                if (isRegistered != null && !isRegistered(s.ops[i + 1])) return rejectUnregisteredId("@Composable EXIT", s.ops[i + 1])
                val ci = s.ops[i + 2]
                if (ci !in s.consts.indices) return false
                val nested = s.consts[ci]
                if (nested !is OpStream ||
                    !validateOpStream(
                        nested,
                        valueParamCount,
                        isRegistered,
                        isLocalRegistered,
                        isGetterRegistered,
                        isFunctionRegistered,
                        isValueExitRegistered,
                        isLambdaRegistered,
                        isSetterRegistered = isSetterRegistered,
                        allowExit = true, // a content lambda is a Unit frame of its own
                    )
                ) {
                    return false
                }
                // The runtime consumes the whole stack as leading args.
                depth = 0
                i += 3
            }
            OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED -> {
                // capCount 0 is op 6's encoding; the nested param space is params + caps.
                if (i + 3 >= s.ops.size) return false
                if (isRegistered != null && !isRegistered(s.ops[i + 1])) return rejectUnregisteredId("@Composable EXIT", s.ops[i + 1])
                val ci = s.ops[i + 2]
                val capCount = s.ops[i + 3]
                if (capCount < 1 || capCount > MAX_LOCAL_SLOTS) return false
                if (depth < capCount) return false
                if (ci !in s.consts.indices) return false
                val nested = s.consts[ci]
                val bound = if (valueParamCount == Int.MAX_VALUE) valueParamCount else valueParamCount + capCount
                if (nested !is OpStream ||
                    !validateOpStream(
                        nested,
                        bound,
                        isRegistered,
                        isLocalRegistered,
                        isGetterRegistered,
                        isFunctionRegistered,
                        isValueExitRegistered,
                        isLambdaRegistered,
                        isSetterRegistered = isSetterRegistered,
                        allowExit = true, // a content lambda is a Unit frame of its own
                    )
                ) {
                    return false
                }
                depth = 0 // captures popped, the remaining stack consumed as leading args
                i += 4
            }
            OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED -> {
                // Bound: params + 1 (the scope) + caps.
                if (i + 3 >= s.ops.size) return false
                if (isRegistered != null && !isRegistered(s.ops[i + 1])) return rejectUnregisteredId("@Composable EXIT", s.ops[i + 1])
                val ci = s.ops[i + 2]
                val capCount = s.ops[i + 3]
                if (capCount < 1 || capCount > MAX_LOCAL_SLOTS) return false
                if (depth < capCount) return false
                if (ci !in s.consts.indices) return false
                val nested = s.consts[ci]
                val bound = if (valueParamCount == Int.MAX_VALUE) valueParamCount else valueParamCount + 1 + capCount
                if (nested !is OpStream ||
                    !validateOpStream(
                        nested,
                        bound,
                        isRegistered,
                        isLocalRegistered,
                        isGetterRegistered,
                        isFunctionRegistered,
                        isValueExitRegistered,
                        isLambdaRegistered,
                        isSetterRegistered = isSetterRegistered,
                        allowExit = true, // a content lambda is a Unit frame of its own
                    )
                ) {
                    return false
                }
                depth = 0
                i += 4
            }
            OP_INVOKE_COMPOSABLE_CONTENT_SCOPED2 -> {
                // Bound: params + 2 (scope and item) + caps.
                if (i + 3 >= s.ops.size) return false
                if (isRegistered != null && !isRegistered(s.ops[i + 1])) return rejectUnregisteredId("@Composable EXIT", s.ops[i + 1])
                val ci = s.ops[i + 2]
                val capCount = s.ops[i + 3]
                if (capCount < 0 || capCount > MAX_LOCAL_SLOTS) return false
                if (depth < capCount) return false
                if (ci !in s.consts.indices) return false
                val nested = s.consts[ci]
                val bound = if (valueParamCount == Int.MAX_VALUE) valueParamCount else valueParamCount + 2 + capCount
                if (nested !is OpStream ||
                    !validateOpStream(
                        nested,
                        bound,
                        isRegistered,
                        isLocalRegistered,
                        isGetterRegistered,
                        isFunctionRegistered,
                        isValueExitRegistered,
                        isLambdaRegistered,
                        isSetterRegistered = isSetterRegistered,
                        allowExit = true, // a content lambda is a Unit frame of its own
                    )
                ) {
                    return false
                }
                depth = 0
                i += 4
            }
            OP_INVOKE_COMPOSABLE_MULTI_CONTENT -> {
                // n >= 2 (single content is op 6/18); scoped slots get the op 18 bound.
                if (i + 2 >= s.ops.size) return false
                if (isRegistered != null && !isRegistered(s.ops[i + 1])) return rejectUnregisteredId("@Composable EXIT", s.ops[i + 1])
                val n = s.ops[i + 2]
                if (n < 2 || n > MAX_LOCAL_SLOTS) return false
                if (i + 2 + 2 * n >= s.ops.size) return false
                for (k in 0 until n) {
                    val shape = s.ops[i + 3 + 2 * k]
                    val ci = s.ops[i + 4 + 2 * k]
                    if (shape != 0 && shape != 1) return false
                    if (ci == -1) continue // omitted defaulted slot: nothing to validate
                    if (ci !in s.consts.indices) return false
                    val nested = s.consts[ci]
                    val bound = if (shape == 1) {
                        if (valueParamCount == Int.MAX_VALUE) valueParamCount else valueParamCount + 1
                    } else {
                        valueParamCount
                    }
                    if (nested !is OpStream ||
                        !validateOpStream(
                            nested,
                            bound,
                            isRegistered,
                            isLocalRegistered,
                            isGetterRegistered,
                            isFunctionRegistered,
                            isValueExitRegistered,
                            isLambdaRegistered,
                            isSetterRegistered = isSetterRegistered,
                            allowExit = true, // a content lambda is a Unit frame of its own
                        )
                    ) {
                        return false
                    }
                }
                depth = 0
                i += 3 + 2 * n
            }
            OP_INVOKE_COMPOSABLE_CONTENT_SCOPED -> {
                // The prepended scope widens the nested bound by one.
                if (i + 2 >= s.ops.size) return false
                if (isRegistered != null && !isRegistered(s.ops[i + 1])) return rejectUnregisteredId("@Composable EXIT", s.ops[i + 1])
                val ci = s.ops[i + 2]
                if (ci !in s.consts.indices) return false
                val nested = s.consts[ci]
                val nestedBound = if (valueParamCount == Int.MAX_VALUE) Int.MAX_VALUE else valueParamCount + 1
                if (nested !is OpStream ||
                    !validateOpStream(
                        nested,
                        nestedBound,
                        isRegistered,
                        isLocalRegistered,
                        isGetterRegistered,
                        isFunctionRegistered,
                        isValueExitRegistered,
                        isLambdaRegistered,
                        isSetterRegistered = isSetterRegistered,
                        allowExit = true, // a content lambda is a Unit frame of its own
                    )
                ) {
                    return false
                }
                depth = 0
                i += 3
            }
            OP_REMEMBER_VALUE -> {
                if (i + 1 >= s.ops.size) return false
                val ci = s.ops[i + 1]
                if (ci !in s.consts.indices) return false
                i += 2
            }
            OP_REMEMBER_STATE_CONST -> {
                // Any const type is a legal initial value.
                if (i + 1 >= s.ops.size) return false
                if (s.ops[i + 1] !in s.consts.indices) return false
                i += 2
            }
            OP_NOT -> {
                if (depth < 1) return false
                i += 1
            }
            OP_CMP_EQ, OP_CMP_NE -> {
                if (depth < 2) return false
                depth -= 1
                i += 1
            }
            OP_PUSH_NULL -> {
                depth += 1
                i += 1
            }
            OP_IF_VALUE -> {
                if (i + 2 >= s.ops.size) return false
                if (depth < 1) return false
                val ti = s.ops[i + 1]
                val ei = s.ops[i + 2]
                if (ti !in s.consts.indices || ei !in s.consts.indices) return false
                val thenS = s.consts[ti]
                val elseS = s.consts[ei]
                if (thenS !is OpStream || elseS !is OpStream) return false
                if (!validateBranch(thenS, valueParamCount, 1, writtenLocals, isRegistered, isLocalRegistered,
                        isGetterRegistered, isFunctionRegistered, isValueExitRegistered, isLambdaRegistered,
                        isSetterRegistered, plainMode, allowExit)) {
                    return false
                }
                if (!validateBranch(elseS, valueParamCount, 1, writtenLocals, isRegistered, isLocalRegistered,
                        isGetterRegistered, isFunctionRegistered, isValueExitRegistered, isLambdaRegistered,
                        isSetterRegistered, plainMode, allowExit)) {
                    return false
                }
                i += 3
            }
            OP_ELVIS -> {
                if (i + 1 >= s.ops.size) return false
                if (depth < 1) return false
                val ei = s.ops[i + 1]
                if (ei !in s.consts.indices) return false
                val elseS = s.consts[ei]
                if (elseS !is OpStream) return false
                if (!validateBranch(elseS, valueParamCount, 1, writtenLocals, isRegistered, isLocalRegistered,
                        isGetterRegistered, isFunctionRegistered, isValueExitRegistered, isLambdaRegistered,
                        isSetterRegistered, plainMode, allowExit)) {
                    return false
                }
                i += 2
            }
            OP_START_REPLACE_GROUP -> {
                if (i + 1 >= s.ops.size) return false
                openGroups.add(GROUP_REPLACE)
                i += 2
            }
            OP_END_REPLACE_GROUP -> {
                // The kind must match: a movable/replace mix would corrupt the slot table.
                if (openGroups.removeLastOrNull() != GROUP_REPLACE) return false
                i += 1
            }
            OP_START_MOVABLE_GROUP -> {
                if (i + 1 >= s.ops.size) return false
                if (depth < 1) return false
                depth -= 1
                openGroups.add(GROUP_MOVABLE)
                i += 2
            }
            OP_END_MOVABLE_GROUP -> {
                if (openGroups.removeLastOrNull() != GROUP_MOVABLE) return false
                i += 1
            }
            OP_FOREACH -> {
                // The body runs in the same frame, so it is seeded with this stream's written
                // locals plus the loop variables. The runtime balances the loop's group itself.
                if (i + 4 >= s.ops.size) return false
                // The collection must be the only stacked value: a content invoke in the body
                // consumes the whole stack as leading args and would swallow anything below it. The
                // producer emits loops only at statement position, so this costs nothing.
                if (depth != 1) return false
                val itemSlot = s.ops[i + 3]
                val indexSlot = s.ops[i + 4]
                if (itemSlot < 0 || itemSlot >= MAX_LOCAL_SLOTS) return false
                // An aliased item/index pair would overwrite the element with the index.
                if (indexSlot < -1 || indexSlot >= MAX_LOCAL_SLOTS) return false
                if (indexSlot >= 0 && indexSlot == itemSlot) return false
                val bi = s.ops[i + 2]
                if (bi !in s.consts.indices) return false
                val body = s.consts[bi]
                if (body !is OpStream) return false
                val bodyLocals = HashSet(writtenLocals).apply {
                    add(itemSlot)
                    if (indexSlot >= 0) add(indexSlot)
                }
                if (!validateOpStream(
                        body, valueParamCount, isRegistered, isLocalRegistered, isGetterRegistered,
                        isFunctionRegistered, isValueExitRegistered, isLambdaRegistered, 0, bodyLocals,
                        isSetterRegistered = isSetterRegistered,
                        allowExit = allowExit,
                    )
                ) {
                    return false
                }
                depth -= 1
                i += 5
            }
            OP_REPEAT -> {
                // The op 30 arm without the element slot.
                if (i + 3 >= s.ops.size) return false
                // The count must be the only stacked value, as for op 30.
                if (depth != 1) return false
                val indexSlot = s.ops[i + 3]
                // No -1 form: `repeat` always binds the index.
                if (indexSlot < 0 || indexSlot >= MAX_LOCAL_SLOTS) return false
                val bi = s.ops[i + 2]
                if (bi !in s.consts.indices) return false
                val body = s.consts[bi]
                if (body !is OpStream) return false
                val bodyLocals = HashSet(writtenLocals).apply { add(indexSlot) }
                if (!validateOpStream(
                        body, valueParamCount, isRegistered, isLocalRegistered, isGetterRegistered,
                        isFunctionRegistered, isValueExitRegistered, isLambdaRegistered, 0, bodyLocals,
                        isSetterRegistered = isSetterRegistered,
                        allowExit = allowExit,
                    )
                ) {
                    return false
                }
                depth -= 1
                i += 4
            }
            OP_IF -> {
                if (i + 4 >= s.ops.size) return false
                // The Boolean must be the only stacked value, as for OP_FOREACH. The producer emits
                // op 29 only at statement position.
                if (depth != 1) return false
                val ti = s.ops[i + 2]
                val ei = s.ops[i + 4]
                if (ti !in s.consts.indices || ei !in s.consts.indices) return false
                val thenS = s.consts[ti]
                val elseS = s.consts[ei]
                if (thenS !is OpStream || elseS !is OpStream) return false
                if (!validateBranch(thenS, valueParamCount, 0, writtenLocals, isRegistered, isLocalRegistered,
                        isGetterRegistered, isFunctionRegistered, isValueExitRegistered, isLambdaRegistered,
                        isSetterRegistered, plainMode, allowExit)) {
                    return false
                }
                if (!validateBranch(elseS, valueParamCount, 0, writtenLocals, isRegistered, isLocalRegistered,
                        isGetterRegistered, isFunctionRegistered, isValueExitRegistered, isLambdaRegistered,
                        isSetterRegistered, plainMode, allowExit)) {
                    return false
                }
                depth -= 1
                i += 5
            }
            else -> { // unknown opcode
                OpStreamValidationTrace.why(
                    "opcode ${s.ops[i]} is UNKNOWN to this app's HotSwan runtime — the stream was produced " +
                        "by a NEWER HotSwan plugin than the runtime this app was built with (rebuild and " +
                        "relaunch the app so both halves match)",
                )
                return false
            }
        }
    }
    if (pendingContentKeys != 0) {
        OpStreamValidationTrace.whyWholeStream("the stream ends on $pendingContentKeys content key(s) no op consumes")
        return false
    }
    // Balanced stack (requiredEndDepth) and every group closed.
    if (depth != requiredEndDepth) {
        OpStreamValidationTrace.whyWholeStream(
            "the stream's value stack does not balance (it ends at depth $depth, expected " +
                "$requiredEndDepth) — running it would read or leave a stray value",
        )
        return false
    }
    if (openGroups.isNotEmpty()) {
        OpStreamValidationTrace.whyWholeStream(
            "the stream leaves ${openGroups.size} Compose group(s) OPEN — running it would corrupt the " +
                "composition's slot table",
        )
        return false
    }
    return true
}

/**
 * How many content lambdas the op at [i] builds, which is how many [OP_CONTENT_LAMBDA_KEY]s may
 * precede it: one for a single-content op, one per non-omitted slot for
 * [OP_INVOKE_COMPOSABLE_MULTI_CONTENT], -1 for any other op.
 */
private fun contentLambdasBuiltAt(ops: IntArray, i: Int): Int = when (ops[i]) {
    OP_INVOKE_COMPOSABLE_CONTENT,
    OP_INVOKE_COMPOSABLE_CONTENT_SCOPED,
    OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED,
    OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED,
    OP_INVOKE_COMPOSABLE_CONTENT_SCOPED2,
    -> 1
    OP_INVOKE_COMPOSABLE_MULTI_CONTENT -> {
        val n = ops.getOrElse(i + 2) { -1 }
        if (n < 0 || i + 2 + 2 * n >= ops.size) -1 else (0 until n).count { k -> ops[i + 4 + 2 * k] != -1 }
    }
    else -> -1
}

/** [validateOpStream] open-group kind for an [OP_START_REPLACE_GROUP] frame. */
private const val GROUP_REPLACE: Int = 0

/**
 * [validateOpStream] open-group kind for an [OP_START_MOVABLE_GROUP] frame, which must close with
 * the movable end.
 */
private const val GROUP_MOVABLE: Int = 1

/**
 * Validates a branch in isolation: a fresh stack, the same arity and predicates, and the enclosing
 * [writtenLocals] as its seed, since [execOps] runs it in the enclosing frame.
 */
@Suppress("LongParameterList")
private fun validateBranch(
    branch: OpStream,
    valueParamCount: Int,
    requiredEndDepth: Int,
    writtenLocals: Set<Int>,
    isRegistered: ((Int) -> Boolean)?,
    isLocalRegistered: ((Int) -> Boolean)?,
    isGetterRegistered: ((Int) -> Boolean)?,
    isFunctionRegistered: ((Int) -> Boolean)?,
    isValueExitRegistered: ((Int) -> Boolean)?,
    isLambdaRegistered: ((Int) -> Boolean)?,
    isSetterRegistered: ((Int) -> Boolean)? = null,
    plainMode: Boolean = false,
    allowExit: Boolean = false,
): Boolean =
    validateOpStream(
        branch,
        valueParamCount,
        isRegistered,
        isLocalRegistered,
        isGetterRegistered,
        isFunctionRegistered,
        isValueExitRegistered,
        isLambdaRegistered,
        requiredEndDepth,
        writtenLocals,
        isSetterRegistered,
        plainMode,
        allowExit = allowExit,
    )

/**
 * Caps an [OP_STORE_LOCAL] slot: the runtime grows locals up to the slot, so a corrupt operand
 * could allocate gigabytes. Real producers number locals compactly from 0.
 */
private const val MAX_LOCAL_SLOTS: Int = 1 shl 16

/**
 * Opcodes allowed in plain mode: what [execPlainOps] implements, minus [OP_IF], which the producer
 * never emits in a data-lambda body.
 */
private val PLAIN_MODE_OPS: Set<Int> = setOf(
    OP_LOAD_CONST,
    OP_LOAD_LITERAL,
    OP_LOAD_PARAM,
    OP_STORE_LOCAL,
    OP_LOAD_LOCAL,
    OP_INVOKE_GETTER,
    OP_INVOKE_SETTER,
    OP_INVOKE_REGISTERED,
    OP_NOT,
    OP_CMP_EQ,
    OP_CMP_NE,
    OP_PUSH_NULL,
    OP_IF_VALUE,
    OP_ELVIS,
    OP_BUILD_LIST,
    OP_BUILD_SET,
    OP_PUSH_SUSPEND_LAMBDA,
    OP_POP,
    OP_RETURN_VALUE,
    OP_PUSH_PLAIN_LAMBDA0,
    OP_PUSH_PLAIN_LAMBDA_N,
    OP_INVOKE_FUNCTION_VALUE,
    OP_RETURN,
)
