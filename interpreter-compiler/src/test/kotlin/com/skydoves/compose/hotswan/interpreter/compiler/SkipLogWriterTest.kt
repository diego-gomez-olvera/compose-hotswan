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

/** `skipped-patterns.json` schema + escaping + path-anchoring unit coverage. */
class SkipLogWriterTest {

  @Test fun `empty render is a valid count-0 object`() {
    val json = SkipLogWriter.render(emptyList())
    assertEquals(
      """
      {
        "schemaVersion": 1,
        "count": 0,
        "skipped": []
      }
      """.trimIndent(),
      json,
    )
  }

  @Test fun `record render is self-describing and escapes control characters`() {
    val rec = SkipRecord(
      fqClassName = "com.x.Weird\"Name",
      reasonCode = SkipReasonCode.EXTENSION_EXCEPTION,
      detail = "line1\nline2\ttabbed \\ backslash \" quote",
      sourceFile = "src/Weird.kt",
      superClass = null,
      stage = "extension",
      exceptionClass = "java.lang.AssertionError",
    )
    val json = SkipLogWriter.render(listOf(rec))
    // Header + count present.
    assertTrue(json.contains("\"schemaVersion\": 1"))
    assertTrue(json.contains("\"count\": 1"))
    // All fields present with stable keys.
    for (key in listOf(
      "fqClassName",
      "reasonCode",
      "detail",
      "sourceFile",
      "superClass",
      "stage",
      "exceptionClass",
    )) {
      assertTrue("missing key $key", json.contains("\"$key\":"))
    }
    // Escaping: embedded quote/newline/tab/backslash are JSON-escaped (no raw control chars).
    assertTrue(json.contains("\\\"Name"))
    assertTrue(json.contains("line1\\nline2\\ttabbed \\\\ backslash \\\" quote"))
    assertTrue("raw newline must not leak into a JSON string value", !rec.detail.let { json.contains("line1\nline2") })
    // null fields render as the JSON literal null (not quoted).
    assertTrue(json.contains("\"superClass\": null"))
    assertTrue(json.contains("\"exceptionClass\": \"java.lang.AssertionError\""))
  }

  @Test fun `outputFileFor anchors under the nearest build ancestor`() {
    val out = File("/proj/mod/build/tmp/kotlin-classes/debug")
    val resolved = SkipLogWriter.outputFileFor(out)
    assertEquals(
      File("/proj/mod/build/${SkipLogWriter.RELATIVE_PATH}").absolutePath,
      resolved.absolutePath,
    )
  }

  @Test fun `outputFileFor falls back under the output dir when no build ancestor`() {
    val out = File("/tmp/standalone/classes")
    val resolved = SkipLogWriter.outputFileFor(out)
    assertEquals(
      File("/tmp/standalone/classes/${SkipLogWriter.RELATIVE_PATH}").absolutePath,
      resolved.absolutePath,
    )
  }
}
