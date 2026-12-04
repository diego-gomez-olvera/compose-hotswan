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
package com.skydoves.compose.hotswan.protocol

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encodeToString
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import java.io.InputStream

/**
 * Binary frame protocol for communication between the IDE/Gradle side and the on-device runtime.
 *
 * Frame format:
 * ┌──────────────────┬────────────────────────────┬────────────────────────┐
 * │ byte(Frame Type) │ int(Payload Size in Bytes) │ bytes[](Payload)       │
 * └──────────────────┴────────────────────────────┴────────────────────────┘
 *
 * Frame types:
 *   0x01 = ReloadRequest
 *   0x02 = ReloadResponse
 *   0x03 = Heartbeat
 *   0x04 = Shutdown
 *   0x05 = BatchBegin  : signals start of a batch; agent defers recomposition
 *   0x06 = BatchEnd    : signals end of a batch; agent triggers single recomposition
 *   0x07 = VersionRequest  : plugin asks client for its library version
 *   0x08 = VersionResponse : client replies with its library version (JSON)
 *   0x09 = ResourceReloadRequest  : plugin sends compiled resource APK for hot reload
 *   0x0A = ResourceReloadResponse : client replies with resource reload result
 *   0x0B = PostReloadCheck
 *   0x0C = PostReloadStatus
 *   0x0D = InspectorRequest  : plugin requests composition tree snapshot from client
 *   0x0E = InspectorData     : client replies with composition tree snapshot (JSON)
 *   0x0F = LiteralPatch      : plugin sends edited literal values, applied without a compile
 *   0x10 = LiteralPatchResponse
 *
 *   ── Interpreter reload, 0x11..0x16 ──
 *   0x11 = InterpreterReloadRequest  : ship interp .class bytes + group keys to swap
 *   0x12 = InterpreterReloadResponse : Ok / RestartRequired / Failed (sealed)
 *   0x13 = StatsRequest              : IDE polls device for dispatch counters (no payload)
 *   0x14 = StatsResponse             : device replies with [Messages.StatsResponse] JSON
 *   0x15 = ReloadHealthRequest       : IDE polls device for caught live-edit errors (no payload)
 *   0x16 = ReloadHealthResponse      : device replies with {caughtCount,firstClass,recoverable} JSON
 *
 *   ── Agent app-driving (semantic tree + input), 0x17..0x1A ──
 *   0x17 = SemanticsRequest  : plugin requests the Compose semantics tree (UI elements, bounds, actions)
 *   0x18 = SemanticsData     : client replies with the semantics tree (JSON)
 *   0x19 = InputActionRequest  : plugin requests a semantics action on a node (click/scroll/setText)
 *   0x1A = InputActionResponse : client replies with the action result (JSON)
 *
 *   ── iOS (op-stream interpreter transport + health), 0x1B..0x1E ──
 *   0x1B = OpStreamReloadRequest   : host ships produced op-streams to the iOS device (compact binary)
 *   0x1C = OpStreamReloadResponse  : iOS device replies Ok/RestartRequired/Failed (compact binary)
 *   0x1D = IosReloadHealthRequest  : host polls the iOS device's crash-backstop containment ledger (no payload)
 *   0x1E = IosReloadHealthResponse : iOS device replies {containedCount,lastContainedAt?,lastContainedKey?,reloadGeneration} (JSON)
 *
 *   ── Post-recompose confirmation, 0x1F..0x20 ──
 *   0x1F = ReloadConfirmRequest  : pusher asks "did reload <generation> settle, and did it throw?"
 *   0x20 = ReloadConfirmResponse : device replies with [Messages.ReloadConfirm] JSON
 *
 *   ── Pre-push held-class query, 0x21..0x22 ──
 *   0x21 = HeldClassQuery : pusher offers `internalName -> sha256(classBytes)` for the push it is
 *                           about to make; costs the device no allocation beyond the query itself
 *   0x22 = HeldClassReply : device answers with the subset it already holds at that exact digest
 *
 *   ── iOS uninstall, 0x23..0x24 ──
 *   0x23 = IosUninstallRequest
 *   0x24 = IosUninstallResponse
 *
 * Every id is allocated here and must stay unique: the Kotlin/Native runtime and the IDE plugin keep
 * hand-written mirrors of this table, so a reused byte is not a compile error but a frame dispatched to
 * the wrong handler.
 */
public object Protocol {

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  public const val FRAME_TYPE_RELOAD_REQUEST: Byte = 0x01
  public const val FRAME_TYPE_RELOAD_RESPONSE: Byte = 0x02
  public const val FRAME_TYPE_HEARTBEAT: Byte = 0x03
  public const val FRAME_TYPE_SHUTDOWN: Byte = 0x04
  public const val FRAME_TYPE_BATCH_BEGIN: Byte = 0x05
  public const val FRAME_TYPE_BATCH_END: Byte = 0x06
  public const val FRAME_TYPE_VERSION_REQUEST: Byte = 0x07
  public const val FRAME_TYPE_VERSION_RESPONSE: Byte = 0x08
  public const val FRAME_TYPE_RESOURCE_RELOAD_REQUEST: Byte = 0x09
  public const val FRAME_TYPE_RESOURCE_RELOAD_RESPONSE: Byte = 0x0A
  public const val FRAME_TYPE_POST_RELOAD_CHECK: Byte = 0x0B
  public const val FRAME_TYPE_POST_RELOAD_STATUS: Byte = 0x0C
  public const val FRAME_TYPE_INSPECTOR_REQUEST: Byte = 0x0D
  public const val FRAME_TYPE_INSPECTOR_DATA: Byte = 0x0E
  public const val FRAME_TYPE_LITERAL_PATCH: Byte = 0x0F
  public const val FRAME_TYPE_LITERAL_PATCH_RESPONSE: Byte = 0x10

  // Interpreter reload track: 0x11..0x16.
  public const val FRAME_TYPE_INTERPRETER_RELOAD_REQUEST: Byte = 0x11
  public const val FRAME_TYPE_INTERPRETER_RELOAD_RESPONSE: Byte = 0x12

  /**
   * Dispatch-counter telemetry pull (IDE → device, no payload).
   *
   * Hand-mirrored by the Kotlin/Native runtime (`IosAgentDrivingHandler`, which cannot depend on
   * `:protocol`) and the IDE plugin (`AgentFrameClient`); change all three together. The iOS reply keeps
   * the [Messages.StatsResponse] schema with zero `total`/`tracked`/`topN` (the op-stream interpreter has
   * no per-dispatch counter) and adds iOS counters as extra fields, which `ignoreUnknownKeys` tolerates.
   */
  public const val FRAME_TYPE_STATS_REQUEST: Byte = 0x13

  /** Dispatch-counter telemetry reply (device → IDE, [Messages.StatsResponse] JSON payload). */
  public const val FRAME_TYPE_STATS_RESPONSE: Byte = 0x14

  /** Reload-health pull (IDE → device, no payload): poll Compose's caught live-edit errors. */
  public const val FRAME_TYPE_RELOAD_HEALTH_REQUEST: Byte = 0x15

  /** Reload-health reply (device → IDE, hand-rolled JSON {caughtCount,firstClass,recoverable}). */
  public const val FRAME_TYPE_RELOAD_HEALTH_RESPONSE: Byte = 0x16

  // Agent app-driving (semantics tree and input), 0x17..0x1A. Hand-mirrored by the Kotlin/Native runtime
  // (`IosAgentDrivingHandler`) and the IDE plugin (`AgentFrameClient`); change every site
  // together. iOS reuses these ids with the same JSON payloads (its `0x18` reply omits `timestamp` and adds
  // `available`/`reason`, which decoders tolerate). On iOS the `0x19` semantics action is the only input
  // path, since simctl has no gesture injection.
  public const val FRAME_TYPE_SEMANTICS_REQUEST: Byte = 0x17
  public const val FRAME_TYPE_SEMANTICS_DATA: Byte = 0x18
  public const val FRAME_TYPE_INPUT_ACTION_REQUEST: Byte = 0x19
  public const val FRAME_TYPE_INPUT_ACTION_RESPONSE: Byte = 0x1A

  // iOS op-stream transport, 0x1B/0x1C: compact binary, not JSON ([OpStreamCodec]), because the
  // Kotlin/Native runtime has no kotlinx-serialization.
  public const val FRAME_TYPE_OPSTREAM_RELOAD_REQUEST: Byte = 0x1B
  public const val FRAME_TYPE_OPSTREAM_RELOAD_RESPONSE: Byte = 0x1C

  // iOS reload health, 0x1D/0x1E: the iOS counterpart of 0x15/0x16. Hand-mirrored by the Kotlin/Native
  // runtime (`IosReloadHealthHandler`) and the IDE plugin (`IosReloadHealthClient`); change all three
  // together.

  /** iOS reload-health pull (IDE → device, no payload): poll the crash-backstop containment ledger. */
  public const val FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST: Byte = 0x1D

  /** iOS reload-health reply (device → IDE), hand-rolled JSON `{containedCount, lastContainedAt?, lastContainedKey?, reloadGeneration}`. */
  public const val FRAME_TYPE_IOS_RELOAD_HEALTH_RESPONSE: Byte = 0x1E

  /**
   * Post-recompose confirmation pull (pusher → device), made after the reload's `Ok` has been consumed;
   * see [Messages.InterpreterReloadResponse.Ok.reloadGeneration] for why it is a separate round-trip.
   * Payload: [Messages.ReloadConfirmRequest] JSON, `{"generation":<long>,"waitMs":<long>}`.
   */
  public const val FRAME_TYPE_RELOAD_CONFIRM_REQUEST: Byte = 0x1F

  /** Confirmation reply (device → pusher), a [Messages.ReloadConfirm] JSON payload. */
  public const val FRAME_TYPE_RELOAD_CONFIRM_RESPONSE: Byte = 0x20

  /**
   * Pre-push query (pusher → device): which of the classes about to be pushed the app already holds; see
   * [Messages.HeldClassQuery]. The payload is `{"digests":{"<internalName>":"<sha256hex>",…}}`, the
   * [Messages.InterpreterReloadRequest] class map with each Base64 body replaced by its digest. The device
   * ships the interpreter baseline in its APK (`assets/hotswan-v2/classes/`) and knows what later pushes
   * installed, so it can answer without the bytes.
   */
  public const val FRAME_TYPE_HELD_CLASS_QUERY: Byte = 0x21

  /** Held-class reply (device → pusher), a [Messages.HeldClassReply] JSON payload. */
  public const val FRAME_TYPE_HELD_CLASS_REPLY: Byte = 0x22

  /**
   * iOS: put named composables back on their compiled bodies. When a save returns the source to the
   * installed build there is nothing to push, yet the app still runs blocks that earlier reloads
   * installed; without this frame the only remedy is a full reload, whose warm restart also ends the delta
   * tier for the process.
   *
   * Payload: `[imageLen:2 BE][expected image token, UTF-8][count:4 BE][funKey:4 BE]*`. A new frame type
   * rather than a grammar change, so an older runtime reports it as unknown and touches nothing.
   * Hand-mirrored as `IosUninstallHandler.FRAME_TYPE_IOS_UNINSTALL_REQUEST`; a test on each side pins it.
   */
  public const val FRAME_TYPE_IOS_UNINSTALL_REQUEST: Byte = 0x23

  /**
   * iOS uninstall reply (device → host), JSON: `{"ok":true,"imageId":…,"uninstalled":[…],"discarded":[…],"live":[…]}`
   * or `{"ok":false,"reason":…}`. Only a positive reply lets the host skip its full reload.
   */
  public const val FRAME_TYPE_IOS_UNINSTALL_RESPONSE: Byte = 0x24

  /**
   * The generation of the wire grammar itself, not of the product. The plugin and the iOS runtime ship as
   * separate artifacts, so a version skew must be reported as a skew rather than as `decode failed`.
   *
   * Bump it when the frame table changes in a way an older peer cannot survive (a type id moved or was
   * reused), not for an additive optional trailer, which older peers already ignore (see [OpStreamCodec]).
   *
   * The announcement rides at the end of the op-stream payload, so a non-additive change to the payload
   * grammar is mis-parsed before the version is reached. Such a change must allocate a new frame type
   * instead; an older runtime answers an unknown type by name (`refuseUnknownFrameType`).
   *
   * Not a frame-header field: the header is shared by every leg and by hand-written mirrors, widening it
   * would break every frame and the golden vectors at once, and a header version could never be
   * renegotiated because reading it presupposes agreement on the header.
   *
   * Hand-mirrored as `OpStreamReloadCodec.WIRE_PROTOCOL_VERSION` in the Kotlin/Native runtime; change both
   * together (a test on each side pins the literal).
   */
  public const val WIRE_PROTOCOL_VERSION: Int = 1

  /**
   * Describes a wire-protocol skew, or returns `null` when there is nothing to report.
   *
   * [peerVersion] is what the other end announced ([Messages.OpStreamReloadResponse.Ok.wireProtocolVersion]
   * or [Messages.OpStreamReloadRequest.wireProtocolVersion]); [peerBuildVersion], when known, is appended to
   * [peerLabel]. A `null` version is reported as "cannot tell", never as a mismatch: an old build is silent,
   * but so is a current runtime's bare `Ok`. A different number is a real skew and names both versions.
   * The caller decides whether a skew downgrades to a full reload or is only logged.
   */
  public fun wireProtocolDiagnosis(
    peerVersion: Int?,
    peerLabel: String,
    peerBuildVersion: String? = null,
  ): String? {
    val who = if (peerBuildVersion.isNullOrBlank()) peerLabel else "$peerLabel ($peerBuildVersion)"
    if (peerVersion == null) {
      return "$who announced no wire-protocol version (this side speaks wire protocol " +
        "v$WIRE_PROTOCOL_VERSION). That is what a build older than wire-version negotiation looks " +
        "like, and also what a reply carrying no optional trailer looks like — so this is a " +
        "\"cannot tell\", not a mismatch. Check that both halves of HotSwan come from the same release."
    }
    if (peerVersion == WIRE_PROTOCOL_VERSION) return null
    val direction = if (peerVersion > WIRE_PROTOCOL_VERSION) "newer" else "older"
    return "wire protocol mismatch: $who speaks wire protocol v$peerVersion, this side speaks " +
      "v$WIRE_PROTOCOL_VERSION — the $direction half is from a different HotSwan release. Update the " +
      "HotSwan Gradle plugin and the iOS runtime together."
  }

  /** Encode a BATCH_BEGIN control frame (no payload). */
  public fun encodeBatchBegin(): ByteArray = buildFrame(FRAME_TYPE_BATCH_BEGIN, ByteArray(0))

  /** Encode a BATCH_END frame with optional key remapping payload. */
  public fun encodeBatchEnd(data: Messages.BatchEndData = Messages.BatchEndData()): ByteArray {
    val hasData = data.remappingOldKeys.isNotEmpty()
    val payload = if (hasData) {
      json.encodeToString(data).toByteArray(Charsets.UTF_8)
    } else {
      ByteArray(0) // Backwards compatible: no payload when no remapping
    }
    return buildFrame(FRAME_TYPE_BATCH_END, payload)
  }

  /** Decode a BATCH_END frame, returning empty data if no payload. */
  public fun decodeBatchEnd(frameData: ByteArray): Messages.BatchEndData {
    val (_, payload) = parseFrame(frameData)
    if (payload.isEmpty()) return Messages.BatchEndData()
    return try {
      json.decodeFromString(String(payload, Charsets.UTF_8))
    } catch (_: Exception) {
      Messages.BatchEndData()
    }
  }

  /** Encode a VERSION_REQUEST control frame (no payload). */
  public fun encodeVersionRequest(): ByteArray = buildFrame(FRAME_TYPE_VERSION_REQUEST, ByteArray(0))

  /** Encode a POST_RELOAD_CHECK control frame (no payload). */
  public fun encodePostReloadCheck(): ByteArray = buildFrame(FRAME_TYPE_POST_RELOAD_CHECK, ByteArray(0))

  public fun encodePostReloadStatus(status: Messages.PostReloadStatus): ByteArray {
    val payload = json.encodeToString(status).toByteArray(Charsets.UTF_8)
    return buildFrame(FRAME_TYPE_POST_RELOAD_STATUS, payload)
  }

  public fun decodePostReloadStatus(data: ByteArray): Messages.PostReloadStatus {
    val (_, payload) = parseFrame(data)
    return json.decodeFromString(String(payload, Charsets.UTF_8))
  }

  public fun encodeVersionResponse(response: Messages.VersionResponse): ByteArray {
    val payload = json.encodeToString(response).toByteArray(Charsets.UTF_8)
    return buildFrame(FRAME_TYPE_VERSION_RESPONSE, payload)
  }

  public fun decodeVersionResponse(data: ByteArray): Messages.VersionResponse {
    val (_, payload) = parseFrame(data)
    return json.decodeFromString(String(payload, Charsets.UTF_8))
  }

  public fun encodeReloadRequest(request: Messages.ReloadRequest): ByteArray {
    val payload = json.encodeToString(request).toByteArray(Charsets.UTF_8)
    return buildFrame(FRAME_TYPE_RELOAD_REQUEST, payload)
  }

  public fun decodeReloadRequest(data: ByteArray): Messages.ReloadRequest {
    val (_, payload) = parseFrame(data)
    return json.decodeFromString(String(payload, Charsets.UTF_8))
  }

  public fun encodeReloadResponse(response: Messages.ReloadResponse): ByteArray {
    val payload = json.encodeToString(response).toByteArray(Charsets.UTF_8)
    return buildFrame(FRAME_TYPE_RELOAD_RESPONSE, payload)
  }

  public fun decodeReloadResponse(data: ByteArray): Messages.ReloadResponse {
    val (_, payload) = parseFrame(data)
    return json.decodeFromString(String(payload, Charsets.UTF_8))
  }

  public fun encodeHeartbeat(heartbeat: Messages.Heartbeat = Messages.Heartbeat()): ByteArray {
    val payload = json.encodeToString(heartbeat).toByteArray(Charsets.UTF_8)
    return buildFrame(FRAME_TYPE_HEARTBEAT, payload)
  }

  public fun decodeHeartbeat(data: ByteArray): Messages.Heartbeat {
    val (_, payload) = parseFrame(data)
    return json.decodeFromString(String(payload, Charsets.UTF_8))
  }

  public fun encodeResourceReloadRequest(request: Messages.ResourceReloadRequest): ByteArray {
    val payload = json.encodeToString(request).toByteArray(Charsets.UTF_8)
    return buildFrame(FRAME_TYPE_RESOURCE_RELOAD_REQUEST, payload)
  }

  public fun decodeResourceReloadRequest(data: ByteArray): Messages.ResourceReloadRequest {
    val (_, payload) = parseFrame(data)
    return json.decodeFromString(String(payload, Charsets.UTF_8))
  }

  public fun encodeResourceReloadResponse(response: Messages.ResourceReloadResponse): ByteArray {
    val payload = json.encodeToString(response).toByteArray(Charsets.UTF_8)
    return buildFrame(FRAME_TYPE_RESOURCE_RELOAD_RESPONSE, payload)
  }

  public fun decodeResourceReloadResponse(data: ByteArray): Messages.ResourceReloadResponse {
    val (_, payload) = parseFrame(data)
    return json.decodeFromString(String(payload, Charsets.UTF_8))
  }

  /** Encode an INSPECTOR_REQUEST control frame (no payload). */
  public fun encodeInspectorRequest(): ByteArray = buildFrame(FRAME_TYPE_INSPECTOR_REQUEST, ByteArray(0))

  public fun encodeInspectorData(data: Messages.InspectorData): ByteArray {
    val payload = json.encodeToString(data).toByteArray(Charsets.UTF_8)
    return buildFrame(FRAME_TYPE_INSPECTOR_DATA, payload)
  }

  public fun decodeInspectorData(data: ByteArray): Messages.InspectorData {
    val (_, payload) = parseFrame(data)
    return json.decodeFromString(String(payload, Charsets.UTF_8))
  }

  /** Encode a LITERAL_PATCH frame with literal key-value patches. */
  public fun encodeLiteralPatch(data: Messages.LiteralPatchData): ByteArray {
    val payload = json.encodeToString(data).toByteArray(Charsets.UTF_8)
    return buildFrame(FRAME_TYPE_LITERAL_PATCH, payload)
  }

  public fun decodeLiteralPatch(data: ByteArray): Messages.LiteralPatchData {
    val (_, payload) = parseFrame(data)
    return json.decodeFromString(String(payload, Charsets.UTF_8))
  }

  /** Decode a [Messages.LiteralPatchData] from a JSON payload (caller already stripped the frame header). */
  public fun decodeLiteralPatchFromPayload(payload: ByteArray): Messages.LiteralPatchData =
    json.decodeFromString(String(payload, Charsets.UTF_8))

  /** Encode a LITERAL_PATCH_RESPONSE frame (`0x10`). */
  public fun encodeLiteralPatchResponse(response: Messages.LiteralPatchResponse): ByteArray =
    buildFrame(FRAME_TYPE_LITERAL_PATCH_RESPONSE, json.encodeToString(response).toByteArray(Charsets.UTF_8))

  public fun decodeLiteralPatchResponse(data: ByteArray): Messages.LiteralPatchResponse {
    val (_, payload) = parseFrame(data)
    return json.decodeFromString(String(payload, Charsets.UTF_8))
  }

  /** Encode a SEMANTICS_REQUEST control frame (no payload). */
  public fun encodeSemanticsRequest(): ByteArray = buildFrame(FRAME_TYPE_SEMANTICS_REQUEST, ByteArray(0))

  public fun encodeSemanticsData(data: Messages.SemanticsTreeData): ByteArray {
    val payload = json.encodeToString(data).toByteArray(Charsets.UTF_8)
    return buildFrame(FRAME_TYPE_SEMANTICS_DATA, payload)
  }

  public fun decodeSemanticsData(data: ByteArray): Messages.SemanticsTreeData {
    val (_, payload) = parseFrame(data)
    return json.decodeFromString(String(payload, Charsets.UTF_8))
  }

  /**
   * Encode a SEMANTICS_DATA (0x18) frame wrapping a hand-rolled JSON payload, the raw sibling of
   * [encodeSemanticsData]. The reply adds `available` / `reason` to [Messages.SemanticsTreeData] so a
   * caller that gets no tree learns why; `@Serializable` cannot add those fields, so the runtime
   * (`ComposeSemanticsReader.buildTreeJson`, or `IosAgentDrivingHandler.buildSemanticsJson` on iOS) builds
   * the payload and this only frames it.
   */
  public fun encodeSemanticsDataRaw(jsonPayload: ByteArray): ByteArray =
    buildFrame(FRAME_TYPE_SEMANTICS_DATA, jsonPayload)

  /** Encode an INPUT_ACTION_RESPONSE (0x1A) frame wrapping a hand-rolled JSON payload; see
   *  [encodeSemanticsDataRaw] for why the agent-driving replies bypass the `@Serializable` encoder. */
  public fun encodeInputActionResponseRaw(jsonPayload: ByteArray): ByteArray =
    buildFrame(FRAME_TYPE_INPUT_ACTION_RESPONSE, jsonPayload)

  /**
   * Decode an [Messages.InputActionRequest] from a bare payload, or `null` when it is not well-formed.
   * Unlike [decodeInputAction] this never throws, so the server can answer `success:false` with a reason
   * instead of dropping the connection.
   */
  public fun decodeInputActionPayload(payload: ByteArray): Messages.InputActionRequest? = try {
    json.decodeFromString<Messages.InputActionRequest>(String(payload, Charsets.UTF_8))
  } catch (_: Exception) {
    null
  }

  // ─── Interpreter reload ─────────────────────────────────────────────────────

  /** Default port of the interpreter reload server (`HotSwanV2Server`). */
  public const val DEFAULT_INTERPRETER_PORT: Int = 8601

  /**
   * Default port a Compose Desktop `HotSwanV2Server` binds on `127.0.0.1`. Just above the server's
   * port-scan window (`8601..8620`), so a desktop server never contends with another HotSwan server on the
   * host loopback and the IDE can detect each one independently.
   */
  public const val DEFAULT_DESKTOP_PORT: Int = 8621

  /**
   * Base of the host-side loopback ports an Android `adb forward` binds. Reserved above the iOS
   * simulator's window (`8601..8620`, bound directly on the host loopback) and [DEFAULT_DESKTOP_PORT], so a
   * forward never fails with "Address already in use" or reaches the iOS server instead of the device. See
   * [androidLocalForwardPort].
   */
  public const val ANDROID_LOCAL_FORWARD_BASE: Int = 8640

  /**
   * The host-side port to `adb forward tcp:<result> tcp:<devicePort>` and connect to, for an Android device
   * whose server bound [devicePort] (`8601..8620`). [deviceSlot] is the device's index among the selected
   * Android serials (sorted): slot 0 maps to `8640..8659`, slot 1 to `8660..8679`, and so on.
   *
   * The IDE and the Gradle task each derive this from the device port they discover, so the port is never
   * passed between them and the Gradle configuration cache stays stable (no per-reload `-P` input).
   */
  public fun androidLocalForwardPort(devicePort: Int, deviceSlot: Int = 0): Int {
    val range = 20 // HotSwanV2Server.PORT_SCAN_RANGE: the width of the 8601..8620 device window
    val offsetInWindow = (devicePort - DEFAULT_INTERPRETER_PORT).coerceIn(0, range - 1)
    return ANDROID_LOCAL_FORWARD_BASE + deviceSlot * range + offsetInWindow
  }

  /** Encode an INTERPRETER_RELOAD_REQUEST frame. */
  public fun encodeInterpreterReloadRequest(request: Messages.InterpreterReloadRequest): ByteArray {
    val payload = json.encodeToString(request).toByteArray(Charsets.UTF_8)
    return buildFrame(FRAME_TYPE_INTERPRETER_RELOAD_REQUEST, payload)
  }

  public fun decodeInterpreterReloadRequest(data: ByteArray): Messages.InterpreterReloadRequest {
    val (_, payload) = parseFrame(data)
    return decodeInterpreterReloadRequestFromPayload(payload)
  }

  /** Decode an InterpreterReloadRequest from a JSON payload whose frame header was already read. */
  public fun decodeInterpreterReloadRequestFromPayload(payload: ByteArray): Messages.InterpreterReloadRequest =
    json.decodeFromString(String(payload, Charsets.UTF_8))

  /**
   * An [Messages.InterpreterReloadRequest] whose `interpClasses` values are already Base64-decoded, the
   * shape the device consumes. Produced by [readInterpreterReloadRequest] without holding the encoded
   * frame in memory.
   */
  public class DecodedInterpreterReloadRequest(
    public val buildId: String,
    public val compilerPluginVersion: String,
    /** JVM-internal name → the class's raw `.class` bytes (already Base64-decoded). */
    public val interpClasses: Map<String, ByteArray>,
    public val removedClasses: Set<String>,
    public val changedGroupKeys: List<Int>,
    public val routedToArt: Set<String>,
  )

  /** [DecodedInterpreterReloadRequest] view of an already-materialised wire request. */
  public fun decodeClassBytes(request: Messages.InterpreterReloadRequest): DecodedInterpreterReloadRequest {
    val decoder = java.util.Base64.getDecoder()
    return DecodedInterpreterReloadRequest(
      buildId = request.buildId,
      compilerPluginVersion = request.compilerPluginVersion,
      interpClasses = request.interpClasses.mapValues { (_, base64) -> decoder.decode(base64) },
      removedClasses = request.removedClasses,
      changedGroupKeys = request.changedGroupKeys,
      routedToArt = request.routedToArt,
    )
  }

  /**
   * Read the payload of one `0x11` frame (exactly [payloadSize] bytes from [input]) and decode it without
   * materializing the frame.
   *
   * The JSON is parsed straight off the socket and each class's Base64 is decoded as its map entry is
   * read, so nothing bigger than one class is live on top of the decoded set. Buffering the frame instead
   * ([decodeInterpreterReloadRequestFromPayload]) holds it as a `ByteArray`, a `String` and a
   * `Map<String, String>` at once, which a whole-module first push on a large app cannot afford.
   *
   * Always consumes exactly [payloadSize] bytes, including on a decode failure, so the caller's frame loop
   * stays aligned for the next frame on the same connection.
   */
  @OptIn(ExperimentalSerializationApi::class)
  public fun readInterpreterReloadRequest(input: InputStream, payloadSize: Int): DecodedInterpreterReloadRequest {
    val bounded = FramePayloadStream(input, payloadSize)
    val streamed = try {
      json.decodeFromStream(StreamedReloadRequest.serializer(), bounded)
    } finally {
      bounded.drainRemaining()
    }
    return DecodedInterpreterReloadRequest(
      buildId = streamed.buildId,
      compilerPluginVersion = streamed.compilerPluginVersion,
      interpClasses = streamed.interpClasses,
      removedClasses = streamed.removedClasses,
      changedGroupKeys = streamed.changedGroupKeys,
      routedToArt = streamed.routedToArt,
    )
  }

  /**
   * Mirror of [Messages.InterpreterReloadRequest] whose `interpClasses` values deserialize through
   * [Base64ClassBytesSerializer], so no map of Base64 strings ever accumulates. Every field has a default,
   * so a pusher that omits one still decodes.
   */
  @Serializable
  private class StreamedReloadRequest(
    val buildId: String = "",
    val compilerPluginVersion: String = "",
    val interpClasses: Map<
      String,
      @Serializable(with = Base64ClassBytesSerializer::class)
      ByteArray,
      > = emptyMap(),
    val removedClasses: Set<String> = emptySet(),
    val changedGroupKeys: List<Int> = emptyList(),
    val routedToArt: Set<String> = emptySet(),
  )

  /** `.class` bytes <-> the Base64 string the `interpClasses` wire value has always been. */
  private object Base64ClassBytesSerializer : KSerializer<ByteArray> {
    override val descriptor: SerialDescriptor =
      PrimitiveSerialDescriptor("com.skydoves.compose.hotswan.protocol.Base64ClassBytes", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): ByteArray =
      java.util.Base64.getDecoder().decode(decoder.decodeString())

    override fun serialize(encoder: Encoder, value: ByteArray) {
      encoder.encodeString(java.util.Base64.getEncoder().encodeToString(value))
    }
  }

  /**
   * A read-only window of exactly [remaining] bytes over [source].
   *
   * The frame protocol is length-prefixed and a connection carries more than one frame, so a decoder
   * handed the raw socket stream could read past the end of this payload and desynchronise the frame
   * loop. This bounds it to the payload, and [drainRemaining] discards whatever the decoder did not
   * consume so the next `readByte()` on the caller's `DataInputStream` lands on the next frame's type.
   */
  private class FramePayloadStream(private val source: InputStream, private var remaining: Int) : InputStream() {
    override fun read(): Int {
      if (remaining <= 0) return -1
      val b = source.read()
      if (b >= 0) remaining--
      return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      if (remaining <= 0) return -1
      if (len <= 0) return 0
      val n = source.read(b, off, if (len < remaining) len else remaining)
      if (n > 0) remaining -= n
      return n
    }

    override fun available(): Int {
      val a = source.available()
      return if (a < remaining) a else remaining
    }

    /** Discard the unread tail of this payload. Fixed 8 KiB scratch buffer, never sized by the frame. */
    fun drainRemaining() {
      if (remaining <= 0) return
      val scratch = ByteArray(8 * 1024)
      while (remaining > 0) {
        if (read(scratch, 0, scratch.size) < 0) break
      }
    }
  }

  /** Encode an INTERPRETER_RELOAD_RESPONSE frame (sealed Ok/RestartRequired/Failed). */
  public fun encodeInterpreterReloadResponse(response: Messages.InterpreterReloadResponse): ByteArray {
    val payload = json.encodeToString(response).toByteArray(Charsets.UTF_8)
    return buildFrame(FRAME_TYPE_INTERPRETER_RELOAD_RESPONSE, payload)
  }

  public fun decodeInterpreterReloadResponse(data: ByteArray): Messages.InterpreterReloadResponse {
    val (_, payload) = parseFrame(data)
    return decodeInterpreterReloadResponseFromPayload(payload)
  }

  public fun decodeInterpreterReloadResponseFromPayload(payload: ByteArray): Messages.InterpreterReloadResponse =
    json.decodeFromString(String(payload, Charsets.UTF_8))

  // ─── Held-class query (frames 0x21/0x22) ────────────────────────────────────────────────────

  /** Encode a HELD_CLASS_QUERY frame (`0x21`): `internalName -> sha256hex` for a prospective push. */
  public fun encodeHeldClassQuery(query: Messages.HeldClassQuery): ByteArray {
    val payload = json.encodeToString(query).toByteArray(Charsets.UTF_8)
    return buildFrame(FRAME_TYPE_HELD_CLASS_QUERY, payload)
  }

  public fun decodeHeldClassQuery(data: ByteArray): Messages.HeldClassQuery {
    val (_, payload) = parseFrame(data)
    return decodeHeldClassQueryFromPayload(payload)
  }

  /** Decode from a frame's payload; the server reads `(type, size, payload)` off the socket directly. */
  public fun decodeHeldClassQueryFromPayload(payload: ByteArray): Messages.HeldClassQuery =
    json.decodeFromString(String(payload, Charsets.UTF_8))

  /** Encode a HELD_CLASS_REPLY frame (`0x22`): the subset of the query the device already holds. */
  public fun encodeHeldClassReply(reply: Messages.HeldClassReply): ByteArray {
    val payload = json.encodeToString(reply).toByteArray(Charsets.UTF_8)
    return buildFrame(FRAME_TYPE_HELD_CLASS_REPLY, payload)
  }

  public fun decodeHeldClassReply(data: ByteArray): Messages.HeldClassReply {
    val (_, payload) = parseFrame(data)
    return decodeHeldClassReplyFromPayload(payload)
  }

  public fun decodeHeldClassReplyFromPayload(payload: ByteArray): Messages.HeldClassReply =
    json.decodeFromString(String(payload, Charsets.UTF_8))

  // ─── iOS op-stream transport (frames 0x1B/0x1C) ─────────────────────────────────────────────
  //
  // [OpStreamCodec] owns the binary payload grammar; these wrappers add or strip the frame header.

  /** Encode an OPSTREAM_RELOAD_REQUEST frame (`0x1B`): a binary op-stream reload push. */
  public fun encodeOpStreamReloadRequest(request: Messages.OpStreamReloadRequest): ByteArray =
    buildFrame(FRAME_TYPE_OPSTREAM_RELOAD_REQUEST, OpStreamCodec.encodeRequestPayload(request))

  public fun decodeOpStreamReloadRequest(data: ByteArray): Messages.OpStreamReloadRequest =
    OpStreamCodec.decodeRequestPayload(parseFrame(data).second)

  /** Decode from a frame's payload; the server reads `(type, size, payload)` off the socket directly. */
  public fun decodeOpStreamReloadRequestFromPayload(payload: ByteArray): Messages.OpStreamReloadRequest =
    OpStreamCodec.decodeRequestPayload(payload)

  /** Encode an OPSTREAM_RELOAD_RESPONSE frame (`0x1C`, binary Ok/RestartRequired/Failed). */
  public fun encodeOpStreamReloadResponse(response: Messages.OpStreamReloadResponse): ByteArray =
    buildFrame(FRAME_TYPE_OPSTREAM_RELOAD_RESPONSE, OpStreamCodec.encodeResponsePayload(response))

  public fun decodeOpStreamReloadResponse(data: ByteArray): Messages.OpStreamReloadResponse =
    OpStreamCodec.decodeResponsePayload(parseFrame(data).second)

  public fun decodeOpStreamReloadResponseFromPayload(payload: ByteArray): Messages.OpStreamReloadResponse =
    OpStreamCodec.decodeResponsePayload(payload)

  /** Encode a STATS_REQUEST control frame (no payload; the server snapshots its in-memory counters). */
  public fun encodeStatsRequest(): ByteArray = buildFrame(FRAME_TYPE_STATS_REQUEST, ByteArray(0))

  /** Encode a STATS_RESPONSE frame. The device sends raw JSON bytes (hand-rolled in [DispatchStats.snapshot])
   *  rather than serializing [Messages.StatsResponse], saving one decode/encode hop on the socket thread.
   *  The IDE-side parser accepts both shapes. */
  public fun encodeStatsResponseRaw(jsonPayload: ByteArray): ByteArray = buildFrame(FRAME_TYPE_STATS_RESPONSE, jsonPayload)

  /** Encode a RELOAD_HEALTH_RESPONSE (0x16) wrapping a hand-rolled JSON payload. */
  public fun encodeReloadHealthResponseRaw(jsonPayload: ByteArray): ByteArray =
    buildFrame(FRAME_TYPE_RELOAD_HEALTH_RESPONSE, jsonPayload)

  /** Encode a RELOAD_CONFIRM_REQUEST (`0x1F`). */
  public fun encodeReloadConfirmRequest(request: Messages.ReloadConfirmRequest): ByteArray =
    buildFrame(FRAME_TYPE_RELOAD_CONFIRM_REQUEST, json.encodeToString(request).toByteArray(Charsets.UTF_8))

  /**
   * Decode a RELOAD_CONFIRM_REQUEST payload. Never throws: a garbled ask must not kill the connection the
   * pusher is already done with, so it degrades to the defaults (report on the newest reload, do not
   * block).
   */
  public fun decodeReloadConfirmRequestFromPayload(payload: ByteArray): Messages.ReloadConfirmRequest = try {
    if (payload.isEmpty()) {
      Messages.ReloadConfirmRequest()
    } else {
      json.decodeFromString(String(payload, Charsets.UTF_8))
    }
  } catch (_: Exception) {
    Messages.ReloadConfirmRequest()
  }

  /** Encode a RELOAD_CONFIRM_RESPONSE (`0x20`). */
  public fun encodeReloadConfirmResponse(response: Messages.ReloadConfirm): ByteArray =
    buildFrame(FRAME_TYPE_RELOAD_CONFIRM_RESPONSE, json.encodeToString(response).toByteArray(Charsets.UTF_8))

  public fun decodeReloadConfirmFromPayload(payload: ByteArray): Messages.ReloadConfirm =
    json.decodeFromString(String(payload, Charsets.UTF_8))

  public fun encodeStatsResponse(response: Messages.StatsResponse): ByteArray =
    buildFrame(FRAME_TYPE_STATS_RESPONSE, json.encodeToString(response).toByteArray(Charsets.UTF_8))

  public fun decodeStatsResponse(data: ByteArray): Messages.StatsResponse {
    val (_, payload) = parseFrame(data)
    return decodeStatsResponseFromPayload(payload)
  }

  public fun decodeStatsResponseFromPayload(payload: ByteArray): Messages.StatsResponse =
    json.decodeFromString(String(payload, Charsets.UTF_8))

  /** Encode an INPUT_ACTION_REQUEST frame: invoke a semantics action on a node. */
  public fun encodeInputAction(request: Messages.InputActionRequest): ByteArray {
    val payload = json.encodeToString(request).toByteArray(Charsets.UTF_8)
    return buildFrame(FRAME_TYPE_INPUT_ACTION_REQUEST, payload)
  }

  public fun decodeInputAction(data: ByteArray): Messages.InputActionRequest {
    val (_, payload) = parseFrame(data)
    return json.decodeFromString(String(payload, Charsets.UTF_8))
  }

  public fun encodeInputActionResponse(response: Messages.InputActionResponse): ByteArray {
    val payload = json.encodeToString(response).toByteArray(Charsets.UTF_8)
    return buildFrame(FRAME_TYPE_INPUT_ACTION_RESPONSE, payload)
  }

  public fun decodeInputActionResponse(data: ByteArray): Messages.InputActionResponse {
    val (_, payload) = parseFrame(data)
    return json.decodeFromString(String(payload, Charsets.UTF_8))
  }

  private fun buildFrame(type: Byte, payload: ByteArray): ByteArray {
    val frame = ByteArray(1 + 4 + payload.size)
    frame[0] = type
    // Write payload size as big-endian int
    frame[1] = (payload.size shr 24).toByte()
    frame[2] = (payload.size shr 16).toByte()
    frame[3] = (payload.size shr 8).toByte()
    frame[4] = payload.size.toByte()
    System.arraycopy(payload, 0, frame, 5, payload.size)
    return frame
  }

  private fun parseFrame(data: ByteArray): Pair<Byte, ByteArray> {
    require(data.size >= 5) { "Frame too small: ${data.size} bytes" }
    val type = data[0]
    val size = ((data[1].toInt() and 0xFF) shl 24) or
      ((data[2].toInt() and 0xFF) shl 16) or
      ((data[3].toInt() and 0xFF) shl 8) or
      (data[4].toInt() and 0xFF)
    require(data.size >= 5 + size) { "Frame payload incomplete: expected $size, got ${data.size - 5}" }
    val payload = data.copyOfRange(5, 5 + size)
    return type to payload
  }
}
