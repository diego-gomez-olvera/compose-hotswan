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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.PROP_IOS_APP_BUNDLE
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.PROP_IOS_DELTA_DECLS
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.PROP_IOS_DYNAMIC_CACHE
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosFastReloadTaskName
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosMultipleDebugFrameworksWarning
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosReloadDeltaTaskName
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosReloadTaskName
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.xcodeFrameworkTaskWaitsForDynamicFramework
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The Gradle-facing contract of the dynamic-cache leg: its task ids, its gate properties, and the
 * bundle detail the packaging step must not require the caller to know.
 *
 * As for the other iOS legs, `apply(Project)` with a live `KotlinNativeTarget` cannot run in this
 * module's test JVM (KGP is `compileOnly`), so what is asserted here is the decision surface the
 * registration is built from.
 */
class IosDynamicCacheWiringTest {

  /**
   * The "no install entry" failure has two causes and must name both.
   *
   * Passing `-PhotswanIosDeltaDecls` with a declaration that lives in another module is accepted by the
   * property, compiles cleanly and generates no install entry, so `konanc` then fails with "No file with
   * path ...hotswanInstallDeltaV1.kt is found in klib". A message blaming only a missing plugin option
   * would send the developer to add what they already have.
   */
  @Test
  fun `the missing-install-entry message names both ways to get there`() {
    val src = File(repoRootForSources(), DRIVER_SOURCE).readText()
    val at = src.indexOf("konanc could not build a reload delta")
    assertTrue("the failure message must still exist — did it get renamed?", at > 0)
    val message = src.substring(at, minOf(src.length, at + 900))
    assertTrue(
      "it must still name the option-absent cause. Got: $message",
      "plugin option at all" in message,
    )
    assertTrue(
      "…and the second cause: the option was present but named nothing in THIS module. " +
        "Got: $message",
      "no declaration that lives in THIS module" in message,
    )
    assertTrue(
      "…and it must say where to check, or the reader has no next step. Got: $message",
      "op-stream-adapter-subjects.json" in message,
    )
  }

  /**
   * A per-module note must not pass verdict on the user's save.
   *
   * `IosDeltaDeclsValueSource` runs for every module in the build, not only the one being reloaded, so a
   * note about one module must not claim the reload "takes the full leg" while another module's delta is
   * about to carry the save. Pinned against the source because the message is emitted from a
   * `ValueSource` that this test JVM cannot instantiate.
   */
  @Test
  fun `the per-module derivation note claims nothing about other modules`() {
    val src = File(repoRootForSources(), SOURCE_UNDER_TEST).readText()
    val marker = "no reload delta will be built for"
    val at = src.indexOf(marker)
    assertTrue("the note must still exist — did it get renamed?", at > 0)
    val sentence = src.substring(at, minOf(src.length, at + 400))
    assertFalse(
      "it must not tell the reader what THE RELOAD does — this module is not the only one in the build. " +
        "Got: $sentence",
      "The reload takes the full leg" in sentence,
    )
    assertTrue(
      "…and it must say whose save it is talking about. Got: $sentence",
      "Nothing from this module" in sentence,
    )
  }

  private fun repoRootForSources(): File {
    var d = File(System.getProperty("user.dir")).absoluteFile
    while (d.parentFile != null && !File(d, SOURCE_UNDER_TEST).isFile) d = d.parentFile
    check(File(d, SOURCE_UNDER_TEST).isFile) { "could not locate $SOURCE_UNDER_TEST" }
    return d
  }

  /**
   * A module with no Kotlin Multiplatform extension is never mistaken for the iOS app module.
   *
   * The positive direction is not unit-tested: it would need a whole KMP extension with a framework
   * binary, and the thing worth pinning is what a mock cannot give (that the binary is declared by the
   * consumer and is therefore final when this runs). See
   * [InterpreterCompilerGradlePlugin.ownsIosFrameworkBinary].
   */
  @Test
  fun `a project with no kotlin extension does not own an iOS framework binary`() {
    val plain = ProjectBuilder.builder().withProjectDir(tmp.newFolder("plain")).build()
    assertFalse(
      "a bare project must never trigger project-wide propagation",
      InterpreterCompilerGradlePlugin.ownsIosFrameworkBinary(plain),
    )
  }

  /**
   * An incomplete klib closure must read as "this module has no delta topology", not as a build error.
   *
   * HotSwan's iOS runtime scopes its declared dependencies `compileOnly` (so applying the plugin cannot
   * move the consumer's Compose version), so a leaf module may fail to resolve one of them. The three
   * things the sentence must carry are asserted separately, because merely mentioning the missing library
   * names no action.
   */
  @Test
  fun `an incomplete closure is explained as expected outside the app module, with the fallback named`() {
    val reason = iosIncompleteClosureReason(
      mapOf(
        "com.github.skydoves.compose.hotswan:interpreter-runtime-ios" to
          listOf("org.jetbrains.kotlinx:kotlinx-serialization-json"),
      ),
    )
    assertTrue("it must name the library and what it needs — got: $reason", "interpreter-runtime-ios needs org.jetbrains.kotlinx:kotlinx-serialization-json" in reason)
    assertTrue("it must say this is expected outside the app module — got: $reason", "expected outside the app module" in reason)
    assertTrue("it must name the fallback, or the user cannot tell what happens now — got: $reason", "full reload" in reason)
    assertTrue("it must say the ordinary build is untouched — got: $reason", "ordinary build is unaffected" in reason)
  }

  /**
   * Every "this module cannot have a topology" condition must be the skippable type, not a bare failure.
   *
   * The topology is the simulator default, so these tasks exist on every module of every consumer,
   * including ones that can never build one. A `GradleException` there breaks a build over a feature the
   * user never asked for. The type is the contract, so it is asserted on the type, and on the sentence
   * carrying the fallback.
   */
  @Test
  fun `a module whose compilation produced no klib skips by name instead of failing the build`() {
    val thrown = runCatching {
      iosDynamicCacheDriver(
        appKlibFiles = emptySet(),
        klibFiles = emptySet(),
        cacheRoot = tmp.newFolder("cache-root"),
        targetName = "iosSimulatorArm64",
        stubFrameworkDir = null,
        konanHome = null,
        backendThreads = null,
        archiveExtractRoot = tmp.newFolder("extract-root"),
        info = {},
        log = {},
      )
    }.exceptionOrNull()
    assertTrue(
      "expected the skippable type, got ${thrown?.let { it::class.java.name }}: ${thrown?.message}",
      thrown is IosDynamicCacheUnavailable,
    )
    val reason = (thrown as IosDynamicCacheUnavailable).reason
    assertTrue("it must name the fallback — got: $reason", "full reload" in reason)
    assertTrue("it must say the ordinary build is untouched — got: $reason", "ordinary build is unaffected" in reason)
  }

  /**
   * The same rule for the other driver of that task: a build that never named it must not die on it.
   *
   * Packaging finalizes `embedAndSignAppleFrameworkForXcode`, and Xcode is not the only thing that runs
   * that task: IntelliJ's KMP "run iOS app" does too, without exporting `BUILT_PRODUCTS_DIR`.
   *
   * Asserted on the pair, because either half alone is the wrong contract: the skip is what keeps that
   * build green, and the failure is what keeps a typed invocation from silently doing nothing.
   */
  @Test
  fun `no app bundle skips a build that never named the task, and fails one that did`() {
    assertNull(
      "a finalizer-driven run with no Xcode environment must not throw",
      runCatching { packageTaskWithNoBundle(requestedByName = false) }.exceptionOrNull(),
    )
    val thrown = runCatching { packageTaskWithNoBundle(requestedByName = true) }.exceptionOrNull()
    assertTrue(
      "a typed invocation must still fail rather than no-op, got ${thrown?.let { it::class.java.name }}",
      thrown is org.gradle.api.GradleException,
    )
    val message = thrown?.message.orEmpty()
    assertTrue(
      "the failure must name the escape hatch, or the developer cannot act on it — got: $message",
      PROP_IOS_APP_BUNDLE in message,
    )
  }

  /** Both spellings Gradle accepts for a requested task, and nothing else. */
  @Test
  fun `the requested-by-name predicate matches a bare name and a project path only`() {
    val name = "hotswanIosDynamicCachePackageIosSimulatorArm64"
    assertTrue(IosDynamicFrameworkPackaging.packageTaskRequestedByName(listOf(name), name))
    assertTrue(IosDynamicFrameworkPackaging.packageTaskRequestedByName(listOf(" :shared:$name "), name))
    assertFalse(
      "the finalizer's own trigger is not a request for this task",
      IosDynamicFrameworkPackaging.packageTaskRequestedByName(
        listOf(":shared:embedAndSignAppleFrameworkForXcode"),
        name,
      ),
    )
    assertFalse(
      "a task whose name merely ends in ours is a different task",
      IosDynamicFrameworkPackaging.packageTaskRequestedByName(listOf("verify$name"), name),
    )
    assertFalse(IosDynamicFrameworkPackaging.packageTaskRequestedByName(emptyList(), name))
  }

  /** A package task with every input the no-bundle path reads, and none it does not. */
  private fun packageTaskWithNoBundle(requestedByName: Boolean) {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks.register(
      "pkg${if (requestedByName) "Named" else "Finalized"}",
      HotSwanIosDynamicCachePackageTask::class.java,
    ) { task ->
      task.cacheRoot.set(tmp.newFolder())
      task.requestedByName.set(requestedByName)
    }.get()
    task.packageBundle()
  }

  /** Many missing libraries must not produce an unreadable wall; the count carries the rest. */
  @Test
  fun `the explanation shows three libraries and counts the remainder`() {
    val reason = iosIncompleteClosureReason(
      (1..7).associate { "lib$it" to listOf("dep$it") },
    )
    assertTrue("expected a +4 more tail — got: $reason", "+4 more" in reason)
    assertFalse("the 7th library must not be spelled out — got: $reason", "lib7 needs" in reason)
  }

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  @Test
  fun `the delta task is its own id, never a rename of the warm-restart leg`() {
    // Both legs coexist: one relinks a framework, the other builds a per-file delta.
    assertEquals(
      "hotswanIosReloadDeltaIosSimulatorArm64",
      iosReloadDeltaTaskName("iosSimulatorArm64"),
    )
    assertFalse(
      iosReloadDeltaTaskName("iosSimulatorArm64") == iosReloadTaskName("iosSimulatorArm64"),
    )
  }

  // ── the delta joins the reload graph, and nothing consumes it ─────────────────────────────────

  @Test
  fun `the delta rides the LINK-FREE leg, never the one that already relinked`() {
    // The delta exists to remove the framework relink. The full `hotswanReload<Target>` task `dependsOn`s
    // the KN framework link, so producing a delta there would produce it after that cost is paid. It
    // also has to be the fast leg: that is the leg that decides to fall back, so the artifact must
    // already be on disk in the same Gradle invocation, with no second `gradlew` process.
    val edge = InterpreterCompilerGradlePlugin.iosDeltaReloadGraphEdge(
      ":app:shared",
      "iosSimulatorArm64",
    )
    assertEquals("hotswanReloadIosSimulatorArm64Fast", edge.reloadTaskName)
    assertEquals(iosFastReloadTaskName("iosSimulatorArm64"), edge.reloadTaskName)
    assertFalse(
      "attaching it to the full leg would build the delta after the relink it replaces",
      edge.reloadTaskName == iosReloadTaskName("iosSimulatorArm64"),
    )
    assertEquals(iosReloadDeltaTaskName("iosSimulatorArm64"), edge.deltaTaskName)
  }

  @Test
  fun `the cost hand-off key is the delta task's own gradle path, on both sides`() {
    // The delta task records what it spent under `path`; the reload task reads it back through
    // `deltaStageKey`. Deriving the two independently is how a producer and a reader silently stop
    // meeting, so one value feeds both, and this pins that it really is the Gradle path.
    assertEquals(
      ":app:shared:hotswanIosReloadDeltaIosSimulatorArm64",
      InterpreterCompilerGradlePlugin.iosDeltaReloadGraphEdge(":app:shared", "iosSimulatorArm64")
        .stageKey,
    )
    // `Project.path` is `:` for the root project; a naive concat yields `::hotswanIosReloadDelta...`,
    // which matches no task path and would silently report no delta cost at all.
    assertEquals(
      ":hotswanIosReloadDeltaIosSimulatorArm64",
      InterpreterCompilerGradlePlugin.iosDeltaReloadGraphEdge(":", "iosSimulatorArm64").stageKey,
    )
  }

  @Test
  fun `the edge is declared INSIDE the dynamic-cache gate, so OFF registers nothing`() {
    // Flag off means a byte-identical task graph, pinned rather than asserted. The structural guarantee
    // is that every line wiring the delta into the reload graph lives inside
    // `registerIosDynamicCacheForTarget`, reachable only through `registerIosDynamicCacheLeg`'s gate.
    // Moving the wiring one function outwards, into the always-registered fast leg, must fail here.
    val code = pluginCode()
    val wiring = "iosDeltaReloadGraphEdge(project.path, targetName)"
    assertEquals(
      "the edge must be built exactly once, and only there",
      1,
      Regex(Regex.escape(wiring)).findAll(code).count(),
    )
    val gated = functionBody(code, "private fun registerIosDynamicCacheForTarget")
    assertTrue("the edge is built inside the gated registration", gated.contains(wiring))
    // There is no `task.dependsOn(deltaTask)`: an unconditional upstream would already have run by the
    // time anything could decline it. What must still live inside the gate is everything the lazy build
    // reads, or the flag-off graph would move.
    assertFalse("the unconditional upstream edge must not come back", code.contains("task.dependsOn(deltaTask)"))
    for (wired in LAZY_DELTA_WIRING) {
      assertTrue("`$wired` must be set inside the gated registration", gated.contains(wired))
    }
  }

  @Test
  fun `the packaging step runs itself from Xcode's own hook, and only from inside the gate`() {
    // Packaging must run as part of the Xcode build without the developer typing its name or finding the
    // DerivedData path for `-PhotswanIosAppBundle`. `xcodebuild` alone does not put a loadable dynamic
    // framework in the bundle (its embed leaves the previous one in place), so a bundle built without
    // this step is one no delta can ever load.
    val code = pluginCode()
    val gated = functionBody(code, "private fun registerIosDynamicCacheForTarget")
    assertTrue(
      "the hook is the EMBED task — the one the Xcode script phase actually runs",
      gated.contains("it.name == XCODE_EMBED_AND_SIGN_TASK_NAME"),
    )
    assertTrue(
      "…and it must be `finalizedBy`, not `dependsOn`: KGP's embed copies its own unrelocated framework " +
        "over ours, so packaging BEFORE it would be undone",
      gated.contains("embed -> embed.finalizedBy(packageTask)"),
    )
    // Both registrations are needed. `configureEach` defers to realization, and KGP creates and realizes
    // this task before the framework binary whose configuration block registers the hook, so with only
    // the lazy half there is no later realization to defer to and the finalizer edge is absent.
    assertTrue(
      "the lazy half, for invocation orders where the task is created later",
      gated.contains(".matching { it.name == XCODE_EMBED_AND_SIGN_TASK_NAME } .configureEach(hookEmbed)") ||
        gated.contains("configureEach(hookEmbed)"),
    )
    assertTrue(
      "…and the half that reaches a task that ALREADY exists, which is the Xcode case",
      gated.contains("if (XCODE_EMBED_AND_SIGN_TASK_NAME in project.tasks.names) { project.tasks.named(XCODE_EMBED_AND_SIGN_TASK_NAME).configure(hookEmbed) }"),
    )
    assertEquals(
      "the embed name is a constant, not a literal typed twice",
      "embedAndSignAppleFrameworkForXcode",
      InterpreterCompilerGradlePlugin.XCODE_EMBED_AND_SIGN_TASK_NAME,
    )
    assertTrue(
      "Xcode's variables reach the task as an INPUT, so they are obtained at execution and cannot " +
        "become a configuration-cache input",
      gated.contains("task.buildEnvironment.put(name, project.providers.environmentVariable(name).orElse(\"\"))"),
    )
    for (name in listOf("BUILT_PRODUCTS_DIR", "TARGET_BUILD_DIR", "WRAPPER_NAME", "PLATFORM_NAME", "SDK_NAME", "CONFIGURATION")) {
      assertTrue(
        "`$name` is one of the facts the step needs",
        name in InterpreterCompilerGradlePlugin.XCODE_BUNDLE_ENVIRONMENT,
      )
    }
    // ...and the whole thing stays inside the flag gate, so a flag-off Xcode build is untouched.
    assertEquals(
      "one hook, declared once, and only inside the gated registration",
      1,
      Regex(Regex.escape("finalizedBy(packageTask)")).findAll(code).count(),
    )
    assertTrue("…and the stage key with it", gated.contains("task.deltaStageKey.set(edge.stageKey)"))
    val alwaysOn = functionBody(code, "private fun registerIosFastReloadForTarget")
    assertFalse(
      "the ALWAYS-registered fast leg must not know about the delta: that is the flag-off path",
      alwaysOn.contains("delta") || alwaysOn.contains("Delta"),
    )
  }

  @Test
  fun `the GATE ITSELF, which nothing else in this suite could reach`() {
    // Every other assertion here pins where the wiring lives; this pins that the gate in front of it
    // actually opens and shuts. The topology defaults to on, so the direction that must never be missed
    // is someone trying to turn it off.
    for (open in listOf(null, "", "true", "TRUE", " true ", "1", "yes", "on", "wat")) {
      assertTrue(
        "`$open` must leave the dynamic-cache leg at its default (ON)",
        InterpreterCompilerGradlePlugin.iosDynamicCacheGateOpen(open),
      )
    }
    // Every spelling a developer would reach for to switch it off has to work. Missing one means their
    // opt-out is silently ignored and they pay for a cold cache build they explicitly declined.
    for (shut in listOf("false", "FALSE", "False", " false ", "0", "no", "NO", "off", "OFF")) {
      assertFalse(
        "`$shut` must close the dynamic-cache leg",
        InterpreterCompilerGradlePlugin.iosDynamicCacheGateOpen(shut),
      )
    }
    // And it has to be consulted first: a gate evaluated after the registrations is not a gate.
    val leg = functionBody(pluginCode(), "private fun registerIosDynamicCacheLeg")
    val gateAt = leg.indexOf("if (!iosDynamicCacheGateOpen(enabled)) return")
    assertTrue("the early return must still be the gate", gateAt > 0)
    assertTrue("nothing may be registered before it", gateAt < leg.indexOf("project.plugins.withId"))
    assertTrue(
      "…and the gated registration is reached only through it",
      gateAt < leg.indexOf("registerIosDynamicCacheForTarget("),
    )
    // Exactly two mentions repo-wide: this call and the declaration. A second caller would be a second
    // door, and the flag-off graph would depend on whoever added it having thought about the flag.
    assertEquals(
      "the gated registration must have exactly one caller",
      2,
      Regex(Regex.escape("registerIosDynamicCacheForTarget(")).findAll(pluginCode()).count(),
    )
  }

  @Test
  fun `the promotion gate is the DYNAMIC-CACHE flag AND the simulator, and nothing else`() {
    // Both halves are correctness, not tidiness. The promotion renames symbols inside the app's own
    // klib; that is sound only where the image the delta binds against was built from the same klib by
    // the same settings, which is exactly the dynamic-cache topology on the simulator. Opened anywhere
    // else, a delta would import `Foo$hs$...` from an image that exports `Foo`.
    val simOn = projectWithProperty("true")
    assertTrue(
      "iOS simulator + the exact flag opens it",
      InterpreterCompilerGradlePlugin.effectivePromoteFileLocalRefs(simOn, isIosSim = true),
    )
    assertFalse(
      "a NON-simulator target may not promote: the rename would land in the shipping device klib",
      InterpreterCompilerGradlePlugin.effectivePromoteFileLocalRefs(simOn, isIosSim = false),
    )
    // Promotion rides the same gate as the topology deliberately: the two are sound only together, so
    // they must never be able to disagree. That is the property pinned here, not a particular default.
    for (raw in listOf(null, "", "true", "TRUE", "1", "yes", "wat")) {
      val p = projectWithProperty(raw)
      assertEquals(
        "`$raw` — promotion must track the topology gate exactly, or a delta imports `Foo\$hs\$…` from " +
          "an image that exports `Foo`",
        InterpreterCompilerGradlePlugin.iosDynamicCacheGateOpen(raw),
        InterpreterCompilerGradlePlugin.effectivePromoteFileLocalRefs(p, isIosSim = true),
      )
    }
    for (shut in listOf("false", "0", "no", "off")) {
      val p = projectWithProperty(shut)
      assertFalse(
        "`$shut` turns the topology off, so promotion must go off with it",
        InterpreterCompilerGradlePlugin.effectivePromoteFileLocalRefs(p, isIosSim = true),
      )
      assertFalse(
        "…and a non-simulator target never promotes, whatever the flag says",
        InterpreterCompilerGradlePlugin.effectivePromoteFileLocalRefs(p, isIosSim = false),
      )
    }
  }

  @Test
  fun `the promotion gate is CONSULTED, not merely declared`() {
    // Every other assertion pins where a resolver lives; this pins that the compile actually asks it.
    // Replacing the call site with a literal `true`/`false` is invisible to a test that only reads the
    // resolver.
    val code = pluginCode()
    assertTrue(
      "the native compile args must be built FROM the resolver",
      code.contains("promoteFileLocalRefs = effectivePromoteFileLocalRefs(project, isIosSim)"),
    )
    assertTrue(
      "…and the plugin jar must be attached when promotion alone is on, or the option reaches a plugin " +
        "that is not on the classpath",
      code.contains("effectivePromoteFileLocalRefs(project, isIosSim)\n"),
    )
    assertTrue(
      "…and the promotion set is declared a compile output exactly when the pass that writes it runs",
      code.contains("residentSideEffectOutputs(isIosSim, promoteFileLocalRefs = effectivePromoteFileLocalRefs(project, isIosSim))"),
    )
    // The producer pays the adapter's memo re-init arm exactly when the adapter emits it, and the adapter
    // arms on this same gate, so the pre-plugin's `memoReinitArm` is a fourth consumer of the one resolver.
    assertTrue(
      "…and the producer's arm follows the same gate, or its streams pay an arm slot the compiled body lacks",
      code.contains("memoReinitArm = effectivePromoteFileLocalRefs(project, isIosSim = true)"),
    )
    assertEquals(
      "exactly four call sites (the args, the classpath attachment, the output declaration and the producer's memo " +
        "arm) plus the declaration",
      5,
      Regex(Regex.escape("effectivePromoteFileLocalRefs(")).findAll(code).count(),
    )
  }

  // ── the Xcode edge is target- and build-type-scoped ──────────────────────────────────────────────

  @Test
  fun `a DEVICE or RELEASE Xcode build never waits for the SIMULATOR dynamic framework`() {
    // A bare-marker predicate would put the simulator cache and dynamic framework tasks in the graph of
    // every Xcode environment, including `SDK_NAME=iphoneos` and Release builds, spending the simulator
    // cache closure on a framework the build never links. Device and Release builds must stay untouched.
    val sim = "IosSimulatorArm64"
    val debug = "Debug"
    val waits = { name: String ->
      InterpreterCompilerGradlePlugin.xcodeFrameworkTaskWaitsForDynamicFramework(name, sim, debug)
    }

    // The per-target half KGP names with the target appended: this is what must carry the edge.
    assertTrue(waits("assembleDebugAppleFrameworkForXcodeIosSimulatorArm64"))
    assertTrue(waits("symbolicLinkToAssembleDebugAppleFrameworkForXcodeIosSimulatorArm64"))
    assertTrue(waits("copyDsymForAssembleDebugAppleFrameworkForXcodeIosSimulatorArm64"))

    // The device target, same build type.
    assertFalse(
      "a device Xcode build links iosArm64 and must not build the simulator cache closure",
      waits("assembleDebugAppleFrameworkForXcodeIosArm64"),
    )
    assertFalse(waits("symbolicLinkToAssembleDebugAppleFrameworkForXcodeIosArm64"))

    // Release, on both targets. The dynamic-framework task exists only for the Debug binary and writes
    // over its output directory, so a Release assemble of the same target must not wait for it either.
    assertFalse(waits("assembleReleaseAppleFrameworkForXcodeIosSimulatorArm64"))
    assertFalse(waits("assembleReleaseAppleFrameworkForXcodeIosArm64"))

    // The suffix-less, Xcode-driven half. It is deliberately not wired: it already depends on the
    // per-target half of whichever target the Xcode environment selected, so wiring the suffixed half is
    // necessary and sufficient, and this plugin never has to read
    // `SDK_NAME`/`CONFIGURATION` to know which build it is in.
    assertFalse(waits("embedAndSignAppleFrameworkForXcode"))
    assertFalse(waits("validateArchitecturesForEmbedAndSignAppleFrameworkForXcode"))
    assertFalse(waits("copyDsymForEmbedAndSignAppleFrameworkForXcode"))

    // And nothing outside KGP's Xcode integration, however Xcode-ish the name looks.
    assertFalse(waits("linkDebugFrameworkIosSimulatorArm64"))
    assertFalse(waits("compileKotlinIosSimulatorArm64"))
    assertFalse(waits(""))

    // A second simulator target would be a different target: the suffix is compared, never contained,
    // or `...ForXcodeIosSimulatorArm64Extra` would answer for a framework it does not link.
    assertFalse(waits("assembleDebugAppleFrameworkForXcodeIosSimulatorArm64Extra"))
  }

  @Test
  fun `the Xcode edge is taken through the PREDICATE, not through the bare name marker`() {
    // A `matching { it.name.contains(XCODE_FRAMEWORK_TASK_MARKER) }` would pass every pure test here,
    // since the marker is a substring test. This pins the call site: the predicate is consulted, and the
    // marker is not usable as a `matching` lambda on its own.
    val code = pluginCode()
    assertTrue(
      "the Xcode tasks must be selected by the scoped predicate",
      code.contains(
        ".matching { xcodeFrameworkTaskWaitsForDynamicFramework(it.name, targetCap, buildTypeCap) }",
      ),
    )
    assertFalse(
      "the bare marker may never be a task-selection predicate again",
      code.contains("matching { it.name.contains(XCODE_FRAMEWORK_TASK_MARKER) }"),
    )
    // The build type comes from the framework binary this task was registered for, so it cannot drift
    // away from `HotSwanIosDynamicFrameworkTask`'s own DEBUG-only registration.
    assertTrue(
      code.contains(
        "val buildTypeCap = framework.buildType.name.lowercase().replaceFirstChar { it.uppercase() }",
      ),
    )
    assertEquals(
      "exactly one call site plus the declaration",
      2,
      Regex(Regex.escape("xcodeFrameworkTaskWaitsForDynamicFramework(")).findAll(code).count(),
    )
  }

  @Test
  fun `the delta never depends on the cache closure it needs`() {
    // Deliberate: the dylib closure is expensive to build cold and on every app-module change, so
    // `dependsOn(cacheTask)` would spend, on every save, far more than the relink this tier exists to
    // remove. It is built once by the app's Xcode build (the only build that can package it into the
    // bundle anyway), and a reload that finds it missing refuses by name instead of failing.
    val delta = functionBody(pluginCode(), "private fun registerIosDynamicCacheForTarget")
      .substringAfter("HotSwanIosReloadDeltaTask::class.java")
      .substringBefore("iosDeltaReloadGraphEdge")
    assertTrue("the compile is the only edge it needs", delta.contains("task.dependsOn(compilation."))
    assertFalse("…and the cache closure is explicitly NOT one", delta.contains("dependsOn(cacheTask)"))
  }

  @Test
  fun `the gate properties carry no dot, so Xcode's build phase can hand them down`() {
    // Xcode invokes Gradle from a shell script; only a dot-free property name survives the
    // `ORG_GRADLE_PROJECT_<name>` environment-variable form.
    for (property in listOf(PROP_IOS_DYNAMIC_CACHE, PROP_IOS_APP_BUNDLE, PROP_IOS_DELTA_DECLS)) {
      assertFalse(property, property.contains('.'))
      assertTrue(property, property.startsWith("hotswan"))
    }
  }

  @Test
  fun `the delta declarations reach both readers from the one property, and only on iOS-simulator`() {
    // One property, read twice on purpose: the app module's compile needs it (to generate the entry)
    // and the delta task needs it (to know what it is shipping). Deriving them separately is how a
    // delta gets built from a klib that carries no entry, a green build the device refuses.
    //
    // And it is iOS-simulator only. The entry has a fixed CallableId and a fixed containing-file
    // name, so generating it into a second target's compile of the same sources is the
    // two-klib-files-with-one-identity failure the exit registrar documents, and it would put a
    // dev-only install entry into the shipping iosArm64 klib.
    val dir = tmp.newFolder("consumer")
    java.io.File(dir, "gradle.properties")
      .writeText("$PROP_IOS_DELTA_DECLS=com.example.app.App();o.p.Q(kotlin.Int)\n")
    val project = ProjectBuilder.builder().withProjectDir(dir).build()

    assertEquals(
      listOf("com.example.app.App()", "o.p.Q(kotlin.Int)"),
      InterpreterCompilerGradlePlugin.deltaInstallDeclsOf(project),
    )
    assertEquals(
      InterpreterCompilerGradlePlugin.deltaInstallDeclsOf(project),
      InterpreterCompilerGradlePlugin.effectiveDeltaInstallDecls(project, isIosSim = true),
    )
    assertEquals(
      emptyList<String>(),
      InterpreterCompilerGradlePlugin.effectiveDeltaInstallDecls(project, isIosSim = false),
    )
  }

  @Test
  fun `a project that never asks for a delta carries no delta option`() {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder("plain")).build()
    assertEquals(emptyList<String>(), InterpreterCompilerGradlePlugin.deltaInstallDeclsOf(project))
  }

  @Test
  fun `the app's debug dylib is found rather than configured`() {
    // An image re-linked outside Xcode is unsigned, and dyld rejects it with "Trying to load an
    // unsigned library"; signing the bundle alone does not fix it.
    val bundle = tmp.newFolder("Example.app")
    assertNull(IosDynamicFrameworkPackaging.debugDylibOf(bundle))
    java.io.File(bundle, "Example").writeBytes(ByteArray(4))
    java.io.File(bundle, "Example.debug.dylib").writeBytes(ByteArray(8))
    assertEquals("Example.debug.dylib", IosDynamicFrameworkPackaging.debugDylibOf(bundle)?.name)
  }

  @Test
  fun `host-framework stubs ship with the closure, or the bundle only runs on the build machine`() {
    // A dynamic cache binds a cinterop klib's `-framework X` against the generated stub at cache
    // build time and records its absolute build path, e.g.
    // `.../build/hotswan-ios-stubs/.../FirebaseMessaging.framework/FirebaseMessaging`.
    val stubs = tmp.newFolder("hotswan-ios-stubs")
    val framework = java.io.File(stubs, "FirebaseMessaging.framework").apply { mkdirs() }
    java.io.File(framework, "FirebaseMessaging").writeBytes(ByteArray(16))
    java.io.File(stubs, "Empty.framework").mkdirs() // a framework directory with no binary
    java.io.File(stubs, "notes.txt").writeText("x")

    val found = IosDynamicFrameworkPackaging.stubBinariesOf(stubs)
    assertEquals(listOf("FirebaseMessaging"), found.map { it.name })
    assertTrue(IosDynamicFrameworkPackaging.stubBinariesOf(null).isEmpty())
  }

  @Test
  fun `the debug dylib is signed after the nested code and before the bundle`() {
    val layout = IosDynamicCacheLayout(tmp.root)
    val bin = java.io.File(layout.deps, "stdlib-cache/bin").apply { mkdirs() }
    val cache = java.io.File(bin, "libstdlib-cache.dylib").apply { writeBytes(ByteArray(4)) }
    val bundle = tmp.newFolder("Example.app")
    val debugDylib = java.io.File(bundle, "Example.debug.dylib").apply { writeBytes(ByteArray(8)) }
    val framework = tmp.newFolder("shared.framework")

    val order = IosDynamicFrameworkPackaging
      .plan(bundle, framework, listOf(cache), debugDylib)
      .signOrder
    assertTrue(order.indexOf(debugDylib) > order.indexOfFirst { it.name == cache.name })
    assertEquals("the bundle seal is last", bundle, order.last())
  }

  // ── helpers (mirror IosStageTimingTest) ─────────────────────────────────────────────────────

  /**
   * The dynamic framework must take its path from KGP's link task, never from an eager
   * `framework.outputFile`.
   *
   * The enclosing `configureEach` runs before the consumer's own `binaries.framework { ... }` body (the
   * `isStatic` note in that same block depends on this), and `Framework.baseName` defaults to the project
   * name. An eager read snapshots `<projectName>.framework` and silently discards a `baseName` set
   * afterwards (module `shared` with `baseName = "Shared"` would link `shared.framework` and Xcode fails
   * to resolve module `Shared`). No unit test over task inputs can see the ordering, so the read site is
   * pinned.
   */
  @Test
  fun `the dynamic framework path comes from the link task, not an eager outputFile read`() {
    val code = pluginCode()
    val at = code.indexOf("hotswanIosDynamicFramework$")
    assertTrue("the dynamic-framework registration was not found", at > 0)
    val block = code.substring(at, minOf(code.length, at + 1600))

    assertTrue(
      "the framework directory must be derived from `framework.linkTaskProvider`, whose output is\n" +
        "resolved after the consumer's block and is configuration-cache-safe:\n$block",
      Regex("linkTaskProvider\\s*\\.\\s*flatMap").containsMatchIn(block),
    )
    assertFalse(
      "`framework.outputFile` must NOT be read eagerly in this block: `baseName` defaults to the\n" +
        "project name and the consumer's `binaries.framework { baseName = … }` has not run yet, so the\n" +
        "snapshot points at the wrong `.framework` and Xcode cannot resolve the module.\n$block",
      Regex("val\\s+\\w+\\s*=\\s*framework\\.outputFile").containsMatchIn(block),
    )
  }

  // ── two Debug frameworks in one module: determined, then refused by name ─────────────────────────
  //
  // `binaries.withType(Framework).configureEach` configures every Debug framework. Whether delta
  // packaging then targets the right one is established here in two halves, and the second is why the
  // answer is a refusal.

  @Test
  fun `the dynamic framework task is keyed on the TARGET, so a second DEBUG framework collides`() {
    val code = pluginCode()
    val at = code.indexOf("hotswanIosDynamicFramework$")
    assertTrue("the dynamic-framework registration was not found", at > 0)
    val block = code.substring(at, minOf(code.length, at + 700))

    // Half one. The name carries the target and nothing about the framework, so a module with two Debug
    // frameworks on one target reaches an already-taken name on the second.
    assertTrue(
      "the registered name must be `hotswanIosDynamicFramework<Target>`:\n$block",
      block.contains("hotswanIosDynamicFramework\u0024targetCap\""),
    )
    assertFalse(
      "…and it must NOT be per-framework — if it ever becomes so, this whole item is re-opened and the " +
        "refusal below is wrong:\n$block",
      block.contains("hotswanIosDynamicFramework\u0024{framework") ||
        block.contains("hotswanIosDynamicFramework\u0024frameworkCap"),
    )
    assertTrue(
      "the collision is decided by a name lookup, which is what makes the SECOND framework a no-op",
      block.contains("if (frameworkTaskName in project.tasks.names)"),
    )
  }

  @Test
  fun `the Xcode wiring cannot tell two DEBUG frameworks apart`() {
    // Half two, and the reason this is a refusal. The predicate matches on target and build type only, so
    // the ignored framework's Xcode assemble task is still made to wait for a dynamic framework that is
    // written into the other framework's output directory and that it will never embed.
    val bound = "assembleSharedDebugAppleFrameworkForXcodeIosSimulatorArm64"
    val ignored = "assembleWidgetDebugAppleFrameworkForXcodeIosSimulatorArm64"
    assertTrue(
      "the bound framework's Xcode task waits, as designed",
      xcodeFrameworkTaskWaitsForDynamicFramework(bound, "IosSimulatorArm64", "Debug"),
    )
    assertTrue(
      "and so does a DIFFERENT framework's — the predicate is blind to the framework name, so " +
        "the second framework gets the dependency but never the artifact",
      xcodeFrameworkTaskWaitsForDynamicFramework(ignored, "IosSimulatorArm64", "Debug"),
    )
  }

  @Test
  fun `a second DEBUG framework is refused BY NAME rather than skipped in silence`() {
    val code = pluginCode()
    val at = code.indexOf("if (frameworkTaskName in project.tasks.names)")
    assertTrue("the duplicate guard was not found", at > 0)
    val block = code.substring(at, minOf(code.length, at + 500))
    assertTrue(
      "the duplicate path must WARN, naming the frameworks — a bare " +
        "`return@configureEach` would leave the choice of framework invisible:\n$block",
      block.contains("iosMultipleDebugFrameworksWarning"),
    )
  }

  @Test
  fun `the refusal names both frameworks and says what still works`() {
    val message = iosMultipleDebugFrameworksWarning(
      targetName = "iosSimulatorArm64",
      boundFrameworkName = "shared",
      ignoredFrameworkName = "widget",
    )
    assertTrue("names the target", message.contains("iosSimulatorArm64"))
    assertTrue("names the one it bound to", message.contains("'shared'"))
    assertTrue("names the one it did not", message.contains("'widget'"))
    assertTrue(
      "says WHICH ONE WINS, because the answer — declaration order — is not visible from outside",
      message.contains("first one declared"),
    )
    assertTrue(
      "and must not imply the ignored framework is broken: it links exactly as it would without HotSwan",
      message.contains("links exactly as it would without this plugin"),
    )
    assertTrue("says what the user can do about it", message.contains("own module"))
  }

  /**
   * What an Xcode build links is kept by a finalizer of the embed task. Not the link task: the IDE's link
   * pre-warm runs it after the install, so a capture there would describe a build nobody installed and replace the
   * one that was. Not an action on the embed: KGP skips the embed for a static framework, and a skipped task runs
   * no action.
   */
  @Test
  fun `the Xcode build's capture is a finalizer of the embed task, keeping the whole linked manifest set`() {
    val code = pluginCode()
    val apply = functionBody(code, "override fun apply(target: Project)")
    assertTrue("registered from apply(): $apply", apply.contains("registerIosXcodeBuildManifestCapture(target)"))
    val capture = functionBody(code, "private fun registerIosXcodeBuildManifestCapture")
    assertTrue(
      "own module's manifest and every dependency module's published one, as files the action reads: $capture",
      capture.contains("task.manifestFiles.from(own)") &&
        capture.contains("val dependencies = iosDependencyManifests(project, OP_STREAM_MANIFEST_RELATIVE_PATH)") &&
        capture.contains("dependencies?.let { task.manifestFiles.from(it) }"),
    )
    assertFalse(
      "never a provider mapped from the files: Gradle refuses to read one before its producers (the dependency " +
        "modules' simulator compiles) ran, and a device build or an archive never runs them",
      capture.contains(".elements"),
    )
    assertTrue(
      capture.contains("project.tasks.register( IOS_XCODE_BUILD_CAPTURE_TASK_NAME, HotSwanIosXcodeBuildCaptureTask::class.java, )"),
    )
    assertTrue("a finalizer, which runs even when KGP skips the embed", capture.contains("embed -> embed.finalizedBy(captureTask)"))
    assertTrue(capture.contains(".matching { it.name == XCODE_EMBED_AND_SIGN_TASK_NAME }.configureEach(hook)"))
    assertTrue(
      capture.contains(
        "if (XCODE_EMBED_AND_SIGN_TASK_NAME in project.tasks.names) { project.tasks.named(XCODE_EMBED_AND_SIGN_TASK_NAME).configure(hook) }",
      ),
    )
    assertTrue("never an action on the embed, which a skip would drop", !capture.contains("doLast") && !capture.contains("doFirst"))
    assertTrue("never the link task", !capture.contains("linkTaskProvider"))
  }

  /**
   * The plugin's code, comment lines and trailing comments removed, so a KDoc that describes the
   * wiring cannot stand in for the wiring, and a `// deliberately not dependsOn(cacheTask)` note
   * cannot satisfy an assertion about what the code does.
   */
  private fun pluginCode(): String {
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    var source: java.io.File? = null
    while (dir != null && source == null) {
      source = java.io.File(dir, PLUGIN_SOURCE_REL).takeIf { it.isFile }
        ?: java.io.File(dir, "interpreter-compiler-gradle/$PLUGIN_SOURCE_REL").takeIf { it.isFile }
      dir = dir.parentFile
    }
    assertTrue(
      "InterpreterCompilerGradlePlugin.kt not found from user.dir=${System.getProperty("user.dir")}",
      source != null,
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

  /**
   * A project whose `gradle.properties` really carries `-PhotswanIosDynamicCache`, or does not.
   *
   * Through the file and not `extraProperties`, because `providers.gradleProperty` (which the
   * production resolver calls) reads Gradle properties and does not see an extra property. A test that
   * seeded `ext` would pass for the wrong reason on the `false` cases and fail on the `true` one.
   */
  private fun projectWithProperty(value: String?): org.gradle.api.Project {
    val dir = tmp.newFolder()
    if (value != null) java.io.File(dir, "gradle.properties").writeText("$PROP_IOS_DYNAMIC_CACHE=$value\n")
    return ProjectBuilder.builder().withProjectDir(dir).build()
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

    /**
     * Everything the lazy delta build reads off the reload task, all of it set at the one flag-gated site.
     * Any of these escaping the gate would put the tier's inputs on the flag-off graph.
     */
    val LAZY_DELTA_WIRING = listOf(
      "task.deltaStageKey.set(edge.stageKey)",
      "task.deltaFile.set(",
      "task.deltaFreshnessInputs.from(compilation.output.classesDirs)",
      "task.deltaKlibFiles.from(compilation.compileDependencyFiles)",
      "task.dependsOn(compilation.output.classesDirs, compilation.compileDependencyFiles)",
      "task.deltaCacheRoot.set(cacheRoot)",
      "task.deltaTargetName.set(targetName)",
      "task.deltaStubFrameworkDir.set(stubDir)",
      "task.deltaBackendThreads.set(IOS_DYNAMIC_CACHE_BACKEND_THREADS)",
      "task.deltaInstallDecls.set(",
    )
  }
}

private const val SOURCE_UNDER_TEST: String =
  "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/IosDeltaDeclsDerivation.kt"

private const val DRIVER_SOURCE: String =
  "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/IosDynamicCacheDriver.kt"
