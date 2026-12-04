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

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The literal fast path's invalidation seam, exercised against Compose's own read tracking.
 *
 * `SnapshotStateObserver` is not a mock of the mechanism; it is the mechanism a `Composition` uses
 * to attach a snapshot read to the scope that performed it (`CompositionImpl` installs the same
 * `readObserver`, and `Recomposer` reacts to the same apply notification). A wrapper read inside
 * [SnapshotStateObserver.observeReads] therefore subscribes exactly the way a wrapper read inside a
 * recompose scope does, and a bump invalidates it the same way, which is why `HotSwanV2Server` does
 * not walk the tree for a literal-only patch.
 *
 * What the tests defend:
 *  - reads subscribe, so the bump may be the only invalidation;
 *  - only readers are notified, every instance of a multi-instance composable included;
 *  - the miss path subscribes, so the very first patch of a session has subscribers;
 *  - reads outside composition are inert, because the interpreter runs arbitrary bytecode off-thread.
 */
class SnapshotLiteralInvalidationTest {

  /** Runs the observer's change callbacks inline, so a notification is observable synchronously. */
  private lateinit var observer: SnapshotStateObserver

  private val notified = mutableListOf<Any>()

  @Before fun setUp() {
    Interpreter.invalidateLiteralOverlayForTesting()
    Interpreter.takeLiteralReadProbe()
    notified.clear()
    observer = SnapshotStateObserver { it() }
    observer.start()
  }

  @After fun tearDown() {
    observer.stop()
    observer.clear()
    Interpreter.invalidateLiteralOverlayForTesting()
    Interpreter.takeLiteralReadProbe()
  }

  /**
   * Records [scope] when anything it read is written.
   *
   * One instance, held in a field, and that is load-bearing. `SnapshotStateObserver` keys its
   * internal `ObservedScopeMap` by the identity of this callback, and `::onChanged` allocates a fresh
   * bound reference at every evaluation, so passing it inline would give every `observeReads` call
   * its own scope map that notifies separately. Every scope would then appear once per
   * re-observation, breaking any "exactly once" assertion as soon as a test re-composes a scope (as
   * the per-key tests below must).
   */
  private val onChanged: (Any) -> Unit = { scope -> notified += scope }

  private fun observing(scope: Any, block: () -> Unit) =
    observer.observeReads(scope, onChanged, block)

  /** What `handleLiteralPatch` does on the main thread, minus the server. */
  private fun bump(vararg keys: String) {
    assertTrue(
      "the seam must be live in this JVM — compose-runtime is a testImplementation dep",
      Interpreter.bumpLiteralVersion(keys.toSet()),
    )
  }

  @Test
  fun `a wrapper read subscribes the reading scope, and a patch invalidates it`() {
    Interpreter.applyLiteralPatch(mapOf("Home.kt:10" to 1))
    observing("reader") { Interpreter.literalInt("Home.kt:10", 0) }
    assertEquals("nothing is invalidated until a patch bumps", emptyList<Any>(), notified)
    bump("Home.kt:10")
    assertEquals(listOf<Any>("reader"), notified)
  }

  @Test
  fun `THE POINT — only scopes that read a literal are invalidated, never the whole tree`() {
    // Many scopes, one of them a literal reader. A whole-tree pass would re-run all of them; this
    // seam must touch exactly one.
    Interpreter.applyLiteralPatch(mapOf("Home.kt:10" to 1))
    repeat(200) { i -> observing("plain-$i") { /* no literal read at all */ } }
    observing("reader") { Interpreter.literalInt("Home.kt:10", 0) }
    bump("Home.kt:10")
    assertEquals(
      "a bump must cost exactly the literal readers — this is the 448-scope forced pass being removed",
      listOf<Any>("reader"),
      notified,
    )
  }

  @Test
  fun `EVERY instance that read is invalidated — the per-INSTANCE property the walk could not prove`() {
    // A multi-instance skippable composable: subscription is recorded by the reader, so every
    // instance that read is subscribed by construction, including the visible one.
    Interpreter.applyLiteralPatch(mapOf("Card.kt:77" to 1))
    val instances = (0 until 9).map { "NavigationTitle#$it" }
    instances.forEach { instance -> observing(instance) { Interpreter.literalInt("Card.kt:77", 0) } }
    bump("Card.kt:77")
    assertEquals(instances.toSet(), notified.toSet())
    assertEquals("each instance exactly once", instances.size, notified.size)

    // ...and again on the narrow path, which a second save takes. The first bump above created the
    // key's token; Compose re-runs every invalidated scope, so each instance re-reads and subscribes
    // to that token. A per-instance miss here would be a stale instance coming back through the
    // narrowing.
    notified.clear()
    instances.forEach { instance -> observing(instance) { Interpreter.literalInt("Card.kt:77", 0) } }
    Interpreter.applyLiteralPatch(mapOf("Card.kt:77" to 2))
    bump("Card.kt:77")
    assertEquals(instances.toSet(), notified.toSet())
    assertEquals("each instance exactly once, narrowed", instances.size, notified.size)
  }

  @Test
  fun `the MISS path subscribes too — or the FIRST patch of a session would reach nobody`() {
    // No overlay entry, so the wrapper takes `?: return default`. That is the state of every literal
    // in the app until its first patch: if the subscription lived behind the hit, the patch that
    // creates the entry could never invalidate the scope that will render it.
    assertFalse(Interpreter.hasLiteralPatches)
    observing("reader") {
      assertEquals(28, Interpreter.literalInt("MainNavigationBar.kt:2762", 28))
    }
    Interpreter.applyLiteralPatch(mapOf("MainNavigationBar.kt:2762" to 56))
    bump("MainNavigationBar.kt:2762")
    assertEquals(listOf<Any>("reader"), notified)
  }

  @Test
  fun `all eleven wrapper families subscribe — a family missed here never reflects a patch`() {
    val keys = listOf(
      "k:string", "k:int", "k:long", "k:float", "k:double", "k:boolean", "k:char",
      "res:string:a", "res:integer:b", "res:color:c", "res:dimen:d",
    )
    keys.forEach { key ->
      observing(key) {
        when (key) {
          "k:string" -> Interpreter.literalString(key, "")
          "k:int" -> Interpreter.literalInt(key, 0)
          "k:long" -> Interpreter.literalLong(key, 0L)
          "k:float" -> Interpreter.literalFloat(key, 0f)
          "k:double" -> Interpreter.literalDouble(key, 0.0)
          "k:boolean" -> Interpreter.literalBoolean(key, false)
          "k:char" -> Interpreter.literalChar(key, ' ')
          "res:string:a" -> Interpreter.resourceString(key, "")
          "res:integer:b" -> Interpreter.resourceInt(key, 0)
          "res:color:c" -> Interpreter.resourceColor(key, 0L)
          "res:dimen:d" -> Interpreter.resourceDp(key, 0f)
        }
      }
    }
    bump(*keys.toTypedArray())
    assertEquals(keys.toSet(), notified.toSet())
  }

  @Test
  fun `a read OUTSIDE composition subscribes nothing, throws nothing, and leaks no observer`() {
    // The interpreter executes arbitrary bytecode, so a wrapper can run with no composer on the
    // stack and on any thread. A snapshot read there resolves the global snapshot, whose readObserver
    // is null: no subscription, no allocation, no throw.
    Interpreter.applyLiteralPatch(mapOf("Bg.kt:1" to 7))
    repeat(1_000) { assertEquals(7, Interpreter.literalInt("Bg.kt:1", 0)) }
    val offThread = Thread { repeat(1_000) { Interpreter.literalInt("Bg.kt:1", 0) } }
    offThread.start()
    offThread.join()
    bump("Bg.kt:1")
    assertEquals("reads outside an observed scope must subscribe nobody", emptyList<Any>(), notified)

    // ...and having read outside must not have poisoned the tracking for a scope that reads properly.
    observing("reader") { Interpreter.literalInt("Bg.kt:1", 0) }
    bump("Bg.kt:1")
    assertEquals(listOf<Any>("reader"), notified)
  }

  @Test
  fun `WHY THE SEAM IS PRIMED — a state created inside the read that observes it subscribes NOBODY`() {
    // A state created lazily during the same composition pass that reads it establishes no
    // dependency, on the JVM as on Kotlin/Native (where iOS has a matching `Interpreter.prime()`).
    // So `Interpreter.literalSignal` being built at class init, and `primeLiteralInvalidation()`
    // being called from `HotSwanV2Server.start()` before the first composition, is load-bearing: a
    // lazily created state would silently swallow the first patch of a session. This locks that
    // ordering.
    var signal: LiteralInvalidationSignal? = null
    observing("reader") {
      signal = SnapshotLiteralInvalidationSignal() // created *inside* the observed read
      signal!!.observe("Any.kt:1")
    }
    signal!!.bump(setOf("Any.kt:1"))
    assertEquals(
      "a state born inside the observation is not a dependency of it — hence the prime",
      emptyList<Any>(),
      notified,
    )
    // A fresh observation of the same signal is not notified either. That is deliberately not
    // asserted, since it is third-party behaviour we do not want to freeze; the remedy for both is the
    // same: create the state before composition.
  }

  // ── per-key narrowing ─────────────────────────────────────────────────────
  //
  // One token per patched key instead of one for everything, so an edit recomposes the readers of
  // the keys it touched rather than every scope that reads some literal. The four tests below are
  // the correctness price of that, and the second one is the one that can go wrong silently.

  /** Compose re-runs every invalidated scope; that re-read is what re-subscribes it. */
  private fun recompose(vararg scopes: Pair<String, () -> Unit>) {
    notified.clear()
    scopes.forEach { (scope, read) -> observing(scope) { read() } }
  }

  @Test
  fun `NARROWING — a repeat patch of one key leaves the readers of another key alone`() {
    val a = "A.kt:1"
    val b = "B.kt:2"
    observing("readerA") { Interpreter.literalInt(a, 0) }
    observing("readerB") { Interpreter.literalInt(b, 0) }
    // First patch of each key: coarse by construction, because their readers subscribed before the
    // keys had tokens. Both must be reached: that is the fallback, not a bug.
    Interpreter.applyLiteralPatch(mapOf(a to 1, b to 1))
    bump(a, b)
    assertEquals(setOf<Any>("readerA", "readerB"), notified.toSet())

    recompose("readerA" to { Interpreter.literalInt(a, 0) }, "readerB" to { Interpreter.literalInt(b, 0) })
    Interpreter.applyLiteralPatch(mapOf(a to 2))
    bump(a)
    assertEquals(
      "editing A must not recompose B's readers — this is the whole point of per-key invalidation",
      listOf<Any>("readerA"),
      notified,
    )
  }

  @Test
  fun `THE SILENT ONE — the SECOND patch of a key must still reach its reader`() {
    // A token created by patch 1 has its first `StateRecord` stamped with the global snapshot id of
    // that moment. Compose only records a modification (and so only notifies) for a write that lands
    // in a later snapshot than the record it overwrites, so if nothing advanced the global snapshot
    // in between, patch 2's write is applied in place and reaches nobody. What advances it is the
    // coarse `shared` bump patch 1 performs plus its `sendApplyNotifications`. Delete that bump and
    // this test goes red: a second save of the same literal would silently not land behind a green
    // report.
    val key = "Card.kt:77"
    observing("reader") { Interpreter.literalInt(key, 0) }
    Interpreter.applyLiteralPatch(mapOf(key to 1))
    bump(key)
    assertEquals(listOf<Any>("reader"), notified)

    recompose("reader" to { Interpreter.literalInt(key, 0) })
    Interpreter.applyLiteralPatch(mapOf(key to 2))
    bump(key)
    assertEquals("the second save of the same literal must not be swallowed", listOf<Any>("reader"), notified)

    // ...and a third, so "it works once more after the coarse pass" cannot be mistaken for "it works".
    recompose("reader" to { Interpreter.literalInt(key, 0) })
    Interpreter.applyLiteralPatch(mapOf(key to 3))
    bump(key)
    assertEquals(listOf<Any>("reader"), notified)
    assertEquals(3, Interpreter.literalInt(key, 0))
  }

  @Test
  fun `AN UNKNOWN KEY REACHES ITS READER — the fallback is the shared token, never a search`() {
    // The runtime has no key manifest (the compiler's stays in the host's build dir, and reading
    // one on the device would be slow and blind to splitter-refused classes and `res:*` keys). So "a
    // key we have never seen" has to be ordinary: no token means the shared token, which every
    // reader of a token-less key is subscribed to.
    val known = "A.kt:1"
    val unknown = "Never.kt:99"
    observing("readerKnown") { Interpreter.literalInt(known, 0) }
    Interpreter.applyLiteralPatch(mapOf(known to 1))
    bump(known)
    recompose("readerKnown" to { Interpreter.literalInt(known, 0) })

    observing("readerUnknown") { Interpreter.literalInt(unknown, 0) }
    Interpreter.applyLiteralPatch(mapOf(unknown to 5))
    bump(unknown)
    assertTrue("a key with no token must still reach its reader: $notified", "readerUnknown" in notified)
    assertEquals(5, Interpreter.literalInt(unknown, 0))
  }

  @Test
  fun `A SCOPE THAT READS BOTH — a tokenised key and a token-less one — is reached by either`() {
    val tokenised = "A.kt:1"
    val plain = "B.kt:2"
    observing("reader") {
      Interpreter.literalInt(tokenised, 0)
      Interpreter.literalInt(plain, 0)
    }
    Interpreter.applyLiteralPatch(mapOf(tokenised to 1))
    bump(tokenised)
    recompose(
      "reader" to {
        Interpreter.literalInt(tokenised, 0)
        Interpreter.literalInt(plain, 0)
      },
    )
    // The reader now holds both subscriptions: the tokenised key's own, and the shared one it took
    // for `plain`. Either patch must reach it.
    Interpreter.applyLiteralPatch(mapOf(tokenised to 2))
    bump(tokenised)
    assertEquals("the tokenised key", listOf<Any>("reader"), notified)

    recompose(
      "reader" to {
        Interpreter.literalInt(tokenised, 0)
        Interpreter.literalInt(plain, 0)
      },
    )
    Interpreter.applyLiteralPatch(mapOf(plain to 9))
    bump(plain)
    assertEquals("the token-less key", listOf<Any>("reader"), notified)
  }

  @Test
  fun `the bump is what notifies — merging the map alone must not`() {
    // `applyLiteralPatch` runs on the socket thread and deliberately does not bump; if it did, the
    // invalidation would be scheduled from the wrong thread. See `Interpreter.bumpLiteralVersion`.
    observing("reader") { Interpreter.literalInt("Home.kt:10", 0) }
    Interpreter.applyLiteralPatch(mapOf("Home.kt:10" to 1))
    Snapshot.sendApplyNotifications()
    assertEquals("merging the overlay is not an invalidation", emptyList<Any>(), notified)
    bump("Home.kt:10")
    assertEquals(listOf<Any>("reader"), notified)
  }
}
