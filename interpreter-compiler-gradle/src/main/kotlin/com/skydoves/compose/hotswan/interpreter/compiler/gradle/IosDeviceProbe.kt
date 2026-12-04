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

import com.skydoves.compose.hotswan.protocol.Protocol
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.time.LocalDate

/**
 * The iOS device transport probe: a runnable experiment for the one platform question device reload depends on.
 *
 * > Does usbmux still relay a TCP connection to an arbitrary listening port inside a third-party app on current iOS,
 * > and does the device-side leg arrive on `127.0.0.1`?
 *
 * It performs no reload, is wired into no reload path, claims no device support, and changes no wire format: the
 * `0x1D`/`0x1E` health pair it sends already exists ([Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST]) and needs nothing
 * from the app beyond its reload server being up. [IosDeviceReload]'s refusal is unchanged.
 *
 * The device-side peer address is not observable from the host (nothing on this wire reports it, and the host's socket
 * only sees `iproxy` on its own loopback), so loopback delivery is derived: `HotSwanIosSocketServer` binds
 * `HOTSWAN_LOOPBACK_ADDR` (`0x0100007F`, i.e. `127.0.0.1`) and nothing else, and a loopback-only listener cannot accept
 * a connection delivered to any other address. So:
 *  - a `0x1E` reply means the device-side leg arrived on `127.0.0.1`;
 *  - no reply from an app that is provably listening means the relay did not deliver to loopback, which covers both
 *    "delivered elsewhere" and "relay closed", because an unmodified app can never answer a non-loopback delivery.
 *    Separating them needs the second-stage (wildcard-bind) experiment the report names.
 *
 * Every branch either produces a verdict with its evidence or a named refusal saying the measurement did not run.
 * "No reply" is only a verdict when the app was independently proven to be listening on the forwarded port; otherwise
 * a stopped app would read as a closed platform.
 *
 * The orchestration, argv, frame bytes and refusals are unit-tested; the platform answer itself requires hardware.
 */

/** The relative path inside the app's data container that the KN server publishes its port to. */
internal const val IOS_PORT_FILE_RELATIVE_PATH: String = "Documents/hotswan_v2_port"

/** The file name [IOS_PORT_FILE_RELATIVE_PATH] lands under when `devicectl` copies into a directory. */
internal const val IOS_PORT_FILE_NAME: String = "hotswan_v2_port"

/**
 * The device's port is fixed at 8601 and is tried first.
 *
 * The runtime's `8601..8620` scan exists because a warm restart `dlopen`s a second Kotlin image whose server binds the
 * next free port. There is no `dlopen` on a device, so nothing pushes the bind past the first port. The port file is
 * still read when this misses, both to recover a different port and because a successful read independently proves the
 * app is running.
 */
internal const val IOS_DEVICE_FIXED_PORT: Int = 8601

/** `xcrun devicectl list devices` deadline. The first run after a reboot pays a CoreDevice handshake. */
internal const val IOS_PROBE_LIST_TIMEOUT_SEC: Long = 25

/** `xcrun devicectl device copy from` deadline. A container copy crosses the whole device link. */
internal const val IOS_PROBE_COPY_TIMEOUT_SEC: Long = 45

/** How long the host waits for `iproxy` to bind its local end before calling the forward dead. */
internal const val IOS_PROBE_FORWARD_READY_ATTEMPTS: Int = 12

/** Pause between the attempts above. 12 x 200 ms = 2.4 s, on top of each attempt's connect timeout. */
internal const val IOS_PROBE_FORWARD_READY_BACKOFF_MS: Long = 200

/** Connect deadline for one health exchange. The far end is `iproxy` on this host's own loopback. */
internal const val IOS_PROBE_CONNECT_TIMEOUT_MS: Int = 1_500

/**
 * Read deadline for one health exchange. Generous relative to the simulator's 700 ms ([pollIosReloadHealth]): the round
 * trip crosses usbmuxd and the USB link, and timing out on a slow but working relay would wrongly report "no reply".
 */
internal const val IOS_PROBE_READ_TIMEOUT_MS: Int = 4_000

/** The Gradle property that arms the second-stage experiment. See [IosDeviceProbeVerdict]. */
internal const val PROP_IOS_PROBE_WILDCARD_BIND: String = "hotswanIosProbeWildcardBind"

// ── The verdict ──────────────────────────────────────────────────────────────────────────────────────

/**
 * The probe verdict, with a fixed headline and the conclusion each outcome implies.
 *
 * [REPLY_FROM_NON_LOOPBACK] is reachable only through the second-stage experiment, because the shipped app binds
 * loopback only, so a non-loopback delivery produces silence rather than a reply. To separate it from [NO_REPLY],
 * rebuild the app with the runtime's `HOTSWAN_LOOPBACK_ADDR` bind widened to `INADDR_ANY` and re-run with
 * `-P[PROP_IOS_PROBE_WILDCARD_BIND]=true`; a reply then, where the stock build was silent, can only mean
 * non-loopback delivery.
 */
internal enum class IosDeviceProbeVerdict(val headline: String, val planBullet: String) {

  /** A reply over loopback. */
  REPLY_ON_LOOPBACK(
    "REPLY, ARRIVING ON LOOPBACK",
    "Reply, arriving on loopback -> the app needs no change at all; only a host-side transport client is missing.",
  ),

  /** A reply to a non-loopback address; only the wildcard-bind rebuild can produce it. */
  REPLY_FROM_NON_LOOPBACK(
    "REPLY FROM A NON-LOOPBACK ADDRESS",
    "Reply from a non-loopback address -> the app must bind 0.0.0.0, which drags in iOS Local Network " +
      "privacy: a consumer Info.plist edit and a permission prompt. That collides head-on with " +
      "the rule that applying the plugin is all a consumer has to do, and changes the recommendation.",
  ),

  /** No reply from an app proven to be listening. */
  NO_REPLY(
    "NO REPLY",
    "No reply -> usbmux relay to third-party ports is closed; the only remaining path is a devicectl " +
      "file-drop at seconds per reload.",
  ),

  /** Not a verdict: the measurement did not run, and [IosDeviceProbeRefusal] says why. */
  NOT_MEASURED(
    "NOT MEASURED",
    "The probe did not reach the point where the question is answerable. This is NOT the no-reply " +
      "result — nothing here says anything about usbmux.",
  ),
}

/**
 * Why a run produced no verdict. Each reason is actionable, and none may read like a result.
 */
internal enum class IosDeviceProbeRefusal(val reason: String) {

  DEVICECTL_MISSING(
    "`xcrun devicectl` is not available on this machine. It ships with Xcode 15 and later — install " +
      "Xcode and select it with `sudo xcode-select -s /Applications/Xcode.app`.",
  ),

  DEVICE_ENUMERATION_FAILED(
    "`xcrun devicectl list devices` did not produce a device list this probe could read. Its own output " +
      "is quoted below; run the command by hand to see it in full.",
  ),

  NO_DEVICE_ATTACHED(
    "no iOS device is attached. Plug an iPhone in over USB, unlock it, and answer Trust This Computer.",
  ),

  NO_TRUSTED_DEVICE(
    "an iOS device is attached but none is paired (trusted). Unlock the device and answer Trust This " +
      "Computer, then re-run. Without pairing neither usbmux nor devicectl can reach it.",
  ),

  AMBIGUOUS_DEVICE(
    "more than one iOS device is attached and none was named. Re-run with " +
      "`-PhotswanIosUdid=<udid>` choosing one of the devices listed above.",
  ),

  FORWARDER_MISSING(
    "`iproxy` is not on your PATH. It ships with libimobiledevice, NOT with Xcode: " +
      "`brew install libimobiledevice`. This probe deliberately does not implement a usbmux client of " +
      "its own — none is written before this measurement decides whether it is worth " +
      "writing.",
  ),

  FORWARD_NOT_ESTABLISHED(
    "`iproxy` never accepted a connection on its local end, so nothing was ever asked of the device. " +
      "Its own output is quoted below — that is where a bad UDID, a busy host port or a usbmuxd refusal " +
      "appears.",
  ),

  APP_NOT_PROVEN_LISTENING(
    "nothing answered, and this probe could NOT independently prove the app was listening — so the " +
      "silence is unattributable and is NOT reported as a closed relay. Launch the " +
      "hotswan-enabled app on the device, leave it in the foreground, and re-run.",
  ),

  BUNDLE_ID_UNKNOWN(
    "nothing answered on the fixed port and no bundle id was resolvable, so the port file could not be " +
      "read and the silence cannot be attributed. Re-run with `-PhotswanIosBundleId=<bundle-id>`.",
  ),

  FOREIGN_REPLY(
    "something on the device answered, but not with a 0x1E reload-health frame. The relay DID reach a " +
      "third-party port — which is most of the good news — but the responder is not a current HotSwan " +
      "reload server, so it cannot settle the loopback question. Check that the app on the device is " +
      "the build you just made.",
  ),
}

/**
 * Which port strategy produced the port that was forwarded.
 *
 * [UNCONFIRMED] is not a third strategy: 8601 was tried and the run stopped before anything confirmed it was the port
 * the app bound, so claiming the fixed-port strategy would claim a confirmation the run never obtained.
 */
internal enum class IosProbePortSource(val label: String) {
  UNCONFIRMED("assumed — Tier 1's fixed port, never confirmed against the app's port file"),
  FIXED_8601("Tier 1, the fixed device port — tried first"),
  PORT_FILE("the app's own port file, copied out with `devicectl device copy from`"),
}

// ── The seam ──────────────────────────────────────────────────────────────────────────────────────

/**
 * Every way this file touches the outside world, in one injected interface.
 *
 * A source-scanning contract test could not see a wrong argv, a mishandled exit code or a frame written little-endian.
 * [RealIosDeviceProbeHost] is the only production implementation; the tests drive every branch through a fake, with no
 * iPhone, Xcode or `iproxy`.
 */
internal interface IosDeviceProbeHost {

  /** Today, as `YYYY-MM-DD`. Part of the seam so the summary line is deterministic under test. */
  fun today(): String

  /** One short-lived command, bounded. */
  fun run(command: List<String>, timeoutSec: Long): HotswanProcResult

  /** Is [tool] an executable file on `PATH`? */
  fun onPath(tool: String): Boolean

  /**
   * A host port nothing is listening on.
   *
   * Not 8601: a booted simulator session, a second HotSwan app or an `adb forward` may already own it on this host, and
   * a failed bind would be reported as a platform verdict. The device side is still 8601; only the host end floats.
   */
  fun reserveHostPort(): Int

  /** Start the long-lived forwarder. The handle must be closed by the caller. */
  fun startForward(command: List<String>): IosProbeForward

  /** One `0x1D` -> `0x1E` exchange against `127.0.0.1:[hostPort]`. Never throws. */
  fun exchange(hostPort: Int): IosProbeExchange

  /** Sleep, in the seam so the retry loop costs a test nothing. */
  fun pause(millis: Long)

  /** A directory this run may write into. */
  fun scratchDirectory(): File

  /** [file]'s text, or null when it is absent or unreadable. */
  fun readTextOrNull(file: File): String?
}

/** A running forwarder process. [output] is where usbmuxd's own refusals surface. */
internal interface IosProbeForward : AutoCloseable {
  fun alive(): Boolean
  fun output(): String
  override fun close()
}

/** What one health exchange produced. */
internal sealed interface IosProbeExchange {

  /** A whole frame came back. [frameType] is compared against `0x1E` by the caller, not here. */
  data class Replied(val frameType: Int, val payload: String, val hostSocket: String) : IosProbeExchange

  /** The host end connected and then the stream ended with no frame: the forwarder's far end refused. */
  data class ClosedWithoutReply(val detail: String, val hostSocket: String) : IosProbeExchange

  /** The host could not even reach the forwarder's local end. */
  data class NotConnected(val detail: String) : IosProbeExchange
}

// ── The report ────────────────────────────────────────────────────────────────────────────────────

/** One iOS device as `devicectl` describes it. Fields degrade to `""` rather than failing the parse. */
internal data class IosProbeDevice(
  val udid: String,
  val name: String = "",
  val model: String = "",
  val osVersion: String = "",
  val pairingState: String = "",
  val transportType: String = "",
  val tunnelState: String = "",
  val developerMode: String = "",
) {
  /** Paired, or a runtime too old to say. An explicit non-paired value is the only thing that blocks. */
  val paired: Boolean get() = pairingState.isBlank() || pairingState.equals("paired", ignoreCase = true)

  /** `iproxy` rides usbmux over USB; a network-only device is a different transport and is called out. */
  val wired: Boolean get() = transportType.isBlank() || transportType.equals("wired", ignoreCase = true)

  fun describe(): String = buildString {
    append(name.ifBlank { "<unnamed>" })
    if (model.isNotBlank()) append(" ($model)")
    if (osVersion.isNotBlank()) append(" iOS $osVersion")
    append(" udid=").append(udid)
  }
}

/** The whole outcome of one probe run: the verdict, and every fact that produced it. */
internal data class IosDeviceProbeReport(
  val verdict: IosDeviceProbeVerdict,
  val refusal: IosDeviceProbeRefusal? = null,
  val device: IosProbeDevice? = null,
  val devices: List<IosProbeDevice> = emptyList(),
  val portSource: IosProbePortSource = IosProbePortSource.UNCONFIRMED,
  val devicePort: Int? = null,
  val hostPort: Int? = null,
  val forwardCommand: List<String> = emptyList(),
  val replyPayload: String? = null,
  val replyFrameType: Int? = null,
  val notes: List<String> = emptyList(),
  val toolOutput: String = "",
  val date: String = "",
  val wildcardBindAssumed: Boolean = false,
) {
  /** True only for the three real verdicts. */
  val measured: Boolean get() = verdict != IosDeviceProbeVerdict.NOT_MEASURED
}

// ── The orchestrator ──────────────────────────────────────────────────────────────────────────────

/**
 * Runs the transport probe end to end and returns what happened.
 *
 * Bounded in every branch: every spawn has a deadline, every socket has a connect and a read timeout, the retry loop is
 * finite, and the forwarder is closed in a `finally`. A wedged device costs a bounded number of seconds and then
 * reports a named refusal. Never throws, so it cannot fail a build.
 */
internal fun probeIosDeviceTransport(
  requestedUdid: String?,
  bundleId: String?,
  wildcardBindAssumed: Boolean = false,
  host: IosDeviceProbeHost = RealIosDeviceProbeHost,
): IosDeviceProbeReport {
  val date = runCatching { host.today() }.getOrDefault("")
  fun refuse(
    refusal: IosDeviceProbeRefusal,
    devices: List<IosProbeDevice> = emptyList(),
    device: IosProbeDevice? = null,
    notes: List<String> = emptyList(),
    toolOutput: String = "",
    portSource: IosProbePortSource = IosProbePortSource.UNCONFIRMED,
    devicePort: Int? = null,
    hostPort: Int? = null,
    forwardCommand: List<String> = emptyList(),
    replyFrameType: Int? = null,
  ) = IosDeviceProbeReport(
    verdict = IosDeviceProbeVerdict.NOT_MEASURED,
    refusal = refusal,
    device = device,
    devices = devices,
    portSource = portSource,
    devicePort = devicePort,
    hostPort = hostPort,
    forwardCommand = forwardCommand,
    replyFrameType = replyFrameType,
    notes = notes,
    toolOutput = toolOutput,
    date = date,
    wildcardBindAssumed = wildcardBindAssumed,
  )

  // 1. Enumerate. `devicectl` first, since it ships with Xcode; `iproxy` is required only once there is a device to
  //    forward to.
  if (!host.onPath("xcrun")) return refuse(IosDeviceProbeRefusal.DEVICECTL_MISSING)
  val scratch = runCatching { host.scratchDirectory() }.getOrNull()
    ?: return refuse(IosDeviceProbeRefusal.DEVICE_ENUMERATION_FAILED, toolOutput = "no writable scratch directory")
  val listJson = File(scratch, "devicectl-devices.json")
  val listed = host.run(devicectlListDevicesCommand(listJson.path), IOS_PROBE_LIST_TIMEOUT_SEC)
  val devices = host.readTextOrNull(listJson)?.let(::parseDevicectlDevices)
    ?: return refuse(
      IosDeviceProbeRefusal.DEVICE_ENUMERATION_FAILED,
      toolOutput = (listed.out + "\n" + listed.err).trim(),
    )
  if (devices.isEmpty()) return refuse(IosDeviceProbeRefusal.NO_DEVICE_ATTACHED, toolOutput = listed.err.trim())

  // 2. Select. A named UDID wins; otherwise only a single attached device is unambiguous, and the probe never guesses.
  val wanted = requestedUdid?.trim().orEmpty()
  val candidates = if (wanted.isEmpty()) devices else devices.filter { it.udid.equals(wanted, ignoreCase = true) }
  if (candidates.isEmpty()) {
    return refuse(IosDeviceProbeRefusal.NO_DEVICE_ATTACHED, devices = devices, notes = listOf(unknownUdidNote(wanted)))
  }
  val paired = candidates.filter { it.paired }
  if (paired.isEmpty()) return refuse(IosDeviceProbeRefusal.NO_TRUSTED_DEVICE, devices = candidates)
  if (paired.size > 1) return refuse(IosDeviceProbeRefusal.AMBIGUOUS_DEVICE, devices = paired)
  val device = paired.single()
  val notes = buildList {
    if (!device.wired) add(nonWiredTransportNote(device.transportType))
    if (device.developerMode.isNotBlank() && !device.developerMode.equals("enabled", ignoreCase = true)) {
      add(developerModeNote(device.developerMode))
    }
  }

  // 3. Forward with `iproxy` only. There is deliberately no built-in usbmux client, so an absent forwarder is a refusal
  //    with an install line, never a fallback.
  if (!host.onPath("iproxy")) return refuse(IosDeviceProbeRefusal.FORWARDER_MISSING, device = device, notes = notes)

  // 4. The fixed port, tried first.
  val fixed = attemptIosProbeExchange(host, device.udid, IOS_DEVICE_FIXED_PORT)
  if (fixed.exchange is IosProbeExchange.Replied) {
    return iosProbeReplyReport(fixed, IosProbePortSource.FIXED_8601, device, notes, date, wildcardBindAssumed)
  }

  // 4b. A forward that never came up ends the measurement: nothing was asked of the device, so no later step can
  //     attribute anything, and a missing bundle id must not be blamed for it.
  if (fixed.forwardDead) {
    return refuse(
      IosDeviceProbeRefusal.FORWARD_NOT_ESTABLISHED,
      device = device,
      notes = notes + fixed.notes,
      toolOutput = fixed.toolOutput,
      devicePort = IOS_DEVICE_FIXED_PORT,
      hostPort = fixed.hostPort,
      forwardCommand = fixed.command,
    )
  }

  // 5. The port file, read only when the fixed port did not answer. It recovers a different port and, whatever it says,
  //    independently proves the app is running; without it a stopped app and a closed platform look the same.
  val bundle = bundleId?.trim().orEmpty()
  if (bundle.isEmpty()) {
    return refuse(
      IosDeviceProbeRefusal.BUNDLE_ID_UNKNOWN,
      device = device,
      notes = notes + fixed.notes,
      toolOutput = fixed.toolOutput,
      devicePort = IOS_DEVICE_FIXED_PORT,
      hostPort = fixed.hostPort,
      forwardCommand = fixed.command,
    )
  }
  val copyDestination = File(scratch, "port-file").also { runCatching { it.mkdirs() } }
  val copy = host.run(
    IosDeviceReload.containerFileCopyCommand(device.udid, bundle, IOS_PORT_FILE_RELATIVE_PATH, copyDestination.path),
    IOS_PROBE_COPY_TIMEOUT_SEC,
  )
  val portFileText = host.readTextOrNull(File(copyDestination, IOS_PORT_FILE_NAME))
    ?: host.readTextOrNull(copyDestination)
  val publishedPort = portFileText?.let(::parseIosServerPort)
  if (publishedPort == null) {
    return refuse(
      IosDeviceProbeRefusal.APP_NOT_PROVEN_LISTENING,
      device = device,
      devicePort = IOS_DEVICE_FIXED_PORT,
      notes = notes + fixed.notes + portFileReadNote(copy.exit, portFileText),
      toolOutput = listOf(fixed.toolOutput, (copy.out + "\n" + copy.err).trim()).filter { it.isNotBlank() }
        .joinToString("\n"),
      hostPort = fixed.hostPort,
      forwardCommand = fixed.command,
    )
  }

  // 6. The app is listening. Either it published the port already tried (so step 4's silence is attributable and is a
  //    real "no reply"), or a different one, which gets its own forward and exchange.
  val second = if (publishedPort == IOS_DEVICE_FIXED_PORT) {
    fixed
  } else {
    attemptIosProbeExchange(host, device.udid, publishedPort)
  }
  val source = if (publishedPort == IOS_DEVICE_FIXED_PORT) IosProbePortSource.FIXED_8601 else IosProbePortSource.PORT_FILE
  val portNote = publishedPortNote(publishedPort)
  if (second.exchange is IosProbeExchange.Replied) {
    return iosProbeReplyReport(second, source, device, notes + portNote, date, wildcardBindAssumed)
  }
  if (second.forwardDead) {
    return refuse(
      IosDeviceProbeRefusal.FORWARD_NOT_ESTABLISHED,
      device = device,
      notes = notes + portNote + second.notes,
      toolOutput = second.toolOutput,
      portSource = source,
      devicePort = publishedPort,
      hostPort = second.hostPort,
      forwardCommand = second.command,
    )
  }

  // The measurement: a forward that accepted, an app provably listening on the forwarded port, and no `0x1E`. The
  // render states that an unmodified app cannot distinguish this from non-loopback delivery.
  return IosDeviceProbeReport(
    verdict = IosDeviceProbeVerdict.NO_REPLY,
    device = device,
    devices = listOf(device),
    portSource = source,
    devicePort = publishedPort,
    hostPort = second.hostPort,
    forwardCommand = second.command,
    notes = notes + portNote + second.notes,
    toolOutput = second.toolOutput,
    date = date,
    wildcardBindAssumed = wildcardBindAssumed,
  )
}

/** Folds one successful exchange into a report, choosing between loopback and non-loopback delivery. */
private fun iosProbeReplyReport(
  attempt: IosProbeAttempt,
  source: IosProbePortSource,
  device: IosProbeDevice,
  notes: List<String>,
  date: String,
  wildcardBindAssumed: Boolean,
): IosDeviceProbeReport {
  val replied = attempt.exchange as IosProbeExchange.Replied
  val isHealth = replied.frameType == Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_RESPONSE.toInt()
  return IosDeviceProbeReport(
    verdict = when {
      !isHealth -> IosDeviceProbeVerdict.NOT_MEASURED
      wildcardBindAssumed -> IosDeviceProbeVerdict.REPLY_FROM_NON_LOOPBACK
      else -> IosDeviceProbeVerdict.REPLY_ON_LOOPBACK
    },
    refusal = if (isHealth) null else IosDeviceProbeRefusal.FOREIGN_REPLY,
    device = device,
    devices = listOf(device),
    portSource = source,
    devicePort = attempt.devicePort,
    hostPort = attempt.hostPort,
    forwardCommand = attempt.command,
    replyPayload = replied.payload,
    replyFrameType = replied.frameType,
    notes = notes + attempt.notes + hostSocketNote(replied.hostSocket),
    toolOutput = attempt.toolOutput,
    date = date,
    wildcardBindAssumed = wildcardBindAssumed,
  )
}

/** One forward + exchange round, with the forwarder always closed. */
private class IosProbeAttempt(
  val devicePort: Int,
  val hostPort: Int?,
  val command: List<String>,
  val exchange: IosProbeExchange,
  val forwardDead: Boolean,
  val toolOutput: String,
  val notes: List<String>,
)

/**
 * Binds a host port, runs `iproxy`, waits for its local end, does the exchange, and tears the forwarder down.
 *
 * Only [IosProbeExchange.NotConnected] ("iproxy has not bound yet") is retried. A connection accepted and then closed
 * is a real answer from the far end and is returned as is.
 */
private fun attemptIosProbeExchange(host: IosDeviceProbeHost, udid: String, devicePort: Int): IosProbeAttempt {
  val hostPort = runCatching { host.reserveHostPort() }.getOrNull()
    ?: return IosProbeAttempt(
      devicePort, null, emptyList(),
      IosProbeExchange.NotConnected("no free host port could be reserved"),
      forwardDead = true, toolOutput = "", notes = emptyList(),
    )
  val command = IosDeviceReload.portForwardCommand(udid, hostPort, devicePort)
  var forward: IosProbeForward? = null
  return try {
    forward = host.startForward(command)
    var exchange: IosProbeExchange = IosProbeExchange.NotConnected("the forward was never contacted")
    var attempts = 0
    while (attempts < IOS_PROBE_FORWARD_READY_ATTEMPTS) {
      attempts++
      if (!forward.alive() && attempts > 1) break
      exchange = host.exchange(hostPort)
      if (exchange !is IosProbeExchange.NotConnected) break
      host.pause(IOS_PROBE_FORWARD_READY_BACKOFF_MS)
    }
    val dead = exchange is IosProbeExchange.NotConnected
    IosProbeAttempt(
      devicePort = devicePort,
      hostPort = hostPort,
      command = command,
      exchange = exchange,
      forwardDead = dead,
      toolOutput = forward.output().trim(),
      notes = if (dead) listOf(forwardDeadNote(forward.alive())) else emptyList(),
    )
  } catch (@Suppress("SwallowedException") e: Exception) {
    IosProbeAttempt(
      devicePort,
      hostPort,
      command,
      IosProbeExchange.NotConnected("iproxy could not be started: " + (e.message ?: e.javaClass.simpleName)),
      forwardDead = true,
      toolOutput = "",
      notes = emptyList(),
    )
  } finally {
    runCatching { forward?.close() }
  }
}

// ── Commands and parsers ──────────────────────────────────────────────────────────────────────────

/**
 * `xcrun devicectl list devices --json-output <file>`, the Xcode-native enumerator.
 *
 * JSON rather than the human table: the table's `Name` column contains spaces, and its `Identifier` column is the
 * CoreDevice UUID, not the usbmux UDID `iproxy -u` wants. The JSON carries `hardwareProperties.udid` directly, so the
 * two identifiers cannot be confused.
 */
internal fun devicectlListDevicesCommand(jsonOutputPath: String): List<String> =
  listOf("xcrun", "devicectl", "list", "devices", "--json-output", jsonOutputPath)

/**
 * Parses `devicectl list devices --json-output`. Null when the document is not the expected shape at all (an unknown
 * option, a non-JSON error), which is reported differently from an empty device list.
 *
 * Otherwise tolerant: a missing optional field degrades to `""`, unknown fields are ignored, and a device with no
 * recoverable UDID is dropped rather than guessed at. iOS only: `devicectl` also lists watches and Apple TVs.
 */
internal fun parseDevicectlDevices(json: String): List<IosProbeDevice>? {
  val root = runCatching { MiniJson.parse(json) }.getOrNull() as? Map<*, *> ?: return null
  val result = root["result"] as? Map<*, *> ?: return null
  val devices = result["devices"] as? List<*> ?: return null
  return devices.mapNotNull { entry ->
    val device = entry as? Map<*, *> ?: return@mapNotNull null
    val hardware = device["hardwareProperties"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
    val properties = device["deviceProperties"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
    val connection = device["connectionProperties"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
    val platform = (hardware["platform"] as? String).orEmpty()
    if (platform.isNotBlank() && !platform.equals("iOS", ignoreCase = true)) return@mapNotNull null
    val udid = (hardware["udid"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
      ?: udidFromHostnames(connection["potentialHostnames"] as? List<*>)
      ?: return@mapNotNull null
    IosProbeDevice(
      udid = udid,
      name = (properties["name"] as? String).orEmpty(),
      model = (hardware["marketingName"] as? String).orEmpty()
        .ifBlank { (hardware["productType"] as? String).orEmpty() },
      osVersion = (properties["osVersionNumber"] as? String).orEmpty(),
      pairingState = (connection["pairingState"] as? String).orEmpty(),
      transportType = (connection["transportType"] as? String).orEmpty(),
      tunnelState = (connection["tunnelState"] as? String).orEmpty(),
      developerMode = (properties["developerModeStatus"] as? String).orEmpty(),
    )
  }
}

/**
 * The UDID in `connectionProperties.potentialHostnames`, whose entries look like `<udid>.coredevice.local`; a second
 * source for the one field a forward cannot be built without.
 */
internal fun udidFromHostnames(hostnames: List<*>?): String? = hostnames
  ?.filterIsInstance<String>()
  ?.firstNotNullOfOrNull { it.substringBefore(".coredevice.local", "").trim().takeIf { u -> u.isNotEmpty() } }

// ── Notes ─────────────────────────────────────────────────────────────────────────────────────────

internal fun unknownUdidNote(udid: String): String =
  "`-PhotswanIosUdid=$udid` names no attached device. The attached devices are listed above; the UDID " +
    "this probe needs is the usbmux UDID (`hardwareProperties.udid`), not the CoreDevice identifier."

internal fun nonWiredTransportNote(transport: String): String =
  "this device's transport is `$transport`, not `wired`. `iproxy` forwards over usbmux/USB; a " +
    "network-attached device is a different path and a silence here would not be evidence about USB."

internal fun developerModeNote(status: String): String =
  "Developer Mode reads `$status`. `devicectl device copy from` needs it enabled (Settings > Privacy & " +
    "Security > Developer Mode), so the port-file half of this probe may refuse."

internal fun publishedPortNote(port: Int): String = if (port == IOS_DEVICE_FIXED_PORT) {
  "the app's port file confirms it bound $port — the port that was forwarded. The app IS listening, so " +
    "the silence above is attributable to the transport and not to a stopped app."
} else {
  "the app's port file names $port, not $IOS_DEVICE_FIXED_PORT, so the forward was rebuilt on it. On a " +
    "device this should not happen — the 8601..8620 scan only advances for a second `dlopen`'d image, " +
    "which a device cannot produce. Please report it."
}

internal fun portFileReadNote(exit: Int, text: String?): String = when {
  exit != 0 ->
    "`devicectl device copy from` exited $exit, so the port file was never read. That is " +
      "usually the app not being installed, not being a development build, or Developer Mode being off."
  text == null -> "`devicectl device copy from` reported success but no file arrived at the destination."
  else -> "the port file was copied but carries no port in 1..65535 (it reads `${text.trim().take(60)}`). " +
    "A `-1` there is the runtime saying its own bind FAILED, which is an app-side fault, not a transport one."
}

internal fun forwardDeadNote(stillAlive: Boolean): String = if (stillAlive) {
  "`iproxy` is still running but never accepted a connection on its local end within the probe's window."
} else {
  "`iproxy` exited before the host could connect — its output below is the reason."
}

internal fun hostSocketNote(hostSocket: String): String =
  "host-side socket: $hostSocket. This is the HOST's end of the forward and says nothing about the " +
    "device-side peer, which no frame on this wire reports — see the loopback derivation above."

// ── The render ────────────────────────────────────────────────────────────────────────────────────

/**
 * The whole report as text. Pure, so every branch's exact wording is pinned by tests.
 *
 * The header states this is a measurement, and "reload" never appears as a claim: the task must not be mistakable for
 * device hot-reload support.
 */
internal fun renderIosDeviceProbeReport(report: IosDeviceProbeReport): String = buildString {
  appendLine(
    "hotswan-ios: iOS DEVICE TRANSPORT PROBE — a MEASUREMENT, not a " +
      "reload. Nothing here reloads anything, and no device reload support is claimed or implied.",
  )
  appendLine("  question    : does usbmux relay a TCP connection to a third-party app's listening port,")
  appendLine("                and does the device-side leg arrive on 127.0.0.1?")
  report.device?.let { appendLine("  device      : " + it.describe()) }
  report.device?.let {
    appendLine(
      "                pairing=" + it.pairingState.ifBlank { "<unreported>" } +
        " transport=" + it.transportType.ifBlank { "<unreported>" } +
        " tunnel=" + it.tunnelState.ifBlank { "<unreported>" } +
        " developerMode=" + it.developerMode.ifBlank { "<unreported>" },
    )
  }
  if (report.device == null && report.devices.isNotEmpty()) {
    appendLine("  devices     : " + report.devices.size + " attached")
    report.devices.forEach { appendLine("                - " + it.describe() + " pairing=" + it.pairingState.ifBlank { "<unreported>" }) }
  }
  report.devicePort?.let { appendLine("  device port : " + it + " (" + report.portSource.label + ")") }
  if (report.forwardCommand.isNotEmpty()) {
    appendLine("  forward     : " + report.forwardCommand.joinToString(" "))
  }
  report.replyFrameType?.let {
    appendLine(
      "  exchange    : sent 0x1D (5-byte header, empty payload); received frame 0x" +
        it.toString(16).uppercase().padStart(2, '0') +
        " with a " + (report.replyPayload?.toByteArray(Charsets.UTF_8)?.size ?: 0) + "-byte payload",
    )
    report.replyPayload?.takeIf { p -> p.isNotBlank() }?.let { p -> appendLine("                " + p.trim().take(400)) }
  }
  appendLine()
  appendLine("  VERDICT — " + report.verdict.headline)
  appendLine("  " + report.verdict.planBullet)
  appendLine()
  report.refusal?.let { appendLine("  REFUSED (" + it.name + "): " + it.reason) }
  when (report.verdict) {
    IosDeviceProbeVerdict.REPLY_ON_LOOPBACK -> appendLine(LOOPBACK_DERIVATION)
    IosDeviceProbeVerdict.REPLY_FROM_NON_LOOPBACK -> appendLine(WILDCARD_BIND_DERIVATION)
    IosDeviceProbeVerdict.NO_REPLY -> appendLine(NO_REPLY_AMBIGUITY)
    IosDeviceProbeVerdict.NOT_MEASURED -> Unit
  }
  if (report.notes.isNotEmpty()) {
    appendLine()
    appendLine("  notes:")
    report.notes.forEach { appendLine("   - " + it) }
  }
  if (report.toolOutput.isNotBlank()) {
    appendLine()
    appendLine("  tool output (verbatim):")
    report.toolOutput.lineSequence().take(40).forEach { appendLine("   | " + it) }
  }
  if (report.measured) {
    appendLine()
    appendLine("  PASTEABLE SUMMARY: " + pasteableIosProbeLine(report))
  }
}

/** The one-line summary: date, verdict, and the setup that produced it. Pure. */
internal fun pasteableIosProbeLine(report: IosDeviceProbeReport): String = buildString {
  append("iOS device transport probe ").append(report.date.ifBlank { "<date>" }).append(" — ")
  append(report.verdict.headline).append(". ")
  report.device?.let {
    append("Device ").append(it.model.ifBlank { "<model>" })
    if (it.osVersion.isNotBlank()) append(" / iOS ").append(it.osVersion)
    append(", ")
  }
  append("device port ").append(report.devicePort ?: IOS_DEVICE_FIXED_PORT)
  append(" via ").append(report.portSource.label).append(", forwarded with iproxy. ")
  append(report.verdict.planBullet)
  if (report.wildcardBindAssumed) append(" [second-stage run: the app was rebuilt with a wildcard bind]")
}

/** Why a reply proves loopback delivery rather than assuming it. Printed with the loopback verdict. */
internal const val LOOPBACK_DERIVATION: String =
  "  Why \"arriving on loopback\" is proven rather than assumed: the device-side peer address is not\n" +
    "  observable from here — no frame on this wire reports it, and the host's own socket only ever sees\n" +
    "  iproxy on this machine's loopback. It is DERIVED instead. HotSwanIosSocketServer binds\n" +
    "  HOTSWAN_LOOPBACK_ADDR (0x0100007F = 127.0.0.1) and binds nothing else, so a listener that answered\n" +
    "  at all can only have been reached through the device's OWN loopback; a connection delivered to any\n" +
    "  other address of that device would have found no listener and been refused.\n" +
    "  ⚠ The derivation holds only for an UNMODIFIED HotSwan runtime. If you widened that bind yourself,\n" +
    "  re-run with -PhotswanIosProbeWildcardBind=true and read the second verdict instead."

/** The second-stage verdict's own footnote. */
internal const val WILDCARD_BIND_DERIVATION: String =
  "  This is the SECOND-STAGE result: you told the probe the app was rebuilt with its loopback bind\n" +
    "  widened, so a reply no longer implies loopback delivery. It means non-loopback delivery only if a\n" +
    "  STOCK build was silent under the identical setup — run both arms and report the pair, because a\n" +
    "  reply from a wildcard-bound app on its own is equally consistent with loopback delivery."

/** The limit of a no-reply result, and the experiment that removes it. */
internal const val NO_REPLY_AMBIGUITY: String =
  "  ⚠ WHAT THIS RESULT CANNOT TELL APART. Non-loopback delivery and a closed relay are not separable by\n" +
    "  this probe alone, and no host-side change can separate them. The app binds 127.0.0.1 ONLY\n" +
    "  (HOTSWAN_LOOPBACK_ADDR), so a relay that delivered to any other device address finds no listener\n" +
    "  and produces exactly the silence a closed relay produces. What this run established: the forward\n" +
    "  accepted, the app was independently confirmed to be listening on the very port forwarded, and no\n" +
    "  0x1E came back.\n" +
    "  To separate them, run the second stage: rebuild the app with the runtime's HOTSWAN_LOOPBACK_ADDR\n" +
    "  bind widened to INADDR_ANY, re-run this task with -PhotswanIosProbeWildcardBind=true, and compare.\n" +
    "  A reply THEN means non-loopback delivery (the app would bind 0.0.0.0 and need Local Network privacy).\n" +
    "  Still silent means the relay is closed (only a devicectl file-drop remains)."

// ── The production host ───────────────────────────────────────────────────────────────────────────

/**
 * The only production [IosDeviceProbeHost].
 *
 * Every spawn goes through [runProcess], this module's bounded runner (concurrent drains on daemon threads and a
 * `destroyForcibly` at the deadline). The one process that cannot, `iproxy`, never exits by design; it gets the same
 * treatment by hand plus an unconditional `destroyForcibly` from the caller's `finally`.
 */
internal object RealIosDeviceProbeHost : IosDeviceProbeHost {

  override fun today(): String = LocalDate.now().toString()

  override fun run(command: List<String>, timeoutSec: Long): HotswanProcResult = runProcess(command, timeoutSec)

  override fun onPath(tool: String): Boolean =
    System.getenv("PATH").orEmpty().split(File.pathSeparatorChar)
      .any { dir -> dir.isNotBlank() && File(dir, tool).let { it.isFile && it.canExecute() } }

  override fun reserveHostPort(): Int =
    // Loopback-bound, never the bare `ServerSocket(0)` wildcard: the kernel calls a port free on `0.0.0.0` even while
    // another process holds it on `127.0.0.1`, so a wildcard reservation could hand back a port already taken on the
    // interface this probe dials, and `iproxy` would then fail to bind or the exchange would reach the other process.
    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

  override fun startForward(command: List<String>): IosProbeForward {
    val process = ProcessBuilder(command).redirectErrorStream(true).start()
    // StringBuffer, not StringBuilder: the drain thread writes it and the caller reads it, and the forwarder's output
    // is the only evidence on the FORWARD_NOT_ESTABLISHED branch.
    val sink = StringBuffer()
    val drain = Thread({
      runCatching { process.inputStream.reader(Charsets.UTF_8).use { r -> sink.append(r.readText()) } }
    }, "hotswan-ios-probe-forward")
    drain.isDaemon = true
    drain.start()
    return object : IosProbeForward {
      override fun alive(): Boolean = process.isAlive
      override fun output(): String = sink.toString()
      override fun close() {
        runCatching { process.destroyForcibly() }
        runCatching { drain.join(1_000) }
      }
    }
  }

  /**
   * The `0x1D` -> `0x1E` round trip. `[type:1][size:4 big-endian][payload]` in both directions (what
   * [DataInputStream]'s `readInt` reads), the same bytes `pollIosReloadHealth` writes for the simulator, deliberately
   * unchanged so the measurement is about usbmux and not about a new frame.
   */
  override fun exchange(hostPort: Int): IosProbeExchange = try {
    Socket().use { socket ->
      socket.tcpNoDelay = true
      socket.connect(InetSocketAddress("127.0.0.1", hostPort), IOS_PROBE_CONNECT_TIMEOUT_MS)
      socket.soTimeout = IOS_PROBE_READ_TIMEOUT_MS
      val where = socket.localSocketAddress.toString() + " -> " + socket.remoteSocketAddress.toString()
      socket.getOutputStream().apply {
        write(byteArrayOf(Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST, 0, 0, 0, 0))
        flush()
      }
      val input = DataInputStream(socket.getInputStream())
      try {
        val type = input.readByte().toInt() and 0xFF
        val size = input.readInt()
        if (size !in 0..IOS_HEALTH_MAX_RESPONSE_BYTES) {
          IosProbeExchange.ClosedWithoutReply("frame 0x${type.toString(16)} declared $size bytes", where)
        } else {
          val payload = ByteArray(size).also { input.readFully(it) }
          IosProbeExchange.Replied(type, String(payload, Charsets.UTF_8), where)
        }
      } catch (@Suppress("SwallowedException") e: Exception) {
        IosProbeExchange.ClosedWithoutReply(e.message ?: e.javaClass.simpleName, where)
      }
    }
  } catch (@Suppress("SwallowedException") e: Exception) {
    IosProbeExchange.NotConnected(e.message ?: e.javaClass.simpleName)
  }

  override fun pause(millis: Long) {
    runCatching { Thread.sleep(millis) }
  }

  override fun scratchDirectory(): File =
    Files.createTempDirectory("hotswan-ios-device-probe").toFile().also { it.deleteOnExit() }

  override fun readTextOrNull(file: File): String? =
    runCatching { file.takeIf { it.isFile }?.readText(Charsets.UTF_8) }.getOrNull()
}
