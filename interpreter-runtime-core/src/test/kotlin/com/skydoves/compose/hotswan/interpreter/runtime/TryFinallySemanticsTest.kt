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

import com.skydoves.compose.hotswan.interpreter.runtime.testutil.SyntheticBytecode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Does an interpreted `finally` (and therefore `Closeable.use { }`) actually run?
 *
 * If a `finally` were skipped on any path, every `use { }` in interpreted app code would silently leak
 * its resource.
 *
 * Kotlin never emits `JSR`/`RET`: the compiler duplicates a `finally` body, inlining it on the normal
 * path and on every abrupt exit, plus one catch-all (`type == null`) exception-table entry for the
 * exceptional path. So "does `finally` run" is four separate questions, each a different mechanism in the
 * interpreter. All four are asserted here, plus the end-exclusive boundary of the protected range that
 * decides which of them applies.
 *
 * The "resource" is an `int[]` parameter, so every effect is observable from the test without an
 * `ArtBridge`: `slot[CLOSED]` is the `close()` a real `finally` would perform.
 */
class TryFinallySemanticsTest {

  private companion object {
    /** `arr[USED]`: the try body ran. */
    const val USED = 0

    /** `arr[CLOSED]`: the `finally` body ran. This is the `close()` under test. */
    const val CLOSED = 1

    /** `arr[SUPPRESSED]`: the typed `catch (Throwable)` half of the `use { }` shape ran. */
    const val SUPPRESSED = 2

    /** `arr[HANDLER]`: the catch-all handler was entered (as opposed to an inlined copy). */
    const val HANDLER = 3
  }

  /** `arr[index] = 1`: the bytecode a `closed = true` in a `finally` body compiles to. */
  private fun SyntheticBytecode.Bb.mark(arrSlot: Int, index: Int) {
    aload(arrSlot)
    iconst(index)
    iconst(1)
    iastore()
  }

  @Test fun `finally runs on the normal fall-through path`() {
    // try { arr[USED] = 1 } finally { arr[CLOSED] = 1 }: no throw, so the handler is never consulted and
    // the compiler's inlined copy of the finally body is what must execute.
    val arr = IntArray(4)
    val result = SyntheticBytecode.runMethod(
      maxStack = 3,
      maxLocals = 2,
      returnDesc = "I",
      paramDescs = listOf("[I"),
      args = arrayOf(arr),
    ) {
      val tryStart = label()
      val tryEnd = label()
      val handler = label()

      mark(tryStart)
      mark(0, USED)
      mark(tryEnd)
      mark(0, CLOSED) // inlined finally, normal path
      iconst(7)
      ireturn()

      mark(handler) // inlined finally, exceptional path
      astore(1)
      mark(0, CLOSED)
      aload(1)
      athrow()

      tryCatch(tryStart, tryEnd, handler, null)
    }

    assertEquals("the try body must run", 1, arr[USED])
    assertEquals("the finally body must run on the normal path", 1, arr[CLOSED])
    assertEquals(7, result)
  }

  @Test fun `finally runs and rethrows on the exception path`() {
    // try { throw e } finally { arr[CLOSED] = 1 }: the catch-all (type == null) entry must match the thrown
    // exception, run the cleanup, and rethrow the original throwable unchanged.
    val arr = IntArray(4)
    val boom = IllegalStateException("boom")

    val thrown = assertThrows(IllegalStateException::class.java) {
      SyntheticBytecode.runMethod(
        maxStack = 3,
        maxLocals = 3,
        returnDesc = "I",
        paramDescs = listOf("[I", "Ljava/lang/Throwable;"),
        args = arrayOf(arr, boom),
      ) {
        val tryStart = label()
        val tryEnd = label()
        val handler = label()

        mark(tryStart)
        mark(0, USED)
        aload(1)
        athrow()
        mark(tryEnd)
        mark(0, CLOSED)
        iconst(0)
        ireturn()

        mark(handler)
        astore(2)
        mark(0, HANDLER)
        mark(0, CLOSED)
        aload(2)
        athrow()

        tryCatch(tryStart, tryEnd, handler, null)
      }
    }

    assertEquals("the try body must run before the throw", 1, arr[USED])
    assertEquals("the catch-all handler must be entered", 1, arr[HANDLER])
    assertEquals("close() must run on the exception path — this is the leak that was suspected", 1, arr[CLOSED])
    assertSame("…and the ORIGINAL throwable must propagate, not a substitute", boom, thrown)
  }

  @Test fun `the use braces shape - typed catch plus catch-all - closes and propagates`() {
    // `Closeable.use { }` compiles to two exception-table entries over one body:
    //   [tryStart, tryEnd)      -> handler `java/lang/Throwable`  (`exception = e; throw e`)
    //   [tryStart, typedEnd)    -> handler `null`                 (`closeFinally(exception)`)
    // The typed entry must win at the throw site (table order), and the catch-all must then cover the
    // rethrow from inside that first handler, which is the instruction that actually closes.
    val arr = IntArray(4)
    val boom = java.io.IOException("read failed")

    val thrown = assertThrows(java.io.IOException::class.java) {
      SyntheticBytecode.runMethod(
        maxStack = 3,
        maxLocals = 3,
        returnDesc = "I",
        paramDescs = listOf("[I", "Ljava/lang/Throwable;"),
        args = arrayOf(arr, boom),
      ) {
        val tryStart = label()
        val tryEnd = label()
        val typedHandler = label()
        val typedEnd = label()
        val anyHandler = label()

        mark(tryStart)
        mark(0, USED)
        aload(1)
        athrow()
        mark(tryEnd)

        mark(typedHandler) // catch (e: Throwable) { exception = e; throw e }
        astore(2)
        mark(0, SUPPRESSED)
        aload(2)
        athrow()
        mark(typedEnd)

        mark(anyHandler) // finally { closeFinally(exception) }
        astore(2)
        mark(0, CLOSED)
        aload(2)
        athrow()

        tryCatch(tryStart, tryEnd, typedHandler, "java/lang/Throwable")
        tryCatch(tryStart, typedEnd, anyHandler, null)
      }
    }

    assertEquals("the block must run", 1, arr[USED])
    assertEquals("the typed entry must win at the throw site (first match in table order)", 1, arr[SUPPRESSED])
    assertEquals("the catch-all must cover the rethrow and close the resource", 1, arr[CLOSED])
    assertSame("`use { }` must not swallow or replace the failure", boom, thrown)
  }

  @Test fun `an abrupt return inside the protected range runs the finally and is NOT diverted into the handler`() {
    // `try { return 42 } finally { close() }`: the compiler inlines the finally before the return, and the
    // return itself must reach the caller. The interpreter signals a return by throwing
    // `InterpreterReturnSignal`, so this is the one shape where a mis-ordered catch would send a normal
    // return into the catch-all handler, silently turning `return 42` into whatever the handler yields.
    val arr = IntArray(4)
    val result = SyntheticBytecode.runMethod(
      maxStack = 3,
      maxLocals = 2,
      returnDesc = "I",
      paramDescs = listOf("[I"),
      args = arrayOf(arr),
    ) {
      val tryStart = label()
      val tryEnd = label()
      val handler = label()

      mark(tryStart)
      mark(0, USED)
      mark(0, CLOSED) // inlined finally, ahead of the abrupt exit
      iconst(42)
      ireturn() // <- inside [tryStart, tryEnd)
      mark(tryEnd)

      mark(handler)
      astore(1)
      mark(0, HANDLER)
      aload(1)
      athrow()

      tryCatch(tryStart, tryEnd, handler, null)
    }

    assertEquals("the value returned from inside the try must survive", 42, result)
    assertEquals("the inlined finally must have run", 1, arr[CLOSED])
    assertEquals("a return is NOT an exception — the handler must stay untouched", 0, arr[HANDLER])
  }

  @Test fun `a throw at the end label is outside the protected range - end is exclusive`() {
    // JVMS 3.12: a handler covers [start, end). The end label itself is never a throw site, so the tightest
    // observable boundary is the instruction immediately after it. That is the single position an
    // off-by-one range check would wrongly swallow, running cleanup for a failure that belongs to the caller.
    val arr = IntArray(4)
    val boom = IllegalArgumentException("past the end")

    val thrown = assertThrows(IllegalArgumentException::class.java) {
      SyntheticBytecode.runMethod(
        maxStack = 3,
        maxLocals = 3,
        returnDesc = "I",
        paramDescs = listOf("[I", "Ljava/lang/Throwable;"),
        args = arrayOf(arr, boom),
      ) {
        val tryStart = label()
        val tryEnd = label()
        val handler = label()

        mark(tryStart)
        mark(0, USED)
        aload(1) // still inside the range; only the ATHROW is the throw site
        mark(tryEnd)
        athrow() // <- the very first instruction past the exclusive end

        mark(handler)
        astore(2)
        mark(0, HANDLER)
        iconst(0)
        ireturn()

        tryCatch(tryStart, tryEnd, handler, null)
      }
    }

    assertEquals("the protected range must not extend past its end label", 0, arr[HANDLER])
    assertSame(boom, thrown)
  }
}
