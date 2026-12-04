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
package com.skydoves.compose.hotswan.device

import com.skydoves.compose.hotswan.extractGradleFailureBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A Gradle build through a kept Tooling API connection, seen as the [Process] the reload code is written against.
 * The unit half drives [ToolingApiProcess] with a stand-in build; the last test runs real builds through
 * [startGradleBuild] against the Gradle distribution the samples' wrapper already unpacked (skipped when it is absent).
 */
class GradleToolingProcessTest {

  @get:Rule val tmp = TemporaryFolder()

  @Test fun `the spawned command becomes tasks and arguments, without the client-only flags`() {
    val command = listOf("/p/gradlew", ":app:shared:hotswanReloadIosSimulatorArm64Resident", "-PhotswanIosUdid=U", "--daemon", "-q",
      "--console=plain", "--no-configure-on-demand", "--continue")
    assertEquals(
      ToolingInvocation(
        listOf(":app:shared:hotswanReloadIosSimulatorArm64Resident"),
        listOf("-PhotswanIosUdid=U", "-q", "--no-configure-on-demand", "--continue"),
      ),
      toolingInvocationOf(command),
    )
    assertNull("a build that asks for no daemon is not a Tooling API build", toolingInvocationOf(listOf("/p/gradlew", "t", "--no-daemon")))
    assertNull("nor one that asks for another console", toolingInvocationOf(listOf("/p/gradlew", "t", "--console=rich")))
  }

  @Test fun `a failure is printed as the client prints it, so the failure parsers read the same body`() {
    val failure = RuntimeException(
      "Could not execute build using connection to Gradle distribution 'x'.",
      IllegalStateException("Execution failed for task ':app:shared:hotswanReloadIosSimulatorArm64Resident'.",
        IllegalStateException("hotswan-ios: no simulator UDID")),
    )
    val text = renderGradleFailure(failure)
    assertEquals(
      "Execution failed for task ':app:shared:hotswanReloadIosSimulatorArm64Resident'.\n> hotswan-ios: no simulator UDID",
      extractGradleFailureBody(text),
    )
    assertFalse("the Tooling API's own wrapper says nothing about the build", text.contains("Could not execute build"))
    val notFound = renderGradleFailure(RuntimeException("Task 'hotswanReloadIosSimulatorArm64Resident' not found in project ':app:shared'."))
    assertTrue("the resident path's task-not-found reader still matches", Regex("""[Tt]ask '[^']*Resident' not found""").containsMatchIn(notFound))
  }

  @Test fun `a build that succeeds streams its output, reaches EOF and exits 0`() {
    val p = ToolingApiProcess(null, cancel = {}) { out -> out.write("first\nsecond\n".toByteArray()) }
    assertEquals("first\nsecond\n", p.inputStream.readBytes().toString(Charsets.UTF_8))
    assertEquals(0, p.waitFor())
    assertEquals(0, p.exitValue())
    assertFalse(p.isAlive)
  }

  @Test fun `a build that fails exits 1 and prints the failure block`() {
    val p = ToolingApiProcess(null, cancel = {}) { throw IllegalStateException("boom") }
    val text = p.inputStream.readBytes().toString(Charsets.UTF_8)
    assertEquals(1, p.waitFor())
    assertEquals("boom", extractGradleFailureBody(text))
  }

  @Test fun `destroy cancels a running build through the token, once, and the exit value waits for the end`() {
    val started = CountDownLatch(1)
    val released = CountDownLatch(1)
    val cancels = AtomicInteger()
    val p = ToolingApiProcess(null, cancel = { cancels.incrementAndGet(); released.countDown() }) {
      started.countDown()
      released.await()
      throw IllegalStateException("Build cancelled.")
    }
    assertTrue(started.await(5, TimeUnit.SECONDS))
    assertTrue(p.isAlive)
    try {
      p.exitValue()
      throw AssertionError("exitValue must refuse while the build runs, as Process does")
    } catch (expected: IllegalThreadStateException) {
    }
    p.destroy()
    assertTrue(p.waitFor(5, TimeUnit.SECONDS))
    p.destroyForcibly()
    assertEquals("the token is asked once; a finished build is not cancelled again", 1, cancels.get())
    assertEquals(1, p.exitValue())
  }

  @Test fun `a Tooling API that cannot run the build hands the same save to a spawned client`() {
    val notes = ArrayList<String>()
    val p = ToolingApiProcess(
      null,
      cancel = {},
      fallback = { ProcessBuilder("/bin/echo", "spawned-output").redirectErrorStream(true).start() },
      onFallback = { notes += it },
    ) { throw ToolingUnavailable(IllegalStateException("could not start a daemon")) }
    assertEquals("spawned-output\n", p.inputStream.readBytes().toString(Charsets.UTF_8))
    assertEquals(0, p.waitFor())
    assertTrue("the save says why it spawned: $notes", notes.single().contains("could not start a daemon"))
  }

  @Test fun `output the builder redirected to a file goes to that file`() {
    val file = tmp.newFile("prewarm.log")
    val p = ToolingApiProcess(file, cancel = {}) { out -> out.write("to-the-file\n".toByteArray()) }
    assertEquals(0, p.waitFor())
    assertEquals("to-the-file\n", file.readText())
    assertEquals("and nothing reaches the pipe", -1, p.inputStream.read())
  }

  /**
   * Real builds through [startGradleBuild]: the output of a task, a failure the parsers read, and a cancel that stops a
   * sleeping task. The project reuses this repository's wrapper URL, so the distribution Gradle already unpacked under that
   * URL is used and nothing is downloaded; its own daemon (a distinct heap setting) stops 10 s after it idles.
   */
  @Test(timeout = 180_000)
  fun `real builds run, fail and cancel through the kept connection`() {
    val repo = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
      .firstOrNull { File(it, "settings.gradle.kts").isFile && File(it, "gradle/wrapper/gradle-wrapper.properties").isFile }
    assumeTrue("no wrapper to borrow a distribution from", repo != null)
    val wrapper = File(repo, "gradle/wrapper/gradle-wrapper.properties")
    val dists = File(System.getProperty("user.home"), ".gradle/wrapper/dists/gradle-9.5.1-bin")
    assumeTrue("the wrapper's distribution is not unpacked here", dists.listFiles()?.any { File(it, "gradle-9.5.1").isDirectory } == true)
    val dir = tmp.newFolder("tooling-probe")
    File(dir, "settings.gradle.kts").writeText("rootProject.name = \"tooling-probe\"\n")
    File(dir, "gradle.properties").writeText("org.gradle.jvmargs=-Xmx384m -Dhotswan.toolingprobe=true\norg.gradle.daemon.idletimeout=10000\n")
    File(dir, "build.gradle.kts").writeText(
      """
      tasks.register("marker") { doLast { println("hotswan-marker-ok") } }
      tasks.register("boom") { doLast { throw GradleException("hotswan-boom-cause") } }
      tasks.register("slow") { doLast { println("slow-started"); Thread.sleep(120_000) } }
      """.trimIndent(),
    )
    File(dir, "gradle/wrapper").mkdirs()
    wrapper.copyTo(File(dir, "gradle/wrapper/gradle-wrapper.properties"))
    fun build(vararg tasks: String): Process = startGradleBuild(
      ProcessBuilder(listOf(File(dir, "gradlew").path) + tasks + listOf("--daemon", "-q", "--console=plain")).directory(dir),
      toolingApi = true,
    ) { throw AssertionError("the Tooling API must start these builds: $it") }

    val ok = build("marker")
    val okText = ok.inputStream.readBytes().toString(Charsets.UTF_8)
    assertEquals("the build succeeded: $okText", 0, ok.waitFor())
    assertTrue(okText, okText.contains("hotswan-marker-ok"))

    val failed = build("boom")
    val failedText = failed.inputStream.readBytes().toString(Charsets.UTF_8)
    assertEquals(1, failed.waitFor())
    assertTrue("the failure body names the cause: $failedText", extractGradleFailureBody(failedText)?.contains("hotswan-boom-cause") == true)

    val slow = build("slow")
    val reader = slow.inputStream.bufferedReader()
    assertEquals("slow-started", generateSequence { reader.readLine() }.first { it.isNotBlank() }.trim())
    val cancelledAt = System.nanoTime()
    slow.destroy()
    assertTrue("a cancel stops the build long before its sleep ends", slow.waitFor(60, TimeUnit.SECONDS))
    assertTrue("…within 60 s of the cancel", System.nanoTime() - cancelledAt < TimeUnit.SECONDS.toNanos(60))
    assertTrue("a cancelled build is not a success", slow.exitValue() != 0)
  }
}
