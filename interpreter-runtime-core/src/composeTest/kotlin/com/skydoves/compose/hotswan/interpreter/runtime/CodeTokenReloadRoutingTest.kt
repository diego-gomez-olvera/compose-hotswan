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

import androidx.compose.runtime.snapshots.SnapshotStateObserver
import com.skydoves.compose.hotswan.interpreter.runtime.testutil.StubArtBridge
import com.skydoves.compose.hotswan.protocol.Messages
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.net.ServerSocket
import java.util.Base64

/**
 * `handleReload`'s route: code tokens for a body-only push, the whole tree for everything else.
 *
 * [SnapshotCodeInvalidationTest] covers the seam; this pins the server around it, end to end through the swap.
 * The oracle is the push itself (which method it edits) and which scope executed what.
 */
class CodeTokenReloadRoutingTest {

  private companion object {
    const val OWNER = "com/example/RouteKt"
    const val ROW_DESC = "(Landroidx/compose/runtime/Composer;I)Ljava/lang/String;"
  }

  /** Same queue-and-drain main thread as [LiteralPatchInvalidationSeamTest]. */
  private class DeferringMainThread : MainThreadExecutor {
    val queue = ArrayDeque<() -> Unit>()
    override fun post(action: () -> Unit) {
      queue.addLast(action)
    }
    override fun postDelayed(delayMs: Long, action: () -> Unit) {
      queue.addLast(action)
    }
    fun drainUntilQuiet(maxRounds: Int = 500) {
      var rounds = 0
      while (queue.isNotEmpty() && rounds++ < maxRounds) {
        val batch = queue.toList()
        queue.clear()
        batch.forEach { it() }
      }
    }
  }

  private lateinit var main: DeferringMainThread
  private lateinit var observer: SnapshotStateObserver
  private val notified = mutableListOf<Any>()
  private val onChanged: (Any) -> Unit = { scope -> notified += scope }
  private val logLines = mutableListOf<String>()
  private val originalSink = HotLog.sink

  @Before fun setUp() {
    Interpreter.resetCodeInvalidationForTesting()
    notified.clear()
    logLines.clear()
    main = DeferringMainThread()
    observer = SnapshotStateObserver { it() }
    observer.start()
    HotLog.sink = HotLog.Sink { _, _, msg, _ -> logLines += msg }
  }

  @After fun tearDown() {
    HotLog.sink = originalSink
    observer.stop()
    observer.clear()
    Interpreter.resetCodeInvalidationForTesting()
  }

  /** A facade with a composable `Row`, a non-composable `helper`, a `<clinit>`, and optionally `extra`. */
  private fun route(rowText: String = "row", clinitValue: Int = 1, helperValue: Int = 1, extra: Boolean = false): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "X", "I", null, null).visitEnd()
    cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null).apply {
      visitCode()
      visitLdcInsn(clinitValue)
      visitFieldInsn(Opcodes.PUTSTATIC, OWNER, "X", "I")
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "Row", ROW_DESC, null, null).apply {
      visitCode()
      visitLdcInsn(rowText)
      visitInsn(Opcodes.ARETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "helper", "()I", null, null).apply {
      visitCode()
      visitLdcInsn(helperValue)
      visitInsn(Opcodes.IRETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    if (extra) {
      cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "extra", "()V", null, null).apply {
        visitCode()
        visitInsn(Opcodes.RETURN)
        visitMaxs(0, 0)
        visitEnd()
      }
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun installed(apk: ByteArray = route()): ClassTable {
    return ClassTable().apply {
      setArtClassProbe { _ -> false }
      setBaselineBytesProbe { n -> if (n == OWNER) apk else null }
      installNewFromBytecode(apk)
    }
  }

  private fun server(table: ClassTable) = HotSwanV2Server(
    InterpreterDispatcher(table, StubArtBridge()),
    javaClass.classLoader!!,
    basePort = ServerSocket(0).use { it.localPort },
    mainThread = main,
  )

  /** [scope] executes `Row` the way [StackInterpreter.interpret] enters it. */
  private fun runsRow(scope: Any, table: ClassTable) {
    val ic = table.findInterpretedClass(OWNER)!!
    val row = ic.findDeclaredMethod("Row$ROW_DESC")!!
    observer.observeReads(scope, onChanged) { Interpreter.observeCode(ic, row) }
  }

  private fun push(s: HotSwanV2Server, bytes: ByteArray) {
    val reply = s.handleReload(
      Messages.InterpreterReloadRequest(
        buildId = "b1",
        compilerPluginVersion = "test",
        interpClasses = mapOf(OWNER to Base64.getEncoder().encodeToString(bytes)),
      ),
    )
    assertTrue("reload must apply: $reply", reply is Messages.InterpreterReloadResponse.Ok)
    main.drainUntilQuiet()
  }

  @Test
  fun `a body-only push invalidates the scope that ran the method and skips the whole-tree pass`() {
    val table = installed()
    runsRow("row", table)
    observer.observeReads("bystander", onChanged) { }
    push(server(table), route(rowText = "edited"))
    assertEquals(listOf<Any>("row"), notified)
    assertTrue("$logLines", logLines.any { it.startsWith("code tokens: 1 changed method(s)") })
    assertFalse("$logLines", logLines.any { it.startsWith("whole-tree force+invalidateAll") })
  }

  @Test
  fun `a push a token cannot cover keeps the whole-tree pass and names why`() {
    val table = installed()
    runsRow("row", table)
    push(server(table), route(clinitValue = 2))
    assertTrue(
      "$logLines",
      logLines.any { it.startsWith("whole-tree force+invalidateAll") && it.endsWith("(code tokens: clinit-changed)") },
    )
    assertFalse("$logLines", logLines.any { it.startsWith("code tokens: ") })
  }

  @Test
  fun `a push that changes a non-composable method keeps the whole-tree pass`() {
    val table = installed()
    runsRow("row", table)
    push(server(table), route(helperValue = 2))
    assertTrue(
      "$logLines",
      logLines.any { it.startsWith("whole-tree force+invalidateAll") && it.endsWith("(code tokens: non-composable-changed)") },
    )
    assertFalse("$logLines", logLines.any { it.startsWith("code tokens: ") })
  }

  @Test
  fun `a push that removes a method keeps the whole-tree pass`() {
    val table = installed(route(extra = true))
    runsRow("row", table)
    push(server(table), route(rowText = "edited"))
    assertTrue(
      "$logLines",
      logLines.any { it.startsWith("whole-tree force+invalidateAll") && it.endsWith("(code tokens: removed-method)") },
    )
  }

  @Test
  fun `switched off, no method entry subscribes and a body-only push takes the whole-tree pass`() {
    Interpreter.primeCodeInvalidation(false)
    val table = installed()
    runsRow("row", table)
    push(server(table), route(rowText = "edited"))
    assertEquals("nothing subscribed while off, so nothing hears a token", emptyList<Any>(), notified)
    assertTrue(
      "$logLines",
      logLines.any { it.startsWith("whole-tree force+invalidateAll") && it.endsWith("(code tokens: code-tokens-off)") },
    )
  }
}
