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

import com.skydoves.compose.hotswan.interpreter.runtime.testutil.SyntheticBytecode.runMethod
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Every `Char` argument to an interpreted method must bind as its real value, not NUL.
 *
 * `loadArgsIntoLocals` is the method-entry argument binder; it runs on every interpreted call. Descriptor `C`
 * shares the int-like arm with `B`/`S`/`I`/`Z`, but a boxed char is `java.lang.Character`, which (unlike
 * `Byte`/`Short`/`Integer`) does not extend `Number`. A binder that only handles `Number` and `Boolean` falls
 * through to its `?: 0` default, and every later `ILOAD` reads `'\u0000'`.
 *
 * Nothing throws: an interpreted `fun pad(c: Char)` or a `Char`-taking `@Composable` simply renders blank or
 * garbled. Both call directions go through the binder: the ART dispatch stub forwards its `arrayOf(c)` verbatim,
 * and an interpreted-to-interpreted call boxes a real `Char` in `popArgsBoxed` (`'C' -> frame.popInt().toChar()`).
 *
 * The return-side mirror (`pushReturnValue`) is covered by `OpcodeReturnTest`'s
 * `IRETURN with C (char) descriptor coerces`, which uses an empty parameter list and so never touches the
 * argument binder; this file covers `Char` arguments.
 */
class CharArgumentBindingTest {

  @Test fun `a Char argument arrives with its real code, not NUL`() {
    val result = runMethod(
      maxStack = 1,
      maxLocals = 1,
      returnDesc = "I",
      paramDescs = listOf("C"),
      args = arrayOf<Any?>('Z'),
    ) {
      iload(0)
      ireturn()
    }
    assertEquals("boxed java.lang.Character is not a Number — it needs its own probe", 90, result)
  }

  @Test fun `a Char argument round-trips through a C return descriptor`() {
    val result = runMethod(
      maxStack = 1,
      maxLocals = 1,
      returnDesc = "C",
      paramDescs = listOf("C"),
      args = arrayOf<Any?>('한'),
    ) {
      iload(0)
      ireturn()
    }
    assertEquals('한', result)
  }

  /** Non-ASCII / above-BMP-boundary values must survive too; the arm is a straight `.code`. */
  @Test fun `a high Char code is not truncated`() {
    val result = runMethod(
      maxStack = 1,
      maxLocals = 1,
      returnDesc = "I",
      paramDescs = listOf("C"),
      args = arrayOf<Any?>('￿'),
    ) {
      iload(0)
      ireturn()
    }
    assertEquals(0xFFFF, result)
  }

  /**
   * Slot alignment: a `Char` occupies exactly one local, so a following `Int` must land in slot 1.
   * A binder that dropped or double-counted the char slot would show up here and not above.
   */
  @Test fun `a Char mixed with other primitives keeps every slot aligned`() {
    val result = runMethod(
      maxStack = 2,
      maxLocals = 4,
      returnDesc = "I",
      paramDescs = listOf("C", "I", "Z", "C"),
      args = arrayOf<Any?>('A', 5, true, 'B'),
    ) {
      iload(0) // 'A' = 65
      iload(1) // 5
      iadd()
      iload(2) // true = 1
      iadd()
      iload(3) // 'B' = 66
      iadd()
      ireturn()
    }
    assertEquals(65 + 5 + 1 + 66, result)
  }

  /** The sibling descriptors must be untouched by the added probe. */
  @Test fun `Boolean and Int arguments still bind as before`() {
    assertEquals(
      1,
      runMethod(
        maxStack = 1,
        maxLocals = 1,
        returnDesc = "I",
        paramDescs = listOf("Z"),
        args = arrayOf<Any?>(true),
      ) {
        iload(0)
        ireturn()
      },
    )
    assertEquals(
      42,
      runMethod(
        maxStack = 1,
        maxLocals = 1,
        returnDesc = "I",
        paramDescs = listOf("I"),
        args = arrayOf<Any?>(42),
      ) {
        iload(0)
        ireturn()
      },
    )
    // A Byte is a Number and must keep taking the Number branch.
    assertEquals(
      7,
      runMethod(
        maxStack = 1,
        maxLocals = 1,
        returnDesc = "I",
        paramDescs = listOf("B"),
        args = arrayOf<Any?>(7.toByte()),
      ) {
        iload(0)
        ireturn()
      },
    )
  }
}
