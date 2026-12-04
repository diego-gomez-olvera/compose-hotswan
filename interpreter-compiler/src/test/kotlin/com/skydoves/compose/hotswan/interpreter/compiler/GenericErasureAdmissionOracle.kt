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
package com.skydoves.compose.hotswan.interpreter.compiler

/**
 * The `:interpreter-compiler` oracle for the generic-erasure admission rule.
 *
 * An op-stream carries no type arguments, so a call to a generic `@Composable` is dispatchable only because
 * the registrar's stored invoker is a statically-typed IR call baked in at build time: it picks the type
 * arguments itself, once, from each type parameter's declared bound ([ComposableThunkInjector.erasedBound]).
 * The producer must reach the same verdict, or the two halves disagree about which callees exist: a producer
 * that admits what this registrar refuses emits an id nothing registers, the stream is rejected at install on
 * device, and the tool reports a successful reload that changes nothing.
 *
 * The two modules take no dependency on each other, so the rule is re-derived in each. These literals are
 * byte-identical to `GenericErasureAdmissionMirror`'s and are asserted verbatim in both suites, the only
 * check that can catch the halves drifting apart, since each module's own fixtures stay green throughout.
 * A bounded generic such as `UIKitView<T : UIView>` is the shape where a divergence would reject a whole
 * op-stream on every reload.
 *
 * Same approach as [MakeLambdaFingerprintOracle] and [OmittedSlotIdOracle].
 */
internal object GenericErasureAdmissionOracle {

  /** The shared golden verdict table, byte-identical to `GenericErasureAdmissionMirror.GOLDEN_VERDICTS`. */
  val GOLDEN_VERDICTS: List<String> = listOf(
    "GenBareParam=ADMIT", // a bare-T value param erases to its bound; funKey token "?"
    "GenBoundedNested=ADMIT",
    "GenBoundedPlain=ADMIT",
    "GenIntersectionBound=REFUSE",
    "GenReified=REFUSE",
    "GenSelfReferentialBound=REFUSE",
    "GenUnbounded=ADMIT",
  )

  /** The shared golden funKey string for the main admitted shape (`UIKitView`'s `() -> T` shape). */
  const val GOLDEN_FUN_KEY_STRING: String =
    "com.skydoves.compose.hotswan.reload.GenBoundedNested(kotlin.Function0,kotlin.String)"

  /** `GOLDEN_FUN_KEY_STRING.hashCode()`, pinned so a formula drift cannot hide behind the string. */
  const val GOLDEN_FUN_KEY: Int = -769_303_736
}
