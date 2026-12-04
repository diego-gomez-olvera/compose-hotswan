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

/**
 * Plugin-local mirror of [com.skydoves.compose.hotswan.protocol.Messages.InspectorTreeNode].
 * Kept separate because the plugin module does not depend on the `:protocol` module
 * (which requires kotlinx.serialization).
 */
data class InspectorTreeNode(
  val groupIndex: Int,
  val key: Int,
  val parentIndex: Int,
  val size: Int,
  val sourceInfo: String = "",
  val name: String = "",
  /**
   * Always `false`: `InspectorService.appendJson` writes `"recomposed":false` on every node, because
   * Compose exposes no per-group execution counter through `CompositionData`. Kept only because it is on
   * the wire in `Messages.InspectorTreeNode`.
   *
   * Do not build UI on this. The Inspector's recompose signal is [CompositionSnapshotDiff.diff], computed
   * IDE-side from two successive snapshots. The HTTP bridge does not publish this field either.
   */
  val recomposed: Boolean = false,
)

/**
 * Plugin-local mirror of [com.skydoves.compose.hotswan.protocol.Messages.InspectorData].
 */
data class InspectorData(
  val compositionCount: Int,
  val totalGroups: Int,
  val nodes: List<InspectorTreeNode>,
  val timestamp: Long = System.currentTimeMillis(),
)
