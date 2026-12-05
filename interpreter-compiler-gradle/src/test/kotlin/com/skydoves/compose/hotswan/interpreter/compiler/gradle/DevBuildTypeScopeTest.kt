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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.buildTypeOfCompilation
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.compilationBuildTypeVerdict
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.shouldFloorMinSdk
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.shouldInstrumentPlatform
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.shouldWireVariant
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **One decision for "does HotSwan land in this Android variant".** Instrumentation (`isApplicable`), the variant
 * wiring (`transform<V>HotswanClasses` / `package<V>InterpAssets`) and the minSdk floor once used three rules: a name
 * containing `debug`, the build type's `debuggable` flag, and `debugImplementation` for the runtime. A debuggable
 * `staging` was wired but not instrumented, and `assembleStaging` failed on a missing `rewriteStagingSuspendLambdaShims`.
 * Instrumentation and the wiring gate now share one predicate, the `debug` build type unless made non-debuggable, where
 * the app's own runtime lands. In an application module the minSdk floor keeps its wider rule, every variant that may
 * carry the runtime; in a library module it equals the gate, because a floored library variant raises its consumers'
 * `minSdk`.
 *
 * AGP cannot load in this JVM, so the AGP read ([AndroidVariantWiring.compilationBuildTypeVerdict]) is replaced by a
 * map of build type to `debuggable` flag (`null` for a library build type); everything after it is the production code.
 */
class DevBuildTypeScopeTest {

  private val app = mapOf("debug" to true, "release" to false, "staging" to true, "benchmark" to false)
  private val library = mapOf<String, Boolean?>("debug" to null, "release" to null, "tv" to null)

  private fun verdict(compilationName: String, buildTypes: Map<String, Boolean?>): Boolean? =
    compilationBuildTypeVerdict(compilationName, buildTypes.keys) { buildTypes[it] }

  private fun instruments(
    compilationName: String,
    buildTypes: Map<String, Boolean?>,
    debugOnly: Boolean = true,
    profileable: Boolean = false,
  ): Boolean = shouldInstrumentPlatform(
    platformType = KotlinPlatformType.androidJvm,
    compilationName = compilationName.lowercase(),
    targetName = "android",
    debugOnly = debugOnly,
    instrumentsDesktop = true,
    hasKmpAndroidLibraryPlugin = false,
    onlyDebugWorkRequested = true,
    profileableBuild = profileable,
    buildTypeVerdict = verdict(compilationName, buildTypes),
  )

  private class Row(val compilation: String, val buildTypes: Map<String, Boolean?>, val buildType: String?, val instrumented: Boolean)

  private val rows = listOf(
    Row("debug", app, "debug", true),
    Row("freeDebug", app, "debug", true),
    // A flavor whose name holds "test" (`latest`): matched anywhere, it read as a test compilation and was skipped
    // while the wiring gate still wired it, so `assembleLatestDebug` failed on a missing task.
    Row("latestDebug", app, "debug", true),
    Row("staging", app, "staging", false),
    Row("benchmark", app, "benchmark", false),
    Row("release", app, "release", false),
    // A flavor named `debugServer` on `release`: the old name rule instrumented it, a release-built variant.
    Row("debugServerRelease", app, "release", false),
    // `debug { isDebuggable = false }`: no debuggable process, so no runtime start.
    Row("debug", app + ("debug" to false), "debug", false),
    Row("debug", library, "debug", true),
    Row("tv", library, "tv", false),
    Row("release", library, "release", false),
    // Flavor `de` on build type `bug`: case-kept matching finds `bug`; lowercased, `debug` would match.
    Row("deBug", app + ("bug" to true), "bug", false),
    // The longest match wins: `superDebug` is its own build type, not `debug` behind a flavor.
    Row("freeSuperDebug", app + ("superDebug" to true), "superDebug", false),
    // Unresolvable names fall back to the old name rule.
    Row("main", app, null, false),
    Row("hotDebugish", app, null, true),
  )

  @Test
  fun `instrumentation truth table on resolved build types`() {
    val mismatches = rows.filter { instruments(it.compilation, it.buildTypes) != it.instrumented }
      .map { "${it.compilation} ${it.buildTypes} expected instrumented=${it.instrumented}" }
    assertEquals(emptyList<String>(), mismatches)
  }

  @Test
  fun `the resolver finds each row's build type`() {
    val mismatches = rows.filter { buildTypeOfCompilation(it.compilation, it.buildTypes.keys) != it.buildType }
      .map { "${it.compilation} ${it.buildTypes.keys} expected ${it.buildType}" }
    assertEquals(emptyList<String>(), mismatches)
  }

  /**
   * Every resolved row is wired exactly where it is instrumented, the invariant this fix restores. In an application
   * module (a known flag) every wired variant is floored, and the floor is wider on purpose (a variant may carry the
   * runtime without being instrumented, through a library's `debug` variant taken by `matchingFallbacks`); `staging` is
   * the witness that it still is. In a library module (no flag read) the floor equals the gate.
   */
  @Test
  fun `the wiring gate agrees with instrumentation and the minSdk floor contains it`() {
    val resolved = rows.filter { it.buildType != null }
    assertEquals(13, resolved.size)
    assertEquals(3, resolved.count { it.buildTypes.getValue(it.buildType!!) == null })
    val flooredOnly = mutableListOf<String>()
    for (row in resolved) {
      val buildType = row.buildType!!
      val isDebuggable = row.buildTypes.getValue(buildType)
      val wired = shouldWireVariant(buildType, isDebuggable, agnosticLibraryInstrumented = false)
      val floored = shouldFloorMinSdk(buildType, isDebuggable, agnosticLibraryInstrumented = false)
      assertEquals("gate vs instrumentation: ${row.compilation} ${row.buildTypes}", wired, instruments(row.compilation, row.buildTypes))
      if (isDebuggable == null) {
        assertEquals("library floor vs gate: ${row.compilation} ${row.buildTypes}", wired, floored)
      } else {
        assertTrue("wired but not floored: ${row.compilation} ${row.buildTypes}", !wired || floored)
        if (floored && !wired) flooredOnly += row.compilation
      }
    }
    assertTrue("staging must stay floored though not wired: $flooredOnly", "staging" in flooredOnly)
  }

  /**
   * AGP cannot load in this JVM, so the glue that picks each predicate is pinned as text: the wiring gate asks
   * [shouldWireVariant] (reusing the floor here was the defect), the floor asks [shouldFloorMinSdk], `isApplicable`
   * passes the resolved build type verdict, and the flag is read only in an application module (AGP's library build
   * type answers `isDebuggable` too, with the library's own value).
   */
  @Test
  fun `the AGP glue asks each predicate at its site`() {
    val wiring = mainSource("AndroidVariantWiring.kt")
    assertTrue(
      wiring.contains(
        "if (extension.debugOnly.get() && (profileable || !project.shouldWireVariant(variant.buildType, commonExtension))) {",
      ),
    )
    assertTrue(wiring.contains("if (!project.shouldFloorMinSdk(variantBuilder.buildType, commonExtension)) return@beforeVariants"))
    assertEquals(1, Regex("project\\.shouldWireVariant\\(").findAll(wiring).count())
    assertEquals(1, Regex("project\\.shouldFloorMinSdk\\(").findAll(wiring).count())
    assertTrue(wiring.contains("    if (commonExtension !is com.android.build.api.dsl.ApplicationExtension) return null\n"))
    assertEquals(3, Regex("debuggableFlag\\(commonExtension, ").findAll(wiring).count())
    assertTrue(mainSource("InterpreterCompilerGradlePlugin.kt").contains("      buildTypeVerdict = androidBuildTypeVerdict(kotlinCompilation),\n"))
  }

  private fun mainSource(name: String): String {
    val rel = "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/$name"
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, rel).takeIf { it.isFile }?.let { return it.readText() }
      File(dir, "interpreter-compiler-gradle/$rel").takeIf { it.isFile }?.let { return it.readText() }
      dir = dir.parentFile
    }
    throw AssertionError("$name not found from user.dir=${System.getProperty("user.dir")}")
  }

  @Test
  fun `case is kept so flavor a plus build type tv is not a build type atv`() {
    val types = listOf("debug", "release", "tv", "atv")
    assertEquals("tv", buildTypeOfCompilation("aTv", types))
    assertEquals("atv", buildTypeOfCompilation("atv", types))
    assertEquals("tv", buildTypeOfCompilation("tv", types))
    assertEquals(null, buildTypeOfCompilation("aTV", types))
  }

  @Test
  fun `test compilations stay excluded whatever the build type says`() {
    assertFalse(instruments("debugUnitTest", app))
    assertFalse(instruments("debugAndroidTest", app))
    assertFalse(instruments("freeDebugUnitTest", app))
    assertFalse(instruments("latestDebugUnitTest", app))
    assertFalse(instruments("latestDebugAndroidTest", app))
    assertFalse(instruments("debugTestFixtures", app))
    assertFalse("a KMP target's test compilation", instruments("test", app))
    assertFalse("an AGP-KMP library's host tests", instruments("hostTest", app))
    assertFalse("an AGP-KMP library's device tests", instruments("deviceTest", app))
  }

  @Test
  fun `a name with test inside it is a variant, not a test compilation`() {
    assertTrue(instruments("latestDebug", app))
    assertTrue(instruments("contestDebug", app))
    assertTrue("without debugOnly a `latest` release is instrumented like any other", instruments("latestRelease", app, debugOnly = false))
    // A build type whose own name ends in `test` resolves, so it is a variant's compilation, not a test one.
    assertTrue(instruments("betaTest", app + ("betaTest" to true), debugOnly = false))
  }

  @Test
  fun `profileable and debugOnly off keep their meaning`() {
    assertFalse("a profileable build instruments nothing", instruments("debug", app, profileable = true))
    assertTrue("without debugOnly every variant is instrumented", instruments("staging", app, debugOnly = false))
    assertTrue("without debugOnly every variant is instrumented", instruments("release", app, debugOnly = false))
  }
}
