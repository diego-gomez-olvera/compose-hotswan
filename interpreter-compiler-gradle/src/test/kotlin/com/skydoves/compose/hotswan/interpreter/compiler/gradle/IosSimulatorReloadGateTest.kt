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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.IOS_RUNTIME_QUALIFIED_KOTLIN_LINES
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.MIN_IOS_RUNTIME_KOTLIN_MAJOR
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.MIN_IOS_RUNTIME_KOTLIN_MINOR
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.injectM0PrologueCompilerArgs
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.injectM0PrologueCompilerArgsIfEnabled
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.injectM0PrologueEnabled
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosFastReloadTaskName
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosPromoteRememberEnabled
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosReloadTaskName
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosRememberPromoteCompilerArgs
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosRememberPromoteCompilerArgsIfEnabled
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosRuntimeVersionFor
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.isHotswanIosRuntimeTarget
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.isIosSimulatorReloadTarget
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.nativeHotReloadCompilerArgs
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.opStreamManifestCompilerArgsIfEnabled
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.qualifyIosRuntimeVersion
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.shouldInstrumentPlatform
import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Pins the iOS-simulator warm-restart hot-reload leg, the additive KMP-native path
 * ([InterpreterCompilerGradlePlugin.registerIosSimulatorReloadLeg] + [HotReloadIosStubTask] /
 * [HotReloadIosTask]).
 *
 * The full `apply(Project)` and a live KMP `KotlinNativeTarget` cannot run in this module's unit-test
 * JVM (AGP/KGP are `compileOnly`, and a native target isn't constructible), the same harness limitation
 * [InterpreterDesktopPlatformGateTest] and [PrePassPlatformGateTest] document. So the decision logic is
 * extracted to pure functions and asserted directly:
 *
 *  1. the target gate ([isIosSimulatorReloadTarget]): iOS simulator only, not android/jvm/js/wasm/common
 *     and not the device `iosArm64`;
 *  2. the reload task name ([iosReloadTaskName]);
 *  3. the instrumentation invariant ([shouldInstrumentPlatform] stays `false` for native, so there is no
 *     dispatch stub on iOS);
 *  4. the stub machinery ([parseFrameworksFromLinkerOpts] / [frameworksFromKlibManifest] /
 *     [isSystemFramework] / [clangArchForTarget]).
 */
class IosSimulatorReloadGateTest {

  // ---- 1. target gate: iOS simulator accepted, everything else rejected ----

  @Test fun `iOS-simulator native targets are reload targets`() {
    assertTrue(isIosSimulatorReloadTarget(KotlinPlatformType.native, "iosSimulatorArm64"))
    // case-insensitive (the plugin lowercases the target name)
    assertTrue(isIosSimulatorReloadTarget(KotlinPlatformType.native, "IOSSIMULATORARM64"))
  }

  @Test fun `iosX64 is NOT a reload target - no interpreter-runtime-ios variant exists for it`() {
    // Compose Multiplatform no longer publishes an iosX64 artifact, so `:interpreter-runtime-ios`
    // cannot be built for the Intel simulator. Registering a reload leg (or attaching the iOS compiler
    // passes) for a target whose compile classpath cannot carry the runtime only ever produced a task
    // that could not work. Pinned so the reload set never drifts from what is publishable.
    assertFalse(
      "iosX64 has no :interpreter-runtime-ios variant — see IOS_RUNTIME_TARGET_NAMES",
      isIosSimulatorReloadTarget(KotlinPlatformType.native, "iosX64"),
    )
  }

  // ---- 1b. runtime-wire gate: the targets `:interpreter-runtime-ios` actually publishes ----

  @Test fun `the HotSwan iOS runtime is wired onto the two arm64 iOS targets only`() {
    // Must mirror `hotswan-ios/build.gradle.kts`. The device target is included even though it is not a
    // reload target: the app's single `shared.framework` is built per target and the Swift host
    // references the container in the device build too, so the export/api pair must span both.
    assertTrue(isHotswanIosRuntimeTarget(KotlinPlatformType.native, "iosSimulatorArm64"))
    assertTrue(isHotswanIosRuntimeTarget(KotlinPlatformType.native, "iosArm64"))
    assertTrue(isHotswanIosRuntimeTarget(KotlinPlatformType.native, "IOSARM64"))
  }

  @Test fun `iosX64 is NOT wired - this is what kept a 3-target iOS app from configuring at all`() {
    // The runtime must not be added to the shared `iosMainApi`, which every iOS target inherits: a module
    // declaring `iosX64() + iosArm64() + iosSimulatorArm64()` would then fail variant resolution for
    // 'ios_x64' on `transformCommonMainDependenciesMetadata` unless the user deleted `iosX64()`.
    assertFalse(isHotswanIosRuntimeTarget(KotlinPlatformType.native, "iosX64"))
  }

  // ---- 1c. runtime-wire matrix: which published KLIB variant a consumer's Kotlin can read ----

  @Test fun `a Kotlin 2_3_x consumer resolves the 2_3-built variant, not the default line`() {
    // The default-line runtime is built by Kotlin 2.4.x, which stamps `abi_version=2.4.0` into the KLIB
    // manifest, and a 2.3.x Kotlin/Native compiler only reads `abi_version <= 2.3.0`. The refusal happens
    // inside the KLIB resolver, so no compat shim can bridge it: HotSwan publishes a real 2.3-built variant
    // and points 2.3.x consumers at it.
    assertEquals("2.0.0-kotlin2.3-SNAPSHOT", iosRuntimeVersionFor("2.3.21", "2.0.0-SNAPSHOT"))
    assertEquals("2.0.0-kotlin2.3-SNAPSHOT", iosRuntimeVersionFor("2.3.0", "2.0.0-SNAPSHOT"))
    // The whole 2.3 line shares one variant: the patch component never reaches the ABI triple.
    assertEquals("2.0.0-kotlin2.3-SNAPSHOT", iosRuntimeVersionFor("2.3.30-RC", "2.0.0-SNAPSHOT"))
  }

  @Test fun `Kotlin 2_4 and newer resolve the PLAIN coordinate - byte-for-byte the pre-matrix wire`() {
    // The 2.4.x path must be completely unaffected by the matrix: a consumer at or above the default
    // line resolves exactly the coordinate it resolved before any of this existed. The refusal is
    // one-directional (a compiler accepts any ABI <= its own), so newer lines need no variant of
    // their own.
    for (v in listOf("2.4.0", "2.4.10", "2.5.0", "3.0.0")) {
      assertEquals(v, "2.0.0-SNAPSHOT", iosRuntimeVersionFor(v, "2.0.0-SNAPSHOT"))
    }
    // Two-digit minor must not compare as a string ("2.10" < "2.4" lexicographically).
    assertEquals("2.0.0-SNAPSHOT", iosRuntimeVersionFor("2.10.0", "2.0.0-SNAPSHOT"))
    // A qualifier is ignored: a 2.4.10 compiler stamps `abi_version=2.4.0`, so only major.minor counts.
    assertEquals("2.0.0-SNAPSHOT", iosRuntimeVersionFor("2.4.0-RC2", "2.0.0-SNAPSHOT"))
    assertEquals("2.0.0-SNAPSHOT", iosRuntimeVersionFor("2.4.20-Beta1", "2.0.0-SNAPSHOT"))
  }

  @Test fun `a Kotlin line with NO published variant stays inert rather than 404-ing`() {
    // HotSwan publishes for 2.3 and 2.4+; anything older gets `null` so the caller leaves iOS untouched
    // and says why. Pointing such a consumer at a `-kotlin2.0` coordinate that was never published would
    // trade an explained refusal for an unresolvable-dependency failure, which is strictly worse.
    assertNull(iosRuntimeVersionFor("2.2.20", "2.0.0-SNAPSHOT"))
    assertNull(iosRuntimeVersionFor("2.0.0", "2.0.0-SNAPSHOT"))
    assertNull(iosRuntimeVersionFor("1.9.24", "2.0.0-SNAPSHOT"))
  }

  @Test fun `an unparseable version FAILS OPEN onto the default line`() {
    // A version string KGP does not produce must never silently disable iOS for a consumer entitled to
    // it; failing open is exactly the pre-matrix behaviour, whereas failing closed would make HotSwan
    // mysteriously inert on some future Kotlin whose format we did not anticipate.
    for (v in listOf("", "main-SNAPSHOT", "2", "x.y.z")) {
      assertEquals(v, "2.0.0-SNAPSHOT", iosRuntimeVersionFor(v, "2.0.0-SNAPSHOT"))
    }
  }

  @Test fun `the qualifier goes BEFORE -SNAPSHOT so the result is still a snapshot`() {
    // `2.0.0-SNAPSHOT-kotlin2.3` is a plain release version as far as any Maven repository is concerned,
    // so it would never be re-resolved on a rebuild and could not be republished in place. The snapshot
    // marker must stay last.
    assertEquals("2.0.0-kotlin2.3-SNAPSHOT", qualifyIosRuntimeVersion("2.0.0-SNAPSHOT", "-kotlin2.3"))
    // A release version simply takes the suffix.
    assertEquals("2.0.0-beta05-kotlin2.3", qualifyIosRuntimeVersion("2.0.0-beta05", "-kotlin2.3"))
    assertEquals("2.0.0-kotlin2.3", qualifyIosRuntimeVersion("2.0.0", "-kotlin2.3"))
  }

  @Test fun `every qualified line is derivable from its own coordinate - the publish guard's rule`() {
    // `hotswan-ios/build.gradle.kts` derives the same qualifier from the Kotlin version it builds with
    // and fails the publish when it disagrees with `-PVERSION_NAME`. That cross-check only works if the
    // qualifier is recoverable from the coordinate, so pin the shape it greps for (`-kotlin<major>.<minor>`):
    // a one-sided rename would let a klib be published under a coordinate whose ABI it does not carry.
    for ((line, qualifier) in IOS_RUNTIME_QUALIFIED_KOTLIN_LINES) {
      assertEquals(line, "-kotlin$line", qualifier)
      assertTrue(
        "$qualifier must match the publish guard's regex",
        Regex("-kotlin\\d+\\.\\d+").matches(qualifier),
      )
    }
  }

  // ---- 1d. cross-build lockstep: the coordinate this plugin requests must be one that gets published --

  /**
   * The runtime matrix spans two Gradle builds that cannot share a constant, so the numbers tying them
   * together are duplicated by hand. `hotswan-ios/build.gradle.kts`'s guard only cross-checks its own
   * build, so without this test a lone `hotswanIosKotlinVersion` bump would publish an ABI under a
   * coordinate this plugin still hands to consumers of the old line.
   *
   * Reading the sibling build's `gradle.properties` and the release workflow as plain text is a
   * one-directional consistency assertion, not shared state, so it respects the separate-build boundary.
   */
  @Test fun `the publishing build and this plugin agree on the Kotlin matrix`() {
    val repoRoot = generateSequence(File(".").absoluteFile) { it.parentFile }
      .firstOrNull { File(it, "hotswan-ios/gradle.properties").isFile }
    assertTrue("could not locate the repo root from ${File(".").absolutePath}", repoRoot != null)

    fun props(path: String): Map<String, String> =
      File(repoRoot, path).readLines()
        .map { it.trim() }
        .filter { !it.startsWith("#") && it.contains('=') }
        .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }

    val iosProps = props("hotswan-ios/gradle.properties")
    val rootProps = props("gradle.properties")

    // 1. The line `hotswan-ios` builds by default must be the line this plugin sends 2.4+ consumers to.
    //    Bumping one without the other publishes e.g. an abi_version=2.5.0 klib under the plain
    //    coordinate while every 2.4.x consumer is still routed there, and it cannot read it.
    val defaultLine = "$MIN_IOS_RUNTIME_KOTLIN_MAJOR.$MIN_IOS_RUNTIME_KOTLIN_MINOR"
    for (key in listOf("hotswanIosKotlinVersion", "hotswanIosDefaultKotlinVersion")) {
      val version = iosProps[key]
      assertTrue("hotswan-ios/gradle.properties is missing `$key`", version != null)
      assertEquals(
        "`$key`=$version in hotswan-ios/gradle.properties must stay on the same Kotlin line as " +
          "MIN_IOS_RUNTIME_KOTLIN_MAJOR.MIN_IOS_RUNTIME_KOTLIN_MINOR",
        defaultLine,
        version!!.split('.').take(2).joinToString("."),
      )
    }

    // 2. Both builds must publish the same base version: the consumer's coordinate is built from this
    //    build's VERSION_NAME, but the artifact is published under `hotswan-ios`'s. If a release bumps
    //    only one, every iOS coordinate 404s.
    assertEquals(
      "gradle.properties and hotswan-ios/gradle.properties must declare the same VERSION_NAME",
      rootProps["VERSION_NAME"],
      iosProps["VERSION_NAME"],
    )

    // 3. Every qualified line this plugin can request must have a publish step that produces it.
    //    A map entry without a workflow step points those consumers at a 404, which
    //    [iosRuntimeVersionFor]'s own contract calls strictly worse than staying inert.
    val workflow = File(repoRoot, ".github/workflows/publish.yml").readText()
    for (line in IOS_RUNTIME_QUALIFIED_KOTLIN_LINES.keys) {
      assertTrue(
        "IOS_RUNTIME_QUALIFIED_KOTLIN_LINES offers Kotlin $line, but .github/workflows/publish.yml has " +
          "no `-PhotswanIosKotlinVersion=$line.` step to publish it",
        workflow.contains("-PhotswanIosKotlinVersion=$line."),
      )
    }

    // 4. ...and the local publish must cover exactly that same set.
    //
    //    Check 3 joins the offered lines to the workflow, i.e. to what reaches Maven Central.
    //    `scripts/publish-ios-runtime-lines.sh` instead publishes to mavenLocal from
    //    `hotswanIosExtraKotlinLines` in `hotswan-ios/gradle.properties`, so a line missing there would be
    //    silently absent locally. Set equality, because an extra entry spends a full Kotlin/Native publish
    //    on a coordinate `iosRuntimeVersionFor` never hands out.
    val extraLines = iosProps["hotswanIosExtraKotlinLines"].orEmpty()
      .split(',')
      .map { it.trim() }
      .filter { it.isNotEmpty() }
      .map { it.split('.').take(2).joinToString(".") }
      .toSet()
    assertEquals(
      "the plugin's qualified Kotlin lines and `hotswanIosExtraKotlinLines` in " +
        "hotswan-ios/gradle.properties must name the same set: the workflow publishes to Central from " +
        "its own steps, but scripts/publish-ios-runtime-lines.sh publishes to mavenLocal from this " +
        "property, and every local measurement resolves against mavenLocal",
      IOS_RUNTIME_QUALIFIED_KOTLIN_LINES.keys - defaultLine,
      extraLines,
    )
  }

  @Test fun `non-iOS and non-native targets are never wired`() {
    for (name in listOf("macosArm64", "linuxX64", "mingwX64", "watchosArm64", "tvosArm64")) {
      assertFalse(name, isHotswanIosRuntimeTarget(KotlinPlatformType.native, name))
    }
    assertFalse(isHotswanIosRuntimeTarget(KotlinPlatformType.androidJvm, "iosArm64"))
    assertFalse(isHotswanIosRuntimeTarget(KotlinPlatformType.jvm, "iosSimulatorArm64"))
  }

  @Test fun `the iOS DEVICE target is NOT a reload target (cannot dlopen an unsigned framework)`() {
    assertFalse(
      "iosArm64 is the physical-device target — a device can't dlopen an unsigned framework",
      isIosSimulatorReloadTarget(KotlinPlatformType.native, "iosArm64"),
    )
  }

  @Test fun `non-iOS native targets are NOT reload targets`() {
    for (name in listOf("macosArm64", "macosX64", "linuxX64", "mingwX64", "watchosSimulatorArm64")) {
      assertFalse("$name has no iOS-simulator container to deliver into", isIosSimulatorReloadTarget(KotlinPlatformType.native, name))
    }
  }

  @Test fun `android jvm js wasm common are NOT reload targets (even named like an ios target)`() {
    // The platformType must be `native`; a non-native platform is rejected regardless of name.
    assertFalse(isIosSimulatorReloadTarget(KotlinPlatformType.androidJvm, "debug"))
    assertFalse(isIosSimulatorReloadTarget(KotlinPlatformType.jvm, "main"))
    assertFalse(isIosSimulatorReloadTarget(KotlinPlatformType.js, "main"))
    assertFalse(isIosSimulatorReloadTarget(KotlinPlatformType.wasm, "main"))
    assertFalse(isIosSimulatorReloadTarget(KotlinPlatformType.common, "main"))
    assertFalse(isIosSimulatorReloadTarget(KotlinPlatformType.androidJvm, "iosSimulatorArm64"))
  }

  // ---- 2. reload task name ----

  @Test fun `reload task name is hotswanReload + capitalised target`() {
    assertEquals("hotswanReloadIosSimulatorArm64", iosReloadTaskName("iosSimulatorArm64"))
    assertEquals("hotswanReloadIosX64", iosReloadTaskName("iosX64"))
  }

  @Test fun `fast reload task name is the full reload task name plus a Fast suffix`() {
    // The link-free fast leg registers `hotswanReload<Target>Fast` (manifest+socket, no framework relink).
    assertEquals("hotswanReloadIosSimulatorArm64Fast", iosFastReloadTaskName("iosSimulatorArm64"))
    assertEquals("hotswanReloadIosX64Fast", iosFastReloadTaskName("iosX64"))
  }

  // ---- 3. instrumentation invariant: native stays uninstrumented (no dispatch stub on iOS) ----

  @Test fun `shouldInstrumentPlatform stays false for native ios-simulator (leg does NOT instrument)`() {
    // The iOS leg is a link+deliver step, not bytecode instrumentation (Kotlin/Native is
    // closed-world). This must remain false so KGP never enrols the interpreter compiler plugin
    // (nor the pre-pass) onto an iOS compilation.
    assertFalse(
      shouldInstrumentPlatform(
        platformType = KotlinPlatformType.native,
        compilationName = "main",
        targetName = "iossimulatorarm64",
        debugOnly = true,
        instrumentsDesktop = true,
        hasKmpAndroidLibraryPlugin = false,
        onlyDebugWorkRequested = true,
        profileableBuild = false,
        buildTypeVerdict = null,
      ),
    )
    assertFalse(
      shouldInstrumentPlatform(
        platformType = KotlinPlatformType.native,
        compilationName = "main",
        targetName = "iossimulatorarm64",
        debugOnly = false, // even with debugOnly off, native is never instrumented
        instrumentsDesktop = true,
        hasKmpAndroidLibraryPlugin = false,
        onlyDebugWorkRequested = true,
        profileableBuild = false,
        buildTypeVerdict = null,
      ),
    )
  }

  // ---- 3b. the iOS-sim `remember` → `rememberSaveable` promote-pass compiler args ----

  @Test fun `iosRememberPromoteCompilerArgs turns promote ON, key-wrap OFF, and orders before Compose`() {
    val args = iosRememberPromoteCompilerArgs()
    val pre = "com.github.skydoves.compose.hotswan.compiler.pre"
    val compose = "androidx.compose.compiler.plugins.kotlin"

    // `-P` and its payload are separate tokens (kotlinc reads the token after `-P`).
    fun optionValueAfterP(payloadContains: String): String? =
      args.zipWithNext().firstOrNull { (a, b) -> a == "-P" && b.contains(payloadContains) }?.second

    assertEquals("plugin:$pre:promoteRememberSaveable=true", optionValueAfterP("promoteRememberSaveable"))
    // key-wrap must be off on native (it trips the K/N back-end).
    assertEquals("plugin:$pre:enabled=false", optionValueAfterP("enabled"))
    // promote runs before Compose lowering, else there's no `remember` call left to rewrite.
    assertTrue(
      "must order the pre-plugin before the Compose compiler plugin",
      "-Xcompiler-plugin-order=$pre>$compose" in args,
    )
    // no stray main-plugin order edge on native (the main interpreter plugin is never on the iOS classpath).
    assertFalse(args.any { it.contains(">com.github.skydoves.compose.hotswan.compiler") && !it.contains(".pre>") })
  }

  /**
   * The typed-state kill switch rides the promote pass's own args: absent (on) by default, so the
   * default command line is the one above token for token, and `typedState=false` appears only when
   * the property turns it off.
   */
  @Test fun `the typed-state switch adds one token only when turned off`() {
    val pre = "com.github.skydoves.compose.hotswan.compiler.pre"
    assertFalse(iosRememberPromoteCompilerArgs().any { "typedState" in it })
    assertEquals(
      iosRememberPromoteCompilerArgs() + listOf("-P", "plugin:$pre:typedState=false"),
      iosRememberPromoteCompilerArgs(typedState = false),
    )
    assertEquals(iosRememberPromoteCompilerArgs(typedState = false), iosRememberPromoteCompilerArgsIfEnabled(true, typedState = false))
    assertEquals(emptyList<String>(), iosRememberPromoteCompilerArgsIfEnabled(false, typedState = false))
  }

  // ---- 3c. consumer opt-out for the promote pass ----

  @Test fun `promote args are emitted when ON and withheld entirely when opted out`() {
    // On (default): the full promote arg list; opted out: nothing from this builder. That is a statement
    // about this builder only, since the manifest pass can attach the same pre-plugin jar on its own;
    // what the compile ends up with is pinned by `IosOptOutNotInertTest`.
    assertEquals(iosRememberPromoteCompilerArgs(), iosRememberPromoteCompilerArgsIfEnabled(true))
    assertEquals(emptyList<String>(), iosRememberPromoteCompilerArgsIfEnabled(false))
  }

  // ---- 3d. op-stream manifest emission compiler args (default off) ----

  @Test fun `opStreamManifest args turn the pre-plugin flag ON before Compose, and are empty when OFF`() {
    val pre = "com.github.skydoves.compose.hotswan.compiler.pre"
    val compose = "androidx.compose.compiler.plugins.kotlin"

    // Off (the default): nothing (byte-identical to a build without the manifest pass).
    assertEquals(emptyList<String>(), opStreamManifestCompilerArgsIfEnabled(false))

    // On: `-P plugin:<pre>:emitOpStreamManifest=true` (separate `-P`/payload tokens) + run before Compose.
    val args = opStreamManifestCompilerArgsIfEnabled(true)
    fun optionValueAfterP(payloadContains: String): String? =
      args.zipWithNext().firstOrNull { (a, b) -> a == "-P" && b.contains(payloadContains) }?.second
    assertEquals("plugin:$pre:emitOpStreamManifest=true", optionValueAfterP("emitOpStreamManifest"))
    // ...and the key-wrap kill switch, because this pass attaches the pre-plugin jar on its own (the promote
    // pass may be opted out) and the pre-plugin's `enabled` defaults to true, which ICEs the K/N back-end.
    assertEquals("plugin:$pre:enabled=false", optionValueAfterP(":enabled="))
    assertTrue(
      "manifest pass must run BEFORE Compose lowering (producer matches pre-lowering source shapes)",
      "-Xcompiler-plugin-order=$pre>$compose" in args,
    )

    // The memo model rides the same list, and only when asked; the arm value is the caller's
    // `promoteFileLocalRefs`, sent both ways so a compile never inherits one from somewhere else.
    assertTrue(args.none { "memoSlots" in it || "memoReinitArm" in it })
    val armed = opStreamManifestCompilerArgsIfEnabled(true, memoSlots = true, memoReinitArm = true)
    assertTrue("plugin:$pre:memoSlots=true" in armed && "plugin:$pre:memoReinitArm=true" in armed)
    val unarmed = opStreamManifestCompilerArgsIfEnabled(true, memoSlots = true, memoReinitArm = false)
    assertTrue("plugin:$pre:memoSlots=true" in unarmed && "plugin:$pre:memoReinitArm=false" in unarmed)
    assertEquals(emptyList<String>(), opStreamManifestCompilerArgsIfEnabled(false, memoSlots = true, memoReinitArm = true))

    // The group keys ride with the memo model and never without it (a re-entered group needs its slots paid).
    assertTrue(armed.none { "groupKeys" in it })
    val keyed = opStreamManifestCompilerArgsIfEnabled(true, memoSlots = true, memoReinitArm = true, groupKeys = true)
    assertTrue("plugin:$pre:groupKeys=true" in keyed && "plugin:$pre:memoSlots=true" in keyed)
    assertTrue(opStreamManifestCompilerArgsIfEnabled(true, memoSlots = false, groupKeys = true).none { "groupKeys" in it })
    // Nor without the adapter's arm: it keys no memo site by its captures there, so a re-entered group's memo
    // slots would not be the model's.
    assertTrue(
      opStreamManifestCompilerArgsIfEnabled(true, memoSlots = true, memoReinitArm = false, groupKeys = true).none { "groupKeys" in it },
    )

    // The content wrap rides on its own, memo model or not, and only when asked.
    assertTrue(armed.none { "wrapContent" in it })
    assertTrue("plugin:$pre:wrapContent=true" in opStreamManifestCompilerArgsIfEnabled(true, wrapContent = true))
    assertTrue(
      "plugin:$pre:wrapContent=true" in
        opStreamManifestCompilerArgsIfEnabled(true, memoSlots = true, memoReinitArm = true, wrapContent = true),
    )
    assertEquals(emptyList<String>(), opStreamManifestCompilerArgsIfEnabled(false, wrapContent = true))

    // The inline wrap rides only with the memo model and the arm, as group keys do.
    val inlineWrapped = opStreamManifestCompilerArgsIfEnabled(true, memoSlots = true, memoReinitArm = true, inlineWrap = true)
    assertTrue("plugin:$pre:inlineWrap=true" in inlineWrapped && inlineWrapped.none { "groupKeys" in it })
    assertTrue(opStreamManifestCompilerArgsIfEnabled(true, memoSlots = false, inlineWrap = true).none { "inlineWrap" in it })
    assertTrue(
      opStreamManifestCompilerArgsIfEnabled(true, memoSlots = true, memoReinitArm = false, inlineWrap = true).none { "inlineWrap" in it },
    )

    // The layout keys ride on their own too.
    assertTrue(armed.none { "layoutKeys" in it })
    assertTrue("plugin:$pre:layoutKeys=true" in opStreamManifestCompilerArgsIfEnabled(true, layoutKeys = true))
    assertEquals(emptyList<String>(), opStreamManifestCompilerArgsIfEnabled(false, layoutKeys = true))
  }

  @Test fun `the every-capture memo keys ride the main plugin's line only to be turned off on a promoting compile`() {
    val main = InterpreterCompilerGradlePlugin.COMPILER_PLUGIN_ID
    fun args(every: Boolean, promote: Boolean) =
      nativeHotReloadCompilerArgs(true, true, true, false, emptyList(), promote, memoEveryCapture = every)
    assertTrue("off, promoting: the switch is sent", "plugin:$main:memoEveryCapture=false" in args(every = false, promote = true))
    assertTrue("on: nothing is sent, the plugin's default", args(every = true, promote = true).none { "memoEveryCapture" in it })
    assertTrue("no promotion, no arm, nothing to key", args(every = false, promote = false).none { "memoEveryCapture" in it })
  }

  @Test fun `iosPromoteRemember defaults ON and honours the consumer opt-out`() {
    val project = ProjectBuilder.builder().build()
    val ext = project.extensions.create(InterpreterExtension.EXTENSION_NAME, InterpreterExtension::class.java)
    ext.iosPromoteRemember.convention(true) // mirrors the plugin apply()'s convention seeding
    // default: promote pass attached.
    assertTrue("default must be ON", iosPromoteRememberEnabled(project))
    // explicit opt-out via `hotSwanCompiler { iosPromoteRemember.set(false) }`.
    ext.iosPromoteRemember.set(false)
    assertFalse("consumer opt-out must detach the promote pass", iosPromoteRememberEnabled(project))
  }

  @Test fun `iosPromoteRemember defaults ON when the extension is absent (never silently off)`() {
    // An edge-case KMP project without the extension: the resolver defaults on, never a silent skip.
    val project = ProjectBuilder.builder().build()
    assertTrue(iosPromoteRememberEnabled(project))
  }

  // ---- 3d (cont.). funKey prologue injection (KN Compose hot-reload spine) ----

  @Test fun `injectM0PrologueCompilerArgs turns injection ON and orders AFTER Compose`() {
    val args = injectM0PrologueCompilerArgs()
    val main = "com.github.skydoves.compose.hotswan.compiler"
    val compose = "androidx.compose.compiler.plugins.kotlin"

    // `-P` and its payload are separate tokens (kotlinc reads the token after `-P`).
    fun optionValueAfterP(payloadContains: String): String? =
      args.zipWithNext().firstOrNull { (a, b) -> a == "-P" && b.contains(payloadContains) }?.second

    assertEquals("plugin:$main:injectM0Prologue=true", optionValueAfterP("injectM0Prologue"))
    // The injector must run after Compose lowering so the prologue prepends before
    // `$composer.startRestartGroup(K)` (balanced) and the INV-1 sentinel sees the `$composer` param.
    assertTrue(
      "must order the Compose compiler plugin before the main interpreter plugin",
      "-Xcompiler-plugin-order=$compose>$main" in args,
    )
  }

  @Test fun `M0 prologue args are emitted when ON and withheld entirely when opted out`() {
    // On: the full arg list; off: nothing (no `-P …injectM0Prologue`, no plugin-order edge), so the
    // native compile is byte-identical to a build without the prologue pass.
    assertEquals(injectM0PrologueCompilerArgs(), injectM0PrologueCompilerArgsIfEnabled(true))
    assertEquals(emptyList<String>(), injectM0PrologueCompilerArgsIfEnabled(false))
  }

  @Test fun `injectM0Prologue defaults OFF and honours the consumer opt-in`() {
    val project = ProjectBuilder.builder().build()
    val ext = project.extensions.create(InterpreterExtension.EXTENSION_NAME, InterpreterExtension::class.java)
    ext.injectM0Prologue.convention(false) // mirrors the plugin apply()'s convention seeding
    // default: the prologue pass is detached (byte-identical to a build without it).
    assertFalse("default must be OFF", injectM0PrologueEnabled(project))
    // explicit opt-in via `hotSwanCompiler { injectM0Prologue.set(true) }`.
    ext.injectM0Prologue.set(true)
    assertTrue("consumer opt-in must attach the M0 pass", injectM0PrologueEnabled(project))
  }

  @Test fun `injectM0Prologue defaults OFF when the extension is absent (never silently on)`() {
    // An edge-case project without the extension: the resolver defaults off, never a silent injection.
    val project = ProjectBuilder.builder().build()
    assertFalse(injectM0PrologueEnabled(project))
  }

  // ---- 3e. the native hot-reload compiler-args hook (funKey prologue + reloadable adapter, folded) ----
  //
  // `nativeHotReloadCompilerArgs` is the function wired into KN `main` compiles
  // (`registerM0ProloguePass`). It folds the funKey-prologue and reloadable-adapter opt-ins into one
  // `freeCompilerArgs` list: each `-P plugin:<id>:<key>=true` payload is added only when its flag is on,
  // the single `-Xcompiler-plugin-order` edge (Compose before the hotswan main plugin) is emitted once
  // whenever any is on, and all-off yields an empty list. The standalone `injectM0PrologueCompilerArgs`
  // is its prologue-only shape.

  @Test fun `nativeHotReloadCompilerArgs with BOTH flags off injects nothing (empty, no plugin-order edge)`() {
    // Neither pass requested: the KN main compile carries no HotSwan flags at all (registerM0ProloguePass
    // also withholds the plugin jar then), byte-identical to a stock build.
    assertEquals(
      emptyList<String>(),
      nativeHotReloadCompilerArgs(m0PrologueEnabled = false, m1AdapterEnabled = false),
    )
  }

  @Test fun `nativeHotReloadCompilerArgs with only M0 emits the M0 prologue token + order edge (no M1)`() {
    val main = "com.github.skydoves.compose.hotswan.compiler"
    val compose = "androidx.compose.compiler.plugins.kotlin"
    val args = nativeHotReloadCompilerArgs(m0PrologueEnabled = true, m1AdapterEnabled = false)
    // Exact wire format: the `-P` and its `plugin:<id>:injectM0Prologue=true` payload are separate
    // tokens, then the single ordering edge.
    assertEquals(
      listOf(
        "-P",
        "plugin:$main:injectM0Prologue=true",
        "-Xcompiler-plugin-order=$compose>$main",
      ),
      args,
    )
    // no M1 adapter token leaks in when only M0 is requested.
    assertFalse("M1 adapter must NOT be requested when only M0 is on", args.any { it.contains("injectReloadAdapter") })
    // the hook's M0-only shape is exactly the standalone M0 arg list.
    assertEquals(injectM0PrologueCompilerArgs(), args)
  }

  @Test fun `nativeHotReloadCompilerArgs with only M1 emits the M1 adapter token + order edge (no M0)`() {
    val main = "com.github.skydoves.compose.hotswan.compiler"
    val compose = "androidx.compose.compiler.plugins.kotlin"
    val args = nativeHotReloadCompilerArgs(m0PrologueEnabled = false, m1AdapterEnabled = true)
    assertEquals(
      listOf(
        "-P",
        "plugin:$main:injectReloadAdapter=true",
        "-Xcompiler-plugin-order=$compose>$main",
      ),
      args,
    )
    // no M0 prologue token leaks in when only M1 is requested.
    assertFalse("M0 prologue must NOT be requested when only M1 is on", args.any { it.contains("injectM0Prologue") })
    // M1 also runs after Compose lowering, so the ordering edge is present even for M1-only.
    assertTrue("M1-only must still order Compose before the main plugin", "-Xcompiler-plugin-order=$compose>$main" in args)
  }

  @Test fun `nativeHotReloadCompilerArgs with BOTH on emits both tokens + a SINGLE order edge (M0 before M1)`() {
    val main = "com.github.skydoves.compose.hotswan.compiler"
    val compose = "androidx.compose.compiler.plugins.kotlin"
    val args = nativeHotReloadCompilerArgs(m0PrologueEnabled = true, m1AdapterEnabled = true)
    // Both `-P` payloads (M0 first, in declaration order), then the one shared ordering edge last.
    assertEquals(
      listOf(
        "-P",
        "plugin:$main:injectM0Prologue=true",
        "-P",
        "plugin:$main:injectReloadAdapter=true",
        "-Xcompiler-plugin-order=$compose>$main",
      ),
      args,
    )
    // the shared plugin-order edge is emitted exactly once even with both passes on...
    assertEquals(
      "the -Xcompiler-plugin-order edge must be emitted exactly once for both-on",
      1,
      args.count { it.startsWith("-Xcompiler-plugin-order=") },
    )
    // ...and it is the final token (both `-P` payloads precede the single shared edge).
    assertEquals("-Xcompiler-plugin-order=$compose>$main", args.last())
  }

  @Test fun `nativeHotReloadCompilerArgs with only literalPatching emits the literal token + order edge`() {
    val main = "com.github.skydoves.compose.hotswan.compiler"
    val compose = "androidx.compose.compiler.plugins.kotlin"
    // literal-patch alone (M0/M1 all off) must still load + order the plugin so LiteralWrapTransformer runs
    // after Compose lowering (the INV-1 sentinel + `$composer`-based composable detection require it).
    val args = nativeHotReloadCompilerArgs(
      m0PrologueEnabled = false,
      m1AdapterEnabled = false,
      reloadAdapterBlanketEnabled = false,
      literalPatchingEnabled = true,
    )
    assertEquals(
      listOf(
        "-P",
        "plugin:$main:literalPatching=true",
        "-Xcompiler-plugin-order=$compose>$main",
      ),
      args,
    )
  }

  @Test fun `nativeHotReloadCompilerArgs 4-arg all off is empty (byte-identical, no plugin-order edge)`() {
    assertTrue(
      "all-off (incl. literalPatching) must inject nothing",
      nativeHotReloadCompilerArgs(
        m0PrologueEnabled = false,
        m1AdapterEnabled = false,
        reloadAdapterBlanketEnabled = false,
        literalPatchingEnabled = false,
      ).isEmpty(),
    )
  }

  @Test fun `nativeHotReloadCompilerArgs blanket + literalPatching emits both payloads + ONE order edge`() {
    val main = "com.github.skydoves.compose.hotswan.compiler"
    val compose = "androidx.compose.compiler.plugins.kotlin"
    val args = nativeHotReloadCompilerArgs(
      m0PrologueEnabled = false,
      m1AdapterEnabled = true,
      reloadAdapterBlanketEnabled = true,
      literalPatchingEnabled = true,
    )
    assertEquals(
      listOf(
        "-P",
        "plugin:$main:injectReloadAdapter=true",
        "-P",
        "plugin:$main:reloadAdapterBlanket=true",
        "-P",
        "plugin:$main:literalPatching=true",
        "-Xcompiler-plugin-order=$compose>$main",
      ),
      args,
    )
    assertEquals(1, args.count { it.startsWith("-Xcompiler-plugin-order=") })
  }

  // ---- 4a. framework extraction from a klib linkerOpts value ----

  @Test fun `parseFrameworksFromLinkerOpts extracts framework names`() {
    assertEquals(listOf("FirebaseMessaging"), parseFrameworksFromLinkerOpts("-framework FirebaseMessaging"))
    assertEquals(
      listOf("FirebaseMessaging", "FirebaseCore"),
      parseFrameworksFromLinkerOpts("-framework FirebaseMessaging -framework FirebaseCore"),
    )
    // interleaved/unrelated linker flags are ignored; only `-framework X` pairs count
    assertEquals(
      listOf("GoogleUtilities"),
      parseFrameworksFromLinkerOpts("-ObjC -lc++ -framework GoogleUtilities -L/some/path"),
    )
  }

  @Test fun `parseFrameworksFromLinkerOpts is empty on no frameworks and de-dupes`() {
    assertEquals(emptyList<String>(), parseFrameworksFromLinkerOpts(""))
    assertEquals(emptyList<String>(), parseFrameworksFromLinkerOpts("-ObjC -lsqlite3"))
    // a trailing `-framework` with no name must not throw / must be dropped
    assertEquals(emptyList<String>(), parseFrameworksFromLinkerOpts("-framework"))
    assertEquals(listOf("A"), parseFrameworksFromLinkerOpts("-framework A -framework A"))
  }

  // ---- 4b. framework extraction from a real klib manifest (properties text) ----

  @Test fun `frameworksFromKlibManifest reads the linkerOpts property of a cinterop klib`() {
    // The manifest a cinterop klib such as `notifier-iosSimulatorArm64Cinterop-FirebaseMessagingMain` carries.
    val manifest = """
      |linkerOpts=-framework FirebaseMessaging
      |native_targets=ios_simulator_arm64
      |unique_name=notifier_FirebaseMessaging
    """.trimMargin()
    assertEquals(listOf("FirebaseMessaging"), frameworksFromKlibManifest(manifest))
  }

  @Test fun `frameworksFromKlibManifest returns empty when no linkerOpts framework`() {
    val manifest = "unique_name=foo\nnative_targets=ios_simulator_arm64"
    assertEquals(emptyList<String>(), frameworksFromKlibManifest(manifest))
  }

  // ---- 4c. system-framework filter (only non-system frameworks get stubbed) ----

  @Test fun `isSystemFramework is true only for frameworks present in the SDK dir`() {
    val sdkFrameworks = Files.createTempDirectory("hotswan-ios-sdk").toFile()
    try {
      File(sdkFrameworks, "Foundation.framework").mkdirs()
      File(sdkFrameworks, "UIKit.framework").mkdirs()
      assertTrue("Foundation is in the SDK → system → must NOT be stubbed", isSystemFramework("Foundation", sdkFrameworks))
      assertTrue(isSystemFramework("UIKit", sdkFrameworks))
      assertFalse(
        "FirebaseMessaging is NOT in the SDK → third-party → must be stubbed",
        isSystemFramework("FirebaseMessaging", sdkFrameworks),
      )
    } finally {
      sdkFrameworks.deleteRecursively()
    }
  }

  @Test fun `isSystemFramework degrades SAFE to false (stub-anyway) when the SDK dir is unknown`() {
    // null SDK dir (xcrun unavailable): treat as non-system and stub it. Over-stubbing is link-safe
    // (dynamic_lookup), whereas under-stubbing a real third-party framework breaks the link.
    assertFalse(isSystemFramework("Foundation", null))
    assertFalse(isSystemFramework("FirebaseMessaging", null))
  }

  // ---- 4d. clang -arch slice per target ----

  @Test fun `clangArchForTarget maps target name to the simulator arch`() {
    assertEquals("arm64", clangArchForTarget("iosSimulatorArm64"))
    assertEquals("x86_64", clangArchForTarget("iosX64"))
  }

  @Test fun `simulatorTargetTriple carries the -simulator platform (not host macOS)`() {
    // A stub built without the `-simulator` triple defaults to macOS and the reload framework's ld
    // rejects it ("built for 'macOS'"), so the triple must end in `-simulator`.
    assertEquals("arm64-apple-ios13.0-simulator", simulatorTargetTriple("iosSimulatorArm64"))
    assertEquals("x86_64-apple-ios13.0-simulator", simulatorTargetTriple("iosX64"))
    assertTrue(simulatorTargetTriple("iosSimulatorArm64").endsWith("-simulator"))
  }

  // ---- 4d-bis. the stub must define the symbols the cinterop glue leaves undefined ----

  @Test fun `parseUndefinedSymbols reads both nm shapes and drops banners`() {
    // Mach-O object form (bare names) and LLVM-bitcode form (`<blank addr> U _name`), as `nm` prints
    // them for a real Firebase Messaging cinterop `cstubs.bc`.
    val nm = """
      |notifier.klib(cstubs.o):
      |                 U _FIRMessagingErrorDomain
      |                 U _FirebaseMessagingVersionNumber
      |_objc_retain
      |
      |nm: warning: something
    """.trimMargin()
    assertEquals(
      listOf("_FIRMessagingErrorDomain", "_FirebaseMessagingVersionNumber", "_objc_retain"),
      parseUndefinedSymbols(nm),
    )
    assertEquals(emptyList<String>(), parseUndefinedSymbols(""))
    // de-dupes, keeps first-seen order
    assertEquals(listOf("_a"), parseUndefinedSymbols("_a\n_a\n"))
  }

  @Test fun `isPlatformProvidedSymbol keeps framework symbols and drops runtime ones`() {
    // Framework symbols must survive the filter: they are exactly the ones dyld cannot find in the flat
    // namespace when the stub is empty.
    assertFalse(isPlatformProvidedSymbol("_FirebaseMessagingVersionNumber"))
    assertFalse(isPlatformProvidedSymbol("_FIRMessagingErrorDomain"))
    assertFalse(isPlatformProvidedSymbol("_OBJC_CLASS_${'$'}_FIRMessaging"))
    // ...and libobjc / compiler-rt symbols must not be stubbed.
    assertTrue(isPlatformProvidedSymbol("_objc_retain"))
    assertTrue(isPlatformProvidedSymbol("_objc_autoreleaseReturnValue"))
    assertTrue(isPlatformProvidedSymbol("___stack_chk_fail"))
    assertTrue(isPlatformProvidedSymbol("_swift_retain"))
  }

  @Test fun `stubSourceForSymbols emits weak default-visibility definitions under the RAW name`() {
    assertEquals("", stubSourceForSymbols(emptyList()))
    val src = stubSourceForSymbols(listOf("_FirebaseMessagingVersionNumber", "_OBJC_CLASS_${'$'}_FIRMessaging"))
    // Weak: Mach-O coalesces weak definitions and a strong one anywhere in the process wins, so a
    // host app that really carries the framework keeps its own symbol and the stub stays inert.
    assertTrue("must be weak", src.contains("weak"))
    assertTrue("must be exported", src.contains("visibility(\"default\")"))
    // The raw linker name goes through an __asm__ label, so names that are not valid C identifiers
    // (an ObjC class symbol carries a `${'$'}`) are emitted verbatim.
    assertTrue(src.contains("__asm__(\"_FirebaseMessagingVersionNumber\")"))
    assertTrue(src.contains("__asm__(\"_OBJC_CLASS_${'$'}_FIRMessaging\")"))
    // pointer-sized data is the safe shape for an unknown symbol kind
    assertEquals(2, src.lines().count { it.startsWith("__attribute__") })
    assertTrue(src.contains("void *hotswan_stub_0"))
    assertTrue(src.contains("void *hotswan_stub_1"))
  }

  // ---- 4e. honest refusal when a delivered framework has no container to consume it ----

  @Test fun `the container marker name matches the one the iOS runtime writes`() {
    // `hotswan-ios` is a separate Gradle build, so this name is duplicated rather than shared as a
    // constant. Pin it here and against the runtime source: a mismatch would make every warm-restart
    // delivery look unconsumed (or, worse, look consumed).
    assertEquals("hotswan_v2_container", HOTSWAN_CONTAINER_MARKER_NAME)
    // Pin the declaration, not the file that holds it: searching the runtime source set survives a move,
    // and a missing declaration is still a hard failure.
    val runtimeSources = File("../hotswan-ios/src/iosMain/kotlin")
    assertTrue("runtime source set not found at ${runtimeSources.absolutePath}", runtimeSources.isDirectory)
    val declaration = "HOTSWAN_CONTAINER_MARKER_NAME: String = \"$HOTSWAN_CONTAINER_MARKER_NAME\""
    val declaringFiles = runtimeSources.walkTopDown()
      .filter { it.isFile && it.extension == "kt" }
      .filter { it.readText().contains(declaration) }
      .map { it.name }
      .toList()
    assertEquals(
      "exactly one iosMain file must declare `$declaration` — found $declaringFiles",
      1,
      declaringFiles.size,
    )
  }

  @Test fun `unconsumedDeliveryReport names the stale edit, the cause, the remedy and the baseline choice`() {
    val report = unconsumedDeliveryReport("hotswanreload7", "com.example.app", "SIM-UDID-1234")
    // It must be unmistakably a refusal, not a success line.
    assertTrue(report.contains("NOTHING WILL LOAD IT"))
    assertTrue(report.contains("the edit stays stale"))
    // It must name the payload, the app, and the simulator it was delivered to: a multi-sim loop prints
    // one report per container-less sim, and without the udid a stale verdict cannot be traced to the sim
    // that lacks the container.
    assertTrue(report.contains("hotswanreload7.framework"))
    assertTrue(report.contains("com.example.app"))
    assertTrue(report.contains("SIM-UDID-1234"))
    // It must name the missing evidence and the actual remedy, which is the entry shape rather than a
    // Swift line: the plugin already IR-wraps the entry in `hotSwanHostInReloadContainer`, so the
    // condition that fails is an entry the container can re-invoke in the reloaded image, i.e. a
    // top-level zero-argument factory returning a UIViewController, in an instrumented module.
    assertTrue(report.contains("hotswan_v2_container"))
    assertTrue("the auto-container makes the Swift line non-primary", report.contains("no Swift line is needed"))
    assertTrue(report.contains("ENTRY SHAPE"))
    assertTrue(report.contains("ZERO-ARGUMENT factory returning a UIViewController"))
    assertTrue("the module scope is half the condition", report.contains("HotSwan plugin is applied to"))
    assertTrue(report.contains("MainViewController"))
    // The Swift root survives as the fallback for an entry the pass cannot reach (dropping it would
    // strand those users), but it must not read as the instruction.
    assertTrue(report.contains("hotSwanReloadContainerViewController"))
    assertFalse("the Swift line is no longer prescribed as the step", report.contains("Swift-side step"))
    // It must state what still works, and the retry semantics: the baseline promote still runs (it is
    // the gate's only seeding point; suppressing it jams the gate), but the delivery is recorded as
    // unconsumed and the framework is re-delivered by every following full reload until a container
    // consumes one.
    assertTrue(report.contains("instant reload"))
    assertTrue(report.contains("will be re-delivered"))
    assertFalse("the old no-retry claim would now be a lie", report.contains("will NOT be retried"))
    assertTrue(report.contains("rebuild and"))
    // It must not claim the edit is "still pending" as if a reload already applied it; the retry claim
    // stays tied to future full-reload deliveries.
    assertFalse(report.contains("still pending"))
  }

  @Test fun `unconsumedDeliveryReport explains the arg-taking entry shape it cannot serve`() {
    val report = unconsumedDeliveryReport("hotswanreload7", "com.example.app", "SIM-UDID-1234")
    // The remedy above ("expose a top-level zero-argument fun MainViewController()") cannot be followed
    // by an app whose Compose entry takes Swift-supplied arguments (a view model, a native view factory).
    // The report must therefore say (a) that an arg-taking entry is the blocked shape, (b) why, and
    // (c) a remedy that can actually be carried out.
    //
    // (a) name the blocked shape.
    assertTrue(report.contains("TAKES ARGUMENTS"))
    // (b) the mechanism: a delivered framework is a second KN image, and the failure mode is silent
    //     corruption, not a crash. Both halves must be stated, because "it might crash" would invite a
    //     user to try it anyway.
    assertTrue(report.contains("SECOND Kotlin/Native"))
    assertTrue(report.contains("CLASS-typed argument cannot be handed to it"))
    assertTrue(report.contains("WRONG"))
    // (b2) it must also name what does cross (interfaces and Swift/ObjC objects), otherwise the reader
    //      over-generalises to "no arguments of any kind ever work".
    assertTrue(report.contains("INTERFACE-typed arguments"))
    // (c) a followable remedy: resolve the Kotlin-typed dependency inside Kotlin instead.
    assertTrue(report.contains("zero-argument wrapper"))
    // It must stay a refusal about this delivery, not become a general essay: the payload, the app and
    // the retry consequence all survive the added paragraph.
    assertTrue(report.contains("hotswanreload7.framework"))
    assertTrue(report.contains("will be re-delivered"))
    // And it must never suggest HotSwan will attempt the unsafe crossing.
    assertFalse(report.contains("will try"))
  }

  @Test fun `the retry reason and the report promise the same re-delivery (promote-with-retry lockstep)`() {
    // The refusal that triggers the re-delivery ([IOS_UNCONSUMED_RETRY_REASON], returned for the
    // nothing-changed reload while a delivery is recorded unconsumed) and the report that promises it
    // must describe the same mechanism; rewording either alone makes one of them false.
    assertTrue(IOS_UNCONSUMED_RETRY_REASON.contains("never loaded"))
    assertTrue(IOS_UNCONSUMED_RETRY_REASON.contains("re-delivering"))
    val report = unconsumedDeliveryReport("hotswanreload7", "com.x.app", "SIM-UDID-1234")
    assertTrue("the report must promise the re-delivery the reason performs", report.contains("will be re-delivered"))
    assertTrue(report.contains("until a reload container consumes one"))
    // The reason surfaces inside the existing informational heads (`instant reload not applicable (…)` /
    // `instant reload unavailable (…)`); it must never smuggle in a machine head of its own.
    assertFalse(IOS_UNCONSUMED_RETRY_REASON.contains("hotswan-ios:"))
    assertFalse(IOS_UNCONSUMED_RETRY_REASON.contains("delivered"))
    assertFalse(IOS_UNCONSUMED_RETRY_REASON.contains("reloaded"))
  }

  /**
   * A project with a Mac target and an iOS target must yield the iOS one, even when the Mac id comes
   * first in the pbxproj. A first-match pick would push to an app that was never the target, and the
   * resulting "could not resolve the app container" refusal sends the user to inspect their simulator
   * instead of the pick. The `..` in the fixture id is intentional (a real project's spelling).
   */
  @Test fun `parseBundleIdFromPbxproj prefers the iOS target over a Mac target listed first`() {
    val pbxproj = """
      buildSettings = {
        PRODUCT_BUNDLE_IDENTIFIER = com.example..ExampleMac;
        SDKROOT = macosx;
      };
      buildSettings = {
        PRODUCT_BUNDLE_IDENTIFIER = com.example.app;
        SDKROOT = iphoneos;
        SUPPORTED_PLATFORMS = "iphoneos iphonesimulator";
      };
    """.trimIndent()
    assertEquals("com.example.app", parseBundleIdFromPbxproj(pbxproj))
  }

  /**
   * The no-regression half, and the reason the platform check only ever promotes a candidate: when no
   * build configuration names an iOS platform the first match is returned, so single-target projects are
   * unaffected.
   */
  @Test fun `parseBundleIdFromPbxproj falls back to the first id when no platform is stated`() {
    val noPlatform = """
      PRODUCT_BUNDLE_IDENTIFIER = com.example.first;
      PRODUCT_BUNDLE_IDENTIFIER = com.example.second;
    """.trimIndent()
    assertEquals("com.example.first", parseBundleIdFromPbxproj(noPlatform))

    // …and a Mac-only project still resolves, rather than returning null because nothing said iphone.
    val macOnly = """
      PRODUCT_BUNDLE_IDENTIFIER = com.example.mac;
      SDKROOT = macosx;
    """.trimIndent()
    assertEquals("com.example.mac", parseBundleIdFromPbxproj(macOnly))
  }

  @Test fun `parseBundleIdFromPbxproj picks the app id, skips test targets and variable refs`() {
    val pbxproj = """
      PRODUCT_BUNDLE_IDENTIFIER = "com.example.app.iosUITests";
      PRODUCT_BUNDLE_IDENTIFIER = ${'$'}(INHERITED);
      PRODUCT_BUNDLE_IDENTIFIER = com.example.app.ios;
      PRODUCT_BUNDLE_IDENTIFIER = com.example.app.ios;
    """.trimIndent()
    // First non-test, non-variable id wins (test target + `$(...)` ref are skipped).
    assertEquals("com.example.app.ios", parseBundleIdFromPbxproj(pbxproj))
    assertEquals(null, parseBundleIdFromPbxproj("no product bundle id here"))
    assertEquals(null, parseBundleIdFromPbxproj("PRODUCT_BUNDLE_IDENTIFIER = com.foo.appTests;"))
  }

  @Test fun `resolveXcconfigVars substitutes template vars from a Config xcconfig`() {
    // The Compose Multiplatform template family sets the pbxproj id to
    // "${'$'}{BUNDLE_ID}${'$'}{TEAM_ID}" and defines the vars in a Config.xcconfig (TEAM_ID often empty).
    val proj = Files.createTempDirectory("hotswan-xcconfig").toFile()
    File(proj, "Configuration").apply { mkdirs() }
      .let { File(it, "Config.xcconfig").writeText("TEAM_ID=\nBUNDLE_ID=org.jetbrains.Imageviewer\nAPP_NAME=My Memories\n") }
    assertEquals("org.jetbrains.Imageviewer", resolveXcconfigVars("\${BUNDLE_ID}\${TEAM_ID}", proj))
    proj.deleteRecursively()
  }

  @Test fun `resolveXcconfigVars leaves unknown vars intact and passes literals through`() {
    val proj = Files.createTempDirectory("hotswan-xcconfig2").toFile()
    assertEquals("\${FOO}", resolveXcconfigVars("\${FOO}", proj)) // undefined → left as-is (caller rejects)
    assertEquals("com.example.app.ios", resolveXcconfigVars("com.example.app.ios", proj)) // literal
    proj.deleteRecursively()
  }

  @Test fun `isResolvedBundleId rejects unresolved refs`() {
    assertTrue(isResolvedBundleId("org.jetbrains.Imageviewer"))
    assertFalse(isResolvedBundleId("\${BUNDLE_ID}\${TEAM_ID}"))
    assertFalse(isResolvedBundleId("\$(INHERITED)"))
    assertFalse(isResolvedBundleId(""))
  }

  @Test fun `autodetectBundleId resolves the CMP-template xcconfig bundle id`() {
    // The CMP template layout: <root>/iosApp/iosApp.xcodeproj/project.pbxproj referencing
    // ${'$'}{BUNDLE_ID}${'$'}{TEAM_ID},
    // with <root>/iosApp/Configuration/Config.xcconfig defining BUNDLE_ID (TEAM_ID empty).
    val root = Files.createTempDirectory("hotswan-autodetect").toFile()
    val iosApp = File(root, "iosApp").apply { mkdirs() }
    File(iosApp, "Configuration").apply { mkdirs() }
      .let { File(it, "Config.xcconfig").writeText("TEAM_ID=\nBUNDLE_ID=org.jetbrains.Imageviewer\n") }
    File(iosApp, "iosApp.xcodeproj").apply { mkdirs() }
      .let { File(it, "project.pbxproj").writeText("PRODUCT_BUNDLE_IDENTIFIER = \"\${BUNDLE_ID}\${TEAM_ID}\";") }
    assertEquals("org.jetbrains.Imageviewer", autodetectBundleId(root))
    root.deleteRecursively()
  }

  // ── The newer KMP-wizard layout: the id lives only in the xcconfig, and uses $(VAR) ───────────────
  //
  // The pbxproj has no PRODUCT_BUNDLE_IDENTIFIER: the target carries a baseConfigurationReference and the
  // id is declared in Configuration/Config.xcconfig as `<id>$(TEAM_ID)`. Without the xcconfig fallback a
  // reload asks for `-PhotswanIosBundleId=<id>`, a knob nobody should need on a layout the wizard generates.

  @Test fun `parseBundleIdFromXcconfig reads both spacing styles and ignores comments`() {
    assertEquals(
      "com.example.app.ExampleApp\$(TEAM_ID)",
      parseBundleIdFromXcconfig("TEAM_ID=\nPRODUCT_BUNDLE_IDENTIFIER=com.example.app.ExampleApp\$(TEAM_ID)\n"),
    )
    assertEquals("com.foo.app", parseBundleIdFromXcconfig("PRODUCT_BUNDLE_IDENTIFIER = \"com.foo.app\"\n"))
    // A conditional form is still this key; the head before `[` names it.
    assertEquals("com.foo.dev", parseBundleIdFromXcconfig("PRODUCT_BUNDLE_IDENTIFIER[sdk=iphoneos*] = com.foo.dev\n"))
    assertEquals(null, parseBundleIdFromXcconfig("// PRODUCT_BUNDLE_IDENTIFIER = com.foo.commented\n"))
    assertEquals(null, parseBundleIdFromXcconfig("PRODUCT_NAME=ExampleApp\nTEAM_ID=\n"))
    assertEquals(null, parseBundleIdFromXcconfig("PRODUCT_BUNDLE_IDENTIFIER=\n"))
  }

  @Test fun `resolveXcconfigVars substitutes the PAREN spelling too, which Xcode accepts equally`() {
    val proj = Files.createTempDirectory("hotswan-xcconfig-paren").toFile()
    File(proj, "Configuration").apply { mkdirs() }
      .let { File(it, "Config.xcconfig").writeText("TEAM_ID=\nBUNDLE_ID=com.example.app.ExampleApp\n") }
    assertEquals("com.example.app.ExampleApp", resolveXcconfigVars("\$(BUNDLE_ID)\$(TEAM_ID)", proj))
    // …and the brace form still behaves exactly as it did.
    assertEquals("com.example.app.ExampleApp", resolveXcconfigVars("\${BUNDLE_ID}\${TEAM_ID}", proj))
    proj.deleteRecursively()
  }

  @Test fun `autodetectBundleId falls back to the xcconfig when the pbxproj declares no id`() {
    // The wizard layout: the id is declared only in the xcconfig.
    val root = Files.createTempDirectory("hotswan-autodetect-xcconfig").toFile()
    val iosApp = File(root, "iosApp").apply { mkdirs() }
    File(iosApp, "Configuration").apply { mkdirs() }.let {
      File(it, "Config.xcconfig").writeText(
        "TEAM_ID=\nPRODUCT_NAME=ExampleApp\nPRODUCT_BUNDLE_IDENTIFIER=com.example.app.ExampleApp\$(TEAM_ID)\n",
      )
    }
    File(iosApp, "iosApp.xcodeproj").apply { mkdirs() }
      .let { File(it, "project.pbxproj").writeText("SDKROOT = iphoneos;\nbaseConfigurationReferenceRelativePath = Config.xcconfig;\n") }
    assertEquals("com.example.app.ExampleApp", autodetectBundleId(root))
    root.deleteRecursively()
  }

  @Test fun `THE CONTROL — a pbxproj that DOES declare an id still wins over the xcconfig`() {
    // The fallback must not change any project that already resolved: the pbxproj is the authoritative
    // place when the key is there, and an xcconfig left over from a template must not override it.
    val root = Files.createTempDirectory("hotswan-autodetect-precedence").toFile()
    val iosApp = File(root, "iosApp").apply { mkdirs() }
    File(iosApp, "Configuration").apply { mkdirs() }
      .let { File(it, "Config.xcconfig").writeText("PRODUCT_BUNDLE_IDENTIFIER=com.stale.leftover\n") }
    File(iosApp, "iosApp.xcodeproj").apply { mkdirs() }
      .let { File(it, "project.pbxproj").writeText("PRODUCT_BUNDLE_IDENTIFIER = com.real.app;") }
    assertEquals("com.real.app", autodetectBundleId(root))
    root.deleteRecursively()
  }

  @Test fun `autodetectBundleId returns null when a template var cannot be resolved`() {
    // pbxproj references ${'$'}{BUNDLE_ID} but no xcconfig defines it → null (no garbage id), so the caller
    // emits the actionable "configure the bundle id" error rather than a misleading container failure.
    val root = Files.createTempDirectory("hotswan-autodetect-null").toFile()
    File(root, "iosApp/iosApp.xcodeproj").apply { mkdirs() }
      .let { File(it, "project.pbxproj").writeText("PRODUCT_BUNDLE_IDENTIFIER = \"\${BUNDLE_ID}\";") }
    assertEquals(null, autodetectBundleId(root))
    root.deleteRecursively()
  }

  // ---- 5. multi-simulator UDID split (`-PhotswanIosUdid=<udid1>,<udid2>,…`) ----

  @Test fun `parseIosUdids splits a comma-separated value into every UDID`() {
    assertEquals(listOf("UDID-A", "UDID-B", "UDID-C"), parseIosUdids("UDID-A,UDID-B,UDID-C"))
  }

  @Test fun `parseIosUdids keeps backward compat - a single UDID (no comma) is a one-element list`() {
    assertEquals(listOf("5B26CAF3-1E3A-4E2A-8F9A-0A1B2C3D4E5F"), parseIosUdids("5B26CAF3-1E3A-4E2A-8F9A-0A1B2C3D4E5F"))
  }

  @Test fun `parseIosUdids trims whitespace and drops blank entries`() {
    // A stray trailing comma / double comma / surrounding spaces must never produce a blank UDID
    // (which would fail `get_app_container` with an empty argument).
    assertEquals(listOf("UDID-A", "UDID-B"), parseIosUdids(" UDID-A , UDID-B "))
    assertEquals(listOf("UDID-A", "UDID-B"), parseIosUdids("UDID-A,,UDID-B,"))
  }

  @Test fun `parseIosUdids is empty for null blank and comma-only input`() {
    assertEquals(emptyList<String>(), parseIosUdids(null))
    assertEquals(emptyList<String>(), parseIosUdids(""))
    assertEquals(emptyList<String>(), parseIosUdids("   "))
    assertEquals(emptyList<String>(), parseIosUdids(",,,"))
  }

  @Test fun `parseIosUdids round-trips the IDE joinToString comma encoding`() {
    // The IDE side builds the value as `plan.iosUdids.joinToString(",")`; the task splits it back.
    val udids = listOf("UDID-1", "UDID-2", "UDID-3")
    assertEquals(udids, parseIosUdids(udids.joinToString(",")))
  }

  // ---- 6. fast-link ld flags on the throwaway reload framework (`hotswan.iosReloadFastLink`) ----

  @Test fun `fast-link linkerOpts are pinned - stab-strip plus no_deduplicate plus random_uuid in order`() {
    // The exact ld flags the reload binary gets (see the [IOS_RELOAD_FAST_LINK_LINKER_OPTS] KDoc). `-S`
    // is load-bearing for the dsymutil near-noop (konanc has no dsymutil off-switch for a `-g` link); a
    // rename or reorder must be a deliberate decision, so the full list is pinned verbatim.
    assertEquals(
      listOf("-S", "-no_deduplicate", "-random_uuid"),
      InterpreterCompilerGradlePlugin.IOS_RELOAD_FAST_LINK_LINKER_OPTS,
    )
  }

  @Test fun `fast-link is ON by default - absent true and garbage values all keep it enabled`() {
    assertTrue(InterpreterCompilerGradlePlugin.iosReloadFastLinkEnabled(rawProperty = null))
    assertTrue(InterpreterCompilerGradlePlugin.iosReloadFastLinkEnabled(rawProperty = "true"))
    assertTrue(InterpreterCompilerGradlePlugin.iosReloadFastLinkEnabled(rawProperty = ""))
    assertTrue(InterpreterCompilerGradlePlugin.iosReloadFastLinkEnabled(rawProperty = "yes"))
    assertTrue(InterpreterCompilerGradlePlugin.iosReloadFastLinkEnabled(rawProperty = "flase"))
  }

  @Test fun `fast-link opts out ONLY on an explicit false - case and whitespace insensitive`() {
    assertFalse(InterpreterCompilerGradlePlugin.iosReloadFastLinkEnabled(rawProperty = "false"))
    assertFalse(InterpreterCompilerGradlePlugin.iosReloadFastLinkEnabled(rawProperty = "FALSE"))
    assertFalse(InterpreterCompilerGradlePlugin.iosReloadFastLinkEnabled(rawProperty = " false "))
  }

  @Test fun `fast-link property name is the documented hotswan-dotted id`() {
    // The IDE/docs reference `-Photswan.iosReloadFastLink=false`; renaming breaks the opt-out.
    assertEquals("hotswan.iosReloadFastLink", InterpreterCompilerGradlePlugin.PROP_IOS_RELOAD_FAST_LINK)
  }

  // ---- 7. `-PhotswanIosBaseName` validation: base names that would collide silently ----

  /**
   * `isNotBlank()` is not enough: a colliding base name yields a silent stale reload reported green.
   *
   * Kotlin/Native turns the base name into the framework's ObjC class-name prefix via `abbreviate()`,
   * which collapses a name carrying ≥2 upper-case characters to just those characters. `hotswanreloadMD3`
   * and `hotswanreloadMD4` are two distinct names and deliveries but one prefix, `HMD`. The runtime's
   * `NAME_COLLISION` refusal keys on the bundle name, which differs, so nothing is refused and the app
   * keeps running the first image while the task prints success. [HotReloadIosTask.baseName] documents
   * "all-lowercase", and the validator enforces it.
   */
  @Test fun `THE HOLE — two names that differ only outside their upper-case letters are both rejected`() {
    // A pair that collides on the same prefix; both must be refused.
    for (bad in listOf("hotswanreloadMD3", "hotswanreloadMD4")) {
      val why = iosReloadBaseNameRejection(bad)
      assertTrue("must be rejected: $bad", why != null)
      assertTrue("must state the rule: $why", why!!.contains("[a-z][a-z0-9]*"))
      assertTrue("must give the remedy: $why", why.contains(IOS_BASE_NAME_CLI_HINT))
    }
  }

  /**
   * The value-quoting assertion needs a name that does not appear in the message's own worked example:
   * the static text cites `MD3`/`MD4`, so `contains("hotswanreloadMD3")` would stay green with the
   * `'$baseName'` interpolation removed. A rejection the user cannot tie back to what they typed is not
   * actionable, so it gets its own pin with an unrelated value.
   */
  @Test fun `the rejection NAMES the value the user actually passed, not just an example`() {
    val why = iosReloadBaseNameRejection("hotswanreloadZZQ7")
    assertTrue("must be rejected: $why", why != null)
    assertTrue("must quote the caller's own value: $why", why!!.contains("hotswanreloadZZQ7"))
  }

  @Test fun `the other abbreviate collapses are rejected too - separator folding and a leading digit`() {
    // `abbreviate` rewrites both `-` and `.` to `_`, so `hotswanreload-1` / `hotswanreload.1` /
    // `hotswanreload_1` are three names with one prefix, the same silent-stale shape as `HMD`.
    assertTrue(iosReloadBaseNameRejection("hotswanreload-1") != null)
    assertTrue(iosReloadBaseNameRejection("hotswanreload.1") != null)
    assertTrue(iosReloadBaseNameRejection("hotswanreload_1") != null)
    // A leading digit gets an `_` prepended by `abbreviate`, and KN rejects it as a framework name.
    assertTrue(iosReloadBaseNameRejection("1hotswanreload") != null)
    // A single upper-case character does not collapse (the filtered string is 2 chars, below the
    // ≥3 threshold), but it is still outside the documented contract, so it is still refused. This
    // keeps a future relaxation from reopening the door at 2 upper-case characters.
    assertTrue(iosReloadBaseNameRejection("hotswanreloadA1") != null)
  }

  @Test fun `EVERY name a real path produces is accepted - the IDE mint and the printed CLI remedy`() {
    // The IDE mints `hotswanreload` + base-36 epoch millis + counter (`iosReloadBaseName`), which is
    // lowercase+digits by construction. If this fails, the validation rejects the only names the
    // product actually emits.
    assertNull(iosReloadBaseNameRejection("hotswanreloadmso10n1y3"))
    assertNull(iosReloadBaseNameRejection("hotswanreload1"))
    assertNull(iosReloadBaseNameRejection("hotswanfast"))
    // …and the remedy the task prints is `hotswanreload$(date +%s)`, i.e. stem + digits.
    assertNull(iosReloadBaseNameRejection("hotswanreload1786413033"))
  }

  /**
   * The wiring pin: the gate must actually call the validator.
   *
   * The tests above all pass with the `throw` deleted from
   * [InterpreterCompilerGradlePlugin.registerIosSimulatorReloadLeg], because they pin the pure function,
   * not the call site. This one runs the real `apply(Project)` (as [InterpreterApplyIdempotencyTest]
   * does) against a project whose `gradle.properties` carries the bad value, and asserts the build fails.
   */
  @Test fun `THE WIRING — applying the plugin with a colliding base name FAILS the build`() {
    // ...with a value that appears nowhere in the message's static text, so this cannot pass on a
    // generic failure that merely happens to quote the documented `MD3`/`MD4` example.
    val dir = Files.createTempDirectory("hotswan-basename-bad").toFile()
    File(dir, "gradle.properties").writeText("hotswanIosBaseName=hotswanreloadZZQ7\n")
    val project = ProjectBuilder.builder().withProjectDir(dir).build()

    val thrown = runCatching { InterpreterCompilerGradlePlugin().apply(project) }.exceptionOrNull()

    assertTrue("apply() must fail, not silently register a colliding leg: $thrown", thrown != null)
    assertTrue("the failure must be the base-name rejection: $thrown", thrown!!.message.orEmpty().contains("hotswanreloadZZQ7"))
  }

  @Test fun `THE WIRING — a safe base name still applies cleanly, and so does no base name at all`() {
    // The non-regression half: the validation must be invisible on every path that exists today.
    val ok = Files.createTempDirectory("hotswan-basename-ok").toFile()
    File(ok, "gradle.properties").writeText("hotswanIosBaseName=hotswanreloadmso10n1y3\n")
    InterpreterCompilerGradlePlugin().apply(ProjectBuilder.builder().withProjectDir(ok).build())

    val absent = Files.createTempDirectory("hotswan-basename-absent").toFile()
    InterpreterCompilerGradlePlugin().apply(ProjectBuilder.builder().withProjectDir(absent).build())
  }
}
