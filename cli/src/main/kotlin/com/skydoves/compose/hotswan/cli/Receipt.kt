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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File

/** One leg of `build/hotswan/reload-receipt.json`, written by the Gradle reload tasks. */
internal data class ReceiptLeg(
  val leg: String,
  val outcome: String,
  val module: String,
  val task: String,
  val pushedClasses: Int,
  val acceptedClasses: Int,
  val declinedClasses: Int,
  val reachedScreen: Boolean?,
  val renderCaveat: String?,
  val message: String,
  val stages: Map<String, Long>,
  val failure: String?,
  /** Declarations this edit changed and the leg did not reload, name to why (#41); empty when none. */
  val notReloadable: List<Pair<String, String>> = emptyList(),
  /** Declarations an earlier edit changed, still running their installed code; empty when none. */
  val pendingRebuild: List<String> = emptyList(),
)

internal data class Receipt(
  val schema: Int,
  val invocationId: String,
  val exitCode: Int,
  val startedAtMs: Long,
  val finishedAtMs: Long,
  val legs: List<ReceiptLeg>,
) {
  companion object {
    const val RELATIVE_PATH: String = "build/hotswan/reload-receipt.json"
    private val JSON = Json { ignoreUnknownKeys = true }

    /**
     * The receipt this invocation wrote, or `null`. It must be newer than [notBeforeMs] and describe exactly
     * [tasks]: the file is shared by every Gradle run of the build, so the IDE's auto-reload or a second CLI
     * could have written it for another set of tasks in the meantime.
     */
    fun readFresh(root: File, notBeforeMs: Long, tasks: List<String>): Receipt? {
      val file = File(root, RELATIVE_PATH)
      if (!file.isFile || file.lastModified() < notBeforeMs) return null
      val receipt = runCatching { parse(file.readText()) }.getOrNull() ?: return null
      if (receipt.startedAtMs != 0L && receipt.startedAtMs < notBeforeMs - 2_000) return null
      return receipt.takeIf { r -> r.legs.isEmpty() || r.legs.map { it.task }.toSet() == tasks.toSet() }
    }

    fun parse(text: String): Receipt {
      val o = JSON.parseToJsonElement(text).jsonObject
      fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.contentOrNull
      fun JsonObject.int(key: String) = this[key]?.jsonPrimitive?.intOrNull ?: 0
      fun JsonObject.long(key: String) = this[key]?.jsonPrimitive?.longOrNull ?: 0L
      val legs = (o["legs"] as? JsonArray).orEmpty().mapNotNull { e ->
        val l = e as? JsonObject ?: return@mapNotNull null
        ReceiptLeg(
          leg = l.str("leg").orEmpty(),
          outcome = l.str("outcome").orEmpty(),
          module = l.str("module").orEmpty(),
          task = l.str("task").orEmpty(),
          pushedClasses = l.int("pushedClasses"),
          acceptedClasses = l.int("acceptedClasses"),
          declinedClasses = l.int("declinedClasses"),
          reachedScreen = l["reachedScreen"]?.jsonPrimitive?.booleanOrNull,
          renderCaveat = l.str("renderCaveat"),
          message = l.str("message").orEmpty(),
          stages = parseStages(l.str("stages")),
          failure = l.str("failure"),
          notReloadable = (l["notReloadable"] as? JsonArray).orEmpty().mapNotNull { n ->
            val o2 = n as? JsonObject ?: return@mapNotNull null
            val name = o2.str("declaration") ?: return@mapNotNull null
            name to o2.str("reason").orEmpty()
          },
          pendingRebuild = (l["pendingRebuild"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull },
        )
      }
      return Receipt(
        schema = o.int("schema"),
        invocationId = o.str("invocationId").orEmpty(),
        exitCode = o.int("exitCode"),
        startedAtMs = o.long("startedAtMs"),
        finishedAtMs = o.long("finishedAtMs"),
        legs = legs,
      )
    }

    /** `v=1 start=… task=812 push=95 settle=40` into a map; a stage that did not run has no key. */
    fun parseStages(raw: String?): Map<String, Long> {
      if (raw.isNullOrBlank()) return emptyMap()
      return raw.trim().split(Regex("\\s+")).mapNotNull { token ->
        val k = token.substringBefore('=', "")
        val v = token.substringAfter('=').toLongOrNull()
        if (k.isEmpty() || v == null) null else k to v
      }.toMap()
    }
  }
}
