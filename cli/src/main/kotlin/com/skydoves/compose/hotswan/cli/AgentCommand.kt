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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * `hotswan agent init`: teaches a coding agent HotSwan. Writes the Claude Code skills by default (`hotswan`, the
 * reload loop, and `hotswan-setup`, which applies the plugin to a project); `--agents-md` also adds a marked
 * section with both to `AGENTS.md` (read by most other agents), replacing an earlier one in place.
 */
internal class AgentCommand(private val s: Session) {
  fun run(): Int {
    val args = s.args
    val sub = args.positional(0) ?: "init"
    if (sub != "init" && sub != "print") throw UsageException("usage: hotswan agent init [--agents-md] [--mcp] [--no-skill] | hotswan agent print")
    args.requireKnown("agent", setOf("agents-md", "no-skill", "mcp"))
    val skills = SKILLS.associateWith { Session.resourceText("hotswan-cli/skills/$it/SKILL.md") }
    if (sub == "print") {
      s.out.emit("agent print", true, ExitCode.OK) {
        put("skill", skills.getValue(LOOP_SKILL))
        put("skills", JsonObject(skills.mapValues { JsonPrimitive(it.value) }))
      }
      s.out.line(skills.values.joinToString("\n"))
      return ExitCode.OK
    }
    val root = s.requireRoot()
    val written = ArrayList<File>()
    if (!args.has("no-skill")) {
      for ((name, text) in skills) {
        val file = File(root, ".claude/skills/$name/SKILL.md")
        file.parentFile.mkdirs()
        file.writeText(text)
        written += file
      }
    }
    if (args.has("mcp")) {
      // Project-scoped MCP servers for Claude Code and other clients that read `.mcp.json`; other entries stay.
      // The entry is `hotswan-cli`: `hotswan` is the IDE plugin's server (it needs the IDE), and both can coexist.
      val file = File(root, ".mcp.json")
      val existing = if (file.isFile) {
        runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrElse {
          throw CliFailure(
            ExitCode.FAILED,
            "${file.path} is not valid JSON, so it was left untouched.",
            "Fix it, or add the server by hand: \"$MCP_SERVER_NAME\": {\"command\": \"$launcher\", \"args\": [\"mcp\"]}",
          )
        }
      } else {
        null
      }
      val current = existing?.get("mcpServers")
      if (current != null && current !is JsonObject) {
        throw CliFailure(ExitCode.FAILED, "${file.path} has an \"mcpServers\" that is not an object, so it was left untouched.", "Fix it, then run `hotswan agent init --mcp` again.")
      }
      val servers = (current as? JsonObject).orEmpty().toMutableMap()
      if (servers.containsKey(MCP_SERVER_NAME)) s.out.progress("Replacing the existing \"$MCP_SERVER_NAME\" entry in ${file.name}.")
      // The launcher's absolute path: an MCP client started from a GUI does not have the shell's PATH.
      servers[MCP_SERVER_NAME] = buildJsonObject {
        put("command", launcher)
        put("args", JsonArray(listOf(JsonPrimitive("mcp"))))
      }
      val doc = JsonObject(existing.orEmpty() + ("mcpServers" to JsonObject(servers)))
      file.writeText(PRETTY.encodeToString(JsonObject.serializer(), doc) + "\n")
      written += file
    }
    if (args.has("agents-md")) {
      val file = File(root, "AGENTS.md")
      // The setup steps come first: an agent reading AGENTS.md in a project without HotSwan needs them before the loop.
      val body = skills.entries.sortedBy { it.key != SETUP_SKILL }
        .joinToString("\n\n") { it.value.substringAfter("---\n").substringAfter("---\n").trim() }
      val section = "$BEGIN\n$body\n$END"
      val existing = if (file.isFile) file.readText() else ""
      val updated = if (existing.contains(BEGIN) && existing.contains(END)) {
        existing.substringBefore(BEGIN) + section + existing.substringAfter(END)
      } else {
        (if (existing.isBlank()) "" else existing.trimEnd() + "\n\n") + section + "\n"
      }
      file.writeText(updated)
      written += file
    }
    if (s.out.json) {
      s.out.emit("agent init", true, ExitCode.OK) {
        put("written", JsonArray(written.map { JsonPrimitive(relativize(it.path, root)) }))
      }
    } else {
      written.forEach { s.out.line("${s.out.okMark} wrote ${relativize(it.path, root)}") }
      if (written.isEmpty()) s.out.line("nothing written (--no-skill without --agents-md)")
    }
    return ExitCode.OK
  }

  /** The installed launcher this process was started from (set by it), else the bare command name. */
  private val launcher: String get() = System.getProperty("hotswan.launcher")?.takeIf { File(it).canExecute() } ?: "hotswan"

  companion object {
    const val LOOP_SKILL: String = "hotswan"
    const val SETUP_SKILL: String = "hotswan-setup"
    val SKILLS: List<String> = listOf(LOOP_SKILL, SETUP_SKILL)
    const val MCP_SERVER_NAME: String = "hotswan-cli"
    private val PRETTY = Json { prettyPrint = true }
    const val BEGIN: String = "<!-- hotswan:begin -->"
    const val END: String = "<!-- hotswan:end -->"
  }
}
