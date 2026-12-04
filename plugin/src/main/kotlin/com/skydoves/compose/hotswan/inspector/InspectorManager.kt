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
package com.skydoves.compose.hotswan.inspector

import java.util.concurrent.CopyOnWriteArrayList

class InspectorManager {
  private val listeners = CopyOnWriteArrayList<InspectorListener>()

  @Volatile
  var isActive: Boolean = false
    private set

  @Volatile
  var latestData: InspectorData? = null
    private set

  /** Last changed file names (without path), set by HotSwanService after reload. */
  @Volatile
  var lastChangedFileNames: List<String> = emptyList()

  /** Whether the last reload was a full rebuild (not hot reload). */
  @Volatile
  var lastReloadWasFullRebuild: Boolean = false

  /** Reason for the last full rebuild. */
  @Volatile
  var lastFullRebuildReason: String = ""

  fun startInspecting() {
    isActive = true
    listeners.forEach { it.onActiveChanged(true) }
  }

  fun stopInspecting() {
    isActive = false
    listeners.forEach { it.onActiveChanged(false) }
  }

  fun updateTree(data: InspectorData) {
    latestData = data
    listeners.forEach { it.onTreeUpdated(data) }
  }

  fun addListener(listener: InspectorListener) {
    listeners.add(listener)
  }

  fun removeListener(listener: InspectorListener) {
    listeners.remove(listener)
  }
}
