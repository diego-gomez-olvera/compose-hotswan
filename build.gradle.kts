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
plugins {
  // Gives the root a `check` (and `build`), so root-level gates below run with `./gradlew check`.
  base
  alias(libs.plugins.android.application) apply false
  alias(libs.plugins.android.library) apply false
  alias(libs.plugins.kotlin.jvm) apply false
  alias(libs.plugins.kotlin.compose) apply false
  // AGP 9.0+ provides built-in Kotlin support; no separate kotlin-android plugin needed.
  alias(libs.plugins.intellij.platform) apply false
  alias(libs.plugins.nexus.plugin) apply false
  alias(libs.plugins.binary.compatibility.validator) apply false
  alias(libs.plugins.spotless) apply false
}

subprojects {
  // `:plugin` only enforces the licence header. ktlint at `indent_size = 2` would reformat the IDE
  // plugin sources wholesale.
  if (name == "plugin") {
    apply(plugin = rootProject.libs.plugins.spotless.get().pluginId)
    configure<com.diffplug.gradle.spotless.SpotlessExtension> {
      kotlin {
        target("**/*.kt")
        targetExclude("**/build/**/*.kt")
        // No ktlint here (see above); header only.
        licenseHeaderFile(rootProject.file("spotless/copyright.kt"))
      }
      format("kts") {
        target("**/*.kts")
        targetExclude("**/build/**/*.kts")
        licenseHeaderFile(rootProject.file("spotless/copyright.kts"), "(^(?![\\/ ]\\*).*$)")
      }
    }
    return@subprojects
  }

  apply(plugin = rootProject.libs.plugins.spotless.get().pluginId)

  configure<com.diffplug.gradle.spotless.SpotlessExtension> {
    kotlin {
      target("**/*.kt")
      targetExclude("**/build/**/*.kt")
      ktlint().editorConfigOverride(mapOf(
        "indent_size" to 2,
        "continuation_indent_size" to 2,
        "max_line_length" to "off",
      ))
      licenseHeaderFile(rootProject.file("spotless/copyright.kt"))
    }
    format("kts") {
      target("**/*.kts")
      targetExclude("**/build/**/*.kts")
      licenseHeaderFile(rootProject.file("spotless/copyright.kts"), "(^(?![\\/ ]\\*).*$)")
    }
    format("xml") {
      target("**/*.xml")
      targetExclude("**/build/**/*.xml")
      licenseHeaderFile(rootProject.file("spotless/copyright.xml"), "(<[^!?])")
    }
  }
}

// ── Consumer metadata floor ────────────────────────────────────────────────────────────────────
//
// This build compiles with the current Kotlin, but kotlinc stamps `@kotlin.Metadata(mv = …)` with the
// language version, and metadata readers (Hilt/Dagger's `kotlin-metadata-jvm`, Moshi, Room, …) refuse
// versions newer than they know:
//
//   [Hilt] Provided Metadata instance has version 2.4.0, while maximum supported version is 2.3.0
//
// So modules that land on a consumer's compile or annotation-processing classpath compile at the floor of
// the supported consumer range, rather than asking consumers to force a newer `kotlin-metadata-jvm`.
// This does not make compiler-plugin modules loadable on an older kotlinc; that is handled by a reflective
// shim and checked by `ConsumerFloorLinkageTest`.
val consumerFacingModules = setOf(
  "protocol",
  "interpreter-runtime-core",
  "interpreter-runtime",
  "interpreter-compiler",
  "interpreter-compiler-pre",
  "interpreter-compiler-gradle",
  "interpreter-settings-gradle",
  "preview",
)

subprojects {
  if (name !in consumerFacingModules) return@subprojects
  val floor = rootProject.libs.versions.kotlin.consumer.floor.get()
  val floorVersion = org.jetbrains.kotlin.gradle.dsl.KotlinVersion.fromVersion(
    floor.split('.').take(2).joinToString("."),
  )

  // (1) Metadata stamp, for production compilations only: tests need the current compiler's API, and an
  // `apiVersion` floor would hide newer `@SinceKotlin` declarations they use.
  tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>>().configureEach {
    if (name.contains("test", ignoreCase = true)) return@configureEach
    compilerOptions {
      languageVersion.set(floorVersion)
      apiVersion.set(floorVersion)
    }
  }

  // (2) The published stdlib. KGP adds `kotlin-stdlib:<coreLibrariesVersion>` to the POM at `compile` scope,
  // which would silently upgrade the consumer's stdlib (and feed newer metadata to Hilt), so pin it to the
  // floor. JVM modules apply `KotlinBasePlugin` and Android modules (AGP 9 built-in Kotlin) apply
  // `KotlinBaseApiPlugin`; both are hooked.
  val pinCoreLibraries = {
    extensions.findByType(org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension::class.java)
      ?.coreLibrariesVersion = floor
  }
  plugins.withType<org.jetbrains.kotlin.gradle.plugin.KotlinBasePlugin>().configureEach {
    pinCoreLibraries()
  }
  plugins.withType<org.jetbrains.kotlin.gradle.plugin.KotlinBaseApiPlugin>().configureEach {
    pinCoreLibraries()
  }
  afterEvaluate { pinCoreLibraries() }
}

// ── Public-API guard: `explicitApi()` + binary-compatibility-validator ──────────────────────────
//
// Keyed on the publish plugin, so every module that ships to Maven Central gets `explicitApi()` and an
// `apiCheck` that fails until its dump is committed. (`hotswan-ios` is a separate build with its own block.)
//
//     ./gradlew apiCheck     # part of `check`
//     ./gradlew apiDump      # after an intended API change; commit the .api diff
val publishPluginId = libs.plugins.nexus.plugin.get().pluginId
val bcvPluginId = libs.plugins.binary.compatibility.validator.get().pluginId
// Classpath for BCV's worker in the Android bridge below (BCV only builds it on the JVM/KMP path). Missing
// kotlin-metadata-jvm fails at runtime with `NoClassDefFoundError: kotlin/metadata/jvm/JvmMetadataUtil`.
val bcvWorkerRuntime = listOf(
  "org.ow2.asm:asm:${libs.versions.asm.get()}",
  "org.ow2.asm:asm-tree:${libs.versions.asm.get()}",
  "org.jetbrains.kotlin:kotlin-metadata-jvm:${libs.versions.kotlin.asProvider().get()}",
)

subprojects {
  plugins.withId(publishPluginId) {
    // (1) Explicit API mode, strict; hooked for both Kotlin plugin shapes, as in `pinCoreLibraries`.
    val enableExplicitApi = {
      extensions.findByType(org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension::class.java)
        ?.explicitApi()
    }
    plugins.withType<org.jetbrains.kotlin.gradle.plugin.KotlinBasePlugin>().configureEach {
      enableExplicitApi()
    }
    plugins.withType<org.jetbrains.kotlin.gradle.plugin.KotlinBaseApiPlugin>().configureEach {
      enableExplicitApi()
    }
    afterEvaluate { enableExplicitApi() }

    // (2) Applied per project; applying BCV at the root would require listing every unpublished module.
    apply(plugin = bcvPluginId)

    // (3) Android bridge. BCV only hooks the `kotlin`, `kotlin-android` and `kotlin-multiplatform` plugin
    // ids, which AGP 9's built-in Kotlin does not apply, so BCV's own task types are wired by hand against
    // the published `release` compilation.
    plugins.withId("com.android.library") {
      afterEvaluate {
        val release = extensions
          .getByType(org.jetbrains.kotlin.gradle.dsl.KotlinAndroidProjectExtension::class.java)
          .target.compilations.getByName("release")
        val apiFileName = "$name.api"
        val worker = configurations.create("bcvApiWorkerClasspath") {
          isCanBeConsumed = false
          isCanBeResolved = true
        }
        bcvWorkerRuntime.forEach { dependencies.add(worker.name, it) }

        val apiBuild = tasks.register("apiBuild", kotlinx.validation.KotlinApiBuildTask::class.java) {
          runtimeClasspath.from(worker)
          // Not `inputDependencies`: the worker ignores it, and resolving `releaseCompileClasspath` without
          // AGP's `artifactType` attribute fails with a variant ambiguity. Not `release.output.classesDirs`,
          // which is empty under AGP 9's built-in Kotlin; the compile task's `destinationDirectory` is used.
          inputClassesDirs.from(
            release.compileTaskProvider.flatMap {
              (it as org.jetbrains.kotlin.gradle.tasks.KotlinCompileTool).destinationDirectory
            },
          )
          outputApiFile.set(layout.buildDirectory.file("api/$apiFileName"))
          dependsOn(release.compileTaskProvider)
        }
        val apiCheck = tasks.register(
          "apiCheck",
          kotlinx.validation.KotlinApiCompareTask::class.java,
        ) {
          group = "verification"
          description = "Checks signatures of the release variant against the checked-in .api dump."
          projectApiFile.set(layout.projectDirectory.file("api/$apiFileName"))
          generatedApiFile.set(apiBuild.flatMap { it.outputApiFile })
        }
        tasks.register("apiDump", Copy::class.java) {
          group = "other"
          description = "Rewrites the checked-in .api dump from the release variant."
          from(apiBuild.flatMap { it.outputApiFile })
          into(layout.projectDirectory.dir("api"))
        }
        tasks.named("check") { dependsOn(apiCheck) }
      }
    }
  }
}

// Coverage assertion for the public-API guard: `apiCheck` cannot notice a published module that was never
// wired at all, so `verifyApiGuardCoverage` checks that every published module has an `apiCheck` and a dump.
val apiGuardPublished = objects.setProperty(String::class.java)
val apiGuardGuarded = objects.setProperty(String::class.java)
val apiGuardDumped = objects.setProperty(String::class.java)
val apiGuardSignatureLines = objects.property(Int::class.java)

tasks.register("verifyApiGuardCoverage") {
  group = "verification"
  description = "Fails if a module that publishes to Maven Central is outside the public-API guard."
  val published = apiGuardPublished
  val guarded = apiGuardGuarded
  val dumped = apiGuardDumped
  val lines = apiGuardSignatureLines
  outputs.upToDateWhen { false }
  doLast {
    val p = published.get().sorted()
    val g = guarded.get()
    val d = dumped.get()
    println(
      "public API guard: ${p.size} published module(s), ${g.size} guarded, " +
        "${d.size} dump(s) checked in, ${lines.get()} signature line(s)",
    )
    val unguarded = p.filterNot { it in g }
    val undumped = p.filterNot { it in d }
    check(unguarded.isEmpty()) {
      "these modules publish to Maven Central but have no apiCheck — their public surface can " +
        "change with nothing noticing: $unguarded"
    }
    check(undumped.isEmpty()) {
      "these modules publish to Maven Central but have no checked-in api/<module>.api dump. " +
        "Run `./gradlew apiDump` and commit the result: $undumped"
    }
    check(p.isNotEmpty()) { "no published module was found at all — this gate inspected nothing." }
  }
}

tasks.named("check") { dependsOn("verifyApiGuardCoverage") }

gradle.projectsEvaluated {
  var lines = 0
  subprojects.forEach { p ->
    if (!p.plugins.hasPlugin(publishPluginId)) return@forEach
    apiGuardPublished.add(p.name)
    if (p.tasks.findByName("apiCheck") != null) apiGuardGuarded.add(p.name)
    val dump = p.file("api/${p.name}.api")
    if (dump.isFile) {
      apiGuardDumped.add(p.name)
      lines += dump.readLines().count { it.isNotBlank() }
    }
  }
  apiGuardSignatureLines.set(lines)
}
