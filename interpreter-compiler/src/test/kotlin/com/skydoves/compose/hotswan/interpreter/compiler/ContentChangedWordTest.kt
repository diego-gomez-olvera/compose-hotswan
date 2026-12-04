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
package com.skydoves.compose.hotswan.interpreter.compiler

import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.tree.AbstractInsnNode
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.InsnNode
import org.jetbrains.org.objectweb.asm.tree.IntInsnNode
import org.jetbrains.org.objectweb.asm.tree.LdcInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The `$changed` word the generated EXIT invoker forwards to its callee.
 *
 * The invoker is the one call site in the product that source cannot write (a lowered `@Composable` call made
 * from a non-`@Composable` function), so every word it passes is a literal this pass bakes in, and the runtime
 * has no way to supply one later (the invoker's own `changed` parameter is unused on both the registrar and the
 * bridge path). That makes the baked word a contract, and this test pins it.
 *
 * ### The contract, and why it is not "just pass 0"
 * A value argument's slot stays 0 ("parameters unknown"): the callee then compares it against the slot-stored
 * value itself, which is what a compiled caller makes it do for an ordinary non-static argument, so a leaf
 * EXIT's callee is slot-for-slot identical to the compiled one.
 *
 * A content argument's slot is the exception. The Compose compiler memoizes a `@Composable` lambda argument and
 * therefore supplies non-zero bits for it, which makes the callee's `else if ($changed and <slot mask> == 0)`
 * guard read false so it never runs `changedInstance(content)`. With 0 the callee does run it, and that call
 * writes one extra slot into the callee's own group (`[RecomposeScopeImpl, Any]` compiled vs
 * `[RecomposeScopeImpl, <content lambda>, Any]` interpreted). The extra slot lands before the callee's own
 * `remember`, so the first compiled-to-interpreted reload of a call site silently re-initialises it. Nothing on
 * our side can account for it afterwards: the callee writes it into its own group, after our call has returned.
 * The only place the divergence can be closed is here.
 *
 * The word is `ParamState.Different` (`0b010`) at the content parameter's slot (`bits shl (slot * 3 + 1)`, 10
 * slots per Int word), because the interpreter builds a fresh content lambda on every run, so `Different` is
 * what `changedInstance` would have computed anyway. Deliberately not `Static` (`0b011`), which a compiled
 * caller may pass: `Static` additionally lets the callee skip its body and re-enter the lambda through its
 * `ComposableLambdaImpl` restart scope, and the interpreter's raw content lambda has no such scope.
 *
 * Read straight out of the emitted bytecode: the constant pushed immediately before the `INVOKESTATIC` to each
 * callee is the `$changed` word (it is the callee's last parameter in every fixture here; none carries a
 * `$default`). Every value-only shape asserting 0 is the anti-over-reach control: this must be surgical to the
 * memoized parameter, and byte-identical everywhere else.
 */
class ContentChangedWordTest {

  @get:Rule val tmp = TemporaryFolder()

  private val runtimeSources = mapOf(
    "Runtime.kt" to """
      package com.skydoves.compose.hotswan.reload
      annotation class ComposableThunk
      annotation class HotSwanExitRegistrarFn
      object HotSwanDefaultOmitted
    """,
    "Composer.kt" to """
      package androidx.compose.runtime
      interface Composer
      annotation class Composable
    """,
    "Registry.kt" to """
      package com.skydoves.compose.hotswan.reload
      import androidx.compose.runtime.Composer
      object HotSwanExitRegistry {
        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Unit) {}
        fun registerContent(id: Int, invoker: (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit) {}
        fun registerScopedContent(id: Int, invoker: (Array<Any?>, (Any?, Composer, Int) -> Unit, Composer, Int) -> Unit) {}
        fun registerMultiContent(id: Int, invoker: (Array<Any?>, Array<Any?>, Composer, Int) -> Unit) {}
      }
    """,
  )

  /**
   * Hand-lowered EXIT targets, one per `$changed`-word shape. No `$default` anywhere, so `$changed` (and,
   * for [Wide], `$changed1`) are the trailing arguments of every synthesized call.
   */
  private val exitSources = mapOf(
    "Exits.kt" to """
      package demo
      import androidx.compose.runtime.Composer
      import com.skydoves.compose.hotswan.reload.ComposableThunk

      @ComposableThunk
      fun Leaf(text: String, `${'$'}composer`: Composer, `${'$'}changed`: Int) {}

      @ComposableThunk
      fun Card(content: (Composer, Int) -> Unit, `${'$'}composer`: Composer, `${'$'}changed`: Int) {}

      @ComposableThunk
      fun Titled(title: String, content: (Composer, Int) -> Unit, `${'$'}composer`: Composer, `${'$'}changed`: Int) {}

      @ComposableThunk
      fun Scoped(content: (Any?, Composer, Int) -> Unit, `${'$'}composer`: Composer, `${'$'}changed`: Int) {}

      @ComposableThunk
      fun TwoSlots(a: (Composer, Int) -> Unit, b: (Composer, Int) -> Unit, `${'$'}composer`: Composer, `${'$'}changed`: Int) {}

      @ComposableThunk
      fun Wide(
        p0: String, p1: String, p2: String, p3: String, p4: String,
        p5: String, p6: String, p7: String, p8: String, p9: String,
        content: (Composer, Int) -> Unit,
        `${'$'}composer`: Composer, `${'$'}changed`: Int, `${'$'}changed1`: Int,
      ) {}
    """,
  )

  /** `ParamState.Different` at source slot [slot]: `0b010 shl (slot % 10 * 3 + 1)`. */
  private fun differentAt(slot: Int): Int = 0b010 shl ((slot % 10) * 3 + 1)

  private fun compile(): K2PluginCompiler.Result =
    K2PluginCompiler.compile(
      workDir = tmp.newFolder("changed-word"),
      moduleName = "changed-word-ui",
      sources = runtimeSources + exitSources,
      pluginOptions = listOf("injectReloadAdapter=true"),
    )

  /**
   * The trailing [wordCount] int constants pushed for the synthesized call to `demo.<callee>`, in bytecode
   * (i.e. parameter) order. Fails loudly rather than returning a default: a callee that was never registered,
   * or whose word stopped being a constant, must not read as a passing 0.
   */
  private fun changedWordsFor(r: K2PluginCompiler.Result, callee: String, wordCount: Int = 1): List<Int> {
    val calls = ArrayList<Pair<String, List<Int>>>()
    for (internalName in r.emittedClassInternalNames()) {
      val bytes = r.bytesOf(internalName) ?: continue
      val node = ClassNode().also { ClassReader(bytes).accept(it, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES) }
      for (m in node.methods) {
        for (insn in m.instructions) {
          if (insn !is MethodInsnNode) continue
          if (insn.opcode != Opcodes.INVOKESTATIC || insn.name != callee || insn.owner != "demo/ExitsKt") continue
          val words = ArrayList<Int>()
          var cursor: AbstractInsnNode? = insn.previous
          repeat(wordCount) {
            while (cursor != null && cursor!!.opcode < 0) cursor = cursor!!.previous // labels/line numbers
            val value = intConstantOf(cursor)
              ?: error("`$callee`'s trailing arg #${words.size} is not a constant push in ${node.name}.${m.name}")
            words.add(0, value)
            cursor = cursor!!.previous
          }
          calls.add(node.name + "." + m.name to words)
        }
      }
    }
    check(calls.isNotEmpty()) { "no synthesized call to `demo.$callee` was emitted — the fixture is not registered" }
    val distinct = calls.map { it.second }.distinct()
    check(distinct.size == 1) { "`demo.$callee` is called with differing `\$changed` words: $calls" }
    return distinct.single()
  }

  private fun intConstantOf(insn: AbstractInsnNode?): Int? = when {
    insn is InsnNode && insn.opcode in Opcodes.ICONST_M1..Opcodes.ICONST_5 -> insn.opcode - Opcodes.ICONST_0
    insn is IntInsnNode && (insn.opcode == Opcodes.BIPUSH || insn.opcode == Opcodes.SIPUSH) -> insn.operand
    insn is LdcInsnNode -> insn.cst as? Int
    else -> null
  }

  @Test fun `a value-only callee still gets the literal 0, unchanged`() {
    val r = compile()
    assertEquals("compile must succeed: ${r.errors}", true, r.exitOk)
    // The control: a compiled caller also passes 0 for an ordinary non-static argument, and a leaf EXIT's callee
    // is already slot-for-slot identical to the compiled one.
    assertEquals(
      "a leaf EXIT's `\$changed` must stay 0 — `Uncertain`, so the callee slot-compares the arg itself",
      listOf(0),
      changedWordsFor(r, "Leaf"),
    )
  }

  @Test fun `a plain content callee gets ParamState_Different at the content slot`() {
    val r = compile()
    assertEquals("compile must succeed: ${r.errors}", true, r.exitOk)
    // op-6: `content` is source slot 0, so 0b010 shl 1 = 4. Non-zero makes the callee's
    // `else if ($changed and 0b1110 == 0)` guard read false, so `changedInstance(content)` (and the extra own
    // slot it writes) never happens.
    assertEquals(
      "the memoized content param must carry `Different`, not 0 — that is what this marking exists for",
      listOf(differentAt(0)),
      changedWordsFor(r, "Card"),
    )
    assertEquals("sanity: `Different` at slot 0 is 4", 4, differentAt(0))
  }

  @Test fun `the bits land at the content param's own slot, not slot 0`() {
    val r = compile()
    assertEquals("compile must succeed: ${r.errors}", true, r.exitOk)
    // `Titled(title, content)`: the value slot 0 must stay `Uncertain` (its `changed()` call is faithful and is
    // what a compiled caller provokes too); only slot 1 carries `Different`. A word of 4 here would be both a
    // wrong claim about `title` and a missing one about `content`.
    assertEquals(
      "`Different` must sit at the content param's SOURCE slot (1), leaving the value slot 0 at `Uncertain`",
      listOf(differentAt(1)),
      changedWordsFor(r, "Titled"),
    )
    assertEquals("sanity: `Different` at slot 1 is 32", 32, differentAt(1))
  }

  @Test fun `a scoped content callee gets the same word - the compiler memoizes it identically`() {
    val r = compile()
    assertEquals("compile must succeed: ${r.errors}", true, r.exitOk)
    // op-18 (`Function3`, the `Box/Column { ... }` receiver shape) is memoized by the Compose compiler exactly as
    // the unscoped one is, so it pays (and must be spared) the identical extra slot.
    assertEquals(
      "a SCOPED content param is memoized identically and must carry the same `Different` bits",
      listOf(differentAt(0)),
      changedWordsFor(r, "Scoped"),
    )
  }

  @Test fun `every content slot of a multi-content callee is marked`() {
    val r = compile()
    assertEquals("compile must succeed: ${r.errors}", true, r.exitOk)
    // op-37: each content slot costs its own extra callee slot, so each needs its own bits: 4 or 32 = 36.
    assertEquals(
      "op-37 must mark EVERY content slot, not just the first",
      listOf(differentAt(0) or differentAt(1)),
      changedWordsFor(r, "TwoSlots"),
    )
    assertEquals("sanity: slots 0 and 1 together are 36", 36, differentAt(0) or differentAt(1))
  }

  @Test fun `a content slot past the first word lands in changed1, not changed`() {
    val r = compile()
    assertEquals("compile must succeed: ${r.errors}", true, r.exitOk)
    // Compose packs 10 slots per word. `Wide`'s content is source slot 10, so it belongs to `$changed1` at slot
    // 10 % 10 = 0, and `$changed` must stay 0. Getting the word split wrong would claim `Different` about `p0`
    // instead, a false statement about a value argument.
    assertEquals(
      "slot 10 belongs to `\$changed1` at position 0; `\$changed` (slots 0-9, all values) stays `Uncertain`",
      listOf(0, differentAt(10)),
      changedWordsFor(r, "Wide", wordCount = 2),
    )
    assertEquals("sanity: slot 10 wraps to position 0 of the second word", 4, differentAt(10))
  }
}
