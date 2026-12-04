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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The producer half of the exclude-patterns wire format. The decoder is gated in
 * `:interpreter-compiler`'s `ExcludePatternsWireTest`; this pins that the Gradle plugin actually emits
 * the format that decoder reads, because a correct decoder behind a comma-joining encoder still breaks
 * every multi-pattern exclude.
 */
class ExcludePatternsEmissionTest {

  @Test fun `the exclude option is emitted through the shared wire encoder, never comma-joined`() {
    val body = emissionSite()
    assertTrue(
      "exclude must use the same encoder the compiler side decodes: $body",
      body.contains("IosDeltaEntry.encodeOptionValue(extension.excludePatterns.get())"),
    )
    assertFalse(
      "a comma-joined value is split by the Kotlin CLI itself, so exclude accepts one pattern: $body",
      body.contains("excludePatterns.get().joinToString(\",\")"),
    )
  }

  @Test fun `the encoder never emits a comma, whatever the patterns contain`() {
    for (patterns in listOf(
      listOf("a.**"),
      listOf("a.**", "b.**"),
      listOf("a.**", "b.**", "c.*"),
      listOf("has,comma", "has%percent"),
    )) {
      val encoded = IosDeltaEntry.encodeOptionValue(patterns)
      assertFalse("`$patterns` encoded to `$encoded`, which the CLI will split", encoded.contains(','))
      assertTrue("round trip lost a pattern", IosDeltaEntry.decodeOptionValue(encoded) == patterns)
    }
  }

  /** The `SubpluginOption` block for `OPTION_EXCLUDE_PATTERNS`, read off disk. */
  private fun emissionSite(): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (prefix in listOf("src/main/kotlin", "interpreter-compiler-gradle/src/main/kotlin")) {
        val f = File(dir, "$prefix/com/skydoves/compose/hotswan/interpreter/compiler/gradle/InterpreterCompilerGradlePlugin.kt")
        if (f.isFile) {
          val src = f.readText()
          val at = src.indexOf("key = OPTION_EXCLUDE_PATTERNS")
          assertTrue("the exclude emission must still exist", at > 0)
          return src.substring(at, minOf(at + 400, src.length))
        }
      }
      dir = dir.parentFile
    }
    throw AssertionError("InterpreterCompilerGradlePlugin.kt not found")
  }
}
