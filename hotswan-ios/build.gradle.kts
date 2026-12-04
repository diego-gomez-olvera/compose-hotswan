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
    kotlin("multiplatform")
    // klib ABI guard; applied at the root, where BCV's extension lives.
    id("org.jetbrains.kotlinx.binary-compatibility-validator")
    // Used by `HotSwanReloadableRoot`, whose SaveableStateRegistry survives a warm-restart reload.
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
    // Lets iosTest declare a real `@Serializable` fixture for the serializable savers; the main klib gets no
    // generated code.
    kotlin("plugin.serialization")
    id("com.vanniktech.maven.publish")
    // Licence headers; see the `spotless { }` block below.
    id("com.diffplug.spotless")
}

group = project.property("GROUP") as String
version = project.property("VERSION_NAME") as String

// ── klib ABI guard ──────────────────────────────────────────────────────────────────────────────────
// Covers the three artifacts this build publishes (`interpreter-runtime-ios`, `:interpreter-runtime-compose`,
// `:interpreter-runtime-native`), whose symbols the compiler resolves by name. Unpublished test and fixture
// projects are ignored. Run `./gradlew apiDump` after an intended ABI change and commit the .api diff.
apiValidation {
    ignoredProjects += listOf("interpreter-testbed", "cross-module-consumer", "ui-consumer")
    @OptIn(kotlinx.validation.ExperimentalBCVApi::class)
    klib {
        // These modules publish klibs, which the JVM-mode dump cannot see.
        enabled = true
    }
}

// Licence headers. This separate build is not reached by the root build's spotless setup; it uses the same
// templates. Headers only, because the tree mixes 2- and 4-space indentation.
spotless {
    val copyrightKt = rootProject.file("../spotless/copyright.kt")
    val copyrightKts = rootProject.file("../spotless/copyright.kts")
    val copyrightXml = rootProject.file("../spotless/copyright.xml")
    // The templates live in the parent repository; fail rather than silently enforce nothing.
    listOf(copyrightKt, copyrightKts, copyrightXml).forEach {
        require(it.isFile) {
            "hotswan-ios: licence header template not found at ${it.absolutePath} — refusing to " +
                "configure spotless with no header to enforce."
        }
    }
    kotlin {
        target("**/*.kt")
        targetExclude("**/build/**/*.kt", "**/.gradle/**/*.kt")
        licenseHeaderFile(copyrightKt)
    }
    format("kts") {
        target("**/*.kts")
        targetExclude("**/build/**/*.kts", "**/.gradle/**/*.kts")
        licenseHeaderFile(copyrightKts, "(^(?![\\/ ]\\*).*$)")
    }
    // Declared so the first `.xml` added gets a header too.
    format("xml") {
        target("**/*.xml")
        targetExclude("**/build/**/*.xml", "**/.gradle/**/*.xml")
        licenseHeaderFile(copyrightXml, "(<[^!?])")
    }
}

// ── The root build's version ────────────────────────────────────────────────────────────────────────
// The fixture modules resolve `interpreter-compiler` from mavenLocal, where the root build publishes it under
// the root's `VERSION_NAME`. This build's own `VERSION_NAME` differs on line-qualified publishes
// (`2.0.0-kotlin2.3-SNAPSHOT`), so read the root's property instead of hardcoding a version.
extra["hotswanRootVersion"] = run {
    val rootProps = rootDir.parentFile.resolve("gradle.properties")
    require(rootProps.isFile) { "hotswan-ios: cannot find the root build's gradle.properties at $rootProps" }
    rootProps.readLines()
        .firstNotNullOfOrNull { it.trim().removePrefix("VERSION_NAME=").takeIf { v -> v != it.trim() } }
        ?: error("hotswan-ios: no VERSION_NAME in $rootProps")
}

// ---------------------------------------------------------------------------------------------
// Kotlin-line <-> published-coordinate guard.
//
// The runtime is published once per Kotlin line, because an older compiler refuses a klib's newer
// `abi_version`. `-PhotswanIosKotlinVersion` (the ABI) and `-PVERSION_NAME` (the coordinate) are independent
// switches; if they disagree, consumers resolve a klib they cannot read. Checked once at configuration time
// (both are build-global); must stay in sync with `InterpreterCompilerGradlePlugin.iosRuntimeVersionFor`.
// ---------------------------------------------------------------------------------------------
run {
    fun line(version: String, what: String): String {
        val parts = version.substringBefore('-').split('.')
        val major = parts.getOrNull(0)?.toIntOrNull()
        val minor = parts.getOrNull(1)?.toIntOrNull()
        require(major != null && minor != null) {
            "hotswan-ios: `$what` must be a `major.minor.patch` Kotlin version, was '$version'."
        }
        return "$major.$minor"
    }
    val builtLine = line(project.property("hotswanIosKotlinVersion") as String, "hotswanIosKotlinVersion")
    val defaultLine =
        line(project.property("hotswanIosDefaultKotlinVersion") as String, "hotswanIosDefaultKotlinVersion")
    // Equality, not `>=`: the plain coordinate carries exactly one ABI.
    val expectedQualifier = if (builtLine == defaultLine) "" else "-kotlin$builtLine"
    val versionName = version.toString()
    // Anchored, so malformed qualifiers such as `-kotlin2.3.1` or `-kotlin2.3-beta1` are rejected.
    val actualQualifier =
        Regex("-kotlin\\d+\\.\\d+(?=(-SNAPSHOT)?$)").find(versionName)?.value ?: ""
    val kotlinVersion = project.property("hotswanIosKotlinVersion") as String
    require(actualQualifier == expectedQualifier) {
        buildString {
            append("hotswan-ios: the Kotlin line being BUILT and the coordinate being PUBLISHED disagree.\n")
            append("  building with Kotlin : $kotlinVersion (stamps abi_version=$builtLine.0)\n")
            append("  publishing as version: $versionName\n")
            append("  the plain coordinate carries the Kotlin $defaultLine line.\n")
            if (expectedQualifier.isEmpty()) {
                append(
                    "  Kotlin $builtLine IS that line, so VERSION_NAME must carry NO `-kotlin<major>.<minor>` " +
                        "qualifier (found '$actualQualifier').",
                )
            } else {
                append(
                    "  Kotlin $builtLine is a DIFFERENT line, so VERSION_NAME must end with the " +
                        "'$expectedQualifier' qualifier (optionally followed by -SNAPSHOT); found " +
                        (if (actualQualifier.isEmpty()) "none" else "'$actualQualifier'") + ".\n",
                )
                append("  e.g. -PhotswanIosKotlinVersion=$kotlinVersion -PVERSION_NAME=2.0.0$expectedQualifier-SNAPSHOT")
            }
        }
    }
}

kotlin {
    // Shipping targets: arm64 device and simulator (Compose Multiplatform 1.11 publishes no iosX64 variant).
    // The library is static; the reload framework it `dlopen`s is the dynamic one built by the plugin.
    listOf(
        iosSimulatorArm64(),
        iosArm64(),
    ).forEach { target ->
        target.binaries.framework {
            baseName = "HotSwanIos"
            isStatic = true
        }
    }

    sourceSets {
        iosMain.dependencies {
            // Pure-transport reload runtime (socket server and codecs).
            implementation(project(":interpreter-runtime-native"))
            // Compose-coupled runtime (reload registry, interpreter, exit registry).
            implementation(project(":interpreter-runtime-compose"))
            // Compile-only, so HotSwan never changes the app's Compose version: an `implementation`
            // dependency would join the app's conflict resolution and could upgrade it, which changes
            // behaviour (CMP 1.11, for example, computes iOS safe-area insets differently). Every target app
            // already has Compose; the symbols resolve at its final link. Keep in sync with
            // `interpreter-runtime-compose`, since one `implementation` anywhere would bring the upgrade back.
            compileOnly(compose.runtime)
            compileOnly(compose.runtimeSaveable)
            // `ComposeUIViewController`, wrapped by `hotSwanComposeUIViewController` (HotSwanEntry.kt).
            compileOnly(compose.ui)
            // The save form of `rememberSerializable`; compile-only because the app owns the savedstate version
            // (1.3.3 is what the JetBrains 1.3.6 facade redirects to on native).
            compileOnly("androidx.savedstate:savedstate:1.3.3")
            // Used by `hotswanSerializableSaver`; compile-only because the app owns the version.
            compileOnly("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            // compileOnly dependencies are invisible to tests, so the test binary declares its own.
            implementation(compose.runtime)
            implementation(compose.runtimeSaveable)
            implementation(compose.ui)
            // Tests build real `SavedState`s for the codec round-trip.
            implementation("androidx.savedstate:savedstate:1.3.3")
            // Tests round-trip a real `@Serializable` fixture.
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
            // Drives a headless composition (Recomposer + BroadcastFrameClock) in tests.
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
        }
    }
}
