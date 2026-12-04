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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A declaration left native (`SKIPPED`) must not fail a build that sets `allWarningsAsErrors`.
 *
 * Every skip leaves the declaration working and only its later edits need a full build, so it is a
 * limitation of the user's (valid) code, not a broken setup. kotlinc's `-Werror` counts `WARNING` and
 * `STRONG_WARNING` alike, so any warning here failed every module with a generic function
 * (#27). The records stay visible at `INFO`, in `skipped-patterns.json` and in the IDE's refusal manifest.
 *
 * Runs the real CLI compiler ([K2PluginCompiler]), the only harness whose `GroupingMessageCollector`
 * applies `-Werror`; the first test proves that it does.
 */
class SkipSeverityUnderWerrorTest {

  @get:Rule val tmp = TemporaryFolder()

  private val interpreterStub = "Interpreter.kt" to """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """

  private fun compile(dir: String, source: String): K2PluginCompiler.Result =
    K2PluginCompiler.compile(
      workDir = tmp.newFolder(dir),
      moduleName = "werror",
      sources = mapOf(interpreterStub, "Demo.kt" to source),
      pluginOptions = listOf("dispatchRewriteEnabled=true"),
      allWarningsAsErrors = true,
    )

  @Test
  fun `control - an ordinary Kotlin warning does fail this harness under -Werror`() {
    val r = compile(
      "control",
      """
      package demo
      @Deprecated("old") fun old(): Int = 1
      fun use(): Int = old()
      """,
    )
    assertFalse("a deprecation warning must fail the compile under -Werror: ${r.messages}", r.exitOk)
    assertTrue(
      "the failure must be kotlinc's -Werror verdict: ${r.messages}",
      r.messages.any { "warnings found and -Werror specified" in it },
    )
  }

  @Test
  fun `generic declarations are skipped without failing a -Werror build`() {
    val r = compile(
      "generic",
      """
      package demo
      fun <T> identity(value: T): T = value
      class NetworkInterceptor {
        fun <D> intercept(data: D): D = data
        fun plain(n: Int): Int = n + 1
      }
      """,
    )
    assertTrue("a skipped declaration must not fail a -Werror build: ${r.messages}", r.exitOk)

    // Non-vacuity: both declarations were really skipped, and the record is still reported.
    val skipped = r.messages.filter { "[HotSwan v2] SKIPPED" in it && "GENERIC_DECLARATION" in it }
    assertEquals(
      "both generic declarations are still reported: ${r.messages}",
      listOf("demo.DemoKt.identity", "demo.NetworkInterceptor.intercept"),
      skipped.map { it.substringAfter("SKIPPED ").substringBefore(" (") }.sorted(),
    )
    assertTrue("reported at INFO: $skipped", skipped.all { it.startsWith("INFO: ") })

    val warnings = r.messages.filter { "HotSwan" in it && (it.startsWith("WARNING") || it.startsWith("STRONG_WARNING")) }
    assertEquals("a healthy module emits no HotSwan warning", emptyList<String>(), warnings)
  }
}
