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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Only the reload that owns the busy state may re-arm the gate, a cancel reaches a build that has not started
 * yet, one Gradle build runs at a time whoever starts it, and the manual action goes through a running session
 * for a Kotlin file of the project.
 */
class ReloadOwnershipTest {

  // ── ownership ─────────────────────────────────────────────────────────────────────────────────────────

  @Test fun `the owner releases once, and a second release is refused`() {
    val owner = ReloadOwnership()
    owner.own(1)
    assertTrue(owner.release(1))
    assertFalse(owner.release(1))
  }

  @Test fun `a superseded reload's late release cannot clear the newer owner`() {
    val owner = ReloadOwnership()
    owner.own(1)
    assertTrue("reload 1 finishes and re-arms", owner.release(1))
    owner.own(2)
    // Reload 1's cancelled body was still blocked on its Gradle child; it reaches its drain now.
    assertFalse(owner.release(1))
    assertTrue("reload 2 still owns the state", owner.release(2))
  }

  @Test fun `a cancel or a stop leaves nothing for a late park`() {
    val owner = ReloadOwnership()
    owner.own(7)
    owner.forget()
    assertFalse(owner.release(7))
  }

  // ── one Gradle build at a time ────────────────────────────────────────────────────────────────────────

  @Test fun `a second build waits for the first, says so once, and starts when it is gone`() {
    // The wait is on the build, not on a reload job.
    val permit = GradleBuildPermit()
    val first = permit.tryAcquire()
    assertNotNull(first)
    val said = AtomicInteger()
    val started = CountDownLatch(1)
    val second = thread {
      permit.acquire(isCancelled = { false }) { said.incrementAndGet() }?.let { started.countDown(); it.release() }
    }
    assertFalse("the second build started beside the first", started.await(400, TimeUnit.MILLISECONDS))
    assertEquals("the wait is said once, past the quiet window", 1, said.get())
    first!!.release()
    assertTrue(started.await(5, TimeUnit.SECONDS))
    second.join(5_000)
    assertEquals(1, said.get())
  }

  @Test fun `a build that ends inside the quiet window is waited for in silence`() {
    // Several polls fail before the first build ends, and all inside the quiet window, so only the window is silent.
    val permit = GradleBuildPermit()
    val first = permit.tryAcquire()!!
    thread { Thread.sleep(300); first.release() }
    val said = AtomicInteger()
    val held = permit.acquire(isCancelled = { false }, quietMs = 2_000L, pollMs = 50L) { said.incrementAndGet() }
    assertNotNull(held)
    assertEquals(0, said.get())
    held!!.release()
  }

  @Test fun `a waiter cancelled during the wait gives up, and never takes the permit`() {
    val permit = GradleBuildPermit()
    val first = permit.tryAcquire()!!
    val cancelled = AtomicBoolean(false)
    val result = AtomicReference<Any?>("unset")
    val waiter = thread { result.set(permit.acquire(isCancelled = { cancelled.get() }) {}) }
    Thread.sleep(150)
    cancelled.set(true)
    waiter.join(5_000)
    assertNull("a cancelled reload starts nothing", result.get())
    first.release()
    assertNotNull("the permit was not leaked to the cancelled waiter", permit.tryAcquire())
  }

  @Test fun `a reload cancelled before it asks is refused though the permit is free`() {
    val permit = GradleBuildPermit()
    assertNull(permit.acquire(isCancelled = { true }) {})
    assertNotNull("and it took nothing", permit.tryAcquire())
  }

  @Test fun `a cancel that lands as the permit is won still starts nothing`() {
    // The last check before the spawn: the loop's own check passed, the permit was won, and only then the cancel.
    val permit = GradleBuildPermit()
    val asked = AtomicInteger()
    assertNull(permit.acquire(isCancelled = { asked.incrementAndGet() > 1 }) {})
    assertEquals("asked before the permit and once after it", 2, asked.get())
    assertNotNull("the permit it won went back", permit.tryAcquire())
  }

  @Test fun `a pre-warm never waits and never runs beside a build`() {
    val permit = GradleBuildPermit()
    val build = permit.tryAcquire()!!
    assertNull(permit.tryAcquire())
    build.release()
    assertNotNull(permit.tryAcquire())
  }

  @Test fun `a permit released twice is released once`() {
    val permit = GradleBuildPermit()
    val held = permit.tryAcquire()!!
    held.release()
    held.release()
    assertNotNull(permit.tryAcquire())
    assertNull("a double release must not let two builds in", permit.tryAcquire())
  }

  // ── a cancel reaches a build that has not started ─────────────────────────────────────────────────────

  /** A reload coroutine on its own thread, so what that thread sees after the reload leaves can be asked too. */
  private class ReloadThread : AutoCloseable {
    private val executor = Executors.newSingleThreadExecutor()
    val dispatcher = executor.asCoroutineDispatcher()
    val scope = CoroutineScope(SupervisorJob() + dispatcher)
    fun <T> onThread(block: () -> T): T = executor.submit(Callable { block() }).get(5, TimeUnit.SECONDS)
    override fun close() {
      scope.cancel()
      dispatcher.close()
    }
  }

  @Test fun `the thread knows its reload was cancelled, and forgets it when the reload leaves`() = runBlocking {
    ReloadThread().use { t ->
      val entered = CountDownLatch(1)
      val cancelled = CountDownLatch(1)
      val before = AtomicReference<Boolean>()
      val onReload = AtomicReference<Boolean>()
      val after = AtomicReference<Boolean>()
      val job = t.scope.launch(ReloadJobOfThread) {
        before.set(ReloadJobOfThread.isCancelled())
        onReload.set(ReloadJobOfThread.onReloadThread())
        entered.countDown()
        // Blocking, as a reload body is in `process.waitFor`: the cancel cannot interrupt it, only be asked about.
        cancelled.await()
        after.set(ReloadJobOfThread.isCancelled())
      }
      assertTrue(entered.await(5, TimeUnit.SECONDS))
      job.cancel()
      cancelled.countDown()
      withTimeout(5_000) { job.join() }
      assertEquals(false, before.get())
      assertEquals(true, onReload.get())
      assertEquals(true, after.get())
      assertFalse("the pool thread, once the reload has left it", t.onThread { ReloadJobOfThread.isCancelled() })
      assertFalse(t.onThread { ReloadJobOfThread.onReloadThread() })
      assertFalse("a thread no reload runs on", ReloadJobOfThread.onReloadThread())
    }
  }

  private fun sleeper(): Process = ProcessBuilder("sleep", "30").start()

  @Test fun `a cancel that landed before the spawn stops the child registered after it`() = runBlocking {
    // A cancel that finds no live child (and marks the previous, dead one) must not be cleared by the next spawn,
    // or the build runs to completion and applies the cancelled edit.
    val registry = GradleChildRegistry()
    val previous = sleeper().also { it.destroyForcibly().waitFor() }
    registry.register(previous, sessionOwned = true)
    ReloadThread().use { t ->
      val reached = CountDownLatch(1)
      val proceed = CountDownLatch(1)
      val child = AtomicReference<Process>()
      val job = t.scope.launch(ReloadJobOfThread) {
        reached.countDown()
        proceed.await()
        child.set(sleeper().also { registry.register(it, sessionOwned = true) })
      }
      assertTrue(reached.await(5, TimeUnit.SECONDS))
      job.cancel()
      assertFalse("no live child, so nothing was signalled", registry.cancel())
      proceed.countDown()
      withTimeout(5_000) { job.join() }
      try {
        assertTrue("the child of a cancelled reload is born cancelled", registry.isCancelRequested(child.get()))
      } finally {
        child.get().destroyForcibly()
      }
    }
  }

  @Test fun `a live child is signalled, and a cancel never leaks into the next reload's child`() {
    val registry = GradleChildRegistry()
    val first = sleeper()
    registry.register(first, sessionOwned = true)
    assertFalse(registry.isCancelRequested(first))
    assertTrue("a live child was signalled", registry.cancel())
    assertTrue(registry.isCancelRequested(first))
    assertTrue("SIGTERM reached it", first.waitFor(5, TimeUnit.SECONDS))
    assertFalse("the dead child: nothing to stop", registry.cancel())
    val next = sleeper()
    try {
      registry.register(next, sessionOwned = true)
      assertFalse("the next reload's build is not the one the user cancelled", registry.isCancelRequested(next))
    } finally {
      next.destroyForcibly()
    }
  }

  @Test fun `a session's cancel reaches the client under Windows' wrapper`() {
    val registry = GradleChildRegistry(clientIsChild = true)
    val wrapper = ProcessBuilder("sh", "-c", "sh -c 'sleep 30 & wait' & wait").start()
    try {
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
      while (wrapper.toHandle().children().count() == 0L && System.nanoTime() < deadline) Thread.sleep(20)
      val client = wrapper.toHandle().children().toList().single()
      registry.register(wrapper, sessionOwned = true)
      assertTrue(registry.cancel())
      client.onExit().get(5, TimeUnit.SECONDS)
      assertFalse("the Gradle client kept building behind its cmd.exe", client.isAlive)
    } finally {
      wrapper.toHandle().descendants().forEach { it.destroyForcibly() }
      wrapper.destroyForcibly()
    }
  }

  @Test fun `a manual build's child is the user's, never the session's to stop`() {
    // A session Cancel or Stop, or an admission's leftover-child kill, must not SIGTERM a Hot Reload build the user
    // started by hand.
    val registry = GradleChildRegistry()
    val manual = sleeper()
    try {
      registry.register(manual, sessionOwned = false)
      assertFalse(registry.cancel())
      assertFalse(registry.isCancelRequested(manual))
      assertFalse("still building", manual.waitFor(300, TimeUnit.MILLISECONDS))
    } finally {
      manual.destroyForcibly()
    }
  }

  @Test fun `a permit goes back only once its child has gone, a stubborn one ended after the grace`() {
    val permit = GradleBuildPermit()
    val stubborn = ProcessBuilder("sh", "-c", "trap '' TERM; sleep 30").start()
    Thread.sleep(200) // the trap is installed
    stubborn.destroy() // what a pre-warm's cancel sends; this client ignores it
    val held = permit.tryAcquire()
    val started = System.nanoTime()
    releaseAfterExit(held, stubborn, graceMs = 400L, reapMs = 2_000L)
    val tookMs = (System.nanoTime() - started) / 1_000_000
    assertFalse("the permit went back while the client still built", stubborn.isAlive)
    assertTrue("the grace was honoured first ($tookMs ms)", tookMs >= 400L)
    assertNotNull(permit.tryAcquire())
  }

  @Test fun `on Windows' shape the client under the wrapper is ended, and a daemon it started is not`() {
    // `gradlew.bat` runs in `cmd.exe`, the client is its child, and a daemon the client starts is the client's child.
    // Modelled with shells: wrapper -> client -> "daemon". `destroy()` alone would end only the wrapper.
    val dir = kotlin.io.path.createTempDirectory("t9-tree").toFile()
    val daemonPid = File(dir, "daemon.pid")
    File(dir, "client.sh").writeText("sleep 60 &\necho \$! > '${daemonPid.absolutePath}'\nwait\n")
    val wrapper = ProcessBuilder("sh", "-c", "sh '${File(dir, "client.sh").absolutePath}' & wait").start()
    try {
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
      while ((!daemonPid.isFile || daemonPid.readText().isBlank()) && System.nanoTime() < deadline) Thread.sleep(20)
      val client = wrapper.toHandle().children().toList().single()
      val daemon = ProcessHandle.of(daemonPid.readText().trim().toLong()).get()
      val signalled = com.skydoves.compose.hotswan.device.destroyGradleClient(wrapper, forcibly = false, clientIsChild = true)
      assertEquals(listOf(client), signalled)
      assertTrue(wrapper.waitFor(5, TimeUnit.SECONDS))
      client.onExit().get(5, TimeUnit.SECONDS)
      assertFalse("the client kept building", client.isAlive)
      assertTrue("a daemon is shared and must outlive its client", daemon.isAlive)
      daemon.destroyForcibly()
    } finally {
      wrapper.toHandle().descendants().forEach { it.destroyForcibly() }
      wrapper.destroyForcibly()
      dir.deleteRecursively()
    }
  }

  @Test fun `where gradlew execs the client, only the client is ended`() {
    val client = ProcessBuilder("sh", "-c", "sleep 60 & wait").start()
    try {
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
      while (client.toHandle().children().count() == 0L && System.nanoTime() < deadline) Thread.sleep(20)
      val child = client.toHandle().children().toList().single()
      assertEquals(emptyList<ProcessHandle>(), com.skydoves.compose.hotswan.device.destroyGradleClient(client, forcibly = false, clientIsChild = false))
      assertTrue(client.waitFor(5, TimeUnit.SECONDS))
      assertTrue("its own child, a daemon it started, is untouched", child.isAlive)
      child.destroyForcibly()
    } finally {
      client.destroyForcibly()
    }
  }

  // ── the manual action and the announcement ───────────────────────────────────────────────────────────

  @Test fun `a Kotlin file of the project goes through a running session, and everything else builds on its own`() {
    val base = "/p"
    val kt = "/p/app/src/main/kotlin/Screen.kt"
    assertEquals(ManualReloadRoute.SESSION, manualReloadRoute(true, kt, base))
    assertEquals("no session", ManualReloadRoute.STANDALONE, manualReloadRoute(false, kt, base))
    assertEquals("no file in focus", ManualReloadRoute.STANDALONE, manualReloadRoute(true, null, base))
    assertEquals("a resource", ManualReloadRoute.STANDALONE, manualReloadRoute(true, "/p/app/src/main/res/values/strings.xml", base))
    assertEquals("a library source", ManualReloadRoute.STANDALONE, manualReloadRoute(true, "/q/lib/src/Lib.kt", base))
    assertEquals("a sibling project", ManualReloadRoute.STANDALONE, manualReloadRoute(true, "/p2/app/src/main/kotlin/A.kt", base))
    assertEquals("no project path", ManualReloadRoute.STANDALONE, manualReloadRoute(true, kt, null))
    assertEquals("a test source, which no save reloads", ManualReloadRoute.STANDALONE, manualReloadRoute(true, "/p/app/src/test/kotlin/T.kt", base))
    assertEquals("a generated source", ManualReloadRoute.STANDALONE, manualReloadRoute(true, "/p/app/build/generated/ksp/main/kotlin/G.kt", base))
  }

  @Test fun `a reload the user stopped is announced as cancelled, in neutral, with its leg notes`() {
    // A Stop must not print `hot reload failed: Reload cancelled …` in red.
    val cancelled = HotReloadService.Result(false, null, GRADLE_CANCELLED_MESSAGE + " (⚠ iOS leg skipped: x)")
    assertEquals("hot reload cancelled: the Gradle build was stopped (⚠ iOS leg skipped: x)", reloadAnnouncement(cancelled))
    val outcome = ReloadOutcome.fromResult(cancelled, fastPath = false)
    assertEquals(LogColor.NEUTRAL, reloadAnnouncementSeverity(outcome))
    assertEquals(ReloadState.WATCHING, terminalReloadState(outcome))
    assertEquals("the agent surface's value set is unchanged", "failed", outcome.health)
    // A cancel before the spawn says it started nothing, and is the same neutral outcome.
    val notStarted = HotReloadService.Result(false, null, GRADLE_NOT_STARTED_MESSAGE)
    assertEquals("hot reload cancelled: its Gradle build was not started", reloadAnnouncement(notStarted))
    assertEquals(LogColor.NEUTRAL, reloadAnnouncementSeverity(ReloadOutcome.fromResult(notStarted, fastPath = false)))
    // A phase 2 the user cancelled after the Android leg applied is partial, and says cancelled, not failed.
    val android = HotReloadService.Result(true, 12, "reloaded (12 class(es))", iosFastMissed = true)
    val merged = mergeIosFallback(android, HotReloadService.Result(false, null, GRADLE_NOT_STARTED_MESSAGE))
    assertEquals("partial reload — 12 class(es) applied, but the iOS full reload was cancelled", merged.message)
    // …and a real failure is still red.
    val failed = HotReloadService.Result(false, null, "Execution failed for task ':app:compileKotlin'")
    assertEquals("hot reload failed: Execution failed for task ':app:compileKotlin'", reloadAnnouncement(failed))
    assertEquals(LogColor.ERROR, reloadAnnouncementSeverity(ReloadOutcome.fromResult(failed, fastPath = false)))
  }

  // ── the wiring, from the source: HotSwanService needs a project and a Gradle to run ──────────────────

  private val service by lazy { source("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotSwanService.kt") }
  private val hotReload by lazy { source("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotReloadService.kt") }

  /** Whitespace-normalized, so an indentation change can neither satisfy nor trip a pin. */
  private fun norm(src: String): String = src.replace(Regex("""\s+"""), " ")

  private fun slice(src: String, from: String, to: String): String {
    val start = src.indexOf(from)
    assertTrue("`$from` must still exist", start >= 0)
    val end = src.indexOf(to, start + from.length)
    assertTrue("`$to` must still follow `$from`", end > start)
    return src.substring(start, end)
  }

  /** Each of [calls] present, in this order. */
  private fun assertInOrder(where: String, body: String, vararg calls: String) {
    var at = -1
    for (call in calls) {
      val next = body.indexOf(call, at + 1)
      assertTrue("$where: `$call` must follow the previous step in `$body`", next > at)
      at = next
    }
  }

  @Test fun `every park is taken only by the owner, released first`() {
    val drain = slice(service, "fun drainDeferred(park: ReloadState = ReloadState.WATCHING) {", "updateState(park)")
    assertTrue("the drain's first act is the owner check", drain.contains("if (!releaseBusyState(reloadId)) return"))
    val svc = norm(service)
    assertTrue(svc.contains("if (releaseBusyState(reloadId)) returnToWatchingAndProcessDeferred(terminalReloadState(failure))"))
    assertTrue("the Kotlin reload's finally", svc.contains("if (releaseBusyState(reloadId) && state != ReloadState.IDLE && !isArmedForReload(state)) {"))
    assertTrue(
      "the completion of a job whose body never ran",
      svc.contains("if (!releaseBusyState(reloadId) || state == ReloadState.IDLE || isArmedForReload(state)) return"),
    )
    assertTrue(
      "the resource push's finally, which only a push that claimed the state reaches with an id",
      svc.contains(
        "if (reloadId != ReloadOwnership.NO_OWNER && releaseBusyState(reloadId) && state != ReloadState.IDLE) { " +
          "returnToWatchingAndProcessDeferred(ReloadState.WATCHING, announce = false) }",
      ),
    )
    val completion = norm(slice(service, "private fun releaseAtCompletion(reloadId: Long) {", "\n  }\n"))
    assertTrue("a failed re-arm is never silent: `$completion`", completion.contains(".onFailure { e -> HotSwanPluginLog.warn("))
  }

  @Test fun `a cancel forgets, cancels the job, then the child, then re-arms and drains`() {
    // Forgotten before the job's `finally` can run. The job is cancelled before the child so a child registered in
    // between is born cancelled; the wait's own `invocationCancelled()` poll would also catch it within 250 ms, so the
    // order is the first of two lines, not the only one.
    val cancel = norm(slice(service, "fun cancelCurrentReload() {", "fun triggerReload("))
    assertInOrder(
      "cancelCurrentReload", cancel,
      "busyReloadOwner.forget()", "reloadJob?.cancel()", "cancelActiveGradleInvocation()",
      "returnToWatchingAndProcessDeferred(ReloadState.WATCHING)",
    )
    assertFalse("a re-arm that strands the queue", cancel.contains("updateState(ReloadState.WATCHING)"))
  }

  @Test fun `a stop drops a scheduled drain, forgets, cancels the job, then the child`() {
    val stop = norm(slice(service, "fun stop() {", "disarmIosPrewarm()"))
    assertInOrder(
      "stop", stop,
      "deferredProcessingJob?.cancel()", "busyReloadOwner.forget()", "reloadJob?.cancel()", "cancelActiveGradleInvocation()",
    )
  }

  @Test fun `an admitted reload owns the state before its job, which carries its thread's cancel`() {
    val admission = norm(slice(service, "private fun onFilesChanged(", "private fun reportSaveAlerts("))
    assertInOrder(
      "onFilesChanged", admission,
      "busyReloadOwner.own(reloadId)",
      "reloadJob = scope.launch(reloadIdOfCoroutine.asContextElement(reloadId) + ReloadJobOfThread) {",
      "releaseAtCompletion(reloadId)",
    )
  }

  @Test fun `a resource save claims the state only for its push, and never touches the Kotlin reload's job`() {
    val resource = norm(slice(service, "private fun onResourcesChanged(", "private fun onBuildConfigChanged("))
    assertInOrder(
      "onResourcesChanged", resource,
      "if (!isArmedForReload(state)) {", "scope.launch {", "val lr = ", "if (!enterReloading()) {",
      "reloadId = resourceReloadIds.decrementAndGet()", "busyReloadOwner.own(reloadId)", "runLiteralPatch(",
    )
    assertFalse("the Kotlin reload's handle is not this path's to cancel", resource.contains("reloadJob?.cancel()"))
    assertFalse("…nor to replace", resource.contains("reloadJob = "))
    assertFalse("the admission publishes RELOADING", resource.contains("updateState(ReloadState.RELOADING)"))
  }

  @Test fun `the spawn takes the permit after the adb asks, refuses a cancelled reload, and frees it with the child`() {
    val invoke = norm(slice(hotReload, "private fun invokeGradleHotReload(", "internal fun iosLinkPrewarmOutcomeNote("))
    assertInOrder(
      "invokeGradleHotReload", invoke,
      "if (invocationCancelled()) return Result(false, null, GRADLE_NOT_STARTED_MESSAGE)",
      "primaryAndroidSerial()",
      "buildPermit = gradleBuildPermit.acquire(::invocationCancelled)",
      "?: return Result(false, null, GRADLE_NOT_STARTED_MESSAGE)",
      "val process = startGradleBuild(pb, settings.gradleToolingApi, log)",
      "registerGradleProcess(process, sessionOwned = ReloadJobOfThread.onReloadThread())",
      "isCancelRequested = { isGradleCancelRequested(process) || invocationCancelled() }",
      "if (process.isAlive) com.skydoves.compose.hotswan.device.destroyGradleClient(process, forcibly = true)",
      "buildPermit.release()",
      "buildPermit.release()",
      "} finally { buildPermit?.release() }",
    )
    assertTrue("phase 2 is refused for both cancels", hotReload.contains("if (reloadWasCancelled(phase1.message)) {"))
    // The span is the child's lifetime: nothing gives the permit back between the spawn and the wait, the two releases
    // come after the child has gone, and the killed child is reaped first.
    val fn = invoke.substringBefore("} finally { buildPermit?.release() }")
    assertEquals(2, Regex(Regex.escape("buildPermit.release()")).findAll(fn).count())
    val span = fn.substring(fn.indexOf("val process = startGradleBuild(pb, settings.gradleToolingApi, log)"), fn.indexOf("val waitOutcome = awaitProcessOrCancel("))
    assertFalse(span, span.contains("release()"))
    assertInOrder("the killed child", fn, "runCatching { process.waitFor(GRADLE_REAP_MS, TimeUnit.MILLISECONDS) }", "buildPermit.release()")
  }

  @Test fun `every Gradle child the plugin starts is started holding the permit`() {
    // The three sites, each classified. A fourth fails the count and must be added here.
    val starts = Regex(Regex.escape("val process = startGradleBuild(pb, settings.gradleToolingApi, log)")).findAll(hotReload).map { it.range.first }.toList()
    assertEquals(3, starts.size)
    // Every child starts through `startGradleBuild` (the kept Tooling API connection, or the spawn it falls back
    // to), so a spawn written around it would escape both this count and the permit.
    assertEquals("no Gradle child is spawned around `startGradleBuild`", 0, Regex("""(?m)^\s*val \w+ = pb\.start\(\)""").findAll(hotReload).count())
    val owners = starts.map { at ->
      val before = hotReload.substring(0, at)
      before.substring(before.lastIndexOf(" fun ") + 5).substringBefore("(")
    }
    assertEquals(listOf("invokeGradleHotReload", "runGradleIosLinkPrewarm", "runGradlePrewarmHoldingPermit"), owners)
    // The reload: the permit's own re-check after it is won is the last cancel check.
    assertTrue(hotReload.contains("buildPermit = gradleBuildPermit.acquire(::invocationCancelled) {"))
    // The pre-warms: the permit is tried first, and a cancel that arrived meanwhile starts nothing.
    for ((at, owner) in starts.zip(owners).drop(1)) {
      assertTrue("$owner checks the cancel just before the spawn", hotReload.substring(at - 250, at).contains("if (isCancelled()) return"))
    }
    // Its calls, whatever their arguments, and not its declaration; the order inside the caller is pinned by the
    // test below.
    assertEquals(
      "the pre-warm's spawning half runs only from the half that holds the permit",
      1,
      Regex("""(?<!fun )runGradlePrewarmHoldingPermit\(""").findAll(hotReload).count(),
    )
  }

  @Test fun `both pre-warms take the permit without waiting, and free it after their child`() {
    val link = norm(slice(hotReload, "fun runGradleIosLinkPrewarm(", "internal fun iosLinkPrewarmOutcomeNote("))
    assertInOrder("runGradleIosLinkPrewarm", link, "gradleBuildPermit.tryAcquire()", "if (isCancelled()) return", "startGradleBuild(pb,", "releaseAfterExit(buildPermit, child)")
    assertTrue(link.contains("registerGradleProcess(process, sessionOwned = true)"))
    val compile = norm(slice(hotReload, "fun runGradlePrewarm(", "private fun runGradlePrewarmHoldingPermit("))
    assertInOrder("runGradlePrewarm", compile, "gradleBuildPermit.tryAcquire()", "runGradlePrewarmHoldingPermit(", "releaseAfterExit(buildPermit, child)")
  }

  @Test fun `the manual action routes a project Kotlin file through the session and cannot leak its guard`() {
    val action = norm(source("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotReloadAction.kt"))
    assertTrue(
      "…and returns, or the file builds twice, through the session and on its own",
      action.contains(
        "if (sessionFile != null && manualReloadRoute(session.isRunning, sessionFile, project.basePath) == " +
          "ManualReloadRoute.SESSION) { session.triggerManualReload(sessionFile) return }",
      ),
    )
    assertTrue(
      "a press is said before it is queued",
      norm(service).contains("log(\"Hot Reload pressed: ${'$'}{file.substringAfterLast('/')}\") onFilesChanged(listOf(file))"),
    )
    assertInOrder("actionPerformed", action, "if (module == null) {", "if (!service.beginManualReload()) {", "queueManualReload(")
    assertTrue(action.contains("} catch (t: Throwable) { service.endManualReload() throw t }"))
    assertTrue(action.contains("override fun onFinished() = service.endManualReload()"))
  }

  private fun source(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, relative).takeIf { it.isFile }?.let { return it.readText() }
      dir = dir.parentFile
    }
    throw AssertionError("$relative not found from user.dir=${System.getProperty("user.dir")}")
  }
}
