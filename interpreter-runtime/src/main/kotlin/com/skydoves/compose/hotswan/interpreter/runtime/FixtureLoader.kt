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
 * Reads `.class` bytes from the app's own `assets/hotswan-v2-fixtures/` via its AssetManager, for
 * [setContentInterpreted]. The AAR ships no fixtures, so an app using this path packages its own.
 *
 * A static helper; parsing into `InterpretedClass` and registering with `ClassTable` happen in
 * `HotSwanRoot`.
 */
internal object FixtureLoader {
  private const val FIXTURE_DIR = "hotswan-v2-fixtures"

  /**
   * Reads `<FIXTURE_DIR>/<assetName>` from the assets folder and returns its full bytes.
   * Throws `java.io.FileNotFoundException` if the asset is missing: the calling app did not
   * package that fixture under `assets/hotswan-v2-fixtures/`.
   */
  fun readFixtureBytes(assets: AssetManager, assetName: String): ByteArray =
    assets.open("$FIXTURE_DIR/$assetName").use { it.readBytes() }
}
