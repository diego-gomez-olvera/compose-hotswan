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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **The token must stop changing on every save, and must still be a token the Gradle side accepts.**
 *
 * A `-P` whose value changes invalidates Gradle's configuration cache, so a per-invocation-unique
 * `-PhotswanSession=` on every reload command line would keep every hot reload from reusing a
 * configuration-cache entry. A bucketed token keeps the argument byte-identical across the saves in
 * one bucket, so the configuration cache is reused (several times faster per invocation on a
 * multi-module project).
 *
 * These tests pin the two things that make that safe: the window a bucket can hand out stays strictly
 * inside the window the verifier accepts, and the knob works in both directions.
 */
class HotSwanSessionBucketTest {

  private val project = "/tmp/some/project"

  private fun issuedAtOf(arg: String): Long =
    arg.substringAfter("=").substringBefore('.').toLong()

  // ── what bucketing buys ─────────────────────────────────────────────────────────────────────────

  @Test fun `two saves inside one bucket produce a byte-identical argument`() {
    val base = 1_800_000_000_000L
    val start = base - Math.floorMod(base, HotSwanSessionIssuer.BUCKET_MILLIS)
    // Same bucket, 4m59s apart, and a millisecond that is not a round number.
    val a = HotSwanSessionIssuer.gradleArg(project, start + 1)
    val b = HotSwanSessionIssuer.gradleArg(project, start + HotSwanSessionIssuer.BUCKET_MILLIS - 1)
    assertEquals(
      "two saves in one bucket must put the SAME bytes on the command line, or Gradle's " +
        "configuration cache is invalidated by our own argument on every save",
      a,
      b,
    )
  }

  @Test fun `crossing a bucket boundary mints a fresh token`() {
    val base = 1_800_000_000_000L
    val start = base - Math.floorMod(base, HotSwanSessionIssuer.BUCKET_MILLIS)
    val inside = HotSwanSessionIssuer.gradleArg(project, start + HotSwanSessionIssuer.BUCKET_MILLIS - 1)
    val after = HotSwanSessionIssuer.gradleArg(project, start + HotSwanSessionIssuer.BUCKET_MILLIS)
    assertNotEquals(
      "a new bucket must issue a new token — otherwise the token would never rotate at all",
      inside,
      after,
    )
  }

  // ── and the reason it is safe ───────────────────────────────────────────────────────────────────

  @Test fun `the widest token a bucket can hand out is still well inside the verifier's window`() {
    // The window comes from the frozen copy of what Gradle plugin 2.0.0 to 2.2.0 verify with, not from a
    // constant restated here.
    val ttl = LegacySessionTokenVerifier.TTL_MILLIS
    assertTrue(
      "a bucket ($ttl ms TTL, ${HotSwanSessionIssuer.BUCKET_MILLIS} ms bucket) must be strictly " +
        "narrower than the window that accepts it, or a save late in a bucket is refused as EXPIRED " +
        "on a perfectly healthy reload",
      HotSwanSessionIssuer.BUCKET_MILLIS < ttl,
    )

    // The real bound: the oldest token a bucket issues must verify at the moment it is used.
    val start = 1_800_000_000_000L - Math.floorMod(1_800_000_000_000L, HotSwanSessionIssuer.BUCKET_MILLIS)
    val latestUse = start + HotSwanSessionIssuer.BUCKET_MILLIS - 1
    val arg = HotSwanSessionIssuer.gradleArg(project, latestUse)!!
    assertEquals(start, issuedAtOf(arg))
    assertEquals(
      "the oldest token a bucket hands out must verify at the moment it is used",
      LegacySessionTokenVerifier.Verdict.OK,
      LegacySessionTokenVerifier.verify(
        token = arg.substringAfter('='),
        secret = LegacySessionTokenVerifier.SHARED_SECRET,
        projectId = project,
        nowMillis = latestUse,
      ),
    )
  }

  @Test fun `the knob turns bucketing off, and only an off-value does`() {
    assertTrue("absent must mean the DEFAULT, which is bucketed", HotSwanSessionIssuer.bucketingEnabled())
    for (off in listOf("false", "FALSE", "0", "off", "OFF", "no", "disabled")) {
      System.setProperty(HotSwanSessionIssuer.BUCKET_PROPERTY, off)
      try {
        assertTrue("`$off` must turn bucketing off", !HotSwanSessionIssuer.bucketingEnabled())
        // and with it off, the millisecond must come straight through
        val ms = 1_800_000_000_123L
        assertEquals(ms, issuedAtOf(HotSwanSessionIssuer.gradleArg(project, ms)!!))
      } finally {
        System.clearProperty(HotSwanSessionIssuer.BUCKET_PROPERTY)
      }
    }
    System.setProperty(HotSwanSessionIssuer.BUCKET_PROPERTY, "yes")
    try {
      assertTrue("anything unrecognised must leave the default alone", HotSwanSessionIssuer.bucketingEnabled())
    } finally {
      System.clearProperty(HotSwanSessionIssuer.BUCKET_PROPERTY)
    }
  }

  @Test fun `an empty project id still yields no argument at all`() {
    assertEquals(null, HotSwanSessionIssuer.gradleArg(null))
    assertEquals(null, HotSwanSessionIssuer.gradleArg("   "))
  }
}
