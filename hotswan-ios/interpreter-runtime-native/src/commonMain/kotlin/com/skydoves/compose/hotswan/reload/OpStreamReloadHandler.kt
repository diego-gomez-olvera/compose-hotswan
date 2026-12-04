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
@file:OptIn(ExperimentalAtomicApi::class)

package com.skydoves.compose.hotswan.reload

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * Installs one decoded op-stream at its composable [funKey]; returns false if rejected. Supplied by the
 * consumer (`HotSwanBlocks::install` in a real app), so this transport module has no interpreter or Compose
 * dependency. Runs inside [OpStreamReloadHandler]'s compose-thread hop and must complete synchronously.
 */
typealias OpStreamInstaller = (funKey: Int, stream: OpStream, valueParamCount: Int) -> Boolean

/**
 * Platform-agnostic receive side of the op-stream reload wire: decodes an `OPSTREAM_RELOAD_REQUEST` frame,
 * hands each op-stream to the injected [OpStreamInstaller], and returns the encoded
 * `OPSTREAM_RELOAD_RESPONSE`.
 *
 * Threading: the SlotTable is main-thread-confined, so [runOnComposeThread] must run its block
 * synchronously on the Compose main thread (production uses `dispatch_sync(dispatch_get_main_queue(), …)`);
 * the installed count is read right after it returns.
 *
 * Responses:
 * - decode failure: [OpStreamReloadResponse.Failed], nothing touched;
 * - the installer threw: [OpStreamReloadResponse.Failed] naming the throwable (see [handle]);
 * - the push reached the wrong Kotlin/Native image: [OpStreamReloadResponse.Failed], nothing installed
 *   (see [refuseIfNotThisImage]);
 * - a previous push was reverted post-settle: [OpStreamReloadResponse.RestartRequired] with its reason;
 * - otherwise [OpStreamReloadResponse.Ok] with the accepted count and the refused funKeys, so the host can
 *   fall back to a full reload instead of reporting a partially discarded push as a success. `Ok` means
 *   accepted, not verified: the state-safety gate runs later and reports through the revert latch.
 */
object OpStreamReloadHandler {

  /** Decodes [frame], installs each op-stream via [install], and returns the response frame bytes. */
  fun handleFrame(
    frame: ByteArray,
    install: OpStreamInstaller,
    runOnComposeThread: (block: () -> Unit) -> Unit = { it() },
  ): ByteArray {
    val request = OpStreamReloadCodec.decodeRequest(frame)
      ?: return OpStreamReloadCodec.encodeResponse(
        // Append the decoder's own reason (depth cap, bad header, truncated field) when it has one.
        OpStreamReloadResponse.Failed(
          OpStreamReloadCodec.consumeDecodeFailureReason()
            ?.let { "OpStreamReloadRequest decode failed: $it" }
            ?: "OpStreamReloadRequest decode failed",
        ),
      )
    return OpStreamReloadCodec.encodeResponse(handle(request, install, runOnComposeThread))
  }

  /** Installs every op-stream in an already-decoded [request]; [handleFrame] is the wire entry point. */
  fun handle(
    request: OpStreamReloadRequest,
    install: OpStreamInstaller,
    runOnComposeThread: (block: () -> Unit) -> Unit = { it() },
  ): OpStreamReloadResponse {
    // Recorded before any guard: a push refused for a wire skew is the one whose plugin version matters.
    IosReloadStatsRecorder.recordPush(request.pluginVersion, request.wireProtocolVersion)

    // Guard order: wire protocol first (a skewed peer's fields may be mis-parsed), then image identity.
    // Neither may consume the one-shot revert latch, or a stale server would swallow the live image's report.
    //
    // The latch: the state-safety gate (`HotSwanBlocks.finishReloadGate`) can revert an accepted push after
    // this handler already replied `Ok`, so the reason is latched and reported on the next push as
    // `RestartRequired` (the host then does a full reload). That next push is not installed. Same semantics
    // as Android's `ReloadCrashBackstop.consumeLatchedRestartReason()`.
    refuseIfWireProtocolSkewed(request)?.let { return it }
    refuseIfNotThisImage(request)?.let { return it }
    IosReloadHealthRecorder.consumeLatchedRevertReason()?.let { return OpStreamReloadResponse.RestartRequired(it) }
    var installedCount = 0
    val rejectedFunKeys = ArrayList<Int>()
    // Nothing may escape this block: production runs it as an ObjC `dispatch_block_t`, where an escaping
    // Kotlin exception aborts the app. The installer is injected, so containment lives here. Keys installed
    // before the throw stay installed; the reply is `Failed`, which the host maps to a full reload.
    var installThrew: String? = null
    runOnComposeThread {
      // Bracket the installs so the later render verdict belongs to this push. Opened inside the hop, where
      // `HotSwanBlocks.commitBlock` writes, so no other main-thread install can land in this window; the
      // `finally` keeps a throwing install from leaking keys into the next window.
      OpStreamRenderRecorder.beginWindow()
      try {
        for ((funKey, stream) in request.streams) {
          val valueParamCount = request.valueParamCounts[funKey] ?: 1
          if (install(funKey, stream, valueParamCount)) {
            installedCount++
            // The `0x13` stats ledger is written by the registry's install tail, not here, so installs from
            // other writers (`HotSwanBlocks.installNative`) are counted too.
          } else {
            rejectedFunKeys.add(funKey)
          }
        }
      } catch (t: Throwable) {
        installThrew = "installing an op-stream threw ${t::class.simpleName ?: "a throwable"}" +
          (t.message?.let { ": $it" } ?: "") +
          " — the baseline is kept; this app's HotSwan runtime could not apply the push"
      } finally {
        OpStreamRenderRecorder.endWindow()
      }
    }
    // Drain each refused key's reason and drop leftovers, so a reason never outlives its push.
    val rejectionReasons = LinkedHashMap<Int, String>()
    for (funKey in rejectedFunKeys) {
      IosReloadRejectionRecorder.consume(funKey)?.let { rejectionReasons[funKey] = it }
    }
    IosReloadRejectionRecorder.clear()
    installThrew?.let { return OpStreamReloadResponse.Failed(it) }
    return OpStreamReloadResponse.Ok(
      installedCount = installedCount,
      rejectedFunKeys = rejectedFunKeys,
      imageId = HotSwanImageIdentity.token,
      rejectionReasons = rejectionReasons,
    )
  }

  /**
   * Every frame type this runtime serves. The socket server's dispatch and [refuseUnknownFrameType] both read
   * it; it lives in `commonMain` so `commonTest` can see it.
   */
  val servedFrameTypes: List<Byte> = listOf(
    LiteralPatchReloadCodec.FRAME_TYPE_LITERAL_PATCH,
    // The literal fast path's render confirm.
    LiteralPatchConfirmHandler.FRAME_TYPE_RELOAD_CONFIRM_REQUEST,
    IosAgentDrivingHandler.FRAME_TYPE_STATS_REQUEST,
    IosAgentDrivingHandler.FRAME_TYPE_SEMANTICS_REQUEST,
    IosAgentDrivingHandler.FRAME_TYPE_INPUT_ACTION_REQUEST,
    OpStreamReloadCodec.FRAME_TYPE_OPSTREAM_RELOAD_REQUEST,
    IosReloadHealthHandler.FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST,
    // The host's uninstall; an older runtime refuses it as unknown and the host does a full reload.
    IosUninstallHandler.FRAME_TYPE_IOS_UNINSTALL_REQUEST,
  )

  /**
   * The reply to an unknown frame type: a named refusal (the host is newer than this runtime) rather than a
   * decode error. Still an op-stream `0x1C Failed`, because that is what every existing peer expects for an
   * unknown type; only the message changes.
   */
  fun refuseUnknownFrameType(type: Byte): ByteArray {
    val hex = type.toInt().and(0xFF).toString(16)
    val served = servedFrameTypes.joinToString(", ") { "0x${it.toInt().and(0xFF).toString(16)}" }
    return OpStreamReloadCodec.encodeResponse(
      OpStreamReloadResponse.Failed(
        "unsupported frame type 0x$hex: this HotSwan iOS runtime speaks wire protocol " +
          "v${OpStreamReloadCodec.WIRE_PROTOCOL_VERSION} and serves frame types $served. Nothing was " +
          "installed. A type it has never heard of means the HotSwan Gradle plugin is from a newer " +
          "release than the iOS runtime this app was built against — update both halves to the same " +
          "version.",
      ),
    )
  }

  /**
   * Refuses a push that announced a different wire protocol version. The plugin and this runtime ship
   * separately, so a mixed install is an ordinary state and must be reported as a version skew. A push that
   * announces nothing (an older plugin) is not refused; its plugin version is recorded in
   * [IosReloadStatsRecorder] instead. The reverse direction is only reported: replies stamp
   * [OpStreamReloadCodec.WIRE_PROTOCOL_VERSION] and the host prints a mismatch without refusing.
   */
  private fun refuseIfWireProtocolSkewed(request: OpStreamReloadRequest): OpStreamReloadResponse.Failed? {
    val announced = request.wireProtocolVersion ?: return null
    if (announced == OpStreamReloadCodec.WIRE_PROTOCOL_VERSION) return null
    val plugin = request.pluginVersion.takeIf { it.isNotBlank() } ?: "unknown"
    val direction = if (announced > OpStreamReloadCodec.WIRE_PROTOCOL_VERSION) "newer" else "older"
    return OpStreamReloadResponse.Failed(
      "wire protocol mismatch: this push announces wire protocol v$announced, but this iOS runtime " +
        "speaks v${OpStreamReloadCodec.WIRE_PROTOCOL_VERSION} — the HotSwan Gradle plugin " +
        "($plugin) is $direction than the HotSwan iOS runtime this app was built against. Nothing " +
        "was installed. Update both halves to the same version; this build does a full reload.",
    )
  }

  /**
   * Returns [OpStreamReloadResponse.Failed] when this push did not reach the image it was meant for, else
   * null. Both checks are fail-open (see [HotSwanImageIdentity]):
   *  1. the host named an image ([OpStreamReloadRequest.expectedImageId], blank means absent) that is not
   *     this one; this also catches another app holding a stale port, whose funKeys would collide;
   *  2. this image no longer owns the port file, so a warm restart superseded it.
   *
   * `Failed` rather than `Ok(0)`, because the host maps `Failed` to a full reload that still applies the edit.
   */
  private fun refuseIfNotThisImage(request: OpStreamReloadRequest): OpStreamReloadResponse.Failed? {
    val expected = request.expectedImageId
    if (!expected.isNullOrBlank() && expected != HotSwanImageIdentity.token) {
      return OpStreamReloadResponse.Failed(
        "wrong image: this push targets image $expected but reached image ${HotSwanImageIdentity.token} " +
          "— that server does not own the composition on screen, so its reload would be invisible. " +
          "Re-read the port file (its `image=` line names the live one); this build does a full reload.",
      )
    }
    val ownership = HotSwanImageIdentity.ownershipVerdict()
    if (ownership is HotSwanImageOwnership.Superseded) {
      return OpStreamReloadResponse.Failed(
        "superseded image: this server is image ${HotSwanImageIdentity.token}, but the port file now " +
          "names image ${ownership.ownerToken} — a warm restart replaced the composition this registry " +
          "feeds, so installing here would change nothing on screen. This build does a full reload.",
      )
    }
    return null
  }
}

// ─── iOS reload-health channel (frames 0x1D request / 0x1E response) ─────────────────────────────────

/** One point-in-time read of [IosReloadHealthRecorder], reported by the host's `/api/reload-health` iOS leg. */
data class IosReloadHealthSnapshot(
  /** Unhandled exceptions the crash backstop contained after a reload (process kept alive). */
  val containedCount: Long,
  /** Wall-clock millis of the last containment, or null. */
  val lastContainedAtUnixMs: Long?,
  /** Class simple name of the last contained throwable, or null. */
  val lastContainedKey: String?,
  /** Number of applied reloads ([IosReloadHealthRecorder.recordReloadApplied]). */
  val reloadGeneration: Long,
  /**
   * Contained crashes in the current reload epoch: how close the backstop's loop guard is to letting the next
   * throw abort the app. Reset on every applied reload.
   */
  val containsThisEpoch: Long = 0L,
  /** The backstop's loop-guard budget, sent so the host does not mirror the constant. */
  val containBudget: Long = 0L,
  /**
   * Reloads replied `Ok` and then reverted post-settle (shape mismatch or per-key crash containment), so the
   * screen still shows the old code. Separate from [containedCount].
   */
  val revertedCount: Long = 0L,
  /** Wall-clock millis of the last revert, or null. */
  val lastRevertedAtUnixMs: Long? = null,
  /** Key of the last revert (`funKey=<k> <cause>`), or null. */
  val lastRevertedKey: String? = null,
  /** Reloads kept by resetting the composable's group: the new code is on screen but its state is gone. */
  val stateResetCount: Long = 0L,
  /** Wall-clock millis of the last state-resetting keep, or null. */
  val lastStateResetAtUnixMs: Long? = null,
  /** Key of the last state-resetting keep (`funKey=<k>`), or null. */
  val lastStateResetKey: String? = null,
  /**
   * Distinct kinds of state the codec cannot save (`HotSwanStateCodec.dropKindCount()`); such state restores
   * to its initial value after a warm restart.
   */
  val unsaveableStateKinds: Long = 0L,
  /** The image that answered ([HotSwanImageIdentity.installedToken]), or null when none was installed. */
  val imageId: String? = null,
  /**
   * Main-thread stall episodes reported by `IosMainThreadStallWatchdog`. Neither a containment (the watchdog
   * cannot preempt the main thread) nor an attribution (it cannot see what was running).
   */
  val mainThreadStallCount: Long = 0L,
  /** Wall-clock millis of the last reported stall, or null. */
  val lastMainThreadStallAtUnixMs: Long? = null,
  /** How long the main queue had been undrained at the last report, or null. */
  val lastMainThreadStalledForMs: Long? = null,
  /** Reload generation observed before the last stall, or null if none (distinct from generation 0). */
  val lastMainThreadStallGeneration: Long? = null,
  /** The deadline the last stall crossed, or null. */
  val lastMainThreadStallDeadlineMs: Long? = null,
  /**
   * Running recomposers, or null when unknown. Zero means a contained `LaunchedEffect` throw cancelled the
   * recomposer's effect job: the app lives on but nothing recomposes any more.
   */
  val runningRecomposers: Int? = null,
)

/**
 * Containments recorded by another image of this process. A Kotlin `object` is per image, and the
 * warm-restart entry throw is caught by the base image while a later image owns the health channel.
 */
class CrossImageContainments(
  /** Containments other images recorded (the reader returns null instead of 0). */
  val count: Long,
  /** Key of the most recent cross-image containment. */
  val lastKey: String,
  /** Wall-clock millis of the most recent cross-image containment. */
  val lastAtUnixMs: Long,
)

/**
 * Device-side reload-health ledger the `0x1D` frame answers from. Written by `:interpreter-runtime-compose`
 * (`IosReloadCrashBackstop`, `HotSwanBlocks.revertToBaseline`) and read on the socket worker. It lives in
 * this transport module because the dependency points compose -> native.
 *
 * Every field is atomic, and each (key, timestamp) pair is one immutable value, so reads are never torn;
 * a snapshot may briefly pair count `n` with stamp `n-1`. Writers supply timestamps, so common code needs
 * no `platform.*`.
 */
object IosReloadHealthRecorder {

  private class EventStamp(val key: String, val atUnixMs: Long)

  /** One reported stall, kept as one value so it is never read torn. */
  private class StallStamp(
    val stalledForMs: Long,
    val atUnixMs: Long,
    val reloadGeneration: Long?,
    val deadlineMs: Long,
  )

  private val containedCount = AtomicLong(0L)
  private val lastContainment = AtomicReference<EventStamp?>(null)
  private val reloadGeneration = AtomicLong(0L)
  private val revertedCount = AtomicLong(0L)
  private val lastRevert = AtomicReference<EventStamp?>(null)
  private val stateResetCount = AtomicLong(0L)
  private val unsaveableKinds = AtomicLong(0L)
  private val lastStateReset = AtomicReference<EventStamp?>(null)

  /**
   * The pending "a previous reload was reverted" reason. Set by [recordRevert] (first wins) and cleared by
   * [OpStreamReloadHandler.handle] on the next push, which replies `RestartRequired`. A latch, because a
   * revert has no reply of its own.
   */
  private val latchedRevertReason = AtomicReference<String?>(null)

  /** Contained crashes in the current reload epoch; 0 when none. */
  private val containsThisEpoch = AtomicLong(0L)

  /** The backstop's loop-guard budget. */
  private val containBudget = AtomicLong(0L)

  /** Reported main-thread stall episodes, cumulative. */
  private val mainThreadStallCount = AtomicLong(0L)

  /** The last stall, as one immutable value. */
  private val lastMainThreadStall = AtomicReference<StallStamp?>(null)

  @kotlin.concurrent.Volatile
  private var crossImageReader: (() -> CrossImageContainments?)? = null

  /**
   * Installs the reader that folds containments recorded by other images into [snapshot]. The process-wide
   * channel is the C environment (shared by every image); the reader is injected because this module has no
   * `platform.posix`. A throwing reader counts as no records.
   */
  fun installCrossImageContainmentReader(reader: (() -> CrossImageContainments?)?) {
    crossImageReader = reader
  }

  /** Reads [IosReloadHealthSnapshot.runningRecomposers]; installed by the Compose module, null = unknown. */
  private var runningRecomposersReader: (() -> Int?)? = null

  fun installRunningRecomposersReader(reader: (() -> Int?)?) {
    runningRecomposersReader = reader
  }

  /** Records one applied reload (op-stream install or warm-restart root restore). */
  fun recordReloadApplied() {
    reloadGeneration.incrementAndFetch()
    // A new epoch: the backstop resets its loop-guard counter here, so the mirrored figure resets too.
    containsThisEpoch.store(0L)
    containBudget.store(0L)
  }

  /**
   * Records an accepted reload that was reverted post-settle; a non-null [latchReason] is latched for the
   * next reply (see [latchedRevertReason]). Stamp before count, as in [recordContainment].
   */
  fun recordRevert(key: String, atUnixMs: Long, latchReason: String? = null) {
    lastRevert.store(EventStamp(key, atUnixMs))
    revertedCount.incrementAndFetch()
    if (latchReason != null) latchedRevertReason.compareAndSet(null, latchReason)
  }

  /** Reads and clears the pending revert reason. */
  fun consumeLatchedRevertReason(): String? = latchedRevertReason.exchange(null)

  /** Records a kept reload that reset the composable's state. */
  fun recordStateReset(key: String, atUnixMs: Long) {
    lastStateReset.store(EventStamp(key, atUnixMs))
    stateResetCount.incrementAndFetch()
  }

  /** Publishes how many kinds of state cannot be saved (a level, not an event). */
  fun recordUnsaveableStateKinds(kinds: Long) {
    unsaveableKinds.store(kinds)
  }

  /**
   * Records one suppressed unhandled exception. Not necessarily caused by the reload: the backstop
   * suppresses every throwable in its window. The stamp is stored before the count and [snapshot] reads the
   * count first, so `containedCount > 0` always comes with a stamp.
   */
  fun recordContainment(key: String, atUnixMs: Long, epochContains: Long = 0L, epochBudget: Long = 0L) {
    lastContainment.store(EventStamp(key, atUnixMs))
    containedCount.incrementAndFetch()
    if (epochContains > 0L) {
      containsThisEpoch.store(epochContains)
      containBudget.store(epochBudget)
    }
  }

  /** The applied-reload counter, without building a whole [snapshot]. */
  fun currentReloadGeneration(): Long = reloadGeneration.load()

  /**
   * Records one reported main-thread stall. An observation only, kept apart from [containedCount]. Not
   * folded across images: the watchdog and the responder always run in the same image.
   */
  fun recordMainThreadStall(
    stalledForMs: Long,
    atUnixMs: Long,
    reloadGeneration: Long?,
    deadlineMs: Long,
  ) {
    lastMainThreadStall.store(StallStamp(stalledForMs, atUnixMs, reloadGeneration, deadlineMs))
    mainThreadStallCount.incrementAndFetch()
  }

  /**
   * Point-in-time read for the `0x1D` responder. Containments from other images are added (an event is
   * recorded in exactly one place), and the more recent `lastContained*` pair wins.
   */
  fun snapshot(): IosReloadHealthSnapshot {
    val count = containedCount.load()
    val stamp = lastContainment.load()
    val reverts = revertedCount.load()
    val revertStamp = lastRevert.load()
    val stateResets = stateResetCount.load()
    val stateResetStamp = lastStateReset.load()
    val stalls = mainThreadStallCount.load()
    val stallStamp = lastMainThreadStall.load()
    val cross = try {
      crossImageReader?.invoke()
    } catch (_: Throwable) {
      null // a diagnostic read must never be able to fail a health poll
    }
    val newest: EventStamp? = when {
      cross == null -> stamp
      stamp == null || cross.lastAtUnixMs >= stamp.atUnixMs -> EventStamp(cross.lastKey, cross.lastAtUnixMs)
      else -> stamp
    }
    return IosReloadHealthSnapshot(
      containedCount = count + (cross?.count ?: 0L),
      lastContainedAtUnixMs = newest?.atUnixMs,
      lastContainedKey = newest?.key,
      reloadGeneration = reloadGeneration.load(),
      containsThisEpoch = containsThisEpoch.load(),
      containBudget = containBudget.load(),
      revertedCount = reverts,
      stateResetCount = stateResets,
      lastStateResetAtUnixMs = stateResetStamp?.atUnixMs,
      lastStateResetKey = stateResetStamp?.key,
      unsaveableStateKinds = unsaveableKinds.load(),
      lastRevertedAtUnixMs = revertStamp?.atUnixMs,
      lastRevertedKey = revertStamp?.key,
      imageId = HotSwanImageIdentity.installedToken,
      mainThreadStallCount = stalls,
      lastMainThreadStallAtUnixMs = stallStamp?.atUnixMs,
      lastMainThreadStalledForMs = stallStamp?.stalledForMs,
      lastMainThreadStallGeneration = stallStamp?.reloadGeneration,
      lastMainThreadStallDeadlineMs = stallStamp?.deadlineMs,
      runningRecomposers = try {
        runningRecomposersReader?.invoke()
      } catch (_: Throwable) {
        null // a diagnostic read must never be able to fail a health poll
      },
    )
  }

  /** Test-only reset (process singleton would otherwise leak counts across unit tests). */
  fun resetForTest() {
    containedCount.store(0L)
    lastContainment.store(null)
    reloadGeneration.store(0L)
    revertedCount.store(0L)
    lastRevert.store(null)
    latchedRevertReason.store(null)
    containsThisEpoch.store(0L)
    containBudget.store(0L)
    mainThreadStallCount.store(0L)
    lastMainThreadStall.store(null)
    stateResetCount.store(0L)
    unsaveableKinds.store(0L)
    lastStateReset.store(null)
    crossImageReader = null
    runningRecomposersReader = null
  }
}

/**
 * Responder for `0x1D` IOS_RELOAD_HEALTH_REQUEST, the iOS counterpart of the JVM server's `0x15` frame.
 * Ignores the payload and replies with small JSON built from [IosReloadHealthRecorder]. Reads only atomics,
 * so it runs on the accept worker without a compose-thread hop.
 */
object IosReloadHealthHandler {

  // Must match `Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST/_RESPONSE (0x1D/0x1E)` in `:protocol` and
  // the IDE bridge.
  const val FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST: Byte = 0x1D
  const val FRAME_TYPE_IOS_RELOAD_HEALTH_RESPONSE: Byte = 0x1E

  /** Answer one health request [frame] (payload ignored) with an encoded `0x1E` response frame. */
  fun handleFrame(
    @Suppress("UNUSED_PARAMETER") frame: ByteArray,
    snapshot: IosReloadHealthSnapshot = IosReloadHealthRecorder.snapshot(),
  ): ByteArray = encodeResponse(snapshot)

  /** Encode [snapshot] as a full `[0x1E][size:4 BE][json]` response frame. */
  fun encodeResponse(snapshot: IosReloadHealthSnapshot): ByteArray {
    val payload = buildHealthJson(snapshot).encodeToByteArray()
    val frame = ByteArray(5 + payload.size)
    frame[0] = FRAME_TYPE_IOS_RELOAD_HEALTH_RESPONSE
    frame[1] = (payload.size ushr 24).toByte()
    frame[2] = (payload.size ushr 16).toByte()
    frame[3] = (payload.size ushr 8).toByte()
    frame[4] = payload.size.toByte()
    payload.copyInto(frame, 5)
    return frame
  }

  /**
   * The response payload. Optional fields are omitted rather than `null` until they carry something, so a
   * clean device still sends `{"containedCount":0,"reloadGeneration":0}` and older hosts are unaffected.
   */
  fun buildHealthJson(snapshot: IosReloadHealthSnapshot): String = buildString {
    append("{\"containedCount\":").append(snapshot.containedCount)
    snapshot.lastContainedAtUnixMs?.let { append(",\"lastContainedAt\":").append(it) }
    snapshot.lastContainedKey?.let { append(",\"lastContainedKey\":\"").append(escapeJsonString(it)).append('"') }
    append(",\"reloadGeneration\":").append(snapshot.reloadGeneration)
    if (snapshot.revertedCount > 0L) append(",\"revertedCount\":").append(snapshot.revertedCount)
    if (snapshot.containsThisEpoch > 0L) {
      append(",\"containsThisEpoch\":").append(snapshot.containsThisEpoch)
      append(",\"containBudget\":").append(snapshot.containBudget)
    }
    snapshot.lastRevertedAtUnixMs?.let { append(",\"lastRevertedAt\":").append(it) }
    snapshot.lastRevertedKey?.let { append(",\"lastRevertedKey\":\"").append(escapeJsonString(it)).append('"') }
    // A stall is not a caught crash, so it must not reach the host through `containedCount`.
    if (snapshot.mainThreadStallCount > 0L) {
      append(",\"mainThreadStallCount\":").append(snapshot.mainThreadStallCount)
      snapshot.lastMainThreadStalledForMs?.let { append(",\"lastMainThreadStalledForMs\":").append(it) }
      snapshot.lastMainThreadStallDeadlineMs?.let { append(",\"lastMainThreadStallDeadlineMs\":").append(it) }
      snapshot.lastMainThreadStallAtUnixMs?.let { append(",\"lastMainThreadStallAt\":").append(it) }
      snapshot.lastMainThreadStallGeneration?.let { append(",\"lastMainThreadStallGeneration\":").append(it) }
    }
    if (snapshot.unsaveableStateKinds > 0L) {
      append(",\"unsaveableStateKinds\":").append(snapshot.unsaveableStateKinds)
    }
    if (snapshot.stateResetCount > 0L) {
      append(",\"stateResetCount\":").append(snapshot.stateResetCount)
      snapshot.lastStateResetAtUnixMs?.let { append(",\"lastStateResetAt\":").append(it) }
      snapshot.lastStateResetKey?.let {
        append(",\"lastStateResetKey\":\"").append(escapeJsonString(it)).append('"')
      }
    }
    snapshot.imageId?.let { append(",\"imageId\":\"").append(escapeJsonString(it)).append('"') }
    if (snapshot.runningRecomposers == 0) append(",\"runningRecomposers\":0")
    append('}')
  }

  /** Minimal JSON string escaping for the containment key (a throwable class name, but never trust it). */
  private fun escapeJsonString(s: String): String = buildString(s.length) {
    for (ch in s) {
      when {
        ch == '"' -> append("\\\"")
        ch == '\\' -> append("\\\\")
        ch == '\n' -> append("\\n")
        ch == '\r' -> append("\\r")
        ch == '\t' -> append("\\t")
        ch.code < 0x20 -> {
          append("\\u")
          append(ch.code.toString(16).padStart(4, '0'))
        }
        else -> append(ch)
      }
    }
  }
}
