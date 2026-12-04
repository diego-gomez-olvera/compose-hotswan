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
package com.skydoves.compose.hotswan.timeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Snapshot tab must not publish a compile time nobody measured.
 *
 * Every live producer passes `compileTimeMs = 0L` (in `HotSwanService`, `HttpBridgeServer` and
 * `SnapshotManager`), and the only "non-zero" path merely reads back the persisted zero, so showing
 * the term would render `Compile: 0ms` on every snapshot: a fabricated statistic, worse than an
 * absent one because it looks measured. The term is hidden rather than given an invented value.
 */
class SnapshotStatsLabelTest {

  @Test
  fun `an unmeasured compile time is omitted, not printed as zero`() {
    val line = statsLabelText(classCount = 3, compileTimeMs = 0L, fileNames = "Screen.kt")
    assertFalse("a hard-coded zero must never reach the user: $line", line.contains("Compile:"))
    assertFalse(line, line.contains("0ms"))
    assertEquals("3 class(es) | Changed: Screen.kt", line)
  }

  @Test
  fun `a measured compile time IS shown — omitting unmeasured ones must not disable the field`() {
    val line = statsLabelText(classCount = 1, compileTimeMs = 412L, fileNames = "A.kt")
    assertTrue("a real measurement must still render: $line", line.contains("Compile: 412ms"))
    assertEquals("1 class(es) | Compile: 412ms | Changed: A.kt", line)
  }

  @Test
  fun `a negative or absurd value is treated as unmeasured rather than shown`() {
    assertFalse(statsLabelText(1, -1L, "A.kt").contains("Compile:"))
  }
}
