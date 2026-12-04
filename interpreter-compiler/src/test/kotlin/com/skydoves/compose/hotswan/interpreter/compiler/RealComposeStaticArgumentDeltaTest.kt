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

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * **What a reload delta moves when the receiver is a skippable composable.**
 *
 * A plausible hypothesis is that `ParamState.Static` freezes a literal edit: Compose marks a
 * compile-time-constant argument as "can never change" at the call site, and that mask is a plain constant
 * the delta would carry along with the new literal, so the child would be told the new string is the old
 * one. That is not what happens: on the real Compose runtime a delta moves all three shapes (a lambda, a
 * `Static` string literal, and a value the frontend cannot fold), and the literal lands.
 *
 * This pins that **an ordinary literal edit, the most common hot-reload edit there is, reaches a skippable
 * child through a delta**. A regression here would make most saves silent no-ops while every log line still
 * said success.
 */
class RealComposeStaticArgumentDeltaTest {

  @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

  private val probeAContract = "demo.ProbeA(kotlin.Int)"
  private val probeBContract = "demo.ProbeB(kotlin.Int)"

  private val fixture = """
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

    object Sink {
      @JvmField var lambda: String = ""
      @JvmField var literal: String = ""
      @JvmField var viaLocal: String = ""
      @JvmField var styled: String = ""
    }

    // A `@Composable val` — the shape the device frame had on the STALE side (`DayDateStyle`), read as an
    // argument rather than rendered directly. Two declarations so the delta can carry a different one.
    val StyleTokenA: String @Composable get() = "TOKEN-A"
    val StyleTokenB: String @Composable get() = "TOKEN-B"

    // A skippable receiver taking BOTH a plain value and a composable-getter value, which is what the
    // stale `Text` in the device frame was: `Text(<local>, style = DayDateStyle, modifier = …)`.
    @Composable fun ShowStyled(text: String, token: String) { Sink.styled = text + "/" + token }

    // Three SKIPPABLE receivers, identical in shape. What differs is only how the CALLER spells the
    // argument, which is the whole experiment.
    @Composable fun ShowLambda(action: () -> String) { Sink.lambda = action() }
    @Composable fun ShowLiteral(text: String) { Sink.literal = text }
    @Composable fun ShowLocal(text: String) { Sink.viaLocal = text }

    @Composable fun ProbeA(seed: Int) {
      ShowLambda(action = { "LAMBDA-A" })
      ShowLiteral(text = "LITERAL-A")
      val local = "LOCAL-A".substring(0)
      ShowLocal(text = local)
      val plain = "PLAIN-A"
      ShowStyled(text = plain, token = StyleTokenA)
    }

    // The same body after a save. Every one of the three strings moved.
    @Composable fun ProbeB(seed: Int) {
      ShowLambda(action = { "LAMBDA-B" })
      ShowLiteral(text = "LITERAL-B")
      val local = "LOCAL-B".substring(0)
      ShowLocal(text = local)
      val plain = "PLAIN-B"
      ShowStyled(text = plain, token = StyleTokenB)
    }

    @Composable fun Caller(seed: Int) {
      ProbeA(seed)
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

      fun frame(): String = Sink.lambda + "|" + Sink.literal + "|" + Sink.viaLocal
      fun styledFrame(): String = Sink.styled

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

  private fun compile(): RealComposeK2Compiler.Result =
    RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("staticarg"),
      moduleName = "staticarg",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to fixture),
      hotswanPluginOptions = listOf(
        "reloadAdapterBlanket=true",
        "deltaInstallDecls=$probeBContract",
        "promoteFileLocalRefs=true",
      ),
      jvmTarget = "11",
    )

  @Test fun `a delta moves all three argument shapes, the Static literal included`() {
    val r = compile()
    assertEquals("compile must succeed: ${r.errors}", emptyList<String>(), r.errors)
    val loader = RealComposeK2Compiler.classLoaderFor(r)
    // The delta's install entry is invoked exactly as the real one is; if the harness cannot find it the
    // test must fail loudly rather than silently measure an empty install.
    assertEquals("arrange: the entry must install ProbeB's body", 1, invokeEntry(r, loader))

    val harness = loader.loadClass("demo.Harness")
    val instance = harness.getField("INSTANCE").get(null)
    harness.getMethod("start").invoke(instance)
    assertEquals(
      "arrange: the COMPILED body renders all three",
      "LAMBDA-A|LITERAL-A|LOCAL-A",
      harness.getMethod("frame").invoke(instance),
    )

    harness.getMethod("crossInstall", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
      .invoke(instance, probeBContract.hashCode(), probeAContract.hashCode())

    assertEquals(
      "all three must land. The literal is the one that matters: it is passed to a SKIPPABLE child as a " +
        "compile-time constant, i.e. with Compose's `ParamState.Static` mask, and the delta still moves " +
        "it. If this ever regresses to `LITERAL-A`, ordinary literal edits — the most common save there " +
        "is — become silent no-ops that every log line still reports as success.",
      "LAMBDA-B|LITERAL-B|LOCAL-B",
      harness.getMethod("frame").invoke(instance),
    )
    harness.getMethod("dispose").invoke(instance)
  }

  /**
   * **A skippable child receiving a plain value and a composable-getter value from the same delta.**
   *
   * The shape is `Text(<plain local>, style = DayDateStyle, modifier = Modifier.widthIn(...))`: a skippable
   * child receiving a plain value and a value produced by a `@Composable val` getter that the same delta
   * carried. Here the difference is isolated: one skippable child, one plain local, one composable-getter
   * value, one delta. If a getter-produced argument were what freezes a child, this is where it would show.
   */
  @Test fun `a delta moves an argument produced by a Composable val getter`() {
    val r = compile()
    assertEquals("compile must succeed: ${r.errors}", emptyList<String>(), r.errors)
    val loader = RealComposeK2Compiler.classLoaderFor(r)
    assertEquals("arrange: the entry must install ProbeB's body", 1, invokeEntry(r, loader))

    val harness = loader.loadClass("demo.Harness")
    val instance = harness.getField("INSTANCE").get(null)
    harness.getMethod("start").invoke(instance)
    assertEquals(
      "arrange: the COMPILED body renders the plain value and the getter's",
      "PLAIN-A/TOKEN-A",
      harness.getMethod("styledFrame").invoke(instance),
    )

    harness.getMethod("crossInstall", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
      .invoke(instance, probeBContract.hashCode(), probeAContract.hashCode())

    assertEquals(
      "both halves must move. A `@Composable val` read as an argument is not a freeze mechanism — if " +
        "this ever renders `PLAIN-A/TOKEN-A` after the install, a frozen getter argument " +
        "has been reproduced and this is where to debug it",
      "PLAIN-B/TOKEN-B",
      harness.getMethod("styledFrame").invoke(instance),
    )
    harness.getMethod("dispose").invoke(instance)
  }

  /** Invokes the generated delta install entry; returns how many blocks it installed. */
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
