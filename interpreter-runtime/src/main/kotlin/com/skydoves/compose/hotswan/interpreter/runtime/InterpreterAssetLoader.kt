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
 * Reads the compiler-emitted baseline `.class` bytes shipped at `assets/[CLASSES_DIR]/`. The
 * `package<Variant>InterpAssets` task writes one file per class (the `_INTERP` siblings renamed back, plus the
 * original coroutine-impl classes), named by dotted FQN + `BaselineClassNaming.BYTES_SUFFIX`, so one
 * non-recursive listing finds them all. The file name is cosmetic; registration keys on the constant pool.
 */
internal object InterpreterAssetLoader {

  /** Asset sub-directory the `package<Variant>InterpAssets` task writes into. */
  const val CLASSES_DIR: String = BaselineClassNaming.CLASSES_DIR

  /** Reads every baseline entry; empty when the directory is absent (no module enabled the rewrite). */
  fun loadAll(assets: AssetManager): List<ByteArray> {
    val names = assets.list(CLASSES_DIR) ?: return emptyList()
    return names
      .filter { BaselineClassNaming.isEntryFileName(it) }
      .map { name -> assets.open("$CLASSES_DIR/$name").use { it.readBytes() } }
  }

  /** Reads one entry by JVM internal name, or null if absent; used to register a class the first time the app needs it. */
  fun loadOne(assets: AssetManager, internalName: String): ByteArray? {
    val path = "$CLASSES_DIR/" + BaselineClassNaming.internalNameToFileName(internalName)
    return try {
      assets.open(path).use { it.readBytes() }
    } catch (_: java.io.FileNotFoundException) {
      null
    }
  }

  /**
   * The internal names present, from the directory listing (cheap on the main thread). Only an entry whose name was
   * shortened for being too long is opened, to read its class name from the bytes.
   */
  fun listNames(assets: AssetManager): Set<String> =
    (assets.list(CLASSES_DIR) ?: emptyArray())
      .asSequence()
      .mapNotNull { name ->
        BaselineClassNaming.internalNameOf(name) {
          runCatching { assets.open("$CLASSES_DIR/$name").use { it.readBytes() } }.getOrNull()
        }
      }
      .toHashSet()
}
