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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The IDE side of adapter-exclusion diagnosability. Pins that the phase-1 pre-gate reads the compiler
 * plugin's `op-stream-adapter-exclusions.json` sidecar and names the offending composable plus its stable
 * reason code, instead of the opaque "changed file(s) contain no socket-reloadable composable".
 *
 * Two invariants matter more than the wording:
 *  1. the sidecar is purely diagnostic: it may never flip [IosPhase1PreGateDecision.skipPhase1];
 *  2. the load-bearing `op-stream-adapter-subjects.json` parse path is unaffected, and a build with no
 *     exclusion sidecar behaves exactly as if the feature did not exist.
 */
class IosPhase1PreGateExclusionsTest {

  private val scheduleKey =
    "com.example.app.screens.ScheduleScreen(kotlin.Function1,kotlin.Function0)"
  private val dividerKey = "com.example.app.screens.StarfieldDivider()"

  /** The real sidecar shape the compiler plugin writes (`AdapterSubjectsManifestWriter.renderExclusions`). */
  private val exclusionsJson = """
    {
      "schemaVersion": 1,
      "adapterRuntimeAvailable": true,
      "mode": "blanket",
      "candidates": 93,
      "adapted": 45,
      "count": 2,
      "reasonHistogram": {
        "BODY_HAS_ADAPTER_RUNTIME": 28,
        "NON_UNIT_RETURN": 11
      },
      "excluded": [
        {
          "key": "$scheduleKey",
          "fqName": "com.example.app.screens.ScheduleScreen",
          "reason": "BODY_HAS_ADAPTER_RUNTIME",
          "detail": "its lowered body calls composableLambda",
          "sourceFile": "/x/ScheduleScreen.kt"
        },
        {
          "key": "com.example.app.screens.ScheduleList(kotlin.collections.List)",
          "fqName": "com.example.app.screens.ScheduleList",
          "reason": "DEFAULT_NO_EXEC_BRANCH",
          "detail": "has ${'$'}default but no isolable executed branch",
          "sourceFile": "/x/ScheduleScreen.kt"
        }
      ]
    }
  """.trimIndent()

  private val scheduleFileText = """
    package com.example.app.screens

    @Composable fun ScheduleScreen(onSession: (String) -> Unit, onBack: () -> Unit) { }
    @Composable fun ScheduleList(items: List<String>) { }
  """.trimIndent()

  private fun manifest(vararg coveredKeys: String): String =
    """{"reloadableDecls": [""" +
      coveredKeys.joinToString(",") { """{"key": "$it", "fp": "aa11", "covered": true}""" } + "]}"

  private fun subjects(vararg keys: String): String =
    keys.joinToString(",\n", prefix = "[\n", postfix = "\n]") { "  \"$it\"" }

  private val seededBaseline = "# fp v1\n$dividerKey\taa11\n"

  // ── 1. Parsing ───────────────────────────────────────────────────────────────────────────────────────

  @Test fun `exclusions parse from the sidecar`() {
    val parsed = parseAdapterExclusions(exclusionsJson)
    assertEquals(2, parsed.size)
    assertEquals("com.example.app.screens.ScheduleScreen", parsed[0].fqName)
    assertEquals("BODY_HAS_ADAPTER_RUNTIME", parsed[0].reason)
    assertEquals(scheduleKey, parsed[0].key)
    assertEquals("DEFAULT_NO_EXEC_BRANCH", parsed[1].reason)
  }

  @Test fun `absent or malformed exclusions parse to nothing and never throw`() {
    assertEquals(emptyList<AdapterExclusion>(), parseAdapterExclusions(null))
    assertEquals(emptyList<AdapterExclusion>(), parseAdapterExclusions(""))
    assertEquals(emptyList<AdapterExclusion>(), parseAdapterExclusions("{ not json"))
    assertEquals(emptyList<AdapterExclusion>(), parseAdapterExclusions("""{"schemaVersion": 1}"""))
  }

  @Test fun `a null key entry still yields its reason`() {
    val json = """{"excluded": [{"key": null, "fqName": "a.B", "reason": "NO_FQ_NAME", "detail": "d"}]}"""
    val parsed = parseAdapterExclusions(json)
    assertEquals(1, parsed.size)
    assertEquals(null, parsed[0].key)
    assertEquals("NO_FQ_NAME", parsed[0].reason)
  }

  @Test fun `histogram is most-blocking-first`() {
    val ex = listOf(
      AdapterExclusion(null, "a.A", "SMALL"),
      AdapterExclusion(null, "a.B", "BIG"),
      AdapterExclusion(null, "a.C", "BIG"),
    )
    assertEquals("BIG×2, SMALL×1", exclusionHistogram(ex))
    assertEquals("", exclusionHistogram(emptyList()))
  }

  @Test fun `reasons are matched to the file that declares them`() {
    val reasons = exclusionReasonsFor(scheduleFileText, parseAdapterExclusions(exclusionsJson))
    assertEquals(
      listOf("ScheduleScreen: BODY_HAS_ADAPTER_RUNTIME", "ScheduleList: DEFAULT_NO_EXEC_BRANCH"),
      reasons,
    )
    val unrelated = "package com.other\n@Composable fun Thing() {}"
    assertTrue(exclusionReasonsFor(unrelated, parseAdapterExclusions(exclusionsJson)).isEmpty())
  }

  @Test fun `a mere TYPE mention is not reported as a declaration`() {
    // A bare `\bName\b` scan would report "Map: COMPOSABLE_DEFAULT_GROUP" for a screen file purely
    // because it mentions the `Map<…>` type. Only `fun Name(` counts.
    val json = """
      {"excluded": [
        {"key": null, "fqName": "com.example.app.screens.Map", "reason": "COMPOSABLE_DEFAULT_GROUP",
         "detail": "d", "sourceFile": "/x/MapScreen.kt"}
      ]}
    """.trimIndent()
    val usesMapAsAType = """
      package com.example.app.screens
      @Composable fun Grid(dayInfoMap: Map<String, Int>) { }
    """.trimIndent()
    assertTrue(exclusionReasonsFor(usesMapAsAType, parseAdapterExclusions(json)).isEmpty())
    val declaresMap = "package com.example.app.screens\n@Composable fun Map(x: Int) { }"
    assertEquals(
      listOf("Map: COMPOSABLE_DEFAULT_GROUP"),
      exclusionReasonsFor(declaresMap, parseAdapterExclusions(json)),
    )
  }

  @Test fun `generic and receiver declarations still match`() {
    val json = """
      {"excluded": [
        {"key": null, "fqName": "p.Chip", "reason": "RECEIVER_CAPTURE", "detail": "d", "sourceFile": null},
        {"key": null, "fqName": "p.Boxed", "reason": "ARITY_UNSUPPORTED", "detail": "d", "sourceFile": null}
      ]}
    """.trimIndent()
    val text = """
      package p
      @Composable fun RowScope.Chip(t: String) { }
      @Composable fun <T> Boxed(v: T) { }
    """.trimIndent()
    assertEquals(
      listOf("Chip: RECEIVER_CAPTURE", "Boxed: ARITY_UNSUPPORTED"),
      exclusionReasonsFor(text, parseAdapterExclusions(json)),
    )
  }

  // ── 2. The decision string says why ──────────────────────────────────────────────────────────────────

  @Test fun `an edit to an excluded composable names it and its reason code`() {
    val decision = iosPhase1PreGateForModule(
      manifestJson = manifest(dividerKey),
      subjectsJson = subjects(dividerKey),
      baselineText = seededBaseline,
      changedKtFileTexts = listOf(scheduleFileText),
      exclusionsJson = exclusionsJson,
    )
    assertTrue(decision.skipPhase1)
    assertTrue(
      "the reason must name the composable + its code, got: ${decision.reason}",
      decision.reason.contains("ScheduleScreen: BODY_HAS_ADAPTER_RUNTIME"),
    )
    assertTrue(decision.reason.contains("ScheduleList: DEFAULT_NO_EXEC_BRANCH"))
  }

  @Test fun `an empty reloadable set reports the module-wide top reasons`() {
    val decision = iosPhase1PreGateForModule(
      manifestJson = manifest(dividerKey),
      subjectsJson = "[]",
      baselineText = seededBaseline,
      changedKtFileTexts = listOf(scheduleFileText),
      exclusionsJson = exclusionsJson,
    )
    assertTrue(decision.skipPhase1)
    assertTrue(decision.reason, decision.reason.contains("top reasons:"))
    assertTrue(decision.reason, decision.reason.contains("BODY_HAS_ADAPTER_RUNTIME"))
  }

  // ── 3. The sidecar is diagnostic only + backward compatible ──────────────────────────────────────────

  @Test fun `the exclusion sidecar never changes the decision`() {
    fun decide(exclusions: String?) = iosPhase1PreGateForModule(
      manifestJson = manifest(dividerKey, scheduleKey),
      subjectsJson = subjects(dividerKey, scheduleKey),
      baselineText = seededBaseline,
      changedKtFileTexts = listOf(scheduleFileText),
      exclusionsJson = exclusions,
    )
    // A file that may declare a reloadable key keeps phase 1, with or without the sidecar.
    assertFalse(decide(null).skipPhase1)
    assertFalse(decide(exclusionsJson).skipPhase1)
    assertEquals(decide(null).skipPhase1, decide(exclusionsJson).skipPhase1)
  }

  @Test fun `an old build with no exclusion sidecar behaves exactly as before`() {
    val withOut = iosPhase1PreGateForModule(
      manifestJson = manifest(dividerKey),
      subjectsJson = subjects(dividerKey),
      baselineText = seededBaseline,
      changedKtFileTexts = listOf(scheduleFileText),
    )
    assertTrue(withOut.skipPhase1)
    assertEquals(
      "changed file(s) contain no instant-reloadable composable — this edit needs a full reload",
      withOut.reason,
    )
  }

  @Test fun `parseAdapterSubjectKeys is untouched by the new sidecar`() {
    // The subjects manifest stays a bare array: the whole reason exclusions live in a sibling file.
    assertEquals(setOf(dividerKey, scheduleKey), parseAdapterSubjectKeys(subjects(dividerKey, scheduleKey)))
    // Feeding it the exclusion sidecar by mistake must not be mistaken for a rich subject set: it would
    // scrape field names, which is exactly why the two files are kept separate.
    assertFalse(parseAdapterSubjectKeys(exclusionsJson).contains(dividerKey))
  }

  // ── 4. A compiler-contract break must reach the IDE in prose, not as a bare code ─────────────────────

  /**
   * The adapter explains `COMPOSER_HOLDER_UNRECOGNIZED` at length, as a `STRONG_WARNING`, i.e. a `w:`
   * line, and [HotReloadService] passes `-q` on both reload invocations (one discarding output outright).
   * So none of that prose survives into an IDE-driven reload and the user is left with a bare code for a
   * total blackout. This asserts the pre-gate carries the explanation itself.
   */
  @Test fun `a composer-contract break is explained, not just coded`() {
    val brokenJson = exclusionsJson.replace("BODY_HAS_ADAPTER_RUNTIME", "COMPOSER_HOLDER_UNRECOGNIZED")
    val decision = iosPhase1PreGateForModule(
      manifestJson = manifest(),
      subjectsJson = subjects(),
      baselineText = seededBaseline,
      changedKtFileTexts = listOf(scheduleFileText),
      exclusionsJson = brokenJson,
    )
    assertTrue(decision.skipPhase1)
    assertTrue(
      "a contract break must say what it means, not just name the code: ${decision.reason}",
      "contract break" in decision.reason && "compiler-codegen" in decision.reason,
    )
    // The count is load-bearing: "1 of them" vs "28 of them" is the difference between one odd
    // composable and the whole module being dark.
    assertTrue("must state how many: ${decision.reason}", "1 of them" in decision.reason)
  }

  /** Negative control: every other reason keeps the terse histogram, so the prose cannot be noise. */
  @Test fun `an ordinary exclusion reason gets no contract-break prose`() {
    val decision = iosPhase1PreGateForModule(
      manifestJson = manifest(),
      subjectsJson = subjects(),
      baselineText = seededBaseline,
      changedKtFileTexts = listOf(scheduleFileText),
      exclusionsJson = exclusionsJson,
    )
    assertTrue(decision.skipPhase1)
    assertFalse("contract break" in decision.reason)
    assertTrue("BODY_HAS_ADAPTER_RUNTIME" in decision.reason)
  }
}
