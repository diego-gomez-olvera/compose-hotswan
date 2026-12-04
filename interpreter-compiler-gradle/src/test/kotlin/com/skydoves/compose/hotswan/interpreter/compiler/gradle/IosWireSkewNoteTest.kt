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

import com.skydoves.compose.hotswan.protocol.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **The device announces its wire version, and the host must use it.**
 *
 * `Protocol.wireProtocolDiagnosis` is only useful if something consumes it. These pin the consumer, and
 * in particular the judgement that makes it usable: the diagnosis has a "cannot tell" arm for a peer that
 * announced nothing, and printing that after every successful push would put a paragraph about version
 * skew on every save of a perfectly healthy session, because the announcement rides an optional trailer
 * that a current runtime may simply not send.
 */
class IosWireSkewNoteTest {

  @Test
  fun `agreement is silent`() {
    assertEquals("", iosWireSkewNote(Protocol.WIRE_PROTOCOL_VERSION))
  }

  @Test
  fun `a peer that announced NOTHING is silent, not diagnosed`() {
    // The judgement this whole wiring turns on. `wireProtocolDiagnosis(null, …)` deliberately returns a
    // "cannot tell" sentence: right for a diagnostic someone asks for after a decode failure, wrong for
    // a line printed after every push. A bare `Ok` (no image identity, no rejection reasons) carries no
    // trailer and therefore no version, and a healthy runtime emits exactly that.
    assertEquals("", iosWireSkewNote(null))
    assertTrue(
      "…and the underlying diagnosis DOES still speak for the case someone asks about it directly — " +
        "this note is a policy about when to print, not a change to what the protocol can say",
      Protocol.wireProtocolDiagnosis(null, "the iOS runtime") != null,
    )
  }

  @Test
  fun `a stated disagreement is reported, with both versions and who to update`() {
    val newer = iosWireSkewNote(Protocol.WIRE_PROTOCOL_VERSION + 1)
    assertTrue("names the peer's version; got: $newer", newer.contains("v${Protocol.WIRE_PROTOCOL_VERSION + 1}"))
    assertTrue("names ours; got: $newer", newer.contains("v${Protocol.WIRE_PROTOCOL_VERSION}"))
    assertTrue("names which half to update; got: $newer", newer.contains("newer"))

    val older = iosWireSkewNote(Protocol.WIRE_PROTOCOL_VERSION - 1)
    assertTrue("the other direction is named too; got: $older", older.contains("older"))
    assertFalse("…and must not read as a 'cannot tell'; got: $older", older.contains("cannot tell"))
  }

  @Test
  fun `the host actually reads the reply's version, and prints it`() {
    // A diagnosis nothing calls is worthless, and no unit test can see a call site, so it is pinned at
    // the source: the reply's field must reach the note, and the note must reach the log.
    val code = taskSource()
    assertTrue(
      "the Ok reply's announced version must be read into the result",
      code.contains("wireSkewNote = iosWireSkewNote(response.wireProtocolVersion)"),
    )
    assertTrue(
      "…and printed with `quiet`, since the IDE's `-q` drops `lifecycle` — a mismatched pair of halves " +
        "is exactly what a user must not have to deduce from a stranger failure later",
      Regex("""push\.wireSkewNote\.isNotEmpty\(\)[\s\S]{0,120}logger\.quiet""").containsMatchIn(code),
    )
  }

  private fun taskSource(): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var f: File? = null
    while (dir != null && f == null) {
      f = File(dir, TASK_REL).takeIf { it.isFile } ?: File(dir, "interpreter-compiler-gradle/" + TASK_REL).takeIf { it.isFile }
      dir = dir.parentFile
    }
    assertTrue("the task source must be readable for the wiring pin", f != null)
    return f!!.readText()
  }

  private companion object {
    const val TASK_REL: String =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadIosTask.kt"
  }
}
