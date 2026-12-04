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
 * The pre-gate must see a baseline this simulator will drop.
 *
 * The shard file is shared while its trust record is per-simulator and content-addressed, so promoting on
 * one simulator invalidates every other simulator's record. Such a shard still has rows, so asking only
 * "does the shard have rows" would send the save through a full Gradle run just for the device to refuse it.
 */
class IosBaselineTrustPreGateTest {

  /** The real shape: a `#` header plus TAB-separated `key<TAB>fingerprint` rows. */
  private val shard = "# HotSwan v2 #59 emitted-class fingerprint v1\n@sig:a.B(kotlin.Int)\tdeadbeef"
  private val digest = baselineShardDigestHex(shard)

  /** The real shape, from `op-stream-baseline.json.container` as written by a promote. */
  private fun sidecar(vararg records: Pair<String, String>) =
    records.joinToString("\n") { (udid, value) -> "$udid\t$value" }

  @Test fun `a record for this simulator naming a different digest is PROVEN untrusted`() {
    // A real shape: the simulators' records do not all name the shard's digest.
    val text = sidecar(
      "0F0F0F0F" to "CONTAINER-1\t2be0decb",
      "A1B2C3D4" to "CONTAINER-2\t$digest",
    )
    assertTrue(iosBaselineProvablyUntrusted(text, "0F0F0F0F", digest))
    assertFalse("the one it matches must stay usable", iosBaselineProvablyUntrusted(text, "A1B2C3D4", digest))
  }

  @Test fun `records exist but none names this simulator — it never received this shard`() {
    val text = sidecar("0F0F0F0F" to "CONTAINER-1\t$digest")
    assertTrue(iosBaselineProvablyUntrusted(text, "E4F1DB11", digest))
  }

  @Test fun `a record with no digest field is refused outright by the device, so it is provable here`() {
    assertTrue(iosBaselineProvablyUntrusted("A1B2C3D4\tCONTAINER-2", "A1B2C3D4", digest))
  }

  @Test fun `everything undecidable answers CANNOT TELL, never a guess`() {
    // The device also compares the live container id, which the IDE cannot know without spawning simctl.
    // A matching digest therefore proves nothing on its own.
    assertFalse(iosBaselineProvablyUntrusted(sidecar("U" to "C\t$digest"), "U", digest))
    assertFalse("no sidecar", iosBaselineProvablyUntrusted(null, "U", digest))
    assertFalse("no udid", iosBaselineProvablyUntrusted(sidecar("U" to "C\tx"), null, digest))
    assertFalse("blank udid", iosBaselineProvablyUntrusted(sidecar("U" to "C\tx"), "  ", digest))
    assertFalse("a legacy bare line answers for any simulator", iosBaselineProvablyUntrusted("CONTAINER-1", "U", digest))
    assertFalse("comments and blanks are not records", iosBaselineProvablyUntrusted("# note\n\n", "U", digest))
  }

  @Test fun `the digest is byte-identical to the one the device compares`() {
    // Pinned against the Gradle side's `baselineShardDigest` computation (SHA-256 hex of the exact bytes).
    assertEquals(
      "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
      baselineShardDigestHex(""),
    )
    assertEquals(baselineShardDigestHex(null), baselineShardDigestHex(""))
  }

  @Test fun `a stale shard skips phase 1 — and says which of the two reasons it was`() {
    val withRows = shard
    val decision = iosPhase1PreGateForModule(
      manifestJson = """{"reloadableDecls":[{"key":"a.B(kotlin.Int)","covered":true}]}""",
      subjectsJson = """["a.B(kotlin.Int)"]""",
      baselineText = withRows,
      changedKtFileTexts = listOf("package a\nfun B(x: Int) {}"),
      baselineProvablyUntrusted = true,
    )
    assertTrue(decision.reason, decision.skipPhase1)
    assertTrue(decision.reason, decision.reason.contains("this simulator"))
  }

  @Test fun `a seed on offer still keeps phase 1 — the task can retire the refusal`() {
    val withRows = shard
    val decision = iosPhase1PreGateForModule(
      manifestJson = """{"reloadableDecls":[{"key":"a.B(kotlin.Int)","covered":true}]}""",
      subjectsJson = """["a.B(kotlin.Int)"]""",
      baselineText = withRows,
      changedKtFileTexts = listOf("package a\nfun B(x: Int) {}"),
      seedOffered = true,
      baselineProvablyUntrusted = true,
    )
    assertFalse(decision.reason, decision.skipPhase1)
  }

  @Test fun `a trusted baseline is unaffected — this must not disable the fast path`() {
    val withRows = shard
    val decision = iosPhase1PreGateForModule(
      manifestJson = """{"reloadableDecls":[{"key":"a.B(kotlin.Int)","covered":true}]}""",
      subjectsJson = """["a.B(kotlin.Int)"]""",
      baselineText = withRows,
      changedKtFileTexts = listOf("package a\nfun B(x: Int) {}"),
      baselineProvablyUntrusted = false,
    )
    assertFalse(decision.reason, decision.skipPhase1)
  }
}
