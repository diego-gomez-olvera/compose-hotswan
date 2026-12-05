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

import com.android.build.api.artifact.ScopedArtifact
import com.android.build.api.variant.AndroidComponentsExtension
import com.android.build.api.variant.ApplicationVariant
import com.android.build.api.variant.ScopedArtifacts
import org.gradle.api.GradleException
import org.gradle.api.Project

/**
 * Every AGP-typed member of the Gradle plugin, kept off the plugin class. Do not fold these members back into
 * [InterpreterCompilerGradlePlugin].
 *
 * Gradle instantiates a plugin by decorating its class, and decoration walks `Class.getDeclaredMethods()`, which
 * eagerly resolves the parameter and return types of every declared method, including `private` ones and the
 * synthetic `…$lambda$N` methods Kotlin emits for lambda bodies. A single `private fun foo(e: CommonExtension)`, or a
 * lambda that captures a `CommonExtension` or takes a `Variant`, puts `com.android.build.…` into a method descriptor
 * of the plugin class. On a pure-KMP consumer with no Android module, AGP is absent from the buildscript classpath and
 * decoration fails before `apply()` runs:
 *
 * ```
 * Could not create plugin of type 'InterpreterCompilerGradlePlugin'.
 *   > Could not generate a decorated class for type InterpreterCompilerGradlePlugin.
 *     > com/android/build/api/dsl/CommonExtension
 * ```
 *
 * Method bodies are resolved lazily; only descriptors are eager. So the plugin class may call into AGP code, but no AGP
 * type may appear in the signature of anything it declares. This object is only loaded from inside a
 * `plugins.withId("com.android.…")` callback, i.e. when AGP is on the classpath.
 */
internal object AndroidVariantWiring {

  /**
   * Minimum `minSdk` required to dex `:interpreter-runtime`. Its `ReflectionArtBridge` uses polymorphic
   * `MethodHandle.invoke` / `asSpreader().invoke()`, which D8 only lowers at `--min-api 26+` (Android O, where ART
   * gained invoke-polymorphic). Applied to instrumented (debuggable) variants by [floorMinSdkForInstrumentedVariants]
   * so a consumer below it need not know about it. Matches `:interpreter-runtime`'s own `defaultConfig.minSdk = 26`.
   */
  private const val MIN_SDK_FLOOR: Int = 26

  /**
   * Maps an AGP variant name to its companion Kotlin compilation name. For classic AGP (`com.android.application` /
   * `com.android.library`) and KMP with `androidTarget()` the compilation name equals the variant name (`debug`,
   * `release`, `<flavor>Debug`, …).
   * For AGP-KMP `androidLibrary { }` (`com.android.kotlin.multiplatform.library`) the variant is `androidMain` but the
   * Kotlin compilation is `main`, so `applyToCompilation` registered `extractMainInterpClasses` /
   * `rewriteMainSuspendLambdaShims`. Without this mapping `transform<V>HotswanClasses` would reference a nonexistent
   * task and fail configuration with `Task with name 'rewriteAndroidMainSuspendLambdaShims' not found`.
   */
  private fun compilationNameForVariant(variantName: String): String = when (variantName) {
    "androidMain" -> "main"
    else -> variantName
  }

  /**
   * `null` while [project]'s AGP still accepts variant callbacks, otherwise AGP's reason. AGP runs them when the
   * module's evaluation ends and then rejects every new registration ("It is too late to add actions as the
   * callbacks already executed"), so a module Gradle configured before propagation reached it cannot be wired
   * (#24). Asked by registering a no-op callback, AGP's only public signal; an open API just keeps it.
   */
  fun variantApiClosedReason(project: Project): String? {
    val androidComponents = project.extensions.findByType(AndroidComponentsExtension::class.java) ?: return null
    return try {
      androidComponents.onVariants { }
      null
    } catch (e: RuntimeException) {
      e.message?.lineSequence()?.firstOrNull() ?: e.javaClass.name
    }
  }

  /**
   * For every Android variant, registers a [HotswanClassTransformTask] as a `ScopedArtifacts.Scope.PROJECT`
   * `ScopedArtifact.CLASSES` transform. It strips `*_INTERP.class` (the runtime gets their bytes via the IDE push,
   * never the APK) and substitutes coroutine-impl subclasses with their shim-rewritten versions
   * ([SuspendLambdaShimRewriteTask] output). Gated on `dispatchRewriteEnabled`, read inside `onVariants` once the
   * consumer build script has been evaluated, so consumers that opt out pay nothing.
   */
  fun wireClassTransform(project: Project) {
    val extension = project.extensions.getByType(InterpreterExtension::class.java)
    val androidComponents = project.extensions.findByType(AndroidComponentsExtension::class.java) ?: return
    // The consumer's `android { }` DSL, to resolve a variant's build type and read its `isDebuggable` flag for the
    // debug gate below. AGP-KMP android-library has none; its variants carry a null build type.
    val commonExtension =
      project.extensions.findByType(com.android.build.api.dsl.CommonExtension::class.java)
    androidComponents.onVariants { variant ->
      // Before any return below: the libraries it checks were instrumented by their own modules, whatever this module's
      // wiring is set to. `variant.debuggable` is AGP's final answer (the build type, Android Studio's profiling mode,
      // a `beforeVariants` override), what the packaged app runs as.
      if (variant is ApplicationVariant && extension.debugOnly.get()) {
        checkKmpLibrariesAgainstTaskGraph(project, variant.name, variant.debuggable)
      }
      if (!extension.dispatchRewriteEnabled.get()) return@onVariants
      // AGP packages every variant non-debuggable in a profileable build, so nothing is instrumented in it.
      val profileable = InterpreterCompilerGradlePlugin.profileableBuild(project)
      // Debug gate (default on). HotSwan is dev-only: a `release` variant must not get `transform<V>HotswanClasses`
      // (the instrumented-class swap) or `package<V>InterpAssets` (the `assets/hotswan-v2/` baseline the startup
      // initializer loads), keeping the release APK clean, in addition to `isApplicable` (no `_INTERP` siblings for
      // release) and the `debugImplementation` runtime scope. With `debugOnly = false` every variant is wired.
      //
      // The gate is `shouldWireVariant`, the predicate `isApplicable` uses ([compilationBuildTypeVerdict]), so a variant
      // is wired exactly where its compilation is instrumented: a wired variant whose compilation was not fails the build
      // on a missing `rewrite<V>SuspendLambdaShims`, as a debuggable `staging` did. In an application module the minSdk
      // floor is wider on purpose ([floorMinSdkForInstrumentedVariants]), so it is not this gate.
      if (extension.debugOnly.get() && (profileable || !project.shouldWireVariant(variant.buildType, commonExtension))) {
        return@onVariants
      }
      val variantCap = variant.name.replaceFirstChar { it.uppercase() }
      // For AGP-KMP the variant is `androidMain` but the Kotlin compilation is `main`; the extract / rewrite tasks are
      // keyed by compilation name.
      val compilationName = compilationNameForVariant(variant.name)
      val compilationCap = compilationName.replaceFirstChar { it.uppercase() }
      // Hand the installed applicationId (including flavor/buildType suffix) to the matching `hotReload<Comp>` task,
      // which uses `adb run-as <appId> cat files/hotswan_v2_port` to discover the device server port (the server
      // port-scans from 8601, so a second app lands on 8602/8603), and to the build-wide identity channel ([CrossModuleArtifacts.publishApplicationId]), the set
      // every module's push checks the app's self-reported identity against. Library variants have no applicationId and
      // are skipped (the hotReload task keeps the default and an empty expectation, i.e. an inert gate).
      //
      // Both uses are deliberately one call so they cannot be separated; see [wireApplicationIdentity].
      (variant as? ApplicationVariant)?.let { appVariant ->
        wireApplicationIdentity(
          project = project,
          variantName = variant.name,
          hotReloadTaskName = "hotReload$compilationCap",
          applicationId = appVariant.applicationId,
        )
      }
      val transformTask = project.tasks.register(
        "transform${variantCap}HotswanClasses",
        HotswanClassTransformTask::class.java,
      ) { task ->
        task.dispatchRewriteEnabled.set(extension.dispatchRewriteEnabled.get())
        // The coroutine-shim directory by its conventional path (written by the per-compilation
        // `rewrite<Variant>SuspendLambdaShims`). The explicit dependency keeps ordering correct regardless of the order
        // in which the Kotlin plugin and AGP callbacks are registered.
        task.coroutineShimDir.set(
          project.layout.buildDirectory.dir("hotswan-v2/coroutine-shim/$compilationName"),
        )
        task.dependsOn("rewrite${compilationCap}SuspendLambdaShims")
        task.outputJar.set(
          project.layout.buildDirectory.file("hotswan-v2/transformed-classes/${variant.name}/classes.jar"),
        )
      }
      variant.artifacts
        .forScope(ScopedArtifacts.Scope.PROJECT)
        .use(transformTask)
        .toTransform(
          ScopedArtifact.CLASSES,
          HotswanClassTransformTask::inputJars,
          HotswanClassTransformTask::inputDirs,
          HotswanClassTransformTask::outputJar,
        )

      // Bundle the interpreter-side baseline bytecode (BytecodeExtractorTask's renamed `_INTERP` siblings and
      // SuspendLambdaShimRewriteTask's coroutine-impl originals) into a generated assets directory, so the APK ships
      // `assets/hotswan-v2/classes/` for the runtime to load. AGP merges a library module's assets into the consuming
      // APK, so each rewritten module contributes its slice. `addGeneratedSourceDirectory` assigns the task's
      // `outputDir` and wires it into the variant's asset merge. The string `dependsOn` is independent of plugin
      // callback order.
      // This compilation's own baseline, shared by the APK's packaging and the unit tests' below.
      val packsThisCompilation: (PackageInterpAssetsTask) -> Unit = { task ->
        task.interpClassDir.set(
          project.layout.buildDirectory.dir("hotswan-v2/interp/$compilationName"),
        )
        task.interpCoroutineDir.set(
          project.layout.buildDirectory.dir("hotswan-v2/interp-coroutine/$compilationName"),
        )
        task.userClassesDir.set(
          project.layout.buildDirectory.dir("hotswan-v2/interp-userclasses/$compilationName"),
        )
        task.digestIndexName.set(PackageInterpAssetsTask.digestIndexNameFor(project.path, compilationName))
        task.dependsOn(
          "extract${compilationCap}InterpClasses",
          "rewrite${compilationCap}SuspendLambdaShims",
        )
      }
      val packageAssetsTask = project.tasks.register(
        "package${variantCap}InterpAssets",
        PackageInterpAssetsTask::class.java,
      ) { packsThisCompilation(it) }
      val assets = variant.sources.assets
      if (assets != null) {
        assets.addGeneratedSourceDirectory(packageAssetsTask, PackageInterpAssetsTask::outputDir)
      } else {
        // No assets source: AGP creates none for an AGP-KMP library with Android resources off (the default), and the
        // rewritten classes would ship with no baseline, every call into them answered with a type default. The app
        // packages this module's baseline with its own instead ([PackageInterpAssetsTask.libraryBaselines]).
        packageAssetsTask.configure {
          it.outputDir.convention(project.layout.buildDirectory.dir("hotswan-v2/baseline/${variant.name}"))
        }
        CrossModuleArtifacts.publishAndroidBaseline(project, variant.name, packageAssetsTask)
      }
      if (variant is ApplicationVariant) {
        packageAssetsTask.configure {
          it.libraryBaselines.from(
            CrossModuleArtifacts.onClasspath(project, variant.runtimeConfiguration, CrossModuleArtifacts.Channel.ANDROID_BASELINE),
          )
        }
        // The app's last merged assets hold every module's install-time refused declarations, so the reload can name
        // an edit it leaves out (#41). The reload task only reads them: `@Internal`, so no asset merge
        // joins a reload. An AGP without the artifact leaves it unset, and the reload skips the check.
        runCatching { variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.ASSETS) }.getOrNull()?.let { merged ->
          project.tasks.withType(HotReloadTask::class.java).configureEach { task ->
            if (task.name == "hotReload$compilationCap") task.installedAssetsDir.set(merged)
          }
        }
      }
      // Local JVM unit tests (`test<Variant>UnitTest`) run the instrumented debug classes on a plain host JVM, with no
      // Android process and no APK assets. The baseline reaches them as generated java resources of the unit-test
      // component: AGP carries it onto the test runtime classpath through its own model, which is
      // configuration-cache-safe and survives AGP's late classpath assignment (a config-time `Test.classpath +=` or an
      // execution-time mutation is discarded under AGP 9 with the configuration cache). The directory holds `.bytes`
      // entries (the java-res merge strips `.class` resources) plus the `hotswan-v2/classes.index` sidecar, so the
      // runtime's host-JVM self-bootstrap works with no consumer setup.
      //
      // The tests load the instrumented classes of every library this module depends on as well, so their baselines
      // are merged in, as the app's APK merges them (#64). Without them a library's coroutines and
      // hoisted composable lambdas, which have no compiled body to fall back to, ran as type defaults. One merged
      // directory with one index, because the java-res merge keeps a single `hotswan-v2/classes.index`.
      if (variant !is ApplicationVariant) {
        CrossModuleArtifacts.publishUnitTestBaseline(project, variant.name, packageAssetsTask)
      }
      (variant as? com.android.build.api.variant.HasUnitTest)?.unitTest?.let { unitTest ->
        val unitTestBaselineTask = project.tasks.register(
          "package${variantCap}UnitTestInterpBaseline",
          PackageInterpAssetsTask::class.java,
        ) { task ->
          packsThisCompilation(task)
          task.libraryBaselines.from(
            CrossModuleArtifacts.onClasspath(project, unitTest.runtimeConfiguration, CrossModuleArtifacts.Channel.UNIT_TEST_BASELINE),
          )
        }
        unitTest.sources.resources?.addGeneratedSourceDirectory(unitTestBaselineTask, PackageInterpAssetsTask::outputDir)
      }
    }
  }

  /**
   * Checks against the task graph what the requested task names could only guess
   * ([InterpreterCompilerGradlePlugin.onlyDebugWorkRequested]), for the one module shape that guess decides: an AGP-KMP
   * library, whose single compilation every variant of this application gets.
   *
   *  - A non-[debuggable] variant packaged while such a library is instrumented in this build is refused: it would ship
   *    dispatch stubs into a process that never starts HotSwan, and crash.
   *  - A [debuggable] variant being reloaded while such a library is compiled plain is refused (the reload could not
   *    reach it); being packaged or installed, it is reported once, with the remedy.
   *
   * Configuration-time `whenReady`, like the iOS release gate: nothing is serialized into the configuration cache, a
   * refusal stores no entry, and a cache hit replays a graph these checks already passed.
   */
  private fun checkKmpLibrariesAgainstTaskGraph(project: Project, variantName: String, debuggable: Boolean) {
    project.gradle.taskGraph.whenReady { graph ->
      val verdict = InterpreterCompilerGradlePlugin.kmpTaskGraphVerdict(
        appPath = project.path,
        variantName = variantName,
        debuggable = debuggable,
        // Only this application's own candidate tasks are asked about: isolated projects forbids reading the tasks
        // other projects put in the graph.
        scheduledTaskPaths = InterpreterCompilerGradlePlugin.kmpTaskGraphCandidatePaths(project.path, variantName)
          .filterTo(HashSet()) { graph.hasTask(it) },
        instrumentedLibraries = InterpreterCompilerGradlePlugin.recordedKmpLibraries(
          project,
          InterpreterCompilerGradlePlugin.KMP_LIBRARIES_INSTRUMENTED_KEY,
        ),
        plainLibraries = InterpreterCompilerGradlePlugin.recordedKmpLibraries(
          project,
          InterpreterCompilerGradlePlugin.KMP_LIBRARIES_PLAIN_KEY,
        ),
        requestedTasks = InterpreterCompilerGradlePlugin.requestedTaskNames(project.gradle),
      )
      when (verdict) {
        is InterpreterCompilerGradlePlugin.Companion.KmpGraphVerdict.Refuse -> throw GradleException(verdict.message)
        is InterpreterCompilerGradlePlugin.Companion.KmpGraphVerdict.Warn -> project.logger.warn(verdict.message)
        InterpreterCompilerGradlePlugin.Companion.KmpGraphVerdict.Pass -> Unit
      }
    }
  }

  /**
   * Raises the `minSdk` of the variants HotSwan instruments to `max(existing, 26)`.
   *
   * `:interpreter-runtime`'s `ReflectionArtBridge` calls polymorphic `MethodHandle.invoke(...)` /
   * `MethodHandle.asSpreader().invoke(...)`, which D8 only lowers at `--min-api 26+`; below that D8 fails with
   * "MethodHandle.invoke and MethodHandle.invokeExact are only supported starting with Android O (--min-api 26)". A
   * consumer must not need to know that, so it is raised for them, but only where the runtime lands.
   *
   * Applied in [AndroidComponentsExtension.beforeVariants] (the only variant callback with a mutable `minSdk`,
   * [com.android.build.api.variant.VariantBuilder.setMinSdk]; `onVariants` is too late). In an application module
   * only to debuggable build types (`debug` by default plus any custom debuggable type), wider than the variants HotSwan
   * instruments ([InterpreterCompilerGradlePlugin.shouldWireVariant]) on purpose: it is every variant that may carry the
   * runtime, and a debuggable `staging` does when it takes a library's `debug` variant through `matchingFallbacks`, as
   * does every variant with `debugOnly = false`. In a library module only to `debug`, the one variant its own runtime
   * (`debugImplementation`) lands in: the app dexes a library at the app's `minSdk`, and a floored library variant
   * raises the `minSdk` every consuming app variant must meet. Either way:
   *   1. HotSwan is dev-only; the runtime and its `MethodHandle` bridge are only exercised on a debuggable build.
   *   2. A `release` build is what a consumer ships, and silently raising its `minSdk` would change the app's device
   *      eligibility. A release build that still carries the runtime and targets `minSdk < 26` gets AGP's normal D8
   *      error, the correct visible signal.
   *
   * Classic AGP and AGP-KMP (`com.android.kotlin.multiplatform.library`, whose
   * [com.android.build.api.variant.KotlinMultiplatformAndroidComponentsExtension] is a subtype of
   * [AndroidComponentsExtension]) are both covered by the single `findByType` lookup. An AGP-KMP android-library
   * variant has no build type and is the one variant every consumer variant gets, so it is floored exactly when it is
   * instrumented: in every build without `debugOnly`, else in a build asked for debug work only
   * ([InterpreterCompilerGradlePlugin.instrumentsBuildTypeAgnosticLibraries]). A no-op when `minSdk >= 26` already.
   */
  fun floorMinSdkForInstrumentedVariants(project: Project) {
    val androidComponents =
      project.extensions.findByType(AndroidComponentsExtension::class.java) ?: return
    // The consumer's `android { }` DSL, to read a build type's `isDebuggable` flag (application modules only; see
    // [shouldFloorMinSdk]). `CommonExtension` is the shape-agnostic super of `ApplicationExtension` /
    // `LibraryExtension`; AGP-KMP android-library has none (its variants carry a null build type).
    val commonExtension =
      project.extensions.findByType(com.android.build.api.dsl.CommonExtension::class.java)
    androidComponents.beforeVariants(androidComponents.selector().all()) { variantBuilder ->
      if (!project.shouldFloorMinSdk(variantBuilder.buildType, commonExtension)) return@beforeVariants
      val current = variantBuilder.minSdk
      if (current == null || current < MIN_SDK_FLOOR) {
        project.logger.info(
          "[HotSwan v2] Raising minSdk of variant '${variantBuilder.name}' from " +
            "${current ?: "(unset)"} to $MIN_SDK_FLOOR — :interpreter-runtime's " +
            "ReflectionArtBridge uses polymorphic MethodHandle.invoke, which D8 only " +
            "dexes at min-api $MIN_SDK_FLOOR+. (Debuggable variants only; release is untouched.)",
        )
        variantBuilder.minSdk = MIN_SDK_FLOOR
      }
    }
  }

  /**
   * [InterpreterCompilerGradlePlugin.compilationBuildTypeVerdict] for the Android compilation [compilationName] of
   * [project] (case kept), from the module's `android { }` build types and [debuggableFlag], the flag the variant
   * wiring gate ([shouldWireVariant]) reads. `null` without that DSL. Asked by `isApplicable`, so a compilation is
   * instrumented exactly where its variant is wired.
   */
  fun compilationBuildTypeVerdict(project: Project, compilationName: String): Boolean? {
    val commonExtension =
      project.extensions.findByType(com.android.build.api.dsl.CommonExtension::class.java) ?: return null
    return InterpreterCompilerGradlePlugin.compilationBuildTypeVerdict(compilationName, commonExtension.buildTypes.names) {
      debuggableFlag(commonExtension, it)
    }
  }

  /**
   * The `debuggable` flag of [buildTypeName] in an application module's `android { }` DSL, `null` in any other module
   * (or when the build type is not found), where the build type's name decides. A library build type has a flag too
   * (AGP 9.2.1's DSL `BuildType` implements both `ApplicationBuildType` and `LibraryBuildType`), but it is the library's,
   * not the consuming app variant's: a library `tv` copied from `debug` reported `true`, was floored to 26, and its
   * non-debuggable app `tv` at 24 then failed the manifest merge.
   */
  private fun debuggableFlag(
    commonExtension: com.android.build.api.dsl.CommonExtension?,
    buildTypeName: String?,
  ): Boolean? {
    if (commonExtension !is com.android.build.api.dsl.ApplicationExtension) return null
    val resolved = buildTypeName?.let { commonExtension.buildTypes.findByName(it) }
    return (resolved as? com.android.build.api.dsl.ApplicationBuildType)?.isDebuggable
  }

  /**
   * The variant wiring gate under `debugOnly`: [InterpreterCompilerGradlePlugin.shouldWireVariant] with the flag
   * [debuggableFlag] reads, and for an AGP-KMP library variant (no build type) the build's one decision for it.
   */
  private fun Project.shouldWireVariant(
    buildTypeName: String?,
    commonExtension: com.android.build.api.dsl.CommonExtension?,
  ): Boolean = InterpreterCompilerGradlePlugin.shouldWireVariant(
    buildTypeName,
    debuggableFlag(commonExtension, buildTypeName),
    InterpreterCompilerGradlePlugin.instrumentsBuildTypeAgnosticLibraries(this),
  )

  /**
   * Resolves the AGP DSL types for a variant's build type and delegates to the pure
   * [InterpreterCompilerGradlePlugin.shouldFloorMinSdk], with the flag [debuggableFlag] reads.
   */
  private fun Project.shouldFloorMinSdk(
    buildTypeName: String?,
    commonExtension: com.android.build.api.dsl.CommonExtension?,
  ): Boolean {
    val isDebuggable = debuggableFlag(commonExtension, buildTypeName)
    // Without `debugOnly` an AGP-KMP library is instrumented, with the runtime, in every build.
    val debugOnly = extensions.getByType(InterpreterExtension::class.java).debugOnly.get()
    return InterpreterCompilerGradlePlugin.shouldFloorMinSdk(
      buildTypeName,
      isDebuggable,
      !debugOnly || InterpreterCompilerGradlePlugin.instrumentsBuildTypeAgnosticLibraries(this),
    )
  }
}
