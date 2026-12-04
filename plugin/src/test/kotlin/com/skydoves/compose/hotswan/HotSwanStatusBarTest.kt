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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The session's state is visible without the tool window. */
class HotSwanStatusBarTest {

  @Test fun `every state reads as what it is, and a stopped session says so`() {
    assertEquals("HotSwan: stopped", hotSwanStatusText(ReloadState.IDLE, null))
    for (busy in listOf(ReloadState.PREPARING, ReloadState.COMPILING, ReloadState.RELOADING)) {
      assertEquals("HotSwan: reloading…", hotSwanStatusText(busy, null))
    }
    assertEquals("HotSwan: last save failed", hotSwanStatusText(ReloadState.ERROR, "failed"))
  }

  @Test fun `watching carries the last save's verdict, and a green one says nothing extra`() {
    assertEquals("HotSwan: watching", hotSwanStatusText(ReloadState.WATCHING, null))
    assertEquals("HotSwan: watching", hotSwanStatusText(ReloadState.WATCHING, "applied"))
    assertEquals("HotSwan: watching", hotSwanStatusText(ReloadState.WATCHING, "applied_fast"))
    assertEquals("HotSwan: watching (last save partial)", hotSwanStatusText(ReloadState.WATCHING, "partial_reinstall"))
    for (red in listOf("nothing_applied", "failed", "restart_required")) {
      assertEquals(red, "HotSwan: watching (last save did not apply)", hotSwanStatusText(ReloadState.WATCHING, red))
    }
  }

  @Test fun `the stopped hint fires once, for a Kotlin save, while stopped`() {
    assertTrue(shouldHintStoppedOnSave("Screen.kt", ReloadState.IDLE, alreadyHinted = false))
    assertFalse("once", shouldHintStoppedOnSave("Screen.kt", ReloadState.IDLE, alreadyHinted = true))
    assertFalse("a running session reloads the save itself", shouldHintStoppedOnSave("Screen.kt", ReloadState.WATCHING, false))
    assertFalse("not a Kotlin source", shouldHintStoppedOnSave("build.gradle.kts", ReloadState.IDLE, false))
    assertFalse("not a Kotlin source", shouldHintStoppedOnSave("strings.xml", ReloadState.IDLE, false))
  }

  @Test fun `plugin xml registers the widget and the hint`() {
    val xml = source("plugin/src/main/resources/META-INF/plugin.xml")
    assertTrue(xml.contains("implementation=\"com.skydoves.compose.hotswan.HotSwanStatusBarWidgetFactory\""))
    assertTrue(
      xml.contains("class=\"com.skydoves.compose.hotswan.HotSwanIdleSaveHint\"") &&
        xml.contains("topic=\"com.intellij.openapi.fileEditor.FileDocumentManagerListener\""),
    )
    assertEquals("the widget id is the factory's", true, xml.contains("id=\"$HOTSWAN_STATUS_WIDGET_ID\""))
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
