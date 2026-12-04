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
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.intellij.platform)
}

group = project.property("GROUP") as String
version = project.property("VERSION_NAME") as String

repositories {
  mavenCentral()
  google()

  intellijPlatform {
    defaultRepositories()
  }
}

dependencies {
  compileOnly(libs.kotlinx.coroutines.core)
  implementation("org.ow2.asm:asm:9.7.1")
  implementation("com.android.tools.smali:smali-dexlib2:3.0.3")

  testImplementation("junit:junit:4.13.2")

  intellijPlatform {
    intellijIdeaCommunity("2025.2")
    bundledPlugin("org.jetbrains.kotlin")
    // The Tooling API the reload launches Gradle through, from the IDE's own Gradle plugin (an optional
    // dependency: without it the reload spawns ./gradlew).
    bundledPlugin("com.intellij.gradle")
    pluginVerifier()
    testFramework(TestFrameworkType.Platform)
  }
}

intellijPlatform {
  buildSearchableOptions = false

  pluginConfiguration {
    ideaVersion {
      sinceBuild = "251"
      // No upper bound, so new IDE releases never make the plugin disappear from Marketplace. API
      // compatibility is checked per release by the Plugin Verifier (pluginVerifier() above); add an
      // untilBuild only if a specific future build breaks.
      untilBuild = provider { null }
    }

    description = """
      <b>Compose HotSwan</b>: fast, reliable hot reload for Compose &mdash; Android, JVM Desktop, and the iOS simulator.
      <br/><br/>
      Edit Kotlin, save, and the change appears in the already-running app &mdash; no reinstall, and on Android and JVM Desktop no restart at all. On the iOS simulator the two fast tiers keep the process and the composition; the fallback tier restarts the Kotlin world in place and restores saveable state.
      <br/><br/>
      <b>Platforms:</b>
      <ul>
        <li><b>Android</b> (Jetpack Compose) &mdash; <b>Stable</b>. A warm edit lands in seconds without a reinstall, and a literal-only edit (a colour, a dp, a string) bypasses Gradle entirely.</li>
        <li><b>JVM Desktop</b> (Compose Multiplatform) &mdash; <b>Supported</b>. The same interpreter drives a desktop window and a device from one save.</li>
        <li><b>iOS simulator</b> (Compose Multiplatform) &mdash; <b>Stable</b>. Three reload tiers &mdash; an op-stream pushed over a socket, a <code>dlopen</code>-able reload delta, and a Kotlin/Native warm restart. The two fast tiers keep the process and the composition; the warm restart re-seeds saveable state from disk. Non-serializable <code>remember</code> does not survive it, and an edit that moves a composable's slot shape may reset that one composable's state. Real iOS devices are not supported.</li>
      </ul>
      <b>Key features:</b>
      <ul>
        <li><b>Beyond composables</b>: ViewModels, repositories and ordinary Kotlin reload too, not just composable function bodies</li>
        <li><b>Resource Hot Reload</b>: change existing string, color, dimen and integer resource values without restarting the app (Android)</li>
        <li><b>Honest reporting</b>: a reload that did not reach the screen says so, by name, instead of reporting a green</li>
        <li><b>Screenshot Snapshot</b>: captures device screenshots after each reload with code diff tracking and a visual gallery</li>
        <li><b>Multi-Module Support</b>: works across all Gradle modules in your project automatically, Gradle isolated projects included</li>
        <li><b>Command line</b>: the <code>hotswan</code> CLI sets HotSwan up and runs the same reload without the IDE, for you or a coding agent</li>
        <li><b>One-Click Setup</b>: add the Gradle plugin, press Start, and you're ready to go</li>
      </ul>
    """.trimIndent()

    // The entries below mirror `CHANGELOG.md`; `ChangeNotesContractTest` fails the build if the newest
    // heading stops naming `VERSION_NAME`. `patchPluginXml` writes `<change-notes>` from here, so plugin.xml
    // carries no copy.
    changeNotes = """
      <h3>2.4.1</h3>
      <p>2.4.1 adds <code>hotswan setup</code>, which applies the HotSwan Gradle plugin to your project for you, and
      fixes the build failures, crashes and wrong reload results reported on 2.4.0.</p>
      <ul>
      <li><b>Update the IDE plugin and the Gradle plugin together,</b> then run your app once before your first
      save. With Gradle isolated projects, update the settings plugin too.</li>
      <li><b>New: <code>hotswan setup</code>.</b> It adds the plugin to your version catalog and build scripts and
      checks that Gradle applies it. <code>hotswan agent init</code> also writes a Claude Code skill that sets
      HotSwan up.</li>
      <li><b>Fixed build failures:</b> modules using kapt, an anonymous object with a suspend function in a property
      initializer (D8), Gradle isolated projects on Gradle 9.7 and newer, Android KMP libraries with
      <code>debugOnly = false</code>, and <code>protected</code> calls into a superclass in another package.</li>
      <li><b>Fixed crashes:</b> an inline function with a <code>crossinline suspend</code> block called from another
      module, a <code>@JvmStatic</code> function on an <code>object</code>, and an anonymous object stored in a field
      typed with an interface.</li>
      <li><b>An edit inside a declaration HotSwan does not hot reload is no longer reported as applied,</b> and the
      IDE names only the declarations the edit changed.</li>
      <li><b>In the IDE:</b> the application ID is found when the build computes it, and the save watchdog no longer
      warns after a successful reload on Windows.</li>
      <li><b>Command line:</b> UTF-8 output on Windows, Compose Multiplatform resource edits named instead of "no
      change", no missed compile right after a build, and the installer works on macOS.</li>
      </ul>
      <h3>2.4.0</h3>
      <p>2.4.0 adds <code>hotswan</code>, a command line that hot reloads your app without the IDE, and supports
      Kotlin 2.5.0 and Gradle isolated projects. It also fixes the build failures, launch crashes and blank screens
      reported since 2.3.0.</p>
      <ul>
      <li><b>Update the IDE plugin and the Gradle plugin together,</b> then run your app once before your first
      save.</li>
      <li><b>New: <code>hotswan</code>, hot reload from the command line.</b> <code>hotswan run</code> builds and
      launches the app, <code>hotswan reload</code> pushes your edits and checks the screen from outside the app,
      and <code>hotswan watch</code> reloads on every save. <code>--json</code>, an MCP server that needs no IDE
      (<code>hotswan mcp</code>) and <code>hotswan agent init</code> make it usable by coding agents. Install it
      with <code>cli/install.sh</code>.</li>
      <li><b>Kotlin 2.5.0 support.</b> With HotSwan applied, every Kotlin 2.5.0 compile failed with an internal
      compiler error. Android apps and the iOS simulator now build and hot reload on it, and a warning names a
      project Kotlin newer than any HotSwan was verified with.</li>
      <li><b>Gradle isolated projects.</b> Add <code>id("com.github.skydoves.compose.hotswan.settings")</code> to
      <code>settings.gradle.kts</code> (Gradle 8.8 or newer) and HotSwan configures, builds and reloads with
      isolated projects on.</li>
      <li><b>Compose Previews run with HotSwan applied.</b> They threw <code>Interpreter.dispatch called before the
      runtime was initialized</code>.</li>
      <li><b>Fixed launch crashes and blank screens:</b> apps without Material3, Android KMP libraries without
      Android resources, the first screen of every app on Kotlin 2.5, a function returning its own anonymous
      object, and value classes over <code>String</code>.</li>
      <li><b>Fixed build failures:</b> Gradle sync's "It is too late to add actions", functions returning a value
      class with a private constructor (<code>KeyboardType</code>, <code>ImeAction</code>), subclasses failing with
      <code>Expected value generated with NEW</code>, coroutine chains in property initializers,
      <code>flow.collect(::privateFunction)</code>, <code>File name too long</code>, and
      <code>allWarningsAsErrors</code> builds.</li>
      <li><b>The IDE routes more edits.</b> Modules registered under a name that differs from their folder, Android
      KMP libraries, and modules that get HotSwan from a convention plugin now reload; where the build scripts do
      not say, the IDE asks Gradle once.</li>
      <li><b>iOS: switching Kotlin versions no longer breaks the instant reload until a clean.</b></li>
      </ul>
      <h3>2.3.0</h3>
      <p>HotSwan is now free and open source under the Apache License 2.0.</p>
      <ul>
      <li><b>No licence, trial or subscription any more.</b> The licence check is gone, and the plugin no
      longer contacts any server.</li>
      <li><b>Works with the Gradle plugin versions already published, 2.0.0 to 2.2.0.</b> The IDE still sends
      the session argument those versions expect, so you can update the IDE plugin first.</li>
      <li><b>If an older Gradle plugin still refuses a reload,</b> the IDE says so and tells you to update
      <code>com.github.skydoves.compose.hotswan.compiler</code> to 2.3.0 or newer.</li>
      <li><b>Packaged Compose Desktop apps run your plain classes.</b> The JVM target is instrumented only in builds
      that run the app or run a HotSwan task; packaging, publishing and tests compile it plain, so a packaged app
      opens no reload port, and the HotSwan runtime library stays on its classpath, inactive. With 2.2.0 a packaged
      app crashed at launch, or kept the reload port open. A build that runs the app but compiles it without HotSwan
      now warns that saves will not reach it.</li>
      <li><b>The local bridge now requires a token.</b> The MCP server reads it from <code>.hotswan/bridge.json</code>,
      written with owner-only permissions on file systems that support them; the Palette page gets its own narrower
      token through its URL. After updating, restart your AI tool so it launches the bundled MCP server.</li>
      <li><b>Compose Multiplatform 1.12:</b> the Gradle plugin no longer warns about it. iOS apps on 1.12.0 reload
      through the instant path and desktop apps reload; on 1.12 the iOS delta tier can turn itself off when
      Kotlin/Native cannot cache some libraries, and structural edits then take the full warm restart. Apps on 1.11
      keep linking.</li>
      <li><b>Built with Kotlin 2.4.21.</b> Projects on Kotlin 2.3.21 or newer keep working.</li>
      <li><b>Verified on IntelliJ IDEA 2026.3 and Android Studio Rabbit (2026.2).</b> The plugin's code now
      targets the Kotlin runtime of the oldest supported IDE.</li>
      </ul>
      <h3>2.2.0</h3>
      <p>Most of this release is Android: structural saves spend far less time in HotSwan, keep more of your
      state and end amber far less often, and several stale screens and crashes are fixed. It also fixes two
      2.1.0 problems that stopped a launch or a build.</p>
      <ul>
      <li><b>Run your app once after upgrading, before your first save.</b> On Android and Compose Desktop, a
      structural save into an app another HotSwan version built is now refused before anything is applied,
      instead of pushing thousands of classes into it, enough to run the app out of memory.</li>
      <li><b>Fixed: release builds of apps with an Android KMP library crashed at launch,</b> and so did
      every HotSwan app in Android Studio's "Profile with low overhead". Release builds no longer carry
      HotSwan, and a profileable build no longer instruments your code, so both launch.</li>
      <li><b>Fixed: the iOS simulator build failed to link</b> when a remembered lambda declared its own
      <code>by</code> delegate. Remove the <code>hotswanIosMemoEveryCapture=false</code> workaround.</li>
      <li><b>Android: a structural save that edits composable bodies spends far less time in HotSwan.</b>
      Compose Desktop gets the same changes.</li>
      <li><b>Android: more of your state survives an edit.</b> A value edit that changes the value's length
      no longer rebuilds every visible <code>LazyColumn</code> item, and <code>rememberSaveable</code> state
      survives adding or removing a call around it.</li>
      <li><b>Android: far fewer amber results for edits that fully applied,</b> starting with the first save
      after every app start, which asked you to rebuild and reinstall.</li>
      <li><b>Android: fewer crashes and stale screens,</b> from changing a <code>rememberSaveable</code>'s
      type to adding a <code>launch</code> above a running ViewModel coroutine, and a save into an app
      Android has frozen (behind a sleeping screen, say) now fails in about 14 s with the remedy.</li>
      <li><b>iOS: an edited <code>LaunchedEffect</code> or <code>DisposableEffect</code> block runs after an
      instant reload</b> instead of leaving the old block running.</li>
      </ul>
      <h3>2.1.0</h3>
      <p>Most of this release is the iOS simulator: a structural save compiles only the files you changed,
      far more edits skip the native build, and many cases where a reload said "applied" over a stale
      screen, lost state or crashed the app are fixed.</p>
      <ul>
      <li><b>HotSwan's state is in the status bar,</b> so a session that did not start after an IDE restart
      no longer leaves your saves doing nothing in silence.</li>
      <li><b>Each save's Gradle build starts through a kept connection,</b> on every platform. "Launch Gradle
      through a kept connection (faster start)" in Settings → Tools → Compose HotSwan turns it off.</li>
      <li><b>Fixed: saves lost without a word.</b> A project under a folder named <code>src</code> could have
      every save ignored, and an agent's reload dropped your saves; a save that is dropped or left in a
      queue is now named in an amber line.</li>
      <li><b>Fixed: Cancel and literal edits.</b> After a Cancel the next save no longer starts a second
      build, a literal edit no longer lands on the wrong value, and a second copy of your project (a git
      worktree) no longer sends every literal edit to the structural reload.</li>
      <li><b>iOS resident saves, on by default:</b> a structural save compiles only the files you changed, in
      a warm compiler. Build and run the app once from Xcode after upgrading.</li>
      <li><b>iOS: far fewer full reloads, and many more edits take the instant path,</b> from early returns
      and type checks to adding a private composable.</li>
      <li><b>iOS: a literal edit reaches code the instant path installed,</b> so a colour or size you tune
      right after a structural save shows on screen instead of reading "patched" over the old value.</li>
      <li><b>iOS: state stays where it belongs, and no more "applied" over a stale screen</b> after a
      relaunch, a replaced literal edit, or a mixed revert.</li>
      </ul>
      <h3>2.0.2</h3>
      <p>A reported launch crash on Kotlin 2.4, and a round of iOS work that removes the long waits from
      the start of a session.</p>
      <ul>
      <li><b>Fixed: an app could crash at launch on Kotlin 2.4, before you made a single edit.</b> A
      class holding a property declared with <code>by</code> over a state value would fail during the
      first composition. The failure surfaced somewhere else entirely, usually as a layout error inside
      Compose, so it read like a bug in your own UI code. Reinstalling did not help and no setting
      avoided it. Nothing in your code needs to change now.</li>
      <li><b>Fixed: excluding more than one class pattern now works.</b> A second pattern used to fail
      the build.</li>
      <li><b>Your first edit in a file on iOS is fast again.</b> Editing a value such as a colour or a
      dimension used to fall back to a full reload the first time you touched each file.</li>
      <li><b>A save no longer queues behind HotSwan's own background work,</b> and HotSwan now warms
      the slowest iOS step once after your simulator boots. It installs nothing and steps aside the
      moment you save.</li>
      <li><b>Honest reporting throughout the iOS path.</b> Steps that decided to skip used to do so
      silently, so a slow reload arrived with no explanation. Each now says what it did and what it
      cost you.</li>
      </ul>
      <h3>2.0.1</h3>
      <p>A patch release led by one user-reported crash, plus a wider agent surface and more of your code
      reloading instantly on the iOS simulator.</p>
      <ul>
      <li><b>Fixed a crash on Compose Desktop.</b> Code that builds an object on the fly and hands it to a
      dependency-injection graph could crash the app instead of reloading. It affected Compose Desktop and
      plain JVM modules; Android was never affected. No configuration change was ever needed to avoid it,
      and none is needed now.</li>
      <li><b>The opt-out annotation now works on individual functions</b>, not only on whole classes, which
      is what it always said it did.</li>
      <li><b>Clearer answers when several Android devices are attached.</b> A save reaches one Android
      device. HotSwan now tells you which one, and which are left untouched, instead of implying all of
      them. Compose Desktop and your booted iOS simulators still reload together in that same save.</li>
      <li><b>Snapshots are no longer hidden from AI agents</b> that drive HotSwan without opening the tool
      window.</li>
      <li><b>AI agents can now read your app's own log</b>, which is where stack traces live, and can find
      out which screenshots are actually comparable before asking for a comparison. A reload also reports
      the screenshot it captured, so an agent can check its own work.</li>
      <li><b>More of your code reloads instantly on the iOS simulator</b>, including icon properties and
      simple repeat loops, so fewer saves fall back to the slower path.</li>
      <li><b>A transport diagnostic for iOS on a physical device.</b> If you have one, you can now run a
      diagnostic that reports whether a connection to it is possible. It reloads nothing. If you run it,
      please share the result in an issue.</li>
      </ul>
      <h3>2.0.0</h3>
      <p>HotSwan ships its own <b>interpreter engine inside your app</b>: new code is executed rather than
      installed, so a structural edit is routed around the runtime instead of being forced through it.</p>
      <p>What that buys is a different class of edit. <b>Add and remove composables, change how a
      screen branches, wrap or unwrap layout, split one composable into three, and replace a whole screen
      with code that looks nothing like what was there before</b>, while the process stays alive and your
      state stays where you left it. Scroll position, navigation backstack and <code>remember { }</code>
      survive the edit.</p>
      <ul>
        <li><b>Three platforms, one save.</b> <b>Android</b>: the edit reaches the running app on a
        device or emulator, with no reinstall, no Activity recreate and no navigation loss.
        <b>iOS simulator</b>, new in 2.0: edit shared Kotlin and the change appears in the
        already-running simulator app, with no Xcode rebuild, reinstall or relaunch.
        <b>Compose Desktop (JVM)</b>: the same save updates the running desktop window, alongside
        Android when both are attached; the runtime self-bootstraps, so applying the Gradle plugin is the
        setup.</li>
        <li><b>An MCP server for AI tools.</b> The reload pipeline is exposed over an MCP server, so an AI
        coding tool can drive it directly: reload, screenshot, and read the layout and semantics of what is
        actually on screen. You watch the tool rewrite a screen and the device updates as it works.</li>
        <li><b>Scope.</b> On iOS the target is the simulator; real devices are not supported. On Android,
        hot reload is a debug-build tool, so your release configuration is left alone.</li>
      </ul>
    """.trimIndent()

    vendor {
      name = "skydoves"
      url = "https://github.com/skydoves"
      email = "skydoves2@gmail.com"
    }
  }

  pluginVerification {
    ides {
      // The floor and the newest stable release of each IDE line users run. `untilBuild` is null so the
      // plugin never disappears from Marketplace on a new IDE, which makes verifying the newest releases the
      // only guard against an API removal reaching users (`AllIcons.Actions.Menu_open` disappeared in build
      // 262). Platform lines between the floor and the newest are bracketed by these three; bump the two
      // newest entries when a new stable release ships.
      //
      // Not `recommended()`: it resolves only IntelliJ IDEA builds, and Android Studio is the primary
      // target. Android Studio is a fork of the platform with its own Android and Kotlin plugins, so an
      // IDEA-green verification says nothing about it.
      //
      // Mechanics that are easy to get wrong:
      //  * Android Studio has no Maven artifact, so it resolves only through the installer channel
      //    (`useInstaller` defaults to true), which `defaultRepositories()` above registers.
      //  * The Android Studio version must be the four-part version exactly as it appears in
      //    https://jb.gg/android-studio-releases-list.xml, not the platform build number: "2025.1.1.13",
      //    never "251.25410.109". The lookup is an exact string match. Patch releases are listed there too.
      //  * IntelliJ IDEA from 2025.3 on is the unified `IntellijIdea` product: Community stops at 2025.2,
      //    and `ideaIC` installers for 2025.3+ do not exist. Verification only reads the IDE's binaries,
      //    so it needs no licence.
      //
      // Each entry is a large download.
      create(IntelliJPlatformType.AndroidStudio, "2025.1.1.13") // Narwhal: platform 251, the sinceBuild floor
      create(IntelliJPlatformType.AndroidStudio, "2026.2.2.10") // Rabbit 2 Patch 2: platform 262, newest stable
      create(IntelliJPlatformType.IntellijIdea, "2026.3") // build 263.7307.200, newest stable
    }
  }
}

val generateBuildConfig by tasks.registering {
  val outputDir = layout.buildDirectory.dir("generated/source/buildconfig/main/kotlin")
  val versionName = project.property("VERSION_NAME") as String
  outputs.dir(outputDir)
  doLast {
    val dir = outputDir.get().asFile.resolve("com/skydoves/compose/hotswan")
    dir.mkdirs()
    dir.resolve("BuildConfig.kt").writeText(
      """
      |package com.skydoves.compose.hotswan
      |
      |internal object BuildConfig {
      |  const val VERSION: String = "$versionName"
      |}
      """.trimMargin(),
    )
  }
}

sourceSets {
  main {
    kotlin.srcDir(generateBuildConfig.map { it.outputs.files.singleFile })
  }
}

// Bundle the MCP server shadow jar into the plugin distribution only when :mcp-server is part of the
// build; without this guard `:plugin:buildPlugin` fails at task-graph creation in a build that omits it
// ("Project with path ':mcp-server' could not be found").
val mcpServerProject = findProject(":mcp-server")
val mcpShadowJar = if (mcpServerProject != null) {
  tasks.register<Copy>("copyMcpServerJar") {
    val shadowJarTask = mcpServerProject.tasks.named("shadowJar")
    dependsOn(shadowJarTask)
    from(shadowJarTask.map { it.outputs.files.singleFile })
    into(layout.buildDirectory.dir("mcp-server"))
    rename { "hotswan-mcp-server.jar" }
  }
} else {
  logger.warn("plugin: :mcp-server not in this build — the plugin distribution will omit the bundled MCP server jar.")
  null
}

tasks.named<org.jetbrains.intellij.platform.gradle.tasks.PrepareSandboxTask>("prepareSandbox") {
  if (mcpShadowJar != null) {
    dependsOn(mcpShadowJar)
    from(layout.buildDirectory.dir("mcp-server")) {
      into("${intellijPlatform.projectName.get()}/lib")
    }
  }
}

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
  compilerOptions {
    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    // The IDE serves the coroutine machinery (`BaseContinuationImpl` and friends) to every plugin from its own Kotlin
    // stdlib, and the sinceBuild floor (251) ships 2.1.10. Code built for a newer API needs a newer stdlib: from API
    // 2.3 every suspend function carries debug metadata v2, which a 2.2 stdlib rejects ("Debug metadata version
    // mismatch"), and the coroutine never resumes.
    apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_1)
    // Without this, a class implementing a platform interface gets a bridge for every inherited default method,
    // and those bridges call the interface's `@ApiStatus.Internal` members (`ToolWindowFactory.manage` on 251),
    // which the Plugin Verifier reports as internal API usage. The plugin is a leaf, so nothing needs `DefaultImpls`.
    jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.NO_COMPATIBILITY)
  }
}

// ─────────────────────────── Third-party attribution ───────────────────────────
//
// Most of the shipped zip is third-party code (guava, ASM, smali-dexlib2, ktor, kotlinx-coroutines,
// slf4j and more). BSD and MIT licences require the copyright notice in a binary redistribution, and
// Apache-2.0 requires the licence to travel with it.
//
// The attribution text is written by hand: a machine cannot decide which licence a POM without a
// `<licenses>` block carries. What a machine can decide is whether the file still matches what the build
// resolves, and `verifyThirdPartyNotices` below checks that; `buildPlugin` depends on it, so the zip
// cannot ship stale attribution.
//
// Three classpaths: `:plugin:runtimeClasspath` yields the jars in `lib/`, but `hotswan-mcp-server.jar` is a
// shadow jar copied in by `copyMcpServerJar` and is not a dependency of this module, so its runtime
// classpath (ktor, coroutines, slf4j, the MCP SDK) is resolved separately. The `hotswan-cli` `-all` jar on
// Maven Central is the other binary redistribution; it carries this same file, so its classpath is checked
// here too.
val mcpServerRuntimeForNotices: Configuration? = if (mcpServerProject != null) {
  configurations.create("mcpServerRuntimeForNotices") {
    isCanBeConsumed = false
    isCanBeResolved = true
  }.also { dependencies.add(it.name, project(":mcp-server")) }
} else {
  null
}
val cliRuntimeForNotices: Configuration? = if (findProject(":cli") != null) {
  configurations.create("cliRuntimeForNotices") {
    isCanBeConsumed = false
    isCanBeResolved = true
  }.also { dependencies.add(it.name, project(":cli")) }
} else {
  null
}

val thirdPartyNoticesFile = rootProject.file("THIRD-PARTY-NOTICES.txt")

val verifyThirdPartyNotices by tasks.registering {
  group = "verification"
  description = "Fails if THIRD-PARTY-NOTICES.txt does not describe exactly what the plugin and the CLI jar bundle."

  val noticesFile = thirdPartyNoticesFile
  // Resolve at execution time; capture only Strings so nothing project-shaped leaks into the task.
  //
  // Artifacts, not components: `resolutionResult.allComponents` also reports BOMs
  // (`kotlinx-coroutines-bom`) and the Kotlin Multiplatform metadata module of every `-jvm` library, which
  // contribute nothing to the zip. Attribution is owed for redistributed binaries.
  val bundled = providers.provider {
    val ids = sortedSetOf<String>()
    fun collect(configuration: Configuration) {
      configuration.incoming.artifacts.artifacts.forEach { artifact ->
        val id = artifact.id.componentIdentifier
        if (id is ModuleComponentIdentifier) {
          ids += "${id.group}:${id.module}:${id.version}"
        }
      }
    }
    collect(configurations.getByName("runtimeClasspath"))
    mcpServerRuntimeForNotices?.let(::collect)
    cliRuntimeForNotices?.let(::collect)
    ids.toList()
  }

  inputs.file(noticesFile).withPropertyName("notices")
  inputs.property("bundled", bundled)

  doLast {
    require(noticesFile.isFile) {
      "THIRD-PARTY-NOTICES.txt is missing at ${noticesFile.absolutePath}. The plugin zip and the CLI jar " +
        "redistribute third-party binaries and cannot ship without attribution."
    }
    val text = noticesFile.readText()
    val declared = Regex("""(?m)^\s*-\s+([\w.\-]+:[\w.\-]+:[\w.\-+]+)\s*$""")
      .findAll(text).map { it.groupValues[1] }.toSortedSet()
    val resolved = bundled.get().toSortedSet()

    val missing = resolved - declared
    val stale = declared - resolved
    val problems = buildList {
      if (missing.isNotEmpty()) {
        add(
          "these modules are BUNDLED but carry no attribution (each must be listed with its " +
            "licence):\n" + missing.joinToString("\n") { "    - $it" },
        )
      }
      if (stale.isNotEmpty()) {
        add(
          "these modules are ATTRIBUTED but no longer bundled (remove them — a notice that " +
            "describes a product we do not ship is its own kind of false statement):\n" +
            stale.joinToString("\n") { "    - $it" },
        )
      }
    }
    if (problems.isNotEmpty()) {
      throw GradleException(
        "THIRD-PARTY-NOTICES.txt no longer matches what the plugin and the CLI jar bundle.\n\n" +
          problems.joinToString("\n\n") + "\n\n" +
          "Update ${noticesFile.name} (repo root). Determine each licence from the module's own " +
          "POM or its embedded LICENSE — do not guess.",
      )
    }
    logger.lifecycle("THIRD-PARTY-NOTICES.txt covers all ${resolved.size} bundled modules.")
  }
}

// Name the distribution `hotswan-<version>.zip` instead of the default `plugin-<version>.zip` (which
// comes from the Gradle module name `:plugin`). This only renames the archive file; the plugin's
// displayed name and ID in plugin.xml are unaffected.
tasks.named<org.gradle.api.tasks.bundling.Zip>("buildPlugin") {
  archiveBaseName.set("hotswan")
  // LICENSE and NOTICE at the root of the plugin directory inside the zip. The task's base spec
  // already prefixes entries with the plugin folder name.
  from(rootProject.file("LICENSE"))
  from(rootProject.file("NOTICE"))
  // The third-party attribution, gated on being current.
  dependsOn(verifyThirdPartyNotices)
  from(thirdPartyNoticesFile)
}

// `assemble` must produce this module's distributable, which for an IntelliJ plugin is the zip. By default
// `:plugin:assemble` ends at `:plugin:jar`, and the zip would only be built as a side effect of
// `verifyPlugin`. `buildSearchableOptions = false` above keeps the incremental cost low.
tasks.named("assemble") { dependsOn(tasks.named("buildPlugin")) }

// ── Files that tests read from disk must be test inputs ─────────────────────────────────────────────
//
// Otherwise editing one leaves `:plugin:test` UP-TO-DATE and the test that checks it never runs on the
// ordinary `./gradlew :plugin:test` path. `ChangeNotesContractTest` reads CHANGELOG.md.
tasks.withType<Test>().configureEach {
  // The shared scenario table read at run time by `TriggerTruthTest` (shared with :interpreter-compiler-gradle).
  inputs.file(rootProject.layout.projectDirectory.file("testdata/trigger-scenarios.tsv"))
    .withPropertyName("triggerScenarioTable")
    .withPathSensitivity(PathSensitivity.RELATIVE)
  inputs.file(rootProject.layout.projectDirectory.file("CHANGELOG.md"))
    .withPropertyName("changelog")
    .withPathSensitivity(PathSensitivity.RELATIVE)

  // `ProtocolMirrorParityTest` reads `Protocol.kt`, the Kotlin/Native iOS sources and `HotReloadTask.kt`
  // to prove the hand-written mirrors of the wire frame ids agree. The Kotlin/Native module cannot depend
  // on `:protocol`, so this test is the only guard for the iOS ids, and it must re-run when they change.
  inputs.files(
    rootProject.layout.projectDirectory.file(
      "protocol/src/main/kotlin/com/skydoves/compose/hotswan/protocol/Protocol.kt",
    ),
    rootProject.layout.projectDirectory.file(
      "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/" +
        "compiler/gradle/HotReloadTask.kt",
    ),
  ).withPropertyName("protocolMirrorSources").withPathSensitivity(PathSensitivity.RELATIVE)

  // The Kotlin/Native side is a tree rather than named files, so a new handler is covered as soon as it
  // lands. `build/` is excluded so generated output never invalidates the suite.
  inputs.files(
    rootProject.layout.projectDirectory.dir("hotswan-ios").asFileTree.matching {
      include("**/*.kt")
      exclude("**/build/**")
    },
  ).withPropertyName("protocolMirrorNativeSources").withPathSensitivity(PathSensitivity.RELATIVE)
}
