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
import com.skydoves.compose.hotswan.interpreter.runtime.testutil.SyntheticBytecode.runMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.tree.MultiANewArrayInsnNode

/**
 * An interpreter bug is not the interpreted program's exception, so it must not land in the user's
 * catch table.
 *
 * The dispatch loop's `catch (host: Throwable)` sees ATHROWs, real ART exceptions and HotSwan's own
 * invariant failures alike. Handing an internal failure (`unsupported opcode`,
 * `interp <init>: … not in methodTable`, `… not yet implemented`) to `ExceptionTable.findHandler`
 * would match it against the interpreted method's handler table, and broadly:
 *
 *  - `catch (e: Exception)` and `catch (e: Throwable)` match via `Class.isInstance`;
 *  - `runCatching { }` compiles to catch-Throwable, so it matches;
 *  - `try/finally` and `use {}` compile to a null catch type, which `handlerMatches` accepts
 *    unconditionally, even for `Error`-typed failures.
 *
 * The user's catch block would then run against a frame the interpreter abandoned mid-method, a
 * silently wrong screen invisible to every health channel, because `ReloadCrashBackstop` and the
 * caught-live-edit-error probe only see throwables that escape composition.
 *
 * Internal failures are therefore typed ([InterpreterInternalError]) and refused in `findHandler`,
 * so they propagate to the reload backstop, which degrades them to a clean RestartRequired naming
 * the cause. The class still extends `IllegalStateException`, so everything outside that seam (log
 * lines, messages, host-side `catch (e: IllegalStateException)`) is unchanged.
 *
 * MULTIANEWARRAY is the trigger throughout: `step` routes it straight to `notImplemented`, which is
 * the cheapest deterministic interpreter-internal failure available from synthetic bytecode.
 */
class InterpreterInternalErrorContainmentTest {

  /** `try { <internal failure> } catch (T) { return -1 } ; return 1` */
  private fun methodCatching(catchType: String?): Any? {
    val built = SyntheticBytecode.method(maxStack = 3, maxLocals = 2, returnDesc = "I") {
      val start = label()
      val end = label()
      val handler = label()
      val done = label()
      tryCatch(start, end, handler, catchType)
      mark(start)
      iconst(1)
      iconst(1)
      raw(MultiANewArrayInsnNode("[[I", 2))
      pop()
      mark(end)
      iconst(1)
      goto(done)
      mark(handler)
      pop() // the pending throwable the handler is entered with
      iconst(-1)
      mark(done)
      ireturn()
    }
    return runMethod(built)
  }

  // ── the containment ─────────────────────────────────────────────────────────────────────────

  @Test fun `an interpreter-internal failure is not caught by the user's catch-Throwable`() {
    val e = assertThrows(InterpreterInternalError::class.java) {
      methodCatching("java/lang/Throwable")
    }
    assertTrue("the cause must stay legible: ${e.message}", e.message!!.contains("MULTIANEWARRAY"))
  }

  @Test fun `…nor by catch-Exception`() {
    assertThrows(InterpreterInternalError::class.java) { methodCatching("java/lang/Exception") }
  }

  /**
   * The worst of the three: a `finally` / `use {}` block compiles to a null catch type, which
   * `handlerMatches` accepts unconditionally, so without the refusal it would swallow even an
   * `Error`-typed `NotImplementedError`, the one shape a `catch (Exception)` would miss.
   */
  @Test fun `…nor by a finally (null catch type) handler`() {
    assertThrows(InterpreterInternalError::class.java) { methodCatching(null) }
  }

  @Test fun `…nor by catch-IllegalStateException, despite the shared supertype`() {
    assertThrows(InterpreterInternalError::class.java) {
      methodCatching("java/lang/IllegalStateException")
    }
  }

  /**
   * The type stays an `IllegalStateException` on purpose: the behaviour change is confined to the
   * catch-table seam, so every host-side `catch (e: IllegalStateException)` and every log line that
   * reads `e.message` keeps working.
   */
  @Test fun `it is still an IllegalStateException everywhere outside the catch table`() {
    val e = assertThrows(InterpreterInternalError::class.java) {
      methodCatching("java/lang/Throwable")
    }
    assertTrue(e is IllegalStateException)
  }

  // ── the control: genuine user exceptions are untouched ──────────────────────────────────────

  /**
   * Real user-program throwables raised on the same path (ATHROW, an `ArithmeticException` from
   * IDIV, an ART `InvocationTargetException` cause) are ordinary exceptions and must still be caught.
   * Excluding too much would break `try/catch` in every reloaded body.
   */
  @Test fun `a genuine user exception is still caught by the interpreted handler`() {
    val result = runMethod(
      maxStack = 3,
      maxLocals = 2,
      returnDesc = "I",
      build = {
        val start = label()
        val end = label()
        val handler = label()
        val done = label()
        tryCatch(start, end, handler, "java/lang/ArithmeticException")
        mark(start)
        iconst(1)
        iconst(0)
        idiv()
        pop()
        mark(end)
        iconst(1)
        goto(done)
        mark(handler)
        pop()
        iconst(-1)
        mark(done)
        ireturn()
      },
    )
    assertEquals("IDIV-by-zero is the PROGRAM's exception and must be catchable", -1, result)
  }

  @Test fun `an ATHROWn exception is still caught by a matching handler`() {
    val thrown = RuntimeException("user")
    val result = runMethod(
      maxStack = 2,
      maxLocals = 2,
      returnDesc = "I",
      paramDescs = listOf("Ljava/lang/RuntimeException;"),
      args = arrayOf<Any?>(thrown),
      build = {
        val start = label()
        val end = label()
        val handler = label()
        val done = label()
        tryCatch(start, end, handler, "java/lang/RuntimeException")
        mark(start)
        aload(0)
        athrow()
        mark(end)
        goto(done)
        mark(handler)
        pop()
        iconst(-1)
        ireturn()
        mark(done)
        iconst(1)
        ireturn()
      },
    )
    assertEquals(-1, result)
  }
}
