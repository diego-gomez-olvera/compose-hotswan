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

import java.io.InputStream

private const val TAG = "HotSwanV2Desktop"

/**
 * Desktop [ClassBytesSource]: reads the interpreter baseline from classpath resources. The desktop
 * packaging task ships each baseline `.class` under `[BaselineClassNaming.CLASSES_DIR]/` (like the
 * Android APK's `assets/hotswan-v2/classes/`), plus a plain-text
 * [BaselineClassNaming.INDEX_RESOURCE_PATH] index per instrumented module.
 *
 * [loadOne] is a direct `getResourceAsStream`, but resources inside a jar cannot be listed, so
 * [listNames] and [loadAll] use the union of every module's index (the same for an exploded
 * resources directory under `./gradlew run` and for a packaged jar). A missing index means an empty
 * baseline (the runtime is present but nothing was instrumented), never a throw.
 *
 * Pure JVM, used by `installInterpreterBaselineDesktop`.
 */
public class ClasspathBytesSource(
  private val classLoader: ClassLoader,
) : ClassBytesSource {

  /**
   * The union of every `hotswan-v2/classes.index` on the classpath.
   *
   * Uses `getResources`, not `getResourceAsStream`: a multi-module app has one index per instrumented
   * module, and the first match alone would register one module's classes and let
   * `tryDesktopSelfBootstrap`'s emptiness check depend on the wrong module. Class bytes stay a
   * first-match lookup ([loadOne]) because baseline files are named by FQN, which is unique. A loader
   * that overrides only `getResourceAsStream` yields no `getResources` matches, so the single-stream
   * read remains as a fallback.
   *
   * Never silently partial:
   *  1. Each unreadable index is logged with its URL; otherwise that module's baseline would vanish
   *     without a trace and it would never hot-reload.
   *  2. The enumeration itself is guarded, so this cannot throw (callers include the
   *     `Interpreter.dispatch` self-bootstrap path).
   *  3. The fallback runs when the union is incomplete, not only when it is empty.
   *
   * A duplicate FQN across modules is enumerated once and loaded from whichever jar comes first, the
   * same first-match rule the JVM's own class loader applies.
   */
  override fun listNames(): Set<String> {
    val names = HashSet<String>()
    var incomplete = false
    val urls = runCatching { classLoader.getResources(BaselineClassNaming.INDEX_RESOURCE_PATH) }
      .onFailure {
        incomplete = true
        HotLog.w(TAG, "could not enumerate ${BaselineClassNaming.INDEX_RESOURCE_PATH} on the classpath", it)
      }
      .getOrNull()
    if (urls != null) {
      while (true) {
        // `null` ends the walk both when there are no more elements and when the enumeration threw;
        // the latter is reported as an incomplete union.
        val url = runCatching { if (urls.hasMoreElements()) urls.nextElement() else null }
          .onFailure {
            incomplete = true
            HotLog.w(TAG, "baseline index enumeration failed mid-walk; the union may be partial", it)
          }
          .getOrNull() ?: break
        runCatching { url.openStream().use { readIndexInto(it, names) } }
          .onFailure {
            incomplete = true
            HotLog.w(
              TAG,
              "unreadable baseline index $url — that module's baseline classes will be MISSING from " +
                "the desktop interpreter (they cannot hot-reload); rebuild/repackage that module",
              it,
            )
          }
      }
    }
    if (names.isEmpty() || incomplete) {
      // Both when nothing was enumerated (a `getResourceAsStream`-only loader) and when something
      // is known to be lost.
      runCatching {
        classLoader.getResourceAsStream(BaselineClassNaming.INDEX_RESOURCE_PATH)
          ?.use { readIndexInto(it, names) }
      }
    }
    return names
  }

  /** Parses one index stream: one JVM internal name per line, blank lines ignored. */
  private fun readIndexInto(stream: InputStream, into: MutableSet<String>) {
    stream.bufferedReader(Charsets.UTF_8).use { reader ->
      reader.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .forEach { into += it }
    }
  }

  override fun loadOne(internalName: String): ByteArray? {
    val path = BaselineClassNaming.CLASSES_DIR + "/" +
      BaselineClassNaming.internalNameToFileName(internalName)
    return classLoader.getResourceAsStream(path)?.use { it.readBytes() }
  }

  override fun loadAll(): List<ByteArray> = listNames().mapNotNull { loadOne(it) }
}
