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
@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class, ExperimentalNativeApi::class)

package com.skydoves.compose.hotswan.ios

import androidx.compose.runtime.Recomposer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import com.skydoves.compose.hotswan.interpreter.runtime.Interpreter
import com.skydoves.compose.hotswan.reload.HotSwanBlocks
import com.skydoves.compose.hotswan.reload.HotSwanImageIdentity
import com.skydoves.compose.hotswan.reload.HotSwanIosSocketServer
import com.skydoves.compose.hotswan.reload.HotSwanLiteralReads
import com.skydoves.compose.hotswan.reload.interpretedLiteralKeysOf
import com.skydoves.compose.hotswan.reload.LITERAL_KIND_COLOR
import com.skydoves.compose.hotswan.reload.LITERAL_KIND_DP
import com.skydoves.compose.hotswan.reload.LITERAL_KIND_SP
import com.skydoves.compose.hotswan.reload.HotSwanReloadDiag
import com.skydoves.compose.hotswan.reload.IosMainThreadStallWatchdog
import com.skydoves.compose.hotswan.reload.IosReloadHealthRecorder
import com.skydoves.compose.hotswan.reload.IosReloadRejectionRecorder
import com.skydoves.compose.hotswan.reload.IosUninstallResult
import com.skydoves.compose.hotswan.reload.LiteralPatchConfirmRecord
import com.skydoves.compose.hotswan.reload.LiteralPatchReloadCodec
import com.skydoves.compose.hotswan.reload.LiteralPatchReloadRequest
import com.skydoves.compose.hotswan.reload.OpStream
import com.skydoves.compose.hotswan.reload.RawValueClassConst
import kotlin.concurrent.AtomicInt
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlin.concurrent.Volatile
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.Platform
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import platform.Foundation.NSData
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSLog
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.writeToFile
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_sync

private const val TAG = "HOTSWAN"

/**
 * Whether this binary may open the hot-reload loopback listener: only a debug-linked binary
 * (`Platform.isDebugBinary`, decided by the linker for KGP's `NativeBuildType.DEBUG`). Deliberately not a
 * knob, so a release build cannot carry HotSwan because someone forgot a flag. Pure so both verdicts are
 * testable (a test binary is always linked debug).
 */
internal fun hotSwanShouldStartReloadServer(isDebugBinary: Boolean): Boolean = isDebugBinary

/**
 * On-device op-stream reload server: opens a loopback TCP port ([HotSwanIosSocketServer]) so the host can
 * push reload frames into the live process, installs them into the live composition, and publishes the
 * port to `Documents/hotswan_v2_port`. The host finds that file via `simctl get_app_container`; the
 * simulator shares the host filesystem and loopback, so no `adb forward` equivalent is needed.
 *
 * Streams are applied by [HotSwanBlocks.install], which captures main-thread-confined slot-table state, so
 * the accept worker hops to the main thread synchronously ([dispatchSyncMain]) and the socket's
 * `Ok(installedCount)` is accurate.
 */
object HotSwanReloadServer {

  @Volatile
  private var started: Boolean = false

  private var server: HotSwanIosSocketServer? = null

  /**
   * Report-only main-thread hang watchdog, tied to the server's lifecycle. Not in [HotSwanIosSocketServer]:
   * unit tests construct that class without a main run loop, where the probe would record phantom stalls.
   */
  private var stallWatchdog: IosMainThreadStallWatchdog? = null

  // Value-class const kinds (mirror the producer's `VC_*` vocabulary + the wire `RawValueClassConst.kind`).
  private const val VC_COLOR: Int = 1
  private const val VC_DP: Int = 2
  private const val VC_SP: Int = 3

  /** Compose's running recomposers as the main thread sees them, -1 until one has run. See `ensureStarted`. */
  private val runningRecomposers = AtomicInt(-1)

  /**
   * Idempotently binds and serves. Safe to call from every composition of [HotSwanReloadableRoot].
   *
   * A release binary binds nothing ([hotSwanShouldStartReloadServer]). This check has to live at runtime:
   * Kotlin/Native has one build-type-agnostic `main` compilation per target, so the instrumentation also
   * rides a Release simulator link and the Gradle side can only warn.
   *
   * Keep the signature zero-argument: it is in the framework's ObjC header, and a parameter would rename
   * the selector under Swift hosts that call it.
   */
  fun ensureStarted() {
    ensureStarted(isDebugBinary = Platform.isDebugBinary)
  }

  /** [ensureStarted] with its one input injected, so both build-type verdicts are testable. */
  internal fun ensureStarted(isDebugBinary: Boolean) {
    if (started) return
    if (!hotSwanShouldStartReloadServer(isDebugBinary)) {
      // Latched like a successful start so this is logged once, not on every composition.
      started = true
      NSLog(
        "$TAG HotSwanReloadServer NOT started: this is a RELEASE binary. No loopback port is bound and " +
          "no reload push can be accepted — hot reload requires a debug build.",
      )
      return
    }
    started = true
    // Wire image identity before the first byte can arrive: a `dlopen`'d warm-restart image is a second
    // Kotlin world with its own registry and listener ([HotSwanImageIdentity]). The owner probe makes a
    // superseded server refuse pushes, and the containment reader reports process-wide containments
    // ([hotSwanReadCrossImageContainments]). Compose's running-recomposer set is `@ThreadLocal` on
    // Kotlin/Native, visible only on the main thread, so a main-thread collector mirrors its size for the
    // `0x1D` reply, which is answered on the socket worker.
    HotSwanImageIdentity.install(HotSwanReloadDiag.imageToken)
    HotSwanImageIdentity.installOwnerProbe(::readPortFileImageToken)
    // Before the listener binds: a stream that reads a literal is refused at install while no reader is set.
    HotSwanLiteralReads.reader = ::readInterpretedLiteral
    HotSwanLiteralReads.retire = Interpreter::forgetLiteralSites
    IosReloadHealthRecorder.installCrossImageContainmentReader(::hotSwanReadCrossImageContainments)
    IosReloadHealthRecorder.installRunningRecomposersReader { runningRecomposers.value.takeIf { it >= 0 } }
    MainScope().launch {
      Recomposer.runningRecomposers.collect { running ->
        if (running.isNotEmpty() || runningRecomposers.value >= 0) runningRecomposers.value = running.size
      }
    }
    val socketServer = HotSwanIosSocketServer(
      install = ::installReload,
      runOnComposeThread = ::dispatchSyncMain,
      onPortBound = ::writePortFile,
      // 0x0F fast path: a snapshot write into the literal map, so state is preserved and nothing relinks.
      applyLiteralPatch = ::applyLiteralPatch,
      // The literal render-confirm: the generation this apply armed, and the liveness `0x1F` reports.
      literalPatchGeneration = ::literalPatchGenerationOfLastApply,
      literalPatchConfirm = ::literalPatchConfirmRecord,
      uninstall = ::uninstallReload,
      // Drops the literal patches that the restored compiled bodies would read.
      dropLiteralOverlay = { keys -> Interpreter.dropLiteralOverlayKeys(keys.joinToString("\n")) },
    )
    val port = socketServer.start()
    server = socketServer
    if (port >= 0) {
      NSLog("$TAG HotSwanReloadServer listening on 127.0.0.1:$port")
    } else {
      NSLog("$TAG HotSwanReloadServer failed to bind (all ports 8601..8620 in use?)")
      // Overwrite the port file anyway, or it keeps naming an older image's (or process's) server. `-1`
      // fails the host parser's port range, so the host reports "app not reachable" and does a full reload.
      writePortFile(port)
    }
    // A runaway loop in a reloaded body never throws, so only a watchdog can name it. It only reports: a
    // Kotlin/Native main thread in a tight loop cannot be preempted. Started even if the bind failed.
    stallWatchdog = IosMainThreadStallWatchdog().also { it.start() }
    // HOTSWAN_DIAG: which image owns this listener (after a warm restart, both images run a server).
    HotSwanReloadDiag.log("server", "event=listen port=$port")
  }

  /**
   * Closes this image's listener when its root leaves the composition. Each warm-restart image binds its
   * own server, so without this every reload leaks a socket until the 8601..8620 range is exhausted.
   * Kotlin globals are per image, so only the old image's own dispose path ([HotSwanReloadableRoot]'s
   * `onDispose`) can reach it.
   *
   * The port file is left alone: by now the new image has usually rewritten it. Resets [started] so a
   * same-image re-entry can rebind.
   */
  fun stop() {
    if (!started && server == null) return
    started = false
    val s = server
    server = null
    s?.stop()
    // A disposed image must not leave a watchdog probing a composition it no longer owns.
    stallWatchdog?.stop()
    stallWatchdog = null
    NSLog("$TAG HotSwanReloadServer stopped (listener closed; port released for the next image)")
    HotSwanReloadDiag.log("server", "event=stop")
  }

  /**
   * Puts [keys] back on their compiled bodies ([HotSwanBlocks.uninstall]) and reports the remaining
   * registry. Runs on the main thread with no composition open, as the group bash for a kept key requires.
   */
  private fun uninstallReload(keys: IntArray): IosUninstallResult {
    val uninstalled = ArrayList<Int>()
    val discarded = ArrayList<Int>()
    for (key in keys) {
      val stateDiscarded = HotSwanBlocks.uninstall(key) ?: continue
      uninstalled += key
      if (stateDiscarded) discarded += key
    }
    NSLog("$TAG reload uninstall: asked=${keys.size} uninstalled=${uninstalled.size} discarded=${discarded.size}")
    return IosUninstallResult(uninstalled, discarded, HotSwanBlocks.liveKeys().toList())
  }

  /**
   * Installs one decoded op-stream for [funKey] on the main thread. Returns whether it was accepted; a
   * rejected stream keeps the compiled baseline and is not counted in the socket's `Ok`.
   */
  private fun installReload(funKey: Int, stream: OpStream, valueParamCount: Int): Boolean {
    // The transport carries no compose.ui, so value-class consts arrive as `RawValueClassConst`
    // placeholders and become real `Color`/`Dp`/`TextUnit` boxes here, before the interpreter's casts
    // see them. An unsupported kind rejects the whole stream rather than installing half of it.
    val hydrated = hydrateValueClassConsts(stream)
    if (hydrated == null) {
      NSLog("$TAG reload install: funKey=$funKey REJECTED (unsupported value-class const kind)")
      HotSwanReloadDiag.log("server", "event=push funKey=$funKey accepted=false reason=value-class-kind")
      // Send the cause to the host, not just the rejected key.
      IosReloadRejectionRecorder.record(
        funKey,
        "the stream carries a value-class constant of a kind this app's HotSwan runtime cannot " +
          "build (it is older than the plugin that produced the stream) — rebuild/relaunch the app",
      )
      return false
    }
    // HOTSWAN_DIAG: pairs with the registry's `install` line to expose a push landing in the wrong image.
    HotSwanReloadDiag.log("server", "event=push funKey=$funKey vpc=$valueParamCount ops=${hydrated.ops.size}")
    val installed = HotSwanBlocks.install(funKey, hydrated, valueParamCount)
    NSLog(
      "$TAG reload install: funKey=$funKey ops=${hydrated.ops.size} consts=${hydrated.consts.size} " +
        "vpc=$valueParamCount accepted=$installed",
    )
    if (installed) dropInterpretedLiteralPatches(hydrated)
    return installed
  }

  /**
   * Drops literal-overlay entries for the keys [stream] reads. Its defaults are the source's current values,
   * and an entry from a patch against older text may name a literal by an offset that now belongs to
   * another literal.
   */
  private fun dropInterpretedLiteralPatches(stream: OpStream) {
    val keys = interpretedLiteralKeysOf(stream)
    if (keys.isEmpty()) return
    val dropped = Interpreter.dropLiteralOverlayKeys(keys.joinToString("\n"))
    if (dropped > 0) NSLog("$TAG reload install: dropped $dropped interpreted literal patch(es) of an older text")
  }

  /**
   * Replaces every [RawValueClassConst] in [stream]'s const pool (recursively) with its boxed value class.
   * Returns [stream] itself when nothing changed, or null when a kind cannot be built.
   */
  private fun hydrateValueClassConsts(stream: OpStream): OpStream? {
    var changed = false
    val out = arrayOfNulls<Any?>(stream.consts.size)
    for (i in stream.consts.indices) {
      when (val c = stream.consts[i]) {
        is RawValueClassConst -> {
          out[i] = hydrateValueClass(c) ?: return null
          changed = true
        }
        is OpStream -> {
          val nested = hydrateValueClassConsts(c) ?: return null
          if (nested !== c) changed = true
          out[i] = nested
        }
        else -> out[i] = c
      }
    }
    return if (changed) OpStream(stream.ops, out) else stream
  }

  /**
   * What an interpreted body's `OP_LOAD_LITERAL` reads. Goes through the same `Interpreter.literalXxx` as the
   * compiled wrapper, so the reading scope subscribes to patches and the key counts as consumed; [kind] then
   * boxes the value class (`Color(Int)` and `Color(Long)` agree on the low 32 bits).
   */
  internal fun readInterpretedLiteral(key: String, default: Any, kind: Int): Any? {
    val raw: Any = when (default) {
      is Int -> Interpreter.literalInt(key, default)
      is Long -> Interpreter.literalLong(key, default)
      is Float -> Interpreter.literalFloat(key, default)
      is Double -> Interpreter.literalDouble(key, default)
      is String -> Interpreter.literalString(key, default)
      else -> default
    }
    return when (kind) {
      LITERAL_KIND_COLOR -> Color((raw as Number).toLong())
      LITERAL_KIND_DP -> Dp((raw as Number).toFloat())
      LITERAL_KIND_SP -> (raw as Number).toFloat().sp
      else -> raw
    }
  }

  /**
   * The boxed value class a [RawValueClassConst] denotes, or null for an unknown kind. [VC_DP] and [VC_SP]
   * carry Float bits; [VC_SP] goes through `.sp` because the `TextUnit` constructor is `internal`.
   * `internal` for the iosTest hydration test.
   */
  internal fun hydrateValueClass(c: RawValueClassConst): Any? = when (c.kind) {
    VC_COLOR -> Color(c.bits)
    VC_DP -> Dp(Float.fromBits(c.bits.toInt()))
    VC_SP -> Float.fromBits(c.bits.toInt()).sp
    else -> null // unknown kind: reject and keep the compiled baseline
  }

  /**
   * Merges a LITERAL_PATCH request into the [Interpreter] literal map on the main thread. Returns how many
   * keys have a registered consumer here (the `0x10` reply); keys nothing reads (e.g. Android-only `res:*`)
   * are stored but not counted, so the IDE falls back instead of reporting a false success.
   */
  private fun applyLiteralPatch(request: LiteralPatchReloadRequest): Int {
    val typed = Interpreter.parseLiteralPatchValues(request.patches, request.types)
    val applied = Interpreter.applyLiteralPatchWithGeneration(typed)
    lastLiteralPatchGeneration = applied.generation
    NSLog(
      "$TAG literal patch: keys=${request.patches.size} parsed=${typed.size} applied=${applied.patched} " +
        "gen=${applied.generation}",
    )
    return applied.patched
  }

  /**
   * The generation the last [applyLiteralPatch] armed, or [Interpreter.NO_LITERAL_PATCH_GENERATION] when it
   * armed nothing (which tells the host not to ask for a confirm). Written and read inside the same
   * `dispatch_sync(main)` hop, so it is exact and deliberately not `@Volatile`.
   */
  private var lastLiteralPatchGeneration: Long = LiteralPatchReloadCodec.NO_GENERATION

  private fun literalPatchGenerationOfLastApply(): Long = lastLiteralPatchGeneration

  /**
   * The `0x1F` confirm probe: what the composition has done with the newest literal patch. Read on the
   * socket worker without a main-thread hop (see [Interpreter.literalPatchLiveness]); `null` before any
   * patch, which the host reads as "no record", not a failure.
   */
  private fun literalPatchConfirmRecord(): LiteralPatchConfirmRecord? =
    Interpreter.literalPatchLiveness()?.let {
      LiteralPatchConfirmRecord(it.generation, it.keysPatched, it.keysObserved)
    }

  /** Test seam for the release gate: is a listener alive in this image? */
  internal val isServingForTest: Boolean
    get() = server != null

  /** Test seam for the release gate: a Release binary must not run the stall watchdog either. */
  internal val isStallWatchdogRunningForTest: Boolean
    get() = stallWatchdog != null

  /** Runs [block] synchronously on the main queue, so the socket's reply reflects what it did. */
  private fun dispatchSyncMain(block: () -> Unit) {
    dispatch_sync(dispatch_get_main_queue(), block)
  }

  private fun writePortFile(port: Int) {
    val path = hotSwanPortFilePath()
    val content = hotSwanPortFileContent(port, HotSwanImageIdentity.token)
    val ok = content.encodeToByteArray().toNSData().writeToFile(path, atomically = true)
    NSLog("$TAG port file $path written=$ok (port=$port image=${HotSwanImageIdentity.token})")
    // HOTSWAN_DIAG: the image that wrote the port file last owns every later push.
    HotSwanReloadDiag.log("server", "event=portfile port=$port written=$ok path=$path")
  }

  /**
   * The image token in the port file, or null if absent or unreadable ("unknown", which never refuses).
   * Installed as [HotSwanImageIdentity]'s owner probe, so a superseded server refuses pushes.
   */
  private fun readPortFileImageToken(): String? =
    hotSwanParsePortFileImage(
      try {
        NSString.stringWithContentsOfFile(hotSwanPortFilePath(), encoding = NSUTF8StringEncoding, error = null)
      } catch (_: Throwable) {
        null
      },
    )

  /** ByteArray → NSData (mirrors HotSwanStateCodec's private helper) for the atomic port-file write. */
  private fun ByteArray.toNSData(): NSData {
    if (isEmpty()) return NSData()
    return usePinned { pinned ->
      NSData.create(bytes = pinned.addressOf(0), length = size.convert())
    }
  }
}

/**
 * `Documents/hotswan_v2_port`: where [HotSwanReloadServer] publishes its bound port for host discovery
 * (`simctl get_app_container <udid> <bundle> data` → `<container>/Documents/hotswan_v2_port`). Mirrors
 * [defaultHotSwanStateFilePath]'s directory resolution.
 */
fun hotSwanPortFilePath(): String {
  val docs = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true)
    .firstOrNull() as? String
  return (docs ?: NSTemporaryDirectory().trimEnd('/')) + "/hotswan_v2_port"
}

/** Prefix of the port file's second line, the image-identity record. A cross-build wire constant. */
internal const val HOTSWAN_PORT_FILE_IMAGE_PREFIX: String = "image="

/**
 * The port file's contents: the bound [port] on the first line and `image=<token>` on the second, so the
 * host can tell which image (base or warm-restart) owns the listener. A separate line because the host
 * parser takes the first line that parses as a port; a suffix would break it. A negative [port] (bind
 * failure) is written verbatim and reads as "not reachable".
 */
internal fun hotSwanPortFileContent(port: Int, imageToken: String): String =
  "$port\n$HOTSWAN_PORT_FILE_IMAGE_PREFIX$imageToken\n"

/**
 * The image token in [raw] (a port file's contents), or null when there is no `image=` line. Null means
 * unknown, which callers treat as "do not refuse anything".
 */
internal fun hotSwanParsePortFileImage(raw: String?): String? = raw
  ?.lineSequence()
  ?.map { it.trim() }
  ?.firstOrNull { it.startsWith(HOTSWAN_PORT_FILE_IMAGE_PREFIX) }
  ?.removePrefix(HOTSWAN_PORT_FILE_IMAGE_PREFIX)
  ?.takeIf { it.isNotBlank() }
