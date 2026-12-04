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

import com.skydoves.compose.hotswan.receipt.ReloadLegKind
import com.skydoves.compose.hotswan.receipt.ReloadLegOutcome
import com.skydoves.compose.hotswan.receipt.ReloadReceiptContract
import com.skydoves.compose.hotswan.receipt.parseJson
import com.skydoves.compose.hotswan.receipt.parseReloadReceipt
import com.skydoves.compose.hotswan.receipt.readReloadReceipt
import com.skydoves.compose.hotswan.receipt.reloadResultFromReceipt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The machine-readable reload receipt, IDE-side reader.
 *
 * The Gradle writer lives in another module, so the property that matters most is pinned first here:
 * absence, staleness and corruption must all degrade to `null`, i.e. to prose parsing. A receipt that
 * can lie is strictly worse than no receipt, because the prose channel at least describes the run that
 * actually happened.
 *
 * The rest pins the outcome mapping: max (never sum) across legs, `iosFastMissed` always carried, a
 * stale leg never reading as a green, and a non-null `reloadedCount` whenever legs ran.
 */
class ReloadReceiptReaderTest {

  @get:Rule
  val temp: TemporaryFolder = TemporaryFolder()

  private fun receiptJson(
    schema: Int = ReloadReceiptContract.SCHEMA,
    exitCode: Int = 0,
    legs: String,
  ): String = """
    {
      "schema": $schema,
      "invocationId": "test-0001",
      "exitCode": $exitCode,
      "startedAtMs": 1000,
      "finishedAtMs": 2000,
      "legs": [$legs]
    }
  """.trimIndent()

  private fun leg(
    leg: String = "android",
    outcome: String = "APPLIED",
    module: String = ":app",
    pushed: Int = 3,
    accepted: Int = 3,
    declined: Int = 0,
    reverted: Boolean = false,
    reachedScreen: String = "true",
    renderedClasses: String = "null",
    renderCaveat: String = "null",
    message: String = "",
    failure: String = "null",
  ): String = """
    {
      "leg": "$leg", "outcome": "$outcome", "module": "$module", "task": "$module:hotReloadDebug",
      "pushedClasses": $pushed, "acceptedClasses": $accepted, "declinedClasses": $declined,
      "revertedPrevious": $reverted, "reachedScreen": $reachedScreen,
      "renderedClasses": $renderedClasses, "renderCaveat": $renderCaveat,
      "message": "$message", "failure": $failure
    }
  """.trimIndent()

  /**
   * The rendered count is read, and its absence is `null` rather than `0`.
   *
   * The iOS socket arm reports how many accepted updates the app's composition provably re-ran, and it
   * travels beside `acceptedClasses` instead of correcting it: the two answer different questions
   * (`accepted` = the runtime took the code; `rendered` = the composition then executed it), and a reader
   * that folded them would lose that distinction. A leg that measured nothing (every leg but that arm,
   * and every receipt written without the field) must read `null`, not a zero that would look like
   * "nothing rendered".
   */
  @Test fun `the rendered count is read, and absent means unmeasured rather than zero`() {
    val measured = parseReloadReceipt(receiptJson(legs = leg(accepted = 3, renderedClasses = "2")))!!.legs.single()
    assertEquals(3, measured.acceptedClasses)
    assertEquals(2, measured.renderedClasses)

    val unmeasured = parseReloadReceipt(receiptJson(legs = leg(accepted = 3)))!!.legs.single()
    assertEquals(3, unmeasured.acceptedClasses)
    assertNull("an absent count is 'nothing measured this', never a rendered zero", unmeasured.renderedClasses)

    val older = parseReloadReceipt(
      receiptJson(legs = leg(accepted = 3).replace("\"renderedClasses\": null,", "")),
    )!!.legs.single()
    assertNull("a receipt written before the field existed reads the same way", older.renderedClasses)
  }

  /** Write a receipt into a fake project root and read it back through the real file path. */
  private fun writeReceipt(json: String): File {
    val base = temp.newFolder("project-${System.nanoTime()}")
    val file = File(base, ReloadReceiptContract.RELATIVE_PATH)
    file.parentFile.mkdirs()
    file.writeText(json)
    return base
  }

  // ── the fallback contract ─────────────────────────────────────────────────────────────────────

  @Test
  fun `a disabled flag never reads a receipt even when one is present`() {
    val base = writeReceipt(receiptJson(legs = leg()))
    assertNull(
      "The receipt path is opt-in: with the flag off the IDE must fall back to prose parsing",
      readReloadReceipt(base, enabled = false, gradleLaunchedAtMs = 0L),
    )
  }

  @Test
  fun `an absent receipt falls back`() {
    val base = temp.newFolder("no-receipt")
    assertNull(readReloadReceipt(base, enabled = true, gradleLaunchedAtMs = 0L))
  }

  @Test
  fun `a receipt older than this invocation falls back`() {
    val base = writeReceipt(receiptJson(legs = leg()))
    val file = File(base, ReloadReceiptContract.RELATIVE_PATH)
    val longAgo = System.currentTimeMillis() - 600_000L
    assertTrue("test setup: could not back-date the receipt", file.setLastModified(longAgo))
    assertNull(
      "A receipt from an EARLIER reload must never be read as this run's outcome — that is the one " +
        "way a receipt could report a stale green for a run that died before writing",
      readReloadReceipt(base, enabled = true, gradleLaunchedAtMs = System.currentTimeMillis()),
    )
  }

  @Test
  fun `a fresh receipt is read`() {
    val base = writeReceipt(receiptJson(legs = leg()))
    val receipt = readReloadReceipt(
      base,
      enabled = true,
      gradleLaunchedAtMs = System.currentTimeMillis(),
    )
    assertNotNull("A receipt written during this invocation must be read", receipt)
    assertEquals(1, receipt!!.legs.size)
    assertEquals(ReloadLegKind.ANDROID, receipt.legs[0].leg)
    assertEquals(ReloadLegOutcome.APPLIED, receipt.legs[0].outcome)
  }

  @Test
  fun `corrupt truncated and non-object receipts all fall back`() {
    for (bad in listOf("", "   ", "{", "not json", "[1,2,3]", "{\"schema\": 1", "{} trailing")) {
      assertNull("Malformed receipt must degrade to null, not throw or half-parse: <$bad>", parseReloadReceipt(bad))
    }
  }

  @Test
  fun `a receipt with no schema or a zero schema is rejected`() {
    assertNull(parseReloadReceipt("""{"legs": []}"""))
    assertNull(parseReloadReceipt(receiptJson(schema = 0, legs = leg())))
  }

  @Test
  fun `a NEWER schema is accepted leniently`() {
    val receipt = parseReloadReceipt(receiptJson(schema = ReloadReceiptContract.SCHEMA + 7, legs = leg()))
    assertNotNull(
      "A higher schema generation is a superset — an older IDE must read what it understands and " +
        "ignore the rest, never turn red on a newer Gradle plugin",
      receipt,
    )
    assertEquals(1, receipt!!.legs.size)
  }

  @Test
  fun `a receipt with no legs falls back`() {
    val base = writeReceipt(receiptJson(legs = ""))
    assertNull(
      "A receipt that names no leg says nothing — fall back rather than invent a verdict",
      readReloadReceipt(base, enabled = true, gradleLaunchedAtMs = System.currentTimeMillis()),
    )
  }

  @Test
  fun `an unknown leg name and outcome degrade instead of throwing`() {
    val receipt = parseReloadReceipt(receiptJson(legs = leg(leg = "watchos", outcome = "TELEPORTED")))
    assertNotNull(receipt)
    assertEquals(ReloadLegKind.UNKNOWN, receipt!!.legs[0].leg)
    assertEquals(ReloadLegOutcome.UNKNOWN, receipt.legs[0].outcome)
  }

  // ── the outcome mapping ───────────────────────────────────────────────────────────────────────

  @Test
  fun `a clean single-leg apply is a green with its accepted count`() {
    val result = reloadResultFromReceipt(parseReloadReceipt(receiptJson(legs = leg(accepted = 4)))!!)!!
    assertTrue(result.ok)
    assertEquals(4, result.reloadedCount)
    assertFalse(result.partial)
    assertFalse(result.nothingApplied)
  }

  @Test
  fun `a multi-leg apply reports the MAX not the sum`() {
    val json = receiptJson(legs = leg(accepted = 12) + "," + leg(leg = "desktop", accepted = 12))
    val result = reloadResultFromReceipt(parseReloadReceipt(json)!!)!!
    assertEquals(
      "Each leg applies the SAME edit to its own runtime — summing reported a 12-class edit as 24",
      12,
      result.reloadedCount,
    )
    assertTrue(result.ok)
  }

  @Test
  fun `a stale leg is never a green`() {
    val json = receiptJson(
      legs = leg(leg = "ios", outcome = "UNCONSUMED", accepted = 0, reachedScreen = "false", message = "no container"),
    )
    val result = reloadResultFromReceipt(parseReloadReceipt(json)!!)!!
    assertFalse("A delivered-but-unconsumed payload is a STALE edit, not a success", result.ok)
    assertTrue(result.nothingApplied)
    assertEquals(0, result.reloadedCount)
  }

  @Test
  fun `an instant reload that installed zero updates is not a green`() {
    val json = receiptJson(
      legs = leg(leg = "ios", outcome = "INSTANT", accepted = 0, reachedScreen = "false"),
    )
    val result = reloadResultFromReceipt(parseReloadReceipt(json)!!)!!
    assertFalse(
      "`accepted=0` with `reachedScreen=false` is the exact green lie the prose parser reconstructs " +
        "from `(0 update(s))` — the receipt states it outright",
      result.ok,
    )
    assertTrue(result.nothingApplied)
  }

  @Test
  fun `a stale leg alongside an applied leg is a partial not a green count of zero`() {
    val json = receiptJson(
      legs = leg(accepted = 5) + "," +
        leg(leg = "ios", outcome = "UNCONSUMED", accepted = 0, reachedScreen = "false"),
    )
    val result = reloadResultFromReceipt(parseReloadReceipt(json)!!)!!
    assertTrue("The Android leg genuinely applied — that must not be erased", result.ok)
    assertTrue("…but the iOS half is stale and must be said", result.partial)
    assertEquals(5, result.reloadedCount)
  }

  @Test
  fun `a failed leg with something applied is a partial failure that names the reason`() {
    val json = receiptJson(
      exitCode = 1,
      legs = leg(accepted = 7) + "," +
        leg(leg = "ios", outcome = "FAILED", accepted = 0, failure = "\"no simulator UDID\""),
    )
    val result = reloadResultFromReceipt(parseReloadReceipt(json)!!)!!
    assertFalse(result.ok)
    assertTrue(result.partial)
    assertEquals(7, result.reloadedCount)
    assertTrue("The failure reason must survive: ${result.message}", result.message.contains("no simulator UDID"))
  }

  @Test
  fun `a total failure keeps a non-null count so the ambiguous-variant recovery cannot fire`() {
    val json = receiptJson(exitCode = 1, legs = leg(outcome = "FAILED", accepted = 0, failure = "\"boom\""))
    val result = reloadResultFromReceipt(parseReloadReceipt(json)!!)!!
    assertFalse(result.ok)
    assertNotNull(
      "`reloadedCount == null` is reserved for \"no leg ran at all\" — a receipt with legs is proof " +
        "the task graph built, so the ambiguous-variant recovery must NOT be triggered",
      result.reloadedCount,
    )
  }

  @Test
  fun `a fast miss is always carried through`() {
    val json = receiptJson(
      legs = leg(accepted = 2) + "," + leg(leg = "ios", outcome = "FAST_MISS", accepted = 0, reachedScreen = "null"),
    )
    val result = reloadResultFromReceipt(parseReloadReceipt(json)!!)!!
    assertTrue(
      "The phase-2 full-reload fallback keys on iosFastMissed — it must survive whatever the other legs did",
      result.iosFastMissed,
    )
  }

  @Test
  fun `a fast miss that is the whole reload names WHY, and is not a nothing-applied red`() {
    val reason = "your source is back to what the app was built with, but the app is still running [CardTag]"
    val json = receiptJson(
      legs = leg(
        leg = "ios", outcome = "FAST_MISS", module = ":app:shared", accepted = 0,
        reachedScreen = "null", message = reason,
      ),
    )
    val result = reloadResultFromReceipt(parseReloadReceipt(json)!!)!!
    assertTrue("the iOS fast leg refusing by name and handing off is not a leg failure", result.ok)
    assertFalse(
      "`nothingApplied` is the `nothing_applied` verdict in ReloadOutcome and in the HTTP/MCP bridge; " +
        "the phase-2 full reload this arms is what puts the edit on screen",
      result.nothingApplied,
    )
    assertTrue("phase 2 keys on this bit", result.iosFastMissed)
    assertTrue(
      "a refusal the user cannot read is the defect this whole step exists to remove — got: ${result.message}",
      result.message.contains(reason),
    )
    assertFalse(
      "the OUTCOME TOKEN is not a reason; it is what the reader printed INSTEAD of one",
      result.message.contains("fast_miss"),
    )
  }

  @Test
  fun `a fast miss alongside an applied leg still reports that leg's classes`() {
    val json = receiptJson(
      legs = leg(accepted = 3) + "," +
        leg(leg = "ios", outcome = "FAST_MISS", accepted = 0, reachedScreen = "null", message = "no delta"),
    )
    val result = reloadResultFromReceipt(parseReloadReceipt(json)!!)!!
    assertTrue(result.ok)
    assertEquals("the Android leg applied and must still be counted", 3, result.reloadedCount)
    assertTrue(result.iosFastMissed)
  }

  @Test
  fun `a leg this reader cannot classify is reported in its OWN words when it has any`() {
    val json = receiptJson(
      legs = leg(outcome = "UNKNOWN", accepted = 0, reachedScreen = "null", message = "the runtime spoke v9"),
    )
    val result = reloadResultFromReceipt(parseReloadReceipt(json)!!)!!
    assertFalse("an unclassifiable leg is still a red", result.ok)
    assertTrue(
      "the receipt carries `message` precisely so the enum name is not the whole story — got: ${result.message}",
      result.message.contains("the runtime spoke v9"),
    )
  }

  @Test
  fun `a restart-required leg defers to the existing prose routing`() {
    val json = receiptJson(legs = leg(outcome = "RESTART_REQUIRED", accepted = 0))
    assertNull(
      "Restart routing drives a destructive adb force-stop that the prose path decides BEFORE the " +
        "outcome parse — the receipt carries the bit but must not re-decide it",
      reloadResultFromReceipt(parseReloadReceipt(json)!!),
    )
  }

  @Test
  fun `a declined update surfaces as a caveat on an otherwise green reload`() {
    val json = receiptJson(legs = leg(accepted = 3, declined = 2, message = "2 update(s) declined"))
    val result = reloadResultFromReceipt(parseReloadReceipt(json)!!)!!
    assertTrue(result.ok)
    assertTrue("A latent coverage hole must not read as a clean green", result.partial)
    assertTrue(result.message.contains("declined"))
  }

  @Test
  fun `a reverted previous reload is surfaced instead of only being excluded`() {
    val json = receiptJson(legs = leg(accepted = 3, reverted = true))
    val result = reloadResultFromReceipt(parseReloadReceipt(json)!!)!!
    assertTrue(result.ok)
    assertTrue(
      "Today the IDE learns of a latched revert only by EXCLUDING the head from the failure scan, so " +
        "it can never tell the user. The receipt makes it a field: ${result.message}",
      result.message.contains("reverted"),
    )
  }

  // ── the JSON reader itself ────────────────────────────────────────────────────────────────────

  @Test
  fun `the json reader is strict about what it accepts`() {
    // Valid.
    for (good in listOf("{}", "[]", "1", "-2.5e3", "\"x\"", "true", "false", "null", " { \"a\" : [1, 2] } ")) {
      assertNotNull("must parse: <$good>", parseJson(good))
    }
    // Invalid: trailing content, trailing commas, comments, unquoted keys, single quotes.
    for (bad in listOf("{} {}", "[1,]", "{\"a\":1,}", "// c", "{a:1}", "'x'", "{\"a\" 1}", "[1 2]")) {
      assertNull("must reject: <$bad>", parseJson(bad))
    }
  }

  @Test
  fun `a leg's render caveat makes the reload amber, in the device's words`() {
    val why = "the update(s) were installed, but the app did not answer the render confirm"
    val receipt = parseReloadReceipt(
      receiptJson(
        legs = leg(
          leg = "ios", outcome = "INSTANT", module = ":app:shared", pushed = 1, accepted = 1,
          reachedScreen = "null", renderCaveat = "\"$why\"",
        ),
      ),
    )!!
    assertEquals(why, receipt.legs.single().renderCaveat)
    val r = reloadResultFromReceipt(receipt)!!
    assertTrue("installed, so not a failure", r.ok)
    assertTrue("…and not a clean green", r.partial)
    assertEquals("reloaded (iOS instant reload (1 update(s))) — partial: :app:shared (ios): $why", r.message)
  }

  @Test
  fun `a stale leg says the device's verdict once, as the reason it did not reach the screen`() {
    val why = "the app re-ran 1 of the installed update(s) and its post-settle gate took them back"
    val r = reloadResultFromReceipt(
      parseReloadReceipt(
        receiptJson(
          legs = leg(
            leg = "ios", outcome = "INSTANT", module = ":app:shared", pushed = 1, accepted = 1,
            reachedScreen = "false", renderedClasses = "0", renderCaveat = "\"$why\"",
          ),
        ),
      )!!,
    )!!
    assertTrue(r.ok)
    assertTrue(r.partial)
    assertTrue(r.message, r.message.endsWith("— partial: :app:shared (ios) did NOT reach the screen: $why"))
    assertEquals("said once", 1, Regex(Regex.escape(why)).findAll(r.message).count())
  }

  @Test
  fun `a receipt written before the field existed reads exactly as before`() {
    val legacy = """
      {
        "leg": "ios", "outcome": "INSTANT", "module": ":app:shared", "task": ":app:shared:t",
        "pushedClasses": 1, "acceptedClasses": 1, "declinedClasses": 0,
        "revertedPrevious": false, "reachedScreen": null, "renderedClasses": null,
        "message": "", "failure": null
      }
    """.trimIndent()
    val receipt = parseReloadReceipt(receiptJson(legs = legacy))!!
    assertNull(receipt.legs.single().renderCaveat)
    val r = reloadResultFromReceipt(receipt)!!
    assertTrue(r.ok)
    assertFalse(r.partial)
    assertEquals("reloaded (iOS instant reload (1 update(s)))", r.message)
  }

  @Test
  fun `string escapes round-trip`() {
    val receipt = parseReloadReceipt(
      receiptJson(legs = leg(message = "line\\nbreak \\u2014 dash \\\"quoted\\\"")),
    )
    assertNotNull(receipt)
    val message = receipt!!.legs[0].message
    assertTrue("newline escape: $message", message.contains("\n"))
    assertTrue("unicode escape: $message", message.contains("—"))
    assertTrue("quote escape: $message", message.contains("\""))
  }
}
