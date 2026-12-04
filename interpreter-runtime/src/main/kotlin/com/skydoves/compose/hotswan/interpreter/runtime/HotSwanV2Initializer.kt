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
@file:OptIn(HotSwanV2PoCApi::class)

package com.skydoves.compose.hotswan.interpreter.runtime

import android.app.Application
import android.content.Context
import androidx.startup.Initializer
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter

/**
 * `androidx.startup` initializer that runs [Application.installInterpreterBaseline] before
 * [Application.onCreate], so applying the Gradle plugin is enough. Calling `installInterpreterBaseline()`
 * yourself as well is harmless (it is idempotent).
 *
 * If it throws, `InitializationProvider` rethrows a `StartupException` at launch. To opt out, declare
 *
 * ```xml
 * <provider
 *     android:name="androidx.startup.InitializationProvider"
 *     android:authorities="${applicationId}.androidx-startup"
 *     tools:node="merge">
 *   <meta-data
 *       android:name="com.skydoves.compose.hotswan.interpreter.runtime.HotSwanV2Initializer"
 *       tools:node="remove" />
 * </provider>
 * ```
 *
 * in the app's manifest and call `installInterpreterBaseline()` from `Application.onCreate`.
 */
public class HotSwanV2Initializer : Initializer<Unit> {

  override fun create(context: Context) {
    // androidx.startup passes a ContextWrapper; the dispatcher is keyed by the Application.
    val application = context.applicationContext as? Application
      ?: error(
        "HotSwanV2Initializer: applicationContext is not an Application (${context.applicationContext::class.java}); " +
          "this should never happen at androidx.startup InitializationProvider time.",
      )

    // Do nothing in a non-debuggable process (a KMP library can leak this provider into a release build,
    // where R8-renamed Compose classes would crash `assertBoundaryApiPresent`).
    if ((application.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0) return

    // Optional NDJSON trace: `adb shell setprop debug.hotswan.trace 1` (and `debug.hotswan.trace.level 3`),
    // written to <filesDir>/hotswan-trace/<sessionId>.ndjson.
    maybeWireTrace(application)

    application.installInterpreterBaseline()
  }

  /**
   * Installs an NDJSON trace writer when tracing is enabled (Android setprop or JVM property). Flushed on
   * every emit, so the file is well-formed up to the last write; read it with
   * `adb shell run-as <package> cat files/hotswan-trace/<sessionId>.ndjson`.
   */
  private fun maybeWireTrace(application: Application) {
    val enabled = readTraceEnabled()
    if (!enabled) return
    val level = readTraceLevel()
    try {
      val dir = File(application.filesDir, "hotswan-trace").apply { mkdirs() }
      val sessionId = System.currentTimeMillis()
      val out = File(dir, "$sessionId.ndjson")
      // `append = false`: a fresh NDJSON file per process.
      val writer = BufferedWriter(FileWriter(out, false), DEFAULT_BUFFER_BYTES)
      InterpreterTrace.installWriter(writer)
      InterpreterTrace.enable(level)
      HotLog.i(
        "HotSwanV2",
        "InterpreterTrace ON — level=$level writing ${out.absolutePath}",
      )
    } catch (t: Throwable) {
      HotLog.w("HotSwanV2", "InterpreterTrace wire-up failed: ${t.message}")
    }
  }

  private fun readTraceEnabled(): Boolean {
    // Android setprop first, JVM property as a fallback (tests).
    readAndroidSysProp("debug.hotswan.trace")?.let { v ->
      val lowered = v.lowercase().trim()
      return lowered == "1" || lowered == "true"
    }
    return System.getProperty("hotswan.trace.enabled") == "true"
  }

  private fun readTraceLevel(): Int {
    val raw = readAndroidSysProp("debug.hotswan.trace.level")
      ?: System.getProperty("hotswan.trace.level")
      ?: "1"
    return raw.trim().toIntOrNull()?.coerceIn(1, 3) ?: 1
  }

  /** Reflection bridge to `android.os.SystemProperties.get(String, String)`. */
  private fun readAndroidSysProp(key: String): String? = try {
    val cls = Class.forName("android.os.SystemProperties")
    val m = cls.getMethod("get", String::class.java, String::class.java)
    (m.invoke(null, key, "") as? String)?.takeIf { it.isNotEmpty() }
  } catch (_: Throwable) {
    null
  }

  private companion object {
    /** 16 KB buffered writer. */
    const val DEFAULT_BUFFER_BYTES: Int = 16 * 1024
  }

  /** No dependencies: runs as early as androidx.startup allows, before Hilt initializes in `onCreate`. */
  override fun dependencies(): List<Class<out Initializer<*>>> = emptyList()
}
