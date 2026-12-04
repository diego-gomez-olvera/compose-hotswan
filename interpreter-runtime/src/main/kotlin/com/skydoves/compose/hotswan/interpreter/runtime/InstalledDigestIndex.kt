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

import android.content.res.AssetManager

/**
 * The APK's install-time digests of the verbatim user classes: `PackageInterpAssetsTask` writes one
 * `<module>-<compilation>.sha256` per module under [DIGESTS_DIR], with a line `internalName sha256` per
 * class. Those classes run from the DEX and ship no baseline bytes, so this is the only evidence that lets
 * the server answer "already held" for an unedited one (`ClassTable.heldOrInstalledDigest`).
 */
internal object InstalledDigestIndex {
  /** Must match `PackageInterpAssetsTask.INSTALLED_DIGESTS_DIR`. */
  const val DIGESTS_DIR: String = "hotswan-v2/installed-digests"

  /** Must match `PackageInterpAssetsTask.INSTALLED_DIGESTS_SUFFIX`. */
  const val SUFFIX: String = ".sha256"

  /** Must match `PackageInterpAssetsTask.INSTALLED_CODE_DIGESTS_SUFFIX`. */
  const val CODE_SUFFIX: String = ".code"

  private const val TAG = "HotSwanV2"

  /**
   * A lookup that reads the index on first use (the first held-class query, on a connection thread), never
   * during app start. Switch: `adb shell setprop debug.hotswan.installDigests false`, then restart the app;
   * the lookup then answers nothing and every such class is pushed in full.
   */
  fun probe(assets: AssetManager): (String) -> String? {
    val index by lazy { if (isEnabled()) load(assets, SUFFIX) else emptyMap() }
    return { internalName -> index[internalName] }
  }

  /**
   * The same lookup over the code digests (`com.skydoves.compose.hotswan.protocol.ClassCodeDigest`, which
   * leaves out debug information), so a class that differs from the installed one only in line numbers
   * counts as held. Switch: `adb shell setprop debug.hotswan.codeDigests false`, then restart the app.
   */
  fun codeProbe(assets: AssetManager): (String) -> String? {
    val index by lazy {
      if (isEnabled() && isEnabled("debug.hotswan.codeDigests", "hotswan.codeDigests")) {
        load(assets, CODE_SUFFIX)
      } else {
        // Logged so a disabled switch can be told apart from an APK that carries no code digests.
        HotLog.i(TAG, "installed code digests: off (debug.hotswan.codeDigests / debug.hotswan.installDigests)")
        emptyMap()
      }
    }
    return { internalName -> index[internalName] }
  }

  private fun load(assets: AssetManager, suffix: String): Map<String, String> {
    val files = runCatching { assets.list(DIGESTS_DIR) }.getOrNull().orEmpty().filter { it.endsWith(suffix) }
    val out = HashMap<String, String>()
    for (file in files) {
      runCatching { assets.open("$DIGESTS_DIR/$file").bufferedReader().use { parseInto(it.readText(), out) } }
        .onFailure { HotLog.w(TAG, "installed digests: could not read $file: ${it.message}") }
    }
    HotLog.i(TAG, "installed ${if (suffix == CODE_SUFFIX) "code " else ""}digests: ${out.size} class(es) from ${files.size} index file(s)")
    return out
  }

  /** One `internalName sha256` per line; a line of any other shape is skipped, never guessed at. */
  internal fun parseInto(text: String, out: MutableMap<String, String>) {
    for (line in text.lineSequence()) {
      val space = line.indexOf(' ')
      if (space <= 0) continue
      val digest = line.substring(space + 1).trim()
      if (digest.length != SHA256_HEX_LENGTH) continue
      out[line.substring(0, space)] = digest
    }
  }

  private const val SHA256_HEX_LENGTH = 64

  private fun isEnabled(
    sysProp: String = "debug.hotswan.installDigests",
    jvmProp: String = "hotswan.installDigests",
  ): Boolean {
    val v = runCatching {
      val systemProperties = Class.forName("android.os.SystemProperties")
      val getMethod = systemProperties.getMethod("get", String::class.java, String::class.java)
      (getMethod.invoke(null, sysProp, "true") as? String)?.lowercase() ?: "true"
    }.getOrDefault(System.getProperty(jvmProp, "true"))
    return v !in setOf("false", "0", "off", "no")
  }
}
