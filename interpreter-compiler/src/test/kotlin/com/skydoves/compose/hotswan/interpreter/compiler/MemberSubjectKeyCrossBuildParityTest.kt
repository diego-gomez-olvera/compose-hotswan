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
package com.skydoves.compose.hotswan.interpreter.compiler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The member-subject golden is one literal in two compiler-plugin builds.
 *
 * [MemberSubjectKeyOracle] (here) and `MemberSubjectKeyMirror` (`:interpreter-compiler-pre`) each hold the
 * fixture and the expected subject keys, and each module asserts its own production output against its own
 * copy: the producer's `op-stream-manifest.json` there, the adapter's `op-stream-adapter-subjects.json`
 * here. That catches a one-sided formula drift, but not a one-sided golden edit: whoever changed the formula
 * could change their module's copy of the expectation with it, and both suites would stay green while the
 * two halves disagreed, giving a false "covered".
 *
 * So the goldens are compared as text, on disk, the way [ReceiverTokenCrossBuildParityTest] pins the
 * receiver markers across three builds. The two files carry a delimited `SHARED GOLDEN` region (the fixture
 * source, the key strings, the funKey ints, and the KDoc explaining them), and the region must be
 * byte-identical. Only the surrounding object name and KDoc may differ, because those name each module's own
 * side of the contract.
 */
class MemberSubjectKeyCrossBuildParityTest {

  @Test fun `both builds carry a byte-identical shared golden region`() {
    val oracle = goldenRegion(repoFile(ORACLE_PATH), ORACLE_PATH)
    val mirror = goldenRegion(repoFile(MIRROR_PATH), MIRROR_PATH)

    assertEquals(
      "the SHARED GOLDEN regions of $ORACLE_PATH and $MIRROR_PATH must be byte-identical. They are the " +
        "only thing holding the producer's op-stream key and the adapter's subject key together: nothing " +
        "at compile time links the two plugins, and a stream filed under a key no `blockFor` site " +
        "publishes is reported as a successful reload the screen never performs.",
      mirror,
      oracle,
    )
    assertTrue(
      "the region must actually contain the golden — an empty or marker-only region would make the " +
        "equality above vacuous",
      "demo.Card.Content(kotlin.String)" in oracle && "object Panel {" in oracle,
    )
  }

  /** The text strictly between the two region markers, or a loud failure naming the file. */
  private fun goldenRegion(text: String, path: String): String {
    val start = text.indexOf(REGION_OPEN)
    val end = text.indexOf(REGION_CLOSE)
    assertTrue("$path must contain the `$REGION_OPEN` marker", start >= 0)
    assertTrue("$path must contain the `$REGION_CLOSE` marker after the opening one", end > start)
    return text.substring(start + REGION_OPEN.length, end)
  }

  /** A repo-relative source file, located by walking up from the test's working directory. */
  private fun repoFile(relativePath: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      val candidate = File(dir, relativePath)
      if (candidate.isFile) return candidate.readText()
      dir = dir.parentFile
    }
    throw AssertionError("could not locate $relativePath from ${System.getProperty("user.dir")}")
  }

  private companion object {
    const val REGION_OPEN = "// ─── SHARED GOLDEN ─"
    const val REGION_CLOSE = "// ─── END SHARED GOLDEN ───"
    const val ORACLE_PATH =
      "interpreter-compiler/src/test/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/" +
        "MemberSubjectKeyOracle.kt"
    const val MIRROR_PATH =
      "interpreter-compiler-pre/src/test/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/pre/" +
        "MemberSubjectKeyMirror.kt"
  }
}
