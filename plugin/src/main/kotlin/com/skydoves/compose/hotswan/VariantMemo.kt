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
package com.skydoves.compose.hotswan

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.project.Project
import java.util.concurrent.ConcurrentHashMap

/**
 * The `hotReload<Variant>` suffix HotSwan learned by asking the running app, remembered across IDE
 * restarts.
 *
 * The IDE guesses the variant by text-scanning `app/build.gradle.kts` for `productFlavors {}`
 * (`resolveHotReloadTaskSuffix`). Flavors declared in a convention plugin (`build-logic` layouts) are
 * invisible to the scan, so the first reload asks Gradle for an ambiguous `:app:hotReloadDebug` and only
 * fails after a full configuration phase on a cold daemon. The correct suffix is then recovered by probing
 * the running app; this store keeps it so the next IDE session does not pay that failure again.
 *
 * Because process exit no longer invalidates the answer, two mechanisms replace it:
 *
 * 1. Self-healing: [hotReloadTaskMissingInOutput] recognises Gradle refusing the remembered task path,
 *    and the entry is dropped, so a flavor rename costs one failed reload. It keys only on task-not-found,
 *    because a compile error also yields `ok=false, reloadedCount=null`.
 * 2. Visibility: a reload that uses a remembered variant announces it once per session and names the
 *    override.
 *
 * A non-blank `Settings → Build Variant` bypasses the memo entirely at the read site.
 *
 * Known gap: switching which flavor you run (demo → prod) leaves the memo naming a task that still
 * exists, so self-healing never fires. The runtime's wrong-app guard accepts any application ID of any
 * variant (`HotReloadTask.mismatchedAppIdentity`), so an edit in a prod-only source set can silently not
 * land. The once-per-session notice is the mitigation; comparing the running app's `applicationId` to
 * the one the memo was learned from would close it.
 *
 * The map has no assumptions about how a suffix was learned, so a pre-Gradle probe can write to it too.
 *
 * Stored in `WORKSPACE_FILE` like [HotSwanSettings]: it is a machine-local fact about how this developer
 * runs the app and must not be committed. Kept out of [HotSwanSettings] so inferred values and user
 * settings do not share a bag (see `PersistedSettingsHaveReadersTest`).
 */
@Service(Service.Level.PROJECT)
@State(
  name = "ComposeHotSwanVariantMemo",
  storages = [Storage(StoragePathMacros.WORKSPACE_FILE)],
)
class VariantMemoStore : PersistentStateComponent<VariantMemoStore> {

  /**
   * Gradle module path (`":app"`) → the disambiguated `hotReload` suffix (`"DemoDebug"`).
   *
   * A [ConcurrentHashMap] because the reload coroutine, the manual action's background task and the HTTP
   * bridge all read it. [loadState] copies the contents so the blank-entry filter can run and no
   * deserialized bean shares the map. Unbounded on purpose: keys are the app modules of one project.
   */
  var learnedVariants: MutableMap<String, String> = ConcurrentHashMap()

  /**
   * Returns a snapshot rather than `this`, unlike [HotSwanSettings].
   *
   * xmlb's `MapBinding` snapshots the key array and then calls `get(key)` per key. A concurrent `remove`
   * between the two makes `get` return null and writes `<entry key=":app" />`; on the next project open
   * `deserializeMap` puts a null value into the `ConcurrentHashMap`, which throws. A private copy closes
   * that window. [HotSwanSettings] can return `this` only because all its fields are immutable scalars.
   *
   * `LinkedHashMap` keeps the emitted order stable so `workspace.xml` does not churn between saves.
   */
  override fun getState(): VariantMemoStore =
    VariantMemoStore().also { snapshot -> snapshot.learnedVariants = LinkedHashMap(learnedVariants) }

  override fun loadState(state: VariantMemoStore) {
    val loaded = ConcurrentHashMap<String, String>()
    // A hand-edited workspace.xml can hold blank entries, and a blank suffix would build the
    // nonexistent task `:app:hotReload` on every save.
    state.learnedVariants.forEach { (module, suffix) ->
      if (module.isNotBlank() && suffix.isNotBlank()) loaded[module] = suffix
    }
    learnedVariants = loaded
  }

  companion object {
    fun getInstance(project: Project): VariantMemoStore =
      project.getService(VariantMemoStore::class.java)
  }
}

/**
 * Whether Gradle refused the exact `hotReload` task path a remembered variant produced. Keyed on the
 * exact module and task so an unrelated module's missing task cannot forget this module's variant:
 *
 * ```
 * Cannot locate tasks that match ':app:hotReloadDemoDebug' as task
 * 'hotReloadDemoDebug' not found in project ':app'.
 * ```
 *
 * Matches the `not found in project` tail only, never the `Cannot locate tasks that match` head: Gradle
 * prints that head for the ambiguous case too (`... as task 'hotReloadDebug' is ambiguous in project
 * ':app'`) and for a missing project. [iosArm64TaskNotFoundInOutput] accepts the head only because its
 * task names are never ambiguous; do not copy that shape here.
 *
 * It must not match a compile error or an ambiguous task name, which also produce
 * `ok=false, reloadedCount=null`: forgetting a correct memo on every typo would re-pay the slow ambiguous
 * round trip on the next save, and ambiguity is the recovery path's own input.
 */
internal fun hotReloadTaskMissingInOutput(output: String, modulePath: String, suffix: String): Boolean {
  if (modulePath.isBlank() || suffix.isBlank()) return false
  val task = Regex.escape("hotReload$suffix")
  val module = Regex.escape(modulePath)
  return Regex("[Tt]ask '$task' not found in project '$module'").containsMatchIn(output)
}

/**
 * The line a reload prints the first time in a session that it builds a remembered task name rather
 * than one derived from the build script.
 *
 * A remembered variant is invisible in the build script, so if the developer has since switched flavors
 * the only symptom would be a reload that does not land. Naming the memo and the field that overrides it
 * makes that visible. It does not claim when the variant was learned: `recoverFromAmbiguousVariant` can
 * write the memo mid-session, right before the first read.
 *
 * Pure so the wording is pinned: it names the module, the task and the override, and must not read as a
 * failure ([classifyLogColor] paints `\b(failed|error)\b` red).
 */
internal fun rememberedVariantNotice(modulePath: String, suffix: String): String =
  "variant: using remembered 'hotReload$suffix' for $modulePath — detected from the running app, not " +
    "from the build script. Override in Settings → Tools → Compose HotSwan → Build Variant."

/**
 * The line a reload prints the first time in a session that its task name came from the pre-Gradle
 * probe ([resolveVariantFromDeviceAndDisk]) rather than from the build script.
 *
 * Separate from [rememberedVariantNotice] because the probe may have read a build-outputs listing rather
 * than observed the running app, and the line must not claim a source it did not use. Names the module,
 * the task, both sources and the override, and must not read as a failure ([classifyLogColor] paints
 * `\b(failed|error)\b` red).
 */
internal fun probedVariantNotice(modulePath: String, suffix: String): String =
  "variant: using 'hotReload$suffix' for $modulePath — resolved before Gradle ran, from the app on the " +
    "device and this module's build/outputs listing, not from the build script. Override in " +
    "Settings → Tools → Compose HotSwan → Build Variant."

/** The line that says the memo has just been forgotten; the user only needs to save again. */
internal fun forgottenVariantNotice(modulePath: String, suffix: String): String =
  "variant: '$modulePath:hotReload$suffix' no longer exists in this build — forgetting the remembered " +
    "variant. Save again and HotSwan will re-detect it from the running app."
