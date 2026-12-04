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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the selection-driven reload routing ([planReloadTargets], Desktop KMP): the tool-window device
 * selection (adb serials + the [DESKTOP_DEVICE_SERIAL] pseudo-device) decides which legs run:
 * Android (`hotReload<Variant>` + adb), Desktop (`hotswanReloadJvmMain`, no adb), or both at once.
 */
class PlanReloadTargetsTest {

  @Test fun `empty selection is Android only (legacy auto-detect-all, zero regression)`() {
    val p = planReloadTargets(emptyList())
    assertTrue("no selection must keep pushing to Android devices as before", p.includeAndroid)
    assertEquals(false, p.includeDesktop)
  }

  @Test fun `only real device serials selected is Android only`() {
    val p = planReloadTargets(listOf("emulator-5554", "R5CT1234"))
    assertTrue(p.includeAndroid)
    assertEquals(false, p.includeDesktop)
  }

  @Test fun `only the desktop pseudo-device selected is Desktop only`() {
    val p = planReloadTargets(listOf(DESKTOP_DEVICE_SERIAL))
    assertEquals(false, p.includeAndroid)
    assertTrue(p.includeDesktop)
  }

  @Test fun `device + desktop selected runs BOTH legs`() {
    val p = planReloadTargets(listOf("emulator-5554", DESKTOP_DEVICE_SERIAL))
    assertTrue("android device is selected → android leg runs", p.includeAndroid)
    assertTrue("desktop is selected → desktop leg runs", p.includeDesktop)
  }

  @Test fun `desktop serial is matched case- and whitespace-insensitively`() {
    val p = planReloadTargets(listOf("  Desktop "))
    assertEquals(false, p.includeAndroid)
    assertTrue(p.includeDesktop)
  }

  @Test fun `blank entries are ignored (don't count as an android device)`() {
    // A stray blank alongside desktop must stay Desktop-only, not accidentally trigger the Android leg.
    val p = planReloadTargets(listOf("", "   ", DESKTOP_DEVICE_SERIAL))
    assertEquals(false, p.includeAndroid)
    assertTrue(p.includeDesktop)
  }

  @Test fun `the desktop push task is the namespaced JvmMain task`() {
    // Must match the Gradle plugin's `hotswanReload$variantSuffix` (jvm ⇒ JvmMain) and stay distinct
    // from JetBrains Compose Hot Reload's `hotReloadJvmMain`.
    assertEquals("hotswanReloadJvmMain", DESKTOP_HOT_RELOAD_TASK)
    assertTrue(DESKTOP_HOT_RELOAD_TASK.startsWith("hotswanReload"))
  }

  @Test fun `Desktop port is DISTINCT from Android and clears its scan window (coexistence + pins the constant)`() {
    // The invariant behind simultaneous Android + Desktop detection/reload: an adb-forwarded Android
    // server holds host 8601 and HotSwanV2Server port-scans 8601..8620 (PORT_SCAN_RANGE=20), so the
    // desktop server must bind above that window, or one target buries the other. This also pins the
    // plugin's DESKTOP_INTERPRETER_PORT literal to Protocol.DEFAULT_DESKTOP_PORT (8621), which `:plugin`
    // can't reference directly (no :protocol dep).
    assertEquals(8601, HotSwanSettings().v2HotReloadPort)
    assertEquals(8621, DESKTOP_INTERPRETER_PORT)
    assertTrue("Desktop port must clear the Android 8601..8620 scan window", DESKTOP_INTERPRETER_PORT > 8620)
  }

  // ── resolveDesktopReloadTaskSuffix: the desktop task name is per-module, and a module
  //    with no jvm() target is skipped so no bogus `:app:androidApp:hotswanReloadJvmMain` is emitted. ──

  @Test fun `desktop suffix - plain jvm() target maps to JvmMain`() {
    assertEquals("JvmMain", resolveDesktopReloadTaskSuffix("kotlin {\n  androidTarget()\n  jvm()\n}"))
    assertEquals("JvmMain", resolveDesktopReloadTaskSuffix("kotlin { jvm {\n withJava()\n } }"))
  }

  @Test fun `desktop suffix - named jvm(desktop) target maps to DesktopMain (the canonical CMP naming)`() {
    // A hardcoded "hotswanReloadJvmMain" would get this wrong: most Compose Multiplatform projects
    // declare `jvm("desktop")`, so the registered task is `hotswanReloadDesktopMain`.
    assertEquals("DesktopMain", resolveDesktopReloadTaskSuffix("""kotlin { jvm("desktop") }"""))
    assertEquals("DesktopMain", resolveDesktopReloadTaskSuffix("""kotlin { jvm("desktop") { withJava() } }"""))
    assertEquals("DesktopMain", resolveDesktopReloadTaskSuffix("""  jvm ( "desktop" ) """))
  }

  @Test fun `desktop suffix - a module with NO jvm target returns null (skipped)`() {
    // Android-only app module: an edit here with Desktop selected must not emit a bogus desktop task.
    assertNull(resolveDesktopReloadTaskSuffix("android {\n  namespace = \"x\"\n}\nkotlin { androidTarget() }"))
    // `jvmToolchain(...)` is not a target and must not be mistaken for one.
    assertNull(resolveDesktopReloadTaskSuffix("kotlin {\n  jvmToolchain(17)\n  androidTarget()\n}"))
    assertNull(resolveDesktopReloadTaskSuffix(""))
  }

  @Test fun `desktop suffix - a COMMENTED-OUT jvm() must NOT match`() {
    // A raw find() over the script text would match a jvm() token inside a comment → bogus task → the
    // whole reload aborts. Comments must be stripped first.
    assertNull(resolveDesktopReloadTaskSuffix("// jvm(\"legacyDesktop\")\nkotlin { androidTarget() }"))
    assertNull(resolveDesktopReloadTaskSuffix("kotlin {\n  androidTarget() // TODO add jvm() target later\n}"))
    assertNull(resolveDesktopReloadTaskSuffix("/* jvm(\"old\") */\nkotlin { androidTarget() }"))
    // A commented-out target above an active jvm() must resolve to the active one, not the comment.
    assertEquals("JvmMain", resolveDesktopReloadTaskSuffix("// jvm(\"legacy\")\nkotlin { androidTarget(); jvm() }"))
    assertEquals(
      "DesktopMain",
      resolveDesktopReloadTaskSuffix("/* jvm(\"legacy\") */\nkotlin { jvm(\"desktop\") }"),
    )
  }

  @Test fun `desktop suffix - named-arg jvm(name = quote desktop) maps to DesktopMain`() {
    assertEquals("DesktopMain", resolveDesktopReloadTaskSuffix("""kotlin { jvm(name = "desktop") }"""))
    assertEquals("DesktopMain", resolveDesktopReloadTaskSuffix("""kotlin { jvm( name = "desktop" ) { } }"""))
  }

  // ── iOS-simulator leg: an `iossim:<UDID>` selection drives includeIos + carries the UDID; the reload
  //    task is per-module (skipped when no iOS-simulator target), fixed at hotswanReloadIosSimulatorArm64. ──

  @Test fun `only an iossim serial selected is iOS only (no android, no desktop) and carries the UDID`() {
    val p = planReloadTargets(listOf("${IOS_SERIAL_PREFIX}5B26CAF3-1E3A-4E2A-8F9A-0A1B2C3D4E5F"))
    assertTrue(p.includeIos)
    assertEquals(false, p.includeAndroid)
    assertEquals(false, p.includeDesktop)
    assertEquals(listOf("5B26CAF3-1E3A-4E2A-8F9A-0A1B2C3D4E5F"), p.iosUdids)
  }

  @Test fun `android + iossim selected runs BOTH android and iOS legs`() {
    val p = planReloadTargets(listOf("emulator-5554", "${IOS_SERIAL_PREFIX}UDID-1"))
    assertTrue("android device selected → android leg", p.includeAndroid)
    assertTrue("iossim selected → iOS leg", p.includeIos)
    assertEquals(false, p.includeDesktop)
    assertEquals(listOf("UDID-1"), p.iosUdids)
  }

  @Test fun `desktop + iossim selected runs desktop and iOS but NOT android`() {
    val p = planReloadTargets(listOf(DESKTOP_DEVICE_SERIAL, "${IOS_SERIAL_PREFIX}UDID-2"))
    assertEquals(false, p.includeAndroid)
    assertTrue(p.includeDesktop)
    assertTrue(p.includeIos)
  }

  @Test fun `android + desktop + iossim selected runs ALL THREE legs (the 3-way simultaneous case)`() {
    // A real device, the desktop pseudo-device and a booted simulator all selected at once. Every leg
    // must turn on and the iOS UDID must be captured: this ReloadPlan feeds the single combined Gradle
    // invocation (android hotReload<V> + desktop hotswanReload<T>Main + hotswanReloadIosSimulatorArm64),
    // so a selection-routing change that silently drops a leg from the 3-way reload fails here.
    val p = planReloadTargets(listOf("emulator-5554", DESKTOP_DEVICE_SERIAL, "${IOS_SERIAL_PREFIX}UDID-3W"))
    assertTrue("android device selected → android leg", p.includeAndroid)
    assertTrue("desktop selected → desktop leg", p.includeDesktop)
    assertTrue("iossim selected → iOS leg", p.includeIos)
    assertEquals(listOf("UDID-3W"), p.iosUdids)
  }

  @Test fun `real device + desktop + multiple iossim captures every UDID and runs all legs`() {
    val p = planReloadTargets(
      listOf("R5CT1234", DESKTOP_DEVICE_SERIAL, "${IOS_SERIAL_PREFIX}UDID-X", "${IOS_SERIAL_PREFIX}UDID-Y"),
    )
    assertTrue(p.includeAndroid)
    assertTrue(p.includeDesktop)
    assertTrue(p.includeIos)
    assertEquals(listOf("UDID-X", "UDID-Y"), p.iosUdids)
  }

  @Test fun `multiple iossim serials capture every UDID`() {
    val p = planReloadTargets(listOf("${IOS_SERIAL_PREFIX}UDID-A", "  ${IOS_SERIAL_PREFIX}UDID-B "))
    assertTrue(p.includeIos)
    assertEquals(listOf("UDID-A", "UDID-B"), p.iosUdids)
  }

  @Test fun `android-only and desktop-only selections set includeIos false with no UDIDs (zero regression)`() {
    val android = planReloadTargets(listOf("emulator-5554", "R5CT1234"))
    assertEquals(false, android.includeIos)
    assertTrue(android.iosUdids.isEmpty())
    val desktop = planReloadTargets(listOf(DESKTOP_DEVICE_SERIAL))
    assertEquals(false, desktop.includeIos)
    assertTrue(desktop.iosUdids.isEmpty())
    val empty = planReloadTargets(emptyList())
    assertEquals(false, empty.includeIos)
    assertTrue("empty selection stays Android-only (legacy)", empty.includeAndroid)
  }

  @Test fun `an empty iossim UDID does not enable the iOS leg`() {
    // A malformed `iossim:` with no UDID must not turn on the iOS leg (nothing to install to).
    val p = planReloadTargets(listOf(IOS_SERIAL_PREFIX))
    assertEquals(false, p.includeIos)
    assertTrue(p.iosUdids.isEmpty())
    // Documented fallback: a lone malformed iossim: (no real device/desktop) degrades to the legacy
    // Android auto-detect path rather than a no-op. Can't happen via the UI (it supplies real UDIDs); pinned
    // so the fallback stays intentional and doesn't silently flip to a confusing no-reload.
    assertTrue("malformed iossim: alone falls back to Android (legacy default)", p.includeAndroid)
  }

  @Test fun `the iOS push task is the fixed namespaced IosSimulatorArm64 task`() {
    // Must match the Gradle plugin's registered `hotswanReloadIosSimulatorArm64` and share the
    // `hotswanReload` prefix with the Desktop leg.
    assertEquals("hotswanReloadIosSimulatorArm64", IOS_HOT_RELOAD_TASK)
    assertTrue(IOS_HOT_RELOAD_TASK.startsWith("hotswanReload"))
    assertEquals("IosSimulatorArm64", IOS_SIMULATOR_RELOAD_TASK_SUFFIX)
    assertEquals("iossim:", IOS_SERIAL_PREFIX)
  }

  // ── resolveIosReloadTaskSuffix: detects an iOS-simulator target (various shapes), null otherwise. ──

  @Test fun `ios suffix - iosSimulatorArm64() maps to IosSimulatorArm64`() {
    assertEquals("IosSimulatorArm64", resolveIosReloadTaskSuffix("kotlin {\n  androidTarget()\n  iosSimulatorArm64()\n}"))
    assertEquals("IosSimulatorArm64", resolveIosReloadTaskSuffix("kotlin { iosSimulatorArm64 { binaries { } } }"))
  }

  @Test fun `ios suffix - iosX64()-only module resolves NO reload task`() {
    // The Gradle plugin registers reload tasks for `IOS_SIMULATOR_TARGET_NAMES = {iossimulatorarm64}`
    // only (the arm64-only runtime cannot serve an Intel simulator), so a `hotswanReloadIosX64` would be a
    // hard Gradle "task not found" on every reload. The IDE mirrors that wire: no task for an iosX64-only
    // module, and the leg is skipped with the honest [iosX64OnlySkipLine] instead.
    assertNull(resolveIosReloadTaskSuffix("kotlin { iosX64() }"))
    assertTrue(
      "an iosX64-only module must be classified for the honest skip line",
      declaresIosX64SimulatorOnly("kotlin { iosX64() }"),
    )
  }

  @Test fun `ios suffix - listOf(iosArm64, iosSimulatorArm64) forEach loop maps to IosSimulatorArm64`() {
    val script = """
      kotlin {
        listOf(iosArm64(), iosSimulatorArm64()).forEach { it.binaries.framework { baseName = "shared" } }
      }
    """.trimIndent()
    assertEquals("IosSimulatorArm64", resolveIosReloadTaskSuffix(script))
  }

  @Test fun `ios suffix - iosSimulatorArm64 resolves when both arm64 + x64 sims are declared`() {
    // Both declared → the plugin registers the arm64-sim leg (the only one it serves); the IDE emits it.
    assertEquals("IosSimulatorArm64", resolveIosReloadTaskSuffix("kotlin { iosX64(); iosSimulatorArm64() }"))
    // Not an x64-only module: no skip line for it.
    assertFalse(declaresIosX64SimulatorOnly("kotlin { iosX64(); iosSimulatorArm64() }"))
  }

  @Test fun `ios suffix - the ios shortcut (iosArm64 device + iosX64 sim) resolves NO reload task`() {
    // The `ios { }`/`ios()` shortcut creates iosArm64 (device) + iosX64 (simulator), neither of which the
    // Gradle plugin registers a reload task for (see the iosX64-only test above), so an emitted
    // `hotswanReloadIosX64` would always fail with "task not found". Such a module is skipped honestly.
    assertNull(resolveIosReloadTaskSuffix("kotlin { ios { } }"))
    assertNull(resolveIosReloadTaskSuffix("kotlin { ios() }"))
    assertTrue(declaresIosX64SimulatorOnly("kotlin { ios { } }"))
    assertTrue(declaresIosX64SimulatorOnly("kotlin { ios() }"))
  }

  @Test fun `iosX64-only classifier - no false positives`() {
    // Modules with no iOS simulator at all (or a commented-out one) are not "x64-only": they take the
    // generic "no iOS-simulator target detected" skip, not the arm64-support wording.
    assertFalse(declaresIosX64SimulatorOnly("kotlin { jvm(\"desktop\") }"))
    assertFalse(declaresIosX64SimulatorOnly("android { }\nkotlin { androidTarget() }"))
    assertFalse(declaresIosX64SimulatorOnly("kotlin { iosArm64() }")) // device-only: no simulator at all
    assertFalse(declaresIosX64SimulatorOnly("// iosX64()\nkotlin { jvm() }"))
    assertFalse(declaresIosX64SimulatorOnly("/* ios { } */\nkotlin { jvm() }"))
    assertFalse(declaresIosX64SimulatorOnly(""))
    // A lone `iosMain` source-set wiring is not a target declaration.
    assertFalse(declaresIosX64SimulatorOnly("kotlin {\n  jvm()\n  sourceSets {\n    val iosMain by getting { }\n  }\n}"))
  }

  @Test fun `iosX64-only skip line is one honest line naming the modules, the boundary and the remedy`() {
    val line = iosX64OnlySkipLine(listOf(":shared"))
    // One line (the tool window streams it as-is), the hotswan-ios family head, the module, and the truth:
    // only the arm64 simulator is served, so the leg was skipped, not a Gradle failure.
    assertFalse("must be a single line", line.contains('\n'))
    assertTrue(line.startsWith("hotswan-ios: "))
    assertTrue(line.contains(":shared"))
    // The wording must admit the verdict is a text scan: "declares only" would overclaim certainty the
    // scan does not have (a user-defined `ios()` helper can hide the arm64 target).
    assertTrue(line.contains("build script scan suggests only iosX64"))
    assertFalse("the old certainty claim must be gone", line.contains("declares only iosX64"))
    assertTrue(line.contains("instant/full reload supports the arm64 simulator"))
    assertTrue(line.contains("iosSimulatorArm64"))
    assertTrue(line.contains("skipped"))
    // It must not collide with the machine heads the IDE parses as outcomes.
    assertFalse(line.contains("hotswan-ios: delivered"))
    assertFalse(line.contains("hotswan-ios: reloaded"))
    assertFalse(line.contains("hotswan-ios: instant reload unavailable"))
  }

  // ── the x64-only optimistic probe: text scan suggests, Gradle decides. ──────────────

  /** The realistic false-positive shape: Kotlin 2.0 removed the real `ios()` preset, so `ios()` here
   *  is a user-defined helper that declares `iosSimulatorArm64()` in its own body, invisible to the
   *  text scan, which classifies the module x64-only even though `hotswanReloadIosSimulatorArm64` exists. */
  private val helperIosScript = """
    plugins { kotlin("multiplatform") }
    kotlin {
      androidTarget()
      ios()
    }
  """.trimIndent()

  @Test fun `a helper-ios KMP module is PROBED - the text scan alone must not hard-skip it`() {
    // The module is (mis)classified x64-only by the scan…
    assertTrue(declaresIosX64SimulatorOnly(helperIosScript))
    // …but it plausibly applies KMP, so the first reload attempts the arm64 task instead of skipping a
    // module whose task exists (and, for an iOS-only selection, hard-erroring with a false "declares only
    // iosX64" claim).
    assertTrue(plausiblyDeclaresKotlinMultiplatform(helperIosScript))
    assertEquals(
      IosX64OnlyLegAction.PROBE,
      iosX64OnlyLegAction(plausiblyKmp = true, sessionProbeResult = null),
    )
  }

  @Test fun `a session-proven probe answer always wins - positive EMITs, negative SKIPs honestly`() {
    // helper-ios() module succeeded once → every later reload emits without ceremony…
    assertEquals(IosX64OnlyLegAction.EMIT, iosX64OnlyLegAction(plausiblyKmp = true, sessionProbeResult = true))
    // …a true x64-only module failed once ("task not found") → every later reload skips with the
    // honest line instead of failing again (fails at most once per session).
    assertEquals(IosX64OnlyLegAction.SKIP, iosX64OnlyLegAction(plausiblyKmp = true, sessionProbeResult = false))
    // The memo also wins over a non-KMP classification (defensive: a proven task is a proven task).
    assertEquals(IosX64OnlyLegAction.EMIT, iosX64OnlyLegAction(plausiblyKmp = false, sessionProbeResult = true))
  }

  @Test fun `a non-KMP script with ios-looking text keeps the immediate honest skip - nothing to probe`() {
    // No KMP plugin ⇒ no KMP target helpers and no hotswanReload task family at all: probing would
    // fail the whole (multi-leg) invocation for nothing.
    assertEquals(IosX64OnlyLegAction.SKIP, iosX64OnlyLegAction(plausiblyKmp = false, sessionProbeResult = null))
    assertFalse(plausiblyDeclaresKotlinMultiplatform("android { }\nsomeDsl { ios { } }"))
  }

  @Test fun `plausiblyDeclaresKotlinMultiplatform recognises the three apply shapes and strips comments`() {
    assertTrue(plausiblyDeclaresKotlinMultiplatform("""plugins { kotlin("multiplatform") }"""))
    assertTrue(plausiblyDeclaresKotlinMultiplatform("""plugins { id("org.jetbrains.kotlin.multiplatform") }"""))
    assertTrue(plausiblyDeclaresKotlinMultiplatform("plugins { alias(libs.plugins.kotlinMultiplatform) }"))
    // The Compose Multiplatform alias alone is not the Kotlin MPP plugin.
    assertFalse(plausiblyDeclaresKotlinMultiplatform("plugins { alias(libs.plugins.composeMultiplatform) }"))
    // Commented-out applies never count (mirrors every other scan in this file).
    assertFalse(plausiblyDeclaresKotlinMultiplatform("""// plugins { kotlin("multiplatform") }"""))
    assertFalse(plausiblyDeclaresKotlinMultiplatform(""))
  }

  @Test fun `iosArm64TaskNotFoundInOutput matches Gradle's graph-build failure for the EXACT module task`() {
    // Real Gradle wording, full+fast variants: the authoritative negative the memo keys on.
    val full = "* What went wrong:\nCannot locate tasks that match ':shared:hotswanReloadIosSimulatorArm64' " +
      "as task 'hotswanReloadIosSimulatorArm64' not found in project ':shared'."
    val fast = "Cannot locate tasks that match ':shared:hotswanReloadIosSimulatorArm64Fast' as task " +
      "'hotswanReloadIosSimulatorArm64Fast' not found in project ':shared'."
    assertTrue(iosArm64TaskNotFoundInOutput(full, ":shared"))
    assertTrue(iosArm64TaskNotFoundInOutput(fast, ":shared"))
    // The bare capital-T shape (no `Cannot locate` head) also counts.
    assertTrue(
      iosArm64TaskNotFoundInOutput(
        "Task 'hotswanReloadIosSimulatorArm64' not found in project ':app:shared'.",
        ":app:shared",
      ),
    )
  }

  @Test fun `iosArm64TaskNotFoundInOutput never false-positives - wrong module, wrong task, or a mere execution failure`() {
    val sharedNotFound = "Cannot locate tasks that match ':shared:hotswanReloadIosSimulatorArm64Fast' " +
      "as task 'hotswanReloadIosSimulatorArm64Fast' not found in project ':shared'."
    // Another module's missing task must not cache a negative for this one (exact-path keying).
    assertFalse(iosArm64TaskNotFoundInOutput(sharedNotFound, ":app:shared"))
    // A different missing task (the Android hotReload family) is not the arm64 probe's answer.
    assertFalse(
      iosArm64TaskNotFoundInOutput("Task 'hotReloadDebug' not found in project ':shared'.", ":shared"),
    )
    // An execution failure of an existing task proves the task exists: never a negative.
    assertFalse(
      iosArm64TaskNotFoundInOutput(
        "Execution failed for task ':shared:hotswanReloadIosSimulatorArm64Fast'.",
        ":shared",
      ),
    )
    assertFalse(iosArm64TaskNotFoundInOutput("", ":shared"))
  }

  @Test fun `the probe attempt and confirmed-negative lines are single honest hotswan-ios lines`() {
    val attempt = iosArm64ProbeAttemptLine(":shared")
    assertFalse(attempt.contains('\n'))
    assertTrue(attempt.startsWith("hotswan-ios: "))
    assertTrue(attempt.contains(":shared"))
    // Honest about both halves: the textual suggestion and the reason it is overridden.
    assertTrue(attempt.contains("build script scan suggests only iosX64"))
    assertTrue(attempt.contains("hotswanReloadIosSimulatorArm64"))

    val negative = iosArm64ProbeNegativeLine(":shared")
    assertFalse(negative.contains('\n'))
    assertTrue(negative.startsWith("hotswan-ios: "))
    assertTrue(negative.contains(":shared"))
    // The negative is Gradle's verdict, not the scan's, and it names the remedy + the session scope.
    assertTrue(negative.contains("Gradle confirmed"))
    assertTrue(negative.contains("hotswanReloadIosSimulatorArm64"))
    assertTrue(negative.contains("session"))
    assertTrue(negative.contains("iosSimulatorArm64()"))
    // Neither may collide with the machine heads the IDE parses as outcomes.
    for (line in listOf(attempt, negative)) {
      assertFalse(line.contains("hotswan-ios: delivered"))
      assertFalse(line.contains("hotswan-ios: reloaded"))
      assertFalse(line.contains("hotswan-ios: instant reload unavailable"))
    }
  }

  @Test fun `ios suffix - a jvm-only or android-only or device-only script returns null`() {
    assertNull("jvm-only must not resolve an iOS task", resolveIosReloadTaskSuffix("kotlin { jvm(\"desktop\") }"))
    assertNull("android-only must not resolve an iOS task", resolveIosReloadTaskSuffix("android { }\nkotlin { androidTarget() }"))
    // Device-only iosArm64() does not run on the simulator (prefer simulator over device).
    assertNull("device-only iosArm64 must return null", resolveIosReloadTaskSuffix("kotlin { iosArm64() }"))
    assertNull(resolveIosReloadTaskSuffix(""))
  }

  @Test fun `ios suffix - a COMMENTED-OUT iOS target must NOT match`() {
    assertNull(resolveIosReloadTaskSuffix("// iosSimulatorArm64()\nkotlin { androidTarget() }"))
    assertNull(resolveIosReloadTaskSuffix("/* iosX64() */\nkotlin { jvm() }"))
    // A commented-out target above an active one resolves to the active one.
    assertEquals(
      "IosSimulatorArm64",
      resolveIosReloadTaskSuffix("// iosX64()\nkotlin { androidTarget(); iosSimulatorArm64() }"),
    )
  }

  @Test fun `ios suffix - a lone iosMain source set reference must NOT be mistaken for a target`() {
    // `val iosMain by getting { }` is a source-set wiring, not a target declaration: it must return null.
    val script = "kotlin {\n  jvm()\n  sourceSets {\n    val iosMain by getting { }\n  }\n}"
    assertNull(resolveIosReloadTaskSuffix(script))
  }

  // ── firstBootedIosUdid: the iOS connection-liveness probe behind the tool-window "WATCHING vs READY,
  //    Please run your app" indicator (isAppRunningOnDevice's iOS leg, the mirror of the Desktop leg's
  //    isDesktopServerReachable). A selected simulator that is still booted is the "app is up" signal. ──

  @Test fun `firstBootedIosUdid - a selected simulator that is still booted is reported connected`() {
    // Sim booted + selected → the indicator must flip to WATCHING (non-null here).
    val udid = "5B26CAF3-1E3A-4E2A-8F9A-0A1B2C3D4E5F"
    assertEquals(udid, firstBootedIosUdid(selectedUdids = listOf(udid), bootedUdids = listOf(udid)))
  }

  @Test fun `firstBootedIosUdid - a selected simulator that is NOT booted is null (stays not-connected)`() {
    // Sim was shut down after selection → correctly not "running", so the indicator won't lie.
    assertNull(firstBootedIosUdid(selectedUdids = listOf("UDID-SEL"), bootedUdids = listOf("UDID-OTHER")))
  }

  @Test fun `firstBootedIosUdid - nothing booted yields null even with a selection`() {
    assertNull(firstBootedIosUdid(selectedUdids = listOf("UDID-A", "UDID-B"), bootedUdids = emptyList()))
  }

  @Test fun `firstBootedIosUdid - an empty selection yields null`() {
    assertNull(firstBootedIosUdid(selectedUdids = emptyList(), bootedUdids = listOf("UDID-A")))
  }

  @Test fun `firstBootedIosUdid - returns the first SELECTED udid that is booted`() {
    // Selection order drives the result; the first booted match wins (here the 2nd selected is the booted one).
    val result = firstBootedIosUdid(
      selectedUdids = listOf("UDID-DOWN", "UDID-UP", "UDID-ALSO-UP"),
      bootedUdids = listOf("UDID-UP", "UDID-ALSO-UP"),
    )
    assertEquals("UDID-UP", result)
  }

  // ── effectiveReloadSelection: drop a stale (disconnected) Android serial before planning so it can't add
  //    an Android leg that only fails (ConnectException to a dead adb-forward) and masks a live iOS leg. ──

  @Test fun `effectiveReloadSelection - iossim + disconnected android drops android, keeps iOS`() {
    // An old emulator serial persisted in the selection alongside a booted simulator, and `adb devices`
    // is empty (no android connected). The android serial must be dropped so the reload plans iOS-only;
    // otherwise `:app:androidApp:hotReloadDebug` runs, fails Connection-refused, and the iOS leg never
    // gets to push.
    val sel = listOf("emulator-5554", "${IOS_SERIAL_PREFIX}UDID-1")
    val eff = effectiveReloadSelection(sel, connectedAndroidSerials = emptyList())
    assertEquals(listOf("${IOS_SERIAL_PREFIX}UDID-1"), eff)
    val p = planReloadTargets(eff)
    assertEquals("stale android must NOT add the android leg", false, p.includeAndroid)
    assertTrue("the live simulator leg still runs", p.includeIos)
    assertEquals(listOf("UDID-1"), p.iosUdids)
  }

  @Test fun `effectiveReloadSelection - a CONNECTED android alongside iossim is kept (both legs still run)`() {
    val sel = listOf("emulator-5554", "${IOS_SERIAL_PREFIX}UDID-1")
    val eff = effectiveReloadSelection(sel, connectedAndroidSerials = listOf("emulator-5554"))
    assertEquals(sel, eff)
    val p = planReloadTargets(eff)
    assertTrue("a live android device still runs the android leg", p.includeAndroid)
    assertTrue(p.includeIos)
  }

  @Test fun `effectiveReloadSelection - pure disconnected-android selection is kept (legacy actionable error)`() {
    // If dropping would empty the selection, keep the original so the Android fallback still surfaces its
    // "connect a device / run your app" error instead of silently reloading nothing.
    val sel = listOf("emulator-5554")
    val eff = effectiveReloadSelection(sel, connectedAndroidSerials = emptyList())
    assertEquals(sel, eff)
    assertTrue(planReloadTargets(eff).includeAndroid)
  }

  @Test fun `effectiveReloadSelection - desktop pseudo-device is always kept regardless of adb`() {
    val sel = listOf(DESKTOP_DEVICE_SERIAL, "R5CT-GONE")
    val eff = effectiveReloadSelection(sel, connectedAndroidSerials = emptyList())
    assertEquals("desktop kept, dead android dropped", listOf(DESKTOP_DEVICE_SERIAL), eff)
    val p = planReloadTargets(eff)
    assertTrue(p.includeDesktop)
    assertEquals(false, p.includeAndroid)
  }

  @Test fun `effectiveReloadSelection - an empty selection stays empty (Android auto-detect legacy path)`() {
    // Nothing selected → nothing to filter → empty → planReloadTargets keeps the legacy Android default.
    assertEquals(emptyList<String>(), effectiveReloadSelection(emptyList(), emptyList()))
  }

  @Test fun `effectiveReloadSelection - matches connected serials whitespace-insensitively`() {
    val eff = effectiveReloadSelection(listOf("  emulator-5554 "), connectedAndroidSerials = listOf("emulator-5554"))
    assertEquals("a connected (trimmed-equal) android serial survives", listOf("  emulator-5554 "), eff)
  }
  // ── The convention-plugin blind spot ─────────────────────────────────────────────────────────────
  //
  // A module's `build.gradle.kts` can be two lines of `plugins { }` while `iosSimulatorArm64()` lives in
  // `build-logic/`. A scan that reads only the module script sees nothing and drops the module's iOS leg
  // on every save: the simulator keeps showing pre-edit UI while the log says the edit landed on
  // Android. Silent stale, which is the worst class this project has.

  @Test fun `a convention-plugin module whose own script declares nothing is PROBED, not dropped`() {
    // The whole build script. There is nothing here for any text scan to find.
    val conventionOnly = """
      plugins {
        id("example.convention.kmp.multiplatform.compose")
      }
    """.trimIndent()
    assertNull(resolveIosReloadTaskSuffix(conventionOnly))
    assertFalse(declaresIosX64SimulatorOnly(conventionOnly))
    // …and the existing KMP heuristic cannot rescue it either: the KMP plugin is applied by the
    // convention plugin, so no `kotlin("multiplatform")` appears in this file. That is exactly why a
    // second signal was needed rather than a wider regex.
    assertFalse(plausiblyDeclaresKotlinMultiplatform(conventionOnly))

    assertTrue(
      iosTargetMayBeHiddenInConventionPlugins(
        moduleHasCommonMainSourceSet = true,
        conventionSourcesDeclareIosSimulatorTarget = true,
      ),
    )
    assertEquals(
      IosX64OnlyLegAction.PROBE,
      iosX64OnlyLegAction(plausiblyKmp = true, sessionProbeResult = null),
    )
  }

  @Test fun `a project with no iOS-declaring convention sources is left exactly as it was`() {
    // The guard on the probe itself. A probe that misses turns a good Android reload into a failed one,
    // so the new path must stay shut for every project that does not have this problem: being wrong
    // here costs a save, which is worse than the silent skip it replaces.
    assertFalse(
      iosTargetMayBeHiddenInConventionPlugins(
        moduleHasCommonMainSourceSet = true,
        conventionSourcesDeclareIosSimulatorTarget = false,
      ),
    )
  }

  @Test fun `an Android-only module is never probed even in a project full of iOS convention plugins`() {
    // `src/commonMain` is the whole test for "could this module be multiplatform". An Android module
    // has `src/main`, so a repo whose other modules are KMP never drags it into a probe.
    assertFalse(
      iosTargetMayBeHiddenInConventionPlugins(
        moduleHasCommonMainSourceSet = false,
        conventionSourcesDeclareIosSimulatorTarget = true,
      ),
    )
  }

  @Test fun `the convention probe still fails at most once - Gradle's negative is cached`() {
    // Same session memo as the ios()-helper probe: one "task not found", then honest skips.
    assertEquals(
      IosX64OnlyLegAction.SKIP,
      iosX64OnlyLegAction(plausiblyKmp = true, sessionProbeResult = false),
    )
  }

  @Test fun `the convention-probe log line names the evidence and the cost of a wrong guess`() {
    val line = iosConventionPluginProbeAttemptLine(":app:ui-components")
    assertTrue(line.contains(":app:ui-components"))
    // Both halves of the evidence, so the reader can tell this apart from the ios()-helper probe…
    assertTrue(line.contains("commonMain"))
    assertTrue(line.contains("iosSimulatorArm64"))
    // …and what it costs if the guess is wrong.
    assertTrue(line.contains("skipped for the rest of the session"))
  }

  @Test fun `a convention source file declaring the target is recognised by the same predicate`() {
    // The scan reuses resolveIosReloadTaskSuffix, so a convention plugin's Kotlin source is read on
    // the same terms as a build script, including comment stripping.
    val conventionSource = """
      internal fun Project.configureKotlinMultiplatform(extension: KotlinMultiplatformExtension) =
        extension.apply {
          androidTarget()
          iosArm64()
          iosSimulatorArm64()
        }
    """.trimIndent()
    assertNotNull(resolveIosReloadTaskSuffix(conventionSource))
    // A commented-out declaration is not a declaration.
    assertNull(resolveIosReloadTaskSuffix("// iosSimulatorArm64()"))
  }


  // ── The desktop half of the convention-plugin blind spot ─────────────────────────────────────────
  //
  // The same root cause as the iOS case above, on the other leg: a module whose whole build script is a
  // `plugins { }` block, with `jvm("desktop")` in `build-logic/`. A null resolver result drops the
  // module's desktop leg on every save, so the desktop app never receives a reload while Android and
  // iOS do.

  @Test fun `a module whose jvm target comes from a convention plugin resolves nothing on its own`() {
    val conventionOnly = """
      plugins {
        id("example.convention.kmp.multiplatform.compose")
      }
    """.trimIndent()
    assertNull(
      "the module's own script cannot answer — which is the whole problem",
      resolveDesktopReloadTaskSuffix(conventionOnly),
    )
  }

  @Test fun `the convention source names the target, and the NAME is what the task needs`() {
    // Reading a yes/no would not be enough here: the Gradle plugin registers
    // `hotswanReload<TargetNameCap>Main`, so `jvm("desktop")` must become `DesktopMain`. A hardcoded
    // `JvmMain` would name a task Gradle cannot find, which fails the whole invocation.
    val conventionSource = """
      internal fun Project.configureKotlinMultiplatform(extension: KotlinMultiplatformExtension) =
        extension.apply {
          androidTarget()
          jvm("desktop") { }
          iosSimulatorArm64()
        }
    """.trimIndent()
    assertEquals("DesktopMain", kmpJvmTargetReloadTaskSuffix(conventionSource))
  }

  @Test fun `a plain jvm() target still resolves to the default name`() {
    assertEquals("JvmMain", kmpJvmTargetReloadTaskSuffix("kotlin { jvm() }"))
  }

  @Test fun `a convention file must NOT answer with the module-script plain-JVM fallback`() {
    // The guard on the convention read. `resolveDesktopReloadTaskSuffix` ends in a `kotlin("jvm")` +
    // HotSwan fallback that returns `Main`. That is right for a module's own script and wrong for a shared
    // build-logic file: answering `Main` for a module whose target is `jvm("desktop")` invents a task
    // Gradle cannot find. A convention file may only answer what it can actually answer.
    val jvmConvention = """
      plugins { kotlin("jvm") }
      apply(plugin = "com.github.skydoves.compose.hotswan.compiler")
    """.trimIndent()
    assertNull("no KMP jvm(…) target ⇒ no answer from a convention file", kmpJvmTargetReloadTaskSuffix(jvmConvention))
    // …while the same text read as a module script still resolves through that fallback, unchanged.
    assertEquals("Main", resolveDesktopReloadTaskSuffix(jvmConvention))
  }

  @Test fun `a commented-out jvm target is not a target`() {
    assertNull(kmpJvmTargetReloadTaskSuffix("""// jvm("legacyDesktop")"""))
  }

}

/**
 * **The IDE knows the device; Gradle must be told.**
 *
 * The Gradle `hotReload<Variant>` task spawns `adb forward` / `adb shell run-as`, and with more than
 * one device attached an unqualified `adb` exits 1 with `adb: more than one device/emulator`: the
 * forward never happens and the push dies on a `ConnectException` whose remedy names two things
 * that are already true.
 *
 * [gradleAndroidSerialOrNull] is the pure decision that puts `ANDROID_SERIAL` on the Gradle process.
 * Its contract has two halves and both matter:
 *  - name the device whenever the answer is unambiguous, and
 *  - return `null` (leaving the environment exactly as it was) whenever it would be a guess.
 *    Quietly picking the first serial can target the wrong device (for example an
 *    `INSTALL_FAILED_VERSION_DOWNGRADE` on a phone beside the intended emulator).
 */
class GradleAndroidSerialTest {

  @Test fun `the one selected device is named`() {
    assertEquals(
      "PHONE000001",
      gradleAndroidSerialOrNull(listOf("PHONE000001"), listOf("emulator-5554", "PHONE000001")),
    )
  }

  @Test fun `nothing selected and exactly one device online is unambiguous`() {
    assertEquals("emulator-5554", gradleAndroidSerialOrNull(emptyList(), listOf("emulator-5554")))
  }

  /** Two devices, no choice made: refuse, do not pick the first. */
  @Test fun `nothing selected and two devices online refuses to guess`() {
    assertNull(gradleAndroidSerialOrNull(emptyList(), listOf("emulator-5554", "PHONE000001")))
  }

  @Test fun `two real devices selected refuses (naming one mis-routes the other leg)`() {
    val both = listOf("emulator-5554", "PHONE000001")
    assertNull(gradleAndroidSerialOrNull(both, both))
  }

  @Test fun `no device online yields null rather than an invented serial`() {
    assertNull(gradleAndroidSerialOrNull(listOf("PHONE000001"), emptyList()))
    assertNull(gradleAndroidSerialOrNull(emptyList(), emptyList()))
  }

  /** A selected serial that has since gone offline must not be exported: adb would just fail. */
  @Test fun `a stale selection falls back to the single online device`() {
    assertEquals(
      "emulator-5554",
      gradleAndroidSerialOrNull(listOf("PHONE000001"), listOf("emulator-5554")),
    )
  }

  /** The desktop pseudo-device is not an adb serial and must never become one. */
  @Test fun `the desktop pseudo-device is never exported`() {
    assertNull(gradleAndroidSerialOrNull(listOf(DESKTOP_DEVICE_SERIAL), listOf(DESKTOP_DEVICE_SERIAL)))
    assertEquals(
      "emulator-5554",
      gradleAndroidSerialOrNull(listOf(DESKTOP_DEVICE_SERIAL, "emulator-5554"), listOf("emulator-5554")),
    )
  }

  @Test fun `blank and whitespace-padded serials are normalised, not exported raw`() {
    assertNull(gradleAndroidSerialOrNull(listOf("", "   "), listOf("", "   ")))
    assertEquals(
      "emulator-5554",
      gradleAndroidSerialOrNull(listOf(" emulator-5554 "), listOf("emulator-5554")),
    )
  }

  @Test fun `a duplicated selection is still one device, not an ambiguity`() {
    assertEquals(
      "emulator-5554",
      gradleAndroidSerialOrNull(listOf("emulator-5554", "emulator-5554"), listOf("emulator-5554")),
    )
  }

}
