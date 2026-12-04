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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The full iOS leg must prove delivery from the container's own verdict, not infer it from the container
 * presence marker. The marker only says a container exists; consumption is asynchronous (a `Documents`
 * poll, then a `dlopen`, an entry resolution and an embed), and each of these failures leaves the marker in
 * place: no reload entry (`entry-missing`), the entry threw (`entry-threw`), or the view controller could
 * not be embedded (`embed-failed`).
 *
 * The contract:
 *  - the container writes a one-line verdict next to the marker ([HOTSWAN_CONTAINER_ACK_NAME]):
 *    `<verdict> <imageId> <epochMillis>`, with the verdict from [IosDeliveryVerdict];
 *  - only `consumed` prints the success head and clears the delivery-retry record;
 *  - every other verdict gets a distinct, named message under the `hotswan-ios: delivery NOT consumed` head
 *    (the IDE's `IosOutcomeMarkers.UNCONSUMED`, a non-applied outcome excluded from failure-reason picking);
 *  - an absent verdict is unknown, never success, except on a runtime without the ack, where the marker
 *    inference is kept so existing apps do not start reporting stale edits. The discriminator is the port
 *    file's `image=` line, written by the same `hotswan-ios` artifact that ships the acking container.
 */
class IosDeliveryAckTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  // ──────────────────────────────────────────────────────────────────────────────────────────────
  // 1. the verdict file
  // ──────────────────────────────────────────────────────────────────────────────────────────────

  @Test fun `the ack file is the marker's own name plus the suffix`() {
    // One name to keep in lockstep with the runtime, not two, and the cold-launch reset that purges the
    // marker purges the verdict with it (a verdict must not outlive its container).
    assertEquals("hotswan_v2_container.ack", HOTSWAN_CONTAINER_ACK_NAME)
    assertEquals(HOTSWAN_CONTAINER_MARKER_NAME + CONTAINER_DELIVERY_ACK_SUFFIX, HOTSWAN_CONTAINER_ACK_NAME)
  }

  @Test fun `the verdict vocabulary the host reads is the one the iOS container writes`() {
    // `hotswan-ios` is a separate Gradle build, so the ack's name and its tokens cannot be shared as
    // constants; they are duplicated and pinned here against the runtime source, as
    // `IosSimulatorReloadGateTest` pins HOTSWAN_CONTAINER_MARKER_NAME. Drift in either direction is a
    // silent false verdict: a token the host cannot name reads as "not proven", and a name change makes
    // every delivery unprovable.
    val runtimeSource = File(
      "../hotswan-ios/src/iosMain/kotlin/com/skydoves/compose/hotswan/ios/HotSwanDeliveryVerdict.kt",
    )
    assertTrue("runtime source not found at ${runtimeSource.absolutePath}", runtimeSource.isFile)
    val text = runtimeSource.readText()
    assertTrue(
      "the container must name the ack `\$HOTSWAN_CONTAINER_MARKER_NAME.ack`",
      text.contains("HOTSWAN_CONTAINER_ACK_NAME: String = \"\$HOTSWAN_CONTAINER_MARKER_NAME.ack\""),
    )
    for (verdict in IosDeliveryVerdict.entries) {
      assertTrue(
        "the container must declare the `${verdict.token}` verdict this host parses",
        text.contains("(\"${verdict.token}\")"),
      )
    }
  }

  @Test fun `parses verdict, image identity and timestamp from the one-line contract`() {
    val ack = parseDeliveryAck("consumed 0x7f8e04@Example.debug.dylib 1754000000000\n")!!
    assertEquals(IosDeliveryVerdict.CONSUMED, ack.verdict)
    assertEquals("0x7f8e04@Example.debug.dylib", ack.imageId)
    assertEquals(1754000000000L, ack.atUnixMs)
    // Every token of the frozen vocabulary must round-trip: a verdict this host cannot name would be
    // read as unknown and refuse a delivery that in fact succeeded (or vice versa).
    assertEquals(
      IosDeliveryVerdict.entries.toList(),
      listOf(
        "consumed",
        "no-container",
        "entry-missing",
        "entry-threw",
        "embed-failed",
        "stale-delivery",
        "name-collision",
      ).map { parseDeliveryAck("$it img 1")!!.verdict },
    )
  }

  @Test fun `the trailing tokens are optional and a garbled or unknown verdict is UNKNOWN, never success`() {
    assertEquals(IosDeliveryVerdict.CONSUMED, parseDeliveryAck("consumed")!!.verdict)
    assertNull(parseDeliveryAck("consumed img notanumber")!!.atUnixMs)
    // The refusal direction is what matters: a newer container with an extra verdict, a truncated write,
    // or an empty file must never be read as a success by an older host.
    assertNull("an unknown token is not a success", parseDeliveryAck("half-consumed img 1"))
    assertNull(parseDeliveryAck(""))
    assertNull(parseDeliveryAck("   \n\n"))
    assertNull(parseDeliveryAck(null))
  }

  // ──────────────────────────────────────────────────────────────────────────────────────────────
  // 2. the wait
  // ──────────────────────────────────────────────────────────────────────────────────────────────

  @Test fun `the wait returns as soon as a fresh verdict appears`() {
    var reads = 0
    val ack = awaitDeliveryAck(
      staleText = null,
      timeoutMs = 10_000,
      pollIntervalMs = 1,
      now = { 0 },
      sleep = {},
      read = { if (++reads < 3) null else "consumed img 5" },
    )
    assertEquals(IosDeliveryVerdict.CONSUMED, ack?.verdict)
    assertEquals("it must stop polling the moment the verdict lands", 3, reads)
  }

  /**
   * The task deletes the previous verdict before publishing; where that silently fails, an unchanged file
   * is the previous delivery's verdict, and reading it would report a payload nothing loaded as a success.
   */
  @Test fun `an unchanged verdict file is the PREVIOUS delivery's and is never read as this one's`() {
    var ticks = 0L
    val ack = awaitDeliveryAck(
      staleText = "consumed old-image 1",
      timeoutMs = 5,
      pollIntervalMs = 1,
      now = { ticks },
      sleep = { ticks += 10 },
      read = { "consumed old-image 1" },
    )
    assertNull("the stale verdict must not be adopted", ack)
  }

  @Test fun `a torn read is re-polled rather than refused, and a silent container times out`() {
    var reads = 0
    var ticks = 0L
    // Half-written first, complete second: a partial write must not become an unknown refusal.
    assertEquals(
      IosDeliveryVerdict.ENTRY_THREW,
      awaitDeliveryAck(
        staleText = null,
        timeoutMs = 1_000,
        pollIntervalMs = 1,
        now = { ticks },
        sleep = { ticks += 1 },
        read = { if (++reads == 1) "entr" else "entry-threw img 7" },
      )?.verdict,
    )
    // ...and a container that never answers ends as null ("could not prove"), not as a hang.
    ticks = 0
    assertNull(
      awaitDeliveryAck(
        staleText = null,
        timeoutMs = 50,
        pollIntervalMs = 10,
        now = { ticks },
        sleep = { ticks += 10 },
        read = { null },
      ),
    )
  }

  // ──────────────────────────────────────────────────────────────────────────────────────────────
  // 3. the runtime discriminator: old container vs new
  // ──────────────────────────────────────────────────────────────────────────────────────────────

  @Test fun `parseIosServerImage reads the image line and stays invisible to the port parse`() {
    val portFile = "8601\nimage=0x7f8e04@Example.debug.dylib\n"
    assertEquals("0x7f8e04@Example.debug.dylib", parseIosServerImage(portFile))
    assertEquals(
      "the identity line must not disturb the port parse on any shipped host",
      8601,
      parseIosServerPort(portFile),
    )
    // A bind failure writes `-1` plus the image line: no usable port (so the "app not reachable"
    // fall-back) but the runtime is still identified as one that acks.
    assertNull(parseIosServerPort("-1\nimage=0x91aa20@hotswanreload7\n"))
    assertEquals("0x91aa20@hotswanreload7", parseIosServerImage("-1\nimage=0x91aa20@hotswanreload7\n"))
    // Absent means unknown, which is what a runtime without the identity line publishes.
    assertNull(parseIosServerImage("8601\n"))
    assertNull(parseIosServerImage("8601\nimage=\n"))
  }

  @Test fun `the image line the host reads is the one the iOS runtime writes`() {
    // `hotswan-ios` is a separate Gradle build, so the literal cannot be shared; it is duplicated and
    // pinned, like HOTSWAN_CONTAINER_MARKER_NAME. A silent drift would make every acking app look like one
    // without the ack, so its deliveries would be inferred from the marker again.
    assertEquals("image=", IOS_PORT_FILE_IMAGE_PREFIX)
    val runtimeSource = File(
      "../hotswan-ios/src/iosMain/kotlin/com/skydoves/compose/hotswan/ios/HotSwanReloadServer.kt",
    )
    assertTrue("runtime source not found at ${runtimeSource.absolutePath}", runtimeSource.isFile)
    assertTrue(
      "HotSwanReloadServer.kt must declare HOTSWAN_PORT_FILE_IMAGE_PREFIX = \"$IOS_PORT_FILE_IMAGE_PREFIX\"",
      runtimeSource.readText()
        .contains("HOTSWAN_PORT_FILE_IMAGE_PREFIX: String = \"$IOS_PORT_FILE_IMAGE_PREFIX\""),
    )
  }

  @Test fun `an app is known to ack exactly when its port file names the running image`() {
    val documents = tmp.newFolder("Documents")
    assertFalse("no port file at all ⇒ UNKNOWN ⇒ the legacy path", iosRuntimeReportsDeliveryAck(documents))
    File(documents, HOTSWAN_PORT_FILE_NAME).writeText("8601\n")
    assertFalse("a pre-identity port file is an app built before the ack", iosRuntimeReportsDeliveryAck(documents))
    File(documents, HOTSWAN_PORT_FILE_NAME).writeText("8601\nimage=0xabc@App.debug.dylib\n")
    assertTrue(iosRuntimeReportsDeliveryAck(documents))
  }

  /**
   * The legacy row of [iosDeliveryProof] prints the success head on nothing but a marker file. The port
   * file is written by `HotSwanReloadServer` (started by the injected root), while the `.ack` and the
   * marker are written by the container, the marker in `viewDidLoad` before the root's first composition.
   * A container hosting a root that never starts a server (a hand-rooted `ContentView.swift`, or an entry
   * that throws) therefore has a marker and no port file, so a prior ack must also count as evidence.
   */
  @Test fun `a container that acked before is an acking container, whatever the root published`() {
    val documents = tmp.newFolder("AckExpectedDocuments")
    assertFalse(
      "no evidence from either component ⇒ the legacy row, exactly as before",
      iosDeliveryAckExpected(documents, previousDeliveryAck = null),
    )
    File(documents, HOTSWAN_PORT_FILE_NAME).writeText("8601\n")
    assertFalse(
      "a pre-identity port file with no prior ack is a genuinely old runtime",
      iosDeliveryAckExpected(documents, previousDeliveryAck = null),
    )
    assertTrue(
      "the container ACKED a previous delivery — that is direct evidence from the component that writes it",
      iosDeliveryAckExpected(documents, previousDeliveryAck = "consumed 0xabc@App.debug.dylib 1754000000000"),
    )
    // ...and the root's signal alone still suffices.
    File(documents, HOTSWAN_PORT_FILE_NAME).writeText("8601\nimage=0xabc@App.debug.dylib\n")
    assertTrue(iosDeliveryAckExpected(documents, previousDeliveryAck = null))
  }

  @Test fun `a blank or unparseable stale ack is not evidence of an acking container`() {
    // The signal must be a verdict, not a file. A torn, blank or foreign `.ack` promoted to "this container
    // acks" would make an app without the ack wait out the full timeout and then report an applied edit as
    // stale, which is why this reuses `parseDeliveryAck`.
    val documents = tmp.newFolder("BlankAckDocuments")
    for (text in listOf("", "   ", "\n", "not-a-verdict", "0xabc@App 1754000000000")) {
      assertFalse(
        "`$text` is not a verdict, so it may not flip the discriminator",
        iosDeliveryAckExpected(documents, previousDeliveryAck = text),
      )
    }
  }

  // ──────────────────────────────────────────────────────────────────────────────────────────────
  // 4. the verdict to outcome table
  // ──────────────────────────────────────────────────────────────────────────────────────────────

  @Test fun `only a consumed ack proves the delivery`() {
    assertEquals(
      IosDeliveryProof.Consumed(provenByAck = true),
      proofOf(IosDeliveryAck(IosDeliveryVerdict.CONSUMED), marker = true, acks = true),
    )
    // ...and it does so even with no presence marker on disk: the container's ack is strictly stronger
    // evidence than the marker.
    assertEquals(
      IosDeliveryProof.Consumed(provenByAck = true),
      proofOf(IosDeliveryAck(IosDeliveryVerdict.CONSUMED), marker = false, acks = true),
    )
  }

  /**
   * In each of these the marker is present, because the container exists, yet it could not use the
   * payload. None may print the success head or promote the baseline as consumed.
   */
  @Test fun `entry-missing, entry-threw, embed-failed and stale-delivery are each named and none promote`() {
    val verdicts = listOf(
      IosDeliveryVerdict.ENTRY_MISSING to "entry-missing",
      IosDeliveryVerdict.ENTRY_THREW to "entry-threw",
      IosDeliveryVerdict.EMBED_FAILED to "embed-failed",
      IosDeliveryVerdict.STALE_DELIVERY to "stale-delivery",
      IosDeliveryVerdict.NAME_COLLISION to "name-collision",
    )
    val messages = verdicts.map { (verdict, token) ->
      val proof = proofOf(IosDeliveryAck(verdict, imageId = "0xfeed@App"), marker = true, acks = true)
      val message = (proof as? IosDeliveryProof.NotProven)?.message
        ?: error("$token must NOT be proven, got $proof")
      assertTrue(
        "$token must ride the head the IDE already reads as a stale outcome — a message starting with " +
          "`hotswan-ios: delivered ` IS how the IDE decides the reload succeeded. Got: $message",
        message.startsWith("hotswan-ios: delivery NOT consumed"),
      )
      assertFalse(
        "$token must never contain the success head anywhere in the line",
        message.contains("hotswan-ios: delivered"),
      )
      assertTrue("$token must name the device's own verdict token", message.contains(token))
      assertTrue("$token must name the payload and the simulator", message.contains("app.framework"))
      assertTrue(message.contains("SIM-1"))
      assertTrue("$token must name the answering image when the device reported one", message.contains("0xfeed@App"))
      assertTrue("$token must state the user-visible fact", message.contains("NOT on screen"))
      message
    }
    assertEquals("each cause has a different remedy, so each needs its own message", 5, messages.toSet().size)
  }

  /**
   * `HotSwanReloadContainer.pollFramework` ignores a `*.framework` whose name the running process has
   * already loaded and reports `name-collision`. The host must read it promptly instead of waiting out
   * [IOS_DELIVERY_ACK_TIMEOUT_MS] and recording an unconsumed delivery, and must explain the remedy.
   */
  @Test fun `a re-used base name is named as a collision, not reported as silence`() {
    val ack = parseDeliveryAck("name-collision 0xfeed@App 1754000000000")
      ?: error("an unknown token makes awaitDeliveryAck burn the whole timeout on a verdict it already had")
    assertEquals(IosDeliveryVerdict.NAME_COLLISION, ack.verdict)
    val message = notProven(IosDeliveryVerdict.NAME_COLLISION)
    assertTrue("the user must learn nothing was opened, got: $message", message.contains("dropped this one unopened"))
    assertTrue("…and that the name is what did it, got: $message", message.contains("name-collision"))
    assertTrue(
      "the remedy must be a name that cannot collide, not `pick an unused one`",
      message.contains(IOS_BASE_NAME_CLI_HINT),
    )
    assertFalse(
      "it must NOT claim the container stayed silent — it did reply. Got: $message",
      message.contains("never reported what it did with it"),
    )
    assertFalse("a collision is never a success", message.contains("hotswan-ios: delivered"))
  }

  /**
   * The container writes `stale-delivery` on a provenance refusal (`HotSwanDeliveryVerdict.STALE_DELIVERY`).
   * An unknown token is never a false green, but `awaitDeliveryAck` reads null as a torn write, so an
   * unparsed verdict would be re-polled for the full `IOS_DELIVERY_ACK_TIMEOUT_MS` and then misreported as
   * silence.
   */
  @Test fun `the container's provenance refusal is parsed, named, and not mistaken for silence`() {
    val ack = parseDeliveryAck("stale-delivery 0xfeed@App 1754000000000")
      ?: error("an unknown token makes awaitDeliveryAck burn the whole timeout on a verdict it already had")
    assertEquals(IosDeliveryVerdict.STALE_DELIVERY, ack.verdict)
    val message = notProven(IosDeliveryVerdict.STALE_DELIVERY)
    assertTrue("the user must learn it was never loaded, got: $message", message.contains("without loading it"))
    assertTrue("…and why, got: $message", message.contains("provenance"))
    assertFalse(
      "it must NOT claim the container stayed silent — it did reply. Got: $message",
      message.contains("never reported what it did with it"),
    )
  }

  @Test fun `every verdict the container can write is a token this host knows`() {
    // Kept in lockstep with `hotswan-ios` (a separate Gradle build, so the tokens are duplicated). A token
    // the device can write and the host cannot read costs a full ack timeout plus a wrong message, so the
    // device enum's source is read rather than trusting the two lists to stay equal.
    val runtimeSource = File(
      "../hotswan-ios/src/iosMain/kotlin/com/skydoves/compose/hotswan/ios/HotSwanDeliveryVerdict.kt",
    )
    assertTrue("runtime source not found at ${runtimeSource.absolutePath}", runtimeSource.isFile)
    val deviceTokens = Regex("""^\s{4}[A-Z_]+\("([a-z-]+)"\),""", RegexOption.MULTILINE)
      .findAll(runtimeSource.readText())
      .map { it.groupValues[1] }
      .toSet()
    assertTrue("the token scrape found nothing — the device enum's shape moved", deviceTokens.size >= 6)
    assertEquals(
      "the device can write a verdict this host cannot read",
      emptySet<String>(),
      deviceTokens - IosDeliveryVerdict.entries.map { it.token }.toSet(),
    )
  }

  @Test fun `entry-threw and embed-failed name the failure the user has to act on`() {
    val threw = notProven(IosDeliveryVerdict.ENTRY_THREW)
    assertTrue("it must say the previous UI is what is on screen", threw.contains("previous UI generation"))
    assertTrue("it must point at the user's own entry path", threw.contains("your own entry path"))
    val embed = notProven(IosDeliveryVerdict.EMBED_FAILED)
    assertTrue(embed.contains("previous UI generation"))
    assertTrue("the remedy for an embed failure is a relaunch", embed.contains("Rebuild and relaunch"))
    val missing = notProven(IosDeliveryVerdict.ENTRY_MISSING)
    assertTrue("the remedy for a missing entry is the entry SHAPE", missing.contains("ZERO-ARGUMENT"))
    // `entry-missing` has two causes. Running the reload task on a leaf module by hand is the likely one
    // in a multi-module app, where the entry is fine but lives in another module. The IDE's full leg
    // redirects (`decideIosFullLegRouting`); a hand-run Gradle invocation does not.
    assertTrue(
      "it must name the module-routing cause, which is the likely one in a multi-module app",
      missing.contains("owns no entry"),
    )
    assertTrue(
      "…and its remedy: run the reload on the module that produces the app's framework",
      missing.contains("module that produces your app's framework"),
    )
  }

  @Test fun `a no-container ack and an absent marker are the same fact and share one report`() {
    // Both mean "nothing will ever load this", and the report already carries the entry-shape remedy in
    // full, so a second wording would only let the two drift.
    val fromAck = notProvenMessage(proofOf(IosDeliveryAck(IosDeliveryVerdict.NO_CONTAINER), true, acks = true))
    val fromMarker = notProvenMessage(proofOf(ack = null, marker = false, acks = true))
    assertEquals(fromAck, fromMarker)
    assertEquals(unconsumedDeliveryReport("app", "com.x.app", "SIM-1"), fromAck)
  }

  /** A runtime that acks but did not is a delivery nothing proved, so it must be refused. */
  @Test fun `a silent ack-capable container is a refusal, not a success`() {
    val message = notProvenMessage(proofOf(ack = null, marker = true, acks = true))
    assertTrue(message.startsWith("hotswan-ios: delivery NOT consumed"))
    assertTrue("it must say the container reported nothing", message.contains("never reported"))
    assertTrue("it must name the timeout it waited", message.contains("${IOS_DELIVERY_ACK_TIMEOUT_MS / 1000}s"))
    assertTrue("it must give the user something to do", message.contains("foreground"))
  }

  /**
   * ...and the compatibility half: a container without the ack writes none, and its presence marker keeps
   * its meaning, so existing apps do not start reporting stale edits.
   */
  @Test fun `a pre-ack runtime keeps the marker inference byte-for-byte`() {
    // Still `Consumed`, so the success head, the baseline promotion and the retry-record clear are kept.
    // But it is `provenByAck = false`: a marker file that outlives the process that wrote it is not a
    // device-side statement, and the receipt's `reachedScreen` must not claim it is (see
    // `the marker inference must not claim reachedScreen`).
    assertEquals(
      IosDeliveryProof.Consumed(provenByAck = false),
      proofOf(ack = null, marker = true, acks = false),
    )
    assertEquals(
      unconsumedDeliveryReport("app", "com.x.app", "SIM-1"),
      notProvenMessage(proofOf(ack = null, marker = false, acks = false)),
    )
  }

  @Test fun `the marker inference must not claim reachedScreen`() {
    // `reachedScreen` is the one receipt field that asserts device evidence, a tri-state whose `null` means
    // "this leg cannot answer". The marker-only row has no ack, so it may not report the `true` an ack
    // earns. Pinned at the source because the mapping lives inside `deliverToSimulator`.
    val src = iosTaskSource()
    val arm = src.substring(src.indexOf("reachedScreen = when {"))
      .take(src.substring(src.indexOf("reachedScreen = when {")).indexOf("},") + 2)
    assertTrue("the mapping must be a tri-state `when`, not a boolean. Got:\n$arm", arm.contains("-> null"))
    assertTrue(
      "only a proven ack may report `true`. Got:\n$arm",
      arm.contains("proof.provenByAck -> true"),
    )
    assertTrue("and an unproven delivery is still an explicit `false`. Got:\n$arm", arm.contains("else -> false"))
  }

  /** `HotReloadIosTask.kt`, for the source-pinned assertion above. */
  private fun iosTaskSource(): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (prefix in listOf("src/main/kotlin", "interpreter-compiler-gradle/src/main/kotlin")) {
        File(dir, "$prefix/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadIosTask.kt")
          .takeIf { it.isFile }?.let { return it.readText() }
      }
      dir = dir.parentFile
    }
    error("HotReloadIosTask.kt not found from ${System.getProperty("user.dir")}")
  }

  @Test fun `every unproven report is one line and matches the IDE's extraction regex whole`() {
    // The IDE lifts the outcome reason with a line-scoped regex (`hotswan-ios: delivery NOT consumed[^\n]*`),
    // so a multi-line report would be truncated to its first line, and the remedy lives in the tail. Pinned
    // as `HotReloadIosSignalContractTest` pins it for `unconsumedDeliveryReport`.
    val reports = IosDeliveryVerdict.entries.filter { it != IosDeliveryVerdict.CONSUMED }.map { notProven(it) } +
      notProvenMessage(proofOf(ack = null, marker = true, acks = true))
    for (report in reports) {
      assertFalse("must be a single line: $report", report.contains('\n'))
      assertEquals(
        report,
        Regex("hotswan-ios: delivery NOT consumed[^\\n]*").find("before\n$report\nafter")?.value,
      )
      // ...and it must never trip any of the IDE's success checks.
      assertFalse(report.contains("hotswan-ios: delivered"))
      assertFalse(report.contains("hotswan-ios: reloaded"))
      assertFalse(report.contains("hotswan-ios: instant reload unavailable"))
    }
  }

  @Test fun `the retry semantics the report promises are the ones the promote performs`() {
    // The promote's `consumed` flag is this verdict: only a proven consumption clears the shard's
    // `.unconsumed` record, so every refusal above must promise the re-delivery that record produces.
    val disproven =
      listOf(IosDeliveryVerdict.ENTRY_MISSING, IosDeliveryVerdict.ENTRY_THREW, IosDeliveryVerdict.EMBED_FAILED)
    for (verdict in disproven) {
      assertTrue(
        "$verdict must promise the re-delivery its `.unconsumed` record performs",
        notProven(verdict).contains("re-delivered on every following full reload"),
      )
    }
    assertTrue(
      notProvenMessage(proofOf(ack = null, marker = true, acks = true))
        .contains("re-delivered on every following full reload"),
    )
  }

  // ── fixtures ──────────────────────────────────────────────────────────────────────────────────

  private fun proofOf(ack: IosDeliveryAck?, marker: Boolean, acks: Boolean): IosDeliveryProof =
    iosDeliveryProof(
      base = "app",
      bundleId = "com.x.app",
      udid = "SIM-1",
      ack = ack,
      containerMarkerPresent = marker,
      runtimeReportsAck = acks,
    )

  private fun notProvenMessage(proof: IosDeliveryProof): String =
    (proof as? IosDeliveryProof.NotProven)?.message ?: error("expected NotProven, got $proof")

  private fun notProven(verdict: IosDeliveryVerdict): String =
    notProvenMessage(proofOf(IosDeliveryAck(verdict), marker = true, acks = true))
}
