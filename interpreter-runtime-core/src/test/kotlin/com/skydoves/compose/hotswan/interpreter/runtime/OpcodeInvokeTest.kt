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
import com.skydoves.compose.hotswan.interpreter.runtime.testutil.SyntheticBytecode
import org.junit.Assert.assertEquals
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.MethodInsnNode

/**
 * INVOKE* opcode tests through a custom [ArtBridge].
 *
 * Verifies the dispatch boundary: the interpreter pops typed primitives + ref
 * receivers from the operand stack, passes them as `Array<Any?>` boxed args to
 * the bridge, and pushes the return value back. The bridge here is a
 * mini-router that handles a couple of synthetic `Math`-style targets without
 * needing real reflection.
 */
class OpcodeInvokeTest {

  /** Custom bridge that handles a fixed set of test targets in-process. */
  private class TestBridge : StubArtBridge() {
    override fun invoke(
      opcode: Int,
      ownerInternalName: String,
      name: String,
      descriptor: String,
      receiver: Any?,
      args: Array<Any?>,
    ): Any? = when ("$ownerInternalName.$name$descriptor") {
      "test/Math.add(II)I" -> (args[0] as Int) + (args[1] as Int)
      "test/Math.absLong(J)J" -> kotlin.math.abs(args[0] as Long)
      "test/Strings.concat(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;" ->
        "${args[0]}${args[1]}"
      "test/Identity.identity(Ljava/lang/Object;)Ljava/lang/Object;" -> args[0]
      else -> error("TestBridge: unexpected invoke op=$opcode $ownerInternalName.$name$descriptor")
    }
  }

  @Test fun `INVOKESTATIC int+int returning int`() {
    val (cls, m) = SyntheticBytecode.method(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(3)
      iconst(4)
      raw(MethodInsnNode(Opcodes.INVOKESTATIC, "test/Math", "add", "(II)I", false))
      ireturn()
    }
    val result = SyntheticBytecode.runMethod(cls to m, bridge = TestBridge())
    assertEquals(7, result)
  }

  @Test fun `INVOKESTATIC long absLong`() {
    val (cls, m) = SyntheticBytecode.method(maxStack = 2, maxLocals = 0, returnDesc = "J") {
      ldc(-42L)
      raw(MethodInsnNode(Opcodes.INVOKESTATIC, "test/Math", "absLong", "(J)J", false))
      lreturn()
    }
    val result = SyntheticBytecode.runMethod(cls to m, bridge = TestBridge())
    assertEquals(42L, result)
  }

  @Test fun `INVOKESTATIC string concat`() {
    val (cls, m) = SyntheticBytecode.method(
      maxStack = 2,
      maxLocals = 0,
      returnDesc = "Ljava/lang/String;",
    ) {
      ldc("hello, ")
      ldc("world")
      raw(
        MethodInsnNode(
          Opcodes.INVOKESTATIC,
          "test/Strings",
          "concat",
          "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
          false,
        ),
      )
      areturn()
    }
    val result = SyntheticBytecode.runMethod(cls to m, bridge = TestBridge())
    assertEquals("hello, world", result)
  }

  @Test fun `INVOKESTATIC returning Object identity`() {
    val sentinel = Any()
    val (cls, m) = SyntheticBytecode.method(
      maxStack = 1,
      maxLocals = 1,
      returnDesc = "Ljava/lang/Object;",
      paramDescs = listOf("Ljava/lang/Object;"),
    ) {
      aload(0)
      raw(
        MethodInsnNode(
          Opcodes.INVOKESTATIC,
          "test/Identity",
          "identity",
          "(Ljava/lang/Object;)Ljava/lang/Object;",
          false,
        ),
      )
      areturn()
    }
    val result = SyntheticBytecode.runMethod(cls to m, args = arrayOf(sentinel), bridge = TestBridge())
    assertEquals(sentinel, result)
  }
}
