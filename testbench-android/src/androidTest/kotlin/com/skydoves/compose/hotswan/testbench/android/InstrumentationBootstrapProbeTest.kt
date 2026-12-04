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
package com.skydoves.compose.hotswan.testbench.android

import androidx.compose.runtime.remember
import androidx.test.platform.app.InstrumentationRegistry
import com.skydoves.compose.hotswan.interpreter.runtime.ClassTable
import com.skydoves.compose.hotswan.interpreter.runtime.HotSwanV2Server
import com.skydoves.compose.hotswan.interpreter.runtime.InterpreterDispatcher
import com.skydoves.compose.hotswan.interpreter.runtime.ReflectionArtBridge
import com.skydoves.compose.hotswan.testbench.Harness
import com.skydoves.compose.hotswan.testbench.Node
import com.skydoves.compose.hotswan.testbench.socket.InlineMainThread
import com.skydoves.compose.hotswan.testbench.socket.RecordingPortFile
import dalvik.system.InMemoryDexClassLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer

/**
 * Does the client runtime bootstrap cleanly in an instrumentation process with no window?
 *
 * Nothing in this file touches an `Activity`, a `Window`, a `View`, a `Looper` or a `Choreographer`; the
 * instrumentation process is the whole environment. Three separate claims, so a failure names which half
 * broke:
 *
 *  1. a real headless Compose composition composes, recomposes and settles on ART;
 *  2. `DexClassLoader` exists and can be arranged as siblings over one parent;
 *  3. the shipped `HotSwanV2Server` binds a port and accepts a connection.
 */
class InstrumentationBootstrapProbeTest {

  @Test
  fun aHeadlessCompositionComposesInTheInstrumentationProcessWithNoActivity() {
    var label = "alpha"
    val harness = Harness(render = { label }) {
      Node("Root", mapOf("leg" to "android")) {
        val badge = remember(label) { label.length }
        Node("Row", mapOf("label" to label, "badge" to badge))
      }
    }
    harness.start()
    assertEquals(
      "Root(leg=\"android\")\n  Row(badge=5, label=\"alpha\")",
      harness.treeDump(),
    )
    // The composition is genuinely live: a forced recomposition re-runs the body and moves the tree.
    label = "bravo!"
    val verdict = harness.forceRecompose()
    harness.settle()
    assertTrue("forceRecompose verdict was $verdict", verdict == "FIRST" || verdict == "REARMED")
    assertEquals(
      "Root(leg=\"android\")\n  Row(badge=6, label=\"bravo!\")",
      harness.treeDump(),
    )
    harness.dispose()
  }

  /**
   * The sibling-classloader mechanism, asserted as a property of ART itself.
   *
   * A delta's classloader must be a sibling of the base's. Two things have to be true of ART for that to mean
   * anything, and neither is true by definition:
   *
   *  1. two sibling dex loaders over the same bytes give two distinct classes; otherwise a "delta image"
   *     would not be a separate image at all and a reload could never install anything new;
   *  2. a child loader resolves a class present in its parent to the parent's copy (parent-first
   *     delegation), which is why the child arrangement silently runs old code.
   *
   * Checked on the runtime image the parity corpus already ships, so this is ART's real behaviour on a real
   * dex rather than a claim about `ClassLoader`'s contract.
   */
  @Test
  fun artGivesSiblingLoadersDistinctClassesAndGivesAChildItsParents() {
    val assets = InstrumentationRegistry.getInstrumentation().context.assets
    fun dex() = ByteBuffer.wrap(assets.open("parity/runtime.dex").use { it.readBytes() })
    val app = javaClass.classLoader!!
    val base = InMemoryDexClassLoader(dex(), app)
    val sibling = InMemoryDexClassLoader(dex(), app)
    val child = InMemoryDexClassLoader(dex(), base)
    val name = "com.skydoves.compose.hotswan.reload.HotSwanBlocks"
    val fromBase = base.loadClass(name)
    val fromSibling = sibling.loadClass(name)
    val fromChild = child.loadClass(name)
    assertNotSame(
      "two SIBLING dex loaders over the same bytes must give two distinct classes — without that a " +
        "delta is not a separate image and nothing could ever be installed",
      fromBase,
      fromSibling,
    )
    assertSame(
      "ART delegates parent-first: a CHILD loader must resolve a class present in its parent to the " +
        "PARENT's copy, which is why a delta loader must never be a child.",
      fromBase,
      fromChild,
    )
  }

  @Test
  fun theShippedServerBindsAndAcceptsInAnInstrumentationProcessWithNoWindow() {
    val port = ServerSocket().use {
      it.reuseAddress = true
      it.bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
      it.localPort
    }
    val table = ClassTable()
    val loader = javaClass.classLoader!!
    val dispatcher = InterpreterDispatcher(table, ReflectionArtBridge(loader))
    val portFile = RecordingPortFile()
    val server = HotSwanV2Server(
      dispatcher,
      loader,
      basePort = port,
      portScanRange = 1,
      portFile = portFile,
      mainThread = InlineMainThread(),
      appIdentity = "testbench-android",
    )
    server.start()
    try {
      assertEquals("the server did not publish the port it bound", port, portFile.written)
      Socket(InetAddress.getByName("127.0.0.1"), port).use { s ->
        assertTrue("the server refused a loopback connection", s.isConnected)
      }
    } finally {
      // `stop()` is `internal` to :interpreter-runtime-core; reach it by its mangled JVM name exactly
      // as `SocketReloadSession` does, so no production visibility is widened for a test.
      val stop = server.javaClass.declaredMethods.first { it.name.startsWith("stop") && it.parameterTypes.isEmpty() }
      stop.isAccessible = true
      stop.invoke(server)
    }
  }
}
