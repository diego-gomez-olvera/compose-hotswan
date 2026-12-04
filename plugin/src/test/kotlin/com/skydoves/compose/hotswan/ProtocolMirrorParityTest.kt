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
package com.skydoves.compose.hotswan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * **Every `FRAME_TYPE_*` this module hand-copies must equal the byte `:protocol` actually assigns.**
 *
 * `:protocol` is deliberately off the IDE plugin's classpath (see `plugin/build.gradle.kts`), so the
 * wire constants live here as hand-maintained mirrors. There is no compiler check on a mirror: if
 * `Protocol.kt` renumbers a pair and one mirror does not follow, the IDE asks on a byte the device
 * dispatches elsewhere. The device answers `0x12 {"type":"failed",...}` and closes the connection, and
 * a caller that swallows the failure (as `confirmLiteralPatchRender` does through
 * `runCatching{}.getOrDefault("")`) silently loses the feature on every platform.
 *
 * Tests that drive [literalPatchVerdict] directly with a JSON body cannot see this, because the frame
 * byte is upstream of all of them. This test reads `Protocol.kt` as a source file and compares, so a
 * renumbering breaks the build instead of a feature.
 *
 * ## The same hazard on the iOS leg
 * The Kotlin/Native iOS runtime under `hotswan-ios/` hand-mirrors these ids for the same reason the
 * plugin does (it cannot depend on `:protocol`), and its KDoc states the rule only in prose: changing
 * an id requires changing all three sites together. [pluginSources] walks `plugin/src/main` only, and
 * no `iosArm64Test` tier can compare against `:protocol` because `:protocol` is not on that classpath
 * by construction. The JVM source scan is the only vantage point from which both halves of that wire
 * are visible at once, so the KN mirrors, the IDE's own iOS clients, and the LOCKSTEP prose are all
 * pinned here, including one deliberate divergence (`0x1D/0x1E` vs `0x15/0x16`) pinned as a divergence.
 */
class ProtocolMirrorParityTest {

  /**
   * Every mirror in the IDE plugin, by the name `Protocol.kt` declares it under. Each entry is a
   * constant this module would otherwise be free to get silently wrong.
   *
   * Kept as an explicit list rather than "scan the plugin for `FRAME_TYPE_*`" because the point is
   * coverage: a new mirror added without a line here would not be checked, and the count assertion
   * below is what makes that omission visible.
   */
  private val mirroredFrameTypes = listOf(
    "FRAME_TYPE_HEARTBEAT" to FRAME_TYPE_HEARTBEAT,
    "FRAME_TYPE_RELOAD_CONFIRM_REQUEST" to FRAME_TYPE_RELOAD_CONFIRM_REQUEST,
    "FRAME_TYPE_RELOAD_CONFIRM_RESPONSE" to FRAME_TYPE_RELOAD_CONFIRM_RESPONSE,
  )

  @Test fun `every mirrored frame type equals the byte Protocol assigns it`() {
    val declared = protocolFrameTypes()
    assertTrue("Protocol.kt yielded no constants — the scan is broken, not the code", declared.size >= 20)
    for ((name, mirrored) in mirroredFrameTypes) {
      val real = declared[name] ?: fail("`$name` is not declared in Protocol.kt any more").let { return }
      assertEquals(
        "$name mirrors the WRONG byte: this module says 0x${mirrored.toUByte().toString(16)}, " +
          "Protocol.kt says 0x${real.toUByte().toString(16)}. That is not a cosmetic drift — the " +
          "receiving runtime dispatches on this byte and answers a different frame (or closes).",
        real,
        mirrored,
      )
    }
  }

  /**
   * The same check by source scan, over every `FRAME_TYPE_* : Byte = 0x..` in the whole plugin: the
   * companion-private ones ([HotReloadService]'s `0x0F`/`0x10`/`0x0D`/`0x0E`) and `HttpBridgeServer`'s
   * iOS-health pair included. The typed list above cannot reach a private constant, and "the mirror I
   * remembered to list" is precisely the coverage gap a hand-kept list leaves.
   */
  @Test fun `no frame-type mirror anywhere in the plugin disagrees with Protocol`() {
    val declared = protocolFrameTypes()
    val mismatches = mutableListOf<String>()
    var scanned = 0
    for (file in pluginSources()) {
      for ((name, value) in kotlinConstants(file)) {
        if (!name.startsWith("FRAME_TYPE_")) continue
        val real = declared[name] ?: continue // a plugin-only frame name is not a mirror
        scanned++
        if (real != value) {
          mismatches += "${file.name}: $name = 0x${value.toUByte().toString(16)} " +
            "but Protocol.kt says 0x${real.toUByte().toString(16)}"
        }
      }
    }
    assertTrue("the scan found no mirrors at all — it is broken, not the code", scanned >= 6)
    assertEquals("frame-type mirrors that drifted from :protocol", emptyList<String>(), mismatches)
  }

  @Test fun `the confirm pair may not sit on the iOS op-stream bytes`() {
    // The specific collision, named. Moving the pair back to `0x1B` goes red here and in the parity
    // test above; this one exists so the failure message says what the collision is.
    val declared = protocolFrameTypes()
    assertEquals("0x1B belongs to the iOS op-stream request", 0x1B.toByte(), declared["FRAME_TYPE_OPSTREAM_RELOAD_REQUEST"])
    assertEquals(0x1C.toByte(), declared["FRAME_TYPE_OPSTREAM_RELOAD_RESPONSE"])
    assertTrue(
      "the IDE's confirm request must not be the op-stream request byte — the two would collide on the device",
      FRAME_TYPE_RELOAD_CONFIRM_REQUEST != declared["FRAME_TYPE_OPSTREAM_RELOAD_REQUEST"],
    )
    assertTrue(
      "…nor the confirm response the op-stream response byte",
      FRAME_TYPE_RELOAD_CONFIRM_RESPONSE != declared["FRAME_TYPE_OPSTREAM_RELOAD_RESPONSE"],
    )
  }

  @Test fun `the Gradle-side mirror and this one agree, because they talk to the same server`() {
    // `HotReloadTask.kt` mirrors the same pair for the full-reload push. The two pushers must not
    // disagree: with only one of them right, "the confirm works" would be true and useless.
    val gradleSide = kotlinConstants(repoFile("interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadTask.kt"))
    assertEquals(FRAME_TYPE_RELOAD_CONFIRM_REQUEST, gradleSide["FRAME_TYPE_RELOAD_CONFIRM_REQUEST"])
    assertEquals(FRAME_TYPE_RELOAD_CONFIRM_RESPONSE, gradleSide["FRAME_TYPE_RELOAD_CONFIRM_RESPONSE"])
    assertEquals(FRAME_TYPE_HEARTBEAT, gradleSide["FRAME_TYPE_HEARTBEAT"])
  }

  /**
   * **The frame ids written in prose, checked against the constant each function actually builds.**
   *
   * The scan above pins every `FRAME_TYPE_* = 0x..` declaration. Nothing else pins the hex a KDoc says,
   * and prose is what a human writing the next hand-maintained mirror reads, which `hotswan-ios` and the
   * Gradle leg both keep because they cannot depend on `:protocol`. A KDoc naming a live pair's id while
   * the function uses the right constant keeps every other test green while the single source of truth
   * for frame ids tells a reader to collide with another frame.
   *
   * Only a KDoc naming exactly one hex id is checked, so a doc that legitimately mentions a neighbour's
   * frame is not a false positive; 10 of `Protocol.kt`'s encoders qualify.
   */
  @Test fun `every frame-encoder KDoc names the id its own constant declares`() {
    val declared = protocolFrameTypes()
    val lines = repoFile("protocol/src/main/kotlin/com/skydoves/compose/hotswan/protocol/Protocol.kt").readLines()
    val hex = Regex("""0x([0-9A-Fa-f]{2})\b""")
    val mismatches = mutableListOf<String>()
    var checked = 0
    lines.forEachIndexed { i, line ->
      val fn = Regex("""^\s*public fun (\w+)""").find(line)?.groupValues?.get(1) ?: return@forEachIndexed
      val doc = buildList {
        var j = i - 1
        while (j >= 0) {
          val t = lines[j].trim()
          if (!t.startsWith("*") && !t.startsWith("/**")) break
          add(lines[j])
          if (t.startsWith("/**")) break
          j--
        }
      }.joinToString("\n")
      val docIds = hex.findAll(doc).map { it.groupValues[1].uppercase() }.toSet()
      if (docIds.size != 1) return@forEachIndexed
      val body = lines.subList(i, minOf(i + 5, lines.size)).joinToString("\n")
      val constant = Regex("""(FRAME_TYPE_\w+)""").find(body)?.groupValues?.get(1) ?: return@forEachIndexed
      val real = declared[constant] ?: return@forEachIndexed
      checked++
      val documented = docIds.first().toInt(16).toByte()
      if (documented != real) {
        mismatches += "$fn: KDoc says 0x${documented.toUByte().toString(16).uppercase()}, " +
          "but it builds $constant = 0x${real.toUByte().toString(16).uppercase()}"
      }
    }
    assertTrue("the scan matched no encoder KDocs at all — it is broken, not the code", checked >= 8)
    assertEquals("frame-encoder KDocs naming the wrong frame id", emptyList<String>(), mismatches)
  }

  // ── the iOS leg: the same hazard, in the one place no JVM compiler and no JVM test can reach ────

  /**
   * **Frame ids the Kotlin/Native iOS runtime declares that `:protocol` does not reserve.**
   *
   * Empty, and empty is the intended steady state. `:protocol` is the only table that allocates wire
   * bytes; a byte the device dispatches on but that table does not know about is a byte the next JVM
   * feature is free to hand out, which is how one byte comes to mean two things at once.
   *
   * An entry here is therefore a deliberate, explained exception ("this id is iOS-only because …") and
   * never a way to quiet the test. Silently ignoring KN names `:protocol` has never heard of is the
   * exact coverage gap this class exists to close.
   */
  private val iosOnlyFrameTypes = emptySet<String>()

  /**
   * **Every `FRAME_TYPE_*` the KN iOS runtime hand-mirrors must equal the byte `:protocol` assigns.**
   *
   * The iOS device runtime is Kotlin/Native and cannot depend on `:protocol` (JVM + kotlinx-
   * serialization), so all 14 of its frame ids are hand-copies, and its KDoc says so in prose: changing
   * an id requires changing all three sites together. An instruction is not a check. Nothing compiles
   * the KN side against `:protocol`, so a one-character drift in a KN id would ship silently and surface
   * as a mis-dispatch (the wrong handler answers) or a dropped connection (the server refuses an unknown
   * type and closes), on a device, at reload time, with no red build anywhere.
   *
   * The KN module's own tests can pin its constants against each other, never against `:protocol`,
   * because `:protocol` is not on that classpath by construction. Reading the source text from the JVM
   * side is the only place the two halves of this wire can be compared at all.
   *
   * Test sources are scanned too, deliberately: `OpStreamTestEncoder` keeps its own private `0x1B/0x1C`
   * copy, and a drift there makes the KN suite green against a wire nobody speaks.
   */
  @Test fun `every frame id the KN iOS runtime mirrors equals the byte Protocol assigns it`() {
    val declared = protocolFrameTypes()
    val drifts = mutableListOf<String>()
    val orphans = mutableListOf<String>()
    var scanned = 0
    for (file in iosSources()) {
      for ((name, mirrored) in kotlinConstants(file)) {
        if (!name.startsWith("FRAME_TYPE_")) continue
        scanned++
        val real = declared[name]
        if (real == null) {
          if (name in iosOnlyFrameTypes) continue
          orphans += "${rel(file)}: $name = ${hex(mirrored)} is a frame id the iOS device speaks that " +
            "`:protocol` never reserved — so nothing stops the next JVM frame from being allocated the " +
            "same byte (that is the 0x1B/0x1C collision, exactly). Declare it in Protocol.kt, or name it " +
            "in `iosOnlyFrameTypes` with the reason it is iOS-only."
          continue
        }
        if (real != mirrored) {
          drifts += "${rel(file)}: $name = ${hex(mirrored)} — but " +
            "protocol/…/Protocol.kt assigns $name = ${hex(real)}. The KN device dispatches on ITS byte " +
            "while every JVM pusher writes Protocol's, so this frame reaches the wrong handler or is " +
            "refused as an unknown type and the socket is closed."
        }
      }
    }
    assertTrue(
      "the iOS scan found no frame-id mirrors at all (scanned=$scanned) — the walk is broken, not the " +
        "code; `hotswan-ios/` must be reachable from user.dir=${System.getProperty("user.dir")}",
      scanned >= 14,
    )
    assertEquals("KN iOS frame ids that drifted from :protocol", emptyList<String>(), drifts)
    assertEquals("KN iOS frame ids with no :protocol counterpart", emptyList<String>(), orphans)
  }

  /**
   * **Site 3 of the lockstep: the IDE's own copies, checked against the device rather than the table.**
   *
   * `IosAgentDrivingHandler`'s KDoc names three sites: the KN handler, `:protocol`, and the IDE
   * bridge's poll client. The test above pins site 1 against site 2 and
   * [no frame-type mirror anywhere in the plugin disagrees with Protocol] pins site 3 against site 2,
   * so the triangle closes transitively; this test closes it directly, because the failure a reader
   * needs is "the poller and the responder disagree", not two separate complaints about a third file.
   *
   * It also reaches mirrors the `FRAME_TYPE_`-prefixed scan cannot see. Besides the canonical
   * `FRAME_TYPE_<NAME>`, a mirror may be spelled `<NAME>_FRAME_TYPE` (`HotReloadService`'s
   * `LITERAL_PATCH_FRAME_TYPE`) or `FRAME_<NAME>`. The alias spellings are invisible to a
   * `startsWith("FRAME_TYPE_")` filter; [frameKey] normalises all of them, so an alias that drifts from
   * the device is caught here even though the older scan walks straight past it.
   */
  @Test fun `every IDE-side mirror of an iOS frame id agrees with the KN device that answers it`() {
    val device = buildMap<String, Triple<String, Byte, File>> {
      for (file in iosSources()) {
        for ((name, value) in kotlinConstants(file)) {
          if (!name.startsWith("FRAME_TYPE_")) continue
          frameKey(name)?.let { putIfAbsent(it, Triple(name, value, file)) }
        }
      }
    }
    val mismatches = mutableListOf<String>()
    var checked = 0
    for (file in pluginSources()) {
      for ((name, value) in kotlinConstants(file)) {
        val key = frameKey(name) ?: continue
        val (deviceName, deviceValue, deviceFile) = device[key] ?: continue
        checked++
        if (deviceValue != value) {
          mismatches += "${rel(file)}: $name = ${hex(value)} — but the iOS device that has to answer it " +
            "says ${hex(deviceValue)} (${rel(deviceFile)}: $deviceName). The IDE would write a byte the " +
            "KN server does not route, get an unknown-frame refusal, and report the leg 'unavailable' " +
            "rather than broken — a silent feature loss that no other check would catch."
        }
      }
    }
    assertTrue(
      "no IDE-side mirror of an iOS frame id was found (checked=$checked) — the scan is broken, not the code",
      checked >= 15,
    )
    assertEquals("IDE mirrors that disagree with the iOS device", emptyList<String>(), mismatches)
  }

  /**
   * **Intentional divergence, pinned so nobody "fixes" it.**
   *
   * iOS reload-health is `0x1D/0x1E`; the JVM's is `0x15/0x16`. Same words, different frames, and they
   * must stay different:
   *
   *  - The payloads are not the same answer. `0x16` reports Compose's caught live-edit errors
   *    (`{caughtCount, firstClass, recoverable}`, from `HotSwanV2Server`); `0x1E` reports the iOS crash
   *    backstop's containment ledger (`{containedCount, lastContainedAt?, lastContainedKey?,
   *    reloadGeneration}`, from `IosReloadHealthRecorder`). A poller that got the other one back would
   *    parse zero fields and read "healthy" off a device that had been containing crashes.
   *  - The degrade path depends on the ids being distinct. A KN runtime that predates the health arm
   *    routes any non-`0x0F` frame to its op-stream handler and answers `0x1C` Failed; `IosReloadHealthClient`
   *    maps that to `null` = "leg unavailable". Unify the pairs and an old JVM device would instead answer
   *    a real `0x16` to an iOS poll, i.e. a confident wrong answer replaces an honest "unavailable".
   *
   * So the check is not equality: it is that the two pairs are distinct, still hold the bytes the wire
   * was shipped with, and that the KN runtime has not started declaring the JVM pair as well.
   */
  @Test fun `INTENTIONAL DIVERGENCE — the iOS health pair is not, and must not become, the JVM health pair`() {
    val declared = protocolFrameTypes()
    val jvmRequest = declared["FRAME_TYPE_RELOAD_HEALTH_REQUEST"]
    val jvmResponse = declared["FRAME_TYPE_RELOAD_HEALTH_RESPONSE"]
    val iosRequest = declared["FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST"]
    val iosResponse = declared["FRAME_TYPE_IOS_RELOAD_HEALTH_RESPONSE"]
    assertEquals("the JVM reload-health pull is the shipped 0x15", 0x15.toByte(), jvmRequest)
    assertEquals("the JVM reload-health reply is the shipped 0x16", 0x16.toByte(), jvmResponse)
    assertEquals("the iOS reload-health pull is the shipped 0x1D", 0x1D.toByte(), iosRequest)
    assertEquals("the iOS reload-health reply is the shipped 0x1E", 0x1E.toByte(), iosResponse)
    assertTrue(
      "the iOS and JVM reload-health pairs collapsed onto one pair of bytes (ios=${hex(iosRequest!!)}/" +
        "${hex(iosResponse!!)}, jvm=${hex(jvmRequest!!)}/${hex(jvmResponse!!)}). They answer DIFFERENT " +
        "JSON — containment ledger vs caught live-edit errors — see this test's KDoc before changing it.",
      iosRequest != jvmRequest && iosResponse != jvmResponse,
    )
    val knNames = iosSources().flatMap { kotlinConstants(it).keys }.toSet()
    assertTrue(
      "the KN iOS runtime now declares FRAME_TYPE_RELOAD_HEALTH_REQUEST/_RESPONSE — the JVM 0x15/0x16 " +
        "pair. The iOS device must answer 0x1D/0x1E and nothing else; a device answering both makes the " +
        "IDE's 'is this an iOS runtime?' probe meaningless.",
      "FRAME_TYPE_RELOAD_HEALTH_REQUEST" !in knNames && "FRAME_TYPE_RELOAD_HEALTH_RESPONSE" !in knNames,
    )
  }

  /**
   * **The LOCKSTEP notes, checked against the table they claim to mirror.**
   *
   * The sibling test [every frame-encoder KDoc names the id its own constant declares] guards
   * `Protocol.kt`'s prose. The iOS leg carries the same hazard in a worse place:
   * `Protocol.FRAME_TYPE_STATS_REQUEST/_RESPONSE (0x13/0x14)` is written out longhand in four files, and
   * that sentence, not the constant, is what the next person hand-writing a fourth mirror copies from.
   * Nine such pairs are spelled out across the KN handlers and the IDE bridge's two iOS clients; each is
   * read back and checked against the bytes `:protocol` assigns those two names.
   *
   * Only `NAME/NAME (0xNN/0xMM)` shapes are parsed, and only when both names resolve to real `:protocol`
   * constants, so prose that merely mentions a neighbouring frame is never a false positive.
   */
  @Test fun `every LOCKSTEP note names the ids Protocol actually assigns`() {
    val declared = protocolFrameTypes()
    val pair = Regex(
      """(FRAME_TYPE_[A-Z0-9_]+)\s*/\s*(_?[A-Z0-9_]+)\s*\(\s*0x([0-9A-Fa-f]{2})\s*/\s*0x([0-9A-Fa-f]{2})\s*\)""",
    )
    val mismatches = mutableListOf<String>()
    var checked = 0
    for (file in iosSources() + pluginSources()) {
      val prose = file.readText()
        .replace(Regex("""(?m)^\s*(\*|//)"""), " ")
        .replace("`", "")
        .replace(Regex("""\s+"""), " ")
      for (m in pair.findAll(prose)) {
        val first = m.groupValues[1]
        val tail = m.groupValues[2]
        // `FRAME_TYPE_STATS_REQUEST/_RESPONSE` abbreviates the second name; the other spelling writes
        // it out (`FRAME_TYPE_SEMANTICS_REQUEST`/`FRAME_TYPE_SEMANTICS_DATA`). Both are in use today.
        val second = if (tail.startsWith("FRAME_TYPE_")) tail else first.substringBeforeLast('_') + tail
        val realFirst = declared[first] ?: continue
        val realSecond = declared[second] ?: continue
        checked++
        val docFirst = m.groupValues[3].toInt(16).toByte()
        val docSecond = m.groupValues[4].toInt(16).toByte()
        if (docFirst != realFirst || docSecond != realSecond) {
          mismatches += "${rel(file)}: the LOCKSTEP note says $first/$second are " +
            "(${hex(docFirst)}/${hex(docSecond)}), but Protocol.kt assigns (${hex(realFirst)}/" +
            "${hex(realSecond)}). Prose is what the next hand-written mirror is copied from."
        }
      }
    }
    assertTrue(
      "the LOCKSTEP prose scan matched nothing (checked=$checked) — it is broken, not the code",
      checked >= 7,
    )
    assertEquals("LOCKSTEP notes naming the wrong frame ids", emptyList<String>(), mismatches)
  }

  // ── source plumbing ──────────────────────────────────────────────────────────────────────────

  private fun protocolFrameTypes(): Map<String, Byte> = kotlinConstants(repoFile(PROTOCOL_SOURCE))

  private fun pluginSources(): List<File> =
    repoFile("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotReloadService.kt").parentFile
      .walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

  /**
   * `const val NAME: Byte = 0xNN` → NAME to 0xNN, **and** `const val NAME: Byte = Protocol.OTHER`
   * → NAME to whatever `Protocol.OTHER` is, resolved from `:protocol`'s own source.
   *
   * **Why the second form is not a loosening.** `HotReloadTask.kt`'s constants are derivations
   * (`= Protocol.X`), not copies. A derivation cannot drift, so this is the strongest possible
   * agreement, and a parser that sees only literals would read it as `null`. But the resolution below
   * is deliberately by name rather than blanket acceptance: `FRAME_TYPE_A: Byte = Protocol.FRAME_TYPE_B`
   * is still a real disagreement and still fails here. What is no longer possible is a value drifting;
   * what is still caught is a derivation pointing at the wrong constant.
   */
  private fun kotlinConstants(file: File): Map<String, Byte> {
    val literals = Regex("""const val ([A-Z0-9_]+):\s*Byte\s*=\s*0x([0-9A-Fa-f]{1,2})""")
      .findAll(file.readText())
      .associate { it.groupValues[1] to it.groupValues[2].toInt(16).toByte() }
    val derived = Regex("""const val ([A-Z0-9_]+):\s*Byte\s*=\s*Protocol\.([A-Z0-9_]+)""")
      .findAll(file.readText())
      .toList()
    if (derived.isEmpty()) return literals
    // `Protocol.kt` itself declares only literals, so this resolution terminates in one step.
    val protocol = if (file.name == "Protocol.kt") literals else protocolFrameTypes()
    return literals + derived.mapNotNull { m ->
      protocol[m.groupValues[2]]?.let { m.groupValues[1] to it }
    }
  }

  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, relative).takeIf { it.isFile }?.let { return it }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  /**
   * Every Kotlin source under `hotswan-ios/` (`commonMain`, `appleMain` and the test tiers), with build
   * outputs excluded. Anchored on the directory rather than on a list of handler files because the KN
   * frame ids are spread over five objects (`IosAgentDrivingHandler`, `LiteralPatchConfirmHandler`,
   * `LiteralPatchReloadCodec`, `OpStreamReloadCodec` and `IosReloadHealthHandler`, the last of which
   * lives in `OpStreamReloadHandler.kt`, a file named after a different object), and such a list would
   * go stale the first time a sixth one is added, silently and in the direction of less coverage.
   */
  private fun iosSources(): List<File> =
    repoDir("hotswan-ios").walkTopDown()
      .filter { it.isFile && it.extension == "kt" && "/build/" !in it.invariantSeparatorsPath }
      .toList()

  /**
   * One wire byte, several spellings: `FRAME_TYPE_LITERAL_PATCH` (canonical, `:protocol` + KN),
   * `LITERAL_PATCH_FRAME_TYPE` (`HotReloadService`) and the bare `FRAME_<NAME>` form. Reduce each to the
   * bare frame name so a mirror is compared by the byte it means, not by how the file that holds it
   * happens to spell the constant. Anything else (`FRAME_SIZE_BYTES`, say) yields null and
   * is not treated as a mirror.
   */
  private fun frameKey(name: String): String? = when {
    name.startsWith("FRAME_TYPE_") -> name.removePrefix("FRAME_TYPE_")
    name.endsWith("_FRAME_TYPE") -> name.removeSuffix("_FRAME_TYPE")
    name.startsWith("FRAME_") -> name.removePrefix("FRAME_")
    else -> null
  }?.takeIf { it.isNotEmpty() }

  /** `0x0F`, not `0xf`: a frame id is read against a table written in two-digit hex. */
  private fun hex(value: Byte): String = "0x" + value.toUByte().toString(16).uppercase().padStart(2, '0')

  /** Repo-relative path, so a failure names the file a reader can open, not just its basename. */
  private fun rel(file: File): String =
    file.invariantSeparatorsPath.removePrefix(repoRoot().invariantSeparatorsPath + "/")

  private fun repoDir(relative: String): File = File(repoRoot(), relative).also {
    assertTrue("$relative is not a directory under ${repoRoot()} — the repo layout moved", it.isDirectory)
  }

  private fun repoRoot(): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      if (File(dir, PROTOCOL_SOURCE).isFile) return dir
      dir = dir.parentFile
    }
    fail("repo root not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  private companion object {
    const val PROTOCOL_SOURCE = "protocol/src/main/kotlin/com/skydoves/compose/hotswan/protocol/Protocol.kt"
  }
}
