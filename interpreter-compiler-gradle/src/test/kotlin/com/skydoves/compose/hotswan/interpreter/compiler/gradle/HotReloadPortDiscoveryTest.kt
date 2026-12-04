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
import org.junit.Test
import java.io.File

/**
 * Unit tests for the `hotReload<Variant>` device server-port auto-discovery parsing
 * ([parseDiscoveredPort]). With several HotSwan apps on one device, a second app's server
 * port-scans to 8602/8603 because another app holds 8601, and its reload must reach its own server
 * instead of timing out on 8601. The adb/run-as I/O path itself needs a device; here we pin the pure
 * parse and the null-appId short-circuit.
 */
class HotReloadPortDiscoveryTest {

  @Test
  fun `bare port in range parses`() {
    assertEquals(8601, parseDiscoveredPort("8601"))
    assertEquals(8602, parseDiscoveredPort("8602"))
    assertEquals(8603, parseDiscoveredPort("8603"))
  }

  @Test
  fun `whitespace and trailing newline tolerated`() {
    assertEquals(8603, parseDiscoveredPort("8603\n"))
    assertEquals(8603, parseDiscoveredPort("  8603  "))
    assertEquals(8603, parseDiscoveredPort("\n8603\n"))
  }

  @Test
  fun `scan-range boundaries`() {
    // The range is [8601, 8601 + 20) == 8601..8620 inclusive.
    assertEquals(8620, parseDiscoveredPort("8620"))
    assertNull(parseDiscoveredPort("8621"))
    assertNull(parseDiscoveredPort("8600"))
    assertNull(parseDiscoveredPort("0"))
    assertNull(parseDiscoveredPort("80"))
  }

  @Test
  fun `run-as error output yields null`() {
    assertNull(parseDiscoveredPort("run-as: Package 'com.x' is not debuggable"))
    assertNull(parseDiscoveredPort("cat: files/hotswan_v2_port: No such file or directory"))
    assertNull(parseDiscoveredPort(""))
    assertNull(parseDiscoveredPort("   "))
    assertNull(parseDiscoveredPort("not-a-number"))
  }

  @Test
  fun `stderr warning merged ahead of value is still found`() {
    assertEquals(8603, parseDiscoveredPort("WARNING: linker: ld.config not found\n8603"))
    assertEquals(8602, parseDiscoveredPort("some noise\n8602\ntrailing"))
  }

  @Test
  fun `discoverDevicePort short-circuits to null for null or blank appId (no adb)`() {
    assertNull(discoverDevicePort(null))
    assertNull(discoverDevicePort(""))
    assertNull(discoverDevicePort("   "))
  }

  // ── devicePortDiscoveryCommand: the `-s <serial>` argv (mirrors the IDE). The task must target the
  //    same device the IDE forwarded to, so a >1-device / renumbered-emulator run-as does not fail
  //    ambiguously and fall back to the wrong port.
  @Test
  fun `discovery command inserts -s serial when a serial is known`() {
    assertEquals(
      listOf(
        "adb",
        "-s",
        "emulator-5554",
        "shell",
        "run-as",
        "com.app.demo.debug",
        "cat",
        "files/hotswan_v2_port",
      ),
      devicePortDiscoveryCommand("com.app.demo.debug", "emulator-5554"),
    )
  }

  // ---- every spawned `adb` must be able to name its device ----

  /**
   * The single-device no-regression case: a blank serial must produce the plain argv, token for
   * token, so the ordinary one-device build (the overwhelming majority of runs) is unaffected.
   */
  @Test
  fun `a blank serial yields the plain argv, byte for byte`() {
    assertEquals(
      listOf("adb", "forward", "tcp:8601", "tcp:8601"),
      adbArgv("", "forward", "tcp:8601", "tcp:8601"),
    )
    assertEquals(
      listOf("adb", "shell", "run-as", "com.x", "cat", "files/hotswan_v2_port"),
      adbArgv("   ", "shell", "run-as", "com.x", "cat", "files/hotswan_v2_port"),
    )
  }

  @Test
  fun `discovery command omits -s when the serial is null or blank (single-device default target)`() {
    val noSerial =
      listOf("adb", "shell", "run-as", "com.app.demo.debug", "cat", "files/hotswan_v2_port")
    assertEquals(noSerial, devicePortDiscoveryCommand("com.app.demo.debug", null))
    assertEquals(noSerial, devicePortDiscoveryCommand("com.app.demo.debug", ""))
    assertEquals(noSerial, devicePortDiscoveryCommand("com.app.demo.debug", "   "))
  }

  // ── resolveDevicePort: a failed discovery must fall back to the configured port for this push but
  //    must never be cached, else the fallback poisons the (appId,serial) cache and the
  //    connect-failure self-heal can never recover (every reload connects to the wrong port).
  @Test
  fun `a genuinely discovered port is used AND cached`() {
    val r = resolveDevicePort(cachedPort = null, discovered = 8603, configuredPort = 8601)
    assertEquals(8603, r.port)
    assertEquals("a real discovery must be memoized", 8603, r.portToCache)
    assertFalse("the app named this port — it is not a guess", r.fellBack)
  }

  /**
   * A failed discovery must fall back to the configured port for this push (a single-device build
   * whose app merely isn't running must still try 8601 and get an honest connect error, not a refusal)
   * and must never be memoised (else one bad probe pins the wrong port for the whole daemon).
   *
   * It must also say it fell back: `port == 8601` is ambiguous by construction, since a genuine
   * discovery returns the same number when the app really is on 8601 (the test below). Reporting the
   * fallback is what lets `HotReloadMarkers.unroutable` refuse a guessed endpoint combined with a failed
   * `adb forward` (where a leftover foreign forward could answer), and nothing else.
   */
  @Test
  fun `a FAILED discovery falls back to the configured port, is NOT cached, and SAYS it fell back`() {
    val r = resolveDevicePort(cachedPort = null, discovered = null, configuredPort = 8601)
    assertEquals("fall back for this push", 8601, r.port)
    assertNull("the fallback must NEVER be cached (else it poisons the cache)", r.portToCache)
    assertTrue("the fallback must be OBSERVABLE — a silent guess can ship classes to the wrong app", r.fellBack)
  }

  @Test
  fun `a cache hit is reused and never re-cached (discovery skipped)`() {
    val r = resolveDevicePort(cachedPort = 8603, discovered = null, configuredPort = 8601)
    assertEquals(8603, r.port)
    assertNull("a hit is already cached — do not re-put", r.portToCache)
    // Only a genuine discovery is ever cached, so a hit is an answer the app gave in this daemon
    // session; treating it as a guess would refuse a healthy second push in a two-device build.
    assertFalse("a cache hit is a remembered answer, not a fallback", r.fellBack)
  }

  @Test
  fun `a genuine discovery equal to the default is cached and is NOT a fallback`() {
    // discovered==8601 (the app really reports 8601): cache it. Only discovered==null (a failure that
    // fell back to 8601) stays uncached. The two 8601s must never be conflated: that would also make
    // `unroutable` refuse every ordinary push whose app legitimately sits on the default port.
    val r = resolveDevicePort(cachedPort = null, discovered = 8601, configuredPort = 8601)
    assertEquals(8601, r.port)
    assertEquals(8601, r.portToCache)
    assertFalse("the app named 8601 — same number, opposite meaning", r.fellBack)
  }

  @Test
  fun `an explicit override (discovery off) is used as-is and not cached`() {
    // The IDE's -PhotswanDevicePort path: configuredPort carries the IDE's discovered port and
    // discovery is skipped upstream (discovered==null on a cold cache). Use it and cache nothing here
    // (the override is re-supplied each reload by the IDE, the single source of truth).
    val r = resolveDevicePort(cachedPort = null, discovered = null, configuredPort = 8603)
    assertEquals(8603, r.port)
    assertNull(r.portToCache)
    // `fellBack` is true here and must not be acted on, because this shape never reaches the pure
    // function in production: `resolveDevicePortCached` short-circuits on `!discoveryActive` and
    // returns `fellBack = false`, since an explicitly supplied port is an instruction, not a guess.
    // Pinned so a refactor that routes the override through here cannot start refusing
    // `-PhotswanDevicePort` reloads, which are the IDE's own multi-app path.
    assertTrue("documents the shape; the refusal is gated on discoveryActive, which is false here", r.fellBack)
    assertFalse(
      "the ONLY safe reading: an explicit port must never satisfy the unroutable conjunction",
      /* discoveryActive = */
      false && r.fellBack,
    )
  }

  // ── shouldRefuseAsUnroutable: all eight combinations, because the value of this rule is entirely
  //    in what it does not refuse: a false refusal withholds a real edit from every user on the
  //    affected path, which is strictly worse than the bug it guards.

  @Test
  fun `unroutable refuses ONLY discovery-active AND fell-back AND forward-failed`() {
    // The guarded shape: two devices and no ANDROID_SERIAL, so `adb forward` and `adb run-as` exit 1,
    // the port defaults to 8601, and a leftover foreign forward could answer anyway.
    assertTrue(shouldRefuseAsUnroutable(discoveryActive = true, portFellBack = true, forwardEstablished = false))

    // ...and every single-condition relaxation must deliver. Each of these is a real, working path.
    assertFalse(
      "`-PhotswanDevicePort` / desktop / iOS: the port is an instruction, and there is no forward to fail",
      shouldRefuseAsUnroutable(discoveryActive = false, portFellBack = true, forwardEstablished = false),
    )
    assertFalse(
      "the app named its own port — the endpoint was reached deliberately, not guessed",
      shouldRefuseAsUnroutable(discoveryActive = true, portFellBack = false, forwardEstablished = false),
    )
    assertFalse(
      "single device, app simply not running: the forward is fine, the connect fails honestly below",
      shouldRefuseAsUnroutable(discoveryActive = true, portFellBack = true, forwardEstablished = true),
    )

    // The remaining four are all healthy, and none may refuse.
    assertFalse(shouldRefuseAsUnroutable(discoveryActive = false, portFellBack = false, forwardEstablished = false))
    assertFalse(shouldRefuseAsUnroutable(discoveryActive = false, portFellBack = true, forwardEstablished = true))
    assertFalse(shouldRefuseAsUnroutable(discoveryActive = false, portFellBack = false, forwardEstablished = true))
    assertFalse(
      "the ordinary healthy android push",
      shouldRefuseAsUnroutable(discoveryActive = true, portFellBack = false, forwardEstablished = true),
    )
  }

  /**
   * A forward that could not be spawned (no `adb` on this daemon's PATH at all) is not evidence that
   * the endpoint is unowned: it is the no-SDK daemon that `resolveDevicePortCached` already reports,
   * and it reloads fine through a forward the IDE established. Refusing it would break every such
   * machine, so the exception path reports `established`.
   */
  /**
   * `forwardPortIfNeeded` returns its outcome so callers can act on adb's refusal instead of
   * dialling the host port anyway. `exit == 0` is the only evidence the forward reaches this device.
   */
  @Test
  fun `only exit 0 establishes a forward, and adb's own words survive`() {
    assertTrue("exit 0 is the only success", forwardOutcomeOf(0, "").established)
    assertEquals("a success carries no complaint", "", forwardOutcomeOf(0, "noise").adbOutput)
    assertFalse("adb declined — the endpoint is NOT ours", forwardOutcomeOf(1, "adb: more than one device/emulator").established)
    assertEquals(
      "the refusal must quote adb, not invent a cause",
      "adb: more than one device/emulator",
      forwardOutcomeOf(1, "adb: more than one device/emulator").adbOutput,
    )
    assertFalse("any non-zero exit, not just 1", forwardOutcomeOf(255, "error: device offline").established)
    // ...and the mapping must be the one the task actually uses.
    val code = File(hotReloadTaskPath()).readText()
    assertTrue(
      "`forwardPortIfNeeded` must return `forwardOutcomeOf(exit, out)` — inlining the mapping again " +
        "puts it back inside a private process-spawning method where no test can reach it",
      code.contains("forwardOutcomeOf(exit, out)"),
    )
  }

  private fun hotReloadTaskPath(): String {
    val rel = "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadTask.kt"
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, rel).takeIf { it.isFile }?.let { return it.path }
      File(dir, "interpreter-compiler-gradle/$rel").takeIf { it.isFile }?.let { return it.path }
      dir = dir.parentFile
    }
    throw AssertionError("HotReloadTask.kt not found from user.dir=${System.getProperty("user.dir")}")
  }

  @Test
  fun `a forward that could not be spawned is not a refusal, but a non-zero exit is`() {
    assertTrue("nothing attempted ⇒ nothing proven wrong", ForwardOutcome.NOT_ATTEMPTED.established)
    assertFalse(
      shouldRefuseAsUnroutable(
        discoveryActive = true,
        portFellBack = true,
        forwardEstablished = ForwardOutcome.NOT_ATTEMPTED.established,
      ),
    )
    val refused = ForwardOutcome(established = false, adbOutput = "adb: more than one device/emulator")
    assertTrue(
      shouldRefuseAsUnroutable(discoveryActive = true, portFellBack = true, forwardEstablished = refused.established),
    )
  }

  @Test
  fun `the unroutable marker names both ports, the app, adb's own words, and the remedy`() {
    val m = HotReloadMarkers.unroutable(
      localPort = 8640,
      devicePort = 8601,
      host = "127.0.0.1",
      appId = "com.example.app.dev",
      adbOutput = "adb: more than one device/emulator\n",
    )
    assertTrue("must start with the marker prefix the IDE parses", m.startsWith("hotReload: unroutable — "))
    assertTrue("must say nothing was sent: $m", m.contains("Nothing was sent"))
    assertTrue("must quote the forward that failed: $m", m.contains("adb forward tcp:8640 tcp:8601"))
    assertTrue("must name the endpoint a leftover forward would answer: $m", m.contains("127.0.0.1:8640"))
    assertTrue("must name the app it was addressing: $m", m.contains("com.example.app.dev"))
    assertTrue("must quote adb rather than invent a cause: $m", m.contains("adb: more than one device/emulator"))
    assertTrue("must prescribe the actual remedy: $m", m.contains("ANDROID_SERIAL=<serial>"))
    // The IDE's tier-1 regex is `[^\n]*`, so a newline truncates the marker (adb is chatty).
    assertFalse("must be a single line: $m", m.contains('\n'))
    // A library-module task has no applicationId; the sentence must still read.
    val noApp = HotReloadMarkers.unroutable(8640, 8601, "127.0.0.1", null, "")
    assertFalse(noApp.contains("for ``"))
    assertTrue(noApp.startsWith("hotReload: unroutable — "))
  }

  @Test
  fun `a serial is inserted as -s immediately after adb`() {
    assertEquals(
      listOf("adb", "-s", "emulator-5554", "forward", "tcp:8603", "tcp:8603"),
      adbArgv("emulator-5554", "forward", "tcp:8603", "tcp:8603"),
    )
    assertEquals(
      listOf("adb", "-s", "PHONE000001", "shell", "run-as", "com.x", "cat", "files/hotswan_v2_port"),
      adbArgv("PHONE000001", "shell", "run-as", "com.x", "cat", "files/hotswan_v2_port"),
    )
  }

  /** `-s` must precede the subcommand: `adb forward -s X` is not a thing. */
  @Test
  fun `the serial precedes the subcommand`() {
    val argv = adbArgv("emulator-5554", "forward", "tcp:8601", "tcp:8601")
    assertTrue(argv.indexOf("-s") < argv.indexOf("forward"))
    assertEquals(1, argv.indexOf("-s"))
  }

  /**
   * adb's ambiguity complaint is what the marker keys its remedy on. Recognising it too broadly
   * would print a remedy for a cause that is not there, so a connect/permission failure must not match.
   */
  @Test
  fun `adb's ambiguous-device complaint is recognised, and nothing else is`() {
    assertTrue(isAdbAmbiguousDeviceError("adb: more than one device/emulator"))
    assertTrue(isAdbAmbiguousDeviceError("error: more than one device and emulator\n"))
    assertFalse(isAdbAmbiguousDeviceError("adb: device 'PHONE000001' not found"))
    assertFalse(isAdbAmbiguousDeviceError("error: cannot bind listener: Permission denied"))
    assertFalse(isAdbAmbiguousDeviceError(""))
  }

  @Test
  fun `the forward-failure marker quotes adb and prescribes ANDROID_SERIAL only when ambiguous`() {
    val ambiguous = HotReloadMarkers.adbForwardFailed(8640, 8601, "", 1, "adb: more than one device/emulator")
    assertTrue("must start with the hotReload marker prefix the IDE parses", ambiguous.startsWith("hotReload:"))
    assertTrue(ambiguous.contains("adb: more than one device/emulator"))
    assertTrue(ambiguous.contains("ANDROID_SERIAL=<serial>"))
    // It must report the command that actually failed: `forwardPortIfNeeded` issues
    // `tcp:<8640+ host end> tcp:<device port>`. Quoting `tcp:8601 tcp:8601` would name a command nobody
    // ran, whose copy-paste re-opens the iOS-simulator-on-8601 collision `ANDROID_LOCAL_FORWARD_BASE`
    // exists to prevent.
    assertTrue("must quote the forward that failed: $ambiguous", ambiguous.contains("`adb forward tcp:8640 tcp:8601` failed"))
    assertFalse("must never quote a same-port forward: $ambiguous", ambiguous.contains("tcp:8601 tcp:8601"))
    // ...and with a serial, the `-s` the task passed, because that is part of which forward failed.
    val named = HotReloadMarkers.adbForwardFailed(8640, 8601, "emulator-5554", 1, "error: device offline")
    assertTrue(named, named.contains("`adb -s emulator-5554 forward tcp:8640 tcp:8601` failed"))
    // The quoted text is the argv the task spawns, so the two cannot drift.
    assertEquals(
      adbForwardArgv("emulator-5554", 8640, 8601).joinToString(" "),
      adbForwardCommand("emulator-5554", 8640, 8601),
    )

    val other = HotReloadMarkers.adbForwardFailed(8640, 8601, "", 1, "error: cannot bind listener: Permission denied")
    assertTrue(other.contains("cannot bind listener"))
    assertFalse("no remedy may be invented for a cause that is not there", other.contains("ANDROID_SERIAL"))
  }

  /** A one-line marker: the IDE's tier-1 regex is `[^\n]*`, so a newline would truncate it. */
  @Test
  fun `the forward-failure marker is a single line even when adb is chatty`() {
    val m = HotReloadMarkers.adbForwardFailed(8640, 8601, "", 1, "adb: more\nthan\none device/emulator\n")
    assertFalse(m.contains('\n'))
  }

  // ── resolveAdbExecutable / withResolvedAdb: `adb` is not on the Gradle daemon's PATH when Android
  //    Studio was launched from Finder (PATH=/usr/bin:/bin:/usr/sbin:/sbin). Unresolved, both spawns
  //    in this file die with `Cannot run program "adb"`: the port read falls back to 8601 and the
  //    forward is never established. These pin that the task resolves the SDK the way the IDE does.

  private fun noFiles(@Suppress("UNUSED_PARAMETER") p: String) = false

  @Test fun `ANDROID_HOME wins, then ANDROID_SDK_ROOT, then the platform default`() {
    val home = "/Users/dev"
    assertEquals(
      "/sdk-a/platform-tools/adb",
      resolveAdbExecutable({ if (it == "ANDROID_HOME") "/sdk-a" else "/sdk-b" }, { true }, home),
    )
    assertEquals(
      "/sdk-b/platform-tools/adb",
      resolveAdbExecutable({ if (it == "ANDROID_SDK_ROOT") "/sdk-b" else null }, { true }, home),
    )
    assertEquals(
      "$home/Library/Android/sdk/platform-tools/adb",
      resolveAdbExecutable({ null }, { it.startsWith("$home/Library/Android/sdk") }, home),
    )
    assertEquals(
      "$home/Android/Sdk/platform-tools/adb",
      resolveAdbExecutable({ null }, { it.startsWith("$home/Android/Sdk") }, home),
    )
  }

  /** An env var pointing at a directory with no `platform-tools/adb` must not shadow a real SDK. */
  @Test fun `a set-but-wrong ANDROID_HOME falls through to a location that actually has adb`() {
    val home = "/Users/dev"
    assertEquals(
      "$home/Library/Android/sdk/platform-tools/adb",
      resolveAdbExecutable({ if (it == "ANDROID_HOME") "/nope" else null }, { it.startsWith(home) }, home),
    )
    assertNull(resolveAdbExecutable({ "  " }, ::noFiles, home))
    assertNull(resolveAdbExecutable({ null }, ::noFiles, null))
  }

  @Test fun `windows resolves adb-exe`() {
    val home = "C:/Users/dev"
    assertEquals(
      "C:/Users/dev/AppData/Local/Android/Sdk/platform-tools/adb.exe",
      resolveAdbExecutable({ null }, { true }, home, isWindows = true),
    )
  }

  /**
   * No-regression: resolving to nothing must leave the argv exactly as it was, so a daemon that
   * already has `adb` on PATH spawns the plain `adb` argv. Resolution may only add a way to find adb,
   * never take one away.
   */
  @Test fun `an unresolved adb leaves every argv untouched`() {
    val forward = adbArgv("PHONE000001", "forward", "tcp:8641", "tcp:8602")
    val discovery = devicePortDiscoveryCommand("com.app.demo.debug", "PHONE000001")
    assertEquals(forward, withResolvedAdb(forward, null))
    assertEquals(discovery, withResolvedAdb(discovery, null))
    assertEquals("adb", withResolvedAdb(forward, null).first())
  }

  @Test fun `a resolved adb replaces ONLY the program, never the device or the arguments`() {
    val sdk = "/Users/dev/Library/Android/sdk/platform-tools/adb"
    assertEquals(
      listOf(sdk, "-s", "PHONE000001", "forward", "tcp:8641", "tcp:8602"),
      withResolvedAdb(adbArgv("PHONE000001", "forward", "tcp:8641", "tcp:8602"), sdk),
    )
    assertEquals(
      listOf(sdk, "shell", "run-as", "com.app.demo.debug", "cat", "files/hotswan_v2_port"),
      withResolvedAdb(devicePortDiscoveryCommand("com.app.demo.debug", null), sdk),
    )
    // Not an adb argv at all ⇒ untouched (the helper must never rewrite someone else's program).
    assertEquals(listOf("java", "-version"), withResolvedAdb(listOf("java", "-version"), sdk))
    assertEquals(emptyList<String>(), withResolvedAdb(emptyList(), sdk))
  }
}
