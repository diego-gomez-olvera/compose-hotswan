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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode

/**
 * **The keys that make a re-nesting edit land without tearing the app down.**
 *
 * An edit that wraps or unwraps composables already on screen cannot be patched into the running
 * slot table. Disposing every root composition makes the edit appear but loses the user's place:
 * Compose's `saveStateAndDisposeForHotReload` composes an empty body over every root, and the
 * navigation back stack lives in `rememberSaveable` underneath, so a reload two levels deep lands
 * back at the start destination.
 *
 * `invalidateGroupsWithKey` replaces one group's content and leaves the rest of the tree standing,
 * which is the narrow instrument this situation calls for, so the question becomes: can we name the
 * right keys from bytecode? These tests pin that extraction.
 */
class RestructuredGroupKeyTest {

  private fun method(build: InsnList.() -> Unit): MethodNode =
    MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "t", "()V", null, null).also {
      it.instructions = InsnList().apply(build)
    }

  private fun InsnList.composableLambdaCall(name: String = "composableLambdaInstance") {
    add(
      MethodInsnNode(
        Opcodes.INVOKESTATIC,
        "androidx/compose/runtime/internal/ComposableLambdaKt",
        name,
        "(IZLjava/lang/Object;)Landroidx/compose/runtime/internal/ComposableLambda;",
        false,
      ),
    )
  }

  @Test fun `the key of a composable lambda is read from the call that creates it`() {
    val m = method {
      add(LdcInsnNode(-1878788567))
      add(InsnNode(Opcodes.ICONST_1)) // the `tracked` flag: what marks the LDC as a key
      composableLambdaCall()
    }
    assertEquals(setOf(-1878788567), ClassTable.Companion.composableLambdaKeysOf(m))
  }

  @Test fun `an Int constant nearer the call than the key is not mistaken for one`() {
    // The decoy has to sit between the key and the call, because the scan walks backwards from the
    // call and stops at its first match; a decoy further away is never reached and would prove
    // nothing. The shape check ("LDC immediately followed by the `tracked` iconst_0/1") is what
    // makes the scan step over the decoy and keep going. Without it the extractor returns 42 and
    // HotSwan bashes a group key the edit never touched, disposing a live group at random.
    val m = method {
      add(LdcInsnNode(777))
      add(InsnNode(Opcodes.ICONST_0)) // the real key, in the generated shape
      add(LdcInsnNode(42)) // a dp / colour / array size sitting closer to the call
      add(InsnNode(Opcodes.POP))
      composableLambdaCall()
    }
    assertEquals(
      "the nearer constant is not in the generated shape, so it must be stepped over",
      setOf(777),
      ClassTable.Companion.composableLambdaKeysOf(m),
    )
  }

  @Test fun `a method with no composable lambda yields nothing`() {
    val m = method {
      add(LdcInsnNode(5))
      add(InsnNode(Opcodes.ICONST_1))
      add(InsnNode(Opcodes.POP2))
    }
    assertTrue(ClassTable.Companion.composableLambdaKeysOf(m).isEmpty())
  }

  @Test fun `every composable lambda in the method is collected, not just the first`() {
    // A file facade creates one per composable literal; the wrap can be in any of them.
    val m = method {
      add(LdcInsnNode(111))
      add(InsnNode(Opcodes.ICONST_1))
      composableLambdaCall()
      add(LdcInsnNode(222))
      add(InsnNode(Opcodes.ICONST_0))
      composableLambdaCall("composableLambda")
    }
    assertEquals(setOf(111, 222), ClassTable.Companion.composableLambdaKeysOf(m))
  }
}
