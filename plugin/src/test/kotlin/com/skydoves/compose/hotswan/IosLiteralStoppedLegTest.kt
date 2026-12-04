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
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * An iOS literal save into an app whose composition has stopped: a `LaunchedEffect` that threw, which the crash
 * backstop contained, still shuts the recomposer down. The app takes the patch and nothing reads it. The leg must
 * fail rather than stand green with a verdict that blames an off-screen or unwrapped literal, so the save takes the
 * full reload, which restarts the composition.
 */
class IosLiteralStoppedLegTest {

  private val stoppedHealth =
    """{"containedCount":1,"lastContainedAt":1758800000000,"lastContainedKey":"IllegalStateException",""" +
      """"reloadGeneration":4,"runningRecomposers":0}"""
  private val runningHealth = """{"containedCount":0,"reloadGeneration":4}"""

  private fun confirm(body: String) = literalPatchEvidence(body, expectedGeneration = 7)
  private val nothingRead = confirm("""{"generation":7,"settled":true,"literalKeysPatched":2,"literalKeysObserved":0}""")

  @Test fun `nothing read and no recomposer running fails the leg, and the app is still said to have taken the push`() {
    val leg = iosLiteralStoppedLeg(patched = 2, confirm = nothingRead) { stoppedHealth }
    assertNotNull("a stopped composition must fail the leg", leg)
    leg!!
    assertFalse("the leg must fail, so the save falls back to the full reload", leg.result.ok)
    assertEquals(2, leg.result.reloadedCount)
    assertTrue("the app's 0x10 said ok; the MCP renders a false as a refused push", leg.pushAccepted)
    assertEquals(LiteralPatchOutcome.COMPOSITION_STOPPED, leg.confirm?.outcome)
    assertEquals("the measurement itself is kept", 0, leg.confirm?.keysObserved)
    assertEquals(ConfirmAttribution.THIS_RELOAD, leg.confirm?.attribution)
    assertTrue(leg.result.message, leg.result.message.contains("composition has stopped after it contained IllegalStateException"))
    assertTrue("a stopped composition is NOT on screen: ${leg.verdict}", literalPatchVerdictIsWarning(leg.verdict))
    assertFalse("off screen is the wrong cause here: ${leg.verdict}", leg.verdict.contains("off-screen"))
  }

  @Test fun `on the simulator's own replies the stopped app's leg fails and the healthy app's stands`() {
    // Simulator replies verbatim: the same 3-key patch, the IDE's frames, after a delta whose `LaunchedEffect`
    // throws (contained) and after one that only suspends.
    val stopped = iosLiteralStoppedLeg(
      patched = 3,
      confirm = literalPatchEvidence("""{"generation":1,"settled":true,"literalKeysPatched":3,"literalKeysObserved":0}""", 1),
    ) {
      """{"containedCount":1,"lastContainedAt":1790353429415,"lastContainedKey":"IllegalStateException",""" +
        """"reloadGeneration":7,"containsThisEpoch":1,"containBudget":32,""" +
        """"imageId":"0x127b0060@libinterpreter-runtime-ios:interpreter-runtime-compose-cache.dylib","runningRecomposers":0}"""
    }
    assertEquals(false, stopped?.result?.ok)
    assertEquals("iOS: the app's composition has stopped after it contained IllegalStateException", stopped?.result?.message)

    var asked = 0
    val healthy = iosLiteralStoppedLeg(
      patched = 3,
      confirm = literalPatchEvidence("""{"generation":1,"settled":true,"literalKeysPatched":3,"literalKeysObserved":3}""", 1),
    ) {
      asked++
      """{"containedCount":0,"reloadGeneration":7,"imageId":"0x10e70098@libinterpreter-runtime-ios:interpreter-runtime-compose-cache.dylib"}"""
    }
    assertNull("a read patch stands", healthy)
    assertEquals(0, asked)
  }

  @Test fun `a patch that was read, threw, or went unmeasured never asks the app for its health`() {
    val shapes = listOf(
      confirm("""{"generation":7,"settled":true,"literalKeysPatched":2,"literalKeysObserved":2}"""),
      confirm("""{"generation":7,"settled":true,"literalKeysPatched":2,"literalKeysObserved":1}"""),
      confirm("""{"generation":7,"settled":true,"literalKeysPatched":2,"literalKeysObserved":2,"caughtCount":1}"""),
      confirm("""{"generation":7,"settled":true,"literalKeysPatched":2,"literalKeysObserved":0,"invalidationError":"x"}"""),
      confirm(""),
      LiteralPatchEvidence.notAsked(),
    )
    assertEquals(
      "every outcome but the two that ask (and the one they produce) must be in this table",
      LiteralPatchOutcome.entries.toSet() - setOf(
        LiteralPatchOutcome.NO_KEYS_READ,
        LiteralPatchOutcome.SETTLE_NOT_REPORTED,
        LiteralPatchOutcome.COMPOSITION_STOPPED,
      ),
      shapes.map { it.outcome }.toSet(),
    )
    for (evidence in shapes) {
      var asked = 0
      assertNull(evidence.outcome.name, iosLiteralStoppedLeg(2, evidence) { asked++; stoppedHealth })
      assertEquals("${evidence.outcome} must not pay for a health read", 0, asked)
    }
  }

  @Test fun `no settle record over a stopped composition fails the leg too`() {
    val noRecord = confirm("""{"generation":-1,"settled":false}""")
    assertEquals(LiteralPatchOutcome.SETTLE_NOT_REPORTED, noRecord.outcome)
    val leg = iosLiteralStoppedLeg(2, noRecord) { stoppedHealth }
    assertEquals(LiteralPatchOutcome.COMPOSITION_STOPPED, leg?.confirm?.outcome)
    assertEquals(false, leg?.result?.ok)
  }

  @Test fun `a running composition, a runtime that does not say, and no reply leave the leg as it was`() {
    assertNull(iosLiteralStoppedLeg(2, nothingRead) { runningHealth })
    assertNull(iosLiteralStoppedLeg(2, nothingRead) { null })
    // The key is optional: a stop is still a stop.
    val bare = iosLiteralStoppedLeg(2, nothingRead) { """{"containedCount":0,"runningRecomposers":0}""" }
    assertEquals("iOS: the app's composition has stopped", bare?.result?.message)
  }

  @Test fun `the plan carries the accepted push, and the evidence record says the app took it`() {
    val leg = iosLiteralStoppedLeg(2, nothingRead) { stoppedHealth }!!
    val plan = planIosLiteralLegs(
      listOf(IosLiteralSimOutcome("AAAAAAAA-0000", leg.result, unreachable = null, leg.confirm, leg.pushAccepted)),
      bundleId = "",
      notApplicableKeyCount = 0,
    )
    val planned = plan.legs.single().second
    assertFalse(planned.result.ok)
    assertTrue(planned.pushAccepted)
    val json = reloadEvidenceJson(
      ReloadEvidence(1, null, listOf(ReloadEvidenceLeg("iOS(AAAAAAAA)", planned.pushAccepted, 2, planned.confirm!!))),
    )
    assertTrue(json, json.contains(""""pushAccepted":true"""))
    assertTrue(json, json.contains(""""outcome":"composition_stopped""""))
  }

  @Test fun `WIRING - the iOS push asks after its confirm, and the evidence and the caches read the 0x10 fact`() {
    val push = memberBody("private fun pushIosLiteralPatchTo(")
    val confirmAt = push.indexOf("confirmLiteralPatchRender(port, generation)")
    val askAt = push.indexOf("iosLiteralStoppedLeg(patched, confirm) { IosReloadHealthClient.pollJson(port) }")
    val greenAt = push.indexOf("Result(true, patched, \"iOS: patched \$patched\")")
    assertTrue("the leg must ask after the confirm and before it stands green", confirmAt in 0 until askAt && askAt < greenAt)

    val literal = memberBody("fun runLiteralPatch(")
    assertEquals(2, Regex("""pushAccepted = leg\.pushAccepted""").findAll(literal).count())
    assertFalse("the evidence must not read the leg's verdict as the app's reply", literal.contains("pushAccepted = leg.result.ok"))

    val sim = memberBody("private fun pushIosLiteralPatch(")
    assertTrue(sim, sim.contains("if (push.pushAccepted) null else iosSimulatorUnreachable"))
    assertTrue(sim, sim.contains("shouldInvalidateIosBundleIdCache(resolution.source, push.pushAccepted)"))
    assertTrue(sim, sim.contains("IosLiteralSimOutcome(udid, result, unreachable, push.confirm, push.pushAccepted)"))
  }

  /** One member of `HotReloadService`, comments stripped line-wise and whitespace collapsed (`LiteralFastPathTimingTest`). */
  private fun memberBody(signature: String): String {
    val src = pluginSource("HotReloadService.kt")
    val from = src.indexOf(signature)
    assertTrue("`$signature` must still exist", from > 0)
    val to = Regex("""\n  (?:@|private |internal |public |fun |val |var |companion )""")
      .find(src, from + signature.length)?.range?.first ?: src.length
    return src.substring(from, to).replace(Regex("""\s+"""), " ")
  }

  private fun pluginSource(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(
        "src/main/kotlin/com/skydoves/compose/hotswan/$relative",
        "plugin/src/main/kotlin/com/skydoves/compose/hotswan/$relative",
      )) {
        File(dir, candidate).takeIf { it.isFile }?.let { f ->
          return f.readText().lines()
            .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
            .joinToString("\n") { it.substringBefore("//") }
        }
      }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }
}
