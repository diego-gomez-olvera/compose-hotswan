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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.effectiveEmitOpStreamManifest
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.effectiveInjectM1Adapter
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.effectiveLiteralPatchingForNative
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.effectivePromoteFileLocalRefs
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.effectiveReloadAdapterBlanket
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.injectM0PrologueEnabled
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosSimPreCompilerArgs
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.m1SideEffectOutputs
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.mainPluginJarRequestedForNative
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.nativeHotReloadCompilerArgs
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.opStreamManifestOutputs
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.prePluginJarRequestedForIosSim
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.residentSideEffectOutputs
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Guards the iOS-simulator opt-outs against being inert.
 *
 * Resolver tests ([IosSimulatorInterpreterDefaultTest]) cover the resolved flag value, but not the step
 * after it: whether the value reaches the compiler command line, the plugin-jar attachment and the
 * declared outputs. [projectWith] seeds flags through a real `gradle.properties`, so the property
 * channel `apply()` wires is exercised too.
 *
 * The assertions here have one shape: flip a documented opt-out and the compile decision must change,
 * asserted as set equality on both arms (never membership, or a flag could silently fall out of scope).
 *
 * This pins the decision, not the artifact. A real `compileKotlinIosSimulatorArm64` cannot run in this
 * unit-test JVM (AGP/KGP are `compileOnly`), so nothing here would notice if the compiler plugin ignored
 * the options it is handed. Note that `InterpreterCompilerPluginRegistrar` reads both adapter flags as
 * `configuration.get(KEY, false)` while `InterpreterPreCompilerPluginRegistrar` reads `enabled` as
 * `configuration.get(KEY_ENABLED, true)`: a withheld option is off for the main plugin and on for the
 * pre-plugin, which is why [preKeyWrapAlwaysDisabledWhenAttached] exists.
 *
 * [everyDocumentedIosSimOptOutMovesTheDecision] walks a named table of the opt-outs and asserts the
 * examined count against it, because "0 opt-outs found inert" means nothing without the denominator.
 */
class IosOptOutNotInertTest {

  // ──────────────────────────────────────────────────────────────────────────────────────────────
  // The decision under test
  // ──────────────────────────────────────────────────────────────────────────────────────────────

  /**
   * Everything an iOS-simulator `main` compile is configured with, as the two attachment hooks resolve it:
   * which plugin jars land on the compiler-plugin classpath, which `plugin:<id>:<key>=<value>` payloads
   * reach kotlinc, and which side-effect files the task declares as outputs.
   *
   * `-Xcompiler-plugin-order` edges are deliberately excluded: they are ordering constraints, identical in
   * every arm that attaches anything, and including them would let an arm "differ" without any pass
   * changing. The four fields kept are exactly the ones that decide what the compile emits.
   */
  private data class CompileDecision(
    val mainJarAttached: Boolean,
    val preJarAttached: Boolean,
    val pluginOptions: Set<String>,
    val declaredOutputs: Set<String>,
  )

  /**
   * Resolve [CompileDecision] for an iOS-simulator target by calling only the production functions the two
   * `withDependencies`/`compileTaskProvider.configure` bodies call. Nothing here re-states a condition, so if
   * an attachment rule changes the pinned expectations below go red; a gate that mirrors the code it guards
   * proves nothing.
   */
  private fun decisionForIosSim(project: Project): CompileDecision {
    val isIosSim = true
    val manifestEnabled = effectiveEmitOpStreamManifest(project, isIosSim)
    val m1 = effectiveInjectM1Adapter(project, isIosSim)
    val blanket = effectiveReloadAdapterBlanket(project, isIosSim)
    val mainArgs = nativeHotReloadCompilerArgs(
      m0PrologueEnabled = injectM0PrologueEnabled(project),
      m1AdapterEnabled = m1,
      reloadAdapterBlanketEnabled = blanket,
      literalPatchingEnabled = effectiveLiteralPatchingForNative(project, isIosSim),
      deltaInstallDecls = emptyList(),
      promoteFileLocalRefs = effectivePromoteFileLocalRefs(project, isIosSim),
    )
    val preArgs = iosSimPreCompilerArgs(project, manifestEnabled)
    return CompileDecision(
      mainJarAttached = mainPluginJarRequestedForNative(project, isIosSim),
      preJarAttached = prePluginJarRequestedForIosSim(project),
      // Only the `plugin:<id>:<key>=<value>` payloads; `-P` is the token before each of them.
      pluginOptions = (mainArgs + preArgs).filter { it.startsWith("plugin:") }.toSet(),
      declaredOutputs = (
        m1SideEffectOutputs(m1AdapterEnabled = m1, reloadAdapterBlanketEnabled = blanket) +
          opStreamManifestOutputs(manifestEnabled) +
          residentSideEffectOutputs(isIosSim, promoteFileLocalRefs = effectivePromoteFileLocalRefs(project, isIosSim))
        ).map { it.second }.toSet(),
    )
  }

  /**
   * A project whose `hotSwanCompiler` flags are seeded exactly as [InterpreterCompilerGradlePlugin.apply]
   * seeds them: from a real `providers.gradleProperty(...)` backed by a real `gradle.properties` in the
   * project dir, not from a hand-substituted `provider { ... }`. `-Photswan.<flag>=<v>` reaches a build
   * through exactly this channel.
   */
  private fun projectWith(vararg properties: Pair<String, String>): Project {
    val dir = Files.createTempDirectory("hotswan-optout-gate").toFile()
    if (properties.isNotEmpty()) {
      File(dir, "gradle.properties")
        .writeText(properties.joinToString("\n") { (k, v) -> "$k=$v" } + "\n")
    }
    val project = ProjectBuilder.builder().withProjectDir(dir).build()
    val ext = project.extensions
      .create(InterpreterExtension.EXTENSION_NAME, InterpreterExtension::class.java)
    // The 3-state flags: no `.orElse(...)`, so unset means `orNull == null` and the iOS-sim default applies.
    ext.injectReloadAdapter.convention(
      project.providers.gradleProperty("hotswan.injectReloadAdapter").map { it.toBoolean() },
    )
    ext.reloadAdapterBlanket.convention(
      project.providers.gradleProperty("hotswan.reloadAdapterBlanket").map { it.toBoolean() },
    )
    ext.emitOpStreamManifest.convention(
      project.providers.gradleProperty("hotswan.emitOpStreamManifest").map { it.toBoolean() },
    )
    // The 2-state flags: their convention is their default.
    ext.literalPatching.convention(
      project.providers.gradleProperty("hotswan.literalPatching").map { it.toBoolean() }.orElse(true),
    )
    ext.iosPromoteRemember.convention(
      project.providers.gradleProperty("hotswan.iosPromoteRemember").map { it.toBoolean() }.orElse(true),
    )
    ext.injectM0Prologue.convention(
      project.providers.gradleProperty("hotswan.injectM0Prologue").map { it.toBoolean() }.orElse(false),
    )
    return project
  }

  private val main = "com.github.skydoves.compose.hotswan.compiler"
  private val pre = "com.github.skydoves.compose.hotswan.compiler.pre"

  // ──────────────────────────────────────────────────────────────────────────────────────────────
  // 1. The adapter opt-out
  // ──────────────────────────────────────────────────────────────────────────────────────────────

  /**
   * `-Photswan.injectReloadAdapter=false -Photswan.reloadAdapterBlanket=false` must change what the
   * iOS-simulator compile is handed, pinned as full set equality on both arms, so neither an option nor a
   * declared output can appear or vanish without this going red.
   *
   * The on arm's expectation is the default iOS-sim option set. `promoteFileLocalRefs=true` is included
   * because `iosDynamicCacheGateOpen(null)` is open, so an absent `-PhotswanIosDynamicCache` still promotes;
   * `literalReads` follows `literalPatching` so a stream reads a literal under the key the wrap gives it.
   * The real compile also carries `literalKeysScope=<task name>`, which names the compile task and so is
   * left to the hook.
   */
  @Test fun adapterOptOutIsNotInert() {
    val on = decisionForIosSim(projectWith())
    val off = decisionForIosSim(
      projectWith(
        "hotswan.injectReloadAdapter" to "false",
        "hotswan.reloadAdapterBlanket" to "false",
      ),
    )

    assertEquals(
      "ON arm: the iOS-sim default-on set",
      setOf(
        "plugin:$main:injectReloadAdapter=true",
        "plugin:$main:reloadAdapterBlanket=true",
        "plugin:$main:literalPatching=true",
        "plugin:$main:promoteFileLocalRefs=true",
        "plugin:$pre:promoteRememberSaveable=true",
        "plugin:$pre:injectIosReloadableRoot=true",
        "plugin:$pre:enabled=false",
        "plugin:$pre:emitOpStreamManifest=true",
        "plugin:$pre:memoSlots=true",
        "plugin:$pre:memoReinitArm=true",
        "plugin:$pre:wrapContent=true",
        "plugin:$pre:layoutKeys=true",
        "plugin:$pre:elementKeys=true",
        "plugin:$pre:inlineWrap=true",
        "plugin:$pre:callGroups=true",
        "plugin:$pre:effectGroups=true",
        "plugin:$pre:literalReads=true",
      ),
      on.pluginOptions,
    )
    assertEquals(
      "OFF arm: the two adapter options are GONE and nothing else moved",
      on.pluginOptions - setOf(
        "plugin:$main:injectReloadAdapter=true",
        "plugin:$main:reloadAdapterBlanket=true",
      ),
      off.pluginOptions,
    )

    // The resident argv and the promotion set are the installed build's record for a resident save, and neither
    // pass this opt-out turns off writes them.
    val resident = setOf("generated/hotswan-v2/resident-argv.txt", "generated/hotswan-v2/op-stream-promotion-set.json")
    assertEquals(
      "ON arm: the M1 sidecars plus the manifest are declared outputs",
      setOf(
        "generated/hotswan-v2/exit-registrars.json",
        "generated/hotswan-v2/exit-registry-ids.json",
        "generated/hotswan-v2/op-stream-adapter-subjects.json",
        "generated/hotswan-v2/op-stream-adapter-exclusions.json",
        "generated/hotswan-v2/op-stream-manifest.json",
      ) + resident,
      on.declaredOutputs,
    )
    assertEquals(
      "OFF arm: every M1 sidecar stops being produced; the manifest and the resident record remain",
      setOf("generated/hotswan-v2/op-stream-manifest.json") + resident,
      off.declaredOutputs,
    )

    // The claim in one line, and the assertion that fails if the resolver is ever short-circuited.
    assertNotEquals("the opt-out must not be INERT", on, off)
  }

  // ──────────────────────────────────────────────────────────────────────────────────────────────
  // 2. The invariant the neighbouring knob broke
  // ──────────────────────────────────────────────────────────────────────────────────────────────

  /**
   * Whenever the pre-plugin jar is attached, `enabled=false` must be on the command line.
   *
   * The pre-plugin's key-wrap pass defaults to on (`configuration.get(KEY_ENABLED, true)` in
   * `InterpreterPreCompilerPluginRegistrar`) and trips the Kotlin/Native back-end
   * (`NoSuchElementException: List is empty`), so the kill switch is not optional for a native compile -
   * it belongs to the attachment, not to whichever pass happened to ask for the jar first.
   *
   * All four `(promote × manifest)` combinations are walked, and the attaching set is pinned by equality so
   * a combination cannot quietly leave the scope of the check.
   */
  @Test fun preKeyWrapAlwaysDisabledWhenAttached() {
    val attached = mutableSetOf<String>()
    for (promote in listOf(true, false)) {
      for (manifest in listOf(true, false)) {
        val label = "promote=$promote manifest=$manifest"
        val decision = decisionForIosSim(
          projectWith(
            "hotswan.iosPromoteRemember" to promote.toString(),
            "hotswan.emitOpStreamManifest" to manifest.toString(),
          ),
        )
        if (!decision.preJarAttached) {
          assertEquals(
            "$label: no pre-plugin jar ⇒ no pre-plugin option at all",
            emptySet<String>(),
            decision.pluginOptions.filter { it.startsWith("plugin:$pre:") }.toSet(),
          )
          continue
        }
        attached += label
        assertTrue(
          "$label: the pre-plugin jar is on a Kotlin/Native compile without `enabled=false`, so its " +
            "key-wrap pass runs (registrar default TRUE) and the K/N back-end ICEs",
          "plugin:$pre:enabled=false" in decision.pluginOptions,
        )
      }
    }
    assertEquals(
      "the attaching combinations, pinned - one must not drop out of scope and make the loop vacuous",
      setOf("promote=true manifest=true", "promote=true manifest=false", "promote=false manifest=true"),
      attached,
    )
  }

  // ──────────────────────────────────────────────────────────────────────────────────────────────
  // 3. The general gate, with its denominator
  // ──────────────────────────────────────────────────────────────────────────────────────────────

  /**
   * Every documented `-Photswan.<flag>=false` that governs an iOS-simulator `main` compile must move the
   * decision. A knob whose off arm is indistinguishable from its on arm is an opt-out the user cannot use
   * and an A/B switch that silently measures nothing.
   *
   * The examined count is asserted against the table, because "0 inert knobs" is unreadable without the
   * denominator: a table that silently emptied would report a clean pass having checked nothing.
   */
  @Test fun everyDocumentedIosSimOptOutMovesTheDecision() {
    val knobs = listOf(
      "hotswan.injectReloadAdapter",
      "hotswan.reloadAdapterBlanket",
      "hotswan.emitOpStreamManifest",
      "hotswan.literalPatching",
      "hotswan.iosPromoteRemember",
      "hotswanIosMemoSlots",
      "hotswanIosWrapContent",
      "hotswanIosLayoutKeys",
      "hotswanIosInlineWrap",
      "hotswanIosTypedState",
      "hotswanIosElementKeys",
      "hotswanIosCallGroups",
      "hotswanIosEffectGroups",
      "hotswanIosLiteralReads",
    )
    val on = decisionForIosSim(projectWith())
    val inert = mutableListOf<String>()
    var examined = 0
    for (knob in knobs) {
      examined++
      val off = decisionForIosSim(projectWith(knob to "false"))
      if (on == off) inert += knob
    }
    assertEquals("examined must equal the table - 0 of 0 is unmeasured, not a pass", knobs.size, examined)
    assertEquals("these opt-outs are INERT: turning them off changes nothing about the compile", emptyList<String>(), inert)
  }

  /** The effect groups' switch takes exactly its own option out, and needs the call groups'. */
  @Test fun effectGroupsSwitchMovesOnlyItsOwnOption() {
    val on = decisionForIosSim(projectWith())
    assertEquals(
      on.pluginOptions - "plugin:$pre:effectGroups=true",
      decisionForIosSim(projectWith("hotswanIosEffectGroups" to "false")).pluginOptions,
    )
    assertTrue(
      "no effect groups without call groups",
      "plugin:$pre:effectGroups=true" !in decisionForIosSim(projectWith("hotswanIosCallGroups" to "false")).pluginOptions,
    )
  }

  /**
   * The mirror of the above, and the reason it is a separate case: an opt-out must move the decision, and a
   * non-opt-out must not. Without this, "every flip changes the decision" could be satisfied by a resolver
   * that keyed on the presence of any `hotswan.*` property rather than on the flag's value.
   */
  @Test fun anUnrelatedGradlePropertyLeavesTheDecisionUntouched() {
    assertEquals(
      decisionForIosSim(projectWith()),
      decisionForIosSim(projectWith("hotswan.notAFlagThisPluginReads" to "false")),
    )
  }
}
