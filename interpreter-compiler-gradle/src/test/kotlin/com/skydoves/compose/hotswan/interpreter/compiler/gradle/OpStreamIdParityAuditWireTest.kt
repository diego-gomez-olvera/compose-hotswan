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

import com.skydoves.compose.hotswan.protocol.Messages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **The integration seam.** [OpStreamIdParityAudit.auditStreams] reads the already-parsed
 * `Messages.SerializedOpStream` that `HotReloadIosTask.manifestOpStream` produces, rather than re-parsing the
 * manifest JSON. A second parser would be a second place to drift: the same mistake, one level up, as the
 * divergence family this audit exists to catch.
 *
 * The tests here cover what the pure-logic tests cannot: that the adapter reaches nested consts through the
 * real wire type, and that a clean verdict is never reported without the walk's own coverage.
 */
class OpStreamIdParityAuditWireTest {

  private fun stream(ops: List<Int>, consts: List<Messages.SerializedConst> = emptyList()) =
    Messages.SerializedOpStream(ops.toIntArray(), consts, 1)

  @Test
  fun idsAreReadThroughTheRealWireType() {
    // [OP_INVOKE_COMPOSABLE id=42 argCount=0][OP_INVOKE_GETTER id=43]
    val s = stream(listOf(4, 42, 0, 11, 43))
    assertEquals(listOf(42, 43), OpStreamIdParityAudit.idsIn(OpStreamIdParityAudit.streamOf(s)))
  }

  @Test
  fun nestedConstsAreReachedThroughTheRealWireType() {
    // [OP_ELVIS const0] where const0 is a NestedConst holding [OP_INVOKE_GETTER id=99].
    val nested = Messages.SerializedConst.NestedConst(stream(listOf(11, 99)))
    val outer = stream(listOf(26, 0), listOf(nested))
    assertEquals(
      "a divergence hidden inside an elvis tail must still be found",
      listOf(99),
      OpStreamIdParityAudit.idsIn(OpStreamIdParityAudit.streamOf(outer)),
    )
  }

  @Test
  fun aLocalComposableLambdaIsWalkedAtItsWidthAndIntoItsBody() {
    // [OP_LOAD_CONST 1 (the capture)][OP_MAKE_COMPOSABLE_LAMBDA body=0 capCount=1 cached=1 key=5][OP_INVOKE_GETTER 43],
    // the body holding [OP_INVOKE_GETTER 99]. A wrong width reads the key as an opcode; a missing nested slot never
    // reaches 99.
    val body = Messages.SerializedConst.NestedConst(stream(listOf(11, 99)))
    val outer = stream(listOf(7, 1, 53, 0, 1, 1, 5, 11, 43), listOf(body, Messages.SerializedConst.StringConst("c")))
    assertEquals(setOf(43, 99), OpStreamIdParityAudit.idsIn(OpStreamIdParityAudit.streamOf(outer))?.toSet())
  }

  @Test
  fun aNestedSlotPointingAtAScalarConstDeclines() {
    // The wire table says slot 1 of OP_ELVIS is a nested stream. If it holds a String instead, the stream does
    // not match the table and must not be walked on a guess.
    val outer = stream(listOf(26, 0), listOf(Messages.SerializedConst.StringConst("not a stream")))
    assertNull(OpStreamIdParityAudit.idsIn(OpStreamIdParityAudit.streamOf(outer)))
  }

  @Test
  fun anUnregisteredIdInsideANestedStreamIsReported() {
    val nested = Messages.SerializedConst.NestedConst(stream(listOf(11, 777)))
    val streams = mapOf(1 to stream(listOf(26, 0), listOf(nested)))
    val r = OpStreamIdParityAudit.auditStreams(streams, registeredIds = listOf(1, 2, 3))
    assertFalse(r.isClean)
    assertEquals(listOf(777), r.audit.unregistered)
    assertEquals(1, r.walked)
    assertTrue(r.declined.isEmpty())
  }

  /**
   * **The vacuous-pass guard.** A stream the walk declined is unchecked, not verified. "0 unregistered" while
   * declining every real stream is, in a log, indistinguishable from a clean bill of health. `isClean`
   * therefore requires that nothing was declined, and a note names the declined funKeys.
   */
  @Test
  fun aDeclinedStreamIsNotACleanPass() {
    val streams = mapOf(
      1 to stream(listOf(11, 5)), // walks fine, id 5 is registered
      2 to stream(listOf(250, 0)), // opcode 250 is unknown -> declined
    )
    val r = OpStreamIdParityAudit.auditStreams(streams, registeredIds = listOf(5))
    assertTrue("no divergence was actually found", r.audit.isClean)
    assertFalse("but one stream was never examined, so this is NOT a clean pass", r.isClean)
    assertEquals(listOf(2), r.declined)
    assertEquals(1, r.walked)
    val note = r.declinedNoteOrNull()
    assertNotNull("a declined stream must be reported, not silently counted as verified", note)
    assertTrue("the note must say UNCHECKED rather than imply verification", note!!.contains("UNCHECKED"))
    assertTrue("the note must name the opcode table to extend", note.contains("OpStreamWireTable"))
  }

  @Test
  fun everythingWalkedAndCleanProducesNoNotes() {
    val streams = mapOf(1 to stream(listOf(11, 5)), 2 to stream(listOf(4, 6, 0)))
    val r = OpStreamIdParityAudit.auditStreams(streams, registeredIds = listOf(5, 6))
    assertTrue(r.isClean)
    assertEquals(2, r.walked)
    assertNull(r.declinedNoteOrNull())
    assertNull(OpStreamIdParityAudit.messageFor(r.audit))
  }
}
