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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket

/**
 * **No test may be able to reach a socket that is not its own.**
 *
 * This suite is full of fake HotSwan servers, and the client under test dials `127.0.0.1:<port>`. A
 * port from `ServerSocket(0)` is not reliably free: it binds the wildcard address, and the kernel
 * considers a port free on `0.0.0.0` even when another process holds it on `127.0.0.1` (`SO_REUSEADDR`
 * is on by default for Java server sockets). A later `connect("127.0.0.1", port)` then reaches the more
 * specific bind, i.e. the other process: a test can end up dialling the developer's IDE (IntelliJ's
 * built-in server on `63342`) or pushing classes into a running app.
 *
 * Binding the loopback address explicitly removes the ambiguity: the port the kernel hands back is free
 * on the interface the client will dial. The sites are spread across two modules, and nothing else
 * would catch the next bare one.
 */
class TestHarnessSocketIsolationTest {

  @Test
  fun `no test anywhere binds a server socket to the wildcard address`() {
    val offenders = testSources().flatMap { source ->
      source.readLines().withIndex()
        .filter { (_, line) -> BARE_SERVER_SOCKET.containsMatchIn(stripComment(line)) }
        .map { (index, line) -> "${source.name}:${index + 1}  ${line.trim()}" }
    }
    assertTrue(
      "these bind 0.0.0.0, so they can be handed a port another process holds on 127.0.0.1 — pass " +
        "`InetAddress.getLoopbackAddress()` as the bind address:\n" + offenders.joinToString("\n"),
      offenders.isEmpty(),
    )
    // Vacuity: the scan has to be looking at the files that actually contain the fake servers.
    assertTrue("the scan found no test sources at all", testSources().size > 50)
    assertTrue(
      "…and none of them creates a server socket, so the rule above proves nothing",
      testSources().any { it.readText().contains("ServerSocket(") },
    )
  }

  @Test
  fun `THE MECHANISM — a wildcard bind really is handed a port that loopback already holds`() {
    // The reason the rule exists, demonstrated rather than asserted: a wildcard `ServerSocket` may bind
    // the port a loopback-specific listener holds; a loopback-specific one may not. If a JDK or an OS
    // ever stopped behaving this way, this test is what would say the rule is no longer needed.
    // Repeated over distinct ports because the wildcard half can fail for an unrelated reason (another
    // process holding `0.0.0.0:<that port>`). One success across the attempts is a demonstration;
    // failing all of them is the real signal.
    var wildcardOverLoopback = false
    repeat(8) {
      ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { occupied ->
        val port = occupied.localPort
        // The strict half admits no confound: nothing can make a second bind of the same loopback
        // address succeed, so it is asserted on every attempt.
        assertTrue(
          "a loopback bind must COLLIDE with the loopback listener — that is what makes it safe",
          runCatching { ServerSocket(port, 1, InetAddress.getLoopbackAddress()).use { } }.isFailure,
        )
        if (runCatching { ServerSocket(port).use { } }.isSuccess) wildcardOverLoopback = true
      }
    }
    assertTrue(
      "no wildcard bind succeeded over an occupied loopback port in 8 attempts. If that is really " +
        "how this OS behaves now, the isolation rule above can be relaxed — until then it is " +
        "load-bearing, and this is what would say otherwise",
      wildcardOverLoopback,
    )
  }

  private fun stripComment(line: String): String {
    val trimmed = line.trimStart()
    if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) return ""
    val slash = line.indexOf("//")
    return if (slash > 0 && line.take(slash).count { it == '"' } % 2 == 0) line.take(slash) else line
  }

  /**
   * Every test source except this one: the mechanism test below builds a wildcard socket on purpose
   * and would otherwise be the rule's only violator.
   */
  private fun testSources(): List<File> = SOURCE_ROOTS
    .mapNotNull { rel -> repoRoot()?.resolve(rel)?.takeIf { it.isDirectory } }
    .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" } }
    .filterNot { it.name == "${TestHarnessSocketIsolationTest::class.simpleName}.kt" }

  private fun repoRoot(): File? {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      if (File(dir, "settings.gradle.kts").isFile) return dir
      dir = dir.parentFile
    }
    return null
  }

  private companion object {
    val SOURCE_ROOTS = listOf("interpreter-compiler-gradle/src/test", "plugin/src/test")

    /** `ServerSocket(…)` whose argument list carries no bind address. */
    val BARE_SERVER_SOCKET = Regex("""\bServerSocket\(\s*[^,()]*\s*\)""")
  }
}
