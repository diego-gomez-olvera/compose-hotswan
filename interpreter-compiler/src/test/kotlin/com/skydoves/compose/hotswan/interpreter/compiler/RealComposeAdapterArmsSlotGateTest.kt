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
import org.jetbrains.org.objectweb.asm.ClassVisitor
import org.jetbrains.org.objectweb.asm.MethodVisitor
import org.jetbrains.org.objectweb.asm.Opcodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The generated adapter shell must arm the runtime slot-table gate.
 *
 * `HotSwanBlocks`'s gate (`SlotKeyDiffer` + `install`/`finishReloadGate`) is the only defence against an op
 * stream whose slot footprint disagrees with what Compose's slot table already holds, a divergence that does
 * not throw but silently returns the wrong remembered value at the point of use. The gate can only run if a
 * reloadable composable hands the runtime its live `CompositionData`, which the pass does by emitting
 * `HotSwanBlocks.recordComposition(FUN_KEY, $composer)`. Without it, `install` finds no handle, captures no
 * baseline, and arms nothing.
 *
 * This test pins the emission where a `:interpreter-compiler` change would break it, under the real Compose
 * lowering (see [RealComposeK2Compiler] for why a stub compile is not sufficient evidence in this module).
 * The behavioural half (the emitted call arms the gate and a corrupting reload is reverted) is covered on
 * Kotlin/Native by `interpreter-testbed`'s `CompilerArmedGateTest`, which fails when this emission is removed.
 *
 * Three properties, each a distinct way the emission could be present but useless:
 *  1. every adapted composable gets the call: a gate armed for some composables is a gate a reload can
 *     silently slip past;
 *  2. it carries the same funKey the shell's `blockFor`/`composableLambda` use, so the baseline is filed
 *     under the key a reload of that composable actually consults;
 *  3. it is emitted before the `composableLambda(...)` invoke, so the handle is recorded on the very
 *     composition whose shape the gate will read.
 */
class RealComposeAdapterArmsSlotGateTest {

  @get:Rule val tmp = TemporaryFolder()

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.remember
    import androidx.compose.runtime.mutableStateOf

    @Composable fun Alpha(name: String) {
      val n = remember { mutableStateOf(0) }
      n.value = name.length
    }

    @Composable fun Beta(count: Int) {
      val n = remember { mutableStateOf(count) }
      n.value = count
    }
  """

  @Test fun `every generated adapter shell records its composition for the slot-table gate`() {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("arms-gate"),
      moduleName = "armsgate",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to fixture),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      // The fixture inlines `remember` from the shipped Compose runtime (a JVM-11 artifact), so the compile
      // target must be raised or the inliner refuses (see `RealComposeK2Compiler.compile`'s `jvmTarget` doc).
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)

    // Anti-vacuity: if the pass adapted nothing, every assertion below would hold trivially.
    val adapted = r.pluginLog.count { "generated reloadable adapter for" in it }
    assertEquals("the REAL Compose lowering must adapt both composables", 2, adapted)

    val calls = adapterShellCalls(requireNotNull(r.bytesOf("demo/ScreenKt")) { "no demo/ScreenKt" })

    for (fn in listOf("Alpha", "Beta")) {
      val record = calls[fn].orEmpty().filter { it.name == RECORD }
      assertEquals(
        "`$fn`'s shell must contain exactly one `HotSwanBlocks.recordComposition` — without it the runtime " +
          "never receives this composable's CompositionData, so `install` captures no baseline and the " +
          "silent-corruption gate is never armed for it on device",
        1,
        record.size,
      )
      // The key the rest of the shell uses. `blockFor` is the shell's defining call, so its key is by
      // definition the one a reload of this composable is installed under.
      val blockForKey = calls[fn].orEmpty().single { it.name == BLOCK_FOR }.precedingIntConst
      assertEquals(
        "`$fn`'s recordComposition must bake the SAME funKey as its blockFor — a baseline filed under any " +
          "other key is one no reload of this composable ever compares against",
        blockForKey,
        record.single().precedingIntConst,
      )
      assertTrue(
        "`$fn` must record its composition BEFORE the `composableLambda(...)` invoke, so the handle is in " +
          "place for the very composition the gate reads",
        record.single().index < calls[fn].orEmpty().single { it.name == BLOCK_FOR }.index,
      )
    }
  }

  private data class ShellCall(val name: String, val precedingIntConst: Int?, val index: Int)

  /**
   * Every `HotSwanBlocks.*` invocation in each method of [classBytes], in emission order, each tagged with
   * the int pushed immediately before it, which for both `recordComposition(key, …)` and `blockFor(key, …)`
   * is the funKey (the object receiver is loaded first, then the key). Read from the real bytecode rather
   * than from IR, so it measures what actually shipped.
   */
  private fun adapterShellCalls(classBytes: ByteArray): Map<String, List<ShellCall>> {
    val out = LinkedHashMap<String, MutableList<ShellCall>>()
    ClassReader(classBytes).accept(
      object : ClassVisitor(Opcodes.ASM9) {
        override fun visitMethod(
          access: Int,
          name: String,
          descriptor: String,
          signature: String?,
          exceptions: Array<out String>?,
        ): MethodVisitor {
          val calls = out.getOrPut(name) { mutableListOf() }
          var lastInt: Int? = null
          var index = 0
          return object : MethodVisitor(Opcodes.ASM9) {
            override fun visitLdcInsn(value: Any?) {
              index++
              if (value is Int) lastInt = value
            }

            override fun visitIntInsn(opcode: Int, operand: Int) {
              index++
              if (opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH) lastInt = operand
            }

            override fun visitMethodInsn(
              opcode: Int,
              owner: String,
              mName: String,
              desc: String,
              isInterface: Boolean,
            ) {
              index++
              if (owner == HOTSWAN_BLOCKS_INTERNAL) calls += ShellCall(mName, lastInt, index)
            }
          }
        }
      },
      0, // full code: the emission is an instruction, not a signature
    )
    return out
  }

  private companion object {
    const val HOTSWAN_BLOCKS_INTERNAL = "com/skydoves/compose/hotswan/reload/HotSwanBlocks"
    const val RECORD = "recordComposition"
    const val BLOCK_FOR = "blockFor"
  }
}
