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

import com.skydoves.compose.hotswan.LogColor
import com.skydoves.compose.hotswan.classifyLogColor
import com.skydoves.compose.hotswan.watcher.FileChangeWatcher.Companion.routeForChange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The watcher's routing table, and the honest answer it gives for the shapes no reload can deliver.
 *
 * A table with only three arms (Android `res/`, build config, `.kt`) lets everything else fall off the
 * end: editing a Compose Multiplatform resource, a `.swift` file, `project.pbxproj`, `Info.plist` or a
 * `.storyboard` would produce no event, no refusal and no log line at all, the failure mode
 * [FileChangeWatcher.isWatchableSourceSetPath]'s KDoc names as the worst kind, because "HotSwan cannot do
 * this" and "HotSwan is broken" look identical from the user's chair.
 *
 * So these cases are the compatibility statement for two things at once: which file shapes an IDE-driven
 * session notices, and, for the ones it cannot reload, that it says so in the existing refusal
 * vocabulary, without ever implying that something was applied.
 */
class NonReloadableChangeRoutingTest {

  // ── routing table ─────────────────────────────────────────────────────────

  @Test fun `compose multiplatform resources of every flavour route to the CMP notice`() {
    for (file in listOf(
      "values/strings.xml",
      "drawable/ic_launcher.xml",
      "drawable/hero.png",
      "font/Inter-Bold.ttf",
      "files/seed.json",
      "values-ko/strings.xml",
    )) {
      val path = "/p/shared/src/commonMain/composeResources/$file"
      assertEquals(file, ChangeRoute.COMPOSE_RESOURCE, routeForChange(path))
    }
  }

  @Test fun `composeResources is routed from any production source set`() {
    for (set in listOf("commonMain", "androidMain", "iosMain", "desktopMain", "iOSMain")) {
      assertEquals(
        set,
        ChangeRoute.COMPOSE_RESOURCE,
        routeForChange("/p/shared/src/$set/composeResources/values/strings.xml"),
      )
    }
  }

  @Test fun `xcode owned files route to the Xcode notice`() {
    for (path in listOf(
      "/p/iosApp/iosApp/ContentView.swift",
      "/p/iosApp/iosApp.xcodeproj/project.pbxproj",
      "/p/iosApp/iosApp/Info.plist",
      "/p/iosApp/iosApp/Base.lproj/Main.storyboard",
      "/p/iosApp/iosApp/Base.lproj/LaunchScreen.xib",
      "/p/iosApp/iosApp/iosApp.entitlements",
      "/p/iosApp/Config.xcconfig",
      "/p/iosApp/iosApp.xcworkspace/contents.xcworkspacedata",
    )) {
      assertEquals(path, ChangeRoute.XCODE_PROJECT, routeForChange(path))
    }
  }

  /**
   * Xcode rewrites `xcshareddata/` merely because the workspace was opened (`IDEWorkspaceChecks.plist`
   * from Xcode itself, `swiftpm/Package.resolved` from SwiftPM). Routing those would be worse than
   * noisy: the notice is throttled, so a spurious one spends the budget and the user's next real
   * `.swift` edit is met with silence, the exact failure this whole route exists to remove.
   */
  @Test fun `xcode workspace churn from merely opening Xcode is not a change the user made`() {
    for (path in listOf(
      "/p/iosApp/ExampleApp.xcworkspace/xcshareddata/IDEWorkspaceChecks.plist",
      "/p/app-ios/App.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved",
      "/p/iosApp/iosApp.xcodeproj/xcshareddata/xcschemes/iosApp.xcscheme",
    )) {
      assertEquals(path, ChangeRoute.NONE, routeForChange(path))
    }
  }

  /**
   * The regression guard for the Android leg: the `res/` arm is first in the table and keeps its
   * predicate verbatim (`contains("/res/") && !endsWith(".kt")`), so no other route can steal an Android
   * resource edit from the `res:*` value-patch pipeline.
   */
  @Test fun `android res changes are completely unaffected`() {
    for (path in listOf(
      "/p/app/src/main/res/values/strings.xml",
      "/p/app/src/main/res/values-night/colors.xml",
      "/p/app/src/androidMain/res/drawable/ic_star.xml",
      "/p/app/src/main/res/layout/activity_main.xml",
      "/p/app/src/main/res/mipmap-hdpi/ic_launcher.png",
      "/p/app/src/main/res/raw/config.json",
      "/p/app/src/debug/res/values/strings.xml",
    )) {
      assertEquals(path, ChangeRoute.ANDROID_RESOURCE, routeForChange(path))
    }
  }

  @Test fun `a res path wins over every later arm - even for a build config name or a plist`() {
    // Precedence: the `res/` arm runs before the build-config arm, so a same-named file under `res/`
    // routes as a resource. Every other arm is strictly after it too.
    assertEquals(ChangeRoute.ANDROID_RESOURCE, routeForChange("/p/app/src/main/res/raw/build.gradle.kts"))
    assertEquals(ChangeRoute.ANDROID_RESOURCE, routeForChange("/p/app/src/main/res/raw/Info.plist"))
  }

  @Test fun `build config files still route to the build config pipeline`() {
    for (name in listOf(
      "build.gradle.kts",
      "build.gradle",
      "settings.gradle.kts",
      "libs.versions.toml",
      "gradle.properties",
    )) {
      assertEquals(name, ChangeRoute.BUILD_CONFIG, routeForChange("/p/app/$name"))
    }
  }

  @Test fun `kotlin files are never claimed by the new routes`() {
    // Kotlin is collected separately from the whole event batch (with an extra production-source filter),
    // so the table must leave it alone, including the odd `.kt` living under `res/`.
    assertEquals(ChangeRoute.NONE, routeForChange("/p/app/src/main/kotlin/com/example/App.kt"))
    assertEquals(ChangeRoute.NONE, routeForChange("/p/shared/src/iosMain/kotlin/Entry.ios.kt"))
    assertEquals(ChangeRoute.NONE, routeForChange("/p/app/src/main/res/raw/Weird.kt"))
  }

  @Test fun `tool owned churn never produces a notice`() {
    // Every one of these is a tool writing, not a person editing. `build/generated/**` in particular is
    // written by Compose's own resource generator on every single Gradle run.
    for (path in listOf(
      "/p/shared/build/generated/compose/resourceGenerator/preparedResources/commonMain" +
        "/composeResources/values/strings.xml",
      "/p/build/DerivedData/iosApp/Build/Products/Debug/App.plist",
      "/p/iosApp/iosApp.xcodeproj/xcuserdata/me.xcuserdatad/UserInterfaceState.xcuserstate",
      "/p/.gradle/configuration-cache/x.plist",
      "/p/.git/COMMIT_EDITMSG.swift",
      "/p/.idea/workspace.plist",
      "/p/iosApp/Pods/Target Support Files/Pods-iosApp/Pods-iosApp.debug.xcconfig",
    )) {
      assertEquals(path, ChangeRoute.NONE, routeForChange(path))
    }
  }

  @Test fun `test source sets are not production and produce no notice`() {
    assertEquals(ChangeRoute.NONE, routeForChange("/p/shared/src/commonTest/composeResources/values/strings.xml"))
    assertEquals(ChangeRoute.NONE, routeForChange("/p/shared/src/iosTest/resources/Fixture.plist"))
  }

  @Test fun `unrelated project files stay silent`() {
    for (path in listOf(
      "/p/README.md",
      "/p/docs/design.xml",
      "/p/app/src/main/assets/data.json",
      "/p/app/src/main/AndroidManifest.xml",
    )) {
      assertEquals(path, ChangeRoute.NONE, routeForChange(path))
    }
  }

  // ── the throttled notices ──────────────────────────────────────────

  private val cmpFile = "/p/shared/src/commonMain/composeResources/values/strings.xml"
  private val swiftFile = "/p/iosApp/iosApp/ContentView.swift"

  @Test fun `a CMP resource edit is answered - once per burst, and again after the throttle`() {
    var now = 1_000_000L
    val reporter = NonReloadableChangeReporter(nowMs = { now })
    val first = reporter.notices(listOf(cmpFile), iosLegSelected = false)
    assertEquals(1, first.size)
    assertTrue(first[0], first[0].contains("strings.xml"))
    // …and the rest of the burst is quiet, so a directory of edits can't bury the log.
    now += 1_000L
    assertEquals(emptyList<String>(), reporter.notices(listOf(cmpFile), iosLegSelected = false))
    now += NON_RELOADABLE_NOTICE_THROTTLE_MS - 2_000L
    assertEquals(
      emptyList<String>(),
      reporter.notices(listOf("/p/shared/src/commonMain/composeResources/drawable/hero.png"), iosLegSelected = false),
    )
    // A later edit, once the first line has long scrolled away, is told again rather than silent.
    now += 1_000L
    assertEquals(1, reporter.notices(listOf(cmpFile), iosLegSelected = false).size)
  }

  @Test fun `an android only session never sees an iOS flavoured message`() {
    val reporter = NonReloadableChangeReporter()
    // A `.swift` edit in a session with no iOS simulator selected is not this session's business.
    assertEquals(emptyList<String>(), reporter.notices(listOf(swiftFile), iosLegSelected = false))
    // The CMP notice is leg-neutral, so an Android-only session still gets it, and it names nothing iOS.
    val notices = reporter.notices(listOf(cmpFile), iosLegSelected = false)
    assertEquals(1, notices.size)
    for (word in listOf("iOS", "Xcode", "Swift", "simulator")) {
      assertFalse(notices[0], notices[0].contains(word))
    }
  }

  @Test fun `an iOS session is told plainly that Xcode must rebuild`() {
    val notices = NonReloadableChangeReporter().notices(listOf(swiftFile), iosLegSelected = true)
    assertEquals(1, notices.size)
    val text = notices[0]
    assertTrue(text, text.contains("ContentView.swift"))
    assertTrue(text, text.contains("Xcode"))
    assertTrue(text, text.contains("rebuild"))
  }

  @Test fun `the Xcode latch is not spent while the session has no iOS leg`() {
    // A suppressed Xcode change must not consume the notice budget: if the user later selects a
    // simulator, the first edit after that still gets the notice.
    val reporter = NonReloadableChangeReporter()
    assertEquals(emptyList<String>(), reporter.notices(listOf(swiftFile), iosLegSelected = false))
    assertEquals(1, reporter.notices(listOf(swiftFile), iosLegSelected = true).size)
  }

  @Test fun `a mixed batch reports each kind once in a fixed order`() {
    val notices = NonReloadableChangeReporter().notices(listOf(swiftFile, cmpFile), iosLegSelected = true)
    assertEquals(2, notices.size)
    assertTrue(notices[0], notices[0].startsWith("Resource change ignored"))
    assertTrue(notices[1], notices[1].startsWith("iOS project change ignored"))
  }

  @Test fun `reset re-arms the notices for the next session`() {
    val reporter = NonReloadableChangeReporter()
    assertEquals(1, reporter.notices(listOf(cmpFile), iosLegSelected = false).size)
    assertEquals(0, reporter.notices(listOf(cmpFile), iosLegSelected = false).size)
    reporter.reset()
    assertEquals(1, reporter.notices(listOf(cmpFile), iosLegSelected = false).size)
  }

  @Test fun `tool churn cannot spend the once-per-session budget`() {
    // The end-to-end version of the routing guard above: a batch of pure Xcode churn must leave the latch
    // untouched, so the real `.swift` edit that follows still gets its notice.
    val reporter = NonReloadableChangeReporter()
    val churn = listOf(
      "/p/iosApp/ExampleApp.xcworkspace/xcshareddata/IDEWorkspaceChecks.plist",
      "/p/iosApp/iosApp.xcodeproj/xcuserdata/me.xcuserdatad/UserInterfaceState.xcuserstate",
    )
    assertEquals(emptyList<String>(), reporter.notices(churn, iosLegSelected = true))
    assertEquals(1, reporter.notices(listOf(swiftFile), iosLegSelected = true).size)
  }

  @Test fun `an empty batch says nothing`() {
    assertEquals(emptyList<String>(), NonReloadableChangeReporter().notices(emptyList(), iosLegSelected = true))
  }

  /** A resource-heavy save (a whole drawable directory) must cost one bounded line, not forty. */
  @Test fun `a directory of drawables produces exactly one bounded notice`() {
    val drawables = (1..40).map { "/p/shared/src/commonMain/composeResources/drawable/icon_$it.png" }
    val notices = NonReloadableChangeReporter().notices(drawables, iosLegSelected = false)
    assertEquals(1, notices.size)
    assertTrue(notices[0], notices[0].contains("+37 more"))
    assertTrue(notices[0], notices[0].length < 260)
  }

  @Test fun `summarizeFileNames is deterministic - deduplicated, sorted and capped`() {
    assertEquals("a.png, b.png", summarizeFileNames(listOf("/x/b.png", "/y/a.png", "/z/a.png")))
    assertEquals(
      "a.png, b.png, c.png, +1 more",
      summarizeFileNames(listOf("/x/d.png", "/x/c.png", "/x/b.png", "/x/a.png")),
    )
  }

  // ── the text contract ─────────────────────────────────────────────────────

  @Test fun `no notice ever implies that something reloaded`() {
    val notices = listOf(
      noticeFor(ChangeRoute.COMPOSE_RESOURCE, listOf(cmpFile)),
      noticeFor(ChangeRoute.XCODE_PROJECT, listOf(swiftFile)),
    )
    for (text in notices) {
      for (lie in listOf("reloaded", "applied", "hot reload:", "delivered")) {
        assertFalse("$text must not contain '$lie'", text.lowercase().contains(lie))
      }
      // …and each one says what the user must actually do instead, plus how often it repeats.
      assertTrue(text, text.contains("rebuild"))
      assertTrue(text, text.contains("Repeated at most every 10 minutes."))
    }
  }

  /**
   * The notices reuse the existing IDE refusal vocabulary (the `"<x> change ignored (…)"` shape
   * `HotSwanService` already uses for a structural Android resource edit) rather than inventing a new
   * one, so they land amber through `classifyLogColor`'s `" ignored"` rule even before the explicit
   * `isWarning` flag is considered. Never green (nothing succeeded), never red (nothing broke).
   */
  @Test fun `the notices land in the existing warning vocabulary`() {
    assertEquals(LogColor.WARN, classifyLogColor(noticeFor(ChangeRoute.COMPOSE_RESOURCE, listOf(cmpFile))))
    assertEquals(LogColor.WARN, classifyLogColor(noticeFor(ChangeRoute.XCODE_PROJECT, listOf(swiftFile))))
  }
}
