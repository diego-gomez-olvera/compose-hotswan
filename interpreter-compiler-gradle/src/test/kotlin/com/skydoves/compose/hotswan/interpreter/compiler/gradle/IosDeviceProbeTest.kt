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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.IOS_DEVICE_PROBE_TASK_NAME
import com.skydoves.compose.hotswan.protocol.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * The iOS device transport probe, every branch, with no iPhone, no Xcode and no `iproxy`.
 *
 * The probe runs rarely, on a machine with a development-provisioned device, and its answer is taken at
 * face value. A wrong argv, a little-endian frame, a misread exit code or a silence attributed to the
 * wrong cause would yield a confident wrong answer. So every external contact goes through
 * [IosDeviceProbeHost] and is faked here, and the two things a fake cannot prove (the bytes on the wire,
 * and what a real socket does when the far end closes) are driven against a real loopback server.
 */
class IosDeviceProbeTest {

  // ── A fake host ────────────────────────────────────────────────────────────

  private class FakeProbeHost(
    val devicesJson: String? = ONE_DEVICE_JSON,
    val listResult: HotswanProcResult = HotswanProcResult(0, "", ""),
    val copyResult: HotswanProcResult = HotswanProcResult(0, "", ""),
    val portFileText: String? = null,
    val tools: Set<String> = setOf("xcrun", "iproxy"),
    val replies: List<IosProbeExchange> = listOf(SILENCE),
    val forwardAlive: Boolean = true,
    val forwardOutput: String = "",
  ) : IosDeviceProbeHost {
    val commands = mutableListOf<List<String>>()
    val deadlines = mutableListOf<Long>()
    val forwards = mutableListOf<List<String>>()
    val exchangedPorts = mutableListOf<Int>()
    val hostPorts = mutableListOf<Int>()
    var closed = 0
    var pauses = 0
    private var reply = 0
    private var nextHostPort = 49_152

    override fun today(): String = "2026-09-15"

    override fun run(command: List<String>, timeoutSec: Long): HotswanProcResult {
      commands += command
      deadlines += timeoutSec
      return if (command.contains("list")) listResult else copyResult
    }

    override fun onPath(tool: String): Boolean = tool in tools

    override fun reserveHostPort(): Int = (nextHostPort++).also { hostPorts += it }

    override fun startForward(command: List<String>): IosProbeForward {
      forwards += command
      return object : IosProbeForward {
        override fun alive(): Boolean = forwardAlive
        override fun output(): String = forwardOutput
        override fun close() {
          closed++
        }
      }
    }

    override fun exchange(hostPort: Int): IosProbeExchange {
      exchangedPorts += hostPort
      return replies[minOf(reply++, replies.size - 1)]
    }

    override fun pause(millis: Long) {
      pauses++
    }

    override fun scratchDirectory(): File = File("/hotswan-probe-scratch-that-does-not-exist")

    override fun readTextOrNull(file: File): String? = when (file.name) {
      "devicectl-devices.json" -> devicesJson
      IOS_PORT_FILE_NAME -> portFileText
      else -> null
    }
  }

  private fun probe(host: FakeProbeHost, udid: String? = null, bundleId: String? = "com.example.app", wildcard: Boolean = false) =
    probeIosDeviceTransport(udid, bundleId, wildcard, host)

  // ── Enumeration and selection ──────────────────────────────────────────────

  @Test fun `no xcrun is a named refusal, not a platform verdict`() {
    val report = probe(FakeProbeHost(tools = emptySet()))
    assertEquals(IosDeviceProbeVerdict.NOT_MEASURED, report.verdict)
    assertEquals(IosDeviceProbeRefusal.DEVICECTL_MISSING, report.refusal)
    assertTrue("must name where devicectl comes from", report.refusal!!.reason.contains("Xcode 15"))
  }

  @Test fun `an unreadable device list is refused with devicectl's own words, not reported as no device`() {
    // The distinction that matters: "devicectl could not be understood" and "no iPhone is plugged in"
    // are different problems with different remedies, and the second reads like progress.
    val host = FakeProbeHost(
      devicesJson = null,
      listResult = HotswanProcResult(64, "", "xcrun: error: unable to find utility \"devicectl\""),
    )
    val report = probe(host)
    assertEquals(IosDeviceProbeRefusal.DEVICE_ENUMERATION_FAILED, report.refusal)
    assertTrue("devicectl's own output must be quoted", report.toolOutput.contains("unable to find utility"))
    assertTrue(renderIosDeviceProbeReport(report).contains("unable to find utility"))
  }

  @Test fun `an empty device list says plainly that nothing is attached`() {
    val report = probe(FakeProbeHost(devicesJson = """{"result":{"devices":[]}}"""))
    assertEquals(IosDeviceProbeRefusal.NO_DEVICE_ATTACHED, report.refusal)
    assertTrue(report.refusal!!.reason.contains("Trust This Computer"))
  }

  @Test fun `an attached but unpaired device is its own refusal`() {
    val report = probe(FakeProbeHost(devicesJson = deviceJson(pairing = "unpaired")))
    assertEquals(IosDeviceProbeRefusal.NO_TRUSTED_DEVICE, report.refusal)
    assertEquals("the device must still be listed so the user can see it", 1, report.devices.size)
    assertTrue(renderIosDeviceProbeReport(report).contains("00008110-000A1B2C3D4E5678"))
  }

  @Test fun `two devices and no udid is refused rather than guessed`() {
    val report = probe(FakeProbeHost(devicesJson = TWO_DEVICES_JSON))
    assertEquals(IosDeviceProbeRefusal.AMBIGUOUS_DEVICE, report.refusal)
    assertEquals(2, report.devices.size)
    assertTrue(report.refusal!!.reason.contains("-PhotswanIosUdid"))
    assertTrue("nothing may be forwarded before a device is chosen", report.forwardCommand.isEmpty())
  }

  @Test fun `a named udid selects one of several, and an unknown one is not silently ignored`() {
    val chosen = probe(FakeProbeHost(devicesJson = TWO_DEVICES_JSON, replies = listOf(healthReply())), udid = "SECOND-UDID")
    assertEquals("SECOND-UDID", chosen.device?.udid)
    assertEquals(IosDeviceProbeVerdict.REPLY_ON_LOOPBACK, chosen.verdict)

    val unknown = probe(FakeProbeHost(devicesJson = TWO_DEVICES_JSON), udid = "NOT-PLUGGED-IN")
    assertEquals(IosDeviceProbeRefusal.NO_DEVICE_ATTACHED, unknown.refusal)
    assertTrue(
      "the CoreDevice identifier / usbmux UDID confusion is the likely cause and must be named",
      unknown.notes.any { it.contains("CoreDevice identifier") },
    )
  }

  @Test fun `a missing iproxy names the package it ships in and does NOT fall back to a usbmux client`() {
    val host = FakeProbeHost(tools = setOf("xcrun"))
    val report = probe(host)
    val refusal = report.refusal!!
    assertEquals(IosDeviceProbeRefusal.FORWARDER_MISSING, refusal)
    assertTrue(refusal.reason.contains("brew install libimobiledevice"))
    assertTrue("no usbmux client is written before this measurement", refusal.reason.contains("usbmux client"))
    assertTrue("nothing may be spawned once the forwarder is known missing", host.forwards.isEmpty())
  }

  // ── The forward ────────────────────────────────────────────────────────────

  @Test fun `the forward puts the HOST port first and never reuses 8601 on the host`() {
    val host = FakeProbeHost(replies = listOf(healthReply()))
    val report = probe(host)
    val forward = host.forwards.single()
    assertEquals("iproxy", forward[0])
    assertEquals("the device end is the fixed Tier 1 port", IOS_DEVICE_FIXED_PORT.toString(), forward[2])
    assertEquals(listOf("-u", "00008110-000A1B2C3D4E5678"), forward.drop(3))
    // A booted simulator, a second hotswan app or an adb forward may already own 8601 on this host; a bind
    // failure there would be reported as a platform verdict, which is the confound this avoids.
    assertNotEquals(IOS_DEVICE_FIXED_PORT.toString(), forward[1])
    assertEquals(forward[1].toInt(), report.hostPort)
    assertEquals("the forwarder must always be torn down", 1, host.closed)
  }

  @Test fun `a forward that never accepts is refused with iproxy's own output, and nothing is attributed`() {
    val host = FakeProbeHost(
      replies = listOf(IosProbeExchange.NotConnected("Connection refused")),
      forwardAlive = false,
      forwardOutput = "ERROR: Device 00008110 not found!",
    )
    val report = probe(host)
    assertEquals(IosDeviceProbeVerdict.NOT_MEASURED, report.verdict)
    assertEquals(IosDeviceProbeRefusal.FORWARD_NOT_ESTABLISHED, report.refusal)
    assertTrue(report.toolOutput.contains("not found"))
    assertTrue("a dead forwarder must be said so", report.notes.any { it.contains("exited before") })
    // The load-bearing half: a transport that was never established says nothing about usbmux policy.
    assertFalse(renderIosDeviceProbeReport(report).contains("usbmux relay to third-party ports is closed"))
    assertTrue("the port file must not be blamed for a dead forward", host.commands.none { it.contains("copy") })
  }

  @Test fun `the retry loop is finite and stops as soon as something answers`() {
    val stubborn = FakeProbeHost(replies = listOf(IosProbeExchange.NotConnected("not up yet")))
    probe(stubborn)
    assertTrue("the loop must be bounded", stubborn.exchangedPorts.size <= IOS_PROBE_FORWARD_READY_ATTEMPTS)
    assertTrue("a not-yet-bound forward is retried at least once", stubborn.exchangedPorts.size > 1)

    val prompt = FakeProbeHost(replies = listOf(healthReply()))
    probe(prompt)
    assertEquals("a reply must end the loop immediately", 1, prompt.exchangedPorts.size)
    assertEquals("and must cost no sleep at all", 0, prompt.pauses)
  }

  // ── Verdict 1: a reply ─────────────────────────────────────────────────────

  @Test fun `a 0x1E reply on 8601 is the loopback verdict, verbatim, with the loopback derivation`() {
    val host = FakeProbeHost(replies = listOf(healthReply("""{"containedCount":0,"reloadGeneration":3}""")))
    val report = probe(host)

    assertEquals(IosDeviceProbeVerdict.REPLY_ON_LOOPBACK, report.verdict)
    assertNull("a verdict is not a refusal", report.refusal)
    assertEquals(IosProbePortSource.FIXED_8601, report.portSource)
    assertEquals(IOS_DEVICE_FIXED_PORT, report.devicePort)
    assertTrue("Tier 1 must not read the port file when 8601 answers", host.commands.none { it.contains("copy") })

    val text = renderIosDeviceProbeReport(report)
    assertTrue(
      "the verdict's conclusion, verbatim, so a result can be pasted as is",
      text.contains("Reply, arriving on loopback -> the app needs no change at all; only a host-side transport client is missing."),
    )
    // The claim that makes the verdict worth anything: loopback is derived from the runtime's bind, and the
    // report must show its work rather than assert it.
    assertTrue(text.contains("HOTSWAN_LOOPBACK_ADDR"))
    assertTrue(text.contains("0x0100007F"))
    assertTrue(text.contains("PASTEABLE SUMMARY"))
    assertTrue(text.contains("2026-09-15"))
    assertTrue("the payload the device sent must be shown", text.contains("reloadGeneration"))
  }

  @Test fun `the second-stage flag is the ONLY way to reach the non-loopback verdict`() {
    val stock = probe(FakeProbeHost(replies = listOf(healthReply())))
    assertEquals(IosDeviceProbeVerdict.REPLY_ON_LOOPBACK, stock.verdict)

    val widened = probe(FakeProbeHost(replies = listOf(healthReply())), wildcard = true)
    assertEquals(IosDeviceProbeVerdict.REPLY_FROM_NON_LOOPBACK, widened.verdict)
    val text = renderIosDeviceProbeReport(widened)
    assertTrue(text.contains("the app must bind 0.0.0.0"))
    assertTrue(text.contains("applying the plugin is all a consumer has to do"))
    assertTrue("it must say a lone wildcard reply proves nothing on its own", text.contains("STOCK build was silent"))
    assertTrue(pasteableIosProbeLine(widened).contains("second-stage run"))
  }

  @Test fun `a reply that is not 0x1E is a foreign responder, not a verdict`() {
    val host = FakeProbeHost(replies = listOf(IosProbeExchange.Replied(0x16, "{}", "127.0.0.1:1 -> 127.0.0.1:2")))
    val report = probe(host)
    assertEquals(IosDeviceProbeVerdict.NOT_MEASURED, report.verdict)
    assertEquals(IosDeviceProbeRefusal.FOREIGN_REPLY, report.refusal)
    assertTrue("the frame it did answer with must be reported", renderIosDeviceProbeReport(report).contains("0x16"))
  }

  // ── Verdict 3: silence, and everything it must not be confused with ────────

  @Test fun `silence with no bundle id is unattributable and refuses instead of concluding`() {
    val report = probe(FakeProbeHost(), bundleId = "   ")
    assertEquals(IosDeviceProbeVerdict.NOT_MEASURED, report.verdict)
    assertEquals(IosDeviceProbeRefusal.BUNDLE_ID_UNKNOWN, report.refusal)
    assertFalse(renderIosDeviceProbeReport(report).contains("usbmux relay to third-party ports is closed"))
  }

  @Test fun `silence from an app that was never proven to be listening is NOT the no-reply verdict`() {
    // The false negative this file is built to avoid: an app that is simply not running must not be
    // reported as "Apple closed the relay".
    val host = FakeProbeHost(copyResult = HotswanProcResult(1, "", "no such application"))
    val report = probe(host)
    assertEquals(IosDeviceProbeVerdict.NOT_MEASURED, report.verdict)
    assertEquals(IosDeviceProbeRefusal.APP_NOT_PROVEN_LISTENING, report.refusal)
    assertTrue(report.notes.any { it.contains("exited 1") })
    assertTrue(report.refusal!!.reason.contains("unattributable"))
  }

  @Test fun `a port file naming -1 is the app's own bind failure, reported as such`() {
    val report = probe(FakeProbeHost(portFileText = "-1\nimage=0x7f8e04@App.debug.dylib\n"))
    assertEquals(IosDeviceProbeRefusal.APP_NOT_PROVEN_LISTENING, report.refusal)
    assertTrue(
      "a -1 is an app-side fault and must never be read as a transport verdict",
      report.notes.any { it.contains("bind FAILED") },
    )
  }

  @Test fun `silence from an app provably listening on the forwarded port IS the no-reply verdict`() {
    val host = FakeProbeHost(portFileText = "8601\n")
    val report = probe(host)

    assertEquals(IosDeviceProbeVerdict.NO_REPLY, report.verdict)
    assertNull(report.refusal)
    assertEquals(IOS_DEVICE_FIXED_PORT, report.devicePort)
    assertTrue(
      "the port file is what makes the silence attributable",
      report.notes.any { it.contains("The app IS listening") },
    )
    val text = renderIosDeviceProbeReport(report)
    assertTrue(
      text.contains(
        "No reply -> usbmux relay to third-party ports is closed; the only remaining path is a " +
          "devicectl file-drop at seconds per reload.",
      ),
    )
    // The correction must travel with the verdict, or the verdict overstates itself.
    assertTrue(text.contains("WHAT THIS RESULT CANNOT TELL APART"))
    assertTrue(text.contains("-PhotswanIosProbeWildcardBind=true"))
    assertTrue(text.contains("PASTEABLE SUMMARY"))
  }

  @Test fun `a port file naming a different port re-forwards onto it and says which path was used`() {
    val host = FakeProbeHost(portFileText = "8605\n", replies = listOf(SILENCE, healthReply()))
    val report = probe(host)

    assertEquals(IosDeviceProbeVerdict.REPLY_ON_LOOPBACK, report.verdict)
    assertEquals(IosProbePortSource.PORT_FILE, report.portSource)
    assertEquals(8605, report.devicePort)
    assertEquals(listOf("8601", "8605"), host.forwards.map { it[2] })
    assertEquals("each attempt gets its own forwarder, and each is closed", 2, host.closed)
    assertTrue(renderIosDeviceProbeReport(report).contains("devicectl device copy from"))
    assertTrue("a port past 8601 on a device is unexpected and asks to be reported", report.notes.any { it.contains("Please report it") })
  }

  @Test fun `the port-file copy names the app data container and the port file`() {
    val host = FakeProbeHost(portFileText = "8601\n")
    probe(host)
    val copy = host.commands.single { it.contains("copy") }
    assertEquals(listOf("xcrun", "devicectl", "device", "copy", "from"), copy.take(5))
    assertEquals("com.example.app", copy[copy.indexOf("--domain-identifier") + 1])
    assertEquals(IOS_PORT_FILE_RELATIVE_PATH, copy[copy.indexOf("--source") + 1])
  }

  // ── Bounds and honesty, everywhere ─────────────────────────────────────────

  @Test fun `every spawn carries a positive bounded deadline`() {
    val host = FakeProbeHost(portFileText = "8601\n")
    probe(host)
    assertEquals(listOf(IOS_PROBE_LIST_TIMEOUT_SEC, IOS_PROBE_COPY_TIMEOUT_SEC), host.deadlines)
    assertTrue("a wedged device must never hang a build", host.deadlines.all { it in 1..120 })
  }

  @Test fun `no branch of the report may read like a hot reload happened`() {
    val reports = listOf(
      probe(FakeProbeHost(replies = listOf(healthReply()))),
      probe(FakeProbeHost(portFileText = "8601\n")),
      probe(FakeProbeHost(tools = emptySet())),
      probe(FakeProbeHost(devicesJson = """{"result":{"devices":[]}}""")),
    )
    for (report in reports) {
      val text = renderIosDeviceProbeReport(report)
      assertTrue("every branch must say it measured rather than reloaded", text.contains("a MEASUREMENT, not a reload"))
      for (lie in listOf("reloaded", "hot-reload support", "instantly", "no rebuild needed")) {
        assertFalse("`$lie` must never appear — got:\n$text", text.contains(lie))
      }
    }
  }

  @Test fun `an unmeasured run publishes no pasteable line`() {
    // A refusal must not ship a paste-ready sentence, or a non-result reads as a result.
    assertFalse(renderIosDeviceProbeReport(probe(FakeProbeHost(tools = emptySet()))).contains("PASTEABLE SUMMARY"))
  }

  // ── devicectl's JSON ───────────────────────────────────────────────────────

  @Test fun `the enumerator asks devicectl for JSON, not the human table`() {
    val command = devicectlListDevicesCommand("/tmp/d.json")
    assertEquals(listOf("xcrun", "devicectl", "list", "devices", "--json-output", "/tmp/d.json"), command)
  }

  @Test fun `the parser reads the usbmux udid, not the CoreDevice identifier`() {
    // Getting this wrong builds an `iproxy -u <uuid>` that targets nothing and reports a silence.
    val devices = parseDevicectlDevices(ONE_DEVICE_JSON)!!
    val device = devices.single()
    assertEquals("00008110-000A1B2C3D4E5678", device.udid)
    assertFalse("the CoreDevice identifier must never be used as a UDID", device.udid.contains("CORE-DEVICE"))
    assertEquals("Jane's iPhone", device.name)
    assertEquals("iPhone 15 Pro", device.model)
    assertEquals("17.5.1", device.osVersion)
    assertTrue(device.paired)
    assertTrue(device.wired)
  }

  @Test fun `the parser drops non-iOS devices and devices with no recoverable udid`() {
    val devices = parseDevicectlDevices(MIXED_PLATFORM_JSON)!!
    assertEquals(listOf("00008110-000A1B2C3D4E5678"), devices.map { it.udid })
  }

  @Test fun `a udid is recovered from potentialHostnames when hardwareProperties has none`() {
    val devices = parseDevicectlDevices(HOSTNAME_ONLY_JSON)!!
    assertEquals("00008030-000A0B0C0D0E0F10", devices.single().udid)
  }

  @Test fun `a document that is not a device list parses to null, which is not an empty list`() {
    assertNull(parseDevicectlDevices("not json at all"))
    assertNull(parseDevicectlDevices("""{"error":"boom"}"""))
    assertEquals(emptyList<IosProbeDevice>(), parseDevicectlDevices("""{"result":{"devices":[]}}"""))
  }

  @Test fun `an unreported pairing state does not block, but an explicit non-paired one does`() {
    assertTrue(IosProbeDevice(udid = "u").paired)
    assertTrue(IosProbeDevice(udid = "u", pairingState = "paired").paired)
    assertFalse(IosProbeDevice(udid = "u", pairingState = "unpaired").paired)
  }

  @Test fun `a network-attached device is called out because iproxy rides USB`() {
    val report = probe(FakeProbeHost(devicesJson = deviceJson(transport = "network"), replies = listOf(healthReply())))
    assertTrue(report.notes.any { it.contains("usbmux/USB") })
  }

  @Test fun `developer mode being off is called out before the port-file half needs it`() {
    val report = probe(FakeProbeHost(devicesJson = deviceJson(developerMode = "disabled"), replies = listOf(healthReply())))
    assertTrue(report.notes.any { it.contains("Developer Mode") })
  }

  // ── The wire, against a real socket ────────────────────────────────────────

  @Test fun `the probe writes 0x1D with a big-endian zero size and reads a 0x1E frame back`() {
    // The one thing a fake cannot check. A little-endian size, a missing header byte or a 4-byte write would
    // all be invisible to every test above and would make the real measurement fail as "no reply".
    var request = ByteArray(0)
    val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    val serving = thread(isDaemon = true) {
      server.accept().use { socket ->
        val input = DataInputStream(socket.getInputStream())
        request = ByteArray(5).also { input.readFully(it) }
        val payload = """{"containedCount":0}""".toByteArray(Charsets.UTF_8)
        DataOutputStream(socket.getOutputStream()).apply {
          writeByte(Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_RESPONSE.toInt())
          writeInt(payload.size)
          write(payload)
          flush()
        }
      }
    }
    val exchange = server.use { RealIosDeviceProbeHost.exchange(it.localPort) }
    serving.join(5_000)

    assertEquals(
      "the frame type must be 0x1D",
      Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST.toInt(),
      request[0].toInt(),
    )
    assertEquals(
      "…followed by a 4-byte BIG-ENDIAN zero length, which is what the device's reader expects",
      listOf<Byte>(0, 0, 0, 0),
      request.drop(1),
    )
    val replied = exchange as IosProbeExchange.Replied
    assertEquals(0x1E, replied.frameType)
    assertEquals("""{"containedCount":0}""", replied.payload)
    assertTrue("the host-side socket pair is evidence the forward carried traffic", replied.hostSocket.contains("->"))
  }

  @Test fun `a far end that accepts and closes is distinguished from one that never accepted`() {
    // These two are the difference between "iproxy relayed and the device refused" and "iproxy is not
    // there", i.e. between a policy verdict and a setup problem.
    val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    thread(isDaemon = true) { server.accept().close() }
    val closed = server.use { RealIosDeviceProbeHost.exchange(it.localPort) }
    assertTrue("got $closed", closed is IosProbeExchange.ClosedWithoutReply)

    val deadPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
    assertTrue(RealIosDeviceProbeHost.exchange(deadPort) is IosProbeExchange.NotConnected)
  }

  @Test fun `an absurd declared frame size is rejected rather than allocated`() {
    val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    thread(isDaemon = true) {
      server.accept().use { socket ->
        DataInputStream(socket.getInputStream()).readFully(ByteArray(5))
        DataOutputStream(socket.getOutputStream()).apply {
          writeByte(0x1E)
          writeInt(Int.MAX_VALUE)
          flush()
        }
      }
    }
    val exchange = server.use { RealIosDeviceProbeHost.exchange(it.localPort) }
    assertTrue("got $exchange", exchange is IosProbeExchange.ClosedWithoutReply)
  }

  // ── The premise the whole verdict rests on ─────────────────────────────────

  @Test fun `the runtime still binds loopback ONLY, which is what makes a reply proof of loopback`() {
    // The loopback verdict does not observe the device-side peer (nothing on this wire reports it); it
    // derives it from this line of the Kotlin/Native runtime: a listener bound to 127.0.0.1 alone cannot
    // accept a connection delivered to any other address of the device. Widen that bind and the derivation
    // silently becomes false while the probe keeps printing it, so the premise is pinned against the runtime
    // source.
    //
    // `hotswan-ios` is a separate Gradle build, so the constant cannot be shared; the file is declared as an
    // input of this test task in build.gradle.kts so a change to it re-runs this.
    val runtimeSource = File(
      "../hotswan-ios/interpreter-runtime-native/src/appleMain/kotlin/com/skydoves/compose/hotswan/" +
        "reload/HotSwanIosSocketServer.kt",
    )
    assertTrue("runtime source not found at ${runtimeSource.absolutePath}", runtimeSource.isFile)
    val text = runtimeSource.readText()
    assertTrue(
      "the loopback constant the report quotes must still be 127.0.0.1 in network byte order",
      text.contains("HOTSWAN_LOOPBACK_ADDR: UInt = 0x0100007Fu"),
    )
    assertTrue(
      "…and it must still be the address the socket actually binds",
      text.contains("addr.sin_addr.s_addr = HOTSWAN_LOOPBACK_ADDR"),
    )
    assertFalse(
      "a wildcard bind would make every A-verdict this probe prints unsound",
      text.contains("INADDR_ANY") || text.contains("s_addr = 0u"),
    )
    // The report must quote the same two facts, or the derivation is asserted rather than shown.
    assertTrue(LOOPBACK_DERIVATION.contains("HOTSWAN_LOOPBACK_ADDR"))
    assertTrue(LOOPBACK_DERIVATION.contains("0x0100007F"))
  }

  // ── Wiring: reachable by an honest name, and part of nothing ───────────────

  @Test fun `the probe is registered under an honest name and is wired into no reload path`() {
    assertEquals("hotswanIosDeviceProbe", IOS_DEVICE_PROBE_TASK_NAME)
    val plugin = File(
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/" +
        "InterpreterCompilerGradlePlugin.kt",
    )
    assertTrue("plugin source not found at ${plugin.absolutePath}", plugin.isFile)
    val text = plugin.readText()
    // Both names: the reload-shaped one a developer who pressed Run already knows, and the descriptive one a
    // developer setting out to run the probe could guess.
    assertTrue("the honest name must be registered", text.contains("      IOS_DEVICE_PROBE_TASK_NAME,"))
    assertTrue(
      "…and so must the reload-shaped name the IDE and a developer already reach for",
      text.contains("      iosFastReloadTaskName(targetName),"),
    )
    // A hardware measurement that Gradle may report up-to-date is a stale verdict with a fresh timestamp.
    assertTrue(text.contains("task.outputs.upToDateWhen { false }"))
    // The claim in this task's own KDoc: nothing depends on it. A `dependsOn` naming it would make the
    // diagnostic part of a build, which is the one thing it must never become.
    assertFalse(
      "no task may depend on the probe",
      text.contains("dependsOn(IOS_DEVICE_PROBE_TASK_NAME)") ||
        text.contains("dependsOn(\"hotswanIosDeviceProbe\")"),
    )
    // The call sites break the line after `(`; the declaration does not. Two, and only two.
    assertEquals(
      "the probe task may be registered by exactly these two call sites and nowhere else",
      2,
      Regex("registerIosDeviceProbeTask\\(\\n").findAll(text).count(),
    )
  }

  // ── Fixtures ───────────────────────────────────────────────────────────────

  private companion object {
    val SILENCE: IosProbeExchange = IosProbeExchange.ClosedWithoutReply("closed by peer", "127.0.0.1:1 -> 127.0.0.1:2")

    fun healthReply(payload: String = """{"containedCount":0,"reloadGeneration":0}"""): IosProbeExchange =
      IosProbeExchange.Replied(
        Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_RESPONSE.toInt(),
        payload,
        "127.0.0.1:52341 -> 127.0.0.1:49152",
      )

    fun deviceJson(
      udid: String = "00008110-000A1B2C3D4E5678",
      pairing: String = "paired",
      transport: String = "wired",
      developerMode: String = "enabled",
    ): String = """
      {"result":{"devices":[
        {"identifier":"CORE-DEVICE-UUID-0001",
         "hardwareProperties":{"udid":"$udid","platform":"iOS","marketingName":"iPhone 15 Pro","productType":"iPhone16,1"},
         "deviceProperties":{"name":"Jane's iPhone","osVersionNumber":"17.5.1","developerModeStatus":"$developerMode"},
         "connectionProperties":{"pairingState":"$pairing","transportType":"$transport","tunnelState":"connected"}}
      ]}}
    """.trimIndent()

    val ONE_DEVICE_JSON: String = deviceJson()

    val TWO_DEVICES_JSON: String = """
      {"result":{"devices":[
        {"hardwareProperties":{"udid":"00008110-000A1B2C3D4E5678","platform":"iOS","marketingName":"iPhone 15 Pro"},
         "deviceProperties":{"name":"Jane's iPhone"},
         "connectionProperties":{"pairingState":"paired","transportType":"wired"}},
        {"hardwareProperties":{"udid":"SECOND-UDID","platform":"iOS","marketingName":"iPhone 13"},
         "deviceProperties":{"name":"Spare"},
         "connectionProperties":{"pairingState":"paired","transportType":"wired"}}
      ]}}
    """.trimIndent()

    val MIXED_PLATFORM_JSON: String = """
      {"result":{"devices":[
        {"hardwareProperties":{"udid":"WATCH-UDID","platform":"watchOS"},"connectionProperties":{"pairingState":"paired"}},
        {"hardwareProperties":{"platform":"iOS"},"connectionProperties":{"pairingState":"paired"}},
        {"hardwareProperties":{"udid":"00008110-000A1B2C3D4E5678","platform":"iOS"},
         "connectionProperties":{"pairingState":"paired"}}
      ]}}
    """.trimIndent()

    val HOSTNAME_ONLY_JSON: String = """
      {"result":{"devices":[
        {"hardwareProperties":{"platform":"iOS"},
         "connectionProperties":{"pairingState":"paired",
          "potentialHostnames":["00008030-000A0B0C0D0E0F10.coredevice.local"]}}
      ]}}
    """.trimIndent()
  }
}
