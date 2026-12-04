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

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * **iOS literal fast path: an empty bundle id is auto-detected.**
 *
 * With no bundle id configured, the literal fast path must not die on `no reload-server port for '' on
 * <udid>` and fall back to a full warm restart while the app is running and has written its port file.
 * The Gradle leg auto-detects (`HotReloadIosTask.autodetectBundleIdOrNull`), and Settings promises
 * "leave empty to auto-detect", so the IDE leg must too.
 *
 * These tests pin the IDE-side discovery: parse `simctl listapps` → pick the app that owns
 * `Documents/hotswan_v2_port` → cache it per UDID (the fast path fires on every save) → let an explicit
 * setting always win → say something useful when there is nothing to push to. The `simctl` enumerator
 * is injected, so nothing here spawns a process.
 */
class IosBundleIdDiscoveryTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  /**
   * A realistic `xcrun simctl listapps <udid>` capture: an old-style plist keyed by bundle id, two apps
   * (a system one and the user's), and the noise the parser must survive: a nested `GroupContainers`
   * dict (whose own keys must never be mistaken for bundle ids), an empty `SBAppTags` array, quoted +
   * bare values, and a percent-encoded container path with a space in it.
   */
  private val listAppsSample = """
    {
        "com.apple.Bridge" =     {
            ApplicationType = System;
            Bundle = "file:///Library/Developer/CoreSimulator/Profiles/Runtimes/iOS.simruntime/Contents/Resources/RuntimeRoot/Applications/Bridge.app/";
            BundleContainer = "file:///Library/Developer/CoreSimulator/Profiles/Runtimes/iOS.simruntime/Contents/Resources/RuntimeRoot/Applications/";
            CFBundleDisplayName = Watch;
            CFBundleExecutable = Bridge;
            CFBundleIdentifier = "com.apple.Bridge";
            CFBundleName = Bridge;
            CFBundleVersion = "1.0";
            DataContainer = "file://REPLACE_SYSTEM/";
            GroupContainers =         {
                "group.com.apple.bridge" = "/Users/dev/Library/Developer/CoreSimulator/Devices/A1B2C3D4/data/Containers/Shared/AppGroup/9F1C";
            };
            Path = "/Applications/Bridge.app";
            SBAppTags =         (
            );
        };
        "com.example.app" =     {
            ApplicationType = User;
            Bundle = "file:///Users/dev/Library/Developer/CoreSimulator/Devices/A1B2C3D4/data/Containers/Bundle/Application/1A2B/iosApp.app/";
            CFBundleDisplayName = ExampleApp;
            CFBundleExecutable = iosApp;
            CFBundleIdentifier = "com.example.app";
            CFBundleName = iosApp;
            CFBundleVersion = 1;
            DataContainer = "file://REPLACE_USER/";
            GroupContainers =         {
            };
            Path = "/Users/dev/Library/Developer/CoreSimulator/Devices/A1B2C3D4/data/Containers/Bundle/Application/1A2B/iosApp.app";
            SBAppTags =         (
                hidden
            );
        };
    }
  """.trimIndent()

  private fun sampleFor(systemContainer: File, userContainer: File): String = listAppsSample
    .replace("REPLACE_SYSTEM", systemContainer.absolutePath)
    .replace("REPLACE_USER", userContainer.absolutePath)

  /** Give [container] a reload-server port file, exactly as the on-device server writes it. */
  private fun writePortFile(container: File, port: Int, lastModified: Long? = null): File {
    val file = File(container, IOS_PORT_FILE_RELATIVE_PATH)
    file.parentFile.mkdirs()
    file.writeText("$port\n")
    lastModified?.let { file.setLastModified(it) }
    return file
  }

  // ── 1. The plist parser: bundle id → data container, from a realistic sample with noise. ──

  @Test fun `parseSimctlListApps extracts every bundle id with its data container path`() {
    val system = tmp.newFolder("systemApp")
    val user = tmp.newFolder("userApp")
    val apps = parseSimctlListApps(sampleFor(system, user))

    assertEquals(
      "both apps must be found, keyed by their ROOT-dict bundle-id keys",
      listOf("com.apple.Bridge", "com.example.app"),
      apps.map { it.bundleId },
    )
    assertEquals(system.absolutePath, apps[0].dataContainer)
    assertEquals(user.absolutePath, apps[1].dataContainer)
    // The nested GroupContainers key is not a top-level app entry and must never leak in as one.
    assertTrue(
      "a nested dict key was mistaken for a bundle id",
      apps.none { it.bundleId.startsWith("group.") },
    )
  }

  @Test fun `parseSimctlListApps decodes percent-encoded and space-bearing container URLs`() {
    // A developer whose home path contains a space: simctl emits `%20`, and an undecoded path silently
    // never resolves → discovery would find nothing and the fast path would keep dying.
    val apps = parseSimctlListApps(
      """
      {
          "com.example.spaced" =     {
              DataContainer = "file:///Users/jane%20doe/Library/Developer/CoreSimulator/Devices/AAA/data/Containers/Data/Application/BBB/";
          };
      }
      """.trimIndent(),
    )
    assertEquals(1, apps.size)
    assertEquals(
      "/Users/jane doe/Library/Developer/CoreSimulator/Devices/AAA/data/Containers/Data/Application/BBB",
      apps[0].dataContainer,
    )
  }

  @Test fun `parseSimctlListApps is format-tolerant and never throws on junk`() {
    // Degrade gracefully: unparseable/empty/truncated output yields no candidates (⇒ the full-reload
    // fallback), never an exception on the save path.
    assertTrue(parseSimctlListApps("").isEmpty())
    assertTrue(parseSimctlListApps("xcrun: error: unable to find utility \"simctl\"").isEmpty())
    assertTrue(parseSimctlListApps("{ \"com.a\" = { DataContainer = ").isEmpty())
    // An app dict with no DataContainer contributes nothing rather than a bogus entry.
    assertTrue(parseSimctlListApps("{ \"com.a\" = { ApplicationType = System; }; }").isEmpty())
    // Whitespace/pretty-printing independence: the same content on one line parses identically.
    val oneLine = parseSimctlListApps("""{ "com.a" = { DataContainer = "file:///tmp/x/"; }; }""")
    assertEquals(listOf(SimulatorApp("com.a", "/tmp/x")), oneLine)
  }

  @Test fun `fileUrlToLocalPath rejects values that are not absolute local paths`() {
    assertNull(fileUrlToLocalPath(""))
    assertNull(fileUrlToLocalPath("   "))
    assertNull(fileUrlToLocalPath("relative/not/absolute"))
    assertEquals("/tmp/container", fileUrlToLocalPath("file:///tmp/container/"))
    assertEquals("/tmp/container", fileUrlToLocalPath("/tmp/container"))
  }

  // ── 2. Discovery: the app that owns Documents/hotswan_v2_port wins; none ⇒ null. ──

  @Test fun `discovery picks the app whose Documents hotswan_v2_port exists`() {
    val system = tmp.newFolder("systemApp")
    val user = tmp.newFolder("userApp")
    writePortFile(user, 8602) // only the HotSwan app writes one: that is the whole discovery signal

    val apps = parseSimctlListApps(sampleFor(system, user))
    assertEquals("com.example.app", discoverIosBundleIdByPortFile(apps))
  }

  @Test fun `discovery returns null when no installed app has a port file`() {
    val system = tmp.newFolder("systemApp")
    val user = tmp.newFolder("userApp")
    // Nothing running a HotSwan reload server → no target → caller reports the leg failed (full
    // reload). Discovery must never invent an id.
    assertNull(discoverIosBundleIdByPortFile(parseSimctlListApps(sampleFor(system, user))))
  }

  @Test fun `discovery ignores a port file that holds no usable port`() {
    // An existing-but-garbage port file must not be pinned as the candidate: it would be re-picked on
    // every save while never yielding a pushable port.
    val garbage = tmp.newFolder("garbageApp")
    val real = tmp.newFolder("realApp")
    File(garbage, IOS_PORT_FILE_RELATIVE_PATH).apply { parentFile.mkdirs(); writeText("  \n") }
    writePortFile(real, 8603)
    val apps = listOf(
      SimulatorApp("com.example.garbage", garbage.absolutePath),
      SimulatorApp("com.example.real", real.absolutePath),
    )
    assertEquals("com.example.real", discoverIosBundleIdByPortFile(apps))
    assertNull(discoverIosBundleIdByPortFile(listOf(apps[0])))
  }

  @Test fun `discovery tie-break - the most recently written port file wins, then bundle id`() {
    // Tie-break rule (pinned): two HotSwan apps installed on one sim → the newest port file wins (the
    // server writes it at startup, so that is the app just (re)launched); an exact timestamp tie falls
    // back to the lexicographically smallest id purely for determinism (cacheable + testable).
    val older = tmp.newFolder("olderApp")
    val newer = tmp.newFolder("newerApp")
    writePortFile(older, 8601, lastModified = 1_700_000_000_000L)
    writePortFile(newer, 8602, lastModified = 1_700_000_900_000L)
    assertEquals(
      "com.example.newer",
      discoverIosBundleIdByPortFile(
        listOf(
          SimulatorApp("com.example.older", older.absolutePath),
          SimulatorApp("com.example.newer", newer.absolutePath),
        ),
      ),
    )

    val a = tmp.newFolder("tieA")
    val b = tmp.newFolder("tieB")
    writePortFile(a, 8601, lastModified = 1_700_000_500_000L)
    writePortFile(b, 8602, lastModified = 1_700_000_500_000L)
    assertEquals(
      "an exact tie is broken deterministically by bundle id",
      "com.example.aaa",
      discoverIosBundleIdByPortFile(
        listOf(
          SimulatorApp("com.example.zzz", b.absolutePath),
          SimulatorApp("com.example.aaa", a.absolutePath),
        ),
      ),
    )
  }

  @Test fun `readIosServerPortFile reads the port and rejects absent or out-of-range values`() {
    val container = tmp.newFolder("portContainer")
    assertNull("no file yet ⇒ no server", readIosServerPortFile(container))
    writePortFile(container, 8602)
    assertEquals(8602, readIosServerPortFile(container))
    File(container, IOS_PORT_FILE_RELATIVE_PATH).writeText("70000\n")
    assertNull("a port outside 1..65535 is not a server port", readIosServerPortFile(container))
  }

  @Test fun `readIosServerImageFile reads the second line's image token and nothing else`() {
    val container = tmp.newFolder("imageContainer")
    assertNull("no file yet", readIosServerImageFile(container))
    writePortFile(container, 8602)
    assertNull("a runtime older than the identity line publishes none", readIosServerImageFile(container))
    File(container, IOS_PORT_FILE_RELATIVE_PATH)
      .writeText("8602\nimage=0x14310098@libinterpreter-runtime-ios:interpreter-runtime-compose-cache.dylib\n")
    assertEquals(
      "0x14310098@libinterpreter-runtime-ios:interpreter-runtime-compose-cache.dylib",
      readIosServerImageFile(container),
    )
    assertEquals("the port line is untouched by the second line", 8602, readIosServerPortFile(container))
    File(container, IOS_PORT_FILE_RELATIVE_PATH).writeText("8602\nimage=   \n")
    assertNull("a blank token is no token", readIosServerImageFile(container))
  }

  // ── 3. An explicit setting always wins and never spawns the enumerator. ──

  @Test fun `a configured bundle id wins over discovery and skips enumeration entirely`() {
    val system = tmp.newFolder("systemApp")
    val user = tmp.newFolder("userApp")
    writePortFile(user, 8602) // a discoverable app is present: the setting must still win
    var calls = 0
    val enumerator: (String) -> String? = { calls++; sampleFor(system, user) }

    val resolution = resolveIosBundleId(
      udid = "A1B2C3D4",
      configuredBundleId = "  com.explicit.app  ",
      cache = HashMap(),
      listApps = enumerator,
    )

    assertEquals("com.explicit.app", resolution.bundleId)
    assertEquals(IosBundleIdSource.CONFIGURED, resolution.source)
    assertEquals("a configured id must cost ZERO simctl spawns on the every-save fast path", 0, calls)
  }

  @Test fun `a blank configured bundle id auto-detects the running app`() {
    // An empty setting passed straight through would make `simctl get_app_container <udid> ''` fail →
    // "no reload-server port for ''" → a warm restart on every save.
    val system = tmp.newFolder("systemApp")
    val user = tmp.newFolder("userApp")
    writePortFile(user, 8602)

    val resolution = resolveIosBundleId("A1B2C3D4", "", HashMap()) { sampleFor(system, user) }

    assertEquals("com.example.app", resolution.bundleId)
    assertEquals(IosBundleIdSource.DISCOVERED, resolution.source)
  }

  @Test fun `resolution degrades to NONE when the enumerator fails, is blank, or throws`() {
    // Never-throwing contract: every failure yields the same "no id ⇒ leg fails ⇒ full reload" outcome
    // as having no discovery at all. This can only turn a failure into a success, never the reverse.
    assertEquals(IosBundleIdSource.NONE, resolveIosBundleId("U", "", HashMap()) { null }.source)
    assertEquals(IosBundleIdSource.NONE, resolveIosBundleId("U", "", HashMap()) { "   " }.source)
    assertEquals(IosBundleIdSource.NONE, resolveIosBundleId("U", "", HashMap()) { error("simctl blew up") }.source)
    assertEquals("", resolveIosBundleId("U", "", HashMap()) { null }.bundleId)
    // Enumerated fine, but nothing on the sim runs a reload server.
    val none = resolveIosBundleId("U", "", HashMap()) {
      sampleFor(tmp.newFolder("s2"), tmp.newFolder("u2"))
    }
    assertEquals(IosBundleIdSource.NONE, none.source)
  }

  // ── 4. Caching: one enumeration per UDID per session; a failed push invalidates it. ──

  @Test fun `the discovered id is cached - a second resolution does not re-enumerate`() {
    val system = tmp.newFolder("systemApp")
    val user = tmp.newFolder("userApp")
    writePortFile(user, 8602)
    var calls = 0
    val cache = HashMap<String, String>()
    val enumerator: (String) -> String? = { calls++; sampleFor(system, user) }

    val first = resolveIosBundleId("A1B2C3D4", "", cache, enumerator)
    val second = resolveIosBundleId("A1B2C3D4", "", cache, enumerator)

    assertEquals("com.example.app", first.bundleId)
    assertEquals("com.example.app", second.bundleId)
    assertEquals(IosBundleIdSource.DISCOVERED, second.source)
    assertEquals("the every-save fast path must spawn simctl AT MOST once per UDID", 1, calls)
  }

  @Test fun `the cache is per UDID - a second simulator is enumerated on its own`() {
    val user = tmp.newFolder("userApp")
    writePortFile(user, 8602)
    val seen = mutableListOf<String>()
    val cache = HashMap<String, String>()
    val enumerator: (String) -> String? = { udid -> seen += udid; sampleFor(tmp.newFolder(), user) }

    resolveIosBundleId("UDID-A", "", cache, enumerator)
    resolveIosBundleId("UDID-B", "", cache, enumerator)
    resolveIosBundleId("UDID-A", "", cache, enumerator)

    assertEquals(listOf("UDID-A", "UDID-B"), seen)
  }

  @Test fun `a failed push to a DISCOVERED id invalidates the cache and the next save re-enumerates`() {
    // The reinstall-under-a-different-id case: the cached answer is a snapshot, so a failed push must not
    // pin the fast path to a dead id for the rest of the IDE session.
    assertTrue(shouldInvalidateIosBundleIdCache(IosBundleIdSource.DISCOVERED, pushOk = false))
    assertEquals(
      "a SUCCESSFUL push confirms the id — no re-enumeration",
      false,
      shouldInvalidateIosBundleIdCache(IosBundleIdSource.DISCOVERED, pushOk = true),
    )
    assertEquals(
      "a CONFIGURED id is the user's, never evicted (and never cached in the first place)",
      false,
      shouldInvalidateIosBundleIdCache(IosBundleIdSource.CONFIGURED, pushOk = false),
    )
    assertEquals(false, shouldInvalidateIosBundleIdCache(IosBundleIdSource.NONE, pushOk = false))

    // End-to-end over the same cache map the service holds: detect → fail → evict → re-detect (now the
    // app has been reinstalled under a new id, which is exactly what must be picked up).
    val oldApp = tmp.newFolder("oldApp")
    val newApp = tmp.newFolder("newApp")
    writePortFile(oldApp, 8602)
    val cache = HashMap<String, String>()
    var calls = 0
    var container = oldApp
    var bundleId = "com.example.app"
    val enumerator: (String) -> String? = {
      calls++
      """{ "$bundleId" = { DataContainer = "file://${container.absolutePath}/"; }; }"""
    }

    val first = resolveIosBundleId("A1B2C3D4", "", cache, enumerator)
    assertEquals("com.example.app", first.bundleId)
    if (shouldInvalidateIosBundleIdCache(first.source, pushOk = false)) cache.remove("A1B2C3D4")
    assertTrue("a failed push must have dropped the cached id", cache.isEmpty())

    // Reinstalled under a different id, with a fresh container.
    writePortFile(newApp, 8604)
    container = newApp
    bundleId = "com.example.app.debug"
    val second = resolveIosBundleId("A1B2C3D4", "", cache, enumerator)
    assertEquals("the reinstall self-heals on the next save", "com.example.app.debug", second.bundleId)
    assertEquals(2, calls)
  }

  @Test fun `a NEGATIVE result is not cached - the next save retries once the app launches`() {
    // Detection ran before the app was up. That save was already falling back to the slow path, so the
    // retry costs nothing perceptible, but caching the miss would break every later save in the session.
    val user = tmp.newFolder("userApp")
    var calls = 0
    val cache = HashMap<String, String>()
    val enumerator: (String) -> String? = { calls++; """{ "com.example.app" = { DataContainer = "file://${user.absolutePath}/"; }; }""" }

    assertEquals(IosBundleIdSource.NONE, resolveIosBundleId("A1B2C3D4", "", cache, enumerator).source)
    assertTrue("a miss must NOT be cached", cache.isEmpty())

    writePortFile(user, 8602) // the app finally launched and bound its server
    val after = resolveIosBundleId("A1B2C3D4", "", cache, enumerator)
    assertEquals("com.example.app", after.bundleId)
    assertEquals(2, calls)
  }

  // ── 5. The failure text names the actual problem instead of always blaming configuration. ──

  @Test fun `the no-port message distinguishes configured, auto-detected, and nothing-found`() {
    val udid = "A1B2C3D4-1E3A-4E2A-8F9A-0A1B2C3D4E5F"

    val configured = iosNoServerPortMessage(udid, IosBundleIdResolution("com.explicit.app", IosBundleIdSource.CONFIGURED))
    assertTrue("must name the configured id", configured.contains("com.explicit.app"))
    assertTrue("must point at Settings — the id came from there", configured.contains("Settings"))
    assertTrue(configured.contains(udid))

    val discovered = iosNoServerPortMessage(udid, IosBundleIdResolution("com.example.app", IosBundleIdSource.DISCOVERED))
    assertTrue(discovered.contains("com.example.app"))
    assertTrue("an auto-detected id is known-good — Settings is NOT the problem", !discovered.contains("Settings"))
    assertTrue("must say it will re-detect", discovered.contains("re-detecting"))

    val none = iosNoServerPortMessage(udid, IosBundleIdResolution("", IosBundleIdSource.NONE))
    assertTrue("must say discovery, not just configuration, came up empty", none.contains("no app installed"))
    assertTrue(none.contains(IOS_PORT_FILE_RELATIVE_PATH))
    assertTrue("must still offer the Settings escape hatch", none.contains("iOS Bundle ID"))
    // An empty id must never render as `for ''`, blaming Settings for what is really a missing
    // auto-detect.
    assertTrue("the empty-quotes message is the bug's signature", !none.contains("for ''"))

    assertNotNull(configured)
    assertEquals("each provenance gets its OWN text", 3, setOf(configured, discovered, none).size)
  }

  @Test fun `the port file path matches what the on-device iOS reload server writes`() {
    // Pinned: the IDE reads exactly the file `HotSwanV2Server` writes into the app's data container;
    // the whole discovery mechanism (and resolveIosServerPort) hinges on this literal.
    assertEquals("Documents/hotswan_v2_port", IOS_PORT_FILE_RELATIVE_PATH)
  }
}
