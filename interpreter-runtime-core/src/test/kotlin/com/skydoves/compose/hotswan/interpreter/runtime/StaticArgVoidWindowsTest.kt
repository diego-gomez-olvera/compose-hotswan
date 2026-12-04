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
package com.skydoves.compose.hotswan.interpreter.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * One window closing cannot end another ([StaticArgVoidWindows]).
 *
 * A code-token reload relies on the Static-argument repair until its recompose runs; a literal patch landing inside
 * that window must not switch the repair off with its own drain.
 */
class StaticArgVoidWindowsTest {

  @Test
  fun `the repair stays on until every window that needed it has closed`() {
    val flags = mutableListOf<Boolean>()
    val windows = StaticArgVoidWindows { flags += it }
    windows.open() // a reload
    windows.open() // a literal patch inside it
    windows.close() // the patch's drain ends first
    assertEquals("the reload's window is still open", true, flags.last())
    windows.close() // the reload settles
    assertEquals(false, flags.last())
    windows.close() // a stray close cannot go negative and re-arm anything
    windows.open()
    assertEquals(true, flags.last())
    windows.close()
    assertEquals(false, flags.last())
  }
}
