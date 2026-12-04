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

import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **Every compiler pass must be switchable from the command line, or the A/B is not an A/B.**
 *
 * An overhead measurement whose off arm cannot switch every pass off is invalid for a mechanical reason:
 * `reloadAdapterBlanket` is a separate flag that defaults on for iOS-sim, and `literalPatching` and
 * `dispatchRewriteEnabled` need a `-P` seed or their only opt-out is a build-file edit. Both arms would
 * pay those passes, so the difference would cancel.
 *
 * **Two halves, because neither is sufficient alone.** The plugin cannot be applied in a `ProjectBuilder`
 * unit test (its instantiation needs KGP, which is not on this module's test classpath:
 * `NoClassDefFoundError` at `pluginManager.apply`), so the behavioural half builds the same convention
 * expression the plugin builds, as the sibling `IosSimulatorInterpreterDefaultTest` does. That half alone
 * cannot fail if the plugin stops wiring the seed, so [the plugin really wires both seeds] pins the wiring
 * itself against the source. Delete either seed and that test goes red; change what a seed means and the
 * behavioural tests go red.
 */
class PassFlagSeedTest {

  // ── the semantics a seeded, default-on pass flag must have ──────────────────────────────────────────

  @Test
  fun `unset leaves the pass ON, so adding a switch does not move the shipped default`() {
    val (p, _) = seeded(emptyMap())
    assertTrue("literalPatching", literalPatchingOf(p).get())
    assertTrue("dispatchRewriteEnabled", dispatchRewriteOf(p).get())
  }

  @Test
  fun `each pass can be switched off from the command line, independently`() {
    val (offLiteral, _) = seeded(mapOf("hotswan.literalPatching" to "false"))
    assertFalse(
      "with no seed, an OFF arm cannot turn this " +
        "pass off without editing a build file",
      literalPatchingOf(offLiteral).get(),
    )
    assertTrue("…and it must not disturb its neighbour", dispatchRewriteOf(offLiteral).get())

    val (offDispatch, _) = seeded(mapOf("hotswan.dispatchRewriteEnabled" to "false"))
    assertFalse("the second unseeded pass", dispatchRewriteOf(offDispatch).get())
    assertTrue("…and it must not disturb its neighbour", literalPatchingOf(offDispatch).get())
  }

  @Test
  fun `an explicit true is honoured, so the seed is a switch and not an off-only escape hatch`() {
    val (p, _) = seeded(mapOf("hotswan.literalPatching" to "true", "hotswan.dispatchRewriteEnabled" to "true"))
    assertTrue(literalPatchingOf(p).get())
    assertTrue(dispatchRewriteOf(p).get())
  }

  @Test
  fun `a build-file opt-out still beats the property`() {
    // A convention is only a default. The documented per-module `interpreter { literalPatching.set(false) }`
    // must keep winning, or adding a command-line seed would silently take an opt-out away from consumers.
    val (p, ext) = seeded(mapOf("hotswan.literalPatching" to "true"))
    ext.literalPatching.convention(literalPatchingOf(p))
    ext.literalPatching.set(false)
    assertFalse("the build file wins over -Photswan.literalPatching=true", ext.literalPatching.get())
  }

  // ── …and that the plugin is what wires them ─────────────────────────────────────────────────────────

  @Test
  fun `the plugin really wires both seeds`() {
    val code = pluginSource()
    for (flag in listOf("literalPatching", "dispatchRewriteEnabled")) {
      val at = code.indexOf("it.$flag.convention(")
      assertTrue("no convention for $flag in the plugin", at > 0)
      val block = code.substring(at, minOf(code.length, at + 260))
      assertTrue(
        "$flag must be seeded from `-Photswan.$flag`, or an A/B cannot switch it off without a " +
          "build-file edit:\n$block",
        block.contains("gradleProperty(\"hotswan.$flag\")"),
      )
      assertTrue(
        "$flag must keep `.orElse(true)`: its convention IS its default, so unset must stay ON and " +
          "every existing read stay byte-identical:\n$block",
        block.contains("orElse(true)"),
      )
    }
  }

  // ── helpers ──

  /**
   * A project whose Gradle properties really carry [properties], written to a `gradle.properties` in the
   * project dir, because `providers.gradleProperty` does not read `extensions.extraProperties` (a property
   * seeded there is invisible to the provider).
   */
  private fun seeded(properties: Map<String, String>): Pair<Project, InterpreterExtension> {
    val dir = java.nio.file.Files.createTempDirectory("hotswan-pass-flags").toFile()
    dir.deleteOnExit()
    if (properties.isNotEmpty()) {
      File(dir, "gradle.properties").writeText(properties.entries.joinToString("\n") { "${it.key}=${it.value}" })
    }
    val project = ProjectBuilder.builder().withProjectDir(dir).build()
    val ext = project.extensions.create(InterpreterExtension.EXTENSION_NAME, InterpreterExtension::class.java)
    return project to ext
  }

  /** The plugin's expression for this flag, verbatim (see the class KDoc for why it is re-built here). */
  private fun literalPatchingOf(project: Project) =
    project.providers.gradleProperty("hotswan.literalPatching").map { it.toBoolean() }.orElse(true)

  private fun dispatchRewriteOf(project: Project) =
    project.providers.gradleProperty("hotswan.dispatchRewriteEnabled").map { it.toBoolean() }.orElse(true)

  private fun pluginSource(): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var source: File? = null
    while (dir != null && source == null) {
      source = File(dir, PLUGIN_REL).takeIf { it.isFile }
        ?: File(dir, "interpreter-compiler-gradle/$PLUGIN_REL").takeIf { it.isFile }
      dir = dir.parentFile
    }
    assertTrue("the plugin source must be readable for the wiring pin", source != null)
    return source!!.readText()
  }

  private companion object {
    const val PLUGIN_REL: String =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/" +
        "InterpreterCompilerGradlePlugin.kt"
  }
}
