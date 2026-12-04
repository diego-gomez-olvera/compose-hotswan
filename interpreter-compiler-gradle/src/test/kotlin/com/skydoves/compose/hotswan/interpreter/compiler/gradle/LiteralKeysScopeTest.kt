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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.COMPILER_PLUGIN_ID
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.LITERAL_KEYS_RELATIVE_DIR
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.OPTION_LITERAL_KEYS_SCOPE
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.OPTION_LITERAL_PATCHING
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.PROP_LITERAL_KEYS_SCOPED
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosReloadTaskNames
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.literalKeysScopeOutput
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.literalKeysScopedOf
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.m1SideEffectOutputs
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.nativeHotReloadCompilerArgs
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.opStreamManifestOutputs
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.residentSideEffectOutputs
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * **Each compile's own copy of its literal keys, `literal-keys/<compile task>/`.** The shared `literal-keys/` is no
 * compile's output, so a compile the build cache restores leaves it as the last compile that ran wrote it, and a save
 * could be refused on those stale keys. The scope is declared as the compile's output and comes back with the cache
 * hit; the readers of one compile's keys take its scope. The restore itself needs a real KMP build; these pin the
 * pure halves.
 */
class LiteralKeysScopeTest {

  @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

  private val scope = "compileKotlinIosSimulatorArm64"

  @Test fun `the native compile is told its scope right after literal patching, and only with it`() {
    val args = nativeHotReloadCompilerArgs(
      m0PrologueEnabled = false,
      m1AdapterEnabled = false,
      reloadAdapterBlanketEnabled = false,
      literalPatchingEnabled = true,
      deltaInstallDecls = emptyList(),
      promoteFileLocalRefs = false,
      literalKeysScope = scope,
    )
    val at = args.indexOf("plugin:$COMPILER_PLUGIN_ID:$OPTION_LITERAL_PATCHING=true")
    assertTrue(args.toString(), at > 0)
    assertEquals(listOf("-P", "plugin:$COMPILER_PLUGIN_ID:$OPTION_LITERAL_KEYS_SCOPE=$scope"), args.subList(at + 1, at + 3))
    val withoutPatching = nativeHotReloadCompilerArgs(true, false, false, false, emptyList(), false, literalKeysScope = scope)
    assertFalse(withoutPatching.toString(), withoutPatching.any { OPTION_LITERAL_KEYS_SCOPE in it })
    assertEquals(
      "no scope leaves the compile args byte-identical to a compile without the option",
      nativeHotReloadCompilerArgs(false, false, false, true, emptyList(), false),
      nativeHotReloadCompilerArgs(false, false, false, true, emptyList(), false, literalKeysScope = null),
    )
  }

  @Test fun `the option and the shared directory are the compiler plugin's own words`() {
    val cli = repoFile("interpreter-compiler/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/InterpreterCommandLineProcessor.kt").readText()
    assertTrue(cli.contains("OPTION_LITERAL_KEYS_SCOPE: String = \"$OPTION_LITERAL_KEYS_SCOPE\""))
    val manifest = repoFile("interpreter-compiler/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/LiteralKeyManifest.kt").readText()
    assertTrue(manifest.contains("RELATIVE_DIR: String = \"$LITERAL_KEYS_RELATIVE_DIR\""))
    assertEquals("generated/hotswan-v2/$LITERAL_KEYS_DIR_NAME", LITERAL_KEYS_RELATIVE_DIR)
  }

  @Test fun `the declared output is a directory of the compile's own under the shared one`() {
    val (name, relative) = literalKeysScopeOutput(scope)
    assertEquals("$LITERAL_KEYS_RELATIVE_DIR/$scope", relative)
    // The shared directory is every compile's: declaring it would overlap outputs and turn caching off.
    assertTrue(relative.removePrefix("$LITERAL_KEYS_RELATIVE_DIR/").isNotEmpty())
    val files = opStreamManifestOutputs(true) + m1SideEffectOutputs(true, true) + residentSideEffectOutputs(true, true)
    assertTrue("a property name of its own", files.none { it.first == name })
    assertTrue("no declared file lies under it", files.none { it.second.startsWith("$relative/") })
  }

  @Test fun `the switch is on unless the property says false`() {
    fun scopedWith(value: String?): Boolean {
      val dir = tmp.newFolder()
      value?.let { File(dir, "gradle.properties").writeText("$PROP_LITERAL_KEYS_SCOPED=$it\n") }
      return literalKeysScopedOf(ProjectBuilder.builder().withProjectDir(dir).build())
    }
    assertTrue(scopedWith(null))
    assertTrue(scopedWith("true"))
    assertFalse(scopedWith("false"))
    assertFalse(scopedWith(" FALSE "))
  }

  @Test fun `every reload task the plugin registers is one the scope is set on`() {
    assertEquals(
      setOf("hotswanReloadIosSimulatorArm64", "hotswanReloadIosSimulatorArm64Fast", "hotswanReloadIosSimulatorArm64Resident"),
      iosReloadTaskNames("iosSimulatorArm64"),
    )
    // A fourth registration would read the shared directory a cache hit leaves stale: add it to `iosReloadTaskNames`.
    val plugin = repoFile(
      "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/InterpreterCompilerGradlePlugin.kt",
    ).readText()
    val registered = Regex("""register\((\w+), HotReloadIosTask::class\.java\)""").findAll(plugin).map { it.groupValues[1] }.toList()
    assertEquals(listOf("reloadTaskName", "fastTaskName", "name"), registered)
    assertTrue(plugin.contains("val reloadTaskName = iosReloadTaskName(targetName)"))
    assertTrue(plugin.contains("val fastTaskName = iosFastReloadTaskName(targetName)"))
    assertTrue(plugin.contains("val name = iosResidentReloadTaskName(targetName)"))
  }

  @Test fun `a reload reads the scope when the compile wrote one, the shared directory otherwise`() {
    val generated = tmp.newFolder("generated")
    val shared = File(generated, LITERAL_KEYS_DIR_NAME)
    assertEquals(shared, iosLiteralKeysDir(generated, scope))
    assertEquals(shared, iosLiteralKeysDir(generated, null))
    File(shared, scope).mkdirs()
    assertEquals(File(shared, scope), iosLiteralKeysDir(generated, scope))
    assertEquals("the switch off reads the shared one", shared, iosLiteralKeysDir(generated, null))
  }

  @Test fun `the installed build's snapshot takes the keys and the frozen table from the scope`() {
    val sidecars = tmp.newFolder("sidecars")
    val source = { name: String, s: String? -> IosDynamicCacheDriver.iosInstalledSidecarSource(sidecars, name, s) }
    val frozen = IosDynamicCacheDriver.LITERAL_FROZEN_NAME
    assertEquals(File(sidecars, "literal-keys"), source("literal-keys", scope))
    assertEquals(File(sidecars, frozen), source(frozen, scope))
    File(sidecars, "literal-keys/$scope").mkdirs()
    assertEquals(File(sidecars, "literal-keys/$scope"), source("literal-keys", scope))
    assertEquals(File(sidecars, "literal-keys/$scope/$frozen"), source(frozen, scope))
    assertEquals("the manifest is the shared one", File(sidecars, "op-stream-manifest.json"), source("op-stream-manifest.json", scope))
    assertEquals(File(sidecars, "literal-keys"), source("literal-keys", null))
    assertTrue("literal-keys" in IosDynamicCacheDriver.INSTALLED_SIDECAR_NAMES)
    assertTrue(frozen in IosDynamicCacheDriver.INSTALLED_SIDECAR_NAMES)
  }

  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, relative).takeIf { it.isFile }?.let { return it }
      dir = dir.parentFile
    }
    throw AssertionError("$relative not found from user.dir=${System.getProperty("user.dir")}")
  }
}
