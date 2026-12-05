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
import org.objectweb.asm.Opcodes
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A swap that re-runs a class's `<clinit>` waits for an initialization another thread has in flight
 * ([ClinitGuard.resetAround]). That wait must happen outside the class table's map update.
 *
 * Inside `ConcurrentHashMap.compute`, the swap holds the lock of the class's bin while it waits. If the thread
 * running that `<clinit>` registers a baseline class in the same bin (Android registers a baseline class the first
 * time the app needs it, for the whole session; issue #63), it blocks on that lock and never finishes the
 * `<clinit>` the swap is waiting for: the app freezes and every later reload hangs behind the server lock.
 */
class SwapOutsideMapUpdateTest {

  private companion object {
    const val OWNER = "com/example/ThemeKt"
  }

  /** A class whose `<clinit>` stores [value] in a static field. */
  private fun withClinit(value: Int): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "accent", "I", null, null).visitEnd()
    cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null).apply {
      visitCode()
      visitLdcInsn(value)
      visitFieldInsn(Opcodes.PUTSTATIC, OWNER, "accent", "I")
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun plainClass(name: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** `ConcurrentHashMap`'s bin of [key] in a table of 16, the size a table holding a handful of classes has. */
  private fun bin(key: String): Int {
    val h = key.hashCode()
    return ((h xor (h ushr 16)) and 0x7fffffff) and 15
  }

  @Test fun `a swap waiting for a running clinit lets that thread register a class in the same bin`() {
    // A baseline class nothing has used yet whose key shares the bin of the class being swapped.
    val sibling = (0 until 10_000).map { "com/example/Screen$it" }.first { bin(it) == bin(OWNER) }
    val table = ClassTable().apply {
      setArtClassProbe { _ -> false }
      val self = this
      val siblingBytes = plainClass(sibling)
      setLazyBaselineProbe { n -> if (n == sibling) self.installIfAbsentFromBytecode(siblingBytes) else null }
      installIfAbsentFromBytecode(withClinit(1))
    }
    val theme = table.findInterpretedClass(OWNER)!!

    // The main thread is running the class's `<clinit>`, which is about to touch the sibling for the first time.
    val running = CountDownLatch(1)
    val proceed = CountDownLatch(1)
    val main = thread(isDaemon = true, name = "app-main") {
      check(theme.clinitGuard.beginInit())
      running.countDown()
      proceed.await()
      table.findInterpretedClass(sibling)
      theme.clinitGuard.endInit()
    }
    assertTrue(running.await(5, TimeUnit.SECONDS))

    // A reload edits that `<clinit>`, so the swap waits for the running one to finish.
    val reload = thread(isDaemon = true, name = "hotswan-reload") {
      table.swapAndCollectComposableKeyDelta(withClinit(2))
    }
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (reload.state != Thread.State.WAITING && System.nanoTime() < deadline) Thread.sleep(5)
    assertEquals("precondition: the swap waits for the running <clinit>", Thread.State.WAITING, reload.state)

    proceed.countDown()
    main.join(5_000)
    reload.join(5_000)

    assertFalse("the app thread must finish its <clinit> (state ${main.state})", main.isAlive)
    assertFalse("the reload must finish (state ${reload.state})", reload.isAlive)
    assertTrue("the sibling was registered", sibling in table.listInternalNames())
  }
}
