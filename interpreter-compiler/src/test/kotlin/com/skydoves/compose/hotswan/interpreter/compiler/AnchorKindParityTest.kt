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
import org.junit.Test
import java.io.File

/**
 * Both compiler plugins number the anchor kinds alike. The pre plugin writes `@HotSwanGroupKeys` anchors
 * (`OpStreamProducer.GROUP_ANCHOR_*`) and this plugin reads them (`GroupKeyStabilizer.KIND_*`); each module's tests use
 * its own constants, so a drift keeps both suites green. On a device it is a wrapper only the interpreted body opens,
 * which around a callee without a group of its own shifts the caller's later slots. The pre plugin's source is read as
 * text: it is another module, and nothing else holds the two numberings together.
 */
class AnchorKindParityTest {

  @Test
  fun `the producer's anchor kinds and width are the stabilizer's, name for name`() {
    val producer = Regex("""const val GROUP_ANCHOR_(\w+): Int = (\d+)""").findAll(repoFile(PRODUCER_PATH))
      .associate { it.groupValues[1] to it.groupValues[2].toInt() }
    val stabilizer = mapOf(
      "ARM" to GroupKeyStabilizer.KIND_ARM,
      "LOOP" to GroupKeyStabilizer.KIND_LOOP,
      "MOVABLE" to GroupKeyStabilizer.KIND_MOVABLE,
      "LAMBDA" to GroupKeyStabilizer.KIND_LAMBDA,
      "INLINE" to GroupKeyStabilizer.KIND_INLINE,
      "INLINE_UNSHARED" to GroupKeyStabilizer.KIND_INLINE_UNSHARED,
      "CALL" to GroupKeyStabilizer.KIND_CALL,
      "WIDTH" to GroupKeyStabilizer.ANCHOR_WIDTH,
    )
    // The whole set, so a kind added on one side only is a failure here rather than an unresolved anchor on a device.
    assertEquals(stabilizer, producer)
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
    const val PRODUCER_PATH =
      "interpreter-compiler-pre/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/pre/" +
        "OpStreamProducer.kt"
  }
}
