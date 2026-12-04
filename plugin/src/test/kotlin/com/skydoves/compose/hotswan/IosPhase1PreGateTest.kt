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

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Pins the iOS phase-1 pre-gate ([iosPhase1PreGateForModule] and friends): the pure decision that
 * lets the IDE skip the provably doomed link-free fast leg and go straight to the full warm restart
 * (one Gradle invocation instead of two). Soundness bar: a SKIP must only fire when the device-side
 * `fastReloadGate` would refuse the fast path anyway; a KEEP must reproduce the two-phase flow. A
 * wrong SKIP costs speed, never correctness.
 */
class IosPhase1PreGateTest {

  @get:Rule
  val tmp = TemporaryFolder()

  // ── Fixtures mirroring real sidecar shapes ──

  private val demoKey = "com.example.app.hotswandemo.HotSwanDemoScreen(kotlin.String)"
  private val otherKey = "com.example.app.screens.AboutEvent(kotlin.Function0)"

  private fun manifest(vararg coveredKeys: String, uncovered: List<String> = emptyList()): String {
    val decls = coveredKeys.map { """{"key": "$it", "fp": "aa11", "covered": true}""" } +
      uncovered.map { """{"key": "$it", "fp": "bb22", "covered": false}""" }
    return """{"composables": [{"funKey": 7, "ops": [1, 2]}], "reloadableDecls": [${decls.joinToString(",\n")}]}"""
  }

  private fun subjects(vararg keys: String): String =
    keys.joinToString(",\n", prefix = "[\n", postfix = "\n]") { "  \"$it\"" }

  private val seededBaseline = "# HotSwan v2 #59 emitted-class fingerprint v1\n$demoKey\taa11\n$otherKey\tbb22\n"

  private val demoFileText = """
    package com.example.app.hotswandemo

    @Composable
    fun HotSwanDemoScreen(label: String) { Text(label) }
  """.trimIndent()

  private val otherScreenText = """
    package com.example.app.screens

    @Composable
    fun AboutEvent(onBack: () -> Unit) { Text("about") }
  """.trimIndent()

  // ── 1. Sidecar parsing ──

  @Test fun `covered keys parse from the manifest reloadableDecls (order-insensitive fields)`() {
    val json = manifest(demoKey, uncovered = listOf(otherKey))
    assertEquals(setOf(demoKey), parseCoveredReloadableKeys(json))
  }

  @Test fun `absent or malformed manifest parses to no covered keys (safe SKIP direction)`() {
    assertEquals(emptySet<String>(), parseCoveredReloadableKeys(null))
    assertEquals(emptySet<String>(), parseCoveredReloadableKeys(""))
    assertEquals(emptySet<String>(), parseCoveredReloadableKeys("{ not json"))
    assertEquals(emptySet<String>(), parseCoveredReloadableKeys("""{"composables": []}"""))
  }

  @Test fun `adapter subjects parse from the sidecar array`() {
    assertEquals(setOf(demoKey, otherKey), parseAdapterSubjectKeys(subjects(demoKey, otherKey)))
    assertEquals(emptySet<String>(), parseAdapterSubjectKeys(null))
  }

  @Test fun `baseline entry detection requires a real key-tab-fp row, not just the header`() {
    assertTrue(baselineHasEntries(seededBaseline))
    assertFalse(baselineHasEntries(null))
    assertFalse(baselineHasEntries(""))
    assertFalse(baselineHasEntries("# HotSwan v2 #59 emitted-class fingerprint v1\n"))
  }

  // ── 2. Spatial file↔key correlation ──

  @Test fun `the declaring file matches its covered key (package plus simple name)`() {
    assertTrue(fileMayDeclareReloadableKey(demoFileText, setOf(demoKey)))
  }

  @Test fun `a file in an unrelated package does not match (skippable edit)`() {
    assertFalse(fileMayDeclareReloadableKey(otherScreenText, setOf(demoKey)))
  }

  @Test fun `a same-package caller keeps the fast path (loose in the KEEP direction only)`() {
    val caller = """
      package com.example.app.hotswandemo

      @Composable fun Host() { HotSwanDemoScreen("hi") }
    """.trimIndent()
    assertTrue(fileMayDeclareReloadableKey(caller, setOf(demoKey)))
  }

  @Test fun `a package-less file falls back to the simple-name check`() {
    assertTrue(fileMayDeclareReloadableKey("fun HotSwanDemoScreen() {}", setOf(demoKey)))
    assertFalse(fileMayDeclareReloadableKey("fun Unrelated() {}", setOf(demoKey)))
  }

  // ── 3. The pure per-module decision ──

  @Test fun `no covered-and-eligible key at all skips phase 1 (the common real-world state)`() {
    val d = iosPhase1PreGateForModule(
      manifestJson = manifest(uncovered = listOf(otherKey)), // covered set empty
      subjectsJson = subjects(demoKey, otherKey),
      baselineText = seededBaseline,
      changedKtFileTexts = listOf(otherScreenText),
    )
    assertTrue(d.skipPhase1)
  }

  @Test fun `covered but NOT adapter-eligible still skips (the B1a silent-stale seam)`() {
    val d = iosPhase1PreGateForModule(
      manifestJson = manifest(demoKey),
      subjectsJson = subjects(otherKey), // demoKey covered but not adapted
      baselineText = seededBaseline,
      changedKtFileTexts = listOf(demoFileText),
    )
    assertTrue(d.skipPhase1)
  }

  @Test fun `missing baseline skips phase 1 (first reload always seeds via warm-restart)`() {
    val d = iosPhase1PreGateForModule(
      manifestJson = manifest(demoKey),
      subjectsJson = subjects(demoKey),
      baselineText = null,
      changedKtFileTexts = listOf(demoFileText),
    )
    assertTrue(d.skipPhase1)
  }

  @Test fun `an edit to a file outside the covered set skips phase 1`() {
    val d = iosPhase1PreGateForModule(
      manifestJson = manifest(demoKey),
      subjectsJson = subjects(demoKey),
      baselineText = seededBaseline,
      changedKtFileTexts = listOf(otherScreenText),
    )
    assertTrue(d.skipPhase1)
  }

  @Test fun `an edit to the covered composable's own file KEEPS the fast path (zero regression)`() {
    val d = iosPhase1PreGateForModule(
      manifestJson = manifest(demoKey),
      subjectsJson = subjects(demoKey),
      baselineText = seededBaseline,
      changedKtFileTexts = listOf(demoFileText),
    )
    assertFalse("the working socket fast path must never be degraded", d.skipPhase1)
  }

  @Test fun `a mixed edit (covered file plus uncovered file) skips (the gate would refuse anyway)`() {
    val d = iosPhase1PreGateForModule(
      manifestJson = manifest(demoKey),
      subjectsJson = subjects(demoKey),
      baselineText = seededBaseline,
      changedKtFileTexts = listOf(demoFileText, otherScreenText),
    )
    assertTrue(d.skipPhase1)
  }

  @Test fun `a changed non-Kotlin file forces the warm-restart (resources cannot ride the socket)`() {
    val d = iosPhase1PreGateForModule(
      manifestJson = manifest(demoKey),
      subjectsJson = subjects(demoKey),
      baselineText = seededBaseline,
      changedKtFileTexts = emptyList(),
      changedNonKtFileCount = 1,
    )
    assertTrue(d.skipPhase1)
  }

  @Test fun `no changed-file evidence KEEPS today's two-phase flow (conservative default)`() {
    val d = iosPhase1PreGateForModule(
      manifestJson = manifest(demoKey),
      subjectsJson = subjects(demoKey),
      baselineText = seededBaseline,
      changedKtFileTexts = emptyList(),
    )
    assertFalse(d.skipPhase1)
  }

  // ── The reload-delta tier: an adapter subject's file keeps phase 1 while a delta can land ──

  private val dyncacheImage = "0x14310098@libinterpreter-runtime-ios:interpreter-runtime-compose-cache.dylib"

  @Test fun `the delta tier is ready only while the dynamic cache answers`() {
    assertTrue(iosDeltaTierReady(dyncacheImage))
    assertFalse("a warm restart answers from the framework it delivered", iosDeltaTierReady("0x1f@hotswanreloadab12cd3"))
    assertFalse("a static build answers from the app's own binary", iosDeltaTierReady("0x7f8e04@ExampleApp.debug.dylib"))
    assertFalse("no evidence", iosDeltaTierReady(null))
    assertFalse("no evidence", iosDeltaTierReady(""))
    assertFalse("a token with no image half", iosDeltaTierReady("0x7f8e04"))
  }

  @Test fun `an uncovered subject's edit keeps phase 1 for the delta, and skips as before without it`() {
    fun decide(ready: Boolean) = iosPhase1PreGateForModule(
      manifestJson = manifest(demoKey, uncovered = listOf(otherKey)),
      subjectsJson = subjects(demoKey, otherKey),
      baselineText = seededBaseline,
      changedKtFileTexts = listOf(otherScreenText),
      deltaReady = { ready },
    )
    val kept = decide(ready = true)
    assertFalse(kept.reason, kept.skipPhase1)
    assertTrue(kept.viaDeltaTier)
    val skipped = decide(ready = false)
    assertTrue("without the delta tier the INSTANT-only rule stands", skipped.skipPhase1)
    assertFalse(skipped.viaDeltaTier)
  }

  @Test fun `with no covered key at all, an adapter subject's edit still keeps phase 1 for the delta`() {
    val d = iosPhase1PreGateForModule(
      manifestJson = manifest(uncovered = listOf(otherKey)),
      subjectsJson = subjects(otherKey),
      baselineText = seededBaseline,
      changedKtFileTexts = listOf(otherScreenText),
      deltaReady = { true },
    )
    assertFalse(d.reason, d.skipPhase1)
    assertTrue(d.viaDeltaTier)
  }

  @Test fun `the device is asked only when the INSTANT rule would skip and a delta could carry the edit`() {
    var asked = 0
    val instantKeeps = iosPhase1PreGateForModule(
      manifestJson = manifest(demoKey),
      subjectsJson = subjects(demoKey),
      baselineText = seededBaseline,
      changedKtFileTexts = listOf(demoFileText),
      deltaReady = { asked++; true },
    )
    assertFalse(instantKeeps.skipPhase1)
    assertFalse("an INSTANT keep is not a delta keep", instantKeeps.viaDeltaTier)
    assertEquals("an INSTANT keep never asks the device", 0, asked)

    val noSubject = iosPhase1PreGateForModule(
      manifestJson = manifest(demoKey),
      subjectsJson = subjects(demoKey), // otherKey is not adapter-eligible, so no delta can carry its file
      baselineText = seededBaseline,
      changedKtFileTexts = listOf(otherScreenText),
      deltaReady = { asked++; true },
    )
    assertTrue("a file with no adapter subject still skips", noSubject.skipPhase1)
    assertEquals("…and never asks the device", 0, asked)
  }

  @Test fun `a missing baseline and a non-Kotlin change still skip when a delta could land`() {
    val noBaseline = iosPhase1PreGateForModule(
      manifestJson = manifest(uncovered = listOf(otherKey)),
      subjectsJson = subjects(otherKey),
      baselineText = null,
      changedKtFileTexts = listOf(otherScreenText),
      deltaReady = { true },
    )
    assertTrue("a delta diffs against the baseline too", noBaseline.skipPhase1)
    val resource = iosPhase1PreGateForModule(
      manifestJson = manifest(uncovered = listOf(otherKey)),
      subjectsJson = subjects(otherKey),
      baselineText = seededBaseline,
      changedKtFileTexts = listOf(otherScreenText),
      changedNonKtFileCount = 1,
      deltaReady = { true },
    )
    assertTrue("a resource cannot ride a delta", resource.skipPhase1)
  }

  // ── 4. The directory-tree shell ([evaluateIosPhase1PreGate]) ──

  private fun writeIosModule(root: File, name: String): File {
    val module = File(root, name).apply { mkdirs() }
    File(module, "build.gradle.kts").writeText(
      """
      kotlin {
          iosSimulatorArm64()
      }
      """.trimIndent(),
    )
    return module
  }

  @Test fun `tree shell skips for an uncovered edit in a real iOS module layout`() {
    val root = tmp.newFolder("proj")
    val module = writeIosModule(root, "shared")
    File(module, "build/generated/hotswan-v2").apply { mkdirs() }.let { gen ->
      File(gen, "op-stream-manifest.json").writeText(manifest(demoKey))
      File(gen, "op-stream-adapter-subjects.json").writeText(subjects(demoKey))
      File(gen, "op-stream-baseline.json").writeText(seededBaseline)
    }
    val edited = File(module, "src/commonMain/kotlin/Screen.kt").apply {
      parentFile.mkdirs()
      writeText(otherScreenText)
    }
    val d = evaluateIosPhase1PreGate(root, listOf(edited.absolutePath))
    assertTrue(d.skipPhase1)
    assertTrue("reason names the module", d.reason.startsWith("shared:"))
  }

  @Test fun `tree shell keeps for an edit to the covered composable's file`() {
    val root = tmp.newFolder("proj2")
    val module = writeIosModule(root, "shared")
    File(module, "build/generated/hotswan-v2").apply { mkdirs() }.let { gen ->
      File(gen, "op-stream-manifest.json").writeText(manifest(demoKey))
      File(gen, "op-stream-adapter-subjects.json").writeText(subjects(demoKey))
      File(gen, "op-stream-baseline.json").writeText(seededBaseline)
    }
    val edited = File(module, "src/iosMain/kotlin/HotSwanDemo.kt").apply {
      parentFile.mkdirs()
      writeText(demoFileText)
    }
    assertFalse(evaluateIosPhase1PreGate(root, listOf(edited.absolutePath)).skipPhase1)
  }

  @Test fun `tree shell keeps when the changed file's module has no iOS target (not this leg)`() {
    val root = tmp.newFolder("proj3")
    val module = File(root, "androidApp").apply { mkdirs() }
    File(module, "build.gradle.kts").writeText("plugins { id(\"com.android.application\") }")
    val edited = File(module, "src/main/kotlin/Main.kt").apply {
      parentFile.mkdirs()
      writeText("fun main() {}")
    }
    assertFalse(evaluateIosPhase1PreGate(root, listOf(edited.absolutePath)).skipPhase1)
  }

  @Test fun `tree shell keeps an uncovered edit for the delta, asking the device once, and skips when latched`() {
    val root = tmp.newFolder("projA1")
    val module = writeIosModule(root, "shared")
    File(module, "build/generated/hotswan-v2").apply { mkdirs() }.let { gen ->
      File(gen, "op-stream-manifest.json").writeText(manifest(demoKey, uncovered = listOf(otherKey)))
      File(gen, "op-stream-adapter-subjects.json").writeText(subjects(demoKey, otherKey))
      File(gen, "op-stream-baseline.json").writeText(seededBaseline)
    }
    val edited = File(module, "src/commonMain/kotlin/Screen.kt").apply {
      parentFile.mkdirs()
      writeText(otherScreenText)
    }
    var asked = 0
    val kept = evaluateIosPhase1PreGate(root, listOf(edited.absolutePath), liveImage = { asked++; dyncacheImage })
    assertFalse(kept.reason, kept.skipPhase1)
    assertTrue(kept.viaDeltaTier)
    assertEquals(1, asked)
    val latched = evaluateIosPhase1PreGate(root, listOf(edited.absolutePath), liveImage = { "0x1f@hotswanreloadab12cd3" })
    assertTrue("a warm-restarted process refuses every delta", latched.skipPhase1)
    assertTrue(
      "with no image provider (the kill switch) the INSTANT-only rule stands",
      evaluateIosPhase1PreGate(root, listOf(edited.absolutePath)).skipPhase1,
    )
  }

  @Test fun `tree shell keeps on an empty change set (callers without file tracking)`() {
    assertFalse(evaluateIosPhase1PreGate(tmp.newFolder("proj4"), emptyList()).skipPhase1)
  }

  @Test fun `tree shell skips when the iOS module has no sidecars yet (first-ever reload)`() {
    val root = tmp.newFolder("proj5")
    val module = writeIosModule(root, "shared")
    val edited = File(module, "src/commonMain/kotlin/Screen.kt").apply {
      parentFile.mkdirs()
      writeText(otherScreenText)
    }
    assertTrue(evaluateIosPhase1PreGate(root, listOf(edited.absolutePath)).skipPhase1)
  }
}
