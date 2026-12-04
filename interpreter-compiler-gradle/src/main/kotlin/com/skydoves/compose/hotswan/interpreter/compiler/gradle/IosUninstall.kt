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
import java.net.InetSocketAddress
import java.net.Socket

// Uninstall: settles a revert on the device instead of with a relink.
//
// The device runs the install-time baseline plus every block ever pushed into it. When a save returns the source
// to the baseline there is nothing to push, yet the blocks earlier reloads installed are still on screen. Without
// this the only remedy is the full reload (`iosUnaccountedInstallRefusalOrNull`), whose warm restart also ends the
// delta tier for the process.
//
// The device drops the named blocks on its compose thread (`HotSwanBlocks.uninstall`) and answers with the
// complete registry that is left. The stats frame cannot serve here: its install counters only grow, so a key
// uninstalled once would be named as installed on every later save.

/** What the device answered to an uninstall. */
internal sealed class IosUninstallOutcome {
  /**
   * A positive reply. [uninstalled] had a block and lost it, [discarded] is the subset whose composed state went
   * with it, and [live] is every key still running a block afterwards (complete, unlike the stats frame).
   */
  data class Done(
    val imageId: String?,
    val uninstalled: List<Int>,
    val discarded: List<Int>,
    val live: List<Int>,
    /** How many literal patches the device dropped with the blocks; null when it dropped none on request. */
    val literalsDropped: Int? = null,
  ) : IosUninstallOutcome()

  /** The device refused by name and touched nothing. */
  data class Refused(val reason: String) : IosUninstallOutcome()

  /** No positive reply: a runtime older than the frame, an unreadable reply, or silence. */
  data class NoAnswer(val why: String) : IosUninstallOutcome()
}

/** The reply cap. Larger than the health frame's: the live list names every installed block. */
internal const val IOS_UNINSTALL_MAX_RESPONSE_BYTES: Int = 256 * 1024

/** Kill switch: `-Dhotswan.test.iosUninstall=false` keeps the full reload for every revert. */
internal fun iosUninstallEnabled(): Boolean = System.getProperty("hotswan.test.iosUninstall") != "false"

/**
 * The `0x23` request frame. Byte-for-byte the KN runtime's `IosUninstallHandler.encodeRequest`; both sides pin
 * the same golden vector.
 */
internal fun encodeIosUninstallRequest(
  expectedImageId: String?,
  funKeys: IntArray,
  literalKeys: List<String> = emptyList(),
): ByteArray {
  val image = expectedImageId.orEmpty().toByteArray(Charsets.UTF_8)
  require(image.size <= 0xFFFF) { "image token longer than 65535 bytes" }
  // The optional trailer `[count:4]{[len:4][utf8]}` is written only when there are keys, so every other frame is
  // unchanged. An older runtime refuses the trailer as malformed, which keeps the full reload.
  val strings = literalKeys.map { it.toByteArray(Charsets.UTF_8) }
  val trailer = if (strings.isEmpty()) 0 else 4 + strings.sumOf { 4 + it.size }
  val payloadSize = 2 + image.size + 4 + 4 * funKeys.size + trailer
  val out = java.nio.ByteBuffer.allocate(5 + payloadSize)
  out.put(Protocol.FRAME_TYPE_IOS_UNINSTALL_REQUEST).putInt(payloadSize)
  out.putShort(image.size.toShort()).put(image).putInt(funKeys.size)
  for (key in funKeys) out.putInt(key)
  if (strings.isNotEmpty()) {
    out.putInt(strings.size)
    for (bytes in strings) out.putInt(bytes.size).put(bytes)
  }
  return out.array()
}

/** Parse a `0x24` payload. Anything short of a well-formed positive reply is not one. Pure. */
internal fun parseIosUninstallReply(json: String): IosUninstallOutcome {
  val obj = runCatching { MiniJson.parse(json) }.getOrNull() as? Map<*, *>
    ?: return IosUninstallOutcome.NoAnswer("the uninstall reply is not a JSON object")
  fun ints(name: String): List<Int>? =
    (obj[name] as? List<*>)?.map { (it as? Number)?.toInt() ?: return null }
  return when (obj["ok"]) {
    true -> {
      val live = ints("live") ?: return IosUninstallOutcome.NoAnswer("the uninstall reply names no live registry")
      IosUninstallOutcome.Done(
        imageId = obj["imageId"] as? String,
        uninstalled = ints("uninstalled") ?: return IosUninstallOutcome.NoAnswer("the uninstall reply lists nothing"),
        discarded = ints("discarded").orEmpty(),
        live = live,
        literalsDropped = (obj["literalsDropped"] as? Number)?.toInt(),
      )
    }
    false -> IosUninstallOutcome.Refused((obj["reason"] as? String)?.takeIf { it.isNotBlank() } ?: "no reason given")
    else -> IosUninstallOutcome.NoAnswer("the uninstall reply carries no verdict")
  }
}

/**
 * Asks `127.0.0.1:[port]` to put [funKeys] back on their compiled bodies. Never throws. An older runtime answers
 * the unknown type with a `0x1C` refusal and touches nothing; that and every other failure is [NoAnswer].
 */
internal fun sendIosUninstall(
  port: Int,
  expectedImageId: String?,
  funKeys: IntArray,
  literalKeys: List<String> = emptyList(),
  connectTimeoutMs: Int = 400,
  readTimeoutMs: Int = 3_000,
): IosUninstallOutcome = try {
  Socket().use { socket ->
    socket.tcpNoDelay = true
    socket.connect(InetSocketAddress("127.0.0.1", port), connectTimeoutMs)
    // The device answers after a main-thread hop, which waits for the frame being composed.
    socket.soTimeout = readTimeoutMs
    socket.getOutputStream().apply {
      write(encodeIosUninstallRequest(expectedImageId, funKeys, literalKeys))
      flush()
    }
    val input = DataInputStream(socket.getInputStream())
    val type = input.readByte()
    if (type != Protocol.FRAME_TYPE_IOS_UNINSTALL_RESPONSE) {
      IosUninstallOutcome.NoAnswer(
        "the app answered frame type 0x%02x, so its HotSwan runtime predates the uninstall".format(type),
      )
    } else {
      val size = input.readInt()
      if (size !in 0..IOS_UNINSTALL_MAX_RESPONSE_BYTES) {
        IosUninstallOutcome.NoAnswer("the uninstall reply declares $size bytes")
      } else {
        parseIosUninstallReply(String(ByteArray(size).also { input.readFully(it) }, Charsets.UTF_8))
      }
    }
  }
} catch (@Suppress("SwallowedException") e: Exception) {
  IosUninstallOutcome.NoAnswer("no uninstall reply (${e.javaClass.simpleName})")
}

/**
 * Which of [declKeys] the app still runs a block for, or null when it could not say. Read from the complete
 * registry that an uninstall of no keys answers with (it drops nothing). The stats frame cannot answer this: its
 * counters only grow, so it keeps naming a key an uninstall already put back.
 */
internal fun iosStillRunning(
  port: Int,
  expectedImageId: String?,
  declKeys: Collection<String>,
  uninstall: (Int, String?, IntArray, List<String>) -> IosUninstallOutcome,
): Set<String>? {
  if (!iosUninstallEnabled()) return null
  val reply = uninstall(port, expectedImageId, IntArray(0), emptyList()) as? IosUninstallOutcome.Done ?: return null
  val live = reply.live.toSet()
  return declKeys.filterTo(LinkedHashSet()) { declKeyToFunKey(it) in live }
}

/**
 * Why a positive reply does not yet let the reload report the app as current, or null when it does. Pure.
 *
 * Every [requested] key must be gone, and no key the device still runs may be one this task can name and does
 * not account for. A live key that no manifest of this task declares belongs to another module, whose own reload
 * handles its revert; this is the same reading [iosUnaccountedInstallRefusalOrNull] applies to a complete list.
 */
internal fun iosUninstallUnsettledReason(
  reply: IosUninstallOutcome.Done,
  requested: Set<Int>,
  nameOfFunKey: (Int) -> String?,
  accounted: (String) -> Boolean,
): String? {
  val stillLive = reply.live.filter { it in requested }
  if (stillLive.isNotEmpty()) {
    return "the app still runs ${stillLive.size} of the ${requested.size} block(s) it was asked to drop"
  }
  val unaccounted = reply.live.mapNotNull(nameOfFunKey).filterNot(accounted)
  if (unaccounted.isNotEmpty()) {
    return "the app still runs ${namedOrSummarised(unaccounted)}, which this build is not sending"
  }
  return null
}

/**
 * A revert the device settled. [retired] is every declaration the device confirmed no longer runs a block (the
 * host's records may drop all of them), [uninstalled] the subset that had one, and [discarded] those whose
 * composed state went with it.
 */
internal class IosUninstallSettlement(
  val retired: Set<String>,
  val uninstalled: List<String>,
  val discarded: List<String>,
  /** Literal patches the device dropped with the blocks, which the put-back bodies would have read. */
  val literalsDropped: Int = 0,
)

/** The note a settled revert prints, naming what changed on screen and any state that reset. */
internal fun iosUninstallNote(settled: IosUninstallSettlement): String =
  "${settled.uninstalled.size} composable(s) back on their compiled bodies, because the source reverted them" +
    (if (settled.uninstalled.isEmpty()) "" else ": ${namedOrSummarised(settled.uninstalled)}") +
    (if (settled.discarded.isEmpty()) "" else "; their own `remember`s reset: ${namedOrSummarised(settled.discarded)}") +
    (if (settled.literalsDropped == 0) "" else "; ${settled.literalsDropped} literal patch(es) they would read dropped") +
    ". No relink, and the app process (and its delta tier) keeps running"

/**
 * Settles a revert on the device, or returns null to keep the refusal and its full reload. Two rounds at most:
 * the first drops what the host and the stats frame could name; if the complete registry in its reply names
 * more, the second drops those (a stats list is truncated at ten keys).
 */
internal fun iosSettleRevertByUninstall(
  port: Int,
  expectedImageId: String?,
  unaccounted: Collection<String>,
  nameOfFunKey: (Int) -> String?,
  accounted: (String) -> Boolean,
  uninstall: (Int, String?, IntArray, List<String>) -> IosUninstallOutcome,
  /**
   * The literal keys stamped in the files of [unaccounted]. The bodies this puts back are compiled from source
   * the gate found equal to the image, so a patch they read is stale or redundant (left in place, a reverted
   * literal keeps its patched value). Sent with the first round; the device drops them on the same hop.
   */
  literalKeys: List<String> = emptyList(),
  // Last, so a caller can pass it as a trailing lambda.
  note: (String) -> Unit,
): IosUninstallSettlement? {
  if (!iosUninstallEnabled()) return null
  val uninstalled = LinkedHashSet<Int>()
  val discarded = LinkedHashSet<Int>()
  val asked = LinkedHashSet<Int>()
  var request = unaccounted.map(::declKeyToFunKey).toSet()
  var literals = literalKeys
  var literalsDropped = 0
  repeat(2) {
    asked += request
    when (val outcome = uninstall(port, expectedImageId, request.toIntArray(), literals)) {
      is IosUninstallOutcome.Done -> {
        uninstalled += outcome.uninstalled
        discarded += outcome.discarded
        if (literals.isNotEmpty() && outcome.literalsDropped == null) {
          note(
            IOS_DIAGNOSTIC_NOTE_HEAD + "the app put the blocks back but could not drop the literal patches their " +
              "compiled bodies read, so this revert takes the full reload",
          )
          return null
        }
        literalsDropped += outcome.literalsDropped ?: 0
        literals = emptyList()
        val why = iosUninstallUnsettledReason(outcome, request, nameOfFunKey, accounted) ?: return IosUninstallSettlement(
          retired = asked.mapNotNullTo(LinkedHashSet(), nameOfFunKey),
          uninstalled = uninstalled.mapNotNull(nameOfFunKey),
          discarded = discarded.mapNotNull(nameOfFunKey),
          literalsDropped = literalsDropped,
        )
        val more = outcome.live.filter { key -> nameOfFunKey(key)?.let { !accounted(it) } == true }.toSet() - request
        if (more.isEmpty()) {
          note(IOS_DIAGNOSTIC_NOTE_HEAD + "the uninstall did not settle this revert ($why), so it takes the full reload")
          return null
        }
        request = more
      }
      is IosUninstallOutcome.Refused -> {
        note(IOS_DIAGNOSTIC_NOTE_HEAD + "the app refused the uninstall (${outcome.reason}), so this revert takes the full reload")
        return null
      }
      is IosUninstallOutcome.NoAnswer -> {
        note(IOS_DIAGNOSTIC_NOTE_HEAD + "no uninstall was possible (${outcome.why}), so this revert takes the full reload")
        return null
      }
    }
  }
  note(IOS_DIAGNOSTIC_NOTE_HEAD + "the uninstall did not settle this revert in two rounds, so it takes the full reload")
  return null
}

/**
 * The literal keys stamped in [sources], read from the compiler's manifests in [literalKeyDirs]
 * (`literal-keys/` beside each op-stream manifest). A manifest names its source on its third line and its keys after
 * the fifth; one that cannot be read, or names another file, contributes nothing. Pure except for the reads.
 */
internal fun iosLiteralKeysOfSources(literalKeyDirs: Collection<File>, sources: Collection<String>): List<String> {
  if (sources.isEmpty()) return emptyList()
  val wanted = sources.toSet()
  val keys = LinkedHashSet<String>()
  for (dir in literalKeyDirs) {
    val manifests = dir.listFiles { f -> f.isFile && f.name.endsWith(".keys") } ?: continue
    for (manifest in manifests) {
      val lines = runCatching { manifest.readLines() }.getOrNull() ?: continue
      val source = lines.getOrNull(2)?.removePrefix("source: ") ?: continue
      if (source in wanted) lines.drop(5).filterTo(keys) { it.isNotBlank() }
    }
  }
  return keys.toList()
}
