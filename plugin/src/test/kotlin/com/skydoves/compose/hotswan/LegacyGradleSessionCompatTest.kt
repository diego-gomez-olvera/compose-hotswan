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
package com.skydoves.compose.hotswan

import com.skydoves.compose.hotswan.BytecodeInvocations.PKG
import com.skydoves.compose.hotswan.LegacySessionTokenVerifier.Verdict
import com.skydoves.compose.hotswan.device.toolingInvocationOf
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test

/**
 * **Gradle plugin 2.0.0 to 2.2.0 must keep accepting the reload command this IDE plugin runs.**
 *
 * Those releases refuse a push unless `-PhotswanSession=` carries a token they verify, and users keep
 * them pinned long after the IDE plugin updates. The argv is the one `invokeGradleHotReload` spawns,
 * built by [buildGradleHotReloadCommand], and it is checked against [LegacySessionTokenVerifier], a
 * frozen copy of their verifier, rather than against anything in this repository that could drift with
 * the issuer.
 */
class LegacyGradleSessionCompatTest {

  private val gradlew = "/p/gradlew"
  private val tasks = listOf(":app:hotReloadDebug")

  /** A millisecond that is not on a bucket boundary. */
  private val now = 1_800_000_123_457L

  @After fun clearKillSwitch() {
    System.clearProperty(HotSwanSessionIssuer.LEGACY_TOKEN_PROPERTY)
  }

  private fun argv(projectId: String?, nowMillis: Long = now, multiLeg: Boolean = false) =
    buildGradleHotReloadCommand(
      gradlewPath = gradlew,
      tasks = tasks,
      multiLeg = multiLeg,
      sessionProjectId = projectId,
      extraArgs = listOf("-PhotswanIosUdid=U"),
      devicePortArgs = listOf("-PhotswanDevicePort=8603"),
      nowMillis = nowMillis,
    )

  /** The session arguments in [argv], named by the property the released verifier reads. */
  private fun sessionArgs(argv: List<String>): List<String> =
    argv.filter { it.startsWith("-P${LegacySessionTokenVerifier.PROPERTY}=") }

  private fun tokenIn(argv: List<String>): String {
    val args = sessionArgs(argv)
    assertEquals("exactly one session argument expected in $argv", 1, args.size)
    return args.single().substringAfter('=')
  }

  private fun verify(token: String?, gradleRootDir: String, atMillis: Long = now): Verdict =
    LegacySessionTokenVerifier.verify(token, LegacySessionTokenVerifier.SHARED_SECRET, gradleRootDir, atMillis)

  // ── (a) the reload command is accepted ──────────────────────────────────────────────────────────

  @Test fun `the reload command carries a session the released verifier accepts for that project`() {
    val token = tokenIn(argv("/Users/dev/app"))
    assertEquals(Verdict.OK, verify(token, "/Users/dev/app"))
    // Gradle checks it after configuration, which can take minutes on a cold daemon.
    assertEquals(Verdict.OK, verify(token, "/Users/dev/app", atMillis = now + 4 * 60 * 1000L))
  }

  @Test fun `a Windows project path is accepted in Gradle's own spelling`() {
    // The IDE's `basePath` uses `/`; Gradle's `rootDir.absolutePath` uses `\`.
    val token = tokenIn(argv("C:/work/app"))
    assertEquals(Verdict.OK, verify(token, "C:\\work\\app"))
  }

  @Test fun `a project opened through a symlink is bound to the directory Gradle sees`() {
    val root = Files.createTempDirectory("hotswan-session-link").toFile()
    try {
      val real = File(root, "real-project").apply { mkdirs() }
      val link = File(root, "linked-project")
      try {
        Files.createSymbolicLink(link.toPath(), real.toPath())
      } catch (e: Exception) {
        Assume.assumeNoException("this file system cannot create a symlink", e)
      }
      // Gradle canonicalises its start directory, so `rootProject.rootDir` is the real path.
      val gradleRootDir = real.canonicalPath
      assertNotEquals("the fixture must spell the project two ways", link.path, gradleRootDir)
      assertEquals(
        "a session bound to the link's spelling is what the released verifier refuses",
        Verdict.WRONG_PROJECT,
        verify(LegacySessionTokenVerifier.issue(LegacySessionTokenVerifier.SHARED_SECRET, link.path, now), gradleRootDir),
      )
      assertEquals(Verdict.OK, verify(tokenIn(argv(link.path)), gradleRootDir))
      assertEquals(Verdict.OK, verify(tokenIn(argv(real.path)), gradleRootDir))
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun `the session argument sits where the reload command always had it`() {
    assertEquals(
      listOf(
        gradlew,
        ":app:hotReloadDebug",
        "-PhotswanIosUdid=U",
        "-PhotswanDevicePort=8603",
        sessionArgs(argv("/Users/dev/app")).single(),
        "--daemon",
        "-q",
        "--console=plain",
        "--continue",
        "--no-configure-on-demand",
      ),
      argv("/Users/dev/app", multiLeg = true),
    )
  }

  @Test fun `the Tooling API launch carries the same session argument`() {
    // `startGradleBuild` derives the Tooling API build from the spawned argv; a session argument dropped
    // there would be refused just the same.
    val command = argv("/Users/dev/app")
    val invocation = toolingInvocationOf(command)!!
    assertEquals(sessionArgs(command), sessionArgs(invocation.arguments))
    assertEquals(Verdict.OK, verify(tokenIn(invocation.arguments), "/Users/dev/app"))
  }

  @Test fun `the issuer's secret and property are the released ones`() {
    assertEquals(LegacySessionTokenVerifier.SHARED_SECRET, HotSwanSessionIssuer.SHARED_SECRET)
    assertEquals(LegacySessionTokenVerifier.PROPERTY, HotSwanSessionIssuer.PROPERTY)
  }

  // ── (b) the oracle can say no ───────────────────────────────────────────────────────────────────

  @Test fun `a session issued for another project is refused`() {
    val token = tokenIn(argv("/Users/dev/other"))
    assertEquals(Verdict.WRONG_PROJECT, verify(token, "/Users/dev/app"))
  }

  @Test fun `the frozen verifier refuses what the released one refuses`() {
    assertEquals(Verdict.ABSENT, verify(null, "/Users/dev/app"))
    val forged = LegacySessionTokenVerifier.issue("another-secret", "/Users/dev/app", now)
    assertEquals(Verdict.BAD_SIGNATURE, verify(forged, "/Users/dev/app"))
    val stale = tokenIn(argv("/Users/dev/app", nowMillis = now - 11 * 60 * 1000L))
    assertEquals(Verdict.EXPIRED, verify(stale, "/Users/dev/app"))
  }

  // ── (c) the kill switch ─────────────────────────────────────────────────────────────────────────

  @Test fun `the kill switch drops the session argument and nothing else`() {
    val on = argv("/Users/dev/app")
    for (off in listOf("false", "FALSE", "0", "off", "no", "disabled")) {
      System.setProperty(HotSwanSessionIssuer.LEGACY_TOKEN_PROPERTY, off)
      val dropped = argv("/Users/dev/app")
      assertEquals("`$off` must drop the session argument: $dropped", emptyList<String>(), sessionArgs(dropped))
      assertEquals("…and change nothing else", on - sessionArgs(on).toSet(), dropped)
    }
  }

  @Test fun `the session argument is sent unless the kill switch is explicitly off`() {
    assertEquals(1, sessionArgs(argv("/Users/dev/app")).size)
    System.setProperty(HotSwanSessionIssuer.LEGACY_TOKEN_PROPERTY, "yes")
    assertEquals("an unrecognised value must leave it on", 1, sessionArgs(argv("/Users/dev/app")).size)
  }

  // ── the production call site ────────────────────────────────────────────────────────────────────

  /**
   * The tests above exercise the builder; this pins that production runs it. A reload command assembled
   * inline again would leave every test above green while old Gradle plugins refused every reload.
   */
  @Test fun `invokeGradleHotReload builds its command with the builder, the only producer of the token`() {
    val calls = BytecodeInvocations.invocationsIn("HotReloadService", "invokeGradleHotReload")
    assertTrue(
      "invokeGradleHotReload must build its argv with buildGradleHotReloadCommand. Calls seen: $calls",
      calls.any { it.startsWith("$PKG/HotReloadServiceKt.buildGradleHotReloadCommand") },
    )
    val issuer = "$PKG/HotSwanSessionIssuer"
    val minters = listOf("HotReloadService", "HotReloadServiceKt").flatMap { unit ->
      BytecodeInvocations.callersOf(unit, "$issuer.gradleArg") +
        BytecodeInvocations.callersOf(unit, "$issuer.gradleArg\$default")
    }
    assertEquals(
      "only buildGradleHotReloadCommand may mint the session argument, so the kill switch and the " +
        "argv order cannot be bypassed",
      listOf("HotReloadServiceKt.class#buildGradleHotReloadCommand"),
      minters.map { it.substringAfterLast('/') },
    )
  }
}
