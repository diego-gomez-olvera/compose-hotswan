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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A relaunch within a session takes away every literal patch and installed body, and a literal save after it would
 * send one file's literals over the installed build while reporting success. The literal fast path declines once and
 * the structural reload sends the session's edits again.
 */
class IosRelaunchLiteralDeclineTest {

  private val instant = "hotswan-ios: reloaded hotswanfast instantly (1 update(s), no rebuild needed) " +
    "(udid=AAAAAAAA-0000-4000-8000-000000000001, bundle=com.example.app) route=instant\n"

  @Test fun `only a launch newer than the one the last reload landed in is a relaunch`() {
    assertTrue(iosRelaunchedSince(lastReloadLaunchMs = 1_000, newestLaunchMs = 2_000))
    assertFalse("the same launch", iosRelaunchedSince(lastReloadLaunchMs = 1_000, newestLaunchMs = 1_000))
    assertFalse("an older stamp is no relaunch", iosRelaunchedSince(lastReloadLaunchMs = 2_000, newestLaunchMs = 1_000))
    assertFalse("no reload yet: the restated patches cover the IDE's restart", iosRelaunchedSince(0, 2_000))
    assertFalse("an unreadable stamp keeps today's path", iosRelaunchedSince(1_000, 0))
  }

  @Test fun `the watch holds each landed reload's launch and names a later one`() {
    val watch = IosLaunchWatch()
    assertFalse("nothing landed yet", watch.relaunched(5_000))
    watch.landed(1_000)
    assertFalse(watch.relaunched(1_000))
    assertTrue(watch.relaunched(2_000))
    watch.landed(0)
    assertTrue("an unreadable stamp keeps the launch before it", watch.relaunched(2_000))
    watch.landed(2_000)
    assertFalse("the structural reload after the relaunch landed in it", watch.relaunched(2_000))
  }

  @Test fun `a reload landed when the output has a route line or a delivery, and not otherwise`() {
    assertTrue(iosReloadLandedIn(instant))
    assertTrue(iosReloadLandedIn(instant.replace("route=instant", "route=delta")))
    assertTrue(iosReloadLandedIn(instant.replace("route=instant", "route=noop")))
    assertTrue(iosReloadLandedIn("hotswan-ios: delivered hotswanreload7.framework → /x/Documents\n"))
    assertFalse(iosReloadLandedIn("hotswan-ios: instant reload unavailable (edited composable is not instant-reloadable)\n"))
    assertFalse(iosReloadLandedIn("hotswan-ios: resident reload unavailable: no resident compile ran\n"))
    assertFalse("a note quoting a route is not a route", iosReloadLandedIn("hotswan-ios: note — a line about route=instant\n"))
  }

  @Test fun `the literal gate declines after a relaunch, and every landed reload moves the launch it is held against`() {
    val gate = source("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotSwanService.kt")
    assertTrue(gate.contains("hotReload.iosRelaunchedSinceLastReload(literalPlan.iosUdids, settings.iosBundleId.trim())"))
    assertTrue(gate.contains("if (lr.isLiteralOnly && lr.changes.isNotEmpty() && !interpretedBlocks && !relaunched) {"))
    assertTrue(gate.contains("if (literalPlan.includeIos) hotReload.noteIosReloadLanded(literalPlan.iosUdids, settings.iosBundleId.trim())"))
    val service = source("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotReloadService.kt")
    assertTrue(service.contains("if (iosReloadLandedIn(observed)) noteIosReloadLanded(plan.iosUdids, settings.iosBundleId.trim())"))
    assertTrue(service.contains("if (iosReloadLandedIn(it)) noteIosReloadLanded(plan.iosUdids, settings.iosBundleId.trim())"))
    assertTrue(IOS_LITERAL_RELAUNCH_DECLINE.startsWith("app-relaunched: "))
  }

  private fun source(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, relative).takeIf { it.isFile }?.let { return it.readText() }
      dir = dir.parentFile
    }
    throw AssertionError("$relative not found from user.dir=${System.getProperty("user.dir")}")
  }
}
