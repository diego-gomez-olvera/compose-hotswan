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
package com.skydoves.compose.hotswan.cli

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ParsingTest {

  @Test
  fun argsAcceptEveryOptionSpelling() {
    val a = Args.parse(listOf("ui", "tap", "Save", "--index", "2", "-s", "emulator-5554", "--max-width=480", "--json", "--", "--literal"))
    assertEquals(listOf("ui", "tap", "Save", "--literal"), a.positionals)
    assertEquals(2, a.int("index"))
    assertEquals("emulator-5554", a.value("device"))
    assertEquals(480, a.int("max-width"))
    assertTrue(a.has("json"))
  }

  @Test
  fun argsRejectAMissingValueAndAValueOnAFlag() {
    assertThrowsUsage { Args.parse(listOf("reload", "--variant")) }
    assertThrowsUsage { Args.parse(listOf("reload", "--json=yes")) }
  }

  @Test
  fun unknownOptionsAreRejectedWithASuggestion() {
    val a = Args.parse(listOf("--no-verfy"))
    try {
      a.requireKnown("reload", setOf("no-verify"))
      fail("expected a usage error")
    } catch (e: UsageException) {
      assertTrue(e.message!!.contains("--no-verify"))
    }
  }

  @Test
  fun durationsParse() {
    assertEquals(500L, Args.parseDurationMs("500ms"))
    assertEquals(5_000L, Args.parseDurationMs("5s"))
    assertEquals(5_000L, Args.parseDurationMs("5"))
    assertEquals(120_000L, Args.parseDurationMs("2m"))
    assertNull(Args.parseDurationMs("soon"))
  }

  @Test
  fun adbDevicesSkipBannersAndReadModels() {
    val out = """
      * daemon not running; starting now at tcp:5037
      * daemon started successfully
      List of devices attached
      emulator-5554          device product:sdk_gphone64_arm64 model:sdk_gphone64_arm64 device:emu64a transport_id:1
      SERIAL00001            unauthorized usb:1-1 transport_id:2
    """.trimIndent()
    val devices = Adb.parseDevices(out)
    assertEquals(listOf("emulator-5554", "SERIAL00001"), devices.map { it.serial })
    assertTrue(devices[0].online && devices[0].isEmulator)
    assertEquals("sdk gphone64 arm64", devices[0].model)
    assertFalse(devices[1].online)
  }

  @Test
  fun foregroundPackageReadsEachDumpShape() {
    assertEquals(
      "com.example.app",
      Adb.parseForegroundPackage("    topResumedActivity=ActivityRecord{4819 u0 com.example.app/.MainActivity t15}"),
    )
    assertEquals(
      "com.example.app.debug",
      Adb.parseForegroundPackage("  mCurrentFocus=Window{1a2b u0 com.example.app.debug/com.example.app.MainActivity}"),
    )
    assertNull(Adb.parseForegroundPackage("nothing here"))
  }

  @Test
  fun portFileAndStatusBarParse() {
    assertEquals(8603, Adb.parseHotswanPort("8603\n"))
    assertNull(Adb.parseHotswanPort("run-as: package not debuggable"))
    assertEquals(145, Adb.parseStatusBarHeight("    InsetsSource id=3 type=statusBars frame=[0,0][1080,145] visible=true"))
    assertEquals(136, Adb.parseStatusBarHeight("InsetsSource type=ITYPE_STATUS_BAR frame=[0,0][1080,136] visible=true"))
  }

  @Test
  fun listeningPortsComeFromProcNetTcp() {
    val dump = """
      sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
       0: 0100007F:219A 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10123        0 1
       1: 0100007F:219B 0100007F:A1B2 01 00000000:00000000 00:00000000 00000000 10123        0 2
       2: 00000000000000000000000001000000:219C 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000 10124 0 3
    """.trimIndent()
    assertEquals(listOf(0x219A, 0x219C), Session.parseListeningPorts(dump))
  }

  @Test
  fun bootedSimulatorsParse() {
    val json = """{"devices":{"com.apple.CoreSimulator.SimRuntime.iOS-18-2":[{"udid":"AAA","name":"iPhone 16","state":"Booted"},{"udid":"BBB","name":"iPad","state":"Shutdown"}]}}"""
    val sims = Simctl.parseBooted(json)
    assertEquals(listOf("AAA"), sims.map { it.udid })
    assertEquals("iOS 18 2", sims.single().runtime)
  }

  @Test
  fun logcatThreadtimeFields() {
    val line = "11-28 14:24:13.512  6467  6467 I HotSwanV2: reload gen=3 applied"
    assertEquals("6467", LogCapture.pidOf(line))
    assertEquals('I', LogCapture.levelOf(line))
    assertEquals("HotSwanV2", LogCapture.tagOf(line))
    assertNull(LogCapture.tagOf("--------- beginning of crash"))
  }

  @Test
  fun receiptStagesAndLegsParse() {
    val receipt = Receipt.parse(
      """
      {"schema":1,"invocationId":"x","exitCode":0,"startedAtMs":10,"finishedAtMs":20,"legs":[
        {"leg":"android","outcome":"APPLIED","module":":app","task":":app:hotReloadDebug","pushedClasses":4,
         "acceptedClasses":3,"declinedClasses":0,"revertedPrevious":false,"reachedScreen":true,"renderedClasses":null,
         "renderCaveat":null,"message":"","stages":"v=1 start=1700 task=812 push=95 settle=40","failure":null}],"writer":"w"}
      """.trimIndent(),
    )
    val leg = receipt.legs.single()
    assertEquals("APPLIED", leg.outcome)
    assertEquals(true, leg.reachedScreen)
    assertEquals(95L, leg.stages["push"])
    assertEquals(1700L, leg.stages["start"])
    assertNull(leg.failure)
  }

  @Test
  fun receiptNotReloadableParses() {
    fun legWith(field: String) = Receipt.parse(
      """{"schema":1,"legs":[{"leg":"android","outcome":"APPLIED","module":":app","task":":app:hotReloadDebug"$field}]}""",
    ).legs.single()
    assertEquals(
      listOf("demo.AKt.a" to "it is generic"),
      legWith(""","notReloadable":[{"declaration":"demo.AKt.a","reason":"it is generic"}]""").notReloadable,
    )
    assertEquals(emptyList<Pair<String, String>>(), legWith(""","notReloadable":null""").notReloadable)
    assertEquals(emptyList<Pair<String, String>>(), legWith("").notReloadable)
    assertEquals(listOf("demo.AKt.a"), legWith(""","pendingRebuild":["demo.AKt.a"]""").pendingRebuild)
    assertEquals(emptyList<String>(), legWith(""","pendingRebuild":null""").pendingRebuild)
  }

  @Test
  fun reportSanitizerHidesTheProjectAndHome() {
    val home = Platform.userHome
    val root = java.io.File(home, "work/app")
    val text = "e: file://$home/work/app/src/A.kt:1:2 boom; cache at $home/.gradle"
    val clean = ReportWriter.sanitize(text, root)
    assertFalse(clean, clean.contains(home))
    assertTrue(clean, clean.contains("<project>/src/A.kt"))
    assertTrue(clean, clean.contains("~/.gradle"))
  }

  @Test
  fun issueUrlIsEncodedAndBounded() {
    val url = ReportWriter.issueUrl("Hot reload: Compile error", "x".repeat(20_000))
    assertTrue(url.startsWith(ReportWriter.ISSUES_URL + "?title=Hot%20reload%3A%20Compile%20error&body="))
    assertTrue(url.length < 8_000)
  }

  @Test
  fun gradleRunsWithoutFileSystemWatching() {
    // Without it a reload right after a build can reuse a stale snapshot and skip the compile of a fresh edit.
    assertTrue(Gradle.BASE_ARGS.contains("--no-watch-fs"))
  }

  private fun assertThrowsUsage(block: () -> Unit) {
    try {
      block()
      fail("expected a usage error")
    } catch (_: UsageException) {
    }
  }
}
