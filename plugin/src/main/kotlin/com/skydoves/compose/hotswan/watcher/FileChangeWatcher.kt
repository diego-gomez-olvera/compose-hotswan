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
package com.skydoves.compose.hotswan.watcher

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.skydoves.compose.hotswan.LogEntry
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.ConcurrentHashMap

class FileChangeWatcher(
  private val project: Project,
  private val onFilesChanged: (List<String>) -> Unit,
  private val onResourcesChanged: (List<String>) -> Unit = {},
  private val onBuildConfigChanged: (List<String>) -> Unit = {},
  private val onLog: (LogEntry) -> Unit = {},
  /**
   * `true` when this session targets an iOS simulator (`ReloadPlan.includeIos`). Read fresh on every flush,
   * since the device selection can change mid-session, and used only to gate the [ChangeRoute.XCODE_PROJECT]
   * notice so an Android- or Desktop-only session never sees an iOS message about a `.swift` or `.xcodeproj` file.
   */
  private val iosLegSelected: () -> Boolean = { false },
  /**
   * Every watched Kotlin write, before anything here can drop it: the save watchdog's intake, as path to the
   * file's write time (wall clock, `0` unknown). `dropped` is true for the writes [suppress] discarded.
   */
  private val onKotlinSeen: (writes: Map<String, Long>, dropped: Boolean) -> Unit = { _, _ -> },
) {

  private var connection: com.intellij.openapi.Disposable? = null
  private val pendingChanges = ConcurrentHashMap.newKeySet<String>()
  private val pendingResourceChanges = ConcurrentHashMap.newKeySet<String>()
  private val pendingBuildConfigChanges = ConcurrentHashMap.newKeySet<String>()
  private val pendingNonReloadableChanges = ConcurrentHashMap.newKeySet<String>()
  private val nonReloadableReporter = NonReloadableChangeReporter()
  private var debounceTimer: Timer? = null
  private var resourceDebounceTimer: Timer? = null
  private var buildConfigDebounceTimer: Timer? = null
  private var nonReloadableDebounceTimer: Timer? = null
  private var vfsRefreshTimer: Timer? = null
  @Volatile private var stopped = false

  /** The files an agent's reload covers, and until when; see [suppress]. */
  @Volatile private var suppressed: Pair<Set<String>, Long> = emptySet<String>() to 0L

  /**
   * Drops the writes of [files] (absolute paths) until [untilMs], because an agent's own reload covers them and a
   * second reload from the watcher would duplicate it. Only those files: a save of any other file still reloads.
   */
  fun suppress(files: Collection<String>, untilMs: Long) {
    suppressed = files.toSet() to untilMs
  }

  fun clearSuppression() {
    suppressed = emptySet<String>() to 0L
  }

  companion object {
    private val BUILD_CONFIG_FILES = setOf(
      "build.gradle.kts",
      "build.gradle",
      "settings.gradle.kts",
      "libs.versions.toml",
      "gradle.properties",
    )

    /**
     * `true` if [path] lives in a production source set, i.e. the first path segment after `/src/` is not a
     * test source set. Production-source edits trigger a reload; test edits must not.
     *
     * This is a rule rather than an allow-list because the failure mode is silent: a source set the list
     * does not spell exactly (`iOSMain` on a case-insensitive macOS filesystem, `jvmMain`, `desktopMain`,
     * `appleMain`, `iosSimulatorArm64Main`, ...) would never trigger a reload and nothing would be logged.
     * A false positive costs one no-op reload attempt, so the rule accepts any source set and excludes
     * only test ones.
     */
    internal fun isWatchableSourceSetPath(path: String): Boolean {
      val marker = "/src/"
      val start = path.indexOf(marker)
      if (start < 0) return false
      val segmentStart = start + marker.length
      val segmentEnd = path.indexOf('/', segmentStart)
      if (segmentEnd < 0) return false // a file directly in `src/` belongs to no source set
      val sourceSet = path.substring(segmentStart, segmentEnd)
      if (sourceSet.isEmpty()) return false
      // `test`, `androidTest`, `commonTest`, `iosSimulatorArm64Test`, `androidInstrumentedTest`, ...
      return !sourceSet.contains("test", ignoreCase = true)
    }

    /**
     * [path] relative to the project root (`/app/src/main/...`), or `null` when it is not inside it. Every rule here
     * reads this, never the absolute path: otherwise a project under `~/src/my-test-app/` would read its own parent
     * as a test source set, and a project under `~/res/` would route every file as an Android resource. A bare
     * `startsWith(basePath)` would also admit a sibling project named `<base>2`.
     */
    internal fun projectRelativePath(path: String, basePath: String): String? {
      val base = basePath.trimEnd('/')
      return if (path.startsWith("$base/")) path.substring(base.length) else null
    }

    /** [isWatchableSourceSetPath] over the project-relative path. */
    internal fun isWatchableProjectSource(path: String, basePath: String): Boolean =
      projectRelativePath(path, basePath)?.let { isWatchableSourceSetPath(it) } ?: false

    /**
     * Path segments owned by a build system, a VCS or an IDE rather than by the user. A change under one of
     * them is a tool writing, not a person editing, so it must never produce a user-facing notice: `build/`
     * churns on every Gradle run, and `Pods/` and `DerivedData/` are generated wholesale.
     *
     * The Xcode entries matter because a spurious notice spends that route's once-per-session budget, so the
     * user's next real `.swift` edit would be met with silence. `xcuserdata/` churns while Xcode is open, and
     * Xcode and SwiftPM rewrite files under `xcshareddata/` on open (`IDEWorkspaceChecks.plist`,
     * `swiftpm/Package.resolved`).
     *
     * Applied only to the non-reloadable routes; the Android `res/` route does not use this filter.
     */
    private val TOOL_OWNED_PATH_SEGMENTS = listOf(
      "/build/",
      "/DerivedData/",
      "/.gradle/",
      "/.git/",
      "/.idea/",
      "/xcuserdata/",
      "/xcshareddata/",
      "/Pods/",
    )

    /** File extensions Xcode owns: only a real Xcode build can deliver a change to any of them. */
    private val XCODE_FILE_EXTENSIONS = setOf(
      "swift",
      "pbxproj",
      "plist",
      "storyboard",
      "xib",
      "entitlements",
      "xcconfig",
    )

    /**
     * The watcher's routing table: which pipeline, if any, a changed file belongs to. Shapes no reload can
     * deliver (Compose Multiplatform resources, Xcode-owned files) still get a route, so the user is told
     * instead of seeing nothing at all.
     *
     * Order matters:
     *  1. Android `res/` first, so nothing below can take an Android resource edit from the value-patch
     *     pipeline.
     *  2. Build-config files by name (a `build.gradle.kts` under `res/` still routes as a resource).
     *  3. `.kt` is [ChangeRoute.NONE] here by design: Kotlin is collected separately, from the whole event
     *     batch and with an extra production-source filter (see [start]).
     * Everything after that can only turn an otherwise silent path into a notice.
     *
     * @param fileName the VFS file name; defaults to the last path segment so tests (and any non-VFS
     *   caller) can ask the table about a bare path.
     */
    internal fun routeForChange(
      path: String,
      fileName: String = path.substringAfterLast('/'),
    ): ChangeRoute {
      if (path.contains("/res/") && !path.endsWith(".kt")) return ChangeRoute.ANDROID_RESOURCE
      if (fileName in BUILD_CONFIG_FILES) return ChangeRoute.BUILD_CONFIG
      if (path.endsWith(".kt")) return ChangeRoute.NONE
      if (TOOL_OWNED_PATH_SEGMENTS.any { path.contains(it) }) return ChangeRoute.NONE
      // A file inside a source set must be in a production one: `commonTest/composeResources/**` is test
      // data, and telling the user to rebuild the app for it would be wrong.
      if (path.contains("/src/") && !isWatchableSourceSetPath(path)) return ChangeRoute.NONE
      if (path.contains("/composeResources/")) return ChangeRoute.COMPOSE_RESOURCE
      if (fileName.substringAfterLast('.', "") in XCODE_FILE_EXTENSIONS) return ChangeRoute.XCODE_PROJECT
      if (path.contains(".xcodeproj/") || path.contains(".xcworkspace/")) return ChangeRoute.XCODE_PROJECT
      return ChangeRoute.NONE
    }
  }

  fun start() {
    stopped = false
    val disposable = com.intellij.openapi.util.Disposer.newDisposable("HotSwanFileWatcher")
    connection = disposable

    project.messageBus.connect(disposable).subscribe(
      VirtualFileManager.VFS_CHANGES,
      object : BulkFileListener {
        override fun after(events: List<VFileEvent>) {
          if (stopped) return
          // An agent's own reload covers the files it named, so their writes are dropped here and reported, so the
          // watchdog still ends them. Every other save reloads as usual, a human's included.
          val (suppressedFiles, suppressedUntil) = suppressed
          val suppressedPaths = if (System.currentTimeMillis() < suppressedUntil) suppressedFiles else emptySet()
          val droppedKotlin = watchedKotlinChanges(events).filter { it.file.path in suppressedPaths }
          if (droppedKotlin.isNotEmpty()) onKotlinSeen(writesOf(droppedKotlin), true)

          val contentChanges = events
            .filterIsInstance<VFileContentChangeEvent>()
            .filter { isInProjectSource(it.file.path) || isProjectFile(it.file.path) }

          for (event in contentChanges) {
            val path = event.file.path
            val fileName = event.file.name

            when (routeForChange(routedPath(path), fileName)) {
              // Android resource change: the value-patch (`res:*`) reload pipeline.
              ChangeRoute.ANDROID_RESOURCE -> {
                pendingResourceChanges.add(path)
                scheduleResourceFlush()
              }
              // Build configuration change: the restart/notify pipeline.
              ChangeRoute.BUILD_CONFIG -> {
                pendingBuildConfigChanges.add(fileName)
                scheduleBuildConfigFlush()
              }
              // No reload can deliver these; they are reported once (see [NonReloadableChangeReporter]).
              ChangeRoute.COMPOSE_RESOURCE, ChangeRoute.XCODE_PROJECT -> {
                pendingNonReloadableChanges.add(routedPath(path))
                scheduleNonReloadableFlush()
              }
              ChangeRoute.NONE -> Unit
            }
          }

          // Create events feed only the two non-reloadable routes: adding a drawable, font or `.swift` file
          // is a create, not a content change, and must still be reported. A brand-new (usually empty) `.kt`
          // file must not start a compile.
          for (event in events.filterIsInstance<VFileCreateEvent>()) {
            val path = event.path
            if (!isProjectFile(path)) continue
            when (routeForChange(routedPath(path))) {
              ChangeRoute.COMPOSE_RESOURCE, ChangeRoute.XCODE_PROJECT -> {
                pendingNonReloadableChanges.add(routedPath(path))
                scheduleNonReloadableFlush()
              }
              else -> Unit
            }
          }

          val kotlinChanges = watchedKotlinChanges(events).filter { it.file.path !in suppressedPaths }
          val ktChanges = kotlinChanges.map { it.file.path }

          if (ktChanges.isNotEmpty()) {
            onKotlinSeen(writesOf(kotlinChanges), false)
            pendingChanges.addAll(ktChanges)
            scheduleFlush()
          }
        }
      },
    )

    // Periodically refresh the VFS to pick up changes written to disk by external tools.
    vfsRefreshTimer = Timer("HotSwanVfsRefresh", true)
    vfsRefreshTimer?.schedule(
      object : TimerTask() {
        override fun run() {
          if (!stopped) {
            ApplicationManager.getApplication().invokeLater {
              VirtualFileManager.getInstance().asyncRefresh {}
            }
          }
        }
      },
      5000L,
      5000L,
    )
  }

  fun stop() {
    stopped = true
    debounceTimer?.cancel()
    debounceTimer = null
    resourceDebounceTimer?.cancel()
    resourceDebounceTimer = null
    buildConfigDebounceTimer?.cancel()
    buildConfigDebounceTimer = null
    nonReloadableDebounceTimer?.cancel()
    nonReloadableDebounceTimer = null
    vfsRefreshTimer?.cancel()
    vfsRefreshTimer = null
    pendingChanges.clear()
    pendingResourceChanges.clear()
    pendingBuildConfigChanges.clear()
    pendingNonReloadableChanges.clear()
    // Re-arm the notices, so a Stop/Start says them again for a fresh session.
    nonReloadableReporter.reset()
    connection?.let { com.intellij.openapi.util.Disposer.dispose(it) }
    connection = null
  }

  private fun scheduleFlush() {
    if (stopped) return
    debounceTimer?.cancel()
    debounceTimer = Timer("HotSwanDebounce", true)
    debounceTimer?.schedule(
      object : TimerTask() {
        override fun run() {
          if (!stopped) {
            flushChanges()
          }
        }
      },
      debounceDelayMs(),
    )
  }

  private fun flushChanges() {
    if (pendingChanges.isEmpty()) return
    val files = mutableListOf<String>()
    val iterator = pendingChanges.iterator()
    while (iterator.hasNext()) {
      files.add(iterator.next())
      iterator.remove()
    }
    if (files.isNotEmpty()) {
      onFilesChanged(files)
    }
  }

  private fun scheduleResourceFlush() {
    if (stopped) return
    resourceDebounceTimer?.cancel()
    resourceDebounceTimer = Timer("HotSwanResourceDebounce", true)
    resourceDebounceTimer?.schedule(
      object : TimerTask() {
        override fun run() {
          if (!stopped) {
            flushResourceChanges()
          }
        }
      },
      debounceDelayMs(),
    )
  }

  private fun scheduleBuildConfigFlush() {
    if (stopped) return
    buildConfigDebounceTimer?.cancel()
    buildConfigDebounceTimer = Timer("HotSwanBuildConfigDebounce", true)
    buildConfigDebounceTimer?.schedule(
      object : TimerTask() {
        override fun run() {
          if (!stopped) {
            flushBuildConfigChanges()
          }
        }
      },
      debounceDelayMs(),
    )
  }

  private fun flushBuildConfigChanges() {
    if (pendingBuildConfigChanges.isEmpty()) return
    val files = mutableListOf<String>()
    val iterator = pendingBuildConfigChanges.iterator()
    while (iterator.hasNext()) {
      files.add(iterator.next())
      iterator.remove()
    }
    if (files.isNotEmpty()) {
      onBuildConfigChanged(files)
    }
  }

  /**
   * Debounces the non-reloadable route on the same window as the other routes, on its own timer. Saving or
   * adding a directory of drawables fires one VFS event per file; they coalesce into
   * [pendingNonReloadableChanges] and the flush emits one line per route, never one line per file.
   */
  private fun scheduleNonReloadableFlush() {
    if (stopped) return
    nonReloadableDebounceTimer?.cancel()
    nonReloadableDebounceTimer = Timer("HotSwanNonReloadableDebounce", true)
    nonReloadableDebounceTimer?.schedule(
      object : TimerTask() {
        override fun run() {
          if (!stopped) {
            flushNonReloadableChanges()
          }
        }
      },
      debounceDelayMs(),
    )
  }

  private fun flushNonReloadableChanges() {
    if (pendingNonReloadableChanges.isEmpty()) return
    val files = mutableListOf<String>()
    val iterator = pendingNonReloadableChanges.iterator()
    while (iterator.hasNext()) {
      files.add(iterator.next())
      iterator.remove()
    }
    if (files.isEmpty()) return
    // Read the leg selection fresh (it can change mid-session); a failing supplier means "no iOS leg".
    val iosSelected = runCatching { iosLegSelected() }.getOrDefault(false)
    for (notice in nonReloadableReporter.notices(files, iosSelected)) {
      onLog(LogEntry(message = notice, isWarning = true))
    }
  }

  private fun flushResourceChanges() {
    if (pendingResourceChanges.isEmpty()) return
    val files = mutableListOf<String>()
    val iterator = pendingResourceChanges.iterator()
    while (iterator.hasNext()) {
      files.add(iterator.next())
      iterator.remove()
    }
    if (files.isNotEmpty()) {
      onResourcesChanged(files)
    }
  }

  /**
   * The debounce window, from [com.skydoves.compose.hotswan.HotSwanSettings.debounceDelayMs].
   *
   * Read per schedule rather than captured at construction, so a change takes effect on the next save. An
   * unreadable settings service (a project disposed mid-flush) degrades to the default rather than killing
   * the watcher.
   */
  private fun debounceDelayMs(): Long = effectiveDebounceDelayMs(
    runCatching {
      com.skydoves.compose.hotswan.HotSwanSettings.getInstance(project).debounceDelayMs
    }.getOrDefault(DEFAULT_DEBOUNCE_DELAY_MS),
  )

  /**
   * The Kotlin writes this watcher reloads: content changes to a `.kt` file in a production source set of this
   * project. One definition for the reload path and the save watchdog, so the watchdog counts exactly what reloads.
   */
  private fun watchedKotlinChanges(events: List<VFileEvent>): List<VFileContentChangeEvent> = events
    .filterIsInstance<VFileContentChangeEvent>()
    .filter { it.file.extension == "kt" && isInProjectSource(it.file.path) }

  /**
   * Each path's write time, the newest when a batch holds several. The event's own timestamp when it carries one
   * (a refresh does), else the file's, which a save has just set.
   */
  private fun writesOf(changes: List<VFileContentChangeEvent>): Map<String, Long> = changes
    .groupBy({ it.file.path }) { if (it.isLengthAndTimestampDiffProvided) it.newTimestamp else it.file.timeStamp }
    .mapValues { (_, times) -> times.max() }

  private fun isInProjectSource(path: String): Boolean {
    val basePath = project.basePath ?: return false
    return isWatchableProjectSource(path, basePath)
  }

  private fun isProjectFile(path: String): Boolean {
    val basePath = project.basePath ?: return false
    return projectRelativePath(path, basePath) != null
  }

  /** The path the routing rules read: relative to the project root, so its parent directories cannot match. */
  private fun routedPath(path: String): String = project.basePath?.let { projectRelativePath(path, it) } ?: path
}

/**
 * Which pipeline a changed file belongs to: the result of [FileChangeWatcher.routeForChange].
 *
 * The last two are not reload routes. They exist because "HotSwan cannot deliver this" and "HotSwan did
 * not notice" look the same to a user watching an unchanged screen. Neither may ever imply that something
 * reloaded.
 */
internal enum class ChangeRoute {
  /** Android `res/`: the `res:*` value-patch pipeline. Android-only by construction. */
  ANDROID_RESOURCE,

  /** `build.gradle(.kts)`, `libs.versions.toml`, ...: the restart/notify pipeline. */
  BUILD_CONFIG,

  /**
   * Compose Multiplatform resources: anything under `composeResources/` (strings, drawables, fonts, raw
   * files).
   *
   * Not hot-patchable on any leg. The `res:*` channel that carries Android resource values is Android-only
   * (`HotReloadService` strips `res:` keys out of the iOS push, and the Kotlin/Native runtime has no
   * `resourceXxx` entry point), and even on Android it only reaches `stringResource(R.string.x)` call sites
   * the compiler wrapped, not CMP's generated `Res` accessors. A CMP resource reaches the screen only through
   * a real rebuild.
   */
  COMPOSE_RESOURCE,

  /**
   * Xcode-owned files: `.swift`, `.xcodeproj`/`project.pbxproj`, `Info.plist`, `.storyboard`, `.xib`,
   * `.entitlements`, `.xcconfig`.
   *
   * HotSwan compiles and delivers Kotlin only and never invokes `xcodebuild`. A change here reaches the
   * simulator only when the user rebuilds the iOS app, so the notice says exactly that and must never read
   * like a reload.
   */
  XCODE_PROJECT,

  /** Not routed here: Kotlin (collected separately), tool-owned churn, and everything unrelated. */
  NONE,
}

/**
 * Turns a debounced batch of non-reloadable changes into at most one line per [ChangeRoute] per
 * [NON_RELOADABLE_NOTICE_THROTTLE_MS].
 *
 *  1. Never silent: a route that reaches here produces a line the first time.
 *  2. Never a false reload: every line uses the IDE refusal shape `"<something> change ignored (<files>)"`
 *     followed by why and what to do, as `HotSwanService` does for a structural Android resource edit (and
 *     which `classifyLogColor` renders amber via its `" ignored"` rule). No line claims anything was applied.
 *  3. Never spam: a burst of saves of the same kind says one line, and the line states how often it is
 *     repeated. [reset] re-arms it, so a Stop/Start gives the notice again.
 *
 * The `iosLegSelected` argument to [notices] keeps iOS-specific text out of sessions without an iOS
 * simulator selected.
 */
internal class NonReloadableChangeReporter(
  private val nowMs: () -> Long = System::currentTimeMillis,
) {

  /** When each route was last announced. Guarded by `@Synchronized`: flushes run on a Timer thread. */
  private val announcedAt = HashMap<ChangeRoute, Long>()

  @Synchronized
  fun notices(paths: Collection<String>, iosLegSelected: Boolean): List<String> {
    if (paths.isEmpty()) return emptyList()
    val now = nowMs()
    val byRoute = paths.groupBy { FileChangeWatcher.routeForChange(it) }
    val out = mutableListOf<String>()
    // Fixed route order so a mixed batch always reads the same way.
    for (route in NON_RELOADABLE_ROUTES) {
      val files = byRoute[route] ?: continue
      if (route == ChangeRoute.XCODE_PROJECT && !iosLegSelected) continue
      val last = announcedAt[route]
      if (last != null && now - last < NON_RELOADABLE_NOTICE_THROTTLE_MS) continue
      announcedAt[route] = now
      out += noticeFor(route, files)
    }
    return out
  }

  @Synchronized
  fun reset() {
    announcedAt.clear()
  }

  private companion object {
    /** The routes this reporter speaks for, in the order a mixed batch reports them. */
    private val NON_RELOADABLE_ROUTES = listOf(ChangeRoute.COMPOSE_RESOURCE, ChangeRoute.XCODE_PROJECT)
  }
}

/** The user-visible line for one non-reloadable [route]. Pure: the whole text contract lives here. */
internal fun noticeFor(route: ChangeRoute, paths: Collection<String>): String {
  val names = summarizeFileNames(paths)
  return when (route) {
    ChangeRoute.COMPOSE_RESOURCE ->
      "Resource change ignored ($names) — Compose Multiplatform resources (composeResources/) can't be " +
        "hot-patched; rebuild and relaunch the app to pick them up. Repeated at most every 10 minutes."
    ChangeRoute.XCODE_PROJECT ->
      "iOS project change ignored ($names) — HotSwan reloads Kotlin only; Swift, Xcode project, plist and " +
        "storyboard changes need a rebuild from Xcode. Repeated at most every 10 minutes."
    else -> "Change ignored ($names)."
  }
}

/** How long a non-reloadable route stays quiet after its notice: one line per burst. */
internal const val NON_RELOADABLE_NOTICE_THROTTLE_MS: Long = 10L * 60_000L

/** The debounce window used when the setting is unreadable or holds a value no timer can honour. */
internal const val DEFAULT_DEBOUNCE_DELAY_MS: Long = 300L

/**
 * The largest debounce this watcher will honour.
 *
 * [HotSwanSettings.debounceDelayMs] has no settings-dialog field, so a value far outside the plausible range
 * comes from a hand-edited workspace XML and is far more likely a typo than a wish to wait a minute after
 * every save, which would look like HotSwan being broken.
 */
internal const val MAX_DEBOUNCE_DELAY_MS: Long = 10_000L

/**
 * The debounce window a [configured] setting actually produces. `Timer.schedule(task, delay)` throws on a
 * negative delay, and a watcher that throws inside a VFS listener stops reloading with no diagnostic, so a
 * hand-edited `-1` must not reach it.
 *
 * `0` is honoured (no debounce); anything negative falls back to the default.
 */
internal fun effectiveDebounceDelayMs(configured: Long): Long = when {
  configured < 0L -> DEFAULT_DEBOUNCE_DELAY_MS
  configured > MAX_DEBOUNCE_DELAY_MS -> MAX_DEBOUNCE_DELAY_MS
  else -> configured
}

/**
 * `"a.png, b.png, c.png, +37 more"`: the file names of a batch, capped, sorted and de-duplicated so a
 * directory of drawables costs one bounded, deterministic line.
 */
internal fun summarizeFileNames(paths: Collection<String>, limit: Int = 3): String {
  val names = paths.map { it.substringAfterLast('/') }.distinct().sorted()
  if (names.size <= limit) return names.joinToString(", ")
  return names.take(limit).joinToString(", ") + ", +${names.size - limit} more"
}
