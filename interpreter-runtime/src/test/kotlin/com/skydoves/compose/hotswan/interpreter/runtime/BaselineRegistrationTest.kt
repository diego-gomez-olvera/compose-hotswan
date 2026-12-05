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

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

/**
 * Issue #63: the app parses a baseline class only when it first runs it.
 *
 * Registering every class at startup kept a parsed copy of the whole baseline for the life of the process, about
 * five times its class-file size, and a 38 MB baseline went past a 192 MB heap limit before the first screen
 * needed more than a hundred classes. The eager fill stays behind `debug.hotswan.lazyBaseline` (here
 * `-Dhotswan.lazyBaseline`) so the A/B is one switch away.
 */
@OptIn(HotSwanV2PoCApi::class)
class BaselineRegistrationTest {

  private val names = (0 until 5).map { "com/example/Baseline$it" }

  /** A [ClassBytesSource] over [classNames] that counts what it is asked to read. */
  private inner class CountingSource(classNames: List<String> = names) : ClassBytesSource {
    val bytes = classNames.associateWith { classBytes(it) }
    var loadAllCalls = 0
    val loadOneCalls = mutableListOf<String>()
    override fun loadAll(): List<ByteArray> {
      loadAllCalls += 1
      return bytes.values.toList()
    }
    override fun loadOne(internalName: String): ByteArray? {
      loadOneCalls += internalName
      return bytes[internalName]
    }
    override fun listNames(): Set<String> = bytes.keys
  }

  private fun classBytes(name: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
      visitCode()
      visitVarInsn(Opcodes.ALOAD, 0)
      visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** A dispatcher wired as `HotSwanRoot.dispatcherForApplication` wires one, over [source]. */
  private fun install(source: CountingSource): InterpreterDispatcher {
    val dispatcher = InterpreterDispatcher(ClassTable(), ReflectionArtBridge(javaClass.classLoader!!))
    dispatcher.classTable.setLazyBaselineProbe { HotSwanRoot.lazyRegisterBaseline(it) }
    HotSwanRoot.installLazyBaselineSource(source, dispatcher, source.listNames())
    return dispatcher
  }

  private val logLines = mutableListOf<String>()
  private val originalSink = HotLog.sink
  private val originalFootprint = HotSwanRoot.baselineFootprint

  @Before fun captureLog() {
    HotLog.sink = HotLog.Sink { _, _, msg, _ -> synchronized(logLines) { logLines += msg } }
  }

  @After fun resetRoot() {
    HotLog.sink = originalSink
    HotSwanRoot.baselineFootprint = originalFootprint
    System.clearProperty("hotswan.lazyBaseline")
    HotSwanRoot.baselineFillComplete = false
    val empty = CountingSource(emptyList())
    HotSwanRoot.installLazyBaselineSource(empty, InterpreterDispatcher(ClassTable(), ReflectionArtBridge(javaClass.classLoader!!)), emptySet())
  }

  private fun heapWarnings() = synchronized(logLines) { logLines.filter { it.contains("android:largeHeap") } }

  @Test fun `by default nothing is parsed at startup and a class is registered when first needed`() {
    val source = CountingSource()
    val dispatcher = install(source)

    val fill = HotSwanRoot.startBaselineFill(source, dispatcher, names.size)

    assertNull("no fill thread by default", fill)
    assertEquals("the whole baseline is never read", 0, source.loadAllCalls)
    assertEquals("nothing is registered before the app runs a class", 0, dispatcher.classTable.size)

    assertNotNull(dispatcher.classTable.findInterpretedClass("com/example/Baseline3"))
    assertEquals("exactly the class the app ran", listOf("com/example/Baseline3"), dispatcher.classTable.listInternalNames())
    assertEquals(listOf("com/example/Baseline3"), source.loadOneCalls)
    assertNull("a native class never reads an asset", dispatcher.classTable.findInterpretedClass("java/lang/String"))
    assertEquals(listOf("com/example/Baseline3"), source.loadOneCalls)
  }

  @Test fun `the kill switch brings the eager fill back`() {
    System.setProperty("hotswan.lazyBaseline", "false")
    val source = CountingSource()
    val dispatcher = install(source)

    val fill = HotSwanRoot.startBaselineFill(source, dispatcher, names.size)

    assertNotNull("the switch off starts the fill", fill)
    fill!!.join(10_000)
    assertFalse("the fill finished", fill.isAlive)
    assertEquals(1, source.loadAllCalls)
    assertEquals("every baseline class is registered up front", names.toSet(), dispatcher.classTable.listInternalNames().toSet())
    assertTrue(HotSwanRoot.baselineFillComplete)
  }

  @Test fun `each registered class counts once and the warning is logged once`() {
    // A limit any class reaches, so the first registration warns.
    HotSwanRoot.baselineFootprint = HotSwanRoot.BaselineFootprint { 1L }
    val source = CountingSource()
    val dispatcher = install(source)
    dispatcher.classTable.findInterpretedClass("com/example/Baseline0")
    assertEquals("the first class the app runs reaches the limit", 1, heapWarnings().size)

    // The eager fill registers Baseline0 again (install-if-absent) and four more: counted once each, no second warning.
    System.setProperty("hotswan.lazyBaseline", "false")
    HotSwanRoot.startBaselineFill(source, dispatcher, names.size)!!.join(10_000)
    assertEquals(names.size, HotSwanRoot.baselineFootprint.classes)
    assertEquals("logged once per process", 1, heapWarnings().size)
    assertTrue(heapWarnings().single(), heapWarnings().single().contains("1 interpreted class(es)"))
  }

  @Test fun `the heap warning names the remedy once the parsed classes reach half the heap limit`() {
    val limit = 192L * 1024 * 1024
    // 5x the class bytes: about 19.2 MB of class files is half of 192 MB (rounded up to a whole byte).
    val half = (limit / 2 + 4) / 5
    assertNull("below half of the limit nothing is said", HotSwanRoot.baselineHeapWarning(1_000, half - 1, limit))
    val warning = HotSwanRoot.baselineHeapWarning(2_304, half, limit)
    assertNotNull(warning)
    assertTrue(warning, warning!!.contains("2304 interpreted class(es)"))
    assertTrue("names the limit as ART reports it: $warning", warning.contains("192.0 MB Java heap limit"))
    assertTrue("names the remedy: $warning", warning.contains("android:largeHeap=\"true\" on <application>"))
  }
}
