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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode

/** Stands in for an APK coroutine shim: a real class the interpreter constructs, whose bodies the table holds. */
class ShimCoroutineStandIn

/**
 * A coroutine the APK's rewritten shim runs resumes on the machine that created it, and follows a push only to the
 * same state machine ([StackInterpreter.coroutineBodyFor]).
 *
 * The shim's `invokeSuspend` calls [InterpreterDispatcher.dispatch] with the coroutine, an ART object, as the
 * receiver, and an interpreted `invoke` calls `invokeSuspend` on it directly. Lambda classes are named by position, so
 * a `launch { }` inserted above a running one takes its class name; resuming the running coroutine on the new body
 * fails with kotlinc's `call to 'resume' before 'invoke' with coroutine`. Each body here returns the text it is, so
 * the answer names the body that ran.
 */
class ShimResumeBodyTest {

  private companion object {
    val SHIM: String = ShimCoroutineStandIn::class.java.name.replace('.', '/')
    const val FACTORY = "synth/ShimFactory"
    const val INVOKE_SUSPEND = "invokeSuspend(Ljava/lang/Object;)Ljava/lang/Object;"
  }

  /**
   * The interpreter's copy of the shim class: `invokeSuspend` returning [text]. [states] is the number of cases its
   * label switch has; [bound] a loop bound and [step] an `iinc` step, the constants a user edits in a running body.
   */
  private fun shim(text: String, states: Int = 2, bound: Int = 10, step: Int = 1): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, SHIM, null, "java/lang/Object", null)
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "invokeSuspend", "(Ljava/lang/Object;)Ljava/lang/Object;", null, null)
      .apply {
        visitCode()
        // The label switch, as kotlinc writes one: every case falls through to the same tail here.
        val tail = Label()
        visitInsn(Opcodes.ICONST_0)
        visitTableSwitchInsn(0, states - 1, tail, *Array(states) { tail })
        visitLabel(tail)
        visitInsn(Opcodes.ICONST_0)
        visitVarInsn(Opcodes.ISTORE, 2)
        visitIincInsn(2, step)
        visitVarInsn(Opcodes.ILOAD, 2)
        pushInt(bound)
        val done = Label()
        visitJumpInsn(Opcodes.IF_ICMPGE, done)
        visitLabel(done)
        visitLdcInsn(text)
        visitInsn(Opcodes.ARETURN)
        visitMaxs(0, 0)
        visitEnd()
      }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun MethodVisitor.pushInt(v: Int) = if (v in Byte.MIN_VALUE..Byte.MAX_VALUE) visitIntInsn(Opcodes.BIPUSH, v) else visitLdcInsn(v)

  /** `create()` constructs the coroutine as a shim's `create` does; `start(c)` calls its `invokeSuspend` as `invoke` does. */
  private fun factory(): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, FACTORY, null, "java/lang/Object", null)
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "create", "()Ljava/lang/Object;", null, null).apply {
      visitCode()
      visitTypeInsn(Opcodes.NEW, SHIM)
      visitInsn(Opcodes.DUP)
      visitMethodInsn(Opcodes.INVOKESPECIAL, SHIM, "<init>", "()V", false)
      visitInsn(Opcodes.ARETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "start", "(Ljava/lang/Object;)Ljava/lang/Object;", null, null).apply {
      visitCode()
      visitVarInsn(Opcodes.ALOAD, 0)
      visitTypeInsn(Opcodes.CHECKCAST, SHIM)
      visitInsn(Opcodes.ACONST_NULL)
      visitMethodInsn(Opcodes.INVOKEVIRTUAL, SHIM, "invokeSuspend", "(Ljava/lang/Object;)Ljava/lang/Object;", false)
      visitInsn(Opcodes.ARETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun dispatcher(first: ByteArray): InterpreterDispatcher =
    InterpreterDispatcher(ClassTable().apply { setArtClassProbe { _ -> false } }, ReflectionArtBridge(javaClass.classLoader!!))
      .also {
        it.register(first)
        it.register(factory())
      }

  /** A resume from ART: the shim's `invokeSuspend` dispatching with the coroutine. */
  private fun InterpreterDispatcher.resume(coroutine: Any): Any? = dispatch(SHIM, INVOKE_SUSPEND, arrayOf(coroutine, Unit))

  private fun methodOf(bytes: ByteArray) = ClassNode().also { org.objectweb.asm.ClassReader(bytes).accept(it, 0) }
    .methods.single { it.name == "invokeSuspend" }

  @Test
  fun `a running coroutine finishes on its own machine when another lambda takes its class`() {
    val d = dispatcher(shim("ticker"))
    val running = ShimCoroutineStandIn()
    assertEquals("ticker", d.resume(running))
    // `launch { println("new") }` inserted above: the new lambda is this class now.
    d.register(shim("new", states = 1))
    assertEquals("the parked coroutine keeps its state machine", "ticker", d.resume(running))
    assertEquals("a coroutine started after the swap runs the new one", "new", d.resume(ShimCoroutineStandIn()))
  }

  @Test
  fun `a coroutine keeps the machine that created it even when a swap lands before its first resume`() {
    val d = dispatcher(shim("ticker"))
    val created = d.dispatch(FACTORY, "create()Ljava/lang/Object;", arrayOf())!!
    assertTrue(created is ShimCoroutineStandIn)
    d.register(shim("new", states = 1))
    assertEquals("ticker", d.resume(created))
  }

  @Test
  fun `a coroutine started through invoke is remembered by its first resume`() {
    // `flow { }`, `coroutineScope`, `callbackFlow`: the first segment runs inside the interpreted `invoke`, which
    // calls `invokeSuspend` directly, not through the shim.
    val d = dispatcher(shim("collector"))
    val started = ShimCoroutineStandIn()
    assertEquals("collector", d.dispatch(FACTORY, "start(Ljava/lang/Object;)Ljava/lang/Object;", arrayOf(started)))
    d.register(shim("new", states = 1))
    assertEquals("collector", d.resume(started))
  }

  @Test
  fun `a running coroutine follows an edit of its own constants, loop bounds and steps included`() {
    val d = dispatcher(shim("tick"))
    val running = ShimCoroutineStandIn()
    assertEquals("tick", d.resume(running))
    d.register(shim("tock", bound = 20, step = 2))
    assertEquals("the edit reaches the running coroutine", "tock", d.resume(running))
    // And from there it is the body this coroutine runs: a different state machine does not take it over.
    d.register(shim("new", states = 3))
    assertEquals("tock", d.resume(running))
  }

  @Test
  fun `the state-machine rule refuses a different label switch and allows what the constants-only rule refuses`() {
    val base = methodOf(shim("a"))
    assertFalse(ClassTable.sameStateMachine(base, methodOf(shim("a", states = 3))))
    assertTrue(ClassTable.sameStateMachine(base, methodOf(shim("b", bound = 20, step = 2))))
    // The constants-only rule stays its own: a constant that feeds a comparison is not an edit it follows.
    assertFalse(ClassTable.sameShapeExceptConstants(base, methodOf(shim("b", bound = 20))))
  }
}
