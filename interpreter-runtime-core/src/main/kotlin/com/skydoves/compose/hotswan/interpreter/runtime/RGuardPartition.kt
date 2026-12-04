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
package com.skydoves.compose.hotswan.interpreter.runtime

/**
 * Splits a reload batch into classes that are safe to register and classes that must be skipped
 * because they read `R$*` resource IDs missing from the installed DEX (AAPT2 binds those IDs to
 * `resources.arsc` at build time, so they cannot be hot-pushed).
 *
 * Per class rather than per batch: rejecting the whole push for one such class would also drop
 * unrelated, applicable classes. The rest of the batch applies, the skipped classes stay unregistered
 * (so they cannot fail with `NoSuchFieldError`), and they are named back to the IDE.
 *
 * Pure: the installed-DEX check is injected as [artHasField], so this is testable without an
 * Android classloader or a live server.
 */
internal object RGuardPartition {

  /**
   * @property cleanClasses the subset of the input (request order kept) whose classes reference no
   *   missing `R$*` field.
   * @property skippedClasses internal names of the classes not registered, in request order.
   * @property missingFields every missing `R$*` field as `owner.name`, deduplicated, in order of first
   *   appearance, for the message.
   * @property message text shown in the IDE when [skippedClasses] is non-empty; `""` for a clean batch,
   *   so `Ok.message` stays empty.
   */
  data class Result(
    val cleanClasses: Map<String, ByteArray>,
    val skippedClasses: List<String>,
    val missingFields: List<String>,
    val message: String,
  )

  /**
   * Partitions [decodedClasses] (internal name to bytes), with [artHasField] answering whether an
   * `R$*` field exists in the installed DEX. A class is skipped when [RFieldRefScanner.scan] finds a
   * `GETSTATIC R$*.field` that [artHasField] reports missing. A clean batch is returned unchanged with
   * empty lists and an empty message.
   */
  fun partition(
    decodedClasses: Map<String, ByteArray>,
    artHasField: (owner: String, name: String) -> Boolean,
  ): Result {
    val missingFields = LinkedHashSet<String>()
    val skipped = LinkedHashSet<String>()
    for ((internalName, bytes) in decodedClasses) {
      var classHasMissingRef = false
      for (ref in RFieldRefScanner.scan(bytes)) {
        if (!artHasField(ref.owner, ref.name)) {
          missingFields += "${ref.owner}.${ref.name}"
          classHasMissingRef = true
        }
      }
      if (classHasMissingRef) skipped += internalName
    }
    if (skipped.isEmpty()) {
      return Result(decodedClasses, emptyList(), emptyList(), "")
    }
    val clean = decodedClasses.filterKeys { it !in skipped }
    val preview = missingFields.take(5).joinToString()
    val tail = if (missingFields.size > 5) " (+${missingFields.size - 5} more)" else ""
    val message =
      "${skipped.size} class(es) reference new resources not in the installed " +
        "APK; reinstall to pick up: ${skipped.joinToString()}. AAPT2-assigned " +
        "R\$* IDs ($preview$tail) are bound to the on-device resources.arsc and " +
        "cannot be hot-pushed. The R-clean class(es) in this batch were applied."
    return Result(clean, skipped.toList(), missingFields.toList(), message)
  }
}
