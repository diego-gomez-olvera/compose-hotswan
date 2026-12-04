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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.currentComposer

/**
 * The saved-state key of a user `rememberSaveable` typed by the pre-Compose pass
 * (`RememberSaveableTypedStateTransformer`), in the shape [TypedStateKey] defines: the hash of the group it
 * is read in, the state's [slot] (the hash of the local the call initializes, or of its place among the
 * unnamed calls of its function) and its type's fingerprint [fp]. An entry saved, restored or carried across
 * a reload under another type is never found, so a state whose type an edit changed starts from its
 * initializer instead of being cast, and a state inserted above another does not take its value.
 *
 * `@ReadOnlyComposable` and left unwrapped by the call-site key pass: it has no group of its own, so it
 * reads the hash of the group the `rememberSaveable` sits in. Null with [TypedSaveableSwitch] off, in which
 * case `rememberSaveable` keys by its position.
 */
@Composable
@ReadOnlyComposable
// `compoundKeyHash` exists on every Compose an app may bring; the Long `compositeKeyHashCode` does not.
@OptIn(InternalComposeApi::class)
@Suppress("DEPRECATION")
public fun hotswanStateKey(slot: Int, fp: Int): String? {
  if (!TypedSaveableSwitch.on) return null
  val key = TypedStateKey.of(currentComposer.compoundKeyHash, slot, fp)
  if (TypedSaveableSwitch.logKeys) HotLog.i("HotSwanV2", "typed state key: slot ${slot.toString(36)} -> $key")
  return key
}

/**
 * The state type's fingerprint as one more `rememberSaveable` input ([hotswanStateKey]): a holder whose inputs moved
 * re-initializes, so an edit that changed the type replaces the state instead of handing the new code the old one. A
 * constant with [TypedSaveableSwitch] off.
 */
public fun hotswanStateInput(fp: Int): Any = if (TypedSaveableSwitch.on) fp else 0

/**
 * `adb shell setprop debug.hotswan.typedSaveable false`, then restart the app: the typed calls key by
 * position and take a constant input, for comparison against typed state. Read once, on first use, and
 * logged.
 */
internal object TypedSaveableSwitch {
  val on: Boolean by lazy {
    val v = runCatching {
      val systemProperties = Class.forName("android.os.SystemProperties")
      val get = systemProperties.getMethod("get", String::class.java, String::class.java)
      (get.invoke(null, "debug.hotswan.typedSaveable", "true") as? String)?.lowercase() ?: "true"
    }.getOrDefault(System.getProperty("hotswan.typedSaveable", "true"))
    (v !in setOf("false", "0", "off", "no")).also { HotLog.i("HotSwanV2", "typed rememberSaveable state: ${if (it) "on" else "off"}") }
  }

  /**
   * `adb shell setprop debug.hotswan.typedKeyLog true`, then restart the app: every typed key is logged as it is
   * computed, so a carried value that was not found can be traced to the key that moved. Off by default.
   */
  val logKeys: Boolean by lazy {
    runCatching {
      val systemProperties = Class.forName("android.os.SystemProperties")
      val get = systemProperties.getMethod("get", String::class.java, String::class.java)
      (get.invoke(null, "debug.hotswan.typedKeyLog", "false") as? String)?.lowercase() == "true"
    }.getOrDefault(System.getProperty("hotswan.typedKeyLog", "false") == "true")
  }
}
