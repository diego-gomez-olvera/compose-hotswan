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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import org.gradle.api.services.BuildServiceParameters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [HotReloadSessionCache]: the port + forward memo and its self-heal.
 *
 * The cache is a pure speed layer over the discover/forward/connect path: a hit skips the cold
 * `adb run-as cat` (port) / `adb forward` (forward) spawn. The correctness invariant is that a stale entry
 * must never persist silently: a connect failure ([HotReloadSessionCache.invalidate]) must evict both the
 * cached port and its forward so the very next push re-discovers and re-forwards. These tests pin the
 * steady-state hit/miss behaviour and the one-failed-attempt self-heal directly (no Gradle daemon, no
 * device).
 */
class HotReloadSessionCacheTest {

  /**
   * A test-instantiable [HotReloadSessionCache]. `BuildService.getParameters()` is normally
   * provided by Gradle's runtime-generated subclass; the cache logic never calls it, so the
   * test subclass just stubs it. The port/forward state lives in the (concrete) superclass.
   */
  private class TestCache : HotReloadSessionCache() {
    override fun getParameters(): BuildServiceParameters.None =
      error("parameters are unused by HotReloadSessionCache")
  }

  private val appId = "com.app.demo.debug"
  private val serial = "emulator-5554"

  /**
   * [DaemonState] is a JVM static so that it survives between Gradle invocations, which is the point of
   * the class, but that makes it survive between tests too, and a fresh daemon's first build starts cold.
   * Reset so every test below describes a first build unless it says otherwise.
   */
  @Before fun coldDaemon() {
    TestCache().resetForTesting()
  }

  /**
   * A `BuildService` is not daemon-scoped: `registerIfAbsent` means "absent from this build", so each Gradle
   * invocation gets a fresh service instance with every field reset. Every hot reload is its own Gradle
   * invocation, so state held in an instance field would be empty on every save.
   *
   * Tests that drive one instance cannot tell an instance field from daemon state. This test models the
   * second invocation: a distinct instance, as Gradle would hand out, must still see what the first one
   * recorded.
   */
  @Test fun `a second Gradle invocation sees what the first one recorded`() {
    val firstBuild = TestCache()
    firstBuild.putPort(appId, serial, 8613)
    firstBuild.recordPushOutcome(
      appId = appId,
      serial = serial,
      sessionId = "session-A",
      refused = mapOf("com/x/Foo" to "sha-foo"),
      delivered = emptySet(),
    )

    // Gradle discards the service at buildFinished; the next save gets a new one.
    val secondBuild = TestCache()

    assertEquals(
      "the discovered port must survive into the next invocation, or every save re-runs `run-as`",
      8613,
      secondBuild.cachedPort(appId, serial),
    )
    assertEquals(
      "the refusal memo must survive into the next invocation, or it never thins anything",
      mapOf("com/x/Foo" to "sha-foo"),
      secondBuild.refusedFingerprints(appId, serial, "session-A"),
    )
  }

  @Test fun `a different app process still invalidates the memo across invocations`() {
    // The survival above must not become staleness: a restarted app is a new sessionId, and its
    // refusals are unknown until it refuses again.
    val firstBuild = TestCache()
    firstBuild.recordPushOutcome(
      appId = appId,
      serial = serial,
      sessionId = "session-A",
      refused = mapOf("com/x/Foo" to "sha-foo"),
      delivered = emptySet(),
    )
    assertEquals(emptyMap<String, String>(), TestCache().refusedFingerprints(appId, serial, "session-B"))
  }

  @Test fun `port miss then hit`() {
    val cache = TestCache()
    assertNull("cold cache ⇒ miss ⇒ caller discovers", cache.cachedPort(appId, serial))
    cache.putPort(appId, serial, 8603)
    assertEquals("after discovery ⇒ hit ⇒ skip run-as", 8603, cache.cachedPort(appId, serial))
  }

  @Test fun `port is scoped per appId and per serial`() {
    val cache = TestCache()
    cache.putPort(appId, serial, 8603)
    // A different app (multi-app coexistence) must not share the first app's port.
    assertNull(cache.cachedPort("com.other.app.debug", serial))
    // The same app on a different device must not share either (two emulators, one daemon).
    assertNull(cache.cachedPort(appId, "emulator-5556"))
  }

  @Test fun `forward miss then hit`() {
    val cache = TestCache()
    assertFalse("cold ⇒ not forwarded ⇒ caller issues adb forward", cache.isForwarded(serial, 8603))
    cache.markForwarded(serial, 8603)
    assertTrue("after first forward ⇒ skip re-issue", cache.isForwarded(serial, 8603))
    // A different port on the same device is independently tracked.
    assertFalse(cache.isForwarded(serial, 8601))
  }

  @Test fun `invalidate evicts cached port AND its forward - self heal`() {
    val cache = TestCache()
    cache.putPort(appId, serial, 8603)
    cache.markForwarded(serial, 8603)

    // Connect to 8603 failed (app restarted onto a new port / adb-server restart).
    cache.invalidate(appId, serial, hadPort = 8603)

    assertNull("next push re-discovers the port", cache.cachedPort(appId, serial))
    assertFalse("next push re-issues the forward", cache.isForwarded(serial, 8603))
  }

  @Test fun `invalidate evicts the stale cached port's forward even when the tried port differs`() {
    val cache = TestCache()
    // The cache holds a now-stale port 8603 with its forward; a hit means we tried 8603.
    cache.putPort(appId, serial, 8603)
    cache.markForwarded(serial, 8603)
    // (Defensive) the caller also passes the actually-tried port; here identical, but the
    // invalidate must clear the cached-port forward regardless of the passed hadPort.
    cache.invalidate(appId, serial, hadPort = 9999)

    assertNull(cache.cachedPort(appId, serial))
    assertFalse("the stale cached port's forward is evicted", cache.isForwarded(serial, 8603))
    // The unrelated 9999 forward (never established) is a no-op removal: still absent.
    assertFalse(cache.isForwarded(serial, 9999))
  }

  @Test fun `self-heal re-discovers on the very next attempt`() {
    val cache = TestCache()
    // Cycle 1: discover 8603, forward it, connect fails.
    cache.putPort(appId, serial, 8603)
    cache.markForwarded(serial, 8603)
    cache.invalidate(appId, serial, hadPort = 8603)
    // Cycle 2: miss ⇒ caller re-discovers (now 8604, the app's new port) ⇒ not a stale hit.
    assertNull("after invalidate the next push must NOT reuse 8603", cache.cachedPort(appId, serial))
    cache.putPort(appId, serial, 8604)
    cache.markForwarded(serial, 8604)
    assertEquals(8604, cache.cachedPort(appId, serial))
    assertTrue(cache.isForwarded(serial, 8604))
  }

  @Test fun `invalidate with null hadPort still clears the cached port and its forward`() {
    val cache = TestCache()
    cache.putPort(appId, serial, 8602)
    cache.markForwarded(serial, 8602)
    cache.invalidate(appId, serial, hadPort = null)
    assertNull(cache.cachedPort(appId, serial))
    assertFalse(cache.isForwarded(serial, 8602))
  }

  @Test fun `invalidate of an absent entry is a no-op`() {
    val cache = TestCache()
    // Nothing cached: must not throw, must leave an unrelated entry untouched.
    cache.putPort("com.keep.app", serial, 8601)
    cache.markForwarded(serial, 8601)
    cache.invalidate(appId, serial, hadPort = 8603)
    assertEquals(8601, cache.cachedPort("com.keep.app", serial))
    assertTrue(cache.isForwarded(serial, 8601))
  }

  @Test fun `empty appId key (absent applicationId) is handled`() {
    val cache = TestCache()
    // applicationId.orNull == null ⇒ keyed as "": must round-trip like any other key.
    assertNull(cache.cachedPort("", serial))
    cache.putPort("", serial, 8601)
    assertEquals(8601, cache.cachedPort("", serial))
    cache.invalidate("", serial, hadPort = 8601)
    assertNull(cache.cachedPort("", serial))
  }
}
