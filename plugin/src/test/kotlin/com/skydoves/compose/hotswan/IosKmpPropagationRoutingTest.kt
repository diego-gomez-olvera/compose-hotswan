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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * **A pure-iOS Compose Multiplatform project must not be told to apply a plugin it already applies.**
 *
 * Recognising plugin propagation only through [anyAppModuleAppliesPluginIn], which decides "app module"
 * via [isApplicationModuleDir] (a `com.android.application` detector and nothing else), misses the
 * flagship shape (`:composeApp` = KMP + `binaries.framework` + the plugin, `:shared` = a clean Compose
 * library): saving a `:shared` composable would resolve to `null`, and the caller would print its "no
 * hot-reload-enabled Gradle module, apply the plugin" message, instructing the user to perform the step
 * they had already performed.
 *
 * [anyIosEntryModuleAppliesPluginIn] reuses the detector the plugin already owns for the FULL leg's link
 * target ([resolveIosEntryModulesIn] / `IOS_ENTRY_SIGNATURES`) rather than adding a third module
 * classifier.
 *
 * **Both directions are pinned here, because the risk of widening a gate is entirely in the negative
 * direction.** The predicate is *an entry module that applies the plugin*, never *an entry module
 * exists*, so a Compose Multiplatform project that has not applied HotSwan anywhere still returns `null`
 * and still gets the honest "not enabled" message. Four separate negative cases below hold that line: no
 * plugin anywhere, an entry that does not apply it, an applier that owns no entry, and an Android
 * project with no plugin.
 */
class IosKmpPropagationRoutingTest {

  @get:Rule
  val tmp = TemporaryFolder()

  @Before fun resetMemos() {
    // The three project-scan memos are global and TTL'd; a temp tree per test makes the key unique, but
    // the computation counter is shared, and the cost test below reads it.
    iosEntryPropagationMemo.clear()
    appModuleDirMemo.clear()
    conventionAgpIdsMemo.clear()
  }

  private fun write(rel: String, content: String): File {
    val f = File(tmp.root, rel)
    f.parentFile.mkdirs()
    f.writeText(content)
    return f
  }

  /** A KMP module declaring the arm64 simulator target and a `binaries.framework`: the iOS app shape. */
  private fun kmpIosScript(appliesHotSwan: Boolean, framework: Boolean = true) = """
    plugins {
      alias(libs.plugins.kotlinMultiplatform)
      alias(libs.plugins.composeMultiplatform)
      ${if (appliesHotSwan) "alias(libs.plugins.hotswan.compiler)" else ""}
    }
    kotlin {
      iosSimulatorArm64()
      ${if (framework) "listOf(iosSimulatorArm64()).forEach { it.binaries.framework { baseName = \"App\" } }" else ""}
    }
  """.trimIndent()

  /** The Compose-MP iOS entry: exactly what the compiler plugin rewrites into the reload container. */
  private val entrySource = """
    import androidx.compose.ui.window.ComposeUIViewController
    fun MainViewController() = ComposeUIViewController { App() }
  """.trimIndent()

  /**
   * The flagship shape. `:composeApp` owns the iOS entry and applies the plugin (the documented 1-line
   * apply); `:shared` is a clean Compose library that relies on propagation. No Android module exists.
   */
  private fun pureIosKmpProject(entryApplies: Boolean = true) {
    write("settings.gradle.kts", "include(\":composeApp\")\ninclude(\":shared\")")
    write("composeApp/build.gradle.kts", kmpIosScript(appliesHotSwan = entryApplies))
    write("composeApp/src/iosMain/kotlin/MainViewController.kt", entrySource)
    write("shared/build.gradle.kts", kmpIosScript(appliesHotSwan = false, framework = false))
    write("shared/src/commonMain/kotlin/Ui.kt", "@Composable fun Greeting() {}")
  }

  // ══════════════════ 1. the defect ══════════════════

  @Test fun `a clean shared module in a pure-iOS KMP project is hot-reload-enabled`() {
    pureIosKmpProject()
    val edited = File(tmp.root, "shared/src/commonMain/kotlin/Ui.kt")
    // preferOwningModule=true is how the iOS (and Desktop) leg resolves: `hotswanReloadIosSimulatorArm64`
    // lives on the module that declares the target. The FULL leg's entry-module redirect happens later,
    // in `decideIosFullLegRouting`; this call must simply stop answering "no such module".
    assertEquals(
      "a `:shared` composable save must route to `:shared`, not to null — null is what produced " +
        "\"apply the plugin on the app module\" for a user who had applied it on the app module",
      ":shared",
      resolveHotReloadModuleGradlePath(tmp.root, edited.absolutePath, preferOwningModule = true),
    )
  }

  @Test fun `the ANDROID-shaped resolution of the same file stays null — an iOS fact cannot answer it`() {
    pureIosKmpProject()
    val edited = File(tmp.root, "shared/src/commonMain/kotlin/Ui.kt")
    // `preferOwningModule = false` asks the Android question ("which module's `hotReload<Variant>`
    // aggregates this file's changed cross-module facade?"), and that task is an AGP concept. A project
    // with no application module has none, so `null` is the true answer and the widening must not reach
    // here. This is not caution: `planReloadTargets` computes
    // `includeAndroid = anyAndroid || !(desktop || includeIos)`, so the default empty device selection
    // means Android, and in exactly that state `includeIos` is false: the iOS leg does not run at all
    // while the Android leg would be handed `:shared:hotReloadDebug`, a task that cannot exist.
    // Gradle-side propagation reaching `:shared` does not give it an Android variant task either.
    assertNull(resolveHotReloadModuleGradlePath(tmp.root, edited.absolutePath))
  }

  @Test fun `HYBRID — an Android app module keeps its redirect even when an iOS entry also applies`() {
    // Both propagation sources present. The Android-shaped resolution is decided by the Android fact
    // alone, and the iOS-shaped one by the file's own module.
    write("settings.gradle.kts", "include(\":androidApp\")\ninclude(\":composeApp\")\ninclude(\":shared\")")
    write("androidApp/build.gradle.kts", """
      plugins {
        id("com.android.application")
        alias(libs.plugins.hotswan.compiler)
      }
    """.trimIndent())
    write("composeApp/build.gradle.kts", kmpIosScript(appliesHotSwan = true))
    write("composeApp/src/iosMain/kotlin/Main.kt", entrySource)
    write("shared/build.gradle.kts", kmpIosScript(appliesHotSwan = false, framework = false))
    val edited = write("shared/src/commonMain/kotlin/Ui.kt", "@Composable fun G() {}")
    assertEquals(
      "the Android leg still redirects a library edit to the app module, unchanged by iOS propagation",
      ":androidApp",
      resolveHotReloadModuleGradlePath(tmp.root, edited.absolutePath),
    )
    assertEquals(
      ":shared",
      resolveHotReloadModuleGradlePath(tmp.root, edited.absolutePath, preferOwningModule = true),
    )
  }

  @Test fun `the entry module's own file still resolves — zero regression, it applies the plugin itself`() {
    pureIosKmpProject()
    val edited = File(tmp.root, "composeApp/src/iosMain/kotlin/MainViewController.kt")
    assertEquals(
      ":composeApp",
      resolveHotReloadModuleGradlePath(tmp.root, edited.absolutePath, preferOwningModule = true),
    )
  }

  @Test fun `a NESTED entry module propagates too — the nested composeApp tree`() {
    write("settings.gradle.kts", "include(\":app:composeApp\")\ninclude(\":core:ui\")")
    write("app/composeApp/build.gradle.kts", kmpIosScript(appliesHotSwan = true))
    write("app/composeApp/src/iosMain/kotlin/Main.kt", entrySource)
    write("core/ui/build.gradle.kts", kmpIosScript(appliesHotSwan = false, framework = false))
    val edited = write("core/ui/src/commonMain/kotlin/Button.kt", "@Composable fun B() {}")
    assertEquals(
      ":core:ui",
      resolveHotReloadModuleGradlePath(tmp.root, edited.absolutePath, preferOwningModule = true),
    )
  }

  // ══════════════════ 2. the honest "not enabled" message must still fire when it is true ══════════════════

  @Test fun `NEGATIVE — the same project with NO plugin anywhere still resolves to null`() {
    pureIosKmpProject(entryApplies = false)
    val edited = File(tmp.root, "shared/src/commonMain/kotlin/Ui.kt")
    assertNull(
      "owning an iOS entry is not consent — a project that never applied HotSwan must still be told " +
        "so, and that message is only reachable through null",
      resolveHotReloadModuleGradlePath(tmp.root, edited.absolutePath, preferOwningModule = true),
    )
    assertNull(resolveHotReloadModuleGradlePath(tmp.root, edited.absolutePath))
  }

  @Test fun `NEGATIVE — a module that applies the plugin but owns NO entry does not propagate`() {
    // `:libA` declares an iOS target and applies the plugin, but has no `ComposeUIViewController`: it is
    // not the module that owns the app, so Gradle-side propagation does not fire from it and the IDE
    // must not pretend it did for the unrelated `:libB`.
    write("settings.gradle.kts", "include(\":libA\")\ninclude(\":libB\")")
    write("libA/build.gradle.kts", kmpIosScript(appliesHotSwan = true, framework = false))
    write("libA/src/commonMain/kotlin/A.kt", "fun a() {}")
    write("libB/build.gradle.kts", kmpIosScript(appliesHotSwan = false, framework = false))
    val edited = write("libB/src/commonMain/kotlin/B.kt", "@Composable fun B() {}")
    assertNull(resolveHotReloadModuleGradlePath(tmp.root, edited.absolutePath, preferOwningModule = true))
  }

  @Test fun `NEGATIVE — an entry module with NO iOS-simulator target cannot carry propagation`() {
    // A desktop/JVM-only module that happens to mention the entry factory is not an iOS app; the same
    // [resolveIosReloadTaskSuffix] filter that routes the leg gates this, so it stays honest.
    write("settings.gradle.kts", "include(\":desktopApp\")\ninclude(\":shared\")")
    write("desktopApp/build.gradle.kts", "plugins { alias(libs.plugins.hotswan.compiler) }\nkotlin { jvm() }")
    write("desktopApp/src/commonMain/kotlin/Main.kt", entrySource)
    write("shared/build.gradle.kts", kmpIosScript(appliesHotSwan = false, framework = false))
    val edited = write("shared/src/commonMain/kotlin/Ui.kt", "@Composable fun G() {}")
    assertNull(resolveHotReloadModuleGradlePath(tmp.root, edited.absolutePath, preferOwningModule = true))
  }

  @Test fun `NEGATIVE — an Android project with no plugin anywhere is untouched`() {
    write("settings.gradle.kts", "include(\":app\")\ninclude(\":core:ui\")")
    write("app/build.gradle.kts", "plugins { id(\"com.android.application\") }")
    write("core/ui/build.gradle.kts", "plugins { id(\"com.android.library\") }")
    val edited = write("core/ui/src/main/kotlin/A.kt", "val a = 1")
    assertNull(resolveHotReloadModuleGradlePath(tmp.root, edited.absolutePath))
  }

  // ══════════════════ 3. the detector itself ══════════════════

  @Test fun `anyIosEntryModuleAppliesPluginIn answers both directions`() {
    pureIosKmpProject()
    assertTrue(anyIosEntryModuleAppliesPluginIn(tmp.root))
  }

  @Test fun `anyIosEntryModuleAppliesPluginIn is false when the entry module does not apply`() {
    pureIosKmpProject(entryApplies = false)
    assertFalse(anyIosEntryModuleAppliesPluginIn(tmp.root))
  }

  @Test fun `NEGATIVE — merely IMPORTING the entry factory is not owning an entry`() {
    // `IOS_ENTRY_SIGNATURES` requires a call shape (`\b` + `[({]`), not a mention. Without that, an
    // import line, a KDoc, or a string literal would make any module "own the iOS app", and the same
    // list also decides the FULL leg's link target, so a loosening here silently widens that too.
    write("settings.gradle.kts", "include(\":composeApp\")\ninclude(\":shared\")")
    write("composeApp/build.gradle.kts", kmpIosScript(appliesHotSwan = true))
    write(
      "composeApp/src/iosMain/kotlin/Helper.kt",
      "import androidx.compose.ui.window.ComposeUIViewController\n" +
        "/** See ComposeUIViewController for the real entry. */\nfun helper() = Unit",
    )
    write("shared/build.gradle.kts", kmpIosScript(appliesHotSwan = false, framework = false))
    val edited = write("shared/src/commonMain/kotlin/Ui.kt", "@Composable fun G() {}")
    assertTrue("an import/KDoc mention must not register an entry", resolveIosEntryModulesIn(tmp.root).isEmpty())
    assertNull(resolveHotReloadModuleGradlePath(tmp.root, edited.absolutePath, preferOwningModule = true))
  }

  @Test fun `an entry declared in appleMain counts — not only iosMain`() {
    // `IOS_ENTRY_SOURCE_SETS` lists eight source sets. Every other fixture here uses `iosMain`, so a
    // shrink of that list to `iosMain` alone would have gone unnoticed while breaking real projects.
    write("settings.gradle.kts", "include(\":composeApp\")\ninclude(\":shared\")")
    write("composeApp/build.gradle.kts", kmpIosScript(appliesHotSwan = true))
    write("composeApp/src/appleMain/kotlin/Main.kt", entrySource)
    write("shared/build.gradle.kts", kmpIosScript(appliesHotSwan = false, framework = false))
    val edited = write("shared/src/commonMain/kotlin/Ui.kt", "@Composable fun G() {}")
    assertEquals(listOf(":composeApp"), resolveIosEntryModulesIn(tmp.root).map { it.gradlePath })
    assertEquals(
      ":shared",
      resolveHotReloadModuleGradlePath(tmp.root, edited.absolutePath, preferOwningModule = true),
    )
  }

  @Test fun `resolveIosEntryModulesIn reports whether the entry module applies the plugin`() {
    pureIosKmpProject()
    val entries = resolveIosEntryModulesIn(tmp.root)
    assertEquals(listOf(":composeApp"), entries.map { it.gradlePath })
    assertTrue(
      "the entry scan already reads the build script for its target suffix; the propagation fact is " +
        "read from that same text, which is what makes this a REUSE and not a third detector",
      entries.single().ownScriptAppliesHotSwan,
    )
  }

  // ══════════════════ 4. the cost claim ══════════════════

  @Test fun `an Android project that already routes correctly never pays for the iOS source scan`() {
    // The iOS scan reads source files, and this function runs several times per save per changed file.
    // It is behind `by lazy` after both cheap gates, so it is reached only on the input that would
    // otherwise return null. If this ever goes red, the per-keystroke routing path grew a source walk.
    write("settings.gradle.kts", "include(\":app\")\ninclude(\":core:ui\")")
    write("app/build.gradle.kts", """
      plugins {
        id("com.android.application")
        alias(libs.plugins.hotswan.compiler)
      }
    """.trimIndent())
    write("core/ui/build.gradle.kts", "plugins { id(\"com.android.library\") }")
    val edited = write("core/ui/src/main/kotlin/A.kt", "val a = 1")
    repeat(7) { resolveHotReloadModuleGradlePath(tmp.root, edited.absolutePath) }
    assertEquals(
      "7 routing calls on an app-propagated project must trigger 0 iOS entry scans",
      0,
      iosEntryPropagationMemo.computations,
    )
  }

  @Test fun `repeat routing of a pure-iOS project pays for at most one iOS entry scan`() {
    pureIosKmpProject()
    val edited = File(tmp.root, "shared/src/commonMain/kotlin/Ui.kt")
    repeat(7) { resolveHotReloadModuleGradlePath(tmp.root, edited.absolutePath, preferOwningModule = true) }
    assertEquals("7 routing calls, 1 entry scan", 1, iosEntryPropagationMemo.computations)
  }

  @Test fun `a legacy per-module opt-in never pays for the iOS source scan either`() {
    // The second cheap gate. `&&` order is load-bearing: a module whose own script applies the plugin is
    // answered by `buildFileAppliesHotSwan` before the source-reading scan is ever forced.
    write("settings.gradle.kts", "include(\":designsystem\")")
    write("designsystem/build.gradle.kts", kmpIosScript(appliesHotSwan = true, framework = false))
    val edited = write("designsystem/src/commonMain/kotlin/A.kt", "@Composable fun A() {}")
    repeat(7) { resolveHotReloadModuleGradlePath(tmp.root, edited.absolutePath, preferOwningModule = true) }
    assertEquals(":designsystem", resolveHotReloadModuleGradlePath(tmp.root, edited.absolutePath, true))
    assertEquals("the own-apply gate answers first", 0, iosEntryPropagationMemo.computations)
  }

  @Test fun `the ANDROID-shaped resolution never forces the iOS source scan`() {
    // The `preferOwningModule` gate is also a cost gate: the Android-shaped question can never be
    // answered by an iOS fact, so it must not pay to ask one.
    pureIosKmpProject()
    val edited = File(tmp.root, "shared/src/commonMain/kotlin/Ui.kt")
    repeat(7) { resolveHotReloadModuleGradlePath(tmp.root, edited.absolutePath) }
    assertEquals(0, iosEntryPropagationMemo.computations)
  }

  @Test fun `a project that applied HotSwan NOWHERE reads no source files at all`() {
    // The expensive negative: with no entry anywhere, `moduleDeclaresIosEntry` has nothing to
    // short-circuit on and would read every `.kt` file under eight source sets including `commonMain`,
    // on the EDT, since `HotReloadAction.actionPerformed` resolves the module before it schedules its
    // background task, and again every `PROJECT_SCAN_MEMO_TTL_MS`. The `moduleScriptFilter` passed to
    // `resolveIosEntryModulesIn` skips the probe for every module that does not apply the plugin, so
    // this, the most common way to reach the scan, costs zero source reads.
    pureIosKmpProject(entryApplies = false)
    write("composeApp/src/commonMain/kotlin/Big1.kt", "fun a() {}")
    write("shared/src/commonMain/kotlin/Big2.kt", "fun b() {}")
    val probed = mutableListOf<String>()
    val entries = resolveIosEntryModulesIn(tmp.root) { script ->
      probed += script
      scriptAppliesHotSwan(script)
    }
    assertTrue("no module applies the plugin, so no entry may be reported", entries.isEmpty())
    assertTrue("both iOS-target modules must still be REACHED by the cheap filter", probed.size >= 2)
    assertFalse(anyIosEntryModuleAppliesPluginIn(tmp.root))
  }

  @Test fun `the routing helper actually PASSES the cost valve, and fails closed`() {
    // The test above proves the valve works when it is supplied; it cannot prove production supplies
    // it, because with and without the filter the boolean is identical (only the cost differs, and a
    // unit test cannot observe a file read). Both facts are therefore pinned the way this repo pins what
    // a test cannot reach: a source scan. The closing anchor is code, not a KDoc line:
    // `pluginSourceSlice` strips comments line-wise, so anchoring on a KDoc would never match and the
    // test would fail for the wrong reason.
    val body = pluginSourceSlice(
      "internal fun anyIosEntryModuleAppliesPluginIn(baseDir: File): Boolean =",
      "private fun moduleDeclaresIosEntry(",
    )
    assertTrue(
      "`anyIosEntryModuleAppliesPluginIn` must pass `moduleScriptFilter` — without it the source probe " +
        "runs for every iOS-target module of a project that applied HotSwan nowhere, which is the most " +
        "common way to reach this function and the case with nothing to short-circuit on.\n$body",
      Regex("""moduleScriptFilter\s*=""").containsMatchIn(body),
    )
    assertTrue(
      "…and the scan must FAIL CLOSED. `getOrDefault(true)` would make any scan failure claim " +
        "propagation for every module of every project, so a user who applied HotSwan nowhere would be " +
        "routed at a non-existent task instead of being told the truth.\n$body",
      body.contains("getOrDefault(false)") && !body.contains("getOrDefault(true)"),
    )
  }

  /** Comment-stripped slice of `HotReloadService.kt` between two anchors (idiom: `ReloadVerdictWiringTest`). */
  private fun pluginSourceSlice(from: String, to: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (prefix in listOf("src/main/kotlin", "plugin/src/main/kotlin")) {
        File(dir, "$prefix/com/skydoves/compose/hotswan/HotReloadService.kt").takeIf { it.isFile }?.let { f ->
          val src = f.readText().lines()
            .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
            .joinToString("\n") { it.substringBefore("//") }
          val start = src.indexOf(from)
          assertTrue("anchor not found: $from", start >= 0)
          val end = src.indexOf(to, start + from.length)
          assertTrue("closing anchor not found: $to", end > start)
          return src.substring(start, end)
        }
      }
      dir = dir.parentFile
    }
    error("HotReloadService.kt not found from user.dir=${System.getProperty("user.dir")}")
  }

  // ══════════════════ 5. the memo's own contract ══════════════════

  @Test fun `the iOS propagation memo EXPIRES — adding the apply line must not need an IDE restart`() {
    // The KDoc promises TTL rather than session-lifetime caching precisely so a user who adds the apply
    // line while the IDE is open is believed. Pinning only "at most one scan per window" would let a
    // session-forever memo break that promise silently.
    pureIosKmpProject()
    val t0 = 1_000_000L
    assertTrue(iosEntryPropagationMemo.get(tmp.root, nowMs = t0) { true })
    iosEntryPropagationMemo.get(tmp.root, nowMs = t0 + PROJECT_SCAN_MEMO_TTL_MS - 1) { true }
    assertEquals("inside the TTL the memo answers without recomputing", 1, iosEntryPropagationMemo.computations)
    iosEntryPropagationMemo.get(tmp.root, nowMs = t0 + PROJECT_SCAN_MEMO_TTL_MS + 1) { true }
    assertEquals("past the TTL it must recompute", 2, iosEntryPropagationMemo.computations)
  }

  @Test fun `two open projects never share one propagation answer`() {
    // Keyed by absolute path. A memo keyed by anything coarser (the parent dir, a single global slot)
    // would let a HotSwan-enabled project vouch for an unrelated one open in another window.
    val enabled = File(tmp.root, "enabled").apply { mkdirs() }
    val bare = File(tmp.root, "bare").apply { mkdirs() }
    for ((root, applies) in listOf(enabled to true, bare to false)) {
      File(root, "settings.gradle.kts").writeText("include(\":composeApp\")")
      File(root, "composeApp").mkdirs()
      File(root, "composeApp/build.gradle.kts").writeText(kmpIosScript(appliesHotSwan = applies))
      File(root, "composeApp/src/iosMain/kotlin").mkdirs()
      File(root, "composeApp/src/iosMain/kotlin/Main.kt").writeText(entrySource)
    }
    assertTrue(anyIosEntryModuleAppliesPluginIn(enabled))
    assertFalse(
      "the enabled sibling must not vouch for this one",
      anyIosEntryModuleAppliesPluginIn(bare),
    )
  }
}
