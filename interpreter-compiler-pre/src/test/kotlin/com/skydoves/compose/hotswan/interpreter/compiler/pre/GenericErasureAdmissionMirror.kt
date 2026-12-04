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
 * **The `:interpreter-compiler-pre` mirror of the generic-erasure admission rule.**
 *
 * An op-stream carries no type arguments, so a call to a generic `@Composable` is dispatchable only because
 * the registrar's invoker picks them itself at build time, from each type parameter's declared bound. Both
 * halves therefore need the same answer to "is this callee's generic signature erasable?": the producer to
 * decide whether to emit an exit id, the registrar to decide whether to register one. They cannot share code
 * (this module takes no dependency on `:interpreter-compiler`), so the rule is re-derived in each and the two
 * copies are pinned against each other by the literal [GOLDEN_VERDICTS] / [GOLDEN_FUN_KEY_STRING] /
 * [GOLDEN_FUN_KEY] values, **byte-identical** to `GenericErasureAdmissionOracle`'s and asserted verbatim in
 * both modules.
 *
 * If the producer admits a shape the registrar refuses, the emitted id resolves to nothing, the stream is
 * rejected at install on device, and the tool reports a successful reload that changes nothing
 * (false-covered); for `UIKitView<T : UIView>` that means the caller's whole op-stream is pushed and rejected
 * on every reload. A per-module fixture cannot catch it: each suite checks its own copy, both stay green, and
 * the two halves still disagree.
 *
 * Same reasoning as [MakeLambdaFingerprintMirror] (op-19 fingerprint) and [OmittedSlotIdMirror]
 * (omitted-slot id).
 */
internal object GenericErasureAdmissionMirror {

  /**
   * The shared golden verdict table: one `"<fixtureName>=<ADMIT|REFUSE>"` row per generic shape, sorted by
   * fixture name. Both modules compile a fixture set carrying these exact names and assert their production
   * predicate agrees with every row, so the table pins copy-to-copy and copy-to-production in one artifact.
   *
   * The REFUSE rows are the shapes with no sound erasure (see `OpStreamProducer
   * .calleeTypeParamsErasable` for why each is a real unsoundness, not an unimplemented case); the ADMIT rows
   * include an unbounded `<T>` (erases to `Any?`), a class-bounded `<T : Bound>` (erases to `Bound`; `Any?`
   * there would violate the bound), and a nested-`T` value param (`() -> T`), which is the real
   * `UIKitView`/`UIKitViewController` shape.
   */
  val GOLDEN_VERDICTS: List<String> = listOf(
    "GenBareParam=ADMIT", // a bare-T value param erases to its bound; funKey token "?"
    "GenBoundedNested=ADMIT",
    "GenBoundedPlain=ADMIT",
    "GenIntersectionBound=REFUSE",
    "GenReified=REFUSE",
    "GenSelfReferentialBound=REFUSE",
    "GenUnbounded=ADMIT",
  )

  /**
   * The shared golden funKey for the load-bearing ADMIT shape, `GenBoundedNested` (the `UIKitView` shape).
   * Erasure never touches the funKey (both halves render a param by its `classFqName`, so `factory: () -> T`
   * is `kotlin.Function0` either way), and pinning it proves the two halves file the admitted generic exit
   * under the same id rather than merely agreeing that it is admissible.
   */
  const val GOLDEN_FUN_KEY_STRING: String =
    "com.skydoves.compose.hotswan.reload.GenBoundedNested(kotlin.Function0,kotlin.String)"

  /** `GOLDEN_FUN_KEY_STRING.hashCode()`, pinned so a formula drift cannot hide behind the string. */
  const val GOLDEN_FUN_KEY: Int = -769_303_736
}
