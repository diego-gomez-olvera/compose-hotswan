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
import org.junit.Assert.assertEquals
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodNode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * A static access that races a reload's swap runs the new `<clinit>`, never the old one.
 *
 * If the swap reset the class's [ClinitGuard] before publishing the new method table, a frame landing in between
 * (for example a background animation that reads the class every frame on the main thread) could find the guard
 * reset, run the `<clinit>` still in the old table, and mark the class done. Top-level `val`s the rewrite added would
 * then stay at their defaults (read as null) because the new `<clinit>` never ran.
 *
 * The reader thread below plays the animation. `hotswan.clinitSwapDelayMs` holds the swap inside that window long
 * enough for the reader to land in it every time, so the test does not depend on luck.
 */
class ClinitSwapRaceTest {

  private companion object {
    const val FACADE = "com/example/PersonListScreenKt"
    const val TINTS = "Tints"
    const val CREST = "CrestShape"
  }

  /** The facade: `Tints` set by `<clinit>`; [rewrite] adds `CrestShape`, also set there. */
  private fun facade(rewrite: Boolean): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, FACADE, null, "java/lang/Object", null)
    cw.visitSource("PersonListScreen.kt", null)
    cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, TINTS, "Ljava/lang/Object;", null, null).visitEnd()
    if (rewrite) cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, CREST, "Ljava/lang/Object;", null, null).visitEnd()
    cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null).apply {
      visitCode()
      visitLdcInsn(if (rewrite) "ocean" else "sunflower")
      visitFieldInsn(Opcodes.PUTSTATIC, FACADE, TINTS, "Ljava/lang/Object;")
      if (rewrite) {
        visitLdcInsn("wave")
        visitFieldInsn(Opcodes.PUTSTATIC, FACADE, CREST, "Ljava/lang/Object;")
      }
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** A host body that is exactly `GETSTATIC FACADE.<field> ; ARETURN`, the read a composable body makes. */
  private fun reader(table: ClassTable, field: String): Pair<InterpretedClass, MethodNode> {
    val m = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "read", "()Ljava/lang/Object;", null, null)
    m.maxStack = 1
    m.maxLocals = 0
    m.instructions = InsnList().apply {
      add(FieldInsnNode(Opcodes.GETSTATIC, FACADE, field, "Ljava/lang/Object;"))
      add(InsnNode(Opcodes.ARETURN))
    }
    m.tryCatchBlocks = mutableListOf()
    val host = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "com/example/Read${field}Host"
      superName = "java/lang/Object"
      methods.add(m)
    }
    return InterpretedClass(host).also { table.installNew(it) } to m
  }

  private fun read(table: ClassTable, host: Pair<InterpretedClass, MethodNode>): Any? =
    StackInterpreter(table, StubArtBridge()).interpret(host.first, host.second, emptyArray())

  /** Pushes the base facade, then the rewrite while a reader keeps reading the class: `(CrestShape, Tints)` after. */
  private fun crestAfterARacedSwap(): Pair<Any?, Any?> {
    val table = ClassTable().apply { setArtClassProbe { false } }
    table.swapAndCollectComposableKeyDelta(facade(rewrite = false))
    val tints = reader(table, TINTS)
    val crest = reader(table, CREST)
    assertEquals("the first push runs its own <clinit>", "sunflower", read(table, tints))

    val stop = AtomicBoolean(false)
    val reading = CountDownLatch(1)
    val reads = AtomicInteger()
    val animation = thread(name = "animation") {
      while (!stop.get()) {
        read(table, tints)
        reads.incrementAndGet()
        reading.countDown()
      }
    }
    reading.await()
    System.setProperty("hotswan.clinitSwapDelayMs", "200")
    try {
      table.swapAndCollectComposableKeyDelta(facade(rewrite = true))
    } finally {
      System.clearProperty("hotswan.clinitSwapDelayMs")
      stop.set(true)
      animation.join()
    }

    check(reads.get() > 0)
    return read(table, crest) to read(table, tints)
  }

  @Test fun `a frame that lands inside the swap leaves the rewrite's statics initialised`() {
    val (crest, tints) = crestAfterARacedSwap()
    assertEquals("the rewrite's new static must hold what its <clinit> assigned", "wave", crest)
    assertEquals("and the edited one the new value", "ocean", tints)
  }

  @Test fun `with the switch off the same race leaves the new static null`() {
    // The control: proves the reader really lands in the window, so the test above can go red.
    System.setProperty("hotswan.atomicClinitSwap", "false")
    try {
      val (crest, tints) = crestAfterARacedSwap()
      assertEquals("the old <clinit> ran in the window and marked the class done", null, crest)
      assertEquals("sunflower", tints)
    } finally {
      System.clearProperty("hotswan.atomicClinitSwap")
    }
  }

  @Test fun `without a racing reader the rewrite's statics are initialised too`() {
    val table = ClassTable().apply { setArtClassProbe { false } }
    table.swapAndCollectComposableKeyDelta(facade(rewrite = false))
    val tints = reader(table, TINTS)
    val crest = reader(table, CREST)
    assertEquals("sunflower", read(table, tints))
    table.swapAndCollectComposableKeyDelta(facade(rewrite = true))
    assertEquals("wave", read(table, crest))
    assertEquals("ocean", read(table, tints))
  }
}
