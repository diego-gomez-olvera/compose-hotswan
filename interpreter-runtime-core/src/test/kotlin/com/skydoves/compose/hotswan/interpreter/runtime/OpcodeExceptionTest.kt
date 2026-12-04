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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exception handling opcode tests.
 *
 * Covers ATHROW + the try/catch table walk in [ExceptionTable.findHandler]. Tests
 * three regimes per JVMS 2.10:
 *   1. ATHROW within try-range, handler matches exception type: caught, handler
 *      pushes exception on operand stack, resumes at handler PC.
 *   2. ATHROW within try-range, handler type mismatch: propagates up out of method.
 *   3. ATHROW with catch-all `null` type: catches everything (Kotlin's `try-finally`
 *      compiles to a `null`-type entry in tryCatchBlocks).
 *
 * The exception objects themselves are ART-resident `RuntimeException` etc.; the
 * stub bridge doesn't ATHROW. For test simplicity, these tests use pre-allocated
 * exceptions passed in as arguments (so no INVOKE* needed for construction).
 */
class OpcodeExceptionTest {

  /** Allocates a RuntimeException and threads it through ATHROW. */
  @Test fun `ATHROW with no try-catch propagates exception out of interpret`() {
    val testException = RuntimeException("boom")
    val ex = runCatching {
      SyntheticBytecode.runMethod(
        maxStack = 1,
        maxLocals = 1,
        returnDesc = "V",
        paramDescs = listOf("Ljava/lang/RuntimeException;"),
        args = arrayOf(testException),
      ) {
        aload(0)
        athrow()
      }
    }.exceptionOrNull()
    // ATHROW host exceptions propagate as the host exception (not wrapped in InterpreterReturnSignal). Verify same
    // instance.
    assertTrue("expected propagation of $testException, got $ex", ex === testException)
  }

  @Test fun `ATHROW caught by exact-match handler resumes at handler PC`() {
    val testException = RuntimeException("caught")
    val result = SyntheticBytecode.runMethod(
      maxStack = 1,
      maxLocals = 2,
      returnDesc = "I",
      paramDescs = listOf("Ljava/lang/RuntimeException;"),
      args = arrayOf(testException),
    ) {
      val tryStart = label()
      val tryEnd = label()
      val handler = label()
      val end = label()

      mark(tryStart)
      aload(0)
      athrow()
      mark(tryEnd)
      goto(end) // unreachable; for the verifier

      mark(handler)
      // Handler pushes the caught exception onto the stack; pop it then return 7.
      pop()
      iconst(7)
      ireturn()

      mark(end)
      iconst(99)
      ireturn()

      tryCatch(tryStart, tryEnd, handler, "java/lang/RuntimeException")
    }
    assertEquals(7, result)
  }

  @Test fun `ATHROW not caught when handler type mismatches`() {
    // Throws RuntimeException but handler catches only IllegalArgumentException.
    val testException = RuntimeException("not-caught")
    val ex = runCatching {
      SyntheticBytecode.runMethod(
        maxStack = 1,
        maxLocals = 1,
        returnDesc = "V",
        paramDescs = listOf("Ljava/lang/RuntimeException;"),
        args = arrayOf(testException),
      ) {
        val tryStart = label()
        val tryEnd = label()
        val handler = label()

        mark(tryStart)
        aload(0)
        athrow()
        mark(tryEnd)
        vreturn()

        mark(handler)
        pop()
        vreturn()

        // Handler only catches IllegalArgumentException, which won't match RuntimeException
        // (RuntimeException is the supertype of IllegalArgumentException, not a subtype).
        tryCatch(tryStart, tryEnd, handler, "java/lang/IllegalArgumentException")
      }
    }.exceptionOrNull()
    assertTrue("expected propagation, got $ex", ex === testException)
  }

  @Test fun `ATHROW caught by catch-all (null type) handler`() {
    val testException = IllegalArgumentException("any")
    val result = SyntheticBytecode.runMethod(
      maxStack = 1,
      maxLocals = 1,
      returnDesc = "I",
      paramDescs = listOf("Ljava/lang/Throwable;"),
      args = arrayOf(testException),
    ) {
      val tryStart = label()
      val tryEnd = label()
      val handler = label()

      mark(tryStart)
      aload(0)
      athrow()
      mark(tryEnd)
      iconst(99)
      ireturn()

      mark(handler)
      pop()
      iconst(42)
      ireturn()

      // null catchInternalName = catch-all (Kotlin's try-finally / Java's catch (Throwable t))
      tryCatch(tryStart, tryEnd, handler, null)
    }
    assertEquals(42, result)
  }

  @Test fun `ATHROW caught by supertype handler (RuntimeException catches NPE)`() {
    val testException = NullPointerException("npe")
    val result = SyntheticBytecode.runMethod(
      maxStack = 1,
      maxLocals = 1,
      returnDesc = "I",
      paramDescs = listOf("Ljava/lang/Throwable;"),
      args = arrayOf(testException),
    ) {
      val tryStart = label()
      val tryEnd = label()
      val handler = label()

      mark(tryStart)
      aload(0)
      athrow()
      mark(tryEnd)
      iconst(99)
      ireturn()

      mark(handler)
      pop()
      iconst(13)
      ireturn()

      // RuntimeException is a supertype of NullPointerException, so the handler matches.
      tryCatch(tryStart, tryEnd, handler, "java/lang/RuntimeException")
    }
    assertEquals(13, result)
  }

  @Test fun `ATHROW outside try-range propagates even if handler exists for some other range`() {
    val testException = RuntimeException("outside")
    val ex = runCatching {
      SyntheticBytecode.runMethod(
        maxStack = 1,
        maxLocals = 1,
        returnDesc = "V",
        paramDescs = listOf("Ljava/lang/RuntimeException;"),
        args = arrayOf(testException),
      ) {
        val tryStart = label()
        val tryEnd = label()
        val handler = label()

        // The ATHROW is outside the protected try-range, so the handler shouldn't catch.
        aload(0)
        athrow()

        mark(tryStart)
        mark(tryEnd)
        vreturn()

        mark(handler)
        pop()
        vreturn()

        tryCatch(tryStart, tryEnd, handler, "java/lang/RuntimeException")
      }
    }.exceptionOrNull()
    assertTrue("expected propagation, got $ex", ex === testException)
  }

  @Test fun `host-thrown exception (IDIV by zero) caught by ArithmeticException handler`() {
    // IDIV throws ArithmeticException; verify it routes through findHandler.
    val result = SyntheticBytecode.runMethod(2, 1, "I") {
      val tryStart = label()
      val tryEnd = label()
      val handler = label()

      mark(tryStart)
      iconst(7)
      iconst(0)
      idiv()
      mark(tryEnd)
      ireturn()

      mark(handler)
      pop() // discard the exception
      iconst(-1)
      ireturn()

      tryCatch(tryStart, tryEnd, handler, "java/lang/ArithmeticException")
    }
    assertEquals(-1, result)
  }
}
