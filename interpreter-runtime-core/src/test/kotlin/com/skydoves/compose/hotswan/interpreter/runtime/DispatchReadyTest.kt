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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * [Interpreter.dispatchReady], the guard every rewritten method asks before dispatching (#30).
 *
 * Off a device with nothing to bootstrap (Compose Preview's layoutlib), it answers false so the method runs as
 * compiled, and stays false without retrying the bootstrap. On ART the same failure is a broken install and
 * must still throw.
 */
class DispatchReadyTest {

  private class MapClassLoader(private val resources: Map<String, ByteArray>) : ClassLoader(null) {
    override fun getResourceAsStream(name: String): InputStream? = resources[name]?.let { ByteArrayInputStream(it) }
  }

  /** A `hotswan-v2` baseline of one class whose `static int answer()` returns [value]. */
  private fun baselineLoader(internalName: String, value: Int): ClassLoader {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "answer", "()I", null, null).apply {
      visitCode()
      visitLdcInsn(value)
      visitInsn(Opcodes.IRETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return MapClassLoader(
      mapOf(
        BaselineClassNaming.INDEX_RESOURCE_PATH to "$internalName\n".toByteArray(),
        BaselineClassNaming.CLASSES_DIR + "/" + BaselineClassNaming.internalNameToFileName(internalName) to cw.toByteArray(),
      ),
    )
  }

  private val thread = Thread.currentThread()
  private var savedActive: InterpreterDispatcher? = null
  private var savedCl: ClassLoader? = null

  @Before fun isolate() {
    savedActive = Interpreter.active
    savedCl = thread.contextClassLoader
    Interpreter.active = null
    Interpreter.resetCompiledBodiesOnlyForTest()
    thread.contextClassLoader = MapClassLoader(emptyMap())
  }

  @After fun restore() {
    thread.contextClassLoader = savedCl
    Interpreter.active = savedActive
    Interpreter.resetCompiledBodiesOnlyForTest()
  }

  @Test fun `a published dispatcher is ready`() {
    val dispatcher = InterpreterDispatcher(ClassTable(), StubArtBridge())
    Interpreter.active = dispatcher
    assertTrue(Interpreter.dispatchReady("com/example/Any"))
    assertSame("asking must not replace the dispatcher", dispatcher, Interpreter.active)
  }

  @Test fun `off a device with nothing to bootstrap the answer is false and stays false`() {
    assertFalse(Interpreter.dispatchReadyOn("com/example/Preview", onArt = false))
    assertNull("nothing may be published", Interpreter.active)

    // Remembered: a baseline that appears later is not picked up by a retry, only by an explicit install.
    thread.contextClassLoader = baselineLoader("com/example/Late", 5)
    assertFalse(Interpreter.dispatchReadyOn("com/example/Late", onArt = false))
    assertNull(Interpreter.active)
  }

  @Test fun `a dispatcher published after a failed bootstrap still wins`() {
    assertFalse(Interpreter.dispatchReadyOn("com/example/Early", onArt = false))
    Interpreter.active = InterpreterDispatcher(ClassTable(), StubArtBridge())
    assertTrue(Interpreter.dispatchReadyOn("com/example/Early", onArt = false))
  }

  @Test fun `a bootstrappable baseline makes it ready`() {
    thread.contextClassLoader = baselineLoader("com/example/Boot", 7)
    assertTrue(Interpreter.dispatchReadyOn("com/example/Boot", onArt = false))
    assertNotNull("the self-bootstrap published a dispatcher", Interpreter.active)
    assertEquals(7, Interpreter.dispatch("com/example/Boot", "answer()I", emptyArray()))
  }

  @Test fun `on ART a missing dispatcher still throws, and is not remembered`() {
    repeat(2) {
      try {
        Interpreter.dispatchReadyOn("com/example/Device", onArt = true)
        fail("a device without a dispatcher is a broken install and must fail loudly")
      } catch (e: IllegalStateException) {
        assertTrue(e.message.orEmpty().contains("com/example/Device"))
      }
    }
  }

  @Test fun `a desktop JVM that sees a baseline index still fails loudly when its bootstrap fails`() {
    // Packaged for hot reload, but the byte entries were stripped: running compiled would hide that behind an app
    // that silently never reloads. The desktop bootstrap refuses this shape so that the caller fails.
    thread.contextClassLoader = MapClassLoader(
      mapOf(BaselineClassNaming.INDEX_RESOURCE_PATH to "com/example/Stripped\n".toByteArray()),
    )
    repeat(2) {
      try {
        Interpreter.dispatchReadyOn("com/example/Stripped", onArt = false)
        fail("a desktop process built to hot reload must not fall back to compiled code")
      } catch (e: IllegalStateException) {
        assertTrue(e.message.orEmpty().contains("installInterpreterBaselineDesktop"))
      }
    }
    assertNull(Interpreter.active)
    assertTrue("positive control: the check sees this index", desktopBaselineIndexVisible())
  }

  @Test fun `only the ART runtime counts as a device`() {
    assertTrue(ArtBridgePlatform.deriveRunsOnArt("Dalvik"))
    assertFalse(ArtBridgePlatform.deriveRunsOnArt("OpenJDK 64-Bit Server VM"))
    assertFalse(ArtBridgePlatform.deriveRunsOnArt("Java HotSpot(TM) 64-Bit Server VM"))
    assertFalse(ArtBridgePlatform.deriveRunsOnArt(null))
    assertFalse("this test JVM is not ART", ArtBridgePlatform.runsOnArt)
  }
}
