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
package com.skydoves.compose.hotswan.testbench.socket

import java.io.File
import java.io.OutputStream
import java.net.URLClassLoader

/**
 * Drives the shipped pusher (`HotReloadTask.Companion` in `:interpreter-compiler-gradle`) from a test JVM without
 * re-implementing any byte of the wire format: the size pass, `writeReloadRequestFrame` (`[0x11][size:4 BE][json]`),
 * `sendAndReceive`, and the reply regexes. The server decodes with `:protocol`'s `Protocol` while the pusher hand-rolls
 * its JSON, so only this joins the two real halves. `push()`'s other steps (identity probe, filters) are not
 * driven.
 *
 * Loaded parent-first from `-Dhotswan.testbench.pusherClasspath` so `kotlin.jvm.functions.Function1` is shared; the
 * cost is running against this build's stdlib rather than the consumer floor.
 */
public object RealPusher {

  private const val PUSHER_CP_PROPERTY = "hotswan.testbench.pusherClasspath"

  private const val TASK_CLASS = "com.skydoves.compose.hotswan.interpreter.compiler.gradle.HotReloadTask"

  private const val TASK_FILE_CLASS =
    "com.skydoves.compose.hotswan.interpreter.compiler.gradle.HotReloadTaskKt"

  /** The isolated loader over the shipped pusher. Parent-first; see the class KDoc. */
  private val loader: ClassLoader by lazy {
    val raw = System.getProperty(PUSHER_CP_PROPERTY)
    check(!raw.isNullOrBlank()) {
      "-D$PUSHER_CP_PROPERTY was not set. The socket path needs the shipped pusher; see the `hotswanPusher` " +
        "configuration in testbench/build.gradle.kts. Run this through Gradle (`:testbench:test`), " +
        "not from a bare JVM."
    }
    val files = raw.split(File.pathSeparator).filter { it.isNotBlank() }.map { File(it) }
    val missing = files.filterNot { it.exists() }
    check(missing.isEmpty()) { "-D$PUSHER_CP_PROPERTY references missing files: $missing" }
    URLClassLoader(files.map { it.toURI().toURL() }.toTypedArray(), RealPusher::class.java.classLoader)
  }

  /** Constructed directly: reading the static field on the `DefaultTask` subclass would load Gradle's runtime. */
  private val companion: Any by lazy {
    loader.loadClass("$TASK_CLASS\$Companion").getDeclaredConstructor()
      .apply { isAccessible = true }.newInstance()
  }

  private val taskFileClass: Class<*> by lazy { loader.loadClass(TASK_FILE_CLASS) }

  /** One real push over the socket; returns the reply JSON. [interpClasses] maps internal names to Base64 bytes. */
  public fun push(
    host: String,
    port: Int,
    buildId: String,
    compilerPluginVersion: String,
    interpClasses: Map<String, String>,
    changedGroupKeys: List<Int> = emptyList(),
    readTimeoutMs: Int = 10_000,
  ): String {
    val size = invoke(
      "reloadRequestPayloadSize",
      arrayOf(String::class.java, String::class.java, Map::class.java, List::class.java),
      buildId,
      compilerPluginVersion,
      interpClasses,
      changedGroupKeys,
    ) as Long
    val writeFrame: (OutputStream) -> Unit = { out ->
      invoke(
        "writeReloadRequestFrame",
        arrayOf(
          OutputStream::class.java,
          java.lang.Long.TYPE,
          String::class.java,
          String::class.java,
          Map::class.java,
          List::class.java,
        ),
        out,
        size,
        buildId,
        compilerPluginVersion,
        interpClasses,
        changedGroupKeys,
      )
    }
    val reply = invoke(
      "sendAndReceive",
      arrayOf(
        String::class.java,
        Integer.TYPE,
        Integer.TYPE,
        kotlin.jvm.functions.Function1::class.java,
      ),
      host,
      port,
      readTimeoutMs,
      writeFrame,
    ) as ByteArray
    return String(reply, Charsets.UTF_8)
  }

  /**
   * The exact bytes a push writes, captured instead of sent, from the size pass and frame writer (not
   * `buildReloadRequestJson`, which pushes do not use and which needs Gradle on the classpath).
   */
  public fun frameBytes(
    buildId: String,
    compilerPluginVersion: String,
    interpClasses: Map<String, String>,
    changedGroupKeys: List<Int> = emptyList(),
  ): ByteArray {
    val size = requestPayloadSize(buildId, compilerPluginVersion, interpClasses, changedGroupKeys)
    val out = java.io.ByteArrayOutputStream()
    invoke(
      "writeReloadRequestFrame",
      arrayOf(
        OutputStream::class.java,
        java.lang.Long.TYPE,
        String::class.java,
        String::class.java,
        Map::class.java,
        List::class.java,
      ),
      out,
      size,
      buildId,
      compilerPluginVersion,
      interpClasses,
      changedGroupKeys,
    )
    return out.toByteArray()
  }

  /** The byte length the shipped size pass declares for that body. */
  public fun requestPayloadSize(
    buildId: String,
    compilerPluginVersion: String,
    interpClasses: Map<String, String>,
    changedGroupKeys: List<Int> = emptyList(),
  ): Long = invoke(
    "reloadRequestPayloadSize",
    arrayOf(String::class.java, String::class.java, Map::class.java, List::class.java),
    buildId,
    compilerPluginVersion,
    interpClasses,
    changedGroupKeys,
  ) as Long

  // ── The task's own reply parsers: the pusher reads the verdict with these, so this does too ──────

  public fun jsonString(json: String, key: String): String? =
    invoke("extractJsonString", arrayOf(String::class.java, String::class.java), json, key) as String?

  public fun jsonInt(json: String, key: String): Int? =
    (invoke("extractJsonInt", arrayOf(String::class.java, String::class.java), json, key) as String?)
      ?.toIntOrNull()

  @Suppress("UNCHECKED_CAST")
  public fun jsonStringArray(json: String, key: String): List<String> =
    invoke("extractJsonStringArray", arrayOf(String::class.java, String::class.java), json, key)
      as List<String>

  /**
   * The pusher's port choice: the configured port with `useAdb = false`; with `useAdb = true` on loopback, a port clamped
   * into the 8640+ forward band (see `SocketRoundTripTest`).
   */
  public fun hostPortFor(useAdb: Boolean, isLoopback: Boolean, devicePort: Int): Int =
    taskFileClass.getMethod(
      "hostPortFor",
      java.lang.Boolean.TYPE,
      java.lang.Boolean.TYPE,
      Integer.TYPE,
    ).invoke(null, useAdb, isLoopback, devicePort) as Int

  /** The only `adb` command the reload path runs for port discovery; it only ever reads a decimal port. */
  @Suppress("UNCHECKED_CAST")
  public fun devicePortDiscoveryCommand(appId: String, serial: String?): List<String> =
    taskFileClass.getMethod("devicePortDiscoveryCommand", String::class.java, String::class.java)
      .invoke(null, appId, serial) as List<String>

  private fun invoke(name: String, types: Array<Class<*>>, vararg args: Any?): Any? =
    try {
      companion.javaClass.getMethod(name, *types).invoke(companion, *args)
    } catch (e: java.lang.reflect.InvocationTargetException) {
      throw e.cause ?: e
    }
}
