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
package com.skydoves.compose.hotswan.mcp

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.StdioServerTransport
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import java.io.File
import java.io.PrintStream

fun main(args: Array<String>) {
  // Capture the real stdout before anything can pollute it: MCP uses stdio (stdin/stdout) for JSON-RPC, so
  // stdout must stay clean.
  val realStdout = System.out
  System.setOut(PrintStream(System.err, true))

  val projectDir = parseProjectDir(args) ?: discoverProjectDir()
  System.err.println("[HotSwan MCP] Project directory: $projectDir")

  val bridgeClient = BridgeClient(projectDir)

  // Wait for bridge.json to appear (plugin may not be ready yet)
  waitForBridge(projectDir)

  val server = Server(
    Implementation(name = "hotswan", version = "1.0.0"),
    ServerOptions(
      capabilities = ServerCapabilities(
        tools = ServerCapabilities.Tools(listChanged = false),
      ),
    ),
  )

  HotSwanTools.register(server, bridgeClient)
  PaletteExplorer.register(server, bridgeClient)

  val transport = StdioServerTransport(
    inputStream = System.`in`.asSource().buffered(),
    outputStream = realStdout.asSink().buffered(),
  )

  runBlocking {
    val session = server.createSession(transport)

    // Keep the process alive until the client disconnects (stdin closes)
    val done = Job()
    session.onClose { done.complete() }
    done.join()
  }
}

private fun parseProjectDir(args: Array<String>): String? {
  val index = args.indexOf("--project-dir")
  if (index < 0 || index + 1 >= args.size) return null
  val dir = args[index + 1]
  return if (File(dir).isDirectory) File(dir).absolutePath else null
}

/**
 * Auto-discover project directory when --project-dir is not provided.
 * Walks up from CWD looking for .hotswan/bridge.json (IDE plugin running).
 * Falls back to CWD if no bridge.json is found (it may appear later).
 */
private fun discoverProjectDir(): String {
  var dir = File(System.getProperty("user.dir")).absoluteFile
  // Walk up from CWD looking for .hotswan/bridge.json
  while (dir.parentFile != null) {
    if (File(dir, ".hotswan/bridge.json").exists()) {
      System.err.println("[HotSwan MCP] Auto-discovered project: ${dir.absolutePath}")
      return dir.absolutePath
    }
    dir = dir.parentFile
  }
  // Fallback to CWD (bridge.json may appear later when IDE starts)
  val cwd = File(System.getProperty("user.dir")).absolutePath
  System.err.println("[HotSwan MCP] No bridge.json found, using CWD: $cwd")
  return cwd
}

private fun waitForBridge(projectDir: String) {
  val bridgeFile = File(projectDir, ".hotswan/bridge.json")
  val startTime = System.currentTimeMillis()
  val timeoutMs = 30_000L

  while (!bridgeFile.exists()) {
    if (System.currentTimeMillis() - startTime > timeoutMs) {
      System.err.println("Warning: .hotswan/bridge.json not found after ${timeoutMs / 1000}s. Is the IntelliJ plugin running?")
      return
    }
    Thread.sleep(1000)
  }
}
