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

import com.skydoves.compose.hotswan.interpreter.runtime.testutil.StubArtBridge
import com.skydoves.compose.hotswan.protocol.Messages
import com.skydoves.compose.hotswan.protocol.Protocol
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.ServerSocket

/**
 * The `0x0F` literal fast path must report whether anything actually read the patched values, not
 * only how many map entries it wrote.
 *
 *  1. `Interpreter.applyLiteralPatch` returns `typedValues.size`, a receipt for map insertions.
 *     Nothing in the write path can see whether a compiler-emitted wrapper exists for a key, so a
 *     literal the compiler skipped (every literal inside a `remember{}`/`Composer.cache` lambda,
 *     every `res:*` whose call site no `ResourceWrapTransformer` reached) still counts as patched,
 *     and on that count alone the IDE would report a literal reload over a screen that never changed.
 *  2. A recompose failure must reach the reload confirmation, not only logcat; the reply itself
 *     still says `ok`, since it precedes the recompose.
 *  3. `LiteralPatchResponse` carries a generation, so render confirmation (the mechanism that
 *     catches "applied but the composition threw") covers this path too.
 *  4. `res:*` keys have no manifest gate (the compiler writes none for resource keys, and cannot:
 *     the manifest is keyed by Kotlin source file), so the device-side read probe is their only
 *     signal. A resource edit that nothing read is reported, not repaired: there is no Gradle
 *     fallback for it.
 *
 * The runtime measures instead of asserting: a read probe over exactly the keys this patch wrote,
 * recorded by the wrappers themselves and read at the settle, the only moment the answer exists.
 *
 * `observed < patched` is deliberately not an error anywhere in this file. A user editing a literal
 * on a screen they are not looking at reads nothing, and flagging that would be a false alarm on a
 * healthy reload.
 */
class LiteralPatchHonestyTest {

  /**
   * Runs every post inline (the unit environment has no looper) and lets a test inject an action
   * between the recompose post and the drain post, i.e. exactly inside the window the read probe is
   * armed for. That is where a real recomposition's wrapper reads happen, and it is reachable
   * without adding a single test-only hook to production code.
   */
  private class ScriptedMainThread(private val duringWindow: () -> Unit = {}) : MainThreadExecutor {
    override fun post(action: () -> Unit) {
      action()
      duringWindow()
    }
    override fun postDelayed(delayMs: Long, action: () -> Unit) = action()
  }

  private fun freePort(): Int = ServerSocket(0).use { it.localPort }

  private fun server(duringWindow: () -> Unit = {}) = HotSwanV2Server(
    InterpreterDispatcher(ClassTable(), StubArtBridge()),
    javaClass.classLoader!!,
    basePort = freePort(),
    mainThread = ScriptedMainThread(duringWindow),
  )

  private fun patchPayload(patches: Map<String, String>, types: Map<String, String>): ByteArray =
    Protocol.encodeLiteralPatch(Messages.LiteralPatchData(patches = patches, types = types))
      .let { frame -> frame.copyOfRange(5, frame.size) }

  private val originalSink = HotLog.sink

  @Before fun isolate() {
    // Both the overlay and the probe live on the `Interpreter` object, i.e. they are process-global.
    // `invalidateLiteralOverlayForTesting`'s own KDoc says why this matters: "a leaked entry from a
    // sibling test would make an assertion pass for the wrong reason". Every `handleLiteralPatch`
    // below merges into that map, so isolate on both sides of every test, not just after.
    Interpreter.invalidateLiteralOverlayForTesting()
    Interpreter.takeLiteralReadProbe()
  }

  @After fun cleanUp() {
    HotLog.sink = originalSink
    Interpreter.invalidateLiteralOverlayForTesting()
    Interpreter.takeLiteralReadProbe()
  }

  // ── the probe itself ──────────────────────────────────────────────────────────────────────

  /** The overlay entries every wrapper family needs for its read to be a typed hit. */
  private fun overlayAllFamilies() {
    Interpreter.applyLiteralPatch(
      mapOf(
        "k:string" to "s", "k:int" to 1, "k:long" to 1L, "k:float" to 1f, "k:double" to 1.0,
        "k:boolean" to true, "k:char" to 'c',
        "res:string:a" to "s", "res:integer:b" to 1, "res:color:c" to 1L, "res:dimen:d" to 1f,
      ),
    )
  }

  @Test
  fun `DISARMED — a wrapper read records nothing and costs nothing`() {
    overlayAllFamilies()
    Interpreter.takeLiteralReadProbe()
    assertNull("nothing armed ⇒ no probe at all", Interpreter.peekLiteralReadProbe())
    Interpreter.literalInt("k:int", 7)
    Interpreter.resourceString("res:string:a", "x")
    assertNull(
      "the disarmed path must not allocate or record — it runs under every literal in the app",
      Interpreter.peekLiteralReadProbe(),
    )
  }

  @Test
  fun `ARMED — every wrapper family records the key it was asked for`() {
    overlayAllFamilies()
    Interpreter.armLiteralReadProbe()
    // All eleven wrappers are the compiler's emission targets; a family missed here is a family
    // whose keys would silently read as "nothing used your patch".
    Interpreter.literalString("k:string", "")
    Interpreter.literalInt("k:int", 0)
    Interpreter.literalLong("k:long", 0L)
    Interpreter.literalFloat("k:float", 0f)
    Interpreter.literalDouble("k:double", 0.0)
    Interpreter.literalBoolean("k:boolean", false)
    Interpreter.literalChar("k:char", ' ')
    Interpreter.resourceString("res:string:a", "")
    Interpreter.resourceInt("res:integer:b", 0)
    Interpreter.resourceColor("res:color:c", 0L)
    Interpreter.resourceDp("res:dimen:d", 0f)
    val seen = Interpreter.takeLiteralReadProbe()
    assertNotNull(seen)
    assertEquals(
      "every wrapper family must report, or its keys read as never-used",
      setOf(
        "k:string", "k:int", "k:long", "k:float", "k:double", "k:boolean", "k:char",
        "res:string:a", "res:integer:b", "res:color:c", "res:dimen:d",
      ),
      seen,
    )
  }

  @Test
  fun `THE FALSE GREEN — a read whose TYPE does not match is not evidence of anything`() {
    // The analyzer types values from source text, so an `"int"`-tagged value can land under a key
    // whose wrapper wants `Long` (`resourceColor`) or `Float` (`resourceDp`). The `as?` then misses,
    // the wrapper returns `default`, and the screen keeps the old value, so a probe that recorded
    // before the cast would report the key as read by the running composition: a false green.
    Interpreter.applyLiteralPatch(mapOf("res:color:wrongtype" to 5))
    Interpreter.armLiteralReadProbe()
    val rendered = Interpreter.resourceColor("res:color:wrongtype", default = 99L)
    assertEquals("the wrapper must fall back to the baked default", 99L, rendered)
    assertEquals(
      "a read that could not use the patched value is NOT evidence the patch is live",
      emptySet<String>(),
      Interpreter.takeLiteralReadProbe(),
    )
  }

  @Test
  fun `a key with NO overlay entry is not recorded — only a patched key is evidence`() {
    Interpreter.armLiteralReadProbe()
    Interpreter.literalInt("never-patched", 7)
    assertEquals(emptySet<String>(), Interpreter.takeLiteralReadProbe())
  }

  @Test
  fun `taking the probe DISARMS it — a stale window cannot answer the next patch`() {
    Interpreter.applyLiteralPatch(mapOf("k" to 1))
    Interpreter.armLiteralReadProbe()
    Interpreter.literalInt("k", 1)
    assertEquals(setOf("k"), Interpreter.takeLiteralReadProbe())
    assertNull(Interpreter.takeLiteralReadProbe())
    Interpreter.literalInt("k", 1)
    assertNull("a read after the window closed must not be attributed to it", Interpreter.peekLiteralReadProbe())
  }

  @Test
  fun `a key read many times counts ONCE — the question is whether anything read it`() {
    Interpreter.applyLiteralPatch(mapOf("k" to 1))
    Interpreter.armLiteralReadProbe()
    repeat(50) { Interpreter.literalInt("k", 1) }
    assertEquals(setOf("k"), Interpreter.takeLiteralReadProbe())
  }

  // ── the settle ────────────────────────────────────────────────────────────────────────────

  @Test
  fun `THE POINT — a patch whose keys NOTHING reads settles as observed=0, not as success`() {
    val s = server()
    // No wrapper is ever called for these keys, exactly as for the un-wrapped `remember{}`-scope and
    // `res:*` families. Without the probe, the only answer this path could give is `patched:2`.
    val reply = s.handleLiteralPatch(
      patchPayload(mapOf("Home.kt:10" to "5", "res:string:title" to "hi"), mapOf("Home.kt:10" to "int")),
    )
    assertTrue(reply.ok)
    assertEquals("the map really did take both — that part was never in doubt", 2, reply.patched)
    assertTrue("the fast path must name a generation to ask about", reply.reloadGeneration >= 0)

    val confirm = s.buildReloadConfirm(s.awaitSettle(reply.reloadGeneration, 0))
    assertEquals(2, confirm.literalKeysPatched)
    assertEquals(
      "nothing read them, and that is exactly what the confirm must report",
      0,
      confirm.literalKeysObserved,
    )
  }

  @Test
  fun `a patch whose keys ARE read settles as observed=patched`() {
    // The read is injected inside the armed window (see [ScriptedMainThread]), the same place a
    // real recomposition's wrapper call lands.
    val s = server { Interpreter.literalInt("Home.kt:10", 0) }
    val reply = s.handleLiteralPatch(
      patchPayload(mapOf("Home.kt:10" to "5"), mapOf("Home.kt:10" to "int")),
    )
    val confirm = s.buildReloadConfirm(s.awaitSettle(reply.reloadGeneration, 0))
    assertEquals(1, confirm.literalKeysPatched)
    assertEquals("a wrapper read it during the window \u21d2 proven live", 1, confirm.literalKeysObserved)
  }

  @Test
  fun `a key read that was NOT part of this patch is not counted as coverage`() {
    val s = server { Interpreter.literalInt("SomeOtherFile.kt:999", 0) }
    val reply = s.handleLiteralPatch(
      patchPayload(mapOf("Home.kt:10" to "5"), mapOf("Home.kt:10" to "int")),
    )
    val confirm = s.buildReloadConfirm(s.awaitSettle(reply.reloadGeneration, 0))
    assertEquals(
      "the app reads wrapped literals constantly; only THIS patch's keys are evidence for it",
      0,
      confirm.literalKeysObserved,
    )
  }

  @Test
  fun `a recompose that THREW reaches the confirmation instead of only logcat`() {
    // Driven through the real production `catch`, with no test-only hook: `HotLog.sink` is a public
    // settable seam, and the last statement inside the literal recompose's `try` is a `HotLog.i`.
    // A sink that throws there is a genuine production shape (a logging backend that fails), and it
    // reaches the same `catch (e: Exception)` an invalidation failure would.
    val real = HotLog.sink
    HotLog.sink = HotLog.Sink { level, tag, msg, t ->
      // Only the in-try INFO line throws; the catch's own `HotLog.e` must still get through, or the
      // throwable would escape the block being tested.
      if (level == 'I' && msg.startsWith("literal-patch recompose:")) {
        throw IllegalStateException("SIMULATED main-thread failure")
      }
      real.log(level, tag, msg, t)
    }
    val s = server()
    val reply = s.handleLiteralPatch(
      patchPayload(mapOf("Home.kt:10" to "5"), mapOf("Home.kt:10" to "int")),
    )
    assertTrue("the reply itself is unchanged \u2014 it precedes the recompose by design", reply.ok)
    val confirm = s.buildReloadConfirm(s.awaitSettle(reply.reloadGeneration, 0))
    assertTrue(
      "the throwable must reach the pusher, not just logcat: ${confirm.invalidationError}",
      confirm.invalidationError.contains("SIMULATED main-thread failure"),
    )
    assertTrue("\u2026and an old pusher's `threw` test must fire too", confirm.caughtCount > 0)
  }

  @Test
  fun `the literal drain cap stays well under the IDE's confirm budget`() {
    // Cross-module invariant, mirrored on the IDE side (`HonestSurfaceTest`): the device must
    // publish its settle before the pusher stops waiting, or the verdict is unobservable by
    // construction. Sharing the reload cap would make the floor 21 × 120 = 2 520 ms, 20 ms past the
    // budget.
    assertTrue(
      "the literal drain ceiling must stay sub-second: ${HotSwanV2Server.LITERAL_DRAIN_DEADLINE_MS}ms",
      HotSwanV2Server.LITERAL_DRAIN_DEADLINE_MS < 1_000L,
    )
  }

  @Test
  fun `the drain's bound is a DEADLINE, so the cadence cannot silently re-scale it`() {
    // The bound is a deadline, not a poll count, for two reasons. (a) `(count + 1) × cadence` is a
    // floor whenever the predicate is unsatisfiable, not a ceiling (the trap `MAX_SETTLE_WAIT_MS`'s
    // KDoc records for the reload path). (b) A count is stated in the wrong unit: shortening the
    // cadence to make the drain finer would silently shorten the budget too, possibly to before the
    // composition has run on a real device, publishing `settled` over an unread screen.
    //
    // The count that remains exists only to bound recursion under a `postDelayed`-runs-inline
    // executor, so it must stay comfortably above deadline/cadence or it would become the real
    // bound again on a device.
    val cadenceMs = 24L
    assertTrue(
      "the poll count must not be reachable before the deadline on a real Handler: " +
        "${HotSwanV2Server.MAX_LITERAL_DRAIN_POLLS} × ${cadenceMs}ms vs " +
        "${HotSwanV2Server.LITERAL_DRAIN_DEADLINE_MS}ms",
      HotSwanV2Server.MAX_LITERAL_DRAIN_POLLS * cadenceMs > HotSwanV2Server.LITERAL_DRAIN_DEADLINE_MS,
    )
  }

  @Test
  fun `a patch that applied NOTHING reports no generation, so no pusher opens a socket for it`() {
    val s = server()
    val reply = s.handleLiteralPatch(patchPayload(emptyMap(), emptyMap()))
    assertEquals(0, reply.patched)
    assertEquals("nothing to confirm ⇒ the capability signal must stay -1", -1L, reply.reloadGeneration)
  }

  @Test
  fun `+ONLY — a literal patch leaves a reload's interpreter window completely alone`() {
    // The literal and reload paths use disjoint generation counters. With a shared counter a patch
    // would supersede an in-flight reload and cancel all four of `finishReloadSettle`'s guarded
    // duties: the interpreter disarm, the struct-restore re-walk, the keyless-body flush, and
    // `latchCompositionSchemaChange` (whose loss shows as a blank screen). The patch has no business
    // in the reload's window at all, and the reload still owns it.
    val s = server()
    val itp = InterpreterDispatcherAccess.interpreterOf(s)
    val reinit: Map<Any, IntArray> = mapOf("com/example/Foo" to intArrayOf(0))
    itp.hotReloadCacheReinit = reinit
    itp.hotReloadSkipCacheRestore = true

    s.handleLiteralPatch(patchPayload(mapOf("Home.kt:10" to "5"), mapOf("Home.kt:10" to "int")))

    assertEquals("a patch must not disarm a reload's re-init map", reinit, itp.hotReloadCacheReinit)
    assertEquals(true, itp.hotReloadSkipCacheRestore)
  }

  /** Reaches the dispatcher's interpreter without widening any production surface. */
  private object InterpreterDispatcherAccess {
    fun interpreterOf(server: HotSwanV2Server): StackInterpreter {
      val f = HotSwanV2Server::class.java.getDeclaredField("dispatcher").apply { isAccessible = true }
      return (f.get(server) as InterpreterDispatcher).interpreter
    }
  }

  /**
   * Queues every post so a test can interleave two patches the way a real looper does: patch A's
   * recompose and drain are still pending when patch B arrives. Nothing about this is exotic: it is
   * the ordinary fast-typing loop, two saves inside one settle.
   */
  private class QueuedMainThread : MainThreadExecutor {
    private val queue = ArrayDeque<() -> Unit>()
    override fun post(action: () -> Unit) { queue.addLast(action) }
    override fun postDelayed(delayMs: Long, action: () -> Unit) { queue.addLast(action) }

    /** Runs everything currently queued, including anything those actions enqueue. */
    fun drain() {
      var guard = 0
      while (queue.isNotEmpty() && guard++ < 500) queue.removeFirst().invoke()
    }
  }

  /**
   * Like [QueuedMainThread] but stepped, so a test can stand exactly where a premature settle would
   * stand: after the invalidate post, after the first drain poll, and **before** the composition has
   * run. [QueuedMainThread.drain] cannot express that: it runs the whole queue, so a settle
   * published at poll 0 and one published at the deadline look identical to it.
   */
  private class SteppedMainThread : MainThreadExecutor {
    private val queue = ArrayDeque<() -> Unit>()
    override fun post(action: () -> Unit) { queue.addLast(action) }
    override fun postDelayed(delayMs: Long, action: () -> Unit) { queue.addLast(action) }
    fun step(): Boolean {
      val a = queue.removeFirstOrNull() ?: return false
      a()
      return true
    }
    fun drain() {
      var guard = 0
      while (queue.isNotEmpty() && guard++ < 500) queue.removeFirst().invoke()
    }
  }

  @Test
  fun `THE PREMATURE SETTLE — no settle may be published before the composition has run`() {
    // The failure this confirmation exists to prevent, stated as an ordering. `settled` must mean
    // "the composition ran and the screen is right", and only the drain refusing to publish until
    // the recompose has drained makes it mean that. A drain that ends at its first poll reports
    // `settled=true` over a screen nothing has touched yet and, because the settle consumes the read
    // probe, also reports `read-by-a-wrapper=0` for a patch that was about to be read: a false
    // success and a false warning from the same mistake.
    //
    // This fails for `LITERAL_DRAIN_DEADLINE_MS = 0`, for `MAX_LITERAL_DRAIN_POLLS = 0`, and for a
    // poll that exits unconditionally.
    val main = SteppedMainThread()
    val s = HotSwanV2Server(
      InterpreterDispatcher(ClassTable(), StubArtBridge()),
      javaClass.classLoader!!,
      basePort = freePort(),
      mainThread = main,
    )
    val reply = s.handleLiteralPatch(patchPayload(mapOf("C.kt:9" to "3"), mapOf("C.kt:9" to "int")))
    assertTrue(reply.ok)
    assertNull(
      "the reply precedes the main thread entirely — there cannot be a settle yet",
      s.awaitSettle(reply.reloadGeneration, 0),
    )
    assertTrue("the invalidate post", main.step())
    assertNull(
      "bumping the version is not evidence about the screen: Compose has not recomposed anything yet",
      s.awaitSettle(reply.reloadGeneration, 0),
    )
    assertTrue("the first drain poll", main.step())
    assertNull(
      "…and neither is one poll. Nothing has recomposed, so nothing may be reported as settled",
      s.awaitSettle(reply.reloadGeneration, 0),
    )
    // Now the composition runs and a compiler-emitted wrapper consumes this patch's key: the event
    // the settle is supposed to report on.
    Interpreter.literalInt("C.kt:9", 0)
    main.drain()

    val c = s.buildReloadConfirm(s.awaitSettle(reply.reloadGeneration, 0))
    assertTrue("only now is there a settle at all", c.settled)
    assertEquals(
      "a read that arrived after the first poll is exactly what the drain exists to wait for",
      1,
      c.literalKeysObserved,
    )
    // There is no `androidx.compose.runtime` on this source set's classpath by construction (see
    // `interpreter-runtime-core/build.gradle.kts`), so `recomposerIdle` cannot be proven here and
    // the drain necessarily ended on its own bound. It must say so rather than claim the Recomposer
    // is idle: the settle is still published (the read evidence above is real), but `idle` is the
    // field that says whether anything proved quiescence, and here nothing did.
    assertFalse(
      "a drain that ended on its bound must not report the Recomposer as idle",
      c.recomposerIdle,
    )
  }

  @Test
  fun `+ONLY — a SUPERSEDED patch does not steal the newer patch's read evidence`() {
    // Both patches share one process-global probe. If a superseded settle consumed it, it would
    // report the newer patch's reads as its own and leave the newer patch (the one the user is
    // waiting on) with nothing to read, i.e. silently back to "not measured".
    val main = QueuedMainThread()
    val s = HotSwanV2Server(
      InterpreterDispatcher(ClassTable(), StubArtBridge()),
      javaClass.classLoader!!,
      basePort = freePort(),
      mainThread = main,
    )
    val a = s.handleLiteralPatch(patchPayload(mapOf("A.kt:1" to "1"), mapOf("A.kt:1" to "int")))
    val b = s.handleLiteralPatch(patchPayload(mapOf("B.kt:2" to "2"), mapOf("B.kt:2" to "int")))
    assertTrue(b.reloadGeneration > a.reloadGeneration)
    // A wrapper read arrives during B's window (A's is already superseded).
    Interpreter.literalInt("B.kt:2", 0)
    main.drain()

    val newest = s.buildReloadConfirm(s.awaitSettle(b.reloadGeneration, 0))
    assertEquals("the newest patch must keep its own evidence", b.reloadGeneration, newest.generation)
    assertEquals(1, newest.literalKeysPatched)
    assertEquals("B's key WAS read, and B is the one being asked about", 1, newest.literalKeysObserved)
  }

  @Test
  fun `a RELOAD between two patches cannot shift either patch's generation`() {
    // The counters are disjoint (see `HotSwanV2Server.literalPatchGeneration`). Asserting
    // `second == first + 1` over back-to-back patches cannot tell whether the reply echoes the
    // captured generation or re-reads the counter; interleaving a reload is what discriminates.
    val s = server()
    val first = s.handleLiteralPatch(patchPayload(mapOf("a" to "1"), mapOf("a" to "int")))
    s.handleReload(
      Messages.InterpreterReloadRequest(buildId = "b1", compilerPluginVersion = "t", interpClasses = emptyMap()),
    )
    val second = s.handleLiteralPatch(patchPayload(mapOf("b" to "2"), mapOf("b" to "int")))
    assertEquals(
      "a reload must not consume a literal generation",
      first.reloadGeneration + 1,
      second.reloadGeneration,
    )
    assertTrue(
      "…and a literal generation must be far above any reload's, so the two can never be confused",
      first.reloadGeneration >= HotSwanV2Server.LITERAL_GENERATION_BASE,
    )
  }

  @Test
  fun `a reload's confirm is never answered by a literal patch's settle`() {
    // The runtime half of the misattribution guard. `awaitSettle` answers `generation >= asked`, so
    // with one shared counter a patch's clean record (`caught=[]`, settled) would answer an older
    // reload's ask: a false green that older pushers cannot detect. Disjoint counters plus separate
    // slots make it unreachable.
    val s = server()
    val reload = s.handleReload(
      Messages.InterpreterReloadRequest(buildId = "b1", compilerPluginVersion = "t", interpClasses = emptyMap()),
    ) as Messages.InterpreterReloadResponse.Ok
    val patch = s.handleLiteralPatch(patchPayload(mapOf("k" to "1"), mapOf("k" to "int")))

    val answered = s.awaitSettle(reload.reloadGeneration, 0)
    assertEquals(
      "the reload's own record must answer the reload's ask, even though a patch settled later",
      reload.reloadGeneration,
      answered?.generation,
    )
    // In the unit env the reload's invalidation throws, so its record is the `not-rendered` one. A
    // patch's record would have said `caught=[]`, the false green.
    assertTrue(
      "the reload's REAL failure must survive: ${answered?.invalidationError}",
      answered?.invalidationError?.isNotBlank() == true,
    )
    // …and the patch's own ask still gets the patch's record.
    assertEquals(patch.reloadGeneration, s.awaitSettle(patch.reloadGeneration, 0)?.generation)
  }
}
