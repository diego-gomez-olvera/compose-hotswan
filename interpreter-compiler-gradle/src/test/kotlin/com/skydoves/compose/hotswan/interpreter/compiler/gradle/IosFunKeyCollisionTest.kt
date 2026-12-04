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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **The `funKey` collision fixture, and the guard it justified.**
 *
 * `funKey` is `String.hashCode()` over `"<fqName>(<paramTypes>)"`, 32 bits, and every device-side map is
 * keyed by it. `buildOpStreamReloadRequest` keys its request map by `Int`, last-wins, so two different
 * declarations that hash alike would silently share one body. [crossManifestDuplicateKeys] compares the
 * strings, so it cannot see two different strings that hash alike.
 *
 * The fixture uses a real collision rather than a stubbed hash, because a stub would prove nothing about
 * the product's key function: `"Aa"` and `"BB"` have equal `hashCode()`, and the equality survives any
 * surrounding text, so `demo.ScreenAa(kotlin.String)` and `demo.ScreenBB(kotlin.String)`, both legal
 * composable declarations, collide.
 */
class IosFunKeyCollisionTest {

  @Test
  fun `the collision is real, and it is between two legal composable declarations`() {
    assertNotEquals("the fixture must be two DIFFERENT declarations", SCREEN_AA, SCREEN_BB)
    assertEquals(
      "…whose funKeys are identical — if this ever stops holding the fixture is stubbed, not real",
      declKeyToFunKey(SCREEN_AA),
      declKeyToFunKey(SCREEN_BB),
    )
    assertEquals("and the value is stable, so the message in the refusal is quotable", 1632061948, declKeyToFunKey(SCREEN_AA))
  }

  @Test
  fun `the existing string guard cannot see it — which is why a second guard exists`() {
    // Not a criticism of that guard: it answers "did two modules declare the same key", and the answer
    // here is honestly no. The point is that its `no` is not the same as "this push is unambiguous".
    assertTrue(
      "two DIFFERENT strings are not a string duplicate, at any distance",
      crossManifestDuplicateKeys(listOf(listOf(declOf(SCREEN_AA)), listOf(declOf(SCREEN_BB)))).isEmpty(),
    )
  }

  @Test
  fun `a collision across two modules is caught and both declarations are named`() {
    val found = crossManifestFunKeyCollisions(listOf(listOf(declOf(SCREEN_AA)), listOf(declOf(SCREEN_BB))))
    assertEquals("exactly one colliding group", 1, found.size)
    assertEquals(
      "both sides must be named — a refusal that names one of them tells the user to look at the " +
        "innocent declaration",
      listOf(SCREEN_AA, SCREEN_BB),
      found.first(),
    )
  }

  @Test
  fun `a collision INSIDE one module is caught too, unlike the string guard`() {
    // The string guard deliberately ignores intra-manifest duplicates: they are the same declaration seen
    // twice and last-wins is harmless. That reasoning is about identical strings; two different strings
    // colliding inside one module is exactly as fatal.
    val found = crossManifestFunKeyCollisions(listOf(listOf(declOf(SCREEN_AA), declOf(SCREEN_BB))))
    assertEquals(listOf(listOf(SCREEN_AA, SCREEN_BB)), found)
  }

  @Test
  fun `an ordinary manifest set reports nothing`() {
    // The guard runs on every reload, so a false positive would ground the fast path for everyone.
    val ordinary = listOf(
      listOf(declOf("demo.Home()"), declOf("demo.Detail(kotlin.Int)")),
      listOf(declOf("ui.Chart(kotlin.String)"), declOf("ui.Legend()")),
    )
    assertTrue(crossManifestFunKeyCollisions(ordinary).isEmpty())
  }

  @Test
  fun `the same declaration in two manifests is a STRING duplicate, not a collision`() {
    // It must be reported by the string guard and not by this one, or the two refusals would race and the
    // user would be told the wrong thing about a case that already had a correct message.
    val same = listOf(listOf(declOf(SCREEN_AA)), listOf(declOf(SCREEN_AA)))
    assertEquals(listOf(SCREEN_AA), crossManifestDuplicateKeys(same))
    assertTrue(
      "one distinct key cannot collide with itself, so this guard must stay silent here",
      crossManifestFunKeyCollisions(same).isEmpty(),
    )
  }

  @Test
  fun `WITHOUT the guard, the two bodies collapse into one — the case the guard exists for`() {
    // The reason the guard exists, demonstrated on the real encoder. Two manifests, two different
    // composables, one funKey: `buildOpStreamReloadRequest` keys its map by `Int` and the last manifest
    // that declares a funKey wins. So one composable is handed the other's body and nothing reports it:
    // there is no second key for a mismatch to show up under.
    val request = buildOpStreamReloadRequest(
      listOf(manifestFor(SCREEN_AA, op = 1), manifestFor(SCREEN_BB, op = 9)),
      buildId = "b",
      pluginVersion = "v",
    )
    assertNotNull("both manifests are well-formed and must produce a request", request)
    assertEquals(
      "TWO declarations went in and ONE stream came out — that is the wrong-body install the guard " +
        "prevents, with no diagnostic anywhere because the map has no room for the second",
      1,
      request!!.streams.size,
    )
    assertEquals(
      "…and it is the LAST one, so the FIRST composable would render the second's body",
      9,
      request.streams.values.first().ops.single(),
    )
  }

  @Test
  fun `the push path actually consults the guard, next to the string one`() {
    // The predicate being correct is worth nothing if nobody calls it, and the tests above cannot see
    // the call site. Pinned against the source for the same reason `IosDynamicCacheWiringTest` does it:
    // this is a wiring fact, and the module's own compiled output is what makes the scan re-run.
    val code = taskSource()
    val at = code.indexOf("val ambiguous = crossManifestDuplicateKeys(declsPerManifest)")
    assertTrue("the string guard's call site was not found", at > 0)
    val block = code.substring(at, minOf(code.length, at + 1200))
    assertTrue(
      "the funKey guard must be consulted on the same path — a collision reaching the encoder is a " +
        "silent wrong-body install:\n$block",
      block.contains("crossManifestFunKeyCollisions(declsPerManifest)"),
    )
    assertTrue(
      "…and it must REFUSE, not merely log: the fast path cannot tell the two apart:\n$block",
      Regex("""crossManifestFunKeyCollisions[\s\S]{0,400}NotApplicable""").containsMatchIn(block),
    )
  }

  private fun taskSource(): String {
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    var f: java.io.File? = null
    while (dir != null && f == null) {
      f = java.io.File(dir, TASK_REL).takeIf { it.isFile }
        ?: java.io.File(dir, "interpreter-compiler-gradle/" + TASK_REL).takeIf { it.isFile }
      dir = dir.parentFile
    }
    assertTrue("the task source must be readable for the wiring pin", f != null)
    return f!!.readText()
  }

  /** One covered composable whose single op is [op], so the surviving stream is identifiable. */
  private fun manifestFor(key: String, op: Int): String =
    """
    {
      "schemaVersion": 2,
      "count": 1,
      "composables": [{"funKey": ${declKeyToFunKey(key)}, "valueParamCount": 0,
        "ops": [$op], "consts": []}],
      "reloadableDecls": [{"key": "$key", "fp": "new", "covered": true, "sigFp": "s"}]
    }
    """.trimIndent()

  private fun declOf(key: String) = ReloadableDecl(key = key, fp = "fp", covered = true, sigFp = "s")

  private companion object {
    // The classic `Aa`/`BB` pair, embedded in real declaration strings.
    const val SCREEN_AA: String = "demo.ScreenAa(kotlin.String)"
    const val SCREEN_BB: String = "demo.ScreenBB(kotlin.String)"
    const val TASK_REL: String =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadIosTask.kt"
  }
}
