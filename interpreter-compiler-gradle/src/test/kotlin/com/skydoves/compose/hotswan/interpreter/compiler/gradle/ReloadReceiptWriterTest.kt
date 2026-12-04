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

import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The Gradle-side reload-receipt writer, which must conform to the IDE-side reader.
 *
 *  1. The pure logic: the document's shape, the exit-code derivation, the `reachedScreen` mirror, and
 *     the degrade rule that keeps a build-level failure from reading as a green.
 *  2. The cross-module mirror, read off the reader's own source. `:interpreter-compiler-gradle` and
 *     `:plugin` cannot depend on each other, so the schema exists twice and only a test can stop the
 *     copies drifting. A drift does not throw: the reader returns `null` and the IDE silently falls
 *     back to parsing prose.
 */
class ReloadReceiptWriterTest {

  @get:Rule val temp: TemporaryFolder = TemporaryFolder()

  private fun leg(
    leg: ReceiptLegKind = ReceiptLegKind.ANDROID,
    outcome: ReceiptLegOutcome = ReceiptLegOutcome.APPLIED,
    task: String = ":app:hotReloadDebug",
    accepted: Int = 3,
    message: String = "",
    failure: String? = null,
  ) = ReceiptLeg(
    leg = leg,
    outcome = outcome,
    module = task.substringBeforeLast(':').ifEmpty { ":" },
    task = task,
    pushedClasses = accepted,
    acceptedClasses = accepted,
    message = message,
    failure = failure,
  )

  private fun render(vararg legs: ReceiptLeg): String =
    renderReloadReceipt("inv-1", startedAtMs = 1000, finishedAtMs = 2000, legs = legs.toList())

  @Suppress("UNCHECKED_CAST")
  private fun parsed(json: String): Map<String, Any?> =
    MiniJson.parse(json) as? Map<String, Any?> ?: error("the writer emitted invalid JSON:\n$json")

  /** MiniJson narrows integers to Int/Long, so compare numerically rather than by boxed type. */
  private fun num(value: Any?): Long = (value as Number).toLong()

  @Suppress("UNCHECKED_CAST")
  private fun legsOf(json: String): List<Map<String, Any?>> =
    parsed(json)["legs"] as List<Map<String, Any?>>

  // ── (1) the document ───────────────────────────────────────────────────────────────────────────

  @Test fun `the document is valid JSON carrying every field the reader parses`() {
    val json = render(leg())
    val root = parsed(json)
    assertEquals(1L, num(root["schema"]))
    assertEquals("inv-1", root["invocationId"])
    assertEquals(0L, num(root["exitCode"]))
    assertEquals(1000L, num(root["startedAtMs"]))
    assertEquals(2000L, num(root["finishedAtMs"]))

    val one = legsOf(json).single()
    assertEquals("android", one["leg"])
    assertEquals("APPLIED", one["outcome"])
    assertEquals(":app", one["module"])
    assertEquals(":app:hotReloadDebug", one["task"])
    assertEquals(3L, num(one["pushedClasses"]))
    assertEquals(3L, num(one["acceptedClasses"]))
    assertEquals(0L, num(one["declinedClasses"]))
    assertEquals(false, one["revertedPrevious"])
    assertNull(one["reachedScreen"])
    assertEquals("", one["message"])
    assertNull(one["failure"])
  }

  @Test fun `an empty leg list still renders a parseable document`() {
    // This is the degraded shape, and it must parse: the reader distinguishes "leg-less" (fall back to
    // prose) from "corrupt" only by parsing it successfully first.
    val json = render()
    assertTrue(legsOf(json).isEmpty())
    assertEquals(1L, num(parsed(json)["schema"]))
  }

  @Test fun `a leg name is lowercased and an outcome name is not`() {
    // The reader lowercases `leg` before matching but compares `outcome` case-insensitively after
    // mapping `-` to `_`; emitting the enum name verbatim satisfies both without relying on leniency.
    assertEquals("ios", legsOf(render(leg(leg = ReceiptLegKind.IOS))).single()["leg"])
    assertEquals("desktop", legsOf(render(leg(leg = ReceiptLegKind.DESKTOP))).single()["leg"])
    assertEquals(
      "NOTHING_APPLIED",
      legsOf(render(leg(outcome = ReceiptLegOutcome.NOTHING_APPLIED))).single()["outcome"],
    )
  }

  @Test fun `messages and failures survive quotes, newlines, tabs and control characters`() {
    val nasty = "he said \"boom\"\n\tand a  bell \\ backslash — em-dash"
    val one = legsOf(render(leg(message = nasty, failure = nasty))).single()
    assertEquals("the message must round-trip exactly", nasty, one["message"])
    assertEquals("the failure must round-trip exactly", nasty, one["failure"])
  }

  @Test fun `reachedScreen is a real tri-state on the wire`() {
    fun screen(v: Boolean?) = legsOf(render(leg().copy(reachedScreen = v))).single()["reachedScreen"]
    assertEquals(true, screen(true))
    assertEquals(false, screen(false))
    assertNull("unknown must be null, never false — `the app did not say` is not `the app said no`", screen(null))
  }

  @Test fun `notReloadable is null when unchecked, empty when checked clean, and names each edited declaration`() {
    assertNull(legsOf(render(leg())).single()["notReloadable"])
    assertEquals(emptyList<Any>(), legsOf(render(leg().copy(notReloadable = emptyList()))).single()["notReloadable"])
    val named = legsOf(render(leg().copy(notReloadable = listOf("demo.DemoKt.generic" to "it is \"generic\"")))).single()
    assertEquals(listOf(mapOf("declaration" to "demo.DemoKt.generic", "reason" to "it is \"generic\"")), named["notReloadable"])
    assertNull(legsOf(render(leg())).single()["pendingRebuild"])
    assertEquals(listOf("a.BKt.c"), legsOf(render(leg().copy(pendingRebuild = listOf("a.BKt.c")))).single()["pendingRebuild"])
  }

  // ── (2) the exit code ──────────────────────────────────────────────────────────────────────────

  @Test fun `exitCode is 1 only for legs that really did abort the build`() {
    assertEquals(0L, num(parsed(render(leg()))["exitCode"]))
    assertEquals(0L, num(parsed(render(leg(outcome = ReceiptLegOutcome.NO_CLASSES)))["exitCode"]))
    assertEquals(1L, num(parsed(render(leg(outcome = ReceiptLegOutcome.FAILED)))["exitCode"]))
    assertEquals(1L, num(parsed(render(leg(outcome = ReceiptLegOutcome.RESTART_REQUIRED)))["exitCode"]))
    // UNRECOGNIZED is logged and returns normally: the process really does exit 0, and claiming
    // otherwise would make the receipt disagree with the run it describes. The reader still treats the
    // leg as a failure through `failedLegs`, so nothing is lost by being truthful here.
    assertEquals(0L, num(parsed(render(leg(outcome = ReceiptLegOutcome.UNRECOGNIZED)))["exitCode"]))
  }

  // ── (3) the degrade rule: a failed build must not read as green ────────────────────────────────

  @Test fun `a failure in a task that is not a recorded leg withdraws every leg`() {
    val android = leg(task = ":app:hotReloadDebug")
    // The realistic shape: `--continue`, Android applies, the iOS Kotlin/Native link fails, so the iOS
    // reload task never runs and is simply absent. Publishing `[android APPLIED]` would read as an
    // unqualified green for a build that failed.
    val published = receiptLegsToPublish(
      listOf(android),
      setOf(":shared:linkDebugFrameworkIosSimulatorArm64"),
    )
    assertTrue(
      "an unexplained build failure must degrade to the reader's prose fallback, not to a green",
      published.isEmpty(),
    )
  }

  @Test fun `a failure in a leg the receipt already explains keeps the receipt`() {
    // The leg's own draft carries FAILED plus the reason, which is strictly more than the fallback
    // would recover, so there is nothing to withdraw.
    val android = leg(task = ":app:hotReloadDebug")
    val desktop = leg(
      leg = ReceiptLegKind.DESKTOP,
      outcome = ReceiptLegOutcome.FAILED,
      task = ":shared:hotswanReloadJvmMain",
      failure = "boom",
    )
    assertEquals(
      listOf(android, desktop),
      receiptLegsToPublish(listOf(android, desktop), setOf(":shared:hotswanReloadJvmMain")),
    )
  }

  @Test fun `no failures at all publishes everything`() {
    val legs = listOf(leg(), leg(leg = ReceiptLegKind.IOS, task = ":shared:hotswanReloadIos"))
    assertEquals(legs, receiptLegsToPublish(legs, emptySet()))
  }

  // ── (4) reachedScreen mirrors the render-confirmation verdict ──────────────────────────────────

  @Test fun `receiptReachedScreen mirrors renderConfirmation branch for branch`() {
    // `not-rendered`, HotSwan's own invalidation threw.
    assertEquals(false, receiptReachedScreen(settled = true, caughtCount = 0, invalidationError = "boom"))
    // `render-unconfirmed`: never settled, or a runtime too old to report a count.
    assertNull(receiptReachedScreen(settled = false, caughtCount = 0, invalidationError = ""))
    assertNull(receiptReachedScreen(settled = true, caughtCount = -1, invalidationError = ""))
    // `not-rendered`, the app's composition threw.
    assertEquals(false, receiptReachedScreen(settled = true, caughtCount = 2, invalidationError = ""))
    // `rendered`.
    assertEquals(true, receiptReachedScreen(settled = true, caughtCount = 0, invalidationError = ""))
    // Branch order is load-bearing: an invalidation error wins even when nothing settled, because the
    // throw is the more specific fact and it proves the edit is not on screen.
    assertEquals(false, receiptReachedScreen(settled = false, caughtCount = -1, invalidationError = "boom"))
  }

  // ── (5) the draft ──────────────────────────────────────────────────────────────────────────────

  @Test fun `the draft derives the module from the task path`() {
    assertEquals(":app", ReloadReceiptLegDraft(ReceiptLegKind.ANDROID, ":app:hotReloadDebug").module)
    assertEquals(
      ":app:androidApp",
      ReloadReceiptLegDraft(ReceiptLegKind.ANDROID, ":app:androidApp:hotReloadDebug").module,
    )
    assertEquals("a root-project task has the root path", ":", ReloadReceiptLegDraft(ReceiptLegKind.ANDROID, ":hotReloadDebug").module)
  }

  @Test fun `an unset draft is UNKNOWN, never a green`() {
    // The default must be the value that makes the reader say "nothing reached the app". If a future
    // code path forgets to set an outcome, the receipt must under-claim, never over-claim.
    val draft = ReloadReceiptLegDraft(ReceiptLegKind.ANDROID, ":app:hotReloadDebug")
    assertEquals(ReceiptLegOutcome.UNKNOWN, draft.build().outcome)
  }

  @Test fun `failedWith records the reason but never flattens a RESTART_REQUIRED`() {
    val plain = ReloadReceiptLegDraft(ReceiptLegKind.ANDROID, ":app:hotReloadDebug")
    plain.failedWith(IllegalStateException("boom"))
    assertEquals(ReceiptLegOutcome.FAILED, plain.build().outcome)
    assertEquals("boom", plain.build().failure)

    // The restart gate reports itself by throwing, and the throw must not erase the outcome that
    // explains it: the reader answers RESTART_REQUIRED by falling back to prose so the existing
    // (destructive) restart routing keeps running. Flattened to FAILED, that routing would be skipped.
    val restart = ReloadReceiptLegDraft(ReceiptLegKind.ANDROID, ":app:hotReloadDebug")
    restart.outcome = ReceiptLegOutcome.RESTART_REQUIRED
    restart.failure = "superclass changed"
    restart.failedWith(IllegalStateException("the GradleException that carried it"))
    assertEquals(ReceiptLegOutcome.RESTART_REQUIRED, restart.build().outcome)
    assertEquals("superclass changed", restart.build().failure)
  }

  @Test fun `a blank failure becomes null so the reader's takeIf cannot be fooled`() {
    val draft = ReloadReceiptLegDraft(ReceiptLegKind.ANDROID, ":app:hotReloadDebug")
    draft.failure = "   "
    assertNull(draft.build().failure)
    val thrown = ReloadReceiptLegDraft(ReceiptLegKind.ANDROID, ":app:hotReloadDebug")
    thrown.failedWith(IllegalStateException())
    assertFalse("a message-less throwable must still yield a reason", thrown.build().failure.isNullOrBlank())
  }

  // ── (6) the cross-module mirror ────────────────────────────────────────────────────────────────

  @Test fun `the schema constants match the IDE reader's, byte for byte`() {
    val reader = readerSource()
    assertTrue(
      "RELATIVE_PATH drifted from the reader — the IDE would look for a file nobody writes",
      reader.contains("const val RELATIVE_PATH: String = \"${ReloadReceiptWriterContract.RELATIVE_PATH}\""),
    )
    assertTrue(
      "SCHEMA drifted from the reader — a lower generation is rejected outright",
      reader.contains("const val SCHEMA: Int = ${ReloadReceiptWriterContract.SCHEMA}"),
    )
  }

  @Test fun `every outcome this writer can emit is one the reader knows`() {
    // The reader maps an unknown token to its own UNKNOWN, which is silently not a green, so a typo
    // here would turn a healthy reload red without any error anywhere.
    val readerEnum = readerSource().substringAfter("internal enum class ReloadLegOutcome {")
      .substringBefore("companion object")
    for (outcome in ReceiptLegOutcome.entries) {
      assertTrue(
        "the reader has no `${outcome.name}` — the writer would emit a token it maps to UNKNOWN",
        Regex("""\b${outcome.name}\b""").containsMatchIn(readerEnum),
      )
    }
  }

  @Test fun `every leg kind this writer can emit is one the reader maps`() {
    val reader = readerSource()
    for (kind in ReceiptLegKind.entries) {
      assertTrue(
        "the reader does not map the `${kind.wire}` leg token",
        reader.contains("\"${kind.wire}\" -> ReloadLegKind.${kind.name}"),
      )
    }
  }

  // ── (7) the write path, driven through a real Gradle build service ─────────────────────────────

  /**
   * Everything above tests the document; this tests that the document ever reaches the disk. A pure
   * test of `renderReloadReceipt` would pass even if nothing wrote the file.
   *
   * `record` swallows its own failures on purpose (a receipt must never fail a user's reload), so a
   * broken write path is silent, which makes this the one test that can catch it.
   */
  @Test fun `record writes a parseable receipt at the path the reader reads`() {
    val root = temp.newFolder("root")
    val recorder = recorderFor(root)

    recorder.record(leg(accepted = 5))

    val file = File(root, ReloadReceiptWriterContract.RELATIVE_PATH)
    assertTrue("nothing was written to ${file.path} — the feature would be inert", file.isFile)
    val one = legsOf(file.readText()).single()
    assertEquals("APPLIED", one["outcome"])
    assertEquals(5L, num(one["acceptedClasses"]))
    // No temp file may survive the atomic rename.
    assertEquals(
      "the atomic write must leave no debris",
      listOf(file.name),
      file.parentFile.list()!!.sorted(),
    )
  }

  @Test fun `legs from several tasks accumulate into ONE document, keyed by task path`() {
    val root = temp.newFolder("root")
    val recorder = recorderFor(root)
    recorder.record(leg(task = ":app:hotReloadDebug", accepted = 5))
    recorder.record(
      leg(leg = ReceiptLegKind.IOS, task = ":shared:hotswanReloadIosSimulatorArm64", accepted = 2),
    )
    val file = File(root, ReloadReceiptWriterContract.RELATIVE_PATH)
    assertEquals(2, legsOf(file.readText()).size)

    // A task path runs at most once per invocation, so re-recording it replaces rather than appends.
    recorder.record(leg(task = ":app:hotReloadDebug", outcome = ReceiptLegOutcome.NO_CLASSES))
    val legs = legsOf(file.readText())
    assertEquals(2, legs.size)
    assertEquals("NO_CLASSES", legs.first { it["task"] == ":app:hotReloadDebug" }["outcome"])
  }

  @Test fun `a receipt written into a read-only tree degrades silently instead of failing the reload`() {
    val root = temp.newFolder("readonly")
    val recorder = recorderFor(root)
    val hotswan = File(root, "build/hotswan")
    hotswan.mkdirs()
    // A directory where the file must go: every write attempt fails, and must stay swallowed.
    File(hotswan, "reload-receipt.json").mkdirs()
    recorder.record(leg())
    assertTrue("the reload must survive an unwritable receipt path", true)
  }

  /**
   * A reader concurrent with a write must never observe a torn document.
   *
   * This is exactly the situation in production: the IDE polls `reload-receipt.json` while the last leg
   * is rewriting it. A plain `File.writeText` truncates before writing, so its intermediate state is a
   * zero-length or half-written file, which parses as "corrupt" and silently costs the reload its receipt.
   *
   * Written as a real race (a big payload widens the window) rather than as an assertion about the
   * implementation, so it stays true of any future write strategy that is genuinely atomic.
   */
  @Test fun `a concurrent reader never observes a half-written receipt`() {
    val root = temp.newFolder("race")
    val recorder = recorderFor(root)
    val file = File(root, ReloadReceiptWriterContract.RELATIVE_PATH)
    val padding = "x".repeat(64 * 1024)
    val torn = java.util.concurrent.atomic.AtomicReference<String?>(null)
    val stop = java.util.concurrent.atomic.AtomicBoolean(false)

    val reader = Thread {
      while (!stop.get()) {
        val text = runCatching { file.takeIf { it.isFile }?.readText() }.getOrNull() ?: continue
        // Every observable state must be a complete document with the leg in it.
        val ok = runCatching { legsOf(text).size == 1 }.getOrDefault(false)
        if (!ok) {
          torn.compareAndSet(null, text.take(120))
          return@Thread
        }
      }
    }
    recorder.record(leg(message = padding))
    reader.start()
    repeat(300) { recorder.record(leg(accepted = it, message = padding)) }
    stop.set(true)
    reader.join(10_000)

    assertNull("a reader observed a torn receipt: <${torn.get()}>", torn.get())
  }

  // ── (8) the wiring: a real @TaskAction, end to end ─────────────────────────────────────────────

  /**
   * Everything else proves the writer is correct. This proves it is wired: without it the receipt could
   * be flawless and still describe nothing. It drives the real `HotReloadTask.push()` against a local
   * fake runtime and reads the receipt off disk.
   */
  @Test fun `a real reload task leaves a receipt describing the leg it just pushed`() {
    FakeRuntime().use { app ->
      val projectDir = temp.newFolder("consumer")
      val classDir = temp.newFolder("interp", "debug")
      File(classDir, "com/example/ProbeKt.class").apply {
        parentFile.mkdirs()
        writeBytes(probeClass())
      }
      val project = ProjectBuilder.builder().withProjectDir(projectDir).build()
      val task = project.tasks.register("hotReloadUnderTest", HotReloadTask::class.java).get()
      task.classDirs.from(classDir)
      task.host.set("127.0.0.1")
      task.port.set(app.port)
      // false means the desktop leg, the same discriminator `HotReloadMarkers.legTag` uses.
      task.useAdbForwarding.set(false)
      task.buildId.set("test-build")
      task.compilerPluginVersion.set("test")
      task.readTimeoutMs.set(5_000)

      task.push()

      val file = File(projectDir, ReloadReceiptWriterContract.RELATIVE_PATH)
      assertTrue("the task action wrote no receipt — the feature would be inert", file.isFile)
      val one = legsOf(file.readText()).single()
      assertEquals("desktop", one["leg"])
      assertEquals("APPLIED", one["outcome"])
      assertEquals("the device's registered count must reach the receipt", 1L, num(one["acceptedClasses"]))
      assertEquals("what the push carried must reach the receipt", 1L, num(one["pushedClasses"]))
      assertEquals(":hotReloadUnderTest", one["task"])
      assertNull("this runtime reported no render generation, so the screen verdict is unknown", one["reachedScreen"])
    }
  }

  /** A local stand-in for the running app: heartbeat, then answer one reload with `ok`. */
  private class FakeRuntime : AutoCloseable {
    private val server = java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())
    val port: Int get() = server.localPort

    private val thread = Thread {
      runCatching {
        while (!server.isClosed) {
          server.accept().use { socket ->
            val input = java.io.DataInputStream(socket.getInputStream())
            val type = input.readByte()
            val size = input.readInt()
            java.io.DataInputStream(input).readFully(ByteArray(size))
            val body = when (type) {
              FRAME_TYPE_HEARTBEAT -> """{"kind":"heartbeat","sessionId":"s1"}"""
              else -> """{"kind":"ok","reloadedCount":1,"skippedRClasses":[],"processSessionId":"s1"}"""
            }
            val payload = body.toByteArray(Charsets.UTF_8)
            val replyType = if (type == FRAME_TYPE_HEARTBEAT) FRAME_TYPE_HEARTBEAT else 0x12.toByte()
            socket.getOutputStream().write(
              byteArrayOf(
                replyType,
                (payload.size ushr 24).toByte(), (payload.size ushr 16).toByte(),
                (payload.size ushr 8).toByte(), payload.size.toByte(),
              ) + payload,
            )
            socket.getOutputStream().flush()
          }
        }
      }
    }.apply {
      isDaemon = true
      start()
    }

    override fun close() {
      runCatching { server.close() }
      thread.interrupt()
    }
  }

  private fun probeClass(): ByteArray {
    val cw = org.objectweb.asm.ClassWriter(0)
    cw.visit(
      org.objectweb.asm.Opcodes.V17,
      org.objectweb.asm.Opcodes.ACC_PUBLIC,
      "com/example/ProbeKt",
      null,
      "java/lang/Object",
      null,
    )
    cw.visitSource("Probe.kt", null)
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun recorderFor(root: File): HotReloadReceiptRecorder {
    val project = ProjectBuilder.builder().withProjectDir(temp.newFolder()).build()
    return project.gradle.sharedServices.registerIfAbsent(
      "${ReloadReceiptWriterContract.RECORDER_SERVICE_NAME}-${root.name}",
      HotReloadReceiptRecorder::class.java,
    ) { spec -> spec.parameters.rootDir.set(root) }.get()
  }

  private companion object {
    /** The IDE-side reader: the specification this module conforms to. */
    fun readerSource(): String {
      val relative = "plugin/src/main/kotlin/com/skydoves/compose/hotswan/receipt/ReloadReceipt.kt"
      var dir: File? = File(System.getProperty("user.dir")).absoluteFile
      while (dir != null) {
        File(dir, relative).takeIf { it.isFile }?.let { return it.readText() }
        dir = dir.parentFile
      }
      throw AssertionError("$relative not found from user.dir=${System.getProperty("user.dir")}")
    }
  }

  // ── the listener registration: a configuration-cache problem no behavioural test reaches ─────────

  @Test
  fun `onTaskCompletion gets the REGISTRATION's provider, never the ServiceReference`() {
    // Gradle accepts only the provider that `registerIfAbsent` returned. A `@ServiceReference` Property
    // carrying it by convention is a different object, and serialising it is a configuration-cache
    // problem ("Unsupported provider is registered as a task completion listener"), which fails the
    // build under the default `org.gradle.configuration-cache.problems` setting.
    //
    // A build of `assembleDebug` never realises a `hotReload<V>` task, so no behavioural test runs the
    // registration line. Hence a source pin.
    for (file in listOf("HotReloadTask.kt", "HotReloadIosTask.kt")) {
      val body = registrationBody(file)
      assertTrue(
        "$file must hand onTaskCompletion the registration's own provider",
        body.contains("buildEventsListenerRegistry.onTaskCompletion(recorder)"),
      )
      assertFalse(
        "$file must NOT hand it the @ServiceReference property — the configuration cache rejects it",
        body.contains("onTaskCompletion(receiptRecorder)"),
      )
      assertTrue(
        "…and the convention must be set from that same object, or the two drift apart again",
        body.contains("receiptRecorder.convention(recorder)"),
      )
    }
  }

  /** The `registerIfAbsent` ... `onTaskCompletion` window of [file], comments stripped, whitespace collapsed. */
  private fun registrationBody(file: String): String {
    val rel = "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/$file"
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    var source: java.io.File? = null
    while (dir != null && source == null) {
      source = java.io.File(dir, rel).takeIf { it.isFile }
        ?: java.io.File(dir, "interpreter-compiler-gradle/$rel").takeIf { it.isFile }
      dir = dir.parentFile
    }
    assertTrue("$file not found from user.dir=" + System.getProperty("user.dir"), source != null)
    val code = buildString {
      for (raw in source!!.readLines()) {
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
        append(raw)
        append('\n')
      }
    }
    val from = code.indexOf("RECORDER_SERVICE_NAME")
    assertTrue("the receipt-recorder registration must still exist in $file", from > 0)
    val to = code.indexOf("onTaskCompletion", from)
    assertTrue("…and must still register a completion listener in $file", to > from)
    return code.substring(from - 400, to + 120).replace(Regex("""\s+"""), " ")
  }
}
