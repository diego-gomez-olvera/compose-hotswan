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

import androidx.compose.runtime.Composer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.lang.reflect.Proxy

/**
 * Where a code token is read ([CodeInvalidationSignal], "Two reads per restartable composable").
 *
 * The entry read lands in the caller's scope. A restartable composable must read again inside its own
 * group, or a bump re-runs the caller, the caller passes unchanged arguments, and the edited body
 * skips. Pinned against the interpreter itself, with a `Composer` that records what was called.
 */
class CodeTokenOwnScopeReadTest {

  private companion object {
    const val OWNER = "com/example/RowKt"
    const val COMPOSER = "androidx/compose/runtime/Composer"
    const val DESC = "(L$COMPOSER;I)V"
  }

  private val events = mutableListOf<String>()

  private val recording = object : CodeInvalidationSignal {
    override fun observe(owner: String, name: String, desc: String) {
      events += "read $owner.$name$desc"
    }
    override fun bump(changed: Collection<CodeKey>) = CodeBump(0, 0, emptySet())
  }

  @After fun tearDown() {
    Interpreter.resetCodeInvalidationForTesting()
  }

  /** `Row(composer, changed)` opening [groupCall] with key 7, closing it with [endCall], returning. */
  private fun row(groupCall: String, startDesc: String, endCall: String, endDesc: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "Row", DESC, null, null).apply {
      visitCode()
      visitVarInsn(Opcodes.ALOAD, 0)
      visitIntInsn(Opcodes.BIPUSH, 7)
      visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, groupCall, startDesc, true)
      if (!startDesc.endsWith(")V")) visitVarInsn(Opcodes.ASTORE, 0)
      visitVarInsn(Opcodes.ALOAD, 0)
      visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, endCall, endDesc, true)
      if (!endDesc.endsWith(")V")) visitInsn(Opcodes.POP)
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun run(bytes: ByteArray) {
    Interpreter.resetCodeInvalidationForTesting(recording)
    val table = ClassTable().apply {
      setArtClassProbe { _ -> false }
      installNewFromBytecode(bytes)
    }
    val dispatcher = InterpreterDispatcher(table, ReflectionArtBridge(javaClass.classLoader!!))
    val composer = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Composer::class.java)) { proxy, m, _ ->
      events += "composer ${m.name}"
      if (m.returnType == Composer::class.java) proxy else null
    }
    val ic = table.findInterpretedClass(OWNER)!!
    dispatcher.interpreter.interpret(ic, ic.findDeclaredMethod("Row$DESC")!!, arrayOf(composer, 0))
  }

  @Test
  fun `a restartable composable reads its token again inside its own group`() {
    run(row("startRestartGroup", "(I)L$COMPOSER;", "endRestartGroup", "()Landroidx/compose/runtime/ScopeUpdateScope;"))
    assertEquals(
      listOf(
        "read $OWNER.Row$DESC",
        "composer startRestartGroup",
        "read $OWNER.Row$DESC",
        "composer endRestartGroup",
      ),
      events,
    )
  }

  @Test
  fun `a body that opens no restart group reads once, at entry`() {
    run(row("startReplaceGroup", "(I)V", "endReplaceGroup", "()V"))
    assertEquals(
      listOf("read $OWNER.Row$DESC", "composer startReplaceGroup", "composer endReplaceGroup"),
      events,
    )
  }
}
