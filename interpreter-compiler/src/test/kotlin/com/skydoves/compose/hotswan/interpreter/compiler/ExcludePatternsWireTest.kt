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
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * `exclude(...)` must carry more than one pattern across the compiler-plugin option seam.
 *
 * The Kotlin CLI comma-splits the raw `-P plugin:<id>:<key>=…` value before any `processOption` runs,
 * because `pluginOptions` inherits `@Argument(delimiter = ",")`. A comma-joined value would arrive as two
 * fragments, the second matching no `plugin:<id>:<key>=<value>`, and the compile would die with
 * `wrong plugin option format`. A single pattern has no comma, so a single-pattern test cannot catch this.
 *
 * Compile-level tests cannot catch it either: `InProcessKotlinCompiler` hands
 * `excludePatterns: List<String>` straight to `InterpreterIrGenerationExtension`, bypassing the
 * encode/decode seam. This file tests the seam itself.
 */
class ExcludePatternsWireTest {

  @Test fun `TWO patterns survive, which is the case the product could not do`() {
    assertEquals(
      listOf("com.example.a.**", "com.example.b.**", "com.example.c.*"),
      InterpreterCommandLineProcessor.parseOptionListValue(
        "com.example.a.**;com.example.b.**;com.example.c.*",
      ),
    )
  }

  @Test fun `THE PROPERTY the CLI cares about — an encoded value carries no comma`() {
    // This is the assertion a comma-joined encoding fails, and the one the round trip alone cannot
    // make: a symmetric-but-wrong codec round-trips perfectly and still gets shredded by the CLI.
    val encoded = listOf("a.**", "b.**", "c,d").joinToString(";") {
      it.replace("%", "%25").replace(",", "%2C")
    }
    assertFalse("a comma here is split by the Kotlin CLI itself: $encoded", encoded.contains(','))
    assertEquals(listOf("a.**", "b.**", "c,d"), InterpreterCommandLineProcessor.parseOptionListValue(encoded))
  }

  @Test fun `a pattern containing a literal percent or comma round-trips`() {
    assertEquals(
      listOf("a%b", "c,d", "%2C"),
      InterpreterCommandLineProcessor.parseOptionListValue("a%25b;c%2Cd;%252C"),
    )
  }

  @Test fun `blank entries are dropped and duplicates collapse, and order is preserved`() {
    assertEquals(
      listOf("b.**", "a.**"),
      InterpreterCommandLineProcessor.parseOptionListValue(" ;b.**; a.** ;b.**;"),
    )
  }

  @Test fun `an empty option value yields no patterns, so nothing is excluded`() {
    assertEquals(emptyList<String>(), InterpreterCommandLineProcessor.parseOptionListValue(""))
  }

  @Test fun `the delta decoder and the list decoder are ONE algorithm, not two copies`() {
    // Both options must share one wire format. If these ever disagree, one of the two options is silently
    // shredding values.
    for (raw in listOf("", "a", "a;b", "a%2Cb;c", " a ; ; b ", "%252C;x")) {
      assertEquals(
        "delta and list decoders disagree on <$raw>",
        InterpreterCommandLineProcessor.parseDeltaInstallDecls(raw),
        InterpreterCommandLineProcessor.parseOptionListValue(raw),
      )
    }
  }
}
