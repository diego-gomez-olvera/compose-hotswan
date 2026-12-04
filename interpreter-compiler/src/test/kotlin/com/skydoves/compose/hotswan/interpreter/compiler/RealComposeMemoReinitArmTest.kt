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
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A lambda memoised inside the carried body is re-created when a delta replaces that body, and is not re-created
 * at any other time.
 *
 * `HotSwanBlocks.installNative` bumps the key's generation and the funKey group re-runs over the same slots, which
 * preserves state across a delta. But `Composer.cache(invalid, block)` then finds its slot occupied and hands back
 * the lambda the previous body built, so an edit made inside a memoised lambda would not reach the screen while the
 * tier reports success. Compose's own doors are all whole-group (`invalidateGroupsWithKey` bashes the key and
 * deletes the group's entire slot range; `deactivateToEndGroup` is group-scoped and must be a group's first call)
 * and `SlotWriter` is `internal` and module-mangled on Kotlin/Native, so the only granularity that exists is a term
 * the code generator emits, which is what [ReloadableAdapterInjector.memoReinitArm] adds.
 *
 * ## Why this arrangement
 *
 * The memoised lambda is passed to a skippable child: if the memo is not re-initialised the child receives the
 * identical lambda instance, skips, and the screen keeps the old text (the real symptom, not a proxy). The
 * parameter is held constant across the install, so Compose's own `changed(p)` probe answers false and the only
 * thing that can invalidate the memo is the arm. The two bodies differ only in the lambda's code, which is what a
 * save that edits a memoised lambda produces.
 *
 * ## What must not happen
 *
 * A one-shot that stays armed defeats memoisation on every recompose, a per-frame performance regression rather
 * than a stale screen. The second settle after the install therefore has to rebuild nothing, and `identities`
 * counts exactly that.
 */
class RealComposeMemoReinitArmTest {

  @get:Rule val tmp = TemporaryFolder()

  private val memoAContract = "demo.MemoA(kotlin.Int)"
  private val memoBContract = "demo.MemoB(kotlin.Int)"

  private val fixture = """
    @file:OptIn(InternalComposeApi::class)

    package demo

    import androidx.compose.runtime.AbstractApplier
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composition
    import androidx.compose.runtime.ControlledComposition
    import androidx.compose.runtime.InternalComposeApi
    import androidx.compose.runtime.Recomposer
    import androidx.compose.runtime.currentComposer
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember
    import androidx.compose.runtime.snapshots.ObserverHandle
    import androidx.compose.runtime.snapshots.Snapshot
    import androidx.compose.runtime.tooling.CompositionData
    import com.skydoves.compose.hotswan.reload.HotSwanBlocks
    import kotlin.coroutines.EmptyCoroutineContext

    object Sink {
      @JvmField var last: String = ""
      /** Every DISTINCT lambda instance the child was handed, by identity: the memo churn. */
      @JvmField val identities: ArrayList<Int> = ArrayList()
      /** The carried body's own `remember`ed state, so the test can prove a delta does NOT reset it. */
      @JvmField var state: androidx.compose.runtime.MutableState<Int>? = null
    }

    // SKIPPABLE by construction (one stable parameter): handed the identical lambda it skips, which is what
    // makes a frozen memo show up on screen instead of only in a slot table.
    @Composable fun Host(action: () -> String) {
      val id = System.identityHashCode(action)
      if (Sink.identities.isEmpty() || Sink.identities[Sink.identities.size - 1] != id) {
        Sink.identities.add(id)
      }
      Sink.last = action()
    }

    @Composable fun MemoA(seed: Int) {
      val n = remember { mutableStateOf(seed) }
      Sink.state = n
      Host(action = { "A" + (n.value + seed) })
    }

    // Same shape, same captures, DIFFERENT code inside the lambda — a save that edits a memoised lambda.
    @Composable fun MemoB(seed: Int) {
      val n = remember { mutableStateOf(seed) }
      Sink.state = n
      Host(action = { "B" + (n.value + seed) * 2 })
    }

    @Composable fun Caller(seed: Int) {
      MemoA(seed)
    }

    private class UnitApplier : AbstractApplier<Unit>(Unit) {
      override fun insertBottomUp(index: Int, instance: Unit) {}
      override fun insertTopDown(index: Int, instance: Unit) {}
      override fun move(from: Int, to: Int, count: Int) {}
      override fun remove(index: Int, count: Int) {}
      override fun onClear() {}
    }

    object Harness {
      @JvmField var data: CompositionData? = null
      @JvmField val rendered: ArrayList<String> = ArrayList()
      @JvmField val pumpLog: ArrayList<String> = ArrayList()

      private var composition: ControlledComposition? = null
      private var handle: ObserverHandle? = null
      private val pending = LinkedHashSet<Any>()

      fun start() {
        val c = Composition(UnitApplier(), Recomposer(EmptyCoroutineContext)) as ControlledComposition
        composition = c
        handle = Snapshot.registerApplyObserver { changed, _ -> pending.addAll(changed) }
        c.setContent {
          data = currentComposer.compositionData
          Caller(3)
        }
        rendered.add(Sink.last)
      }

      /** Move the carried body's own `remember`ed state, WITHOUT settling — see [crossInstall]. */
      fun poke(v: Int) {
        Snapshot.withMutableSnapshot { Sink.state!!.value = v }
      }

      /** A delta arriving: the block installed at [from] is published at [to], then the tree settles. */
      fun crossInstall(from: Int, to: Int) {
        val block = HotSwanBlocks.installed[from] ?: error("nothing installed at " + from)
        HotSwanBlocks.installBlock(to, block)
        repeat(3) { pump() }
        rendered.add(Sink.last)
      }

      /**
       * Recompose [key]'s composable again with NOTHING installed in between — the "did the arm stay
       * armed?" probe. Bumping that key's own generation is what an install does minus the install, and it
       * is the state the shell's `blockFor(key, …)` read has subscribed to, so the group really does
       * re-run rather than the pump quietly finding nothing to do.
       */
      fun settleAgain(key: Int) {
        HotSwanBlocks.genFor(key).value++
        repeat(3) { pump() }
        rendered.add(Sink.last)
      }

      private fun pump() {
        Snapshot.sendApplyNotifications()
        val c = composition ?: return
        val had = pending.size
        if (pending.isNotEmpty()) {
          val changed = LinkedHashSet(pending)
          pending.clear()
          c.recordModificationsOf(changed)
        }
        val did = c.recompose()
        if (did) c.applyChanges()
        pumpLog.add("pending=" + had + " recomposed=" + did)
      }

      fun dispose() {
        handle?.dispose()
        handle = null
        composition?.dispose()
        composition = null
      }
    }
  """

  private fun compile(tag: String, arm: Boolean): RealComposeK2Compiler.Result =
    RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("memoarm-$tag"),
      moduleName = "memoarm$tag",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to fixture),
      hotswanPluginOptions = listOfNotNull(
        "reloadAdapterBlanket=true",
        "deltaInstallDecls=$memoBContract",
        // The arm rides the promotion flag's door: the iOS-simulator dynamic-cache topology, the one configuration
        // in which a delta can be `dlopen`ed at all.
        "promoteFileLocalRefs=true".takeIf { arm },
      ),
      jvmTarget = "11",
    )

  @Test fun `a delta rebuilds the memoised lambda it replaced, exactly once`() {
    val r = compile("armed", arm = true)
    assertTrue("compile must succeed: ${r.errors}", r.errors.isEmpty())
    val loader = RealComposeK2Compiler.classLoaderFor(r)
    assertEquals("arrange: the entry must install `MemoB`'s body", 1, invokeEntry(r, loader))

    val harness = loader.loadClass("demo.Harness")
    val instance = harness.getField("INSTANCE").get(null)
    harness.getMethod("start").invoke(instance)
    assertEquals(
      "arrange: the COMPILED `MemoA` renders first",
      "A6",
      renderedOf(harness, instance).last(),
    )
    val identitiesAfterStart = identitiesOf(harness, instance).size

    // Move the body's own state first, unsettled, so the install and the state change land in one pass: a delta
    // that reset it would render `B12` instead of `B106`, the state loss the tier exists to avoid and the direction
    // an over-eager arm would fail in.
    harness.getMethod("poke", Int::class.javaPrimitiveType).invoke(instance, 50)
    harness.getMethod("crossInstall", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
      .invoke(instance, memoBContract.hashCode(), memoAContract.hashCode())
    assertEquals(
      "the delta installed `MemoB`'s body at `MemoA`'s key and `MemoA`'s parameter did not move, so the " +
        "ONLY thing that can re-create the memoised lambda is the arm. Without it `Composer.cache` hands " +
        "back the lambda the previous body built, the skippable `Host` is given the identical instance and " +
        "skips, and the screen keeps `A6`. rendered = ${renderedOf(harness, instance)}, " +
        "pumps = ${pumpsOf(harness, instance)}",
      "B106",
      renderedOf(harness, instance).last(),
    )
    val identitiesAfterInstall = identitiesOf(harness, instance).size
    assertEquals(
      "…and it must be ONE rebuild, not a loop: the child may be handed exactly one new lambda instance. " +
        "identities = ${identitiesOf(harness, instance)}",
      identitiesAfterStart + 1,
      identitiesAfterInstall,
    )

    // Stuck-armed would cost every frame, so it is asserted: a further settle with no install must rebuild nothing,
    // because the salt is a constant and the slot now holds it.
    harness.getMethod("settleAgain", Int::class.javaPrimitiveType)
      .invoke(instance, memoAContract.hashCode())
    assertEquals(
      "the arm is a ONE-shot: a settle with no install must not rebuild the lambda again, or memoisation " +
        "is defeated on every recomposition for the rest of the process. identities = " +
        "${identitiesOf(harness, instance)}",
      identitiesAfterInstall,
      identitiesOf(harness, instance).size,
    )
    assertEquals(
      "…and the screen must not move either",
      "B106",
      renderedOf(harness, instance).last(),
    )
    harness.getMethod("dispose").invoke(instance)
  }

  /**
   * The build log must distinguish "the arm declined this site" from "the arm never ran".
   *
   * Both leave an installed delta rendering its old body, and on a device they are indistinguishable: the delta
   * installs, is consulted, passes the slot gate and is kept, exactly as in the healthy case. The summary line makes
   * that one line of an ordinary build, so a stale memo can be attributed before anyone boots a simulator.
   *
   * Pinned in both directions, because a summary that only ever prints one of its two shapes says nothing.
   */
  @Test fun `the census line says whether the arm ran, and it is not the same sentence either way`() {
    val armedLine = adapterCensusLineOf(compile("censusarmed", arm = true))
    assertTrue(
      "with the door open the census must carry the armed pair — got: $armedLine",
      Regex("memoArm=[1-9]\\d*/[1-9]\\d*").containsMatchIn(armedLine),
    )
    assertFalse(
      "an armed compile must not claim to be off — got: $armedLine",
      "memoArm=OFF" in armedLine,
    )

    val shutLine = adapterCensusLineOf(compile("censusoff", arm = false))
    assertTrue(
      "with the door shut the census must say OFF *and name the reason*, not print a bare 0 — got: $shutLine",
      "memoArm=OFF (not an iOS-simulator dynamic-cache compile)" in shutLine,
    )
    assertTrue(
      "…and it must still report how many memoised sites went unarmed, or 'OFF' is unactionable — " +
        "got: $shutLine",
      Regex("[1-9]\\d* memoised site\\(s\\) carried unarmed").containsMatchIn(shutLine),
    )
  }

  /** The one `[HotSwan v2] reloadable adapters: ...` line this module's compile emitted. */
  private fun adapterCensusLineOf(r: RealComposeK2Compiler.Result): String {
    val line = r.messages.firstOrNull { "reloadable adapters:" in it }
    assertNotNull("the adapter census line must be emitted at all; messages=${r.messages}", line)
    return line!!
  }

  @Test fun `with the door shut the arm is not emitted at all, and the defect is the pre-existing one`() {
    val off = compile("off", arm = false)
    assertTrue("compile must succeed: ${off.errors}", off.errors.isEmpty())
    // The measurable footprint of the arm is one extra `Composer.changed(int)` per armed `cache` site. Counting them
    // across the whole module is a compact stand-in for byte identity, and it is what would move if the arm ever
    // leaked past its door onto Android, Desktop or a release iOS build.
    val armed = changedIntCallsIn(compile("onshape", arm = true))
    val plain = changedIntCallsIn(off)
    assertNotEquals(
      "arrange: the armed compile must actually emit the arm, or the comparison below is between two " +
        "identical things",
      plain,
      armed,
    )
    assertTrue(
      "the arm may only ADD probes, never remove Compose's own: armed=$armed off=$plain",
      armed > plain,
    )

    // ...and the behaviour with the door shut is the stale memo, stated as a fact rather than left implied: this is
    // what every non-iOS-simulator build does.
    val loader = RealComposeK2Compiler.classLoaderFor(off)
    assertEquals(1, invokeEntry(off, loader))
    val harness = loader.loadClass("demo.Harness")
    val instance = harness.getField("INSTANCE").get(null)
    harness.getMethod("start").invoke(instance)
    assertEquals("arrange: the compiled body renders", "A6", renderedOf(harness, instance).last())
    // Move the body's own state first, unsettled, so the install and the state change land in one pass: a delta
    // that reset it would render `B12` instead of `B106`, the state loss the tier exists to avoid and the direction
    // an over-eager arm would fail in.
    harness.getMethod("poke", Int::class.javaPrimitiveType).invoke(instance, 50)
    harness.getMethod("crossInstall", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
      .invoke(instance, memoBContract.hashCode(), memoAContract.hashCode())
    assertEquals(
      "without the arm the memoised lambda is NOT re-created, the skippable child skips, and the screen " +
        "keeps the pre-delta text. This is the limit the arm removes, pinned so that 'we fixed it' cannot " +
        "quietly become 'it was never broken'. rendered = ${renderedOf(harness, instance)}",
      "A53",
      renderedOf(harness, instance).last(),
    )
    harness.getMethod("dispose").invoke(instance)
  }

  // ── Helpers ────────────────────────────────────────────────────────────────────────────────────────

  private fun renderedOf(harness: Class<*>, instance: Any): List<String> {
    @Suppress("UNCHECKED_CAST")
    return harness.getField("rendered").get(instance) as List<String>
  }

  private fun pumpsOf(harness: Class<*>, instance: Any): List<String> {
    @Suppress("UNCHECKED_CAST")
    return harness.getField("pumpLog").get(instance) as List<String>
  }

  private fun identitiesOf(harness: Class<*>, instance: Any): List<Int> {
    val sink = harness.classLoader.loadClass("demo.Sink")
    @Suppress("UNCHECKED_CAST")
    return sink.getField("identities").get(null) as List<Int>
  }

  /** Every `Composer.changed(int)` invocation across the module's emitted classes. */
  private fun changedIntCallsIn(r: RealComposeK2Compiler.Result): Int {
    var n = 0
    for (name in r.emittedClassInternalNames()) {
      val node = ClassNode().also {
        ClassReader(requireNotNull(r.bytesOf(name))).accept(it, ClassReader.SKIP_FRAMES)
      }
      for (m in node.methods) {
        n += m.instructions.toArray().count {
          it is MethodInsnNode && it.name == "changed" && it.desc == "(I)Z" &&
            it.owner == "androidx/compose/runtime/Composer"
        }
      }
    }
    return n
  }

  private fun invokeEntry(r: RealComposeK2Compiler.Result, loader: ClassLoader): Int {
    val internalName = requireNotNull(
      r.emittedClassInternalNames().firstOrNull {
        it.startsWith("com/skydoves/compose/hotswan/reload/delta/")
      },
    ) { "no delta entry class emitted" }
    val entryClass = loader.loadClass(internalName.replace('/', '.'))
    val method = entryClass.getDeclaredMethod("hotswanInstallDeltaV1")
    method.isAccessible = true
    return method.invoke(null) as Int
  }
}
