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
  private val savedApplicationPublished = Interpreter.applicationPublished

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
    Interpreter.applicationPublished = savedApplicationPublished
    Interpreter.resetCompiledBodiesOnlyForTest()
    // A self-bootstrap here also starts the desktop reload server; release its port for the next class.
    resetDesktopBootstrapForTest()
  }

  /** The bytes of the class [baselineLoader] describes, for registering it directly. */
  private fun classBytes(internalName: String, value: Int): ByteArray {
    val path = BaselineClassNaming.CLASSES_DIR + "/" + BaselineClassNaming.internalNameToFileName(internalName)
    return baselineLoader(internalName, value).getResourceAsStream(path)!!.use { it.readBytes() }
  }

  /** Collects what [HotLog] writes while [block] runs. */
  private fun logsOf(block: () -> Unit): List<String> {
    val lines = java.util.Collections.synchronizedList(ArrayList<String>())
    val saved = HotLog.sink
    HotLog.sink = HotLog.Sink { level, _, msg, _ -> lines += "$level $msg" }
    try {
      block()
    } finally {
      HotLog.sink = saved
    }
    return lines
  }

  @Test fun `a published dispatcher is ready for a class it holds`() {
    val dispatcher = InterpreterDispatcher(ClassTable(), StubArtBridge())
    dispatcher.registerBaseline(classBytes("com/example/Held", 3))
    Interpreter.active = dispatcher
    assertTrue(Interpreter.dispatchReady("com/example/Held"))
    assertSame("asking must not replace the dispatcher", dispatcher, Interpreter.active)
  }

  @Test fun `a baseline class the lazy probe resolves is ready, as it is for dispatch`() {
    val table = ClassTable()
    val dispatcher = InterpreterDispatcher(table, StubArtBridge())
    val asked = ArrayList<String>()
    table.setLazyBaselineProbe { name ->
      asked += name
      if (name == "com/example/Lazy") dispatcher.registerBaseline(classBytes(name, 4)) else null
    }
    Interpreter.active = dispatcher
    assertTrue(Interpreter.dispatchReady("com/example/Lazy"))
    assertEquals(4, Interpreter.dispatch("com/example/Lazy", "answer()I", emptyArray()))
    assertFalse(Interpreter.dispatchReady("com/example/Native"))
    assertEquals("the probe decides membership, as for dispatch", listOf("com/example/Lazy", "com/example/Native"), asked)
  }

  // Issue #64: `:feature`'s unit tests self-bootstrap a dispatcher from `:feature`'s baseline, and a `:lib`
  // class it cannot hold answered ready, so its `toString` returned null instead of running its compiled body.
  @Test fun `a class in no baseline of the bootstrapped dispatcher is not ready, and its module's other classes are`() {
    thread.contextClassLoader = baselineLoader("com/example/feature/Own", 9)
    val logs = logsOf {
      assertFalse(Interpreter.dispatchReadyOn("com/example/lib/ReproPlain", onArt = false))
      assertFalse(Interpreter.dispatchReadyOn("com/example/lib/ReproPlain", onArt = false))
    }
    assertNotNull("the bootstrap still published the dispatcher", Interpreter.active)
    assertTrue(Interpreter.dispatchReadyOn("com/example/feature/Own", onArt = false))
    assertEquals(9, Interpreter.dispatch("com/example/feature/Own", "answer()I", emptyArray()))

    val reported = logs.filter { it.contains("com/example/lib/ReproPlain") }
    assertEquals("reported once, not on every call: $logs", 1, reported.size)
    assertTrue(reported.single(), reported.single().startsWith("W "))
    assertTrue(reported.single(), reported.single().contains("run as compiled"))
    assertTrue("no APK off a device: ${reported.single()}", !reported.single().contains("APK"))
  }

  @Test fun `on ART a class in no baseline of the published dispatcher is not ready either, and does not throw`() {
    Interpreter.active = InterpreterDispatcher(ClassTable(), StubArtBridge())
    val logs = logsOf { assertFalse(Interpreter.dispatchReadyOn("com/example/Unpackaged", onArt = true)) }
    assertTrue(logs.toString(), logs.single().contains("not packaged into this APK"))
  }

  /**
   * A loaded class whose `toString` has the compiler's guarded shape (`DispatchBodyBuilder.buildGuardedBody`): the
   * stub behind `Interpreter.dispatchReady`, then a private compiled twin that returns "compiled".
   */
  private fun loadGuardedClass(internalName: String): Class<*> {
    val runtime = "com/skydoves/compose/hotswan/interpreter/runtime/Interpreter"
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
    cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
      visitCode()
      visitVarInsn(Opcodes.ALOAD, 0)
      visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitMethod(Opcodes.ACC_PUBLIC, "toString", "()Ljava/lang/String;", null, null).apply {
      val compiled = org.objectweb.asm.Label()
      visitCode()
      visitLdcInsn(internalName)
      visitMethodInsn(Opcodes.INVOKESTATIC, runtime, "dispatchReady", "(Ljava/lang/String;)Z", false)
      visitJumpInsn(Opcodes.IFEQ, compiled)
      visitLdcInsn(internalName)
      visitLdcInsn("toString()Ljava/lang/String;")
      visitInsn(Opcodes.ICONST_1)
      visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object")
      visitInsn(Opcodes.DUP)
      visitInsn(Opcodes.ICONST_0)
      visitVarInsn(Opcodes.ALOAD, 0)
      visitInsn(Opcodes.AASTORE)
      visitMethodInsn(
        Opcodes.INVOKESTATIC,
        runtime,
        "dispatch",
        "(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;",
        false,
      )
      visitTypeInsn(Opcodes.CHECKCAST, "java/lang/String")
      visitInsn(Opcodes.ARETURN)
      visitLabel(compiled)
      visitVarInsn(Opcodes.ALOAD, 0)
      visitMethodInsn(Opcodes.INVOKESPECIAL, internalName, "toString\$hotswanCompiled", "()Ljava/lang/String;", false)
      visitInsn(Opcodes.ARETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitMethod(Opcodes.ACC_PRIVATE, "toString\$hotswanCompiled", "()Ljava/lang/String;", null, null).apply {
      visitCode()
      visitLdcInsn("compiled")
      visitInsn(Opcodes.ARETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    val bytes = cw.toByteArray()
    val loader = object : ClassLoader(DispatchReadyTest::class.java.classLoader) {
      fun define(): Class<*> = defineClass(internalName.replace('/', '.'), bytes, 0, bytes.size)
    }
    return loader.define()
  }

  /** The baseline form of the guarded class: its `toString` returns "interpreted". */
  private fun interpretedBaselineOf(internalName: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
    cw.visitMethod(Opcodes.ACC_PUBLIC, "toString", "()Ljava/lang/String;", null, null).apply {
      visitCode()
      visitLdcInsn("interpreted")
      visitInsn(Opcodes.ARETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  // The seam #64 crossed: a guarded method of a class the published dispatcher cannot hold, run for real. It returned
  // the type default (null, which the stub's cast turned into a crash) although its compiled body was right there.
  @Test fun `a guarded method of a class no baseline holds runs its compiled body, and one the dispatcher holds dispatches`() {
    val dispatcher = InterpreterDispatcher(ClassTable(), StubArtBridge())
    Interpreter.active = dispatcher
    val unheld = loadGuardedClass("com/example/lib/Unheld").getDeclaredConstructor().newInstance()
    logsOf { assertEquals("compiled", unheld.toString()) }

    dispatcher.registerBaseline(interpretedBaselineOf("com/example/lib/Held"))
    val held = loadGuardedClass("com/example/lib/Held").getDeclaredConstructor().newInstance()
    assertEquals("positive control: a held class still dispatches", "interpreted", held.toString())
  }

  @Test fun `a class registered after a miss is ready from then on`() {
    val dispatcher = InterpreterDispatcher(ClassTable(), StubArtBridge())
    Interpreter.active = dispatcher
    logsOf { assertFalse(Interpreter.dispatchReady("com/example/Pushed")) }
    dispatcher.register(classBytes("com/example/Pushed", 6))
    assertTrue("a miss is never cached as an answer", Interpreter.dispatchReady("com/example/Pushed"))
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
    Interpreter.active = InterpreterDispatcher(ClassTable(), StubArtBridge()).apply {
      registerBaseline(classBytes("com/example/Early", 1))
    }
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

  // An Application's constructor and attachBaseContext run before ActivityThread publishes it, so nothing can
  // bootstrap there yet. Instrumented code they call runs as compiled; once the app is published, a missing
  // dispatcher is a broken install again.
  @Test fun `on ART before the Application is published the answer is false, and is not remembered`() {
    Interpreter.applicationPublished = { false }
    repeat(2) { assertFalse(Interpreter.dispatchReadyOn("com/example/AppInit", onArt = true)) }
    assertNull(Interpreter.active)

    Interpreter.applicationPublished = { true }
    try {
      Interpreter.dispatchReadyOn("com/example/AppInit", onArt = true)
      fail("once the Application is published, a device without a dispatcher must fail loudly")
    } catch (e: IllegalStateException) {
      assertTrue(e.message.orEmpty().contains("com/example/AppInit"))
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
