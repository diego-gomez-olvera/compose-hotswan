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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

/**
 * Reads the op-stream manifest's `schemaVersion` and refuses a manifest this build cannot interpret.
 *
 * Follows the same idiom as [IosBorrowedTopology] and `SkipManifestReader` / `LiteralKeyManifestReader`
 * in `:plugin`: a mirrored `const val SCHEMA_VERSION`, a single early-return guard, and a fallback that is
 * always safe (a full reload) rather than an exception.
 *
 * One deliberate difference: those readers refuse any version other than their own, while this one
 * refuses only a version newer than it understands.
 *  - This manifest is written by a separately versioned module (`OpStreamManifestWriter` in
 *    `:interpreter-compiler-pre`) whose compatibility model is forward-additive: each bump added a key,
 *    and every reader here degrades structurally on an absent key. Refusing an older schema would turn a
 *    working instant reload into a full one for no reason.
 *  - A newer schema is the real hazard: this build cannot know whether a key it already reads changed
 *    meaning, and misreading it could ship a wrong body under a right key.
 *
 * An absent or unparseable version is not refused either: it proves nothing about a newer writer, and the
 * callers' structural guards (a missing build stamp, an empty source list) already decline such a file.
 */
internal object OpStreamManifestSchema {

  /**
   * Mirrors `OpStreamManifestWriter.SCHEMA_VERSION` in `:interpreter-compiler-pre` (that object is
   * `internal` to the compiler-plugin build, so there is no shared constant). Raise this together with the
   * writer's, or every build starts refusing the manifests it just produced.
   */
  const val SCHEMA_VERSION: Int = 4

  private const val SCHEMA_KEY = "schemaVersion"

  /**
   * The `schemaVersion` [manifestJson] declares, or `null` when it declares none or is not an object.
   * Never throws: an unparseable manifest answers `null`, since callers handle that case by other means.
   */
  fun declaredVersionOf(manifestJson: String): Int? {
    val root = runCatching { MiniJson.parse(manifestJson) }.getOrNull() as? Map<*, *> ?: return null
    return (root[SCHEMA_KEY] as? Number)?.toInt()
  }

  /**
   * The reason this build must not read [manifestJson], or `null` when it may. The message is written for
   * the Gradle log and names the safe outcome (a full reload still applies the edit).
   */
  fun refusalFor(manifestJson: String): String? {
    val declared = declaredVersionOf(manifestJson) ?: return null
    if (declared <= SCHEMA_VERSION) return null
    return "this module's instant-reload data is schema v$declared, but this build of HotSwan understands " +
      "up to v$SCHEMA_VERSION — it was produced by a newer HotSwan compiler plugin than the one running " +
      "here, so reading it could pick the wrong declarations. Update the HotSwan Gradle plugin so both " +
      "halves match; until then this build does a full reload."
  }
}
