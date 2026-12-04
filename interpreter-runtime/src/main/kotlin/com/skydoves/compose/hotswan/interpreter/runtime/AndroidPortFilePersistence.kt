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

import java.io.File

/**
 * Android [PortFilePersistence]: writes the bound port (decimal ASCII) to `<filesDir>/[PORT_FILE_NAME]` so
 * the IDE's `hotReload<Variant>` task can `adb run-as <pkg> cat files/hotswan_v2_port` and forward to this
 * app's port. Written atomically (temp file + `renameTo`), falling back to a direct write because
 * `renameTo` can fail on some filesystems or, on old Android, when the target exists.
 */
internal class AndroidPortFilePersistence(
  private val context: android.content.Context,
) : PortFilePersistence {

  override fun writePort(port: Int): Boolean {
    val dir = context.filesDir ?: return false
    return try {
      val target = File(dir, PORT_FILE_NAME)
      val tmp = File(dir, "$PORT_FILE_NAME.tmp")
      tmp.writeText(port.toString())
      if (!tmp.renameTo(target)) {
        target.writeText(port.toString())
        tmp.delete()
      }
      true
    } catch (e: Exception) {
      HotLog.w(TAG, "failed to write port file files/$PORT_FILE_NAME: ${e.message}")
      false
    }
  }

  override fun deletePort() {
    val dir = context.filesDir ?: return
    runCatching { File(dir, PORT_FILE_NAME).delete() }
  }

  internal companion object {
    private const val TAG = "HotSwanV2"

    /** File under `<filesDir>` holding the negotiated port (decimal ASCII). */
    const val PORT_FILE_NAME: String = "hotswan_v2_port"
  }
}
