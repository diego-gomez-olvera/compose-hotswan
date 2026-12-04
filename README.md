<p align="center">
<img src="plugin/src/main/resources/META-INF/pluginIcon.svg" width="120px" alt="Compose HotSwan"/>
</p>

<h1 align="center">Compose HotSwan</h1></br>

<p align="center">
  <a href="https://opensource.org/licenses/Apache-2.0"><img alt="License" src="https://img.shields.io/badge/License-Apache%202.0-blue.svg"/></a>
  <a href="https://central.sonatype.com/artifact/com.github.skydoves.compose.hotswan/interpreter-compiler-gradle"><img alt="Maven Central" src="https://img.shields.io/maven-central/v/com.github.skydoves.compose.hotswan/interpreter-compiler-gradle"/></a>
  <a href="https://plugins.jetbrains.com/plugin/30551-compose-hotswan"><img alt="JetBrains Plugin" src="https://img.shields.io/jetbrains/plugin/v/30551-compose-hotswan"/></a>
  <a href="https://github.com/skydoves"><img alt="Profile" src="https://skydoves.github.io/badges/skydoves.svg"/></a>
  <a href="https://github.com/doveletter"><img alt="Profile" src="https://skydoves.github.io/badges/dove-letter.svg"/></a><br>
</p>

<p align="center">
  <img src="previews/preview.gif" width="100%" alt="One save rebuilds the whole detail screen on an Android emulator, the iOS simulator and a Compose Desktop window"/>
</p>

<p align="center"><i>One save rebuilds the whole screen on Android, the iOS simulator and Compose Desktop at once.</i></p>

Compose HotSwan is hot reload for Jetpack Compose and Compose Multiplatform. Edit Kotlin in Android
Studio or IntelliJ IDEA, save, and the change appears in the app that is already running on your
Android device or emulator, in your Compose Desktop window, or on the iOS simulator. Structural edits
apply in place, and your navigation stack, scroll position and `remember` state survive the reload.

Full documentation lives at [hotswan.dev/docs](https://hotswan.dev/docs).

## How it works

HotSwan has three parts: a Gradle plugin, a runtime inside your debug app, and a front end that
starts reloads: the IDE plugin, or the `hotswan` command line (see below).

1. The Gradle plugin applies HotSwan's Kotlin compiler plugins to the compilations it can reload
   (Android debug variants, the Compose Desktop JVM target, the iOS simulator target) and adds the
   matching runtime to the app. Android release variants are left alone.
2. When you save, the IDE plugin (or `hotswan reload`) compiles the changed module incrementally,
   keeps only the declarations that differ from what the running app has, and sends them to the app.
3. The runtime executes the new code with its own interpreter instead of asking the virtual machine
   to redefine loaded classes, which is why structural edits can apply in place. It then recomposes
   only the affected scopes.

A literal-only edit skips step 2 entirely: the IDE diffs the source and patches the value in the
running app. Kotlin/Native has no in-place code swap, so the iOS simulator uses its own delivery
tiers; see [`hotswan-ios/README.md`](hotswan-ios/README.md).

## Sponsors

The sponsors listed below support the development of Compose HotSwan as an open-source project.
Many thanks to all of them for their support!

<a href="https://getstream.io/chat/sdk/android/?utm_source=github&utm_medium=sponsor&utm_campaign=hotswan"><img alt="Stream" src="previews/logo-stream.png" width="300"/></a>

**[Stream](https://getstream.io/chat/sdk/android/?utm_source=github&utm_medium=sponsor&utm_campaign=hotswan)** builds chat, video, feeds and moderation into your Android app with
customizable Jetpack Compose SDKs that scale to billions of users.

## Features

- **Structural edits in place.** Add or remove composables and functions, change control flow, wrap
  or unwrap layout, or replace a whole screen. Code outside composables reloads too, such as ViewModel
  methods and helper functions.
- **State preservation.** On Android and Compose Desktop the app keeps running in the same process,
  so the navigation back stack, scroll position, `remember` and `rememberSaveable` survive. On the iOS
  simulator the two fast reload tiers keep the process and the composition, and the fallback tier
  restores saveable state.
- **Literal fast path.** An edit that only changes a literal (a string, a number, a color) skips
  compilation and is patched into the running app. On Android, edits to existing `string`, `color`,
  `dimen` and `integer` resource values read through Compose's resource functions take the same path.
- **One save, every target.** A single save reloads an Android device or emulator, a Compose Desktop
  window and every booted iOS simulator together.
- **Multi-module projects.** Apply the plugin to the module that owns the app and it reaches the
  project's Compose library modules, so an edit in any feature module reloads.
- **Refuses instead of guessing.** An edit that cannot be applied safely is named, with what to do
  next. A supertype change on Android restarts the app with the edit applied.
- **Preview runner and screenshots (Android).** Run a `@Preview` inside your running app from the
  editor gutter, capture every `@Preview` into an HTML catalog with `captureAllPreviews`, and keep a
  screenshot history of your reloads with the code diff behind each one.
- **A command line that needs no IDE.** `hotswan reload` pushes your edits and checks the screen
  itself: a before/after screenshot diff and the text that changed, compile errors as `file:line`
  and an issue-ready report when something fails. `hotswan ui` reads the screen as text and taps,
  types and scrolls by what you see. Every command has `--json` output for coding agents.
- **MCP server for AI tools.** Coding assistants can drive HotSwan through the Model Context
  Protocol: trigger reloads, take screenshots, read device logs and the UI tree, and compare design
  variants.

## Command line (no IDE)

The `hotswan` CLI sets HotSwan up and drives it from a terminal, for you or for a coding agent. It applies
the Gradle plugin to your project, launches the app, pushes each edit into the running app and tells you
whether the edit reached the screen. It needs Java 17+ and adb. The CLI ships with 2.4.0; `hotswan setup`,
the second skill and the Claude Code plugin below arrive in the release after it, so with 2.4.0 apply the
plugin as shown in [Getting started](#getting-started).

```sh
curl -fsSL https://hotswan.dev/install.sh | sh -s -- --add-to-path

cd your-project
hotswan setup --apply   # applies the HotSwan Gradle plugin (without --apply it only prints the edits)
hotswan run             # builds, installs and launches the app
# edit a file, then:
hotswan reload          # pushes the edit and compares the screen before and after
```

- **A verdict for every save.** `hotswan reload` says whether the edit was applied and reached the screen,
  with before, after and diff screenshots. A compile error is printed as `file:line:column`, and any other
  failure writes an issue-ready `report.md`. Exit codes and `--json` make it scriptable.
- **The screen as text.** `hotswan ui tree`, `ui tap`, `ui type`, `ui scroll-to` and saved journeys take
  you, or an agent, to the screen you are working on, and back there after a restart.
- **Built for coding agents.** `hotswan agent init` adds two Claude Code skills to the project: one sets
  HotSwan up, the other runs the edit, reload and verify loop. `hotswan mcp` is an MCP server that needs
  no IDE. In Claude Code you can also install the skills as a plugin:
  `/plugin marketplace add skydoves/compose-hotswan`, then `/plugin install hotswan@hotswan`.

The full guide, with every command and option, is at [hotswan.dev/docs/cli](https://hotswan.dev/docs/cli).

## Getting started

### 1. Install the IDE plugin

In Android Studio or IntelliJ IDEA, open **Settings > Plugins > Marketplace**, search for
**Compose HotSwan**, install it and restart the IDE. It is also available on the
[JetBrains Marketplace](https://plugins.jetbrains.com/plugin/30551-compose-hotswan). To work without
the IDE, see [Command line (no IDE)](#command-line-no-ide).

### 2. Apply the Gradle plugin

Add the plugin to your version catalog:

```toml
# gradle/libs.versions.toml
[plugins]
hotswan-compiler = { id = "com.github.skydoves.compose.hotswan.compiler", version = "2.4.0" }
```

Register it in the root build script without applying it:

```kotlin
// build.gradle.kts (root)
plugins {
  alias(libs.plugins.hotswan.compiler) apply false
}
```

Apply it in the module that owns your app, next to the Compose compiler plugin:

```kotlin
// app/build.gradle.kts
plugins {
  alias(libs.plugins.hotswan.compiler)
}
```

The plugin is published to Maven Central, so keep `mavenCentral()` in your `pluginManagement`
repositories.

**Use the same version for the IDE plugin and the Gradle plugin.** When you update one, update the
other.

That is the whole setup. The Gradle plugin adds the HotSwan runtime to your debug build and applies
itself to the project's other Compose modules. A module that does not apply the Compose compiler
plugin is skipped with a warning. So is an Android library Gradle configures before the module you
applied HotSwan to (`:analytics` beside `:app`): Android no longer accepts the wiring by then. The
warning names those modules and the root `subprojects { }` block that includes them.

#### Gradle isolated projects

With [isolated projects](https://docs.gradle.org/current/userguide/isolated_projects.html) on
(`org.gradle.unsafe.isolated-projects=true`), one module may not configure another, so the plugin in
your app module cannot apply itself to your other Compose modules. Add the HotSwan settings plugin,
which does it from `settings.gradle.kts` (Gradle 8.8 or newer), at the same version as the Gradle
plugin:

```kotlin
// settings.gradle.kts
plugins {
  id("com.github.skydoves.compose.hotswan.settings") version "2.4.0"
}
```

Keep the root `apply false` declaration above: the settings plugin applies the plugin it declares.
Without the settings plugin, an isolated-projects build prints a warning with this line.

### 3. Run and reload

1. Build and run your app as usual with the **Run** button.
2. Open **View > Tool Windows > HotSwan**, select your target and click **Start**.
3. Edit a Kotlin file and save. The change appears in the running app.

If your Android application module is not `:app` (for example `:app:androidApp` in a Kotlin
Multiplatform project), set **App Module Path** in **Settings > Tools > Compose HotSwan**.

### Kotlin Multiplatform

Apply the plugin to the module that owns each app:

- **Android:** your Android application module.
- **iOS simulator:** the module that declares `binaries.framework`, because that framework is what
  Xcode links. No Swift changes and no extra dependency are needed. Your Compose entry point must be a
  top-level, zero-argument function returning a `UIViewController`, for example
  `fun MainViewController(): UIViewController = ComposeUIViewController { App() }`, and your
  `Info.plist` needs `CADisableMinimumFrameDurationOnPhone` set to `true`. Run the app once on a booted
  simulator, then select it in the HotSwan device list, where it appears as `iossim:<UDID>`.
- **Compose Desktop:** the JVM target of a module that applies the plugin is instrumented when you run
  the app from Gradle (`run`, `jvmRun`) or the IDE, and by HotSwan's own tasks, and the runtime starts
  itself the first time instrumented code runs, so `main()` needs no extra call. Packaging, publishing,
  `build`, `jar` and tests compile the JVM target without HotSwan, so a distributed app runs your
  plain classes and opens no reload port; with `--info` such a build says so and lists the tasks it
  was asked for. A build that runs the app next to one of those tasks, such as `./gradlew build run`,
  compiles it without HotSwan too, and warns that saves will not reach that app. If a task that reads
  as development work depends on a packaging or publishing task, the build is refused. An existing
  `installInterpreterBaselineDesktop()` call keeps compiling, and in a distributed app it starts no
  reload server.

See the [Kotlin Multiplatform guide](https://hotswan.dev/docs/kotlin-multiplatform) for a complete
walkthrough.

## Configuration

Applying the plugin is the whole setup, and every option defaults to the value that makes hot reload
work. The optional `hotSwanCompiler` block narrows what HotSwan touches:

```kotlin
hotSwanCompiler {
  debugOnly = true              // instrument Android debug variants only
  dispatchRewriteEnabled = true // master switch; false compiles the module without HotSwan
  literalPatching = true        // literal-only edits take the fast path
  instrumentObjects = true      // top-level `object` declarations reload
  desktopEnabled = true         // instrument Compose Desktop (JVM) compilations
  iosPromoteRemember = true     // iOS: serializable `remember` survives a full reload

  exclude("com.example.legacy.*")
}
```

| Option | Default | Description |
|---|---|---|
| `debugOnly` | `true` | Instrument Android debug variants only. Release builds compile without HotSwan and carry no runtime. An Android KMP library (`com.android.kotlin.multiplatform.library`) has one build shared by every variant, so it is instrumented only in builds that do debug work alone, such as **Run** or `installDebug`. |
| `dispatchRewriteEnabled` | `true` | When `false`, the module compiles without the rewrite that makes it reloadable. |
| `literalPatching` | `true` | Wrap literals so a literal-only edit is patched without compiling. Turning it off sends literal edits through the normal reload. |
| `instrumentObjects` | `true` | Make top-level `object` declarations, such as `object HomeScreen : Screen()`, reloadable. |
| `desktopEnabled` | `true` | Instrument the JVM target of a Compose Multiplatform project so a desktop window reloads. It is instrumented only in builds that run the app, such as **Run**, `run` or `jvmRun`; packaging and publishing compile it without HotSwan. |
| `iosPromoteRemember` | `true` | On the iOS simulator, promote plain `remember` of serializable values to `rememberSaveable` so it survives a full reload. |
| `iosBundleId` | unset | Fallback bundle id for the iOS simulator delivery task when it cannot be derived. Leave it unset unless HotSwan asks for it. |
| `strictManifestLint` | `false` | Deprecated, and has no effect: the manifest check it configures is not run by any build. It will be removed in a future major version. |
| `exclude(...)` | none | Keep classes out of instrumentation by fully qualified name. A pattern ending in `.**` matches every class in that package and its subpackages (`com.example.legacy.**`), one ending in `.*` matches the classes directly in that package (`com.example.legacy.*`), and anything else must equal the class name (`com.example.legacy.OldScreen`). A wildcard anywhere else, as in `com.example.Legacy*`, is read literally and matches nothing. An excluded class compiles as it would without HotSwan, and edits to it need a rebuild. |

Four more options control the passes behind iOS reloads. Their defaults are right for almost every
project, so change them only when debugging an iOS reload:

| Option | Default | Description |
|---|---|---|
| `injectReloadAdapter` | on for iOS simulator targets | Wrap `@Reloadable` composables in the adapter that lets an installed change replace the body while keeping its `remember` state. |
| `reloadAdapterBlanket` | on for iOS simulator targets | Apply that adapter to every eligible composable, so nothing needs `@Reloadable`. |
| `emitOpStreamManifest` | on for iOS simulator targets | Write the per-module manifest that iOS reloads are planned from. The compiled code is the same either way. |
| `injectM0Prologue` | `false` | An experimental Kotlin/Native entry hook for reloaded bodies. Leave it off. |

Every boolean option except `strictManifestLint` can also be set for a single run with a Gradle
property named `hotswan.` plus the option name, for example
`./gradlew assembleDebug -Photswan.literalPatching=false`. A value set in the build file wins over the
property.

The `hotSwanCompiler` block applies only to the module whose build file contains it. The plugin also
applies itself to the Compose library modules of your build, and those use the defaults, so an
`exclude(...)` written in `:app` does not reach a library module. To configure a library module, apply
the plugin in that module as well and put the block there.
To set a boolean option for every module at once, add `hotswan.<option>=<value>` to the root
`gradle.properties`.

The `preview { }` block inside `hotSwanCompiler` configures `captureAllPreviews`: `outputDir`
(default `.hotswan/preview-captures`), `renderDelayMs` (default `2500`), `sdkModeEnabled` (default
`false`) and `demoMode` (default `true`). The preview runner itself needs
`debugImplementation("com.github.skydoves.compose.hotswan:preview:<version>")`.

## Requirements

| | |
|---|---|
| IDE | Android Studio Narwhal (2025.1) or newer, or IntelliJ IDEA 2025.1 or newer; not needed with the `hotswan` CLI |
| Kotlin | 2.3.20 or newer on the 2.3 line, 2.4.x, or 2.5.0 (Android and the iOS simulator verified; Compose Desktop not yet run on 2.5) |
| Android Gradle Plugin | 9.x (HotSwan is built against 9.2.1) |
| Gradle | The version your AGP requires (this repository uses 9.5.1) |
| JDK | 17 or newer to run Gradle |
| Android | Debug builds on a device or emulator. The runtime declares `minSdk` 26, so it does not raise your app's `minSdk`. |
| Compose Desktop | Any Compose Desktop (JVM) app |
| iOS | The iOS simulator (`iosSimulatorArm64`) on an Apple Silicon Mac, Xcode with a simulator runtime installed, and Compose Multiplatform 1.11 or 1.12 (on 1.12, structural edits can take the full warm restart; see the 2.3.0 notes in the changelog) |

On a Kotlin version below 2.3.20, the Gradle plugin prints a warning naming the version it needs. The
iOS runtime is published once per Kotlin line (2.3 and 2.4), and the plugin picks the matching
artifact from your Kotlin version; Kotlin 2.5 uses the 2.4 artifact.

## Limitations

- **Supertype changes.** Changing the superclass of an existing class, or the interfaces it
  implements, cannot be applied in place. On Android HotSwan restarts the app process and applies the
  edit on the way back up. On Desktop it asks you to restart the window.
- **New resources.** Adding a resource ID (a new `R.string`, `R.drawable` and so on) needs a
  reinstall. Changing the value of an existing resource does not.
- **Declarations the reload cannot carry** are refused by name while compiling, and that edit needs a
  rebuild. Edits to `inline` functions and to the body of a named `suspend fun` also take effect after
  a rebuild. Coroutine code inside `LaunchedEffect`, `produceState` or `launch` reloads normally.
- **Android:** debug builds only. A save reaches one Android device; Compose Desktop and every booted
  iOS simulator reload in the same save.
- **iOS:** the simulator only; real devices are not supported. The entry point must be a top-level,
  zero-argument function returning a `UIViewController`. The reload delta tier needs an app with an
  Xcode Embed & Sign phase, so XCFramework or SwiftPM `binaryTarget` consumers use the other two tiers.
  Structural edits take longer than on Android.
- **Desktop:** the reload port must be free. If a previous run of the app still holds it, HotSwan
  reports that hot reload is disabled for that window.
- The preview runner, preview screenshots and reload snapshots are Android only.

See [Limitations](https://hotswan.dev/docs/limitations) for details.

## Modules

| Module | Published as | Role |
|---|---|---|
| `:interpreter-compiler-gradle` | `interpreter-compiler-gradle`, plugin id `com.github.skydoves.compose.hotswan.compiler` | Gradle plugin. Wires the compiler plugins into Kotlin compilation, adds the runtimes and registers the reload tasks. |
| `:interpreter-compiler` | `interpreter-compiler` | Kotlin compiler plugin that makes code reloadable. |
| `:interpreter-compiler-pre` | `interpreter-compiler-pre` | Compiler plugin that runs before the Compose compiler: stable call-site keys, and the iOS `remember` promotion. |
| `:interpreter-runtime` | `interpreter-runtime` (AAR) | Android runtime, added to debug builds. |
| `:interpreter-runtime-core` | `interpreter-runtime-core` (JAR) | Platform-neutral interpreter shared by Android and Compose Desktop, and the desktop runtime. |
| `hotswan-ios/` | `interpreter-runtime-ios`, `interpreter-runtime-native`, `interpreter-runtime-compose` | iOS simulator runtime. A separate Gradle build, published once per Kotlin line. See [`hotswan-ios/README.md`](hotswan-ios/README.md). |
| `:protocol` | `protocol` | Wire protocol between the IDE and the running app. |
| `:preview` | `preview` (AAR, optional) | Activity that renders a single `@Preview` inside the running app. |
| `:plugin` | [JetBrains Marketplace](https://plugins.jetbrains.com/plugin/30551-compose-hotswan) | IntelliJ IDEA and Android Studio plugin. |
| `:mcp-server` | Bundled with `:plugin` | MCP server that connects AI tools to the IDE's reload session. |
| `:cli` | `hotswan-cli` (`-all` jar; installed by `cli/install.sh`) | The `hotswan` command line: reload, screen verification and UI driving without the IDE. |
| `agent-skills/` | Claude Code plugin, listed in `.claude-plugin/marketplace.json` | The `hotswan-setup` and `hotswan` skills; `hotswan agent init` writes the same files into a project. |

All Maven artifacts use the group `com.github.skydoves.compose.hotswan`. The `:interpreter-fixtures:*`,
`:testbench` and `:testbench-android` modules are test fixtures and are not published.

## Building from source

You need:

- **JDK 17.** `:interpreter-compiler`, `:interpreter-compiler-pre`, `:interpreter-compiler-gradle`
  and `:testbench` compile with a Java 17 toolchain, and the build does not download toolchains, so a
  JDK 17 must be installed. Gradle itself can run on JDK 17 or 21.
- **The Android SDK** with the `android-36` platform, and `android-35` for `:preview`. The native
  library in `:interpreter-runtime` also needs NDK 28.2.13676358 and CMake 3.22.1: the build pins no
  `ndkVersion`, so it uses the default NDK of Android Gradle Plugin 9.2.1. Point `sdk.dir` in
  `local.properties` (or `ANDROID_HOME`) at the SDK.
- **macOS on Apple Silicon with Xcode** for the `hotswan-ios` build.

`./gradlew :cli:installCli` installs the `hotswan` CLI built from this checkout, the same way
`cli/install.sh` installs a released one.

Two fixture modules apply the HotSwan Gradle plugin itself and resolve it from Maven Local, so publish
there first, then build and test:

```bash
./gradlew publishToMavenLocal -Photswan.skipPluginFixtures=true --no-configuration-cache
./gradlew check
```

Opening the project in the IDE before the first command has run makes the Gradle sync fail with
`Plugin [id: 'com.github.skydoves.compose.hotswan.compiler', version: '<VERSION_NAME>'] was not found`,
because those fixtures cannot resolve the plugin yet. Run the publish command first, or sync with the
fixtures left out by adding `hotswan.skipPluginFixtures=true` to `~/.gradle/gradle.properties`; remove
it again after publishing, or the fixtures stay out of every build.

Build or try the IDE plugin:

```bash
./gradlew :plugin:buildPlugin   # writes plugin/build/distributions/hotswan-<version>.zip
./gradlew :plugin:runIde        # starts a sandbox IDE with the plugin installed
```

To try a local build in your own project, add `mavenLocal()` to its plugin and dependency
repositories and use the `VERSION_NAME` from `gradle.properties`. For the iOS runtime, also run
`scripts/publish-ios-runtime-lines.sh`, which publishes it for every supported Kotlin line.

## Contributing

Contributions are welcome. See [CONTRIBUTING.md](CONTRIBUTING.md) for how to build, test and submit
changes, and [SECURITY.md](SECURITY.md) for reporting vulnerabilities. Everyone taking part is expected
to follow the [Code of Conduct](CODE_OF_CONDUCT.md).

## License

```
Designed and developed by 2026 skydoves (Jaewoong Eum)

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

   http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```
