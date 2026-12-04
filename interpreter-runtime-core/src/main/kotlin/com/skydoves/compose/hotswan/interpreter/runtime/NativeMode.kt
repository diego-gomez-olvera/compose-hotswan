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
 * Global switch for the optional native interpreter (`libhotswan_interp.so`). Off by default.
 *
 * Set with `-Dhotswan.native=off|shadow`, the `HOTSWAN_NATIVE` environment variable, or
 * `adb shell setprop debug.hotswan.native shadow` on Android.
 *
 *   - [OFF]: the Kotlin [StackInterpreter] is authoritative and the library is never loaded.
 *   - [SHADOW]: Kotlin and native both run the method and are compared through [InterpreterTrace];
 *     the Kotlin result wins. A diagnostic mode for parity checks.
 *   - [FULL]: native is authoritative; Kotlin runs only when decoding fails. Reachable only through
 *     [overrideForTest]: the native interpreter does not load method arguments yet, so letting a
 *     property select it would return wrong values for every method with parameters.
 *
 * Read once at class init into [current]. Tests switch modes with [overrideForTest]; production
 * never writes it.
 */
internal object NativeMode {

  private const val TAG = "HotSwanV2"

  enum class Mode { OFF, SHADOW, FULL }

  /** Read once at class init from the system property, environment or Android system property. */
  @JvmField val initial: Mode = computeInitial()

  /** Live mode, [initial] unless a test overrides it. A volatile read on the hot path. */
  @Volatile @JvmField
  var current: Mode = initial

  /** Whether the native path is reachable at all (not [Mode.OFF]). */
  @JvmStatic
  fun isEnabled(): Boolean = current != Mode.OFF

  @JvmStatic
  fun isShadow(): Boolean = current == Mode.SHADOW

  @JvmStatic
  fun isFull(): Boolean = current == Mode.FULL

  /**
   * Test-only override; production code must not call it. Tests that set it restore [initial]
   * afterwards.
   */
  @JvmStatic
  fun overrideForTest(mode: Mode) {
    current = mode
  }

  /** Test-only: restore to the value read at class init. */
  @JvmStatic
  fun resetForTest() {
    current = initial
  }

  private fun computeInitial(): Mode {
    val raw = System.getProperty("hotswan.native")
      ?: System.getenv("HOTSWAN_NATIVE")
      ?: readAndroidSysProp()
      ?: "off"
    return when (val value = raw.lowercase().trim()) {
      "shadow" -> Mode.SHADOW
      "off", "" -> Mode.OFF
      else -> {
        HotLog.w(TAG, "hotswan.native=$value is not supported (use off or shadow); the native interpreter stays off")
        Mode.OFF
      }
    }
  }

  /**
   * Reads the `debug.hotswan.native` Android system property via reflection; null on a non-Android
   * JVM or when unset.
   */
  private fun readAndroidSysProp(): String? = try {
    val cls = Class.forName("android.os.SystemProperties")
    val m = cls.getMethod("get", String::class.java, String::class.java)
    val v = m.invoke(null, "debug.hotswan.native", "") as? String
    v?.takeIf { it.isNotEmpty() }
  } catch (_: Throwable) {
    null
  }
}
