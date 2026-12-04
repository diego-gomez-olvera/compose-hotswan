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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/**
 * The warm-compiler wire and the rules that decide a reload may not use it.
 *
 * Everything here is about the fall-back, because that is the property the tier's safety rests on: the
 * worker is an accelerator, and every way it can be unavailable must end in "spawn `konanc`" rather than
 * in a failed reload. The framing is asserted against the same methods the worker process itself calls
 * ([HotSwanKonanWorkerMain]), so the host and the worker cannot drift into two implementations of one wire.
 */
class IosKonanWorkerTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  @Test
  fun `the worker runs the tiered JIT unless the kill switch asks for C1`() {
    // run_konan's C1 pin suits one JVM per compile; this worker lives across saves, where tiered compilation
    // roughly halves the delta's warm compile stage.
    assertEquals(emptyList<String>(), IosKonanWorkers.workerJitFlags(null))
    assertEquals(emptyList<String>(), IosKonanWorkers.workerJitFlags("tiered"))
    assertEquals(listOf("-XX:TieredStopAtLevel=1"), IosKonanWorkers.workerJitFlags("c1"))
    assertEquals(listOf("-XX:TieredStopAtLevel=1"), IosKonanWorkers.workerJitFlags(" C1 "))
  }

  @Test
  fun `the launched command carries exactly the JIT its mode asks for, in run_konan's order`() {
    fun command(mode: String?) = IosKonanWorkers.workerCommand(
      java = File("/jdk/bin/java"),
      konanHome = File("/konan"),
      classpath = listOf(File("/own.jar"), File("/embeddable.jar")),
      port = 4321,
      token = "t0k",
      jitMode = mode,
      javaOpts = listOf("-Xss8m"),
    )
    val tiered = command(null)
    assertTrue("tiered carries no tier cap: $tiered", tiered.none { it.startsWith("-XX:TieredStopAtLevel") })
    assertEquals(1, command("c1").count { it == "-XX:TieredStopAtLevel=1" })
    assertEquals("/jdk/bin/java", tiered.first())
    assertTrue("JAVA_OPTS follow the fixed flags, as in run_konan", tiered.indexOf("-Xss8m") > tiered.indexOf("-Dkonan.home=/konan"))
    assertEquals("/own.jar${File.pathSeparator}/embeddable.jar", tiered[tiered.indexOf("-cp") + 1])
    assertEquals(listOf(HotSwanKonanWorkerMain::class.java.name, "4321", "t0k"), tiered.takeLast(3))
  }

  @Test
  fun `a C1 worker and a tiered worker never share a key`() {
    // Flipping the kill switch in a live daemon must start a worker that has the flag, not reuse the other one.
    assertTrue(IosKonanWorkers.workerKey("/konan", null) != IosKonanWorkers.workerKey("/konan", "c1"))
    assertEquals(IosKonanWorkers.workerKey("/konan", null), IosKonanWorkers.workerKey("/konan", "tiered"))
  }

  @Test
  fun `a request round-trips through the shared framing`() {
    val arguments = listOf(
      "-p",
      "dynamic_cache",
      "-Xfile-to-cache=com/skydoves/compose/hotswan/reload/delta/hotswanInstallDeltaV1.kt",
      "-linker-option",
      "-Wl,-undefined,dynamic_lookup",
      "/Users/someone/a path with spaces/ui-components.klib",
      "이모지 · unicode ✅",
      "",
    )
    val bytes = ByteArrayOutputStream()
    HotSwanKonanWorkerMain.writeRequest(bytes, arguments)
    assertEquals(arguments, HotSwanKonanWorkerMain.readRequest(ByteArrayInputStream(bytes.toByteArray())))
  }

  @Test
  fun `an argument longer than a modified-UTF-8 frame still round-trips`() {
    // `writeUTF` caps at 64 KB. A Kotlin&#47;Native command line is ~20 KB of absolute paths today, so the cap
    // is a latent corruption waiting on somebody's deep directory tree rather than a theoretical one.
    val long = "/very/deep/" + "path/".repeat(30_000) + "ui-components.klib"
    val bytes = ByteArrayOutputStream()
    HotSwanKonanWorkerMain.writeRequest(bytes, listOf(long))
    assertEquals(listOf(long), HotSwanKonanWorkerMain.readRequest(ByteArrayInputStream(bytes.toByteArray())))
  }

  @Test
  fun `end of stream on a request is the shutdown signal, not a failure`() {
    // The pipe closes when the Gradle daemon exits, however it exits. A worker that read that as an
    // error would leave an orphaned 600 MB JVM behind on every daemon stop.
    assertNull(HotSwanKonanWorkerMain.readRequest(ByteArrayInputStream(ByteArray(0))))
  }

  @Test
  fun `a response round-trips with who spoke, its exit code, and everything printed`() {
    val output = "error: could not find 'kfun:…'\nwarning: no debug symbols\n"
    val bytes = ByteArrayOutputStream()
    HotSwanKonanWorkerMain.writeResponse(bytes, HotSwanKonanWorkerMain.STATUS_COMPILER, 2, output)
    val reply = HotSwanKonanWorkerMain.readResponse(ByteArrayInputStream(bytes.toByteArray()))!!
    assertEquals(HotSwanKonanWorkerMain.STATUS_COMPILER, reply[0])
    assertEquals(2, reply[1])
    assertEquals(output, reply[2])
  }

  @Test
  fun `a worker failure is a DIFFERENT field from a compiler exit code`() {
    // The distinction the tier's cost rests on. A compiler that says "no" means the edit cannot be
    // carried and the reload should take the full leg; a worker that breaks (an OOM in a JVM that has
    // compiled all session, accumulated compiler statics, a JDK skew) says nothing about the edit and the
    // reload should simply spawn `konanc`. Conflating them sends an unaffected reload to a warm restart,
    // which latches `delta-superseded` and costs the delta tier for the rest of that app process's life.
    val bytes = ByteArrayOutputStream()
    HotSwanKonanWorkerMain.writeResponse(bytes, HotSwanKonanWorkerMain.STATUS_WORKER_BROKEN, -1, "OOM")
    val reply = HotSwanKonanWorkerMain.readResponse(ByteArrayInputStream(bytes.toByteArray()))!!
    assertEquals(HotSwanKonanWorkerMain.STATUS_WORKER_BROKEN, reply[0])
    assertTrue(
      "the two statuses must not be the same value, or the caller cannot tell them apart",
      HotSwanKonanWorkerMain.STATUS_COMPILER != HotSwanKonanWorkerMain.STATUS_WORKER_BROKEN,
    )
  }

  @Test
  fun `a reply that is not at a frame boundary is refused rather than believed`() {
    // Kotlin&#47;Native runs the system linker with `redirectOutput(INHERIT)`, so anything the toolchain
    // writes lands on whatever descriptor the worker was given. The transport is a socket precisely so
    // that cannot be the reply channel; this asserts the second line of defence: a frame that does not
    // start where a frame should is an IOException, which the host reads as "no worker" and spawns. The
    // shape that must never happen is a plausible-looking exit code read at the wrong offset.
    val bytes = ByteArrayOutputStream()
    bytes.write("ld: warning: some linker noise\n".toByteArray())
    HotSwanKonanWorkerMain.writeResponse(bytes, HotSwanKonanWorkerMain.STATUS_COMPILER, 0, "")
    val failure = runCatching {
      HotSwanKonanWorkerMain.readResponse(ByteArrayInputStream(bytes.toByteArray()))
    }.exceptionOrNull()
    assertTrue("expected an IOException, got $failure", failure is IOException)
  }

  @Test
  fun `end of stream on a response is null, so the caller falls back instead of hanging`() {
    assertNull(HotSwanKonanWorkerMain.readResponse(ByteArrayInputStream(ByteArray(0))))
  }

  @Test
  fun `an implausible frame is refused rather than allocated`() {
    // A desynchronised pipe reads as an enormous length. Refusing beats a 2 GB allocation in the daemon.
    val bytes = ByteArrayOutputStream()
    bytes.write(byteArrayOf(0x7F, 0x7F, 0x7F, 0x7F))
    val failure = runCatching {
      HotSwanKonanWorkerMain.readRequest(ByteArrayInputStream(bytes.toByteArray()))
    }.exceptionOrNull()
    assertTrue("expected an IOException, got $failure", failure is IOException)
  }

  @Test
  fun `no embeddable compiler jar under the distribution means fall back, never fail`() {
    val konanHome = tmp.newFolder("konan-without-a-compiler")
    assertNull(IosKonanWorkers.run(konanHome, listOf("$konanHome/bin/konanc", "-version")))
  }

  @Test
  fun `the escape hatch turns the worker off without touching anything else`() {
    val konanHome = tmp.newFolder("konan")
    File(konanHome, "konan/lib").mkdirs()
    File(konanHome, "konan/lib/kotlin-native-compiler-embeddable.jar").writeText("not really a jar")
    val previous = System.getProperty("hotswan.iosKonanWorker")
    try {
      System.setProperty("hotswan.iosKonanWorker", "false")
      assertNull(IosKonanWorkers.run(konanHome, listOf("$konanHome/bin/konanc", "-version")))
    } finally {
      if (previous == null) {
        System.clearProperty("hotswan.iosKonanWorker")
      } else {
        System.setProperty("hotswan.iosKonanWorker", previous)
      }
      IosKonanWorkers.shutdown()
    }
  }

  @Test
  fun `a distribution whose compiler jar is junk gives up and falls back`() {
    // The worker cannot resolve `CLICompiler` off that classpath, says so on its protocol stream and
    // exits; the host must read that as "no worker" and spawn, not as a broken build.
    val konanHome = tmp.newFolder("konan-with-a-junk-jar")
    File(konanHome, "konan/lib").mkdirs()
    File(konanHome, "konan/lib/kotlin-native-compiler-embeddable.jar").writeText("not really a jar")
    try {
      assertNull(IosKonanWorkers.run(konanHome, listOf("$konanHome/bin/konanc", "-version")))
    } finally {
      IosKonanWorkers.shutdown()
    }
  }
}
