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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.buildScriptRequestsHotSwan
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.configureOnDemandBlindSpotWarning
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.isHiddenByConfigureOnDemand
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.lateAndroidTargetsWarning
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `org.gradle.configureondemand=true` must never disable HotSwan silently.
 *
 * With HotSwan applied only in the Android app module, an Xcode invocation such as
 * `:app-shared:assembleSharedDebugXCFramework` configures `:app-shared` and its project dependencies
 * but not `:app-android`, which sits upstream of it. Propagation is reached only from the app's
 * `com.android.application` callback, so no project gets HotSwan and the graph holds no `hotswan*`
 * tasks. A module that declares the plugin in its own `plugins { }` block is unaffected.
 *
 * These tests pin the whole decision core: which modules count as hidden, and what the developer is
 * told. The only Gradle-side residue is reading three facts off the project (configure-on-demand,
 * the KMP plugin, the build file).
 */
class ConfigureOnDemandBlindSpotTest {

  private val hidden = listOf(":app-shared")

  // ---- Silence, in every direction it must be silent ----

  @Test
  fun `configure-on-demand off is silent, whatever the module set`() {
    assertNull(
      "with configure-on-demand off, a targeted invocation configures the applier too — nothing to say",
      configureOnDemandBlindSpotWarning(
        configureOnDemand = false,
        applierPath = ":app-android",
        hiddenModules = hidden,
      ),
    )
  }

  @Test
  fun `no hidden module is silent, even under configure-on-demand`() {
    assertNull(
      "configure-on-demand alone is not a defect — only a module that loses HotSwan is",
      configureOnDemandBlindSpotWarning(
        configureOnDemand = true,
        applierPath = ":app-android",
        hiddenModules = emptyList(),
      ),
    )
  }

  // ---- The message: named, actionable, and honest about its own direction ----

  @Test
  fun `the warning names the module, the applier, the remedy and the Xcode shape`() {
    val message = configureOnDemandBlindSpotWarning(
      configureOnDemand = true,
      applierPath = ":app-android",
      hiddenModules = hidden,
    )
    assertNotNull("the whole point of this slice is that it is NOT silent", message)
    val text = message!!
    // Named: the setting, the module that loses HotSwan, and the module that has it.
    assertTrue("must name the setting", text.contains("org.gradle.configureondemand=true"))
    assertTrue("must name the hidden module", text.contains(":app-shared"))
    assertTrue("must name the applier module", text.contains(":app-android"))
    // Actionable: the exact line to paste, with the real plugin id.
    assertTrue(
      "must give the plugin id to apply",
      text.contains("com.github.skydoves.compose.hotswan.compiler"),
    )
    // The remedy: one root block, after which a targeted invocation under configure-on-demand
    // configures the same projects but now lists the module's `hotswan*` tasks.
    assertTrue("must give the root subprojects block", text.contains("subprojects {"))
    assertTrue(
      "the root block must key off the Compose plugin, exactly like propagation does",
      text.contains("plugins.withId(\"org.jetbrains.kotlin.plugin.compose\")"),
    )
    assertTrue(
      "must also give the per-module alternative",
      text.contains("PER-MODULE ALTERNATIVE"),
    )
    // The client that actually hits this, by name: a developer must recognise their own build.
    assertTrue(
      "must name Xcode's build phase, the invocation that silently loses the tasks",
      text.contains("embedAndSignAppleFrameworkForXcode") && text.contains("XCFramework"),
    )
    // Which direction the check fails: forward, from the applier's build, never at the point of use.
    assertTrue(
      "must say it cannot fire inside the failing build",
      text.contains("cannot ") && text.contains("report on itself"),
    )
  }

  @Test
  fun `every hidden module is named, not just the first`() {
    val text = configureOnDemandBlindSpotWarning(
      configureOnDemand = true,
      applierPath = ":app-android",
      hiddenModules = listOf(":app-shared", ":ui-shared"),
    )
    assertNotNull(text)
    assertTrue("first module named", text!!.contains(":app-shared"))
    assertTrue("second module named — a partial list would send them back for a second round", text.contains(":ui-shared"))
  }

  // ---- The build-script probe: which modules are already covered ----

  @Test
  fun `a module aliasing the hotswan plugin is covered and stays quiet`() {
    // A shared module's `build.gradle.kts`, including the alias appearing after Compose.
    assertTrue(
      buildScriptRequestsHotSwan(
        """
        plugins {
            alias(libs.plugins.androidMultiplatformLibrary)
            alias(libs.plugins.composeCompiler)
            alias(libs.plugins.hotswan.compiler)
        }
        """.trimIndent(),
      ),
    )
  }

  @Test
  fun `a module naming the plugin id directly is covered`() {
    assertTrue(
      buildScriptRequestsHotSwan(
        """plugins { id("com.github.skydoves.compose.hotswan.compiler") }""",
      ),
    )
  }

  @Test
  fun `a camelCase catalog accessor is covered too`() {
    assertTrue(
      "`libs.plugins.hotswanV2Interpreter` is the same request in a different catalog naming style",
      buildScriptRequestsHotSwan("""plugins { alias(libs.plugins.hotswanV2Interpreter) }"""),
    )
  }

  @Test
  fun `a COMMENTED-OUT alias does not silence the warning`() {
    // A module that only mentions HotSwan in a comment is not covered by it, and must still be
    // reported.
    assertFalse(
      buildScriptRequestsHotSwan(
        """
        plugins {
            // hotswan stays NOT applied in this module
            // alias(libs.plugins.hotswan.compiler)
            alias(libs.plugins.composeCompiler)
        }
        """.trimIndent(),
      ),
    )
  }

  @Test
  fun `an unrelated build script is not covered`() {
    assertFalse(
      buildScriptRequestsHotSwan(
        """
        plugins {
            alias(libs.plugins.kotlinMultiplatform)
            alias(libs.plugins.composeCompiler)
        }
        """.trimIndent(),
      ),
    )
  }

  @Test
  fun `an empty build script is not covered`() {
    assertFalse("a module we cannot clear must stay reportable", buildScriptRequestsHotSwan(""))
  }

  // ---- Which propagated modules are reported at all ----

  @Test
  fun `a KMP module with no HotSwan of its own is hidden`() {
    // A shared KMP module reached only by propagation: exactly the blind spot.
    assertTrue(
      isHiddenByConfigureOnDemand(
        isMultiplatform = true,
        buildScriptText = "plugins { alias(libs.plugins.kotlinMultiplatform) }",
      ),
    )
  }

  @Test
  fun `a KMP module that applies HotSwan itself is NOT hidden`() {
    // Its tasks survive configure-on-demand. This is also what makes the remedy clear the warning: a
    // warning its own fix cannot silence would be worse than no warning at all.
    assertFalse(
      isHiddenByConfigureOnDemand(
        isMultiplatform = true,
        buildScriptText = "plugins { alias(libs.plugins.hotswan.compiler) }",
      ),
    )
  }

  @Test
  fun `a plain Android library is NOT reported, however it is configured`() {
    // No client ever invokes a task on a propagated Android library (the Android reload path targets
    // the applier), so reporting them would add a paragraph per library to every build for no defect.
    assertFalse(
      isHiddenByConfigureOnDemand(isMultiplatform = false, buildScriptText = "plugins { }"),
    )
    assertFalse(
      isHiddenByConfigureOnDemand(isMultiplatform = false, buildScriptText = null),
    )
  }

  @Test
  fun `an unreadable build script fails towards reporting, not towards silence`() {
    assertTrue(
      "silence is the defect this slice exists to remove — an unknown must not produce it",
      isHiddenByConfigureOnDemand(isMultiplatform = true, buildScriptText = null),
    )
  }

  // ---- The call site, which no AGP-less test JVM can execute ----

  /**
   * `propagateToSubprojects` runs only from the `com.android.application` callback, so this module's
   * test JVM (AGP is `compileOnly`, absent at test runtime; see [InterpreterDebugOnlyTest]) cannot
   * execute it. Its load-bearing lines are pinned against the source instead, comments stripped, so a
   * KDoc cannot stand in for the wiring.
   */
  @Test
  fun `propagation records what it applied, and asks after the evaluationDependsOn walk`() {
    val code = pluginCode()
    val body = functionBody(code, "private fun propagateToSubprojects(appProject: Project)")
    assertTrue(
      "the propagated-module set must be recorded exactly where we perform the apply — a module we " +
        "did NOT apply to has another route and is not hidden",
      body.contains(
        "sub.pluginManager.apply(InterpreterCompilerGradlePlugin::class.java) " +
          "propagationApplied += sub.path",
      ),
    )
    assertTrue(
      "the check must read Gradle's own start parameter, so `--configure-on-demand` on the command " +
        "line counts as much as the gradle.properties line",
      body.contains("configureOnDemand = appProject.gradle.startParameter.isConfigureOnDemand"),
    )
    assertTrue(
      "and it must be raised through the logger, not swallowed",
      body.contains("?.let { appProject.logger.warn(it) }"),
    )
    // Ordering: the question is only answerable once every propagated subproject has finished
    // evaluating, which is what the `evaluationDependsOn` walk above it guarantees.
    assertTrue(
      "the blind-spot check must come AFTER the evaluationDependsOn walk",
      body.indexOf("appProject.evaluationDependsOn(sub.path)") <
        body.indexOf("configureOnDemandBlindSpotWarning("),
    )
  }

  /**
   * Two propagation sources must not both walk the project graph.
   *
   * Propagation has two triggers: the `com.android.application` callback and the module that owns the
   * iOS framework. With both live, each would run `evaluationDependsOn` over every sibling while the
   * other was mid-walk; Gradle answers `CircularReferenceException`, the walk degrades to a warning, and
   * the cross-module wiring it exists to guarantee is silently lost.
   *
   * Pinned against the source because the failure needs a real two-app-module Gradle build to reproduce
   * and this module's test JVM has no AGP.
   */
  @Test
  fun `propagation is claimed once per build, before the graph walk`() {
    val body = functionBody(pluginCode(), "private fun propagateToSubprojects(appProject: Project)")
    assertTrue(
      "the claim must come before anything touches a subproject; after that it is too late to not have touched " +
        "it. Got: ${body.take(400)}",
      body.contains("if (!claimPropagationOnce(appProject)) return"),
    )
    val claimIndex = body.indexOf("claimPropagationOnce")
    val walkIndex = body.indexOf("evaluationDependsOn")
    assertTrue("both markers must be present — claim=$claimIndex walk=$walkIndex", claimIndex >= 0 && walkIndex >= 0)
    assertTrue("the claim must precede the evaluationDependsOn walk", claimIndex < walkIndex)
    // Isolated projects touches no subproject, and every app module must mark its own reloads: a claim taken first
    // would leave the note on whichever app module configured first (the iOS module, or one of two applications).
    val isolatedIndex = body.indexOf("markIsolatedWithoutSettingsPlugin(appProject)")
    assertTrue("the isolated-projects branch must precede the claim: isolated=$isolatedIndex claim=$claimIndex", isolatedIndex in 0 until claimIndex)
  }

  /**
   * `whenEvaluated` must survive being called during a project's own `afterEvaluate` phase.
   *
   * `state.executed` is still false there, so calling `afterEvaluate` again makes Gradle throw
   * `Project#afterEvaluate(Action) ... cannot be executed in the current context`, a hard build
   * failure.
   */
  @Test
  fun `whenEvaluated runs inline rather than throwing when registration is no longer possible`() {
    val body = functionBody(pluginCode(), "private fun Project.whenEvaluated(action: Project.() -> Unit)")
    assertTrue(
      "it must still take the fast path when the project is already evaluated. Got: $body",
      body.contains("if (state.executed) { action() return }"),
    )
    assertTrue(
      "the registration must be guarded, or the third state is a build failure. Got: $body",
      body.contains("try { afterEvaluate { action() } }"),
    )
    assertTrue(
      "…and the fallback must RUN the action, not swallow it. Got: $body",
      Regex("""catch \(_: \S+\) \{ action\(\) \}""").containsMatchIn(body),
    )
  }

  // ---- Android modules configured before the applier (#24, #29) ----

  /**
   * An Android Compose library Gradle configured before the propagating module has run AGP's variant
   * callbacks, so applying HotSwan there threw "It is too late to add actions" and failed the sync. The
   * decision must come before the apply: after it, the module would hold the compiler plugin without its
   * variant wiring. Pinned against the source for the same reason as the tests above (no AGP here).
   */
  @Test
  fun `a late Android module is skipped before the apply, and reported after the walk`() {
    val body = functionBody(pluginCode(), "private fun propagateToSubprojects(appProject: Project)")
    val wired = "if (sub.extensions.extraProperties.has(APPLIED_MARKER_KEY)) return@registerPropagationTarget"
    val guard = "if (hasAndroidPlugin(sub)) { val closed = AndroidVariantWiring.variantApiClosedReason(sub) " +
      "if (closed != null) { lateAndroidTargets += \"${'$'}{sub.path} (${'$'}closed)\" return@registerPropagationTarget } }"
    assertTrue("the late-module guard must exist. Got: ${body.take(1400)}", body.contains(guard))
    assertTrue(
      "a module that applied HotSwan itself (another classloader) is wired, never reported late",
      body.indexOf(wired) in 0 until body.indexOf(guard),
    )
    assertTrue(
      "the guard must precede the apply",
      body.indexOf(guard) < body.indexOf("sub.pluginManager.apply(InterpreterCompilerGradlePlugin::class.java)"),
    )
    assertTrue(
      "the warning must be raised after the evaluationDependsOn walk, through the logger",
      body.indexOf("appProject.evaluationDependsOn(sub.path)") < body.indexOf("lateAndroidTargetsWarning(") &&
        body.contains("lateModules = synchronized(lateAndroidTargets) { lateAndroidTargets.toList() }, )?.let { appProject.logger.warn(it) }"),
    )
  }

  @Test
  fun `the late-module warning names every module, the applier and both remedies`() {
    assertNull("nothing skipped, nothing said", lateAndroidTargetsWarning(":app", emptyList()))
    val w = lateAndroidTargetsWarning(":android", listOf(":analytics (too late)", ":feature-a (too late)"))!!
    assertTrue(w, w.contains("2 module(s): :analytics (too late), :feature-a (too late)"))
    assertTrue(w, w.contains("before :android,"))
    assertTrue("the scope is this build: $w", w.contains("OFF in this build") && w.contains("configureondemand"))
    assertTrue("the build must be said to be unaffected: $w", w.contains("Your build is unaffected"))
    assertTrue("root remedy, with the real ids: $w", w.contains("plugins.withId(\"org.jetbrains.kotlin.plugin.compose\")"))
    assertTrue(w, w.contains("apply(plugin = \"com.github.skydoves.compose.hotswan.compiler\")"))
    assertTrue("per-module remedy: $w", w.contains("PER-MODULE ALTERNATIVE"))
  }

  /**
   * The plugin's code with comments removed, so a KDoc that describes the wiring cannot stand in for
   * the wiring. Mirrors `IosDynamicCacheWiringTest.pluginCode`.
   */
  private fun pluginCode(): String {
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    var source: java.io.File? = null
    while (dir != null && source == null) {
      source = java.io.File(dir, PLUGIN_SOURCE_REL).takeIf { it.isFile }
        ?: java.io.File(dir, "interpreter-compiler-gradle/$PLUGIN_SOURCE_REL").takeIf { it.isFile }
      dir = dir.parentFile
    }
    assertNotNull(
      "InterpreterCompilerGradlePlugin.kt not found from user.dir=${System.getProperty("user.dir")}",
      source,
    )
    return buildString {
      for (raw in source!!.readLines()) {
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
        val slash = raw.indexOf("//")
        append(if (slash > 0 && raw.take(slash).count { it == '"' } % 2 == 0) raw.take(slash) else raw)
        append('\n')
      }
    }
  }

  /** [signature]'s body, up to the next member declaration at the same indent. */
  private fun functionBody(code: String, signature: String): String {
    val from = code.indexOf(signature)
    assertTrue("`$signature` must still exist — did it get renamed?", from > 0)
    val to = Regex("""\n  (?:@|private |internal |public |fun |val |var |companion )""")
      .find(code, from + signature.length)?.range?.first ?: code.length
    return code.substring(from, to).replace(Regex("""\s+"""), " ")
  }

  private companion object {
    const val PLUGIN_SOURCE_REL =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/" +
        "InterpreterCompilerGradlePlugin.kt"
  }
}
