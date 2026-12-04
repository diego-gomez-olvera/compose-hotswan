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
@file:OptIn(ExperimentalForeignApi::class)

package com.skydoves.compose.hotswan.ios

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUserDomainMask

// The container presence marker anchors the host-container file protocol: `<marker>` (a container
// is hosting), `<marker>.ack` (framework verdict) and `<marker>.delta.ack` (delta verdict). All
// paths derive from it so they cannot drift apart.

/** File name (not path) of the reload-container presence marker. See [hotSwanContainerMarkerPath]. */
const val HOTSWAN_CONTAINER_MARKER_NAME: String = "hotswan_v2_container"

/**
 * Path of the reload-container presence marker. [HotSwanReloadContainerViewController] writes it
 * once from `viewDidLoad` and the cold-launch reset deletes it, so its presence means a container
 * is hosting this process. The host checks it so a delivery to an app without a container is
 * reported instead of silently ignored. Falls back to the temporary directory if `Documents` is
 * unavailable.
 *
 * Write-once rather than a heartbeat, which would go stale whenever the app is backgrounded.
 */
@OptIn(ExperimentalForeignApi::class)
fun hotSwanContainerMarkerPath(): String? {
    val docs = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true)
        .firstOrNull() as? String
    return (docs ?: NSTemporaryDirectory().trimEnd('/')) + "/" + HOTSWAN_CONTAINER_MARKER_NAME
}
