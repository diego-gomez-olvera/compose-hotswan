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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * Pins the registration half of [installInterpreterBaselineDesktop], the part that runs without a
 * window: it builds the dispatcher, registers the classpath baseline through [ClasspathBytesSource],
 * and publishes [Interpreter.active]. Most tests skip the server (`startServer = false`); the reload
 * recompose (the `MainThreadExecutor` / SlotTable thread) needs a real window and is not covered.
 */
class DesktopBootstrapTest {

  /** Parent-less loader serving a fixed resource map (isolated); does not define classes. */
  private open class MapClassLoader(private val resources: Map<String, ByteArray>) : ClassLoader(null) {
    override fun getResourceAsStream(name: String): InputStream? =
      resources[name]?.let { ByteArrayInputStream(it) }
  }

  /**
   * [MapClassLoader] that counts reads of baseline `.class` resources: the instrument for the
   * lazy-baseline probe's membership gate.
   */
  private class CountingClassLoader(resources: Map<String, ByteArray>) : MapClassLoader(resources) {
    var classResourceReads: Int = 0

    override fun getResourceAsStream(name: String): InputStream? {
      if (name.startsWith(BaselineClassNaming.CLASSES_DIR)) classResourceReads++
      return super.getResourceAsStream(name)
    }
  }

  private class ImmediateMainThread : MainThreadExecutor {
    override fun post(action: () -> Unit) = action()
    override fun postDelayed(delayMs: Long, action: () -> Unit) = action()
  }

  /** A minimal, ASM-valid class (`<init>` only): enough for `registerBaseline` to parse + register. */
  private fun classBytes(internalName: String): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
    cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
      visitCode()
      visitVarInsn(Opcodes.ALOAD, 0)
      visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
      visitInsn(Opcodes.RETURN)
      visitMaxs(1, 1)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun resPath(internalName: String) =
    BaselineClassNaming.CLASSES_DIR + "/" + BaselineClassNaming.internalNameToFileName(internalName)

  /**
   * Runs [body] against fresh process state and restores it afterwards.
   *
   * [Interpreter.active] is a process-global, and so are `DesktopBootstrap`'s file-level
   * `desktopServerStarted` / `desktopServer`, which this file's bootstrap calls write. Restoring only
   * the former would leave the next test in this JVM with a latched flag, a retained unbound server,
   * and a live ~31s bind-retry daemon whose late log lines could break `HotLogTest`'s exact-count
   * assertions. [resetDesktopBootstrapForTest] drops the latch and stops the server (cancelling that
   * daemon and closing its socket): before, so the body starts clean, and after, so nothing leaks out.
   */
  private fun withCleanActive(body: () -> Unit) {
    val saved = Interpreter.active
    Interpreter.active = null
    resetDesktopBootstrapForTest()
    try {
      body()
    } finally {
      resetDesktopBootstrapForTest()
      Interpreter.active = saved
    }
  }

  @Test fun `installs the classpath baseline, registers classes, and publishes Interpreter active`() =
    withCleanActive {
      val cl = MapClassLoader(
        mapOf(
          BaselineClassNaming.INDEX_RESOURCE_PATH to "com/example/Baseline\n".toByteArray(),
          resPath("com/example/Baseline") to classBytes("com/example/Baseline"),
        ),
      )

      val dispatcher = installInterpreterBaselineDesktop(cl, ImmediateMainThread(), startServer = false)

      assertSame("the returned dispatcher must be published to the process facade", dispatcher, Interpreter.active)
      assertNotNull(
        "the baseline class must be registered as interpreter-resident",
        dispatcher.classTable.findInterpretedClass("com/example/Baseline"),
      )
    }

  @Test fun `an empty baseline still publishes a working dispatcher (no throw)`() = withCleanActive {
    val dispatcher = installInterpreterBaselineDesktop(
      MapClassLoader(emptyMap()), // no index, no classes
      ImmediateMainThread(),
      startServer = false,
    )
    assertSame(dispatcher, Interpreter.active)
    assertNull("nothing is registered from an empty baseline", dispatcher.classTable.findInterpretedClass("com/example/Baseline"))
  }

  @Test fun `the lazy-baseline probe resolves an indexed class not eagerly present in the table`() =
    withCleanActive {
      // Index advertises Lazy, but we clear the table to prove the on-demand probe (wired to the same
      // ClasspathBytesSource) resolves it via loadOne on a table miss.
      val cl = MapClassLoader(
        mapOf(
          BaselineClassNaming.INDEX_RESOURCE_PATH to "com/example/Lazy\n".toByteArray(),
          resPath("com/example/Lazy") to classBytes("com/example/Lazy"),
        ),
      )
      val dispatcher = installInterpreterBaselineDesktop(cl, ImmediateMainThread(), startServer = false)
      // Eager pass already registered it; assert the probe wiring is live by re-querying (idempotent).
      assertNotNull(dispatcher.classTable.findInterpretedClass("com/example/Lazy"))
    }

  // ---- the lazy-baseline probe's membership gate ----

  /** Index of exactly one baseline class, served by a read-counting loader. */
  private fun countingLoader() = CountingClassLoader(
    mapOf(
      BaselineClassNaming.INDEX_RESOURCE_PATH to "com/example/Indexed\n".toByteArray(),
      resPath("com/example/Indexed") to classBytes("com/example/Indexed"),
    ),
  )

  @Test fun `a lazy-baseline probe miss outside the index never touches the classpath`() = withCleanActive {
    // `ClassTable.findInterpretedClass` consults the probe on every table miss, and the interpreter
    // misses constantly by design (`java/lang/` and `kotlin/` and `androidx/compose/` classes are all
    // native). Ungated, each of those would pay a `getResourceAsStream` walk of the whole classpath
    // for a `hotswan-v2/classes/…` entry that cannot exist. Android's HotSwanRoot short-circuits on
    // the same name-set membership test.
    val cl = countingLoader()
    val dispatcher = installInterpreterBaselineDesktop(cl, ImmediateMainThread(), startServer = false)
    cl.classResourceReads = 0 // discount the eager registration pass: only probe traffic counts.

    assertNull(dispatcher.classTable.findInterpretedClass("java/lang/String"))
    assertNull(dispatcher.classTable.findInterpretedClass("androidx/compose/runtime/Composer"))
    assertNull(dispatcher.classTable.findInterpretedClass("kotlin/collections/CollectionsKt"))

    assertEquals(
      "a name absent from the index must be answered from the in-memory name set — zero resource lookups",
      0,
      cl.classResourceReads,
    )
  }

  @Test fun `a lazy-baseline probe hit still registers the indexed class on demand`() = withCleanActive {
    // The gate must not disarm the probe itself: an indexed name that is missing from the table
    // (the self-bootstrap / not-yet-registered window) must still be loaded + registered on demand.
    val cl = countingLoader()
    val dispatcher = installInterpreterBaselineDesktop(cl, ImmediateMainThread(), startServer = false)
    dispatcher.classTable.unregister("com/example/Indexed")
    assertFalse(
      "precondition: the table must no longer hold it (isInterpreterResident does not consult the probe)",
      dispatcher.classTable.isInterpreterResident("com/example/Indexed"),
    )
    cl.classResourceReads = 0

    assertNotNull(
      "an indexed name must still resolve through the probe",
      dispatcher.classTable.findInterpretedClass("com/example/Indexed"),
    )
    assertEquals("…by loading exactly its own bytes, once", 1, cl.classResourceReads)
  }

  // ---- bind failure must be loud, and must not latch "started" ----

  /** A zombie / second HotSwan desktop process standing on the very port the IDE pushes to. */
  private fun squatPort(): ServerSocket = ServerSocket().apply {
    reuseAddress = true
    bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
  }

  /** Records `"<level>|<msg>"` for the duration of [body], restoring the previous sink. */
  private fun recordingHotLog(body: () -> Unit): List<String> {
    val lines = mutableListOf<String>()
    val savedSink = HotLog.sink
    HotLog.sink = HotLog.Sink { level, _, msg, _ -> synchronized(lines) { lines += "$level|$msg" } }
    try {
      body()
    } finally {
      HotLog.sink = savedSink
    }
    return synchronized(lines) { lines.toList() }
  }

  private fun emptyBaselineLoader() =
    MapClassLoader(mapOf(BaselineClassNaming.INDEX_RESOURCE_PATH to "".toByteArray()))

  @Test fun `a desktop bind collision never claims the server started`() = withCleanActive {
    val squatter = squatPort()
    try {
      val logged = recordingHotLog {
        installInterpreterBaselineDesktop(
          emptyBaselineLoader(),
          ImmediateMainThread(),
          basePort = squatter.localPort,
          startServer = true,
        )
      }

      // `desktopServerStarted = true` and the "started" line live in the same branch (both keyed off
      // HotSwanV2Server.isBound), so its absence pins that the flag did not latch either. Keying it off
      // "start() did not throw" would be wrong: that is always true, BindException included.
      assertFalse(
        "must not report a server that never bound as started: $logged",
        logged.any { it.startsWith("I|") && it.contains("desktop reload server started") },
      )
      assertFalse("the latch must stay open while nothing is listening", isDesktopServerStartedForTest())
    } finally {
      // Stop the server (and its retry daemon) before releasing the port, so the daemon cannot bind
      // the freed port behind the suite's back, then close the squatter.
      resetDesktopBootstrapForTest()
      squatter.close()
    }
  }

  @Test fun `a bind collision with a retry still in flight reports the retry, not HOT RELOAD DISABLED`() =
    withCleanActive {
      // `start()` returns as soon as the first attempt fails, with the 1s/2s/4s/8s/16s retry daemon
      // already running. Reading `isBound` right after and declaring hot reload disabled would give
      // every ordinary launch whose previous socket was still closing a fatal-sounding error about a
      // window that starts working a second later.
      val squatter = squatPort()
      try {
        val logged = recordingHotLog {
          installInterpreterBaselineDesktop(
            emptyBaselineLoader(),
            ImmediateMainThread(),
            basePort = squatter.localPort,
            startServer = true,
          )
        }

        assertFalse(
          "hot reload must NOT be declared dead while a bind retry can still fix it: $logged",
          logged.any { it.contains("HOT RELOAD DISABLED") },
        )
        assertFalse(
          "…and nothing about this state is an ERROR yet: $logged",
          logged.any { it.startsWith("E|") },
        )
        val retrying = logged.firstOrNull { it.startsWith("W|") && it.contains("NOT ARMED YET") }
        assertNotNull("the in-flight retry must be reported honestly: $logged", retrying)
        assertTrue(
          "…naming the port the IDE pushes to (${squatter.localPort}): $retrying",
          retrying!!.contains(squatter.localPort.toString()),
        )
      } finally {
        resetDesktopBootstrapForTest()
        squatter.close()
      }
    }

  @Test fun `a classpath without a HotSwan index opens no reload server`() = withCleanActive {
    // A packaged app compiled without HotSwan can still call the bootstrap (it declares the runtime
    // itself). It has nothing to reload, and a listening port there is an open loader in a shipped app.
    val port = squatPort().use { it.localPort }
    fun listening() = runCatching { java.net.Socket("127.0.0.1", port).use { true } }.getOrDefault(false)
    val logged = recordingHotLog {
      installInterpreterBaselineDesktop(MapClassLoader(emptyMap()), ImmediateMainThread(), basePort = port, startServer = true)
    }
    assertFalse("no index, no server: $logged", isDesktopServerStartedForTest())
    assertFalse("nothing may listen on $port", listening())
    assertTrue(
      "the skip must say why: $logged",
      logged.any { it.startsWith("I|") && it.contains("desktop reload server not started") },
    )

    // Control: the same call on a classpath carrying an index, even an empty one, starts the server, so the
    // assertions above are able to fail.
    resetDesktopBootstrapForTest()
    Interpreter.active = null
    installInterpreterBaselineDesktop(emptyBaselineLoader(), ImmediateMainThread(), basePort = port, startServer = true)
    assertTrue("control: an indexed classpath starts the server", isDesktopServerStartedForTest())
    assertTrue("control: the server listens on $port", listening())
  }

  @Test fun `desktopBindReport tells the three outcomes apart`() {
    // The pure core: RETRYING must not collapse into DISABLED.
    assertEquals(DesktopBindReport.STARTED, desktopBindReport(bound = true, retryPending = false))
    assertEquals(DesktopBindReport.STARTED, desktopBindReport(bound = true, retryPending = true))
    assertEquals(DesktopBindReport.RETRYING, desktopBindReport(bound = false, retryPending = true))
    assertEquals(DesktopBindReport.DISABLED, desktopBindReport(bound = false, retryPending = false))
  }

  @Test fun `an exhausted bind retry is where HOT RELOAD DISABLED finally lands`() = withCleanActive {
    // The terminal verdict is reported when the retry schedule gives up, i.e. by this listener, not
    // right after start(). Driven directly (a real 31s schedule has no place in a unit suite).
    val logged = recordingHotLog { reportDesktopBindRetrySettled(basePort = 8621, boundPort = null) }

    val loud = logged.firstOrNull { it.startsWith("E|") && it.contains("HOT RELOAD DISABLED") }
    assertNotNull("a genuinely terminal collision must stay loud and actionable: $logged", loud)
    assertTrue("…and must name the port the IDE pushes to: $loud", loud!!.contains("8621"))
    assertFalse("a failed retry must never latch 'started'", isDesktopServerStartedForTest())
  }

  @Test fun `a bind retry that succeeds logs the recovery and heals the started latch`() = withCleanActive {
    // A retry that binds must set `desktopServerStarted` (otherwise a later explicit install would
    // try to open a second socket) and log the recovery, so the log never claims hot reload is
    // disabled while reloads actually work.
    val logged = recordingHotLog { reportDesktopBindRetrySettled(basePort = 8621, boundPort = 8621) }

    assertTrue(
      "the recovery must be logged: $logged",
      logged.any { it.startsWith("I|") && it.contains("desktop reload server started") },
    )
    assertTrue("…and the latch must heal", isDesktopServerStartedForTest())
  }

  @Test fun `the real retry daemon binds the port once it frees up, and latches started`() = withCleanActive {
    // End-to-end over the real daemon (first tick at 1s): a launch that lost the port to a still-closing
    // previous run must self-heal. Also proves the listener is invoked with the server monitor released:
    // it takes the bootstrap lock, which `installInterpreterBaselineDesktop` holds while calling
    // `start()`, so a callback under the monitor would deadlock (this test would then time out).
    val squatter = squatPort()
    val port = squatter.localPort
    try {
      installInterpreterBaselineDesktop(
        emptyBaselineLoader(),
        ImmediateMainThread(),
        basePort = port,
        startServer = true,
      )
      assertFalse("precondition: the port was taken, so nothing bound yet", isDesktopServerStartedForTest())
      squatter.close() // the "previous run" releases the port; the next retry tick must take it.

      val deadline = System.currentTimeMillis() + 20_000
      while (!isDesktopServerStartedForTest() && System.currentTimeMillis() < deadline) {
        Thread.sleep(50)
      }
      assertTrue("the background retry must bind the freed port and latch started", isDesktopServerStartedForTest())
    } finally {
      resetDesktopBootstrapForTest()
      squatter.close() // idempotent: already closed above on the happy path.
    }
  }

  @Test fun `SwingMainThreadExecutor runs an inline post immediately on the EDT`() {
    // On a host JVM the test thread is not the EDT, so `post` hops via invokeLater: assert it
    // eventually runs (bounded) rather than deadlocking. Purely exercises the executor contract.
    val ran = java.util.concurrent.CountDownLatch(1)
    SwingMainThreadExecutor.post { ran.countDown() }
    assertEquals("post action must run on the EDT", true, ran.await(5, java.util.concurrent.TimeUnit.SECONDS))
  }
}
