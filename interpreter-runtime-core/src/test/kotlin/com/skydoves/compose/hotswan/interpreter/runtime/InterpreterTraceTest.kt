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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.StringWriter

/**
 * Contract tests for [InterpreterTrace].
 *
 * Verifies:
 *   1. Disabled state emits nothing.
 *   2. Level 1 captures method entry/exit with deterministic value fingerprints.
 *   3. Level 3 adds per-step (pc, op) events.
 *   4. Two consecutive runs of the same scenario produce bit-identical trace
 *      output, which is what makes the trace usable as regression infrastructure.
 *   5. Float / Double / String / Object fingerprinting is deterministic (no
 *      `identityHashCode` leak; `-0f` vs `0f` distinguishable; long string is
 *      SHA-256 prefixed).
 *   6. Exception path is captured via `threw` field rather than `ret`.
 */
class InterpreterTraceTest {

  private val sw = StringWriter()

  @Before fun setUp() {
    InterpreterTrace.installWriter(sw)
    InterpreterTrace.disable() // each test enables explicitly
  }

  @After fun tearDown() {
    InterpreterTrace.disable()
    InterpreterTrace.installWriter(null)
  }

  // ─── Disabled state ────────────────────────────────────────────────────────

  @Test fun `disabled emits nothing even for full-fledged interpret`() {
    // enabled = false; sanity: no events should land in the writer.
    val result = SyntheticBytecode.runMethod(2, 0, "I") {
      iconst(2)
      iconst(3)
      iadd()
      ireturn()
    }
    assertEquals(5, result)
    assertEquals("", sw.toString())
  }

  // ─── Level 1: entry + exit ────────────────────────────────────────────────

  @Test fun `level 1 captures entry and exit events`() {
    InterpreterTrace.enable(1)
    val result = SyntheticBytecode.runMethod(2, 0, "I") {
      iconst(2)
      iconst(3)
      iadd()
      ireturn()
    }
    assertEquals(5, result)
    val lines = sw.toString().trim().lines()
    assertEquals("2 events expected (entry + exit), got: $lines", 2, lines.size)
    assertTrue("entry line should start with E, got: ${lines[0]}", lines[0].contains("\"t\":\"E\""))
    assertTrue("exit line should start with X, got: ${lines[1]}", lines[1].contains("\"t\":\"X\""))
    assertTrue("entry should record method name + desc, got: ${lines[0]}", lines[0].contains("\"m\":\"test()I\""))
    assertTrue("exit should record return value, got: ${lines[1]}", lines[1].contains("\"ret\":\"int:5\""))
  }

  @Test fun `level 1 does NOT emit step events`() {
    InterpreterTrace.enable(1)
    SyntheticBytecode.runMethod(2, 0, "I") {
      iconst(2)
      iconst(3)
      iadd()
      ireturn()
    }
    val out = sw.toString()
    assertFalse("level 1 should never emit step events; got: $out", out.contains("\"t\":\"S\""))
  }

  // ─── Level 3: step ────────────────────────────────────────────────────────

  @Test fun `level 3 captures step events for every opcode`() {
    InterpreterTrace.enable(3)
    SyntheticBytecode.runMethod(2, 0, "I") {
      iconst(2)
      iconst(3)
      iadd()
      ireturn()
    }
    val lines = sw.toString().trim().lines()
    // 4 opcodes (iconst(2), iconst(3), iadd, ireturn) = 4 step events, plus
    // entry + exit. Total = 6.
    assertEquals("expected 6 events, got: $lines", 6, lines.size)
    val stepLines = lines.filter { it.contains("\"t\":\"S\"") }
    assertEquals("4 step events expected, got: $stepLines", 4, stepLines.size)
    // PC must increase monotonically across the 4 step events.
    val pcs = stepLines.map { Regex(""""pc":(\d+)""").find(it)!!.groupValues[1].toInt() }
    assertEquals(listOf(0, 1, 2, 3), pcs)
  }

  // ─── Determinism ───────────────────────────────────────────────────────────

  @Test fun `two consecutive runs produce bit-identical trace`() {
    InterpreterTrace.enable(3)
    SyntheticBytecode.runMethod(2, 0, "I") {
      iconst(2)
      iconst(3)
      iadd()
      ireturn()
    }
    val firstRun = sw.toString()

    // Fresh writer + reset; same scenario.
    val sw2 = StringWriter()
    InterpreterTrace.installWriter(sw2)
    InterpreterTrace.enable(3)
    SyntheticBytecode.runMethod(2, 0, "I") {
      iconst(2)
      iconst(3)
      iadd()
      ireturn()
    }
    val secondRun = sw2.toString()

    assertEquals("two runs must produce identical traces", firstRun, secondRun)
  }

  @Test fun `object refs use deterministic ids, not identityHashCode`() {
    InterpreterTrace.enable(1)
    val anyObj = Any()
    SyntheticBytecode.runMethod(
      maxStack = 1,
      maxLocals = 1,
      returnDesc = "Ljava/lang/Object;",
      paramDescs = listOf("Ljava/lang/Object;"),
      args = arrayOf(anyObj),
    ) {
      aload(0)
      areturn()
    }
    val out = sw.toString()
    assertTrue("ref fingerprint should be ref:java.lang.Object#0; got: $out", out.contains("\"ref:java.lang.Object#0\""))
    // No hex digits resembling identityHashCode (would be 8 hex chars).
    assertFalse("should not leak identityHashCode in fingerprint: $out", Regex("""ref:java\.lang\.Object#[0-9a-f]{8}""").containsMatchIn(out))
  }

  @Test fun `negative zero float distinguishable from positive zero`() {
    InterpreterTrace.enable(1)
    val resultPositive = SyntheticBytecode.runMethod(1, 0, "F") {
      fconst(0f)
      freturn()
    }
    val tracePositive = sw.toString()

    val sw2 = StringWriter()
    InterpreterTrace.installWriter(sw2)
    InterpreterTrace.enable(1)
    val resultNegative = SyntheticBytecode.runMethod(1, 0, "F") {
      fconst(0f)
      fneg()
      freturn()
    }
    val traceNegative = sw2.toString()

    // resultPositive is Float 0f (rawBits 0); resultNegative is -0f (rawBits 0x80000000).
    // Cannot use assertEquals(0f, x): JUnit's Float overload uses rawBits-aware
    // Float.equals (so -0f != 0f); use Float primitive == via cast.
    assertTrue("positive 0f", (resultPositive as Float) == 0f)
    assertTrue("negative 0f also numerically zero (via IEEE-754 ==)", (resultNegative as Float) == 0f)
    assertFalse(
      "0f and -0f must produce DIFFERENT trace strings; both: $tracePositive vs $traceNegative",
      tracePositive == traceNegative,
    )
    assertTrue("positive 0f rawBits is 0x0; got: $tracePositive", tracePositive.contains("\"float:0x0\""))
    assertTrue("negative 0f rawBits is 0x80000000; got: $traceNegative", traceNegative.contains("\"float:0x80000000\""))
  }

  // ─── Exception path ────────────────────────────────────────────────────────

  @Test fun `exception exit uses threw field instead of ret`() {
    InterpreterTrace.enable(1)
    val ex = runCatching {
      SyntheticBytecode.runMethod(2, 0, "I") {
        iconst(1)
        iconst(0)
        idiv()
        ireturn()
      }
    }.exceptionOrNull()
    assertTrue("expected ArithmeticException, got $ex", ex is ArithmeticException)
    val out = sw.toString()
    assertTrue(
      "exit should include threw=ArithmeticException, got: $out",
      out.contains("\"threw\":\"java.lang.ArithmeticException\""),
    )
    assertFalse("exit should NOT include ret on throw path, got: $out", out.contains("\"ret\":"))
  }

  // ─── String fingerprint ────────────────────────────────────────────────────

  @Test fun `string args are sha256-prefixed`() {
    InterpreterTrace.enable(1)
    SyntheticBytecode.runMethod(
      maxStack = 1,
      maxLocals = 1,
      returnDesc = "Ljava/lang/String;",
      paramDescs = listOf("Ljava/lang/String;"),
      args = arrayOf("hello, world"),
    ) {
      aload(0)
      areturn()
    }
    val out = sw.toString()
    assertTrue("entry should carry str fingerprint, got: $out", Regex(""""str:[0-9a-f]{12}"""").containsMatchIn(out))
    assertFalse("must not leak raw string content: $out", out.contains("hello, world"))
  }

  // ─── Reset clears object-id map ───────────────────────────────────────────

  @Test fun `reset() restarts object id allocation from 0`() {
    InterpreterTrace.enable(1)
    val obj1 = Any()
    SyntheticBytecode.runMethod(
      maxStack = 1,
      maxLocals = 1,
      returnDesc = "Ljava/lang/Object;",
      paramDescs = listOf("Ljava/lang/Object;"),
      args = arrayOf(obj1),
    ) {
      aload(0)
      areturn()
    }
    val outBefore = sw.toString()
    assertTrue(outBefore.contains("ref:java.lang.Object#0"))

    val sw2 = StringWriter()
    InterpreterTrace.installWriter(sw2) // resets internally
    InterpreterTrace.enable(1)
    val obj2 = Any()
    SyntheticBytecode.runMethod(
      maxStack = 1,
      maxLocals = 1,
      returnDesc = "Ljava/lang/Object;",
      paramDescs = listOf("Ljava/lang/Object;"),
      args = arrayOf(obj2),
    ) {
      aload(0)
      areturn()
    }
    val outAfter = sw2.toString()
    assertTrue("new run after reset should start at #0 again, got: $outAfter", outAfter.contains("ref:java.lang.Object#0"))
  }
}
