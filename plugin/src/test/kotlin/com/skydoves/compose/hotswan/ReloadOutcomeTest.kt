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
 * Unit coverage for the reload-health [ReloadOutcome.health] classification + factory
 * mapping. The `when` precedence (restart > nothing-applied > failure > fast > partial > applied)
 * is the contract an external MCP client branches on, so each rung is pinned.
 */
class ReloadOutcomeTest {

  private fun outcome(
    ok: Boolean = true,
    reloadedCount: Int? = 3,
    message: String = "",
    nothingApplied: Boolean = false,
    restartRequired: Boolean = false,
    fastPath: Boolean = false,
    partial: Boolean = false,
    legSkipped: Boolean = false,
  ) = ReloadOutcome(
    ok, reloadedCount, message, nothingApplied, restartRequired, fastPath,
    tsMillis = 0L, partial = partial, legSkipped = legSkipped,
  )

  @Test fun `clean full reload is applied`() {
    assertEquals("applied", outcome(ok = true, message = "reloaded (3 class(es))").health)
  }

  @Test fun `literal fast path is applied_fast`() {
    assertEquals("applied_fast", outcome(ok = true, fastPath = true, message = "literal patch (2)").health)
  }

  /**
   * The amber state is decided by the structured bit, not by an English substring of user-facing
   * prose. The reload path already computes the fact ([HotReloadService.Result.partial], set at every
   * site that writes the `partial:` channel), so it is read directly.
   */
  @Test fun `partial reinstall is decided by the structured bit, not by the word 'partial'`() {
    assertEquals(
      "partial_reinstall",
      outcome(ok = true, partial = true, message = "reloaded (5 class(es)) — partial: reinstall for X").health,
    )
    // …and prose alone does not demote a genuinely clean reload.
    assertEquals("applied", outcome(ok = true, message = "reloaded (5 class(es)) — partial: x").health)
  }

  /**
   * A reload whose iOS/Desktop leg was skipped must not report `applied`: that would sell a stale target
   * to the MCP surface as a clean success.
   */
  @Test fun `a SKIPPED leg is amber, never a clean applied`() {
    assertEquals(
      "partial_reinstall",
      outcome(ok = true, legSkipped = true, message = "reloaded (5 class(es)) (⚠ iOS leg skipped: …)").health,
    )
  }

  @Test fun `fromResult carries the structured partial and legSkipped bits`() {
    val result = HotReloadService.Result(
      ok = true, reloadedCount = 1, message = "reloaded (1 class(es))", partial = true, legSkipped = true,
    )
    val o = ReloadOutcome.fromResult(result, fastPath = false)
    assertEquals(true, o.partial)
    assertEquals(true, o.legSkipped)
    assertEquals("partial_reinstall", o.health)
  }

  @Test fun `nothing-applied is its own health and is NOT a generic success`() {
    val o = outcome(ok = false, reloadedCount = 0, nothingApplied = true, message = "nothing applied — reinstall")
    assertEquals("nothing_applied", o.health)
    assertFalse(o.ok)
  }

  @Test fun `restart-required takes precedence over every other signal`() {
    val o = outcome(ok = false, restartRequired = true, message = "restart required — app relaunched")
    assertEquals("restart_required", o.health)
  }

  @Test fun `hard failure is failed`() {
    assertEquals("failed", outcome(ok = false, reloadedCount = null, message = "failed to talk to server").health)
  }

  @Test fun `a non-ok outcome is never reported as applied_fast`() {
    assertEquals("failed", outcome(ok = false, fastPath = true).health)
  }

  @Test fun `fromResult maps every field and tags fastPath`() {
    val result = HotReloadService.Result(
      ok = true,
      reloadedCount = 7,
      message = "reloaded (7 class(es))",
      nothingApplied = false,
      restartRequired = false,
    )
    val o = ReloadOutcome.fromResult(result, fastPath = true)
    assertEquals(true, o.ok)
    assertEquals(7, o.reloadedCount)
    assertEquals("reloaded (7 class(es))", o.message)
    assertTrue(o.fastPath)
    assertEquals("applied_fast", o.health)
  }

  @Test fun `fromResult preserves restartRequired classification`() {
    val result = HotReloadService.Result(false, null, "restart required — app relaunched (reason: x)", restartRequired = true)
    assertEquals("restart_required", ReloadOutcome.fromResult(result, fastPath = false).health)
  }

  @Test fun `failed factory yields a failed health`() {
    val o = ReloadOutcome.failed("hot reload error: boom")
    assertFalse(o.ok)
    assertEquals("failed", o.health)
    assertEquals("hot reload error: boom", o.message)
  }
}
