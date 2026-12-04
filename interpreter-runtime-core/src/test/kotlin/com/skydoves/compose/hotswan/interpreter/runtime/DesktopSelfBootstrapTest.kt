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
import org.junit.Assert.fail
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Pins the JVM-desktop lazy self-bootstrap safety net (the HotSpot analogue of Android's `HotSwanSelfBootstrap`):
 * when instrumented code dispatches through [Interpreter.dispatch] before the app's explicit
 * [installInterpreterBaselineDesktop] call (a top-level `val koin = initKoin(...)` in `main.kt` whose `<clinit>`
 * runs first), the runtime must lazily install the classpath baseline and let the dispatch proceed instead of
 * crashing with `Interpreter.active == null`.
 *
 * The host JVM reports `ArtBridgePlatform.sdkInt == 0` (no `android.os.Build`), which is the desktop-only gate the
 * production path uses, and no `HotSwanSelfBootstrap` (Android shell) is on this module's test classpath, so this
 * test exercises the real desktop code path. Each test scopes its baseline to a private [MapClassLoader] installed
 * as the thread-context loader (never a global test resource), so no other test in the module accidentally
 * self-bootstraps.
 */
class DesktopSelfBootstrapTest {

  /** Parent-less loader serving a fixed resource map (isolated); does not define classes, so a
   *  `loadClass` miss for a baseline class makes the ART-probe treat it as interpreter-resident. */
  private class MapClassLoader(private val resources: Map<String, ByteArray>) : ClassLoader(null) {
    override fun getResourceAsStream(name: String): InputStream? =
      resources[name]?.let { ByteArrayInputStream(it) }
  }

  private fun resPath(internalName: String) =
    BaselineClassNaming.CLASSES_DIR + "/" + BaselineClassNaming.internalNameToFileName(internalName)

  /** A minimal ASM-valid class with a `<init>` and a `public static int answer() { return [value]; }`,
   *  enough for `registerBaseline` to parse and for the interpreter to actually execute the method. */
  private fun classWithAnswer(internalName: String, value: Int): ByteArray {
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
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "answer", "()I", null, null).apply {
      visitCode()
      visitLdcInsn(value)
      visitInsn(Opcodes.IRETURN)
      visitMaxs(1, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** A classloader whose resources are a `hotswan-v2` baseline of exactly [internalName] to [value]. */
  private fun baselineClassLoader(internalName: String, value: Int) = MapClassLoader(
    mapOf(
      BaselineClassNaming.INDEX_RESOURCE_PATH to "$internalName\n".toByteArray(),
      resPath(internalName) to classWithAnswer(internalName, value),
    ),
  )

  /**
   * Runs [body] with [Interpreter.active] reset to null (process-global) and the thread-context classloader set to
   * [cl] (what `defaultDesktopClassLoader()` reads), both saved and restored so the self-bootstrap is scoped to this
   * test alone.
   */
  private fun withDesktopClasspath(cl: ClassLoader, body: () -> Unit) {
    val thread = Thread.currentThread()
    val savedActive = Interpreter.active
    val savedCl = thread.contextClassLoader
    Interpreter.active = null
    thread.contextClassLoader = cl
    try {
      body()
    } finally {
      thread.contextClassLoader = savedCl
      Interpreter.active = savedActive
    }
  }

  @Test fun `tryDesktopSelfBootstrap publishes the classpath baseline when the index is present`() {
    val cl = baselineClassLoader("com/example/Boot", 7)
    withDesktopClasspath(cl) {
      assertNull("precondition: nothing published yet", Interpreter.active)

      val bootstrapped = tryDesktopSelfBootstrap()

      assertTrue("self-bootstrap must report success when a baseline index is present", bootstrapped)
      val dispatcher = Interpreter.active
      assertNotNull("the safety net must publish a dispatcher to Interpreter.active", dispatcher)
      assertNotNull(
        "the indexed baseline class must be registered interpreter-resident",
        dispatcher!!.classTable.findInterpretedClass("com/example/Boot"),
      )
    }
  }

  @Test fun `tryDesktopSelfBootstrap is a no-op when no baseline index is on the classpath`() {
    // A plain JVM that merely reports sdkInt 0 (e.g. a unit-test host) with no instrumented baseline: the resource
    // gate must keep the safety net from publishing an empty dispatcher.
    withDesktopClasspath(MapClassLoader(emptyMap())) {
      val bootstrapped = tryDesktopSelfBootstrap()

      assertFalse("no `hotswan-v2/classes.index` ⇒ must not self-bootstrap", bootstrapped)
      assertNull("nothing must be published", Interpreter.active)
    }
  }

  @Test fun `dispatch before explicit bootstrap lazily self-bootstraps and the dispatch proceeds`() {
    // The acceptance scenario: instrumented code dispatches while Interpreter.active == null. Without the safety net
    // this throws "...before the runtime was initialized" and surfaces as ExceptionInInitializerError; with it the
    // baseline is installed and the interpreted `answer()` returns its value.
    withDesktopClasspath(baselineClassLoader("com/example/Early", 42)) {
      val result = Interpreter.dispatch("com/example/Early", "answer()I", emptyArray())

      assertEquals("dispatch must proceed via the self-bootstrapped baseline", 42, result)
      assertNotNull("the self-bootstrap must have published a dispatcher", Interpreter.active)
    }
  }

  @Test fun `explicit installInterpreterBaselineDesktop after a lazy self-bootstrap reuses the dispatcher`() {
    // Composition: the safety net installs baseline-only (no server); the app's later explicit call must reuse the
    // same dispatcher (install-if-absent) rather than build or register a second one.
    val cl = baselineClassLoader("com/example/Compose", 3)
    withDesktopClasspath(cl) {
      assertTrue(tryDesktopSelfBootstrap())
      val lazyDispatcher = Interpreter.active
      assertNotNull(lazyDispatcher)

      val explicit = installInterpreterBaselineDesktop(cl, ImmediateMainThread, startServer = false)

      assertSame("the explicit call must reuse the self-bootstrapped dispatcher", lazyDispatcher, explicit)
      assertSame("Interpreter.active must still point at the one dispatcher", lazyDispatcher, Interpreter.active)
    }
  }

  @Test fun `dispatch with no baseline still fails fast with the desktop-actionable message`() {
    // No baseline on the classpath, so the safety net can't recover; the caller must still get a clear,
    // desktop-actionable IllegalStateException (not a NoClassDefFoundError or a silent wrong value).
    withDesktopClasspath(MapClassLoader(emptyMap())) {
      try {
        Interpreter.dispatch("com/example/Nope", "x()V", emptyArray())
        fail("expected an IllegalStateException when no dispatcher can be bootstrapped")
      } catch (e: IllegalStateException) {
        val msg = e.message ?: ""
        assertTrue("message must name the offending class", msg.contains("com/example/Nope"))
        assertTrue(
          "message must point desktop users at installInterpreterBaselineDesktop()",
          msg.contains("installInterpreterBaselineDesktop"),
        )
      }
      assertNull("a failed self-bootstrap must leave Interpreter.active null", Interpreter.active)
    }
  }

  @Test fun `concurrent pre-bootstrap dispatches self-bootstrap exactly one shared dispatcher`() {
    // Thread-safety + once-only: N threads dispatch simultaneously while active == null. The lock + install-if-absent
    // must build exactly one dispatcher: every thread returns the value and observes the identical Interpreter.active
    // instance (a second build would let threads observe two).
    val cl = baselineClassLoader("com/example/Race", 99)
    withDesktopClasspath(cl) {
      val threadCount = 8
      val start = CountDownLatch(1)
      val done = CountDownLatch(threadCount)
      val results = arrayOfNulls<Any?>(threadCount)
      val observedActive = arrayOfNulls<InterpreterDispatcher>(threadCount)
      val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()

      val threads = (0 until threadCount).map { i ->
        // Child threads inherit this (already-set) thread-context classloader at construction.
        Thread {
          try {
            start.await()
            results[i] = Interpreter.dispatch("com/example/Race", "answer()I", emptyArray())
            observedActive[i] = Interpreter.active
          } catch (t: Throwable) {
            failures += t
          } finally {
            done.countDown()
          }
        }
      }
      threads.forEach { it.start() }
      start.countDown()
      assertTrue("all dispatch threads must finish", done.await(30, TimeUnit.SECONDS))

      assertTrue("no thread may crash on a pre-bootstrap dispatch: $failures", failures.isEmpty())
      results.forEach { assertEquals(99, it) }
      val first = Interpreter.active
      assertNotNull(first)
      observedActive.forEach {
        assertSame("every thread must observe the one shared dispatcher (no second build)", first, it)
      }
    }
  }

  /** Synchronous [MainThreadExecutor]: runs actions inline (no EDT hop, no server started here). */
  private object ImmediateMainThread : MainThreadExecutor {
    override fun post(action: () -> Unit) = action()
    override fun postDelayed(delayMs: Long, action: () -> Unit) = action()
  }
}
