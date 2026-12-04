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
 * The `:interpreter-compiler-pre` mirror of the omitted-slot id oracle.
 *
 * This module cannot depend on `:interpreter-compiler`, so the id formula is re-derived here and the two
 * copies are pinned against each other by the literal [GOLDEN_CONTRACT] / [GOLDEN_ID_STRING] / [GOLDEN_ID]
 * values, which are byte-identical to `OmittedSlotIdOracle`'s and asserted verbatim in both modules.
 * Without that shared literal the producer suite and the registrar suite would each check their own
 * fixture, both stay green, and production would still install-reject every beyond-cap stream because the
 * two halves disagreed on the separator, the ordering, or what counts as "omitted".
 *
 * Same reasoning as [MakeLambdaFingerprintMirror] for the op-19 lambda fingerprint.
 */
internal object OmittedSlotIdMirror {

  /** The contract string for a callee: `"<fq>(<types>)"`, no spaces (extension-receiver type leads). */
  fun contract(fq: String, paramTypeFqs: List<String>): String = "$fq(${paramTypeFqs.joinToString(",")})"

  /** The omitted-slot id: the contract, `'@'`, then the ascending omitted source-param indices, comma-joined. */
  fun omittedSlotId(contract: String, omitted: List<Int>): Int =
    "$contract@${omitted.sorted().joinToString(",")}".hashCode()

  /** The omitted indices implied by a supplied set over a callee of [paramCount] source value params. */
  fun omittedFor(paramCount: Int, supplied: Set<Int>): List<Int> =
    (0 until paramCount).filter { it !in supplied }

  // ── The shared golden, byte-identical to `OmittedSlotIdOracle`'s three constants.

  /** The golden contract string. */
  const val GOLDEN_CONTRACT: String =
    "com.skydoves.compose.hotswan.reload.spec5(kotlin.Int,kotlin.Int,kotlin.Int,kotlin.Int,kotlin.Int)"

  /** The golden id string for `spec5(b = …)`: supplied {1}, therefore omitted {0,2,3,4}. */
  const val GOLDEN_ID_STRING: String =
    "com.skydoves.compose.hotswan.reload.spec5(kotlin.Int,kotlin.Int,kotlin.Int,kotlin.Int,kotlin.Int)@0,2,3,4"

  /** The golden id int (`GOLDEN_ID_STRING.hashCode()`), pinned so a formula drift cannot hide behind it. */
  const val GOLDEN_ID: Int = 164_053_662
}
