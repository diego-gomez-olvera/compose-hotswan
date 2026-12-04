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
package com.skydoves.compose.hotswan

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.project.Project
import com.intellij.util.xmlb.XmlSerializerUtil

@Service(Service.Level.PROJECT)
@State(
  name = "ComposeHotSwanSettings",
  storages = [Storage(StoragePathMacros.WORKSPACE_FILE)],
)
class HotSwanSettings : PersistentStateComponent<HotSwanSettings> {

  var autoReloadOnSave: Boolean = true
  var debounceDelayMs: Long = 300L

  // No `showBalloonNotifications` setting on purpose: the platform already owns that switch.
  // `plugin.xml` registers the "Compose HotSwan" notification group, so Settings | Appearance & Behavior |
  // Notifications can silence it, and the platform enforces that inside `Notification.notify` for every
  // call site. A plugin-level flag would have to be threaded through each call site by hand, and gating
  // above the `NotificationType` check would also silence every warning and error.
  // `PersistedSettingsHaveReadersTest` checks that every persisted setting has a production reader and that every
  // control in `HotSwanConfigurable.kt` is backed by one.

  /** Gradle module path, e.g. ":app" */
  var appModulePath: String = ":app"

  /** Application ID (from build.gradle) for adb commands. Auto-detected if empty. */
  var appPackageName: String = ""

  /** Main activity name for restart. Auto-detected if empty. */
  var mainActivity: String = ""

  /**
   * iOS app bundle identifier (e.g. "com.example.app") for the iOS-simulator hot-reload leg. Passed as
   * `-PhotswanIosBundleId` when non-empty; empty (default) lets the Gradle `hotswanReloadIosSimulatorArm64`
   * task fall back to its own configured value, so it is never required.
   */
  var iosBundleId: String = ""

  /**
   * Gradle path of the module that owns the iOS reload entry (the one whose `iosMain` declares the
   * `ComposeUIViewController { ... }` entry point, e.g. `:shared` or `:app:shared`): the module the full
   * (warm-restart) iOS leg links its framework from.
   *
   * Empty (default) means auto-detect: the IDE scans the iOS-target modules' sources for the entry
   * ([resolveIosEntryModulesIn]). Set it only when auto-detection is ambiguous (several modules declare an
   * entry) or the layout is one the source scan cannot see. It is not [v2GradleModulePath], which names the
   * Android app module and in a KMP project is precisely the module that does not own the iOS entry.
   *
   * The full leg cannot use the changed file's own module: it links a dynamic framework from that module's
   * iOS compilation, and the device container `dlopen`s it and calls the app's zero-argument entry inside
   * it. A leaf module's framework contains no entry, so the container refuses it. The fast (socket) leg is
   * per-module by design and is unaffected by this setting.
   */
  var iosEntryGradleModulePath: String = ""

  /**
   * Arms the iOS runtime's reload tracer (`HotSwanReloadDiag`) on the simulator app. Off by default: the
   * tracer ships silent, and `ReloadDiagTest.emitsNothingWhenTheFlagIsUnset` pins that.
   *
   * The flag is a process environment variable read once at the tracer's first touch, so this setting
   * cannot arm a running app: HotSwan relaunches the simulator app through `xcrun simctl launch` with
   * [IOS_DIAG_SIMCTL_CHILD_ENV] (`simctl` forwards `SIMCTL_CHILD_*` to the child with the prefix stripped),
   * and says so in the tool window. That relaunch happens when the settings dialog changes the value
   * (`HotSwanConfigurable.apply()`) and at every `HotSwanService.start()` of an iOS-inclusive session
   * ([shouldArmIosDiagnosticsAtSessionStart]), so the setting survives an IDE restart. An Xcode re-run
   * mid-session still drops the variable; that limitation is documented at that function.
   *
   * The always-on lines (gate reverts, contained interpreted throws) reach the tool window through
   * [IosDeviceLogTailer] regardless of this setting; this only adds the verbose per-key trace.
   */
  var iosDiagnosticsLogging: Boolean = false

  /**
   * Arms the iOS reload-delta tier in the simulator app (`HOTSWAN_NATIVE_BLOCKS`). On by default.
   *
   * The tier applies an eligible save by `dlopen`ing a small delta into the running process instead of
   * relinking the whole framework and warm-restarting it, which destroys the app's state. The runtime gate
   * is a per-process environment variable read once at first touch, so only whoever launches the app can
   * arm it; HotSwan owns one app launch ([buildIosDiagRelaunchPlan]), reached from the settings dialog and
   * from [HotSwanService.start].
   *
   * Session start arms it through `launchctl setenv` on the simulator ([buildIosSimulatorEnvArmPlan]),
   * which every later launch inherits, including Xcode's, so no app is killed. The production reads of
   * `HotSwanNativeBlocks.enabled` all guard paths that run only once a delta has been delivered, so in a
   * project that produces no delta the armed flag is inert. Whether a delta is ever built is decided by
   * the build half (`hotswanIosDynamicCache`), not by this switch.
   *
   * Turning it off is honoured exactly: the variable is actively `unsetenv`'d, so off means off across IDE
   * sessions.
   *
   * Read by [HotSwanConfigurable] and by [HotSwanService.applyIosSimulatorEnvSettings] (the dialog
   * transition, which relaunches so the running app changes), and armed at the session boundary by
   * [shouldArmIosSimulatorEnvAtSessionStart]. An app already running keeps the environment it launched
   * with; the tier's own `delta-off` refusal names that case.
   */
  var iosNativeBlocks: Boolean = true

  /**
   * Resident saves on the iOS simulator (on by default). An iOS-only save first runs
   * `hotswanReload<Target>Resident`: the changed files compiled alone in a warm worker against the build the app runs,
   * instead of a Gradle compile of the whole module. An edit the instant reload covers is pushed straight from that
   * compile, and anything else goes out as the reload delta. Anything it cannot take (no snapshot of the installed
   * build yet, a changed dependency, a first composable in a file, ...) says why and the instant reload runs as usual,
   * one Gradle invocation later, so it can cost a save time but never the save. Needs the reload delta
   * ([iosNativeBlocks]); the snapshot it relies on is taken by any app build with the delta on.
   */
  var iosResidentSaves: Boolean = true

  /**
   * Launches Gradle through a kept Tooling API connection instead of spawning `./gradlew` for every save, which
   * saves the client JVM's start on each save. Off, or with the IDE's Gradle plugin absent, every build is spawned;
   * a Tooling API that cannot run a build spawns that save too.
   */
  var gradleToolingApi: Boolean = true

  /** Build variant name, e.g. "debug", "demoDebug", "prodDebug". Auto-detected if empty. */
  var buildVariant: String = ""

  /** Device serial for adb targeting. Empty = auto-detect single device. Kept for settings compatibility. */
  var deviceSerial: String = ""

  /**
   * Comma-separated reload targets (ADB device serials, `desktop`, and `iossim:<UDID>` simulators) in the
   * order the reload walks them. Empty means `HotSwanService.start` auto-detects the connected ADB devices,
   * selects them all and writes them back here. Not a broadcast: see `singleAndroidTargetNotice` for what a
   * reload reaches.
   */
  var deviceSerials: String = ""

  // No `enableDaemonWarmUp` setting (a "Pre-warm Gradle daemon after IDE Run" checkbox) on purpose: there is no
  // Android Gradle-daemon pre-warm to turn on, so the checkbox would promise behaviour that does not exist. A real
  // pre-warm would be a first-reload-latency improvement, but it must be cancelled (and its Gradle process reaped)
  // the moment a save arrives, or it recreates the two-concurrent-builds Kotlin incremental-compile corruption that
  // [admitReload] prevents. `PersistedSettingsHaveReadersTest` keeps it from coming back without a reader.

  /** Automatically restart HotSwan when build config files change (build.gradle.kts, libs.versions.toml, etc.). */
  var autoRestartOnBuildConfigChange: Boolean = false

  /**
   * Enables the literal hot-patch fast path. When `true` (default), edits that touch only literal constants
   * (`Text("...")`, padding values, color, font size) bypass Gradle and apply via a direct value override on
   * the device.
   *
   * Set to `false` to always go through the Gradle compile and class redefine path. Pair it with
   * `hotSwanCompiler { literalPatching.set(false) }` in build.gradle.kts to also stop the pre-compiler from
   * emitting `HotSwanLiterals.getXxx` lookups: this flag only stops the IDE from sending patches, while the
   * compiler-side toggle removes the runtime wrappers from bytecode.
   */
  var literalPatching: Boolean = true

  /** Custom environment variables for Gradle processes, e.g. "PATH=/usr/local/bin:$PATH\nGCLOUD_HOME=/opt/gcloud" */
  var customEnvVars: String = ""

  // HotSwan interpreter hot reload
  /**
   * Gradle module path the `hotReload<Variant>` task runs on, e.g. ":feature:home". Empty means auto-detect
   * from the active editor file; set it when the auto-detected module path is wrong.
   *
   * The `v2` prefix is kept for persistence compatibility (`XmlSerializerUtil` keys settings by field name in
   * `workspace.xml`).
   */
  var v2GradleModulePath: String = ""

  /**
   * Port the device's `HotSwanV2Server` listens on (default 8601). `adb forward tcp:<port> tcp:<port>` is
   * issued before each push. The field name is kept for persistence compatibility.
   */
  var v2HotReloadPort: Int = 8601

  /**
   * Reads the machine-readable reload receipt (`build/hotswan/reload-receipt.json`) instead of parsing the
   * Gradle task's output to decide the reload outcome. Off by default; an absent, stale or corrupt receipt
   * falls back to parsing the output.
   *
   * Turning it on adds nothing to the Gradle command line (`readReloadReceipt` gates freshness on file mtime,
   * not on a `-P` invocation id), so it cannot fragment the Gradle configuration cache.
   */
  var reloadReceiptEnabled: Boolean = false

  /** Parse custom env vars into a map. Format: KEY=VALUE per line. */
  fun getCustomEnvMap(): Map<String, String> {
    if (customEnvVars.isBlank()) return emptyMap()
    return customEnvVars.lines()
      .map { it.trim() }
      .filter { it.isNotEmpty() && it.contains("=") }
      .associate { line ->
        val key = line.substringBefore("=").trim()
        val value = line.substringAfter("=").trim()
        key to value
      }
  }

  // Snapshot settings
  /** Screenshot format: "PNG" (lossless) or "JPEG" (smaller files). */
  var timelineScreenshotFormat: String = "PNG"

  /** JPEG quality (0-100). Only used when format is JPEG. */
  var timelineJpegQuality: Int = 85

  /** Directory to save screenshots. Empty = memory only (no disk persistence). */
  var timelineScreenshotDir: String = ""

  /** Maximum number of snapshots to keep (FIFO eviction). */
  var timelineMaxSnapshots: Int = 50

  /** Delay before capturing screenshot after reload (ms), for UI settle. */
  var timelineCaptureDelayMs: Long = 500L


  override fun getState(): HotSwanSettings = this

  override fun loadState(state: HotSwanSettings) {
    XmlSerializerUtil.copyBean(state, this)
    // Migrate the old single-device field to the multi-device field.
    if (deviceSerials.isEmpty() && deviceSerial.isNotEmpty()) {
      deviceSerials = deviceSerial
    }
  }

  /**
   * The selected reload targets, in the order the reload walks them; index 0 is the one Android device a
   * save reaches (`androidReloadTargets`). An empty list means nothing is persisted yet, which
   * `HotSwanService.start` resolves by auto-detecting the connected ADB devices. Not a broadcast; see
   * `deviceSerials`.
   */
  fun getSelectedSerials(): List<String> =
    deviceSerials.split(",").map { it.trim() }.filter { it.isNotEmpty() }

  fun setSelectedSerials(serials: List<String>) {
    deviceSerials = serials.joinToString(",")
    deviceSerial = serials.firstOrNull() ?: ""
  }

  companion object {
    fun getInstance(project: Project): HotSwanSettings {
      return project.getService(HotSwanSettings::class.java)
    }

  }
}
