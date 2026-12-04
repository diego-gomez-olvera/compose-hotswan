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
 * Warns once per process when the running Compose runtime carries the upstream `LinkComposer`
 * node-index defect. A `HotLog.w` advisory only: it never gates, disables or refuses anything.
 *
 * The defect: `LinkComposer.recomposeToGroupEnd`'s `exit` lambda in every 1.11.x release does
 * ```
 * nodeIndex = parentStateStack.pop() + updatedNodeCount(group.toGroupHandle())   // :2158
 * ```
 * `updatedNodeCount` is the group's child node count, but a node group contributes exactly 1 to its
 * parent (as the same function does at `:2099` and `:2171`). A structural hot reload can then record
 * a node insert index one past the end in `PostInsertNodeFixup.InsertIndex`, surfacing as an
 * `IndexOutOfBoundsException` in `LayoutNode.insertAt` via `UiApplier.insertBottomUp`. The upstream
 * fix adds `if (reader.isNode(group)) 1 else updatedNodeCount(...)`.
 *
 * Affected range: `LinkComposer.class` is byte-identical across `runtime-android` 1.11.0 to 1.11.4,
 * all carrying the unguarded call; 1.12.0-alpha01 adds the `isNode` branch and nothing else in that
 * file; 1.10.x has no link-buffer classes. The whole 1.11.x line is warned because a later 1.11
 * patch would carry the defect unless the fix was cherry-picked, and the message names only what was
 * verified.
 */
@InternalHotSwanApi
public object ComposeRuntimeAdvisory {
  private const val TAG: String = "HotSwanV2"

  /**
   * Java resource AndroidX ships inside `runtime-android`'s `classes.jar`; AGP and R8 keep it in the
   * APK unchanged. Its content ends with a newline (`"1.11.0\n"`), so it must be trimmed.
   *
   * A blanket `META-INF` star-glob packaging exclude removes it, and putting that exclude under a
   * build type does not limit it: `packaging` lives on AGP's `CommonExtension`, so it applies to every
   * variant. A narrow exclude such as `META-INF/{AL2.0,LGPL2.1}` is safe. When the resource cannot be
   * read the version is unknown and [advisoryFor] stays silent.
   */
  public const val VERSION_RESOURCE: String = "META-INF/androidx.compose.runtime_runtime.version"

  /** First upstream release carrying the `LinkComposer.kt:2158` fix. */
  public const val FIXED_IN_VERSION: String = "1.12.0-alpha01"

  /** The patch releases confirmed by disassembly to carry the defect. */
  public const val VERIFIED_AFFECTED: String = "1.11.0-1.11.4"

  private const val AFFECTED_MAJOR = 1
  private const val AFFECTED_MINOR = 11

  @Volatile private var advised = false

  /**
   * Hook for the reload path, called with a composition's live `Composer`. Emits at most one advisory
   * per process and is cheap to call on every reload. A null [composer] does not latch, since a later
   * reload may still identify the composer.
   */
  public fun noteComposer(composer: Any?) {
    if (advised) return
    val composerClass = composer?.javaClass ?: return
    synchronized(this) {
      if (advised) return
      advised = true
      if (!isLinkComposer(composerClass.name)) return
      // The classloader that loaded LinkComposer is the one that loaded the Compose runtime this
      // process actually runs, independent of any declared dependency.
      val version = readVersion(composerClass.classLoader)
      advisoryFor(version)?.let { HotLog.w(TAG, it) }
    }
  }

  /** True for `androidx.compose.runtime.LinkComposer`, the link-buffer composer. */
  public fun isLinkComposer(composerClassName: String): Boolean =
    composerClassName.substringAfterLast('.') == "LinkComposer"

  /**
   * Version of the Compose runtime loaded by [classLoader], or null when it cannot be determined.
   * Null means "unknown" and must never be treated as "affected".
   */
  public fun readVersion(classLoader: ClassLoader?): String? {
    return try {
      classLoader?.getResourceAsStream(VERSION_RESOURCE)
        ?.use { it.readBytes().toString(Charsets.UTF_8) }
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
    } catch (_: Throwable) {
      null
    }
  }

  /**
   * True for every release on the affected 1.11.x line. Unparseable input is false: no advisory on a
   * version that could not be read.
   */
  public fun hasLinkComposerNodeIndexDefect(version: String): Boolean {
    val core = version.trim().substringBefore('-').substringBefore('+')
    val parts = core.split('.')
    if (parts.size < 3) return false
    val major = parts[0].toIntOrNull() ?: return false
    val minor = parts[1].toIntOrNull() ?: return false
    parts[2].toIntOrNull() ?: return false
    return major == AFFECTED_MAJOR && minor == AFFECTED_MINOR
  }

  /**
   * The advisory text for a link-buffer app on [version], or null for an unknown version or one off
   * the affected line. Pure, so the contract is testable without a live composition.
   */
  public fun advisoryFor(version: String?): String? {
    if (version == null || !hasLinkComposerNodeIndexDefect(version)) return null
    return "compose-runtime $version runs the link-buffer composer " +
      "(ComposeRuntimeFlags.isLinkBufferComposerEnabled = true), which carries a known upstream " +
      "node-index defect on the reload path: LinkComposer.kt:2158 restores the parent nodeIndex " +
      "with the exited group's *child* node count instead of 1 for a node group (its own " +
      "siblings at :2099 and :2171 encode the +1 invariant correctly). A structural hot reload " +
      "can therefore compute a node insert index one past the end and surface as " +
      "IndexOutOfBoundsException in LayoutNode.insertAt via UiApplier.insertBottomUp. " +
      "Verified by disassembly on compose-runtime $VERIFIED_AFFECTED, and the fix first ships in " +
      "$FIXED_IN_VERSION, so the whole 1.11.x line is affected unless your build cherry-picked " +
      "it. HotSwan keeps reloading normally — to clear this, upgrade compose-runtime to " +
      "$FIXED_IN_VERSION or later, or leave isLinkBufferComposerEnabled at its upstream default " +
      "(false) to use the gap buffer."
  }
}
