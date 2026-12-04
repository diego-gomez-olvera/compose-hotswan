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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosComposeSupportNote
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosConsumerComposeVersion
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **The consumer CMP gate, and the range it enforces.**
 *
 * These pin the supported range: each band below is a range of Compose Multiplatform versions the iOS
 * runtime was verified against.
 *
 * The note speaks only in CMP versions. A CMP version is not an androidx-runtime version, and the
 * range was verified in the former, so that is the only unit this may claim anything in.
 */
class IosComposeVersionGateTest {

  @Test
  fun `the verified band says nothing`() {
    for (v in listOf("1.11.0", "1.11.1", "1.11.2", "1.11.10", "1.12.0", "1.12.1", "1.12.2")) {
      assertNull(
        "1.11.x is what hotswan-ios builds against and 1.12.x passes its suites; a warning here " +
          "would fire on almost every consumer and teach them to ignore it; got: ${iosComposeSupportNote(v)}",
        iosComposeSupportNote(v),
      )
    }
  }

  @Test
  fun `1_10_x is named as the documented fail-closed path, not as breakage`() {
    val note = iosComposeSupportNote("1.10.3")
    assertNotNull("1.10.x must produce a note", note)
    note!!
    assertTrue("must name the missing symbol's consequence", note.contains("RecomposerInfo.errorState"))
    assertTrue("must say the fallback is the FULL reload", note.contains("full reload"))
    assertTrue(
      "and must carry the evidence that this combination WORKS " +
        "instead of calling it untested; got: $note",
      note.contains("observed working") && note.contains("1.10.3 app"),
    )
    assertFalse("it is not breakage and must not read as breakage", note.contains("unsupported"))
  }

  @Test
  fun `outside the tested range is named as unknown, with the range quoted`() {
    for (v in listOf("1.9.0", "2.0.0", "1.13.0", "1.13.0-rc01")) {
      val note = iosComposeSupportNote(v)
      assertNotNull("no note for $v", note)
      note!!
      assertTrue("must quote the tested range; got: $note", note.contains("1.10.0 to 1.12.x"))
      assertTrue("must say it is not a refusal; got: $note", note.contains("not a refusal"))
    }
  }

  @Test
  fun `an unreadable version says NOTHING rather than guessing`() {
    // Absent plugin, or a shape the parser does not know. The gate is a courtesy; inventing a verdict
    // for a version it cannot read is the one outcome worse than staying quiet.
    assertNull(iosComposeSupportNote(null))
    assertNull(iosComposeSupportNote(""))
    assertNull(iosComposeSupportNote("   "))
  }

  @Test
  fun `a malformed but present version is reported as unknown, not swallowed`() {
    // Different from absent: something is there and it is not a version this understands. Saying so is
    // actionable; silence would look like approval.
    val note = iosComposeSupportNote("weird-build")
    assertNotNull("a present-but-unparseable version must produce a note", note)
    note!!
    assertTrue(note.contains("outside every version HotSwan has been run against"))
  }

  @Test
  fun `reading the version costs no dependency resolution and fails soft`() {
    // The whole reason for the reflection: resolving `androidx.compose.runtime:runtime` off the
    // consumer's compile classpath would resolve a configuration on the hot path. A class loader that
    // does not carry CMP's plugin must yield null, never throw; this test's own loader is exactly that.
    assertNull(
      "an absent ComposeBuildConfig must read as null, so a consumer without CMP is byte-identical",
      iosConsumerComposeVersion(javaClass.classLoader),
    )
  }
}
