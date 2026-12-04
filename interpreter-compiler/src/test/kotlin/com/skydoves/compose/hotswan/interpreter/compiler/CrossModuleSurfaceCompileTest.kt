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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The surface, taken from a real compile rather than from a hand-written map.
 *
 * `CrossModuleSurfaceTest` pins the comparison rule; these pin the thing being compared. Two
 * properties have to hold or the gate is useless in opposite ways:
 *
 *  - it must notice a changed inline body or const value, or a module-local push ships a stale
 *    downstream module behind a green;
 *  - it must be stable across two compiles of identical source, or the verdict is permanently
 *    "downstream affected" and the fast path never runs at all.
 */
class CrossModuleSurfaceCompileTest {

  @get:Rule val tmp = TemporaryFolder()

  private val stub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      fun literalInt(key: String, default: Int): Int = default
      fun literalLong(key: String, default: Long): Long = default
      fun literalString(key: String, default: String): String = default
      fun literalFloat(key: String, default: Float): Float = default
      fun literalDouble(key: String, default: Double): Double = default
      fun literalBoolean(key: String, default: Boolean): Boolean = default
      fun literalChar(key: String, default: Char): Char = default
    }
  """.trimIndent()

  private fun corpus(inlineBody: String, constValue: String, extra: String = "") = """
    package probe
    import androidx.compose.runtime.Composable

    inline fun twice(n: Int): Int = $inlineBody
    const val LIMIT: Int = $constValue
    fun plain(n: Int): Int = n + 1
    $extra

    @Composable fun Screen() { sink(twice(2)); sink(LIMIT); sink(plain(3)) }
    fun sink(v: Any?) { }
  """.trimIndent()

  private fun surfaceOf(source: String, tag: String): Map<String, String> {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(tag),
      moduleName = tag,
      sources = mapOf("Interpreter.kt" to stub, "Probe.kt" to source),
      hotswanPluginOptions = listOf("literalPatching=true"),
      jvmTarget = "11",
    )
    assertTrue("the corpus must compile: ${r.errors}", r.exitOk)
    var dir: File? = r.classesDir.absoluteFile
    while (dir != null && dir.name != "build") dir = dir.parentFile
    val file = File(dir ?: r.classesDir, CrossModuleSurface.RELATIVE_PATH)
    assertTrue("no surface was written at ${file.path}", file.isFile)
    return CrossModuleSurface.parse(file.readText())
      ?: error("the surface this compile wrote is unreadable: ${file.readText().take(200)}")
  }

  @Test fun `the surface names exactly what can travel downstream`() {
    val s = surfaceOf(corpus("n * 2", "10"), "base")
    assertTrue("an inline function must be on the surface: $s", s.keys.any { it.endsWith("twice") })
    assertTrue("a const val must be on the surface: $s", s.keys.any { it.endsWith("LIMIT") })
    assertTrue("a PLAIN function must not be — it is never copied into a caller: $s", s.keys.none { it.endsWith("plain") })
  }

  @Test fun `a second compile of the same source produces the same surface`() {
    // If this ever fails the gate degrades to "always slow": safe, and useless. It is the reason the
    // hash is taken over the IR dump and not over anything carrying identities.
    assertEquals(surfaceOf(corpus("n * 2", "10"), "a"), surfaceOf(corpus("n * 2", "10"), "b"))
  }

  @Test fun `THE_POINT a changed inline body moves the surface`() {
    val before = surfaceOf(corpus("n * 2", "10"), "before")
    val after = surfaceOf(corpus("n * 2 + 0", "10"), "after")
    assertNotEquals(before, after)
    assertEquals(CrossModuleSurface.Verdict.DOWNSTREAM_AFFECTED, CrossModuleSurface.verdict(before, after))
  }

  @Test fun `a changed const value moves the surface`() {
    val before = surfaceOf(corpus("n * 2", "10"), "cbefore")
    val after = surfaceOf(corpus("n * 2", "11"), "cafter")
    assertEquals(CrossModuleSurface.Verdict.DOWNSTREAM_AFFECTED, CrossModuleSurface.verdict(before, after))
  }

  @Test fun `editing a PLAIN function body leaves the surface alone`() {
    // The case the whole feature exists for: an ordinary edit, which cannot be inlined anywhere, so a
    // module-local push is safe and the reload may skip the downstream rebuild.
    val before = surfaceOf(corpus("n * 2", "10"), "pbefore")
    val after = surfaceOf(corpus("n * 2", "10").replace("fun plain(n: Int): Int = n + 1", "fun plain(n: Int): Int = n + 2"), "pafter")
    assertEquals(CrossModuleSurface.Verdict.MODULE_LOCAL_SAFE, CrossModuleSurface.verdict(before, after))
  }

  @Test fun `adding a new inline function is additive and stays safe`() {
    val before = surfaceOf(corpus("n * 2", "10"), "abefore")
    val after = surfaceOf(corpus("n * 2", "10", extra = "inline fun thrice(n: Int): Int = n * 3"), "aafter")
    assertEquals(CrossModuleSurface.Verdict.MODULE_LOCAL_SAFE, CrossModuleSurface.verdict(before, after))
    assertTrue("the new declaration should be recorded: $after", after.keys.any { it.endsWith("thrice") })
  }
}
