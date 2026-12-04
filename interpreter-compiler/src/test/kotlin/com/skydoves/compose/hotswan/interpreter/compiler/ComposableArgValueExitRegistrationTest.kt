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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The registrar half of the arg-carrying `@Composable` value exit.
 *
 * Every call shape registers under the declared-signature contract with the omitted-slot `@<omitted>` suffix. The ids
 * below are written by hand from the formula, so this suite cannot agree with a wrong derivation; the producer's twin
 * (`ArgCarryingValueExitIdFormulaTest`) pins the same strings on its side.
 *
 * The assertion that matters is the one an id check cannot make: that each invoker puts each argument in the right
 * slot. `pair(a = 9)` and `pair(b = 9)` supply one `Int` each and mean 92 and 19; the probe composes, calls both
 * registered invokers with `[9]` on the live composer, and reads the values back.
 */
class ComposableArgValueExitRegistrationTest {

  @get:Rule val tmp = TemporaryFolder()

  private val plusId = "demo.plus(demo.Pad,demo.Pad)".hashCode()
  private val pairAId = "demo.pair(kotlin.Int,kotlin.Int)@1".hashCode()
  private val pairBId = "demo.pair(kotlin.Int,kotlin.Int)@0".hashCode()
  private val vfFirstId = "demo.vf(kotlin.Int,kotlin.String)".hashCode()
  private val vfSecondId = "demo.vf(kotlin.Int,kotlin.Int,kotlin.String)@1".hashCode()
  private val fmtId = "demo.fmt(kotlin.String,kotlin.Array)".hashCode()
  private val totalId = "demo.total(kotlin.IntArray)".hashCode()
  private val hiddenId = "demo.hidden(kotlin.Int)".hashCode()
  private val inlineId = "demo.inl(kotlin.Int)".hashCode()

  private val recordingRuntimeStub: Map<String, String> =
    RealComposeK2Compiler.hotswanRuntimeStub.mapValues { (_, text) ->
      text.replace(
        "fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Any?) {}",
        "@JvmField val registered: LinkedHashMap<Int, Any> = LinkedHashMap()\n" +
          "        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Any?) { registered[id] = invoker }",
      )
    }.also { patched ->
      assertNotEquals(
        "the recording swap must actually patch `HotSwanValueExitRegistry.register`",
        RealComposeK2Compiler.hotswanRuntimeStub,
        patched,
      )
    }

  private val source = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    import androidx.compose.runtime.currentComposer
    import com.skydoves.compose.hotswan.reload.HotSwanValueExitRegistry
    import com.skydoves.compose.hotswan.testbench.Harness as ComposeHarness

    class Pad(val v: Int)

    // The `PaddingValues(16.dp) + bottomInsetPadding()` shape: an extension operator, one argument.
    @Composable operator fun Pad.plus(other: Pad): Pad = Pad(v + other.v)

    // HAZARD B: one declaration, two same-typed defaulted params.
    @Composable fun pair(a: Int = 1, b: Int = 2): Int = a * 10 + b

    // HAZARD A: two declarations of one name, both legal.
    @Composable fun vf(p: Int, q: String): Int = p + q.length
    @Composable fun vf(a: Int, n: Int = 0, s: String = ""): String = s + n

    // (C-c) A reference vararg, which the producer pushes as one list; a primitive one has no encoding.
    @Composable fun fmt(pattern: String, vararg args: Any): String = pattern + args.joinToString(",")
    @Composable fun total(vararg n: Int): Int = n.sum()

    // Declined on both halves: not visible to the registrar, and no symbol to call.
    @Composable private fun hidden(x: Int): Int = x
    @Composable inline fun inl(x: Int): Int = x

    fun sink(x: Any?) {}

    // A composable lambda inside a composable body: the Compose compiler wraps it in a call of its own runtime helper,
    // which no source holds and no op-stream can name, so it must not count as a call shape.
    @Composable fun Holder(content: @Composable () -> Unit) { content() }

    // Takes a Composer and is not `@Composable`: the producer never converts it, so the registrar must not either.
    fun readKey(composer: Composer, salt: Int): Int = if (composer === composer) salt else 0

    @Composable fun Screen() {
      Holder { sink(0) }
      sink(readKey(currentComposer, 1))
      sink(androidx.compose.runtime.internal.probeInternal(5))
      sink(Pad(1) + Pad(2))
      sink(pair(a = 9))
      sink(pair(b = 9))
      sink(vf(1, "x"))
      sink(vf(a = 1, s = "x"))
      sink(fmt("p:", 1, "x"))
      sink(fmt("p:"))
      sink(total(1, 2))
      sink(hidden(3))
      sink(inl(4))
    }

    object Probe { @JvmField var out: String = "" }

    @Suppress("UNCHECKED_CAST")
    @Composable fun ProbeRoot() {
      val composer = currentComposer
      fun call(id: Int, vararg args: Any?): Any? =
        (HotSwanValueExitRegistry.registered.getValue(id) as (Array<Any?>, Composer, Int) -> Any?)(arrayOf(*args), composer, 0)
      val sum = call($plusId, Pad(1), Pad(2)) as Pad
      Probe.out = listOf(
        call($pairAId, 9), call($pairBId, 9), sum.v, call($vfFirstId, 1, "x"), call($vfSecondId, 1, "x"),
        call($fmtId, "p:", listOf(1, "x")),
        call($fmtId, "p:", listOf<Any>()),
      ).joinToString("|")
    }

    object Harness {
      private val harness = ComposeHarness(render = { Probe.out }) { ProbeRoot() }

      @JvmField val rendered: List<String> = harness.rendered

      fun start() {
        harness.start()
      }

      fun dispose() {
        harness.dispose()
      }
    }
  """

  /** A `@Composable` in the package the Compose compiler's own inserted helpers live in: never a source call shape. */
  private val internalSource = """
    package androidx.compose.runtime.internal

    import androidx.compose.runtime.Composable

    @Composable fun probeInternal(x: Int): Int = x
  """

  private val testbench = RealComposeK2Compiler.testbenchJars()

  @Suppress("UNCHECKED_CAST")
  @Test
  fun `each call shape registers under its own id, and each invoker fills the slots its shape names`() {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("arg-value-exits"),
      moduleName = "app-arg-value-exits",
      sources = recordingRuntimeStub + ("Screen.kt" to source) + ("Internal.kt" to internalSource),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
      extraClasspath = testbench,
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val loader = RealComposeK2Compiler.classLoaderFor(r, extraClasspath = testbench)
    val registrarInternal = r.emittedClassInternalNames()
      .singleOrNull { it.substringAfterLast('/').startsWith("HotSwanGeneratedExitRegistrar_") }
      ?: error("no generated EXIT registrar in ${r.emittedClassInternalNames()}")
    val entryPoint = loader.loadClass(registrarInternal.replace('/', '.')).declaredMethods.single {
      it.name.startsWith("hotSwanGeneratedExitRegistrar_") && it.parameterCount == 0 && '$' !in it.name
    }
    entryPoint.isAccessible = true
    entryPoint.invoke(null)
    val registryClass = loader.loadClass("com.skydoves.compose.hotswan.reload.HotSwanValueExitRegistry")
    val registry = registryClass.getField("INSTANCE").get(null)
    val ids = (registryClass.getField("registered").get(registry) as Map<Int, Any>).keys

    val expected = mapOf(
      "Pad.plus(Pad)" to plusId,
      "pair(a = 9)" to pairAId,
      "pair(b = 9)" to pairBId,
      "vf(1, \"x\")" to vfFirstId,
      "vf(a = 1, s = \"x\")" to vfSecondId,
      "fmt(\"p:\", 1, \"x\")" to fmtId,
    )
    for ((shape, id) in expected) assertTrue("$shape must register under $id; got $ids", id in ids)
    assertEquals("the ids are pairwise distinct", expected.size, expected.values.toSet().size)
    assertFalse("a primitive vararg has an array class the invoker does not build; got $ids", totalId in ids)
    // `fmt("p:")` gives the vararg no elements: supplied all the same (the producer's empty list), so no `@` suffix.
    val emptyAsOmitted = "demo.fmt(kotlin.String,kotlin.Array)@1".hashCode()
    assertFalse("an empty vararg is not an omitted param; got $ids", emptyAsOmitted in ids)
    assertFalse("a private callee is not registrar-visible; got $ids", hiddenId in ids)
    assertFalse("an inline callee has no symbol an invoker can call; got $ids", inlineId in ids)
    // The registrar's own summary counter for this family: the sign in a real app build that these call shapes are served.
    val census = requireNotNull(r.registrarCensusLine) { "no registrar census in ${r.pluginLog}" }
    assertTrue("the census must count the six call shapes on a line of their own: $census", "6 arg-carrying value EXIT(s)" in census)

    val harness = loader.loadClass("demo.Harness")
    val instance = harness.getField("INSTANCE").get(null)
    harness.getMethod("start").invoke(instance)
    try {
      val rendered = harness.getField("rendered").get(instance) as List<String>
      assertEquals(
        "each invoker must put each argument in the slot its shape names: pair(a = 9) is 92 and pair(b = 9) is 19, " +
          "never the other way round; Pad(1) + Pad(2) is 3; each vf overload runs its own body",
        "92|19|3|2|x0|p:1,x|p:",
        rendered.last(),
      )
    } finally {
      harness.getMethod("dispose").invoke(instance)
    }
  }
}
