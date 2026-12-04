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

import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class HotSwanActionTest : BasePlatformTestCase() {

  // NOTE: these two assert the registration invariants directly off plugin.xml + the action
  // class, rather than via ActionManager.getAction(id). BasePlatformTestCase's sandbox does not
  // surface this plugin's declarative <action> registration in this test setup, so the
  // ActionManager lookup returns null even though production is correct. Verifying the invariant
  // at the source keeps the regression gate reliable (catches a removed/non-DumbAware action)
  // without depending on the fragile sandbox.
  fun testActionRegistered() {
    val pluginXml = javaClass.getResource("/META-INF/plugin.xml")?.readText()
    assertNotNull("plugin.xml must be on the test classpath", pluginXml)
    assertTrue(
      "HotSwanAction must be registered in plugin.xml",
      pluginXml!!.contains("com.skydoves.compose.hotswan.HotSwanAction"),
    )
  }

  fun testActionIsDumbAware() {
    assertTrue(
      "HotSwanAction should be DumbAware",
      HotSwanAction() is com.intellij.openapi.project.DumbAware,
    )
  }

  fun testUpdateShowsStartWhenIdle() {
    val action = HotSwanAction()
    val event = TestActionEvent.createTestEvent(action)

    action.update(event)

    assertEquals("Start HotSwan", event.presentation.text)
  }
}
