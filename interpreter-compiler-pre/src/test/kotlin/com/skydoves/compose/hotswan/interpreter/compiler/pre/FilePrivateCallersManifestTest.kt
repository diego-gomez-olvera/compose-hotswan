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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Every file-private row names the rows that reference it, and no other row carries the field. The gate admits
 * an added or removed private declaration only through this list, so a reference it misses is a silent stale (an
 * unchanged caller whose call moved), and a reference filed under the wrong row admits on a row the push never carried.
 *
 * The oracle is written by hand from the fixture's source, one entry per reference shape: a composable call, a lambda
 * inside another call, a member composable (its own row) and a plain member (its class's row), a default argument, a
 * property initializer, a string template, a function and a property reference, a declaration nothing references.
 * Compared as a whole map, so a shape that stops being recorded, or a public row that starts carrying callers, turns it
 * red.
 */
class FilePrivateCallersManifestTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val screen = """
    package demo

    import androidx.compose.runtime.Composable

    @Composable fun Leaf(text: String) { }

    private val Tint = 7
    private val Derived = Tint + 1
    private val Unread = 3
    @Composable private fun Badge(text: String) { Leaf(text) }
    private fun helper(): Int = Tint
    @Composable private fun WithDefault(n: Int = helper()) { Leaf("d${'$'}n") }
    private val ref = ::helper
    private val refTint = ::Tint

    @Composable fun Host(s: String) { Badge(s); Leaf("t${'$'}Tint") }
    @Composable fun Wrapper(content: @Composable () -> Unit) { content() }
    @Composable fun LambdaHost() { Wrapper { Badge("in") } }
    @Composable fun DefaultHost() { WithDefault() }

    class Panel {
      @Composable fun Content() { Badge("m") }
      fun plain(): Int = helper()
    }

    val publicVal = 1
    @Composable fun Pub() { Leaf("p") }
  """

  @Test
  fun `each file-private declaration lists the rows that reference it`() {
    val workDir = tmp.newFolder("callers")
    val r = RealComposePreK2Compiler.compile(
      workDir = workDir,
      moduleName = "pre-callers",
      sources = mapOf("Screen.kt" to screen),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val manifest = r.opStreamManifest.readText()
    val rows = Regex("""\{"key": "([^"]+)"[^\n]*""").findAll(manifest).associate { m ->
      val callers = Regex(""""callers": \[([^\]]*)\]""").find(m.value)?.groupValues?.get(1)
        ?.let { list -> Regex(""""([^"]+)"""").findAll(list).map { it.groupValues[1] }.toList() }
      m.groupValues[1] to callers
    }
    assertTrue("the fixture's rows were read (a regex that matches nothing proves nothing): ${rows.keys}", rows.size >= 12)
    val expected = mapOf(
      "demo.Tint" to listOf("demo.Derived", "demo.Host(kotlin.String)", "demo.helper()", "demo.refTint"),
      "demo.Derived" to emptyList(),
      "demo.Unread" to emptyList(),
      "demo.Badge(kotlin.String)" to listOf("demo.Host(kotlin.String)", "demo.LambdaHost()", "demo.Panel.Content()"),
      "demo.helper()" to listOf("demo.Panel", "demo.WithDefault(kotlin.Int)", "demo.ref"),
      "demo.WithDefault(kotlin.Int)" to listOf("demo.DefaultHost()"),
      "demo.ref" to emptyList(),
      "demo.refTint" to emptyList(),
    )
    assertEquals(expected, rows.filterValues { it != null })
  }
}
