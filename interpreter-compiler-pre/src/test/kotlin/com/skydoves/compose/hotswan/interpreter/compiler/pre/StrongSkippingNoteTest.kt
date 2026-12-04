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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a module is told about its strong skipping, for every state that changes a reload. The message is a pure
 * function of the module's configuration so each branch is pinned here; the golden
 * (`OpStreamProducerInlineWrapGoldenTest`) runs the warning end to end through the real Compose plugin.
 */
class StrongSkippingNoteTest {

  private val armed = OpStreamProducer.MemoModel(arm = true)

  private fun note(on: Boolean?, memo: OpStreamProducer.MemoModel? = armed, groupKeys: Boolean = false, wrap: Boolean = true, keys: Boolean = true) =
    strongSkippingNote(on, if (on == null) "NoSuchMethodException: getFEATURE_FLAGS" else null, memo, groupKeys, wrap, keys)

  @Test
  fun `an unreadable flag shares keys as if on, and only off shares none`() {
    assertTrue(sharesKeys(true))
    assertTrue("assumed on, Compose's default", sharesKeys(null))
    assertFalse(sharesKeys(false))
  }

  @Test
  fun `nothing is said when strong skipping is on or no body pays a memoization slot`() {
    assertNull(note(on = true))
    assertNull(note(on = true, groupKeys = true))
    assertNull("the memo model off: nothing could be read off", note(on = false, memo = null))
    assertNull(note(on = null, memo = null))
  }

  @Test
  fun `an unreadable flag is assumed on and says why and what it risks`() {
    val (severity, text) = note(on = null)!!
    assertEquals(CompilerMessageSeverity.INFO, severity)
    assertTrue(text, "could not read whether strong skipping is on in this module (NoSuchMethodException: getFEATURE_FLAGS)" in text)
    assertTrue(text, "assumed on" in text && "crash" in text)
  }

  @Test
  fun `off names the refused bodies and the state a reload re-creates, both ways`() {
    val (severity, text) = note(on = false)!!
    assertEquals("the shipping default asked for nothing that is now off", CompilerMessageSeverity.INFO, severity)
    assertTrue(text, "is left to the compiled reload" in text)
    assertTrue(text, "re-creates the state inside inline contents (`Column {}`) on the first switch and on the revert" in text)
    assertFalse(text, "group keys" in text)
  }

  @Test
  fun `off warns when the group keys asked for are off`() {
    val (severity, text) = note(on = false, groupKeys = true)!!
    assertEquals(CompilerMessageSeverity.WARNING, severity)
    assertTrue(text, "under arms, loops and contents (the group keys asked for are off)" in text)
  }

  @Test
  fun `off without keys reaching the compiled body says only what it refuses`() {
    for ((severity, text) in listOf(note(on = false, keys = false)!!, note(on = false, memo = OpStreamProducer.MemoModel(arm = false))!!, note(on = false, wrap = false)!!)) {
      assertEquals(CompilerMessageSeverity.INFO, severity)
      assertTrue(text, text.contains("is left to the compiled reload. "))
      assertFalse(text, "re-creates" in text)
    }
    // Asked for, but unable to take effect (no runtime support): nothing the user turned on went off here.
    assertEquals(CompilerMessageSeverity.INFO, note(on = false, groupKeys = true, keys = false)!!.first)
  }
}
