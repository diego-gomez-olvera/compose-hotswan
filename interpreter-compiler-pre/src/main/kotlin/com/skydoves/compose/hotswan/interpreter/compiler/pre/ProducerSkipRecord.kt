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

/**
 * Why [OpStreamProducer] could not convert a `@Composable` body into an op-stream (`covered=false` in
 * `op-stream-manifest.json`). An uncovered composable still works; its edits take the slower warm-restart path.
 *
 * Separate from `:interpreter-compiler`'s `SkipReasonCode` (class sibling splits) and `AdapterSkipReasonCode` (reload
 * sites), which answer different questions in a plugin this one does not depend on. Same conventions: a stable [code],
 * one record per exclusion, a sidecar next to the manifest, one aggregate message, and constants are added but never
 * repurposed. Every bail goes through `OpStreamProducer.classifyBail`, whose last branch is [UNCLASSIFIED], which
 * `ProducerExclusionCensusTest` asserts stays empty.
 */
internal enum class ProducerSkipReasonCode(val code: String) {

  // ─── whole-declaration ────────────────────────────────────────────────────────────────────────────

  /** No `IrBlockBody`: an expression body, an `expect`/`external` declaration or an abstract member. */
  NO_BLOCK_BODY("NO_BLOCK_BODY"),

  /** No resolvable fully-qualified name, so no stable funKey can be formed to route a stream to. */
  NO_FUN_KEY("NO_FUN_KEY"),

  /**
   * A value subject whose stream does not end in op 45 (`OP_RETURN_VALUE`), so its value would never reach the caller.
   * Refused because a falsely covered value stream crashes at the call site (`OpStreamProducer.returnsItsValue`). No
   * known shape reaches this, so an entry here is a HotSwan defect. Contrast [NON_UNIT_COMPOSABLE] (a non-Unit callee).
   */
  NON_UNIT_SUBJECT("NON_UNIT_SUBJECT"),

  // ─── statement kinds with no op encoding ──────────────────────────────────────────────────────────

  /** A nested declaration in the body (a local `class`, `fun` or `object`); no op carries a declaration. */
  LOCAL_DECLARATION("LOCAL_DECLARATION"),

  /** A mutation (`x = ...`, `state.value = ...`); op-stream local slots are single-assignment. */
  VAR_ASSIGNMENT("VAR_ASSIGNMENT"),

  /**
   * `while`, `do/while`, or `for (x in xs)` (lowered by K2 to an `IrWhileLoop`). `forEach`/`forEachIndexed` and
   * `repeat(n)` are supported.
   */
  IMPERATIVE_LOOP("IMPERATIVE_LOOP"),

  /** A `try`/`catch`/`finally`; no op expresses an exception handler. */
  TRY_CATCH("TRY_CATCH"),

  /** A `throw`; no op expresses a raise. */
  THROW("THROW"),

  /** A `break`/`continue`; only reachable inside a loop the producer does not encode anyway. */
  BREAK_CONTINUE("BREAK_CONTINUE"),

  /** An IR statement outside every recognized shape; [ProducerExclusionRecord.detail] names its IR class. */
  UNSUPPORTED_STATEMENT("UNSUPPORTED_STATEMENT"),

  // ─── call classification ──────────────────────────────────────────────────────────────────────────

  /**
   * A plain (non-`@Composable`) call in statement position, a side effect (`viewModel.load()`, `scope.launch { }`) the
   * interpreter cannot reproduce. Usually the largest bucket, and largely inherent.
   */
  NON_COMPOSABLE_CALL("NON_COMPOSABLE_CALL"),

  /**
   * Invoking a `@Composable` lambda that is not an enclosing parameter (a captured value, a local `val`, a stored
   * lambda); `content()` on a parameter is served by `OP_INVOKE_PARAM_CONTENT`.
   */
  COMPOSABLE_LAMBDA_INVOKE("COMPOSABLE_LAMBDA_INVOKE"),

  /** A non-Unit `@Composable` callee where a Unit EXIT is needed; the registrar never registers one. */
  NON_UNIT_COMPOSABLE("NON_UNIT_COMPOSABLE"),

  /**
   * A member `@Composable` callee (dispatch receiver). The composable-EXIT invoker is a receiverless static call, so no
   * EXIT is registered and the stream would fail at install. Extension receivers are served and must not be refused.
   */
  MEMBER_COMPOSABLE_CALLEE("MEMBER_COMPOSABLE_CALLEE"),

  /**
   * A generic callee whose type parameters are not erasable (`reified`, intersection or self-referential bounds, a
   * bare-`T` parameter). Must match `ComposableThunkInjector.typeParamsErasable` (a shared golden pins both).
   */
  GENERIC_CALLEE("GENERIC_CALLEE"),

  /** More than one `@Composable` lambda parameter; the content ops carry exactly one nested stream. */
  MULTIPLE_CONTENT_SLOTS("MULTIPLE_CONTENT_SLOTS"),

  /** A content lambda of arity 2 or more; arity 0 uses op 6 and arity 1 op 18. */
  CONTENT_ARITY("CONTENT_ARITY"),

  /** The content argument is forwarded (`Wrapper(content = content)`), so there is no lambda body to convert. */
  CONTENT_NOT_LITERAL("CONTENT_NOT_LITERAL"),

  /** The content lambda is a literal, but its own body did not convert (the nested sub-stream bailed). */
  CONTENT_BODY_UNSUPPORTED("CONTENT_BODY_UNSUPPORTED"),

  /**
   * A content lambda literal whose binders the nested `params'` layout cannot place
   * (`OpStreamProducer.contentLambdaBinders`), so its body was never walked. Kept separate from
   * [CONTENT_BODY_UNSUPPORTED] because the histograms group by code; the remedy is the slot's shape, not the lambda body.
   */
  CONTENT_BINDER_SHAPE("CONTENT_BINDER_SHAPE"),

  /** An argument no `ArgSource` classifier accepts; [ProducerExclusionRecord.detail] names the parameter and shape. */
  ARG_UNSUPPORTED("ARG_UNSUPPORTED"),

  /** A `remember` outside `remember { mutableStateOf(<const-foldable seed>) }`. */
  REMEMBER_SHAPE("REMEMBER_SHAPE"),

  /** A `forEach`/`forEachIndexed`/`repeat` whose body bailed (`noteInnerBail` carries the cause). */
  LOOP_UNSUPPORTED("LOOP_UNSUPPORTED"),

  /** A source-level `key(k) { ... }` the `OP_START_MOVABLE_GROUP` path could not convert. */
  KEY_GROUP_UNSUPPORTED("KEY_GROUP_UNSUPPORTED"),

  /** Inline-expanding a private callee would exceed the recursion depth cap. */
  INLINE_DEPTH("INLINE_DEPTH"),

  /** A private callee already on the in-progress inline path (a recursive private `@Composable`). */
  INLINE_CYCLE("INLINE_CYCLE"),

  /** A private callee with no `IrBlockBody` to inline (expect/external, or a cross-module private). */
  INLINE_CALLEE_NO_BODY("INLINE_CALLEE_NO_BODY"),

  /** A private callee whose body did not convert, or a call omitting a defaulted argument (inlining skips defaults). */
  INLINE_CALLEE_UNSUPPORTED("INLINE_CALLEE_UNSUPPORTED"),

  /** A `var` local; a reassignable binding has no single-assignment slot. */
  LOCAL_VAR("LOCAL_VAR"),

  /** `val x = <init>` whose initializer cannot be converted; [ProducerExclusionRecord.detail] names its shape. */
  LOCAL_VAL_UNSUPPORTED("LOCAL_VAL_UNSUPPORTED"),

  /** `val x by <delegate>` outside the supported `State.getValue` read hop. */
  DELEGATED_LOCAL_UNSUPPORTED("DELEGATED_LOCAL_UNSUPPORTED"),

  /** An `if`/`when` with an unsupported condition, branch or chain shape. */
  CONDITIONAL_UNSUPPORTED("CONDITIONAL_UNSUPPORTED"),

  /** A constructor call in a value position; `IrConstructorCall` has no `ArgSource` classifier. */
  CONSTRUCTOR_CALL("CONSTRUCTOR_CALL"),

  // ─── whole-declaration, member composables ────────────────────────────────────────────────────────

  /**
   * A member of an anonymous or local class, whose fqName does not identify it within its file, so no collision-free
   * funKey exists. Mirrors the adapter's `RECEIVER_CAPTURE` refusal; the two must agree, or a stream would be published
   * under a key no `blockFor` site consults. Not a body bail: the body is never attempted and no `reloadableDecls[]` row
   * is emitted (the enclosing declaration's span still covers it).
   */
  UNADDRESSABLE_RECEIVER("UNADDRESSABLE_RECEIVER"),

  /**
   * An early `return` (not the last statement, or a non-local return from inline content). The op-stream has no control
   * flow for it, and both grammars read `return Unit` as the implicit tail.
   */
  EARLY_RETURN("EARLY_RETURN"),

  /**
   * Compose runs without strong skipping and the body memoizes a capturing lambda in a group the compiled body shares, so
   * the first switch could misread slots. The body takes the compiled reload.
   */
  STRONG_SKIPPING_MEMO("STRONG_SKIPPING_MEMO"),

  /** A caller-group writer reached the stream without the group the compiled body opens around it. */
  CALL_GROUP_UNOPENED("CALL_GROUP_UNOPENED"),

  /**
   * A value composable calls a caller-group writer: value bodies get no call groups, so a line added above one could crash
   * the first fast switch.
   */
  VALUE_CALL_WRITER("VALUE_CALL_WRITER"),

  /** Must stay at zero: a bail shape this taxonomy does not model (asserted by `ProducerExclusionCensusTest`). */
  UNCLASSIFIED("UNCLASSIFIED"),
}

/** One producer bail: its code, a detail naming the callee, parameter or IR shape, and the 1-based line (or null). */
internal data class ProducerBail(
  val reasonCode: ProducerSkipReasonCode,
  val detail: String,
  val sourceLine: Int?,
)

/**
 * One producer exclusion record, written to `op-stream-producer-exclusions.json` ([ProducerExclusionsWriter]). [key]
 * matches `reloadableDecls[].key` and `op-stream-adapter-subjects.json`; [reasonCode] and [detail] are the first blocker;
 * [blockers] lists all of them.
 */
internal data class ProducerExclusionRecord(
  val key: String,
  val fqName: String,
  val reasonCode: ProducerSkipReasonCode,
  val detail: String,
  val sourceFile: String?,
  val blockers: List<ProducerBail>,
)
