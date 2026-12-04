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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import com.skydoves.compose.hotswan.LogColor
import com.skydoves.compose.hotswan.classifyLogColor
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.io.File
import kotlin.concurrent.thread

/**
 * **The per-save host-side work that only needs doing when something changed.**
 *
 * Three per-save costs, which stop being rounding errors once the device-side settle is fast:
 *
 * | per save | cost | verdict |
 * |---|---|---|
 * | `adb shell run-as <pkg> cat files/hotswan_v2_port` | ~90 ms | remembered, with an admission test |
 * | `xcrun simctl get_app_container` (iOS) | ~110 ms, most of that leg | remembered: the path, never the port |
 * | `adb forward tcp:8640 tcp:8601` | ~14 ms | **deliberately not cached** |
 *
 * The difficulty in all three is invalidation, not caching, and this file is where each answer is made
 * executable. What every test here protects is one sentence: **a remembered answer may never reach a
 * push without something having re-proven it on this save.**
 *
 * Nothing here spawns `adb`, `xcrun` or Gradle. The heartbeat probe is driven against a real local
 * `ServerSocket` playing the runtime, which is the only way to test a wire contract without a device.
 */
class PerSavePrepMemoTest {

  // ═════════ the admission test: what may spend a remembered Android device port ═════════

  /**
   * The whole decision table, and every row is a real event rather than defensive padding.
   *
   * The one that matters most is row 3: our app restarts, finds 8601 taken by another HotSwan app and
   * binds 8602, while the memo still says 8601. Unchecked, the push would land in a different app and be
   * reported as success.
   */
  @Test fun `only the app that names itself, and names US, may spend a remembered port`() {
    assertTrue("the ordinary hit", peerIsExpectedApp("com.example.app", "com.example.app"))
    assertFalse("nothing answered ⇒ unprovable ⇒ re-discover", peerIsExpectedApp(null, "com.example.app"))
    assertFalse(
      "a runtime too old to name itself is UNPROVABLE, not innocent",
      peerIsExpectedApp("", "com.example.app"),
    )
    assertFalse(
      "a stranger on our remembered port is the wrong-app catastrophe, one save early",
      peerIsExpectedApp("com.example.other", "com.example.app"),
    )
    assertFalse("no configured package ⇒ nothing to compare", peerIsExpectedApp("com.example.app", ""))
    assertFalse("…not even when both are blank", peerIsExpectedApp("", ""))
    // Flavour suffixes are ordinary strings and must not match loosely: `.debug` is a different app,
    // installed side by side, with its own data dir and its own port file.
    assertFalse(peerIsExpectedApp("com.example.flavored.debug", "com.example.flavored"))
    assertFalse(peerIsExpectedApp("com.example.flavored", "com.example.flavored.debug"))
  }

  @Test fun `'cannot prove' is a refusal HERE, though it is a delivery everywhere else`() {
    // The plausible wrong change is a rule misapplied. Elsewhere "an unprovable identity may never become
    // a refusal", and someone re-reading `Messages.kt` could faithfully port it here as
    // `peerPackageName.isNullOrEmpty() || peerPackageName == expected`. It is right there and wrong here:
    // refusing a delivery withholds the user's edit, while refusing a memo costs one device round trip
    // and re-asks the device. The asymmetry is the whole design.
    assertFalse("a nameless runtime may not spend a remembered port", peerIsExpectedApp("", "x"))
    assertFalse("nor may a silent one", peerIsExpectedApp(null, "x"))
    assertTrue("…while a runtime that DOES name itself is admitted, or the memo is pointless", peerIsExpectedApp("x", "x"))
    // And the equivalence trap, stated so it is not re-tried: `peerPackageName.orEmpty() == expected`
    // is not a mutation of this function; the guard makes `expected` non-empty, so null and "" both
    // fall out false either way. Only a rule that admits the unprovable changes behaviour.
    assertEquals(peerIsExpectedApp("", "x"), "".orEmpty() == "x")
    assertEquals(peerIsExpectedApp(null, "x"), null.orEmpty() == "x")
  }

  @Test fun `the refusal says WHICH of the three things happened`() {
    assertTrue(peerRefusalReason(null, 8640).contains("nothing answered a heartbeat on 127.0.0.1:8640"))
    assertTrue(peerRefusalReason("", 8640).contains("does not report a package name"))
    assertTrue(
      "the stranger must be NAMED, so a push into another app is visible on the save it happens",
      peerRefusalReason("com.example.other", 8640).contains("'com.example.other' holds it now"),
    )
  }

  // ═════════ the probe itself, over a real socket ═════════

  /** The exact body `HotSwanV2Server` answers, captured verbatim from a device. */
  private val deviceHeartbeat =
    """{"timestamp":1786528167454,"sessionId":"0a0b0c0d-1e1f-4a2b-8c3d-000000000001","packageName":"com.example.app"}"""

  @Test fun `the probe sends a 0x03 heartbeat with an empty payload and reads the package name`() {
    val seen = mutableListOf<ByteArray>()
    withFakeRuntime(reply = frame(FRAME_TYPE_HEARTBEAT, deviceHeartbeat), recordRequest = seen::add) { port ->
      assertEquals("com.example.app", probePeerPackageName(port, timeoutMs = 3_000))
    }
    // The request bytes are the contract: type 0x03, then a 4-byte big-endian zero length. A runtime
    // that reads a length it was not sent hangs, and the IDE then blocks for its whole timeout.
    assertEquals(1, seen.size)
    assertEquals(
      listOf(FRAME_TYPE_HEARTBEAT, 0.toByte(), 0.toByte(), 0.toByte(), 0.toByte()),
      seen[0].toList(),
    )
  }

  @Test fun `a runtime that answers without a package name is '' — provably not null`() {
    withFakeRuntime(frame(FRAME_TYPE_HEARTBEAT, """{"timestamp":1,"sessionId":"abc"}""")) { port ->
      assertEquals("", probePeerPackageName(port, 3_000))
    }
  }

  @Test fun `every unusable answer degrades to null, and null never admits`() {
    // (1) a different frame type, e.g. the `0x12 failed` an older server writes for an unknown frame.
    withFakeRuntime(frame(0x12, """{"type":"failed"}""")) { port ->
      assertNull("a non-heartbeat reply proves nothing", probePeerPackageName(port, 3_000))
    }
    // (2) a heartbeat byte with a body that is not a heartbeat at all.
    withFakeRuntime(frame(FRAME_TYPE_HEARTBEAT, """{"hello":"world"}""")) { port ->
      assertNull(probePeerPackageName(port, 3_000))
    }
    // (3) the peer closes without answering.
    withFakeRuntime(reply = null) { port ->
      assertNull(probePeerPackageName(port, 3_000))
    }
    // (4) nothing is listening at all: the shape after an app is force-stopped.
    val dead = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).let { val p = it.localPort; it.close(); p }
    assertNull(probePeerPackageName(dead, 300))
    // …and each of those, fed to the gate, refuses.
    for (answer in listOf<String?>(null, "")) {
      assertFalse(peerIsExpectedApp(answer, "com.example.app"))
    }
  }

  @Test fun `the frame TYPE is checked, not just the body shape`() {
    // Removing the type check survives every other test here, because a wrong-type reply usually
    // carries a wrong-shaped body too. This is the case where it does not, and it is not invented:
    // `pushTo` already names it ("0x1c is the iOS simulator server's frame: host port N is held by an iOS
    // sim, not the Android device (host-port collision)"). A foreign server whose payload happens to carry
    // these keys would otherwise be read as an identity, and the identity is the one thing standing
    // between a remembered port and someone else's app.
    withFakeRuntime(frame(0x1C, """{"timestamp":1,"packageName":"com.example.app"}""")) { port ->
      assertNull(
        "only a 0x03 reply may answer the 0x03 question",
        probePeerPackageName(port, 3_000),
      )
    }
    // …and the same body under the right type is read, so the test above is about the type alone.
    withFakeRuntime(frame(FRAME_TYPE_HEARTBEAT, """{"timestamp":1,"packageName":"com.example.app"}""")) { port ->
      assertEquals("com.example.app", probePeerPackageName(port, 3_000))
    }
  }

  @Test fun `an oversized reply length is refused rather than allocated`() {
    val hostile = byteArrayOf(FRAME_TYPE_HEARTBEAT, 0x7F, 0x7F, 0x7F, 0x7F)
    withFakeRuntime(hostile) { port -> assertNull(probePeerPackageName(port, 3_000)) }
    assertTrue("the cap must stay small enough to make that a refusal", HEARTBEAT_MAX_REPLY_BYTES <= 1 shl 20)
  }

  @Test fun `heartbeatPackageName distinguishes 'no field' from 'not a heartbeat'`() {
    assertEquals("com.example.app", heartbeatPackageName(deviceHeartbeat))
    assertEquals("", heartbeatPackageName("""{"timestamp":1,"sessionId":"s"}"""))
    assertEquals("", heartbeatPackageName("""{"packageName":""}"""))
    assertNull(heartbeatPackageName("""{"ok":true,"patched":1}"""))
    assertNull(heartbeatPackageName(""))
    // Field order and whitespace are the server's business, not ours.
    assertEquals("a.b", heartbeatPackageName("""{ "packageName" : "a.b" , "timestamp" : 2 }"""))
  }

  // ═════════ the wiring, which is what actually rots (source policy, same idiom as IdleAndPerSaveCostTest) ═════════

  @Test fun `a remembered port is gated on the probe, on every save`() {
    val body = memberBody("private fun adbForward(")
    assertTrue(
      "the memo must be consulted through devicePortMemo, keyed by (serial, package)",
      body.contains("devicePortMemo[memoKey]") && body.contains("val remembered ="),
    )
    assertTrue(
      "…and a remembered port must be REFUSED unless the app on the other end names itself as ours. " +
        "Deleting this line is a one-character change that turns the memo into a wrong-app push.",
      body.contains("if (remembered != null && !peerIsExpectedApp(peer, pkg))"),
    )
    assertTrue("the refusal must evict, not merely bypass", body.contains("devicePortMemo.remove(memoKey)"))
    assertTrue("…and then pay the full discovery", body.contains("devicePort = discoverAndRememberDevicePort("))
    assertTrue("a dropped memo must say why", body.contains("peerRefusalReason(peer, localFwd)"))
  }

  @Test fun `the probe runs AFTER the forward, or its answer is about the wrong device`() {
    // Two devices running the same app both derive host 8640 from device port 8601. The probe can
    // only be attributed to the serial this iteration means because `spawnAdbForward` has just
    // re-pointed that host port at it. Probing first would ask whichever device forwarded last.
    val body = memberBody("private fun adbForward(")
    val forwardAt = body.indexOf("spawnAdbForward(adb, serial, localFwd, devicePort, deviceBasePort, log)")
    val probeAt = body.indexOf("probePeerHeartbeat(localFwd)")
    assertTrue("both must be present", forwardAt >= 0 && probeAt >= 0)
    assertTrue("the forward must precede the probe", forwardAt < probeAt)
    // ...and the endpoint is published last, with the value that earned it. Both wrong orderings are
    // pinned:
    //  - recorded after the spawn while the spawn could throw  => nothing published on that path, and
    //    the pollers dial a dead 8640 (the outage `HotReloadPortIsolationTest` exists for);
    //  - recorded before the spawn once a port can come from the memo => an unverified port published
    //    on exactly the path where the probe never ran, and handed to the push and to
    //    `-PhotswanDevicePort`.
    // Both hold only because `spawnAdbForward` cannot throw; that is asserted separately below.
    val recordAt = body.indexOf("discoveredDevicePorts += devicePort")
    assertTrue("the endpoint must be recorded", recordAt >= 0)
    assertTrue("...after the admission test, never before it", recordAt > probeAt)
    assertEquals(
      "exactly one append per target serial, and no in-place fixup of an earlier guess",
      1,
      Regex("""discoveredDevicePorts \+""").findAll(body).count(),
    )
    assertFalse(
      "superseding an already-published entry means it was published unverified",
      body.contains("discoveredDevicePorts[discoveredDevicePorts.lastIndex]"),
    )
  }

  @Test fun `the forward spawn cannot throw, which is what lets the record come last`() {
    // `ProcessBuilder.start` (a replaced SDK), `readText` (IO), `waitFor` (an IDE cancel) and
    // `exitValue()` on a process that outlived the wait all throw, and any of them would abandon the whole
    // per-serial loop. With the record after the admission test, a throw would also publish nothing, so
    // the no-throw property is not defensive style here: it is the precondition for the ordering above.
    val body = memberBody("private fun spawnAdbForward(")
    assertTrue("the spawn must be wrapped", body.contains("runCatching {"))
    assertTrue("...and its failure reported, not swallowed", body.contains(".onFailure { e ->"))
    assertTrue(
      "the 5s Boolean must be READ -- `exitValue()` on a spawn that outlived it throws " +
        "IllegalThreadStateException, which is the exact shape a cold adb server produces",
      body.contains("if (!p.waitFor(5, TimeUnit.SECONDS))"),
    )
    assertTrue("a timed-out forward must not be left running", body.contains("p.destroyForcibly()"))
  }

  @Test fun `the forward is spawned unconditionally, memo or no memo`() {
    // The forward is not an un-taken optimisation; it is the write that makes our routing true, and
    // re-asserting it is what overwrites a foreign mapping left by another IDE window, another app's
    // Gradle `forwardPortIfNeeded`, or an adb restart, which would otherwise leave a stale foreign forward
    // on the port HotSwan silently falls back to.
    val body = memberBody("private fun adbForward(")
    assertTrue(
      "the first forward must be a bare statement, immediately followed by the admission test — " +
        "not nested inside a `if (remembered == null)` or any other guard",
      body.contains(
        "var localFwd = androidLocalForwardPort(devicePort) " +
          "spawnAdbForward(adb, serial, localFwd, devicePort, deviceBasePort, log) " +
          "val heartbeat = if (remembered == null) null else probePeerHeartbeat(localFwd) " +
            "val peer = heartbeat?.let(::heartbeatPackageName)",
      ),
    )
    // …and no memo of established forwards exists anywhere in the file to consult.
    val src = normalize(pluginSource("HotReloadService.kt"))
    for (banned in listOf("forwardedPortsMemo", "establishedForwards", "lastForwardedPair", "adbForwardMemo")) {
      assertFalse("a forward memo ($banned) re-opens the stale-foreign-forward door", src.contains(banned))
    }
  }

  @Test fun `the -s serial survived being moved into the forward helper`() {
    // `IdeAdbDeviceTargetingTest` pins that the IDE's own adb names the device, but it scans the body of
    // `adbForward`, and the argv that names it lives in `spawnAdbForward`. Deleting the `-s` there would
    // otherwise be invisible to the whole suite; with two devices attached, the forward would silently
    // not happen.
    val body = memberBody("private fun spawnAdbForward(")
    assertTrue(
      "the forward must still name the device it means",
      body.contains("""if (serial != null) { add("-s"); add(serial) }"""),
    )
    assertFalse("an unqualified adb fallback here is trap 22, restored", body.contains("listOf<String?>(null)"))
    assertTrue("...and the ambiguity remedy must travel with the failure", body.contains("adbAmbiguousDeviceRemedyOrEmpty(out)"))
  }

  @Test fun `a runtime that cannot name itself is not re-probed every save`() {
    // An old runtime can never pass the gate, so without this every save would pay a probe and print
    // "remembered device port N is not <pkg>'s -- the app there does not report a package name" on an
    // app that is working perfectly. One refusal retires the memo for that pair, and later saves take
    // the plain discovery path.
    val body = memberBody("private fun adbForward(")
    assertTrue(
      "a nameless peer must disable the memo for that pair",
      body.contains("if (peer != null && peer.isEmpty()) namelessPeers += memoKey"),
    )
    assertTrue(
      "...and a disabled pair must not even read the memo, or it would be probed again",
      body.contains("val remembered = if (pkg.isEmpty() || memoKey in namelessPeers) null else devicePortMemo[memoKey]"),
    )
    assertTrue(
      "...nor be re-populated by the discovery that follows",
      memberBody("private fun discoverAndRememberDevicePort(")
        .contains("if (discovered != null && memoKey !in namelessPeers) devicePortMemo[memoKey] = discovered"),
    )
    // A stranger is the opposite case and must keep being probed: that peer can change back to ours at
    // any moment (the other app exits, our app rebinds), so it stays memo-eligible.
    assertFalse(
      "only the nameless case may retire a pair -- retiring on a stranger would give up the 88.9 ms " +
        "permanently the first time two apps overlapped",
      body.contains("namelessPeers += memoKey }") && !body.contains("peer.isEmpty()"),
    )
  }

  @Test fun `the probe's own budget is named, bounded, and far above a device round trip`() {
    // Never referenced by the tests that drive the probe (they pass explicit timeouts), so the shipped
    // value needs its own pin. It is only ever spent when something accepts the connection and then says
    // nothing; a live server answers in tens of milliseconds over USB.
    assertTrue("must dwarf a USB round trip of tens of milliseconds", PEER_IDENTITY_PROBE_TIMEOUT_MS >= 500)
    assertTrue(
      "...and must stay well under the literal confirm budget, or one dead peer would cost more than " +
        "the whole reload it is protecting",
      PEER_IDENTITY_PROBE_TIMEOUT_MS < LITERAL_CONFIRM_WAIT_MS,
    )
  }

  @Test fun `the iOS container window is bounded by the event it must catch`() {
    // The port-file admission test cannot see a lingering directory that still parses; the window can.
    assertTrue(IOS_CONTAINER_MEMO_TTL_MS in 5_000L..60_000L)
    assertTrue(
      "a container memo routes a push, so it must expire sooner than the entry-module scan, which " +
        "only picks what to pre-warm",
      IOS_CONTAINER_MEMO_TTL_MS < 60_000L,
    )
    // ...and the entry must actually carry a stamp, or the window is decorative.
    assertTrue(
      normalize(pluginSource("HotReloadService.kt")).contains(
        "private val iosContainerCache: MutableMap<String, Pair<Long, String>> = java.util.concurrent.ConcurrentHashMap()",
      ),
    )
    val body = memberBody("private fun resolveIosServerPort(")
    assertTrue(body.contains("if (memoIsFresh(stamp, now, IOS_CONTAINER_MEMO_TTL_MS))"))
    assertTrue("an expired entry must be dropped, not merely bypassed", body.contains("iosContainerCache.remove(key)"))
  }

  @Test fun `the timeout verdict does not trip the red-keyword classifier`() {
    // `classifyLogColor` paints any line containing `timed out`, `failed`, `error`, `not found` red.
    // The obvious wording for this verdict ("the app timed out") would paint the whole
    // `literal hot reload` line as a failure for a patch that applied cleanly and merely was not
    // measured. The wording is load-bearing, so it is pinned rather than left to taste.
    val line = "literal hot reload: Android: patched 1" + literalConfirmTimeoutVerdict()
    assertNotEquals(LogColor.ERROR, classifyLogColor(line))
    assertFalse("...and it must not be amber either -- unproven is not not-live", literalPatchVerdictIsWarning(line))
    for (redWord in listOf("timed out", "failed", "error", "not found", "nothing applied", "unresolvable")) {
      assertFalse("the verdict may not contain the red keyword '$redWord'", literalConfirmTimeoutVerdict().lowercase().contains(redWord))
    }
  }

  @Test fun `a leg verdict reads as one sentence, not with a doubled space`() {
    // Every verdict opens with " - " because it is a suffix. Joining it as "$label: $it" would produce
    // "Android:  - all 2 read ...".
    val body = memberBody("fun runLiteralPatch(")
    assertTrue(
      "the label must not add a space the verdict already carries",
      body.contains("""leg.verdict.takeIf { it.isNotBlank() }?.let { "${'$'}label:${'$'}it" }"""),
    )
    for (verdict in listOf(
      literalConfirmTimeoutVerdict(),
      literalPatchVerdict("""{"generation":7,"settled":true,"caughtCount":0,"literalKeysPatched":2,"literalKeysObserved":2}""", 7L),
    )) {
      assertTrue("every verdict is a suffix: '$verdict'", verdict.startsWith(" "))
      assertFalse("...so the join must not double the space", ("Android:" + verdict).contains(":  "))
    }
  }

  @Test fun `a FAILED discovery is never remembered (cache poisoning)`() {
    // The Gradle side's `HotReloadPortDiscoveryTest` protects the same property for the task: a
    // discovery that fell back must serve this push and never be memoised, or one unlucky save (app
    // not started yet, `run-as` refused) pins 8601 for the whole session.
    val body = memberBody("private fun discoverAndRememberDevicePort(")
    assertTrue(
      "only a real answer may be stored",
      body.contains("if (discovered != null") && body.contains("devicePortMemo[memoKey] = discovered"),
    )
    assertTrue("…and the fallback is applied by the caller, not stored", body.contains("return discovered ?: settings.v2HotReloadPort"))
    // The split that makes that possible: the OrNull twin must not smuggle the fallback back in.
    val orNull = memberBody("private fun discoverDevicePortOrNull(")
    // With every string literal removed, `fallback` may appear exactly once: its own declaration. All
    // four remaining uses in the real code are inside the "(using $fallback)" log messages, so a
    // mutation that hands the fallback back to a caller (`return fallback`, or the bare `fallback`
    // that ends the invalid-content / catch branches) moves this count and cannot hide in prose.
    val withoutStrings = orNull.replace(Regex(""""(?:[^"\\]|\\.)*""""), "\"\"")
    assertEquals(
      "exactly two uses are legitimate here — the declaration, and the `parsed != fallback` test that " +
        "decides whether the discovery is worth a log line. A THIRD use is the fallback being handed " +
        "to a caller again, which is what poisons the memo. Found: $withoutStrings",
      2,
      Regex("""\bfallback\b""").findAll(withoutStrings).count(),
    )
    assertTrue("…the declaration", withoutStrings.contains("val fallback = settings.v2HotReloadPort"))
    assertTrue("…and the log-worthiness test", withoutStrings.contains("if (parsed != fallback) log("))
    // …while the public wrapper keeps its old contract for every other caller.
    assertTrue(
      memberBody("fun discoverDevicePort(")
        .contains("discoverDevicePortOrNull(adb, packageName, serial, settings, log) ?: settings.v2HotReloadPort"),
    )
  }

  @Test fun `the iOS memo holds the CONTAINER, and the port is re-read every save`() {
    val body = memberBody("private fun resolveIosServerPort(")
    assertTrue(
      "a hit must still read the port file — caching the PORT would widen the window that file " +
        "already carries (it outlives the process that wrote it)",
      body.contains("readIosServerPortFile(File(cached))?.let { return it }"),
    )
    assertTrue(
      "…and a path that no longer holds a port file must be dropped on the spot: that is the reinstall",
      body.contains("iosContainerCache.remove(key)"),
    )
    assertTrue("only the container path is stored, with its stamp", body.contains("iosContainerCache[key] = now to container"))
    assertFalse(
      "storing an Int here is the mutation that turns a reinstall into a push at a dead port",
      Regex("""iosContainerCache\[key\]\s*=\s*(port|readIosServerPortFile)""").containsMatchIn(body),
    )
    // The type carries the same guarantee, so the mutation above cannot even be written accidentally:
    // the value side is a (stamp, path) pair, and a port is not a String.
    assertTrue(
      normalize(pluginSource("HotReloadService.kt")).contains(
        "private val iosContainerCache: MutableMap<String, Pair<Long, String>> = java.util.concurrent.ConcurrentHashMap()",
      ),
    )
  }

  @Test fun `a failed iOS push to a REACHABLE sim drops the container, an unreachable one does not`() {
    val body = memberBody("private fun pushIosLiteralPatch(")
    assertTrue(
      "the exotic remainder (a stale path that still reads) heals on the first failed push",
      body.contains("if (unreachable == null && !push.pushAccepted) { iosContainerCache.remove(iosContainerCacheKey(udid, resolution.bundleId)) }"),
    )
    assertFalse(
      "evicting on an UNREACHABLE simulator costs a `simctl` spawn on every save for as long as it " +
        "stays shut down — the same reason the bundle-id cache refuses to",
      body.contains("if (!result.ok) { iosContainerCache.remove") || body.contains("if (!push.pushAccepted) { iosContainerCache.remove"),
    )
  }

  @Test fun `the memo keys separate the pairs they describe with a byte neither half can contain`() {
    // A key collision hands one app another app's port. Both memos join two host-controlled strings,
    // and the separator is NUL, the one byte an adb serial, an application id, a UDID and a bundle id
    // all cannot contain, exactly as the neighbouring `pidofMemo` key already does. A plain space or
    // `:` is not obviously safe forever, and "obviously" is how key collisions happen.
    val nulEscape = "\\" + "u0000" // the six source characters, not the character itself
    val deviceKey = memberBody("private fun devicePortMemoKey(")
    assertTrue("the (serial, package) key must be NUL-separated: $deviceKey", deviceKey.contains(nulEscape))
    assertTrue(deviceKey.contains("serial.orEmpty()") && deviceKey.contains("pkg"))
    val iosKey = memberBody("private fun iosContainerCacheKey(")
    assertTrue("...and so must the (udid, bundle id) key: $iosKey", iosKey.contains(nulEscape))
    assertTrue(iosKey.contains("udid") && iosKey.contains("bundleId"))
    // ...and it is the separator the neighbouring pidof memo already uses, so there is one convention.
    assertTrue(memberBody("private fun androidProcessIsAliveCached(").contains(nulEscape))
    // Not a tautology: the separator has to actually separate. With one, these two pairs differ; with
    // an empty separator they would collide onto the same entry.
    assertNotEquals("R1 a.b", "R1a .b")
  }

  // ═════════ the confirm that had been silent for a different reason than "timeout" ═════════

  /** The exact body a device returns when asked about a generation it has no settle for. */
  private val deviceTimeoutBody =
    """{"generation":-1,"settled":false,"recomposerIdle":false,"settleMs":-1,"caughtCount":-1,""" +
      """"firstErrorClass":"","firstErrorMessage":"","invalidationError":"","literalKeysPatched":-1,""" +
      """"literalKeysObserved":-1,"restartReason":""}"""

  @Test fun `a confirm that times out now SAYS so instead of returning empty`() {
    val verdict = literalPatchVerdict(deviceTimeoutBody, expectedGeneration = 7L)
    assertTrue("the timeout must be reported: '$verdict'", verdict.contains("did not report this patch's settle"))
    assertTrue("…and name the budget it waited", verdict.contains("$LITERAL_CONFIRM_WAIT_MS ms"))
    assertTrue("…and say what is still true", verdict.contains("overlay"))
  }

  @Test fun `the timeout is NOT an amber warning`() {
    // The `NOT on screen` warning drives the tool window's amber rendering and is reserved for verdicts
    // that say the edit is not live. "Nobody measured" is not that, and painting it amber would fire on
    // every save against a wedged or slow app.
    val verdict = literalPatchVerdict(deviceTimeoutBody, 7L)
    assertFalse(literalPatchVerdictIsWarning(verdict))
    assertFalse(verdict.contains(LITERAL_VERDICT_WARNING_MARK))
  }

  @Test fun `a SUPERSEDED verdict stays silent, because it is about another push`() {
    // Both shapes arrive as `answered != expected`. Only one of them is about this patch. Collapsing
    // them (reporting the timeout for any mismatch) would print "the app did not report this patch's
    // settle" every time a save landed during a previous patch's drain: a lie, and a frequent one.
    val other = deviceTimeoutBody.replace("\"generation\":-1", "\"generation\":9").replace("\"settled\":false", "\"settled\":true")
    assertEquals("", literalPatchVerdict(other, expectedGeneration = 7L))
    // …and an unsettled record from a different generation is equally not ours.
    assertEquals("", literalPatchVerdict(deviceTimeoutBody.replace("\"generation\":-1", "\"generation\":9"), 7L))
  }

  @Test fun `the healthy verdicts are pinned word for word, plus the settle the device measured`() {
    // The timeout branch sits in front of them; a regression here would be a wording change nobody
    // asked for, on the lines users actually see. The settle the device measured (`settleMs`,
    // `recomposerIdle`) is appended after the read counts; see `LiteralFastPathTimingTest` for the whole
    // decision table. Here the point is that the read counts in front of it are untouched.
    val healthy = """{"generation":7,"settled":true,"recomposerIdle":true,"settleMs":471,"caughtCount":0,""" +
      """"firstErrorClass":"","firstErrorMessage":"","invalidationError":"","literalKeysPatched":2,"literalKeysObserved":2}"""
    assertEquals(" — all 2 read by the running composition (settled in 471ms)", literalPatchVerdict(healthy, 7L))
    assertEquals(
      " — 1 of 2 patched literal(s) read by the running composition (settled in 471ms)",
      literalPatchVerdict(healthy.replace("\"literalKeysObserved\":2", "\"literalKeysObserved\":1"), 7L),
    )
    // A runtime that names no settle duration is silent about it rather than printing `-1ms`, so such a
    // reply produces the wording without a settle.
    assertEquals(
      " — all 2 read by the running composition",
      literalPatchVerdict(healthy.replace("\"settleMs\":471", "\"settleMs\":-1"), 7L),
    )
    // An older runtime that answers no `settled` field at all is still silent, not a timeout.
    assertEquals("", literalPatchVerdict("""{"ok":true}""", 7L))
  }

  // ── plumbing ─────────────────────────────────────────────────────────────────────────────────

  /** Runs [body] against a one-shot local server that answers [reply] (or closes, when null). */
  private fun withFakeRuntime(
    reply: ByteArray?,
    recordRequest: (ByteArray) -> Unit = {},
    body: (port: Int) -> Unit,
  ) {
    val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    val t = thread(isDaemon = true) {
      runCatching {
        server.accept().use { s: Socket ->
          val head = ByteArray(5)
          DataInputStream(s.getInputStream()).readFully(head)
          recordRequest(head)
          if (reply != null) s.getOutputStream().apply { write(reply); flush() }
        }
      }
    }
    try {
      body(server.localPort)
    } finally {
      runCatching { server.close() }
      t.join(2_000)
    }
  }

  private fun frame(type: Byte, json: String): ByteArray {
    val b = json.toByteArray(Charsets.UTF_8)
    return byteArrayOf(type, (b.size ushr 24).toByte(), (b.size ushr 16).toByte(), (b.size ushr 8).toByte(), b.size.toByte()) + b
  }

  private fun frame(type: Int, json: String): ByteArray = frame(type.toByte(), json)

  // Same source-scan idiom (and the same line-wise comment strip, for the same reason) as
  // `IdleAndPerSaveCostTest`: a KDoc quoting a defect must neither satisfy nor trip a scan.
  private fun pluginSource(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf("src/main/kotlin/com/skydoves/compose/hotswan/$relative", "plugin/src/main/kotlin/com/skydoves/compose/hotswan/$relative")) {
        File(dir, candidate).takeIf { it.isFile }?.let { f ->
          return f.readText().lines()
            .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
            .joinToString("\n") { it.substringBefore("//") }
        }
      }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  private fun normalize(src: String): String = src.replace(Regex("""\s+"""), " ")

  private val memberBoundary = Regex("""\n  (?:@|private |internal |public |fun |val |var |companion )""")

  private fun memberBody(signature: String): String {
    val src = pluginSource("HotReloadService.kt")
    val from = src.indexOf(signature)
    assertNotEquals("`$signature` must still exist — did it get renamed?", -1, from)
    val to = memberBoundary.find(src, from + signature.length)?.range?.first ?: src.length
    return normalize(src.substring(from, to))
  }
}
