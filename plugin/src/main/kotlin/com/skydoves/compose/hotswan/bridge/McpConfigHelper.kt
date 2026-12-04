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
package com.skydoves.compose.hotswan.bridge

import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.skydoves.compose.hotswan.HotSwanNotifier
import java.awt.datatransfer.StringSelection

object McpConfigHelper {

  /** Copy per-project MCP config (includes --project-dir). */
  fun copyToClipboard(project: Project) {
    val projectPath = project.basePath ?: return
    val jarPath = resolveJarPath()

    val config = """
      |{
      |  "mcpServers": {
      |    "hotswan": {
      |      "command": "java",
      |      "args": ["-jar", "$jarPath", "--project-dir", "$projectPath"]
      |    }
      |  }
      |}
    """.trimMargin()

    CopyPasteManager.getInstance().setContents(StringSelection(config))
    HotSwanNotifier.info(project, "MCP config copied to clipboard. Paste it into your AI tool's MCP configuration.")
  }

  /** Copy global MCP config (no --project-dir, auto-discovers from CWD). */
  fun copyGlobalToClipboard(project: Project) {
    val jarPath = resolveJarPath()

    val config = """
      |{
      |  "mcpServers": {
      |    "hotswan": {
      |      "command": "java",
      |      "args": ["-jar", "$jarPath"]
      |    }
      |  }
      |}
    """.trimMargin()

    CopyPasteManager.getInstance().setContents(StringSelection(config))
    HotSwanNotifier.info(project, "Global MCP config copied. Paste into your AI tool's global settings. Works with any project.")
  }

  private fun resolveJarPath(): String {
    val pluginPath = findPluginPath()
    return if (pluginPath != null) {
      "$pluginPath/lib/hotswan-mcp-server.jar"
    } else {
      "<plugin-install-path>/lib/hotswan-mcp-server.jar"
    }
  }

  private fun findPluginPath(): String? {
    return try {
      val jarUrl = McpConfigHelper::class.java.protectionDomain.codeSource?.location ?: return null
      val jarFile = java.io.File(jarUrl.toURI())
      // The jar is in <plugin-path>/lib, so go up to the plugin root
      jarFile.parentFile?.parentFile?.absolutePath
    } catch (_: Exception) {
      null
    }
  }
}
