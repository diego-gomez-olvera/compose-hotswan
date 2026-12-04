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
 * Holds the [enabled] flag for slot-state preservation across a structural reload; [restore] is a
 * no-op.
 *
 * Do not overwrite `SaveableHolder.value` reflectively after the recompose: it corrupts
 * `RememberObserver` ordering metadata, and a later `Operation$RemoveGroup` (a lazy item scrolling
 * away, navigation, an `AnimatedContent` transition) then crashes in
 * `SlotTableEditor.visitSlotsInRememberOrder`. [SaveableRegistryInjector] preserves the state
 * through `SaveableStateRegistry.consumeRestored(key)`, the configuration-change restore path.
 */
internal object SlotTableWriteBack {

  /**
   * Read once. On by default; gates [SaveableRegistryInjector], which preserves `LazyGridState`,
   * `ScrollState`, `PagerState` and other `rememberSaveable` state across a structural reload.
   *
   * To turn it off:
   *  - `-Dhotswan.slotRestore=false` on a JVM;
   *  - `adb shell setprop debug.hotswan.slotRestore false` on Android, then relaunch the app.
   *
   * An unset or empty property keeps the default.
   */
  val enabled: Boolean by lazy {
    val sysProp = System.getProperty("hotswan.slotRestore")
    if (sysProp != null) return@lazy sysProp.equals("true", ignoreCase = true)
    val androidProp = runCatching {
      val m = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
      m.invoke(null, "debug.hotswan.slotRestore") as? String
    }.getOrNull()
    if (!androidProp.isNullOrEmpty()) return@lazy androidProp.equals("true", ignoreCase = true)
    true // default on
  }

  /**
   * No-op that returns 0 (see the class KDoc for why nothing is written here). Kept because
   * [SlotPreservation.restoreSnapshot] calls it.
   */
  @Suppress("UNUSED_PARAMETER")
  fun restore(
    classLoader: ClassLoader,
    before: SlotPreservation.Snapshot,
    after: SlotPreservation.Snapshot,
    changedCacheOrdinalsByKey: Map<Any, Set<Int>>,
    empty: Any?,
  ): Int = 0
}
