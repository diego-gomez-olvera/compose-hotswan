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

import org.junit.Assert.assertEquals
import org.junit.Test

/** How a file's unit streams are held against the module compile's: by key, through the funKey. */
class IosResidentParityTest {

  private val a = "/m/src/A.kt"

  private fun row(key: String, covered: Boolean, fp: String = "f") =
    ManifestText.Row(key, a, "{\"key\": \"$key\", \"fp\": \"$fp\", \"covered\": $covered, \"source\": \"$a\"}", covered)

  private fun stream(key: String, ops: String) = ManifestText.Composable(declKeyToFunKey(key), "{\"funKey\": ${declKeyToFunKey(key)}, \"ops\": $ops}")

  @Test fun `each key is identical, different, or covered on one side only`() {
    val keys = listOf("p.Same()", "p.Moved()", "p.UnitOnly()", "p.ModuleOnly()", "p.Neither()", "p.FpMoved()")
    val moduleRows = listOf(
      row(keys[0], true),
      row(keys[1], true),
      row(keys[2], false),
      row(keys[3], true),
      row(keys[4], false),
      row(keys[5], false, fp = "a"),
    )
    val moduleStreams = listOf(stream(keys[0], "[1, 2]"), stream(keys[1], "[1, 2]"), stream(keys[3], "[9]")).associate { it.funKey to it.text }
    val unit = ManifestText(
      4,
      null,
      listOf(stream(keys[0], "[1, 2]"), stream(keys[1], "[1, 3]"), stream(keys[2], "[5]")),
      listOf(
        row(keys[0], true),
        row(keys[1], true),
        row(keys[2], true),
        row(keys[3], false),
        row(keys[4], false),
        row(keys[5], false, fp = "b"),
        row("p.Added()", false),
      ),
    )
    val result = IosResidentParity.compare(a, moduleRows, moduleStreams, unit)
    assertEquals(listOf("p.Same()"), result.identical)
    assertEquals(listOf("p.Moved()"), result.differ)
    assertEquals(listOf("p.UnitOnly()"), result.unitOnly)
    assertEquals(listOf("p.ModuleOnly()"), result.moduleOnly)
    // Rows are held whole: the covered flag of the one-sided keys, an `fp` alone, and a key only one side declares.
    assertEquals(3, result.rowsIdentical)
    assertEquals(listOf("p.UnitOnly()", "p.ModuleOnly()", "p.FpMoved()", "p.Added()"), result.rowsDiffer)
    assertEquals(
      "file\terror\tidentical\tdiffer\tunit_only\tmodule_only\trows_identical\trows_differ\tkeys_that_differ\n" +
        "A.kt\t-\t1\t1\t1\t1\t3\t4\tp.Moved() +p.UnitOnly() -p.ModuleOnly() ~p.UnitOnly() ~p.ModuleOnly() ~p.FpMoved() ~p.Added()\n",
      IosResidentParity.render(listOf(result)),
    )
  }
}
