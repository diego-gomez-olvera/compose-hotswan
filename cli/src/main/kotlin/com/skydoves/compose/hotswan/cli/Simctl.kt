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
package com.skydoves.compose.hotswan.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

internal data class Simulator(val udid: String, val name: String, val runtime: String)

/** `xcrun simctl`, for the iOS simulator target. Every call is a no-op off macOS. */
internal object Simctl {

  fun bootedSimulators(): List<Simulator> {
    if (!Platform.isMac) return emptyList()
    val result = Proc.run(listOf("xcrun", "simctl", "list", "devices", "booted", "-j"), 15_000)
    if (!result.ok) return emptyList()
    return parseBooted(result.text)
  }

  internal fun parseBooted(json: String): List<Simulator> = runCatching {
    val devices = Json.parseToJsonElement(json).jsonObject["devices"]?.jsonObject ?: return emptyList()
    devices.flatMap { (runtime, list) ->
      (list as? JsonArray).orEmpty().mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        if (o["state"]?.jsonPrimitive?.contentOrNull != "Booted") return@mapNotNull null
        Simulator(
          udid = o["udid"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
          name = o["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
          runtime = runtime.substringAfterLast('.').replace('-', ' '),
        )
      }
    }
  }.getOrDefault(emptyList())

  fun screenshot(udid: String, file: File): ProcResult {
    file.parentFile?.mkdirs()
    return Proc.run(listOf("xcrun", "simctl", "io", udid, "screenshot", "--type=png", file.absolutePath), 20_000)
  }

  /** The app's data container, where the iOS runtime writes `Documents/hotswan_v2_port`. */
  fun dataContainer(udid: String, bundleId: String): File? {
    val result = Proc.run(listOf("xcrun", "simctl", "get_app_container", udid, bundleId, "data"), 10_000)
    return result.text.trim().takeIf { result.ok && it.isNotEmpty() }?.let { File(it) }
  }

  fun hotswanPort(udid: String, bundleId: String): Int? =
    dataContainer(udid, bundleId)?.let { File(it, "Documents/hotswan_v2_port") }
      ?.takeIf { it.isFile }
      ?.readText()?.trim()?.toIntOrNull()

  fun launch(udid: String, bundleId: String): ProcResult =
    Proc.run(listOf("xcrun", "simctl", "launch", "--terminate-running-process", udid, bundleId), 30_000)
}
