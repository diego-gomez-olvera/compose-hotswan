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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **The iOS dispatch counters must reach the tool window.**
 *
 * The protocol already allows it: `StatsPoller` is leg-agnostic (it dials a port and speaks `0x13`, the
 * exact frame the KN reload server answers) and `HttpBridgeServer` serves that reply under
 * `/api/stats`. What it needs is a real port from `HotSwanService.activeServerPort()` for an iOS
 * selection; a hard 0 there makes every poll dial port 0, fail, and leave the readout blank.
 *
 * [resolveIosStatsPort] supplies that port. Both `simctl` spawns are injected, so the whole decision is
 * testable without a simulator.
 */
class IosStatsPortTest {

  @get:org.junit.Rule
  val tmp: org.junit.rules.TemporaryFolder = org.junit.rules.TemporaryFolder()

  @Test
  fun `a configured bundle id resolves straight to the port file`() {
    val container = containerWithPort(41234)
    val port = resolveIosStatsPort(
      udid = UDID,
      configuredBundleId = "com.example.app",
      cache = HashMap(),
      listApps = { error("Settings named the id — listapps must not be spawned at all") },
      dataContainer = { _, id -> container.takeIf { id == "com.example.app" } },
    )
    assertEquals(41234, port)
  }

  @Test
  fun `a blank bundle id auto-detects, and the answer is cached`() {
    val container = containerWithPort(42000)
    var listAppsCalls = 0
    val cache = HashMap<String, String>()
    fun resolve() = resolveIosStatsPort(
      udid = UDID,
      configuredBundleId = "",
      cache = cache,
      listApps = { listAppsCalls++; listAppsOutput(container) },
      dataContainer = { _, _ -> container },
    )
    assertEquals(42000, resolve())
    assertEquals(42000, resolve())
    assertEquals(
      "the second poll must not re-spawn `simctl listapps` — this runs every 2s while the app is live",
      1,
      listAppsCalls,
    )
  }

  @Test
  fun `a DISCOVERED id whose container vanishes is evicted, so telemetry self-heals`() {
    // An uninstall / reinstall under a different id would otherwise pin the dead id for the whole IDE
    // session and keep the counter dark with no way back short of a restart.
    val cache = HashMap<String, String>()
    cache[UDID] = "com.example.gone"
    assertNull(
      resolveIosStatsPort(UDID, "", cache, listApps = { null }, dataContainer = { _, _ -> null }),
    )
    assertTrue("the stale auto-detected id must be forgotten", cache.isEmpty())
  }

  @Test
  fun `a CONFIGURED id is never evicted — it is not ours to forget`() {
    val cache = HashMap<String, String>()
    cache[UDID] = "com.example.discovered"
    assertNull(
      resolveIosStatsPort(UDID, "com.example.configured", cache, { null }, { _, _ -> null }),
    )
    assertEquals("a Settings-named id must survive a failed lookup", 1, cache.size)
  }

  @Test
  fun `every failure yields null, which the poller already treats as no snapshot`() {
    val cache = HashMap<String, String>()
    assertNull("no bundle id at all", resolveIosStatsPort(UDID, "", cache, { null }, { _, _ -> null }))
    assertNull(
      "a container with no port file — the app is not running, or its server has not bound yet",
      resolveIosStatsPort(UDID, "com.example.app", cache, { null }, { _, _ -> tmp.newFolder().path }),
    )
    assertNull(
      "a spawn that THROWS must not propagate into the poll loop",
      resolveIosStatsPort(UDID, "com.example.app", cache, { null }, { _, _ -> error("simctl wedged") }),
    )
  }

  @Test
  fun `the poller's port provider actually asks for it — the arm that returned 0`() {
    // No unit test can see a `when` arm, and this arm decides whether iOS gets a real port or a hard 0.
    // Pinned against the source, the same way the iOS wiring facts elsewhere are.
    val code = sourceOf("src/main/kotlin/com/skydoves/compose/hotswan/HotSwanService.kt")
    val at = code.indexOf("activeConnectionSerial.startsWith(IOS_SERIAL_PREFIX)")
    assertTrue("the iOS arm of activeServerPort() was not found", at > 0)
    val arm = code.substring(at, minOf(code.length, at + 500))
    assertTrue("the arm must resolve a real port:\n$arm", arm.contains("resolveIosStatsPort("))
    assertTrue(
      "…and must still fall back to 0, which the poller already reads as 'no snapshot this tick':\n$arm",
      arm.contains("?: 0"),
    )
  }

  @Test
  fun `the simctl spawns are shared, not copied a fourth time`() {
    // A spawn kept in step with a twin by hand is a copy; the bridge must use the shared spawns.
    val bridge = sourceOf("src/main/kotlin/com/skydoves/compose/hotswan/bridge/HttpBridgeServer.kt")
    assertTrue(
      "the bridge must delegate to the shared spawns rather than build its own ProcessBuilder",
      bridge.contains("simctlIosAppDataContainer(udid, bundleId)") && bridge.contains("simctlIosListApps(udid)"),
    )
    assertEquals(
      "…and must no longer spawn get_app_container itself",
      0,
      Regex("""ProcessBuilder\("xcrun", "simctl", "get_app_container"""").findAll(bridge).count(),
    )
  }

  private fun sourceOf(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var f: File? = null
    while (dir != null && f == null) {
      f = File(dir, relative).takeIf { it.isFile } ?: File(dir, "plugin/$relative").takeIf { it.isFile }
      dir = dir.parentFile
    }
    assertTrue("source must be readable for the wiring pin: $relative", f != null)
    return f!!.readText()
  }

  /** A data container holding `Documents/hotswan_v2_port` with [port]. */
  private fun containerWithPort(port: Int): String {
    val dir = tmp.newFolder()
    File(dir, "Documents").mkdirs()
    File(dir, IOS_PORT_FILE_RELATIVE_PATH).writeText("$port\n")
    return dir.path
  }

  private fun listAppsOutput(container: String): String =
    """
    {
        "com.example.app" =     {
            DataContainer = "file://$container";
        };
    }
    """.trimIndent()

  private companion object {
    const val UDID: String = "1234ABCD-0000-1111-2222-333344445555"
  }
}
