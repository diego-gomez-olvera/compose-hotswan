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

/** The index line format `PackageInterpAssetsTask` writes, read back the way the device reads it. */
class InstalledDigestIndexTest {

  private val a = "0123456789abcdef".repeat(4)
  private val b = "fedcba9876543210".repeat(4)

  @Test
  fun `every well-formed line is read, across files into one map`() {
    val out = HashMap<String, String>()
    InstalledDigestIndex.parseInto("org/app/AppGraph $a\norg/app/generated/Res\$string $b", out)
    InstalledDigestIndex.parseInto("org/lib/Theme $a\n", out)
    assertEquals(
      mapOf("org/app/AppGraph" to a, "org/app/generated/Res\$string" to b, "org/lib/Theme" to a),
      out,
    )
  }

  @Test
  fun `a line of any other shape is skipped rather than guessed at`() {
    val out = HashMap<String, String>()
    InstalledDigestIndex.parseInto(
      listOf(
        "",
        "org/app/NoDigest",
        " $a",
        "org/app/Short abc",
        "org/app/Long ${a}0",
        "org/app/Kept $a",
      ).joinToString("\n"),
      out,
    )
    assertEquals(mapOf("org/app/Kept" to a), out)
  }
}
