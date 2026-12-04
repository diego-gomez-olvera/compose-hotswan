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
 * The omitted-slot id oracle: the one place this module's tests re-derive the beyond-cap registered-call id,
 * independently of production code.
 *
 * ```
 * "<fqName>(<declared param type fqNames, extension-receiver type first>)@<ascending omitted param indices>"
 *   .hashCode()
 * ```
 *
 * The id is computed twice in production, by two compiler halves at different vantages, and they must agree
 * byte-for-byte or the producer's op-13 addresses an invoker nobody registered and the whole op-stream is
 * refused at install (a `.copy(namedArg = …)` edit that silently does nothing on the device):
 *  - `OpStreamProducer.omittedSlotFnId` (`:interpreter-compiler-pre`, pre-Compose-lowering) writes it into
 *    the op-stream;
 *  - [ComposableThunkInjector]'s `omittedSlotShapes` (post-Compose-lowering) registers
 *    `HotSwanFunctionRegistry.register(<id>, invoker)`.
 *
 * This oracle re-implements the formula from pure text inputs rather than calling either half; delegating
 * would make every assertion vacuous. `:interpreter-compiler-pre` keeps its own mirror
 * (`OmittedSlotIdMirror`; that module takes no dependency on this one), and the two are pinned against
 * each other by the literal [GOLDEN_CONTRACT] / [GOLDEN_ID_STRING] / [GOLDEN_ID] values below, asserted
 * verbatim in both modules. Without that shared literal each half would only be checked against its own
 * fixture, and both suites could stay green while production install-rejects every beyond-cap stream.
 *
 * ## Why the id carries the omitted set rather than the callee alone
 * Pushing a runtime sentinel per mid-omitted argument makes the registrar's invoker enumerate omission
 * subsets, which is exponential in the number of defaulted slots before the last supplied one:
 * `TextStyle.copy(lineHeight = …)` (17 leading defaulted slots of 24) would need `2^17` call shapes, far past
 * the ladder's hard cap of 4. Naming the omitted set in the id pins one call shape per id, so the registrar
 * answers with a single static call whose unset slots the backend's own default-argument lowering fills. A
 * runtime-computed `$default` mask (what the composable value-exit invoker does) is not available here: for
 * a plain function `$default` is a backend-synthesized stub, and a Kotlin/Native klib serializes none of
 * them, so it cannot be referenced from an IR plugin.
 */
internal object OmittedSlotIdOracle {

  /** The contract string for a callee: `"<fq>(<types>)"`, no spaces (extension-receiver type leads). */
  fun contract(fq: String, paramTypeFqs: List<String>): String = "$fq(${paramTypeFqs.joinToString(",")})"

  /** The omitted-slot id: the contract, `'@'`, then the ascending omitted source-param indices, comma-joined. */
  fun omittedSlotId(contract: String, omitted: List<Int>): Int =
    "$contract@${omitted.sorted().joinToString(",")}".hashCode()

  /** The omitted indices implied by a supplied set over a callee of [paramCount] source value params. */
  fun omittedFor(paramCount: Int, supplied: Set<Int>): List<Int> =
    (0 until paramCount).filter { it !in supplied }

  // ── The shared golden. Byte-identical literals live in `:interpreter-compiler-pre`'s
  //    `OmittedSlotIdMirror`; each module asserts all three against its own re-derivation, so a change
  //    to the separator, the ordering, or the omitted-set definition in either half breaks both suites.
  //    Modelled on the real `androidx.compose.ui.text.TextStyle.copy` shape, reduced to five params:
  //    `copy(b = …)` supplies only slot 1, so slot 0 is a mid omission and 2..4 trail.

  /** The golden contract string. */
  const val GOLDEN_CONTRACT: String =
    "com.skydoves.compose.hotswan.reload.spec5(kotlin.Int,kotlin.Int,kotlin.Int,kotlin.Int,kotlin.Int)"

  /** The golden id string for `spec5(b = …)`: supplied {1}, therefore omitted {0,2,3,4}. */
  const val GOLDEN_ID_STRING: String =
    "com.skydoves.compose.hotswan.reload.spec5(kotlin.Int,kotlin.Int,kotlin.Int,kotlin.Int,kotlin.Int)@0,2,3,4"

  /** The golden id int, `GOLDEN_ID_STRING.hashCode()`, pinned so a formula drift cannot hide behind it. */
  const val GOLDEN_ID: Int = 164_053_662
}
