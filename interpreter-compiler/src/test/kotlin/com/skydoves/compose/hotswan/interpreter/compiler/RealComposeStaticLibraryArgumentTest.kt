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
import java.io.File

/**
 * **A reload is invisible to a library composable when the argument it changes is a compile-time constant.**
 *
 * The device symptom: every edit to an added badge ran its new body with the new size while the frame kept the
 * old one, and the node kept its entire previous modifier chain. With foundation's content-taking, inline
 * `Box(…) {}` in place of the restartable `Box(modifier)`, the same edits landed.
 *
 * Compose encodes an argument built only from constants and `@Stable` calls as `ParamState.Static` in the
 * caller's `$changed`. "Static" promises the value can never change, so a callee receiving it neither compares
 * the argument nor re-runs when it recomposes. The adapter drops the skip check from every composable it adapts,
 * which is why `RealComposeStaticArgumentDeltaTest` (an app callee) saw the literal land. A library callee is never
 * adapted and keeps its skip check, and a hot-swapped caller breaks the promise it is trusting.
 *
 * **What this harness cannot drive:** a second install at the same key, and so an uninstall. After the first
 * swap its shell stops re-entering on a generation bump (the change arrives, `recompose()` returns false), while
 * the device re-enters on every install. The reverse direction is therefore pinned where it is decided: the
 * compiled baseline's own mask.
 */
class RealComposeStaticLibraryArgumentTest {
  private companion object {
    /** The injector's kill switch for the rewrite (a private constant there, mirrored here). */
    const val UNSTATIC_PROPERTY = "hotswan.test.unstaticChanged"
  }

  @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

  private val badgeAContract = "demo.BadgeA(kotlin.Int)"
  private val badgeBContract = "demo.BadgeB(kotlin.Int)"

  /** A library compiled without HotSwan, so its composable keeps Compose's skip check, like `Box(modifier)`. */
  private val library = """
    package lib

    import androidx.compose.runtime.Composable

    object LibSink { @JvmField var box: String = "" }

    @Composable fun LibBox(size: Int) { LibSink.box = "box:" + size }

    // A content-taking library wrapper, like `Surface`: with a Static content claim it skips, so its new
    // content never runs.
    @Composable fun LibFrame(content: @Composable () -> Unit) { content() }

    // The same with an extension receiver: which slot the content takes says where Compose puts receivers.
    @Composable fun String.LibTagged(content: @Composable () -> Unit) { content() }

    // …and with a dispatch receiver. `@Stable`, so the call's mask is a constant: a class from another module is
    // otherwise described by reading its `${'$'}stable` field at run time.
    @androidx.compose.runtime.Stable
    class LibHolder {
      @Composable fun LibMember(content: @Composable () -> Unit) { content() }
    }
  """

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
    import lib.LibBox
    import lib.LibFrame
    import lib.LibHolder
    import lib.LibSink
    import lib.LibTagged

    object AppSink {
      @JvmField var box: String = ""
      @JvmField var framed: String = ""
    }

    // An APP callee: the blanket adapter adapts it too, and an adapted composable has no skip check.
    @Composable fun AppBox(size: Int) { AppSink.box = "box:" + size }

    // The edited composable before and after a save: only the constant it passes moved.
    @Composable fun BadgeA(seed: Int) {
      LibBox(36)
      AppBox(36)
      LibFrame { AppSink.framed = "framed:36" }
    }

    @Composable fun BadgeB(seed: Int) {
      LibBox(24)
      AppBox(24)
      LibFrame { AppSink.framed = "framed:24" }
    }

    // `tag` reaches the receiver slot as forwarded bits (0 once the remapper has read them), the content as Static.
    @Composable fun Tagged(tag: String) {
      tag.LibTagged { }
    }

    @Composable fun Held(holder: LibHolder) {
      holder.LibMember { }
    }

    @Composable fun Caller(seed: Int) {
      BadgeA(seed)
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

      fun frame(): String = LibSink.box + "|" + AppSink.box + "|" + AppSink.framed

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

  private fun compileLibrary(): RealComposeK2Compiler.Result =
    RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("staticlib-lib"),
      moduleName = "staticliblib",
      sources = mapOf("Lib.kt" to library),
      jvmTarget = "11",
    ).also { assertEquals("the library must compile: ${it.errors}", emptyList<String>(), it.errors) }

  /** Compiles the app in this JVM, so the injector's kill switch applies for exactly its duration. */
  private fun compileApp(lib: File, unstatic: Boolean = true): RealComposeK2Compiler.Result {
    val prior = System.getProperty(UNSTATIC_PROPERTY)
    if (!unstatic) System.setProperty(UNSTATIC_PROPERTY, "false")
    try {
      return compileAppWith(lib)
    } finally {
      if (prior == null) System.clearProperty(UNSTATIC_PROPERTY) else System.setProperty(UNSTATIC_PROPERTY, prior)
    }
  }

  private var appSeq = 0

  private fun compileAppWith(lib: File): RealComposeK2Compiler.Result =
    RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("staticlib-app-" + (appSeq++)),
      moduleName = "staticlibapp",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to app),
      hotswanPluginOptions = listOf(
        "reloadAdapterBlanket=true",
        "deltaInstallDecls=$badgeBContract",
        "promoteFileLocalRefs=true",
      ),
      jvmTarget = "11",
      extraClasspath = listOf(lib),
    ).also { assertEquals("the app must compile: ${it.errors}", emptyList<String>(), it.errors) }

  private class Run(val loader: ClassLoader, val app: RealComposeK2Compiler.Result) {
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
    val lib = compileLibrary().classesDir
    val r = compileApp(lib, unstatic)
    val loader = RealComposeK2Compiler.classLoaderFor(r, listOf(lib))
    assertEquals("arrange: the entry must install BadgeB's body", 1, invokeEntry(r, loader))
    return Run(loader, r).also {
      it.start()
      assertEquals("arrange: the compiled body renders", "box:36|box:36|framed:36", it.frame())
    }
  }

  @Test fun `a changed constant and new content reach LIBRARY composables through a delta`() {
    val run = run(unstatic = true)
    run.crossInstall(badgeBContract, badgeAContract)
    assertEquals(
      "every callee must see the new body. The APP callee (adapted, no skip check) always did; the LIBRARY " +
        "callees would otherwise trust the caller's `Static` mask and skip, leaving the badge stale",
      "box:24|box:24|framed:24",
      run.frame(),
    )
    run.dispose()
  }

  @Test fun `OFF ARM - without the rewrite the library callees keep the old constant and the old content`() {
    // The positive control: the harness must be able to see the defect, or the test above proves nothing.
    val run = run(unstatic = false)
    run.crossInstall(badgeBContract, badgeAContract)
    assertEquals("both library callees skip, the app callee lands", "box:36|box:24|framed:36", run.frame())
    run.dispose()
  }

  /**
   * The uninstall path runs the compiled baseline again over slots a delta wrote, so the baseline must not claim
   * Static either. This harness cannot model an uninstall (a hand-written one never re-enters the shell, while the
   * device's does), so the baseline is pinned where it is decided: the mask each library call is passed.
   *
   * Each slot must carry what the interpreted call bakes for it (`ComposableThunkInjector.buildComposableCall`):
   * Uncertain (`0b00`) for a value, `Different` (`0b10`) for a `@Composable` lambda. On a lambda slot Uncertain would
   * make the callee store the lambda, one own slot the interpreted call does not pay.
   */
  @Test fun `the compiled baseline claims no Static slot - Uncertain for a value, Different for a lambda`() {
    val lib = compileLibrary().classesDir
    val fixed = libMasks(compileApp(lib, unstatic = true))
    val unfixed = libMasks(compileApp(lib, unstatic = false))
    for (callee in listOf("LibBox", "LibFrame", "LibTagged", "LibMember")) {
      assertTrue("the baseline's call to $callee must be found in both arms: $fixed / $unfixed", callee in fixed && callee in unfixed)
    }
    // Slot 0's two state bits are bits 1 and 2: `0b11` Static, `0b10` Different, `0b00` Uncertain.
    assertEquals("PREMISE: Compose writes Static for the constant", 0b110, unfixed.getValue("LibBox"))
    assertEquals("PREMISE: …and for the hoisted content lambda", 0b110, unfixed.getValue("LibFrame"))
    assertEquals("a value slot becomes Uncertain", 0, fixed.getValue("LibBox"))
    assertEquals("a lambda slot becomes Different", 0b100, fixed.getValue("LibFrame"))
    // Where Compose puts receivers, which `changedSlotsOf` relies on. A forwarded receiver's bits read as 0 once the
    // remapper has read them, so only the content's Static shows: an extension receiver is slot 0 (content in 1)…
    assertEquals("PREMISE: the extension receiver is slot 0, the content slot 1", 0b110_000, unfixed.getValue("LibTagged"))
    assertEquals("…so the lambda's Different lands in slot 1", 0b100_000, fixed.getValue("LibTagged"))
    // …and a dispatch receiver comes after the value parameters (content in slot 0).
    assertEquals("PREMISE: the content is slot 0, the dispatch receiver after it", 0b110, unfixed.getValue("LibMember"))
    assertEquals("…so the lambda's Different lands in slot 0", 0b100, fixed.getValue("LibMember"))
  }

  /** The int pushed right before each call into the library from the app's own facade, by callee name. */
  private fun libMasks(r: RealComposeK2Compiler.Result): Map<String, Int> {
    val out = LinkedHashMap<String, Int>()
    for (name in r.emittedClassInternalNames().filter { it.startsWith("demo/ScreenKt") }) {
      val node = ClassNode()
      ClassReader(requireNotNull(r.bytesOf(name))).accept(node, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
      for (m in node.methods) {
        val insns = m.instructions.toArray()
        for (i in insns.indices) {
          val call = insns[i] as? MethodInsnNode ?: continue
          if (!call.owner.startsWith("lib/Lib") || i == 0) continue
          val mask = intPushedBy(insns[i - 1]) ?: continue
          val prior = out.put(call.name, mask)
          assertTrue("${call.name} is called with two different masks: $prior and $mask", prior == null || prior == mask)
        }
      }
    }
    return out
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
