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
package com.skydoves.compose.hotswan.interpreter.runtime

import android.app.Activity
import android.app.Application
import android.os.Bundle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The interpreter's session-long `remember{}`-slot recording is released when an Activity is destroyed,
 * so a destroyed Activity captured by a recorded interpreted lambda is dropped deterministically instead
 * of waiting for memory pressure to reclaim the soft references.
 *
 * Five properties:
 *  1. The clear fires on `onActivityDestroyed` and on no other lifecycle callback (clearing on
 *     stop/pause would needlessly throw away a merely-backgrounded screen's pre-reload snapshot).
 *  2. Registration happens exactly once per Application (a double registration would clear twice per
 *     destroy, and multiply with every extra call site).
 *  3. Distinct Applications each get their own registration (multi-Application processes exist;
 *     `HotSwanRoot.dispatchers` is keyed per Application for the same reason).
 *  4. The production wiring works: `HotSwanRoot.dispatcherForApplication`, the one real call site,
 *     registers the hook through the default `Application::registerActivityLifecycleCallbacks` seam.
 *     Tests 1-3 inject `register`, so without this one deleting the call site would leave the suite
 *     green.
 *  5. A `register` that throws must not permanently latch the Application, and must not abort
 *     dispatcher creation (the call site is inside `dispatchers.computeIfAbsent`).
 *
 * These unit tests run against AGP's android.jar stub (`isReturnDefaultValues = true`), where
 * `Application.registerActivityLifecycleCallbacks` is inert, hence the `register` seam on
 * [installActivityDestroyedCacheClearOnce], which lets tests 1-3 capture what production would hand
 * to the framework and then drive it directly. `Application()` / `Activity()` / `Bundle()` are
 * instantiable against that stub (their constructors are body-preserved), so no mocking framework
 * and no Robolectric are needed; tests 4-5 instead subclass `Application` and override the framework
 * method itself, so the default seam is what gets exercised.
 */
@OptIn(HotSwanV2PoCApi::class)
class ActivityDestroyedCacheClearTest {

  /**
   * Best-effort cleanup for the two tests that go through the real `HotSwanRoot` path: that call site
   * also starts `HotSwanV2Server`, which binds a dev port in `127.0.0.1:8601..8620`. Both of its threads
   * are daemons so the test JVM exits regardless, but a unit test should not sit on a port a real hotswan
   * host might want. Closing it is cleanup, never an assertion: `internal fun stop()` is name-mangled per
   * module (`stop$interpreter_runtime_core`), so a drift in that shape must degrade silently rather than
   * fail the suite.
   */
  @After
  fun releaseAnyServerPort() {
    runCatching {
      val field = HotSwanRoot::class.java.getDeclaredField("server").apply { isAccessible = true }
      val server = field.get(HotSwanRoot) ?: return
      server.javaClass.methods.first { it.name.startsWith("stop") && it.parameterCount == 0 }.invoke(server)
      field.set(HotSwanRoot, null)
    }
  }

  @Test
  fun `the clear fires on onActivityDestroyed and on no other callback`() {
    var clears = 0
    val callbacks = ClearRecordedCacheOnActivityDestroyed { clears++ }
    val activity = Activity()

    callbacks.onActivityCreated(activity, null)
    callbacks.onActivityCreated(activity, Bundle())
    callbacks.onActivityStarted(activity)
    callbacks.onActivityResumed(activity)
    callbacks.onActivityPaused(activity)
    callbacks.onActivityStopped(activity)
    callbacks.onActivitySaveInstanceState(activity, Bundle())
    assertEquals(
      "no callback other than onActivityDestroyed may drop the recorded `remember{}` values — a " +
        "backgrounded screen is coming straight back and would lose its pre-reload snapshot",
      0,
      clears,
    )

    callbacks.onActivityDestroyed(activity)
    assertEquals("onActivityDestroyed must release the recorded values", 1, clears)

    // Each destroy is its own release point (multi-Activity apps, and rotation destroy+recreate).
    callbacks.onActivityDestroyed(Activity())
    assertEquals(2, clears)
  }

  @Test
  fun `the hook is registered exactly once per Application`() {
    val app = Application()
    val registered = mutableListOf<Application.ActivityLifecycleCallbacks>()
    var clears = 0

    assertTrue(
      "first install must register",
      installActivityDestroyedCacheClearOnce(app, register = { registered += it }) { clears++ },
    )
    repeat(3) {
      assertFalse(
        "a repeat install for the same Application must NOT register again",
        installActivityDestroyedCacheClearOnce(app, register = { registered += it }) { clears++ },
      )
    }
    assertEquals("exactly one ActivityLifecycleCallbacks per Application", 1, registered.size)

    // …and it is the destroy-only clear hook, wired to the clear action we passed in.
    val callbacks = registered.single()
    assertTrue(callbacks is ClearRecordedCacheOnActivityDestroyed)
    callbacks.onActivityDestroyed(Activity())
    assertEquals("one clear per destroy — a double registration would double it", 1, clears)
  }

  @Test
  fun `a second Application gets its own registration`() {
    val first = Application()
    val second = Application()
    val registeredOnFirst = mutableListOf<Application.ActivityLifecycleCallbacks>()
    val registeredOnSecond = mutableListOf<Application.ActivityLifecycleCallbacks>()
    var firstClears = 0
    var secondClears = 0

    assertTrue(installActivityDestroyedCacheClearOnce(first, register = { registeredOnFirst += it }) { firstClears++ })
    assertTrue(installActivityDestroyedCacheClearOnce(second, register = { registeredOnSecond += it }) { secondClears++ })
    assertEquals(1, registeredOnFirst.size)
    assertEquals(1, registeredOnSecond.size)

    // Independent hooks: each destroy clears only its own Application's recorded values.
    registeredOnSecond.single().onActivityDestroyed(Activity())
    assertEquals(0, firstClears)
    assertEquals(1, secondClears)

    // The guard is identity-based (Application inherits Object's equals/hashCode), so two live
    // Applications never collide into one registration.
    assertFalse(installActivityDestroyedCacheClearOnce(first, register = { registeredOnFirst += it }) { firstClears++ })
    assertFalse(installActivityDestroyedCacheClearOnce(second, register = { registeredOnSecond += it }) { secondClears++ })
    assertEquals(1, registeredOnFirst.size)
    assertEquals(1, registeredOnSecond.size)
  }

  /**
   * An [Application] whose `registerActivityLifecycleCallbacks` is observable (the android.jar stub's
   * is inert), so the default `register` seam, and therefore the real `HotSwanRoot` call site, can be
   * pinned. [classLoader] is overridden because `HotSwanRoot.dispatcherForApplication` feeds it to
   * `ReflectionArtBridge` before any try/catch, and the stub returns null.
   */
  private class RecordingApplication(
    private val onRegister: (Application.ActivityLifecycleCallbacks) -> Unit = {},
  ) : Application() {
    val registered = mutableListOf<Application.ActivityLifecycleCallbacks>()

    override fun getClassLoader(): ClassLoader = RecordingApplication::class.java.classLoader!!

    override fun registerActivityLifecycleCallbacks(callback: ActivityLifecycleCallbacks?) {
      registered += callback!!
      onRegister(callback)
    }
  }

  /**
   * The production path, end to end: `HotSwanRoot.dispatcherForApplication` must install the hook on
   * the Application via the default `Application::registerActivityLifecycleCallbacks` seam, exactly
   * once, and that hook must be a live wire into the dispatcher's recorded-value release.
   *
   * With `register` injected everywhere else, this is the only test that fails if the
   * `installActivityDestroyedCacheClearOnce(app) { … }` line is removed from `HotSwanRoot`.
   *
   * (Side effect, bounded and deliberate: `dispatcherForApplication` also starts `HotSwanV2Server`,
   * so this test may briefly hold a dev port in `127.0.0.1:8601..8620` while the test JVM lives. Both
   * server threads are daemons, so the JVM still exits; the port-file write no-ops because the stub's
   * `filesDir` is null. Nothing about the assertions depends on whether the bind succeeded.)
   */
  @Test
  fun `the production HotSwanRoot path registers the hook through the real Application seam`() {
    val app = RecordingApplication()

    val dispatcher = HotSwanRoot.dispatcherForApplication(app)

    assertNotNull("dispatcher creation must not be aborted by the hook install", dispatcher)
    assertEquals(
      "HotSwanRoot must register exactly one ActivityLifecycleCallbacks on the Application itself",
      1,
      app.registered.size,
    )
    val hook = app.registered.single()
    assertTrue("…and it must be the destroy-only cache-clear hook", hook is ClearRecordedCacheOnActivityDestroyed)

    // The Application is already claimed by the production install: proof the call site ran, not
    // merely that something somewhere could register.
    assertFalse(
      "the production call site must already have claimed this Application",
      installActivityDestroyedCacheClearOnce(app, register = { app.registered += it }) { },
    )
    assertEquals("no second registration", 1, app.registered.size)

    // The hook is wired to the real dispatcher (this drops the interpreter's recorded `remember{}`
    // values for real, so it must be side-effect-safe on an idle interpreter).
    hook.onActivityDestroyed(Activity())

    // Idempotent per process: a second dispatcher lookup is the same instance and registers nothing.
    assertSame(dispatcher, HotSwanRoot.dispatcherForApplication(app))
    assertEquals(1, app.registered.size)
  }

  /**
   * A `register` that throws must leave the Application unclaimed so the hook can still be installed
   * later, and must not escape `HotSwanRoot`'s catch.
   *
   * Taking the latch before the call would mark the Application as hooked forever on a throw, and
   * because the sole call site sits inside `dispatchers.computeIfAbsent`, whose body never re-runs for a
   * key, the hook could never be installed again for that process. An `AbstractMethodError` (what a
   * stubbed/mocked Application raises) also checks the catch is wide enough: catching only `Exception`
   * would let it propagate out of `computeIfAbsent` and abort dispatcher creation, leaving the process
   * with no interpreter at all.
   */
  @Test
  fun `a register that throws neither latches the Application nor aborts dispatcher creation`() {
    val app = Application()
    var clears = 0

    assertThrows(AbstractMethodError::class.java) {
      installActivityDestroyedCacheClearOnce(app, register = { throw AbstractMethodError("stubbed Application") }) { clears++ }
    }

    // Not latched: a later attempt still gets to register.
    val registered = mutableListOf<Application.ActivityLifecycleCallbacks>()
    assertTrue(
      "a failed registration must not permanently mark the Application as hooked",
      installActivityDestroyedCacheClearOnce(app, register = { registered += it }) { clears++ },
    )
    assertEquals(1, registered.size)
    registered.single().onActivityDestroyed(Activity())
    assertEquals("the retry's hook is live", 1, clears)

    // …and the same Error thrown from the real seam is swallowed by HotSwanRoot: the dispatcher is
    // still created (an Error escaping `computeIfAbsent` would leave the process interpreter-less).
    val throwingApp = RecordingApplication { throw AbstractMethodError("registerActivityLifecycleCallbacks") }
    assertNotNull(
      "a throwing Application.registerActivityLifecycleCallbacks must not abort dispatcher creation",
      HotSwanRoot.dispatcherForApplication(throwingApp),
    )
    assertTrue(
      "the failed install must leave the Application unclaimed, so a later call can retry",
      installActivityDestroyedCacheClearOnce(throwingApp, register = { registered += it }) { clears++ },
    )
  }
}
