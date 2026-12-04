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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The Static claim on a `@Composable` lambda's invocation. The injector rewrites the `$changed` masks a swapped body
 * passes to composable calls; a lambda parameter invoked with a constant (`slot(24)`) passes its mask to
 * `FunctionN.invoke`, whose parameters are `p…`, not `$changed…`, so that rewrite does not reach it. A lambda body is
 * never adapted and keeps its skip check, and the instance is the same one the old body invoked, so a Static claim
 * would tell it the new argument cannot have changed.
 *
 * The lambda is created by a caller the delta does not touch, as a screen passes content to a component.
 */
class RealComposeStaticLambdaArgumentTest {
  private companion object {
    /** The injector's kill switch for the rewrite (a private constant there, mirrored here). */
    const val UNSTATIC_PROPERTY = "hotswan.test.unstaticChanged"
  }

  @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

  // A composable lambda's key token is its lowered type: `@Composable (Int) -> Unit` is `Function3<Int, Composer, Int, Unit>`.
  private val slotAContract = "demo.SlotA(kotlin.Int,kotlin.Function3)"
  private val slotBContract = "demo.SlotB(kotlin.Int,kotlin.Function3)"

  private val app = """
    package demo

    import androidx.compose.runtime.AbstractApplier
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composition
    import androidx.compose.runtime.ControlledComposition
    import androidx.compose.runtime.Recomposer
    import androidx.compose.runtime.snapshots.ObserverHandle
    import androidx.compose.runtime.snapshots.Snapshot
    import com.skydoves.compose.hotswan.reload.HotSwanBlocks
    import kotlin.coroutines.EmptyCoroutineContext

    object AppSink { @JvmField var slot: String = "" }

    // The edited composable before and after a save: only the constant it invokes its slot with moved.
    @Composable fun SlotA(seed: Int, slot: @Composable (Int) -> Unit) {
      slot(36)
    }

    @Composable fun SlotB(seed: Int, slot: @Composable (Int) -> Unit) {
      slot(24)
    }

    // The lambda is created here, and nothing here is swapped.
    @Composable fun Caller(seed: Int) {
      SlotA(seed) { size -> AppSink.slot = "slot:" + size }
    }

    private class UnitApplier : AbstractApplier<Unit>(Unit) {
      override fun insertBottomUp(index: Int, instance: Unit) {}
      override fun insertTopDown(index: Int, instance: Unit) {}
      override fun move(from: Int, to: Int, count: Int) {}
      override fun remove(index: Int, count: Int) {}
      override fun onClear() {}
    }

    object Harness {
      private var composition: ControlledComposition? = null
      private var handle: ObserverHandle? = null
      private val pending = LinkedHashSet<Any>()

      fun start() {
        val c = Composition(UnitApplier(), Recomposer(EmptyCoroutineContext)) as ControlledComposition
        composition = c
        handle = Snapshot.registerApplyObserver { changed, _ -> pending.addAll(changed) }
        c.setContent { Caller(3) }
      }

      /** A delta arriving: the block installed at [from] is published at [to], then the tree settles. */
      fun crossInstall(from: Int, to: Int) {
        val block = HotSwanBlocks.installed[from] ?: error("nothing installed at " + from)
        HotSwanBlocks.installBlock(to, block)
        repeat(3) { pump() }
      }

      fun frame(): String = AppSink.slot

      private fun pump() {
        Snapshot.sendApplyNotifications()
        val c = composition ?: return
        if (pending.isNotEmpty()) {
          val changed = LinkedHashSet(pending)
          pending.clear()
          c.recordModificationsOf(changed)
        }
        if (c.recompose()) c.applyChanges()
      }

      fun dispose() {
        handle?.dispose(); handle = null
        composition?.dispose(); composition = null
      }
    }
  """

  private var appSeq = 0

  /** Compiles the app in this JVM, so the injector's kill switch applies for exactly its duration. */
  private fun compileApp(unstatic: Boolean): RealComposeK2Compiler.Result {
    val prior = System.getProperty(UNSTATIC_PROPERTY)
    if (!unstatic) System.setProperty(UNSTATIC_PROPERTY, "false")
    try {
      return RealComposeK2Compiler.compile(
        workDir = tmp.newFolder("staticlambda-app-" + (appSeq++)),
        moduleName = "staticlambdaapp",
        sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to app),
        hotswanPluginOptions = listOf(
          "reloadAdapterBlanket=true",
          "deltaInstallDecls=$slotBContract",
          "promoteFileLocalRefs=true",
        ),
        jvmTarget = "11",
      ).also { assertEquals("the app must compile: ${it.errors}", emptyList<String>(), it.errors) }
    } finally {
      if (prior == null) System.clearProperty(UNSTATIC_PROPERTY) else System.setProperty(UNSTATIC_PROPERTY, prior)
    }
  }

  private class Run(val loader: ClassLoader) {
    val harness: Class<*> = loader.loadClass("demo.Harness")
    val instance: Any = harness.getField("INSTANCE").get(null)
    fun start() = harness.getMethod("start").invoke(instance)
    fun frame(): String = harness.getMethod("frame").invoke(instance) as String
    fun crossInstall(from: String, to: String) {
      harness.getMethod("crossInstall", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        .invoke(instance, from.hashCode(), to.hashCode())
    }
    fun dispose() = harness.getMethod("dispose").invoke(instance)
  }

  private fun run(unstatic: Boolean): Run {
    val r = compileApp(unstatic)
    val loader = RealComposeK2Compiler.classLoaderFor(r)
    assertEquals("arrange: the entry must install SlotB's body", 1, invokeEntry(r, loader))
    return Run(loader).also {
      it.start()
      assertEquals("arrange: the compiled body invokes the slot", "slot:36", it.frame())
    }
  }

  @Test fun `a changed constant reaches a composable LAMBDA the swapped body invokes`() {
    val run = run(unstatic = true)
    run.crossInstall(slotBContract, slotAContract)
    assertEquals("the lambda must run with the new body's argument", "slot:24", run.frame())
    run.dispose()
  }

  @Test fun `OFF ARM - without the rewrite the lambda keeps the old constant`() {
    // The positive control: the harness must be able to see the defect, or the test above proves nothing.
    val run = run(unstatic = false)
    run.crossInstall(slotBContract, slotAContract)
    assertEquals("the lambda trusted the Static claim and skipped", "slot:36", run.frame())
    run.dispose()
  }

  /**
   * The uninstall path runs the compiled baseline again, so it must not claim Static either; this harness cannot
   * drive an uninstall, so the baseline is pinned where it is decided: the mask each slot invocation is passed.
   */
  @Test fun `the compiled baseline invokes the lambda with no Static claim`() {
    val fixed = invokeMasks(compileApp(unstatic = true))
    val unfixed = invokeMasks(compileApp(unstatic = false))
    assertTrue("the slot invocations must be found in both arms: $fixed / $unfixed", fixed.isNotEmpty() && unfixed.isNotEmpty())
    // Slot 0's state bits are bits 1 and 2: `0b11` Static, `0b00` Uncertain.
    assertTrue("PREMISE: Compose writes Static for the constant: $unfixed", unfixed.all { it == 0b110 })
    assertTrue("the rewrite makes it Uncertain: $fixed", fixed.all { it == 0 })
  }

  /** The int pushed right before each `Function3.invoke` in the app's facade: the mask a slot invocation passes. */
  private fun invokeMasks(r: RealComposeK2Compiler.Result): List<Int> {
    val out = ArrayList<Int>()
    for (name in r.emittedClassInternalNames().filter { it.startsWith("demo/ScreenKt") }) {
      val node = ClassNode()
      ClassReader(requireNotNull(r.bytesOf(name))).accept(node, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
      for (m in node.methods) {
        val insns = m.instructions.toArray()
        for (i in insns.indices) {
          val call = insns[i] as? MethodInsnNode ?: continue
          if (call.owner != "kotlin/jvm/functions/Function3" || call.name != "invoke" || i == 0) continue
          intPushedBy(unboxed(insns, i - 1))?.let { out += it }
        }
      }
    }
    return out
  }

  /** `Integer.valueOf(<int>)` boxes the mask for the generic `invoke`: step back over it to the push. */
  private fun unboxed(insns: Array<AbstractInsnNode>, at: Int): AbstractInsnNode {
    val box = insns[at] as? MethodInsnNode
    return if (box != null && box.owner == "java/lang/Integer" && box.name == "valueOf" && at > 0) insns[at - 1] else insns[at]
  }

  private fun intPushedBy(insn: AbstractInsnNode): Int? = when {
    insn is InsnNode && insn.opcode in Opcodes.ICONST_M1..Opcodes.ICONST_5 -> insn.opcode - Opcodes.ICONST_0
    insn is IntInsnNode && (insn.opcode == Opcodes.BIPUSH || insn.opcode == Opcodes.SIPUSH) -> insn.operand
    insn is LdcInsnNode -> insn.cst as? Int
    else -> null
  }

  /** Invokes the generated delta install entry; returns how many blocks it installed. */
  private fun invokeEntry(r: RealComposeK2Compiler.Result, loader: ClassLoader): Int {
    val internalName = requireNotNull(
      r.emittedClassInternalNames().firstOrNull { it.startsWith("com/skydoves/compose/hotswan/reload/delta/") },
    ) { "no delta entry class emitted" }
    val method = loader.loadClass(internalName.replace('/', '.')).getDeclaredMethod("hotswanInstallDeltaV1")
    method.isAccessible = true
    return method.invoke(null) as Int
  }
}
