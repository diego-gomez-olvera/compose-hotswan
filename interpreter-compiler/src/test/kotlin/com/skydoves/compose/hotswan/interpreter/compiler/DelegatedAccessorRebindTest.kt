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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * **The injector half of delegated-local event-lambda rebinding, proven by execution.**
 *
 * The shape: `onClick = { expanded = !expanded }` where `expanded` is
 * `var … by remember/rememberSaveable { mutableStateOf(…) }`. The lambda calls the enclosing body's local
 * accessor functions; the accessor call is treated as a capture of the delegate variable, and
 * [rebuiltLambda] rewrites it into a `State.value` / `MutableState.value` access on `args[i]` (public
 * interface accessors, linkable by construction).
 *
 * ### Why this test invokes the factory instead of only counting registrations
 * The registered factory is plain JVM code (no composer needed), so the test can execute the entire claim:
 * load the generated registrar, pull the factory out of a recording `HotSwanLambdaRegistry`, hand it a real
 * `MutableState` as the capture, invoke the product as `() -> Unit`, and assert the state flipped. That
 * proves the rebind produced working code, not merely code that registered. (Everything runs inside the
 * fixture's own classloader: a `MutableState` created in the test JVM's world would be a different `State`
 * class entirely.)
 */
class DelegatedAccessorRebindTest {

  @get:Rule val tmp = TemporaryFolder()

  private val source = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.getValue
    import androidx.compose.runtime.setValue
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember

    @Composable fun Button(onClick: () -> Unit, label: String) { }

    // THE shape: the event lambda WRITES the delegated local (setter accessor) and READS it (getter).
    @Composable fun ToggleHost() {
      var expanded by remember { mutableStateOf(false) }
      Button(onClick = { expanded = !expanded }, label = expanded.toString())
    }
  """

  private fun compile(tag: String): RealComposeK2Compiler.Result {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(tag),
      moduleName = "app-$tag",
      // The shared stub already records HotSwanLambdaRegistry (fingerprint -> factory); no patch needed.
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to source),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return r
  }

  @Suppress("UNCHECKED_CAST")
  @Test
  fun `the rebound factory's product WRITES the captured MutableState`() {
    val r = compile("rebind-exec")
    val loader = RealComposeK2Compiler.classLoaderFor(r)
    val registered = RealComposeK2Compiler.runRegistrarAndCollectLambdas(r, loader)
    assertTrue(
      "the delegated-writing onClick lambda must REGISTER — if the capture analyses bail on " +
        "its accessor calls this map stays empty; registered: ${registered.keys}",
      registered.isNotEmpty(),
    )

    // A real MutableState, created inside the fixture's classloader world.
    val snapshotKt = loader.loadClass("androidx.compose.runtime.SnapshotStateKt")
    val policy = snapshotKt.getMethod("structuralEqualityPolicy").invoke(null)
    val state = snapshotKt.methods
      .single { it.name == "mutableStateOf" && it.parameterCount == 2 }
      .invoke(null, false, policy)

    // Several fixture lambdas register (the remember calculation `{ mutableStateOf(false) }` among them);
    // the onClick is identified by behaviour: it is the one whose product, handed our state as caps[0],
    // flips it. The calculation factory ignores caps and creates a fresh state, so it cannot match.
    val function1 = loader.loadClass("kotlin.jvm.functions.Function1")
    val function0 = loader.loadClass("kotlin.jvm.functions.Function0")
    val caps = java.lang.reflect.Array.newInstance(Any::class.java, 1).also {
      java.lang.reflect.Array.set(it, 0, state)
    }
    fun readState(): Any? = state.javaClass.getMethod("getValue").invoke(state)
    val flippers = registered.entries.filter { (_, factory) ->
      val before = readState()
      runCatching {
        val product = function1.getMethod("invoke", Any::class.java).invoke(factory, caps)
        function0.getMethod("invoke").invoke(product)
      }
      readState() != before
    }
    assertEquals(
      "exactly ONE registered factory (the onClick) must write the captured state — 0 means the rebind " +
        "produced a product that does not touch caps[0]; >1 means an unrelated lambda writes it. " +
        "Registered ids: ${registered.keys}",
      1,
      flippers.size,
    )

    // The flip above left the state true. A second invocation flips it back: the product reads through
    // the rebound getter too (`!expanded` requires the read), so this catches a rebind that baked the
    // initial value instead of reading live.
    assertEquals(true, readState())
    val product = function1.getMethod("invoke", Any::class.java).invoke(flippers.single().value, caps)
    function0.getMethod("invoke").invoke(product)
    assertEquals(
      "a second invocation must flip BACK — the product must READ the live state, not a baked value",
      false,
      readState(),
    )
  }

  // ── a lambda over a value-returning composable's `State` delegate, setting its own receiver ────────────

  private val valueDelegateSource = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.State
    import androidx.compose.runtime.getValue
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember

    class LayerScope { var alpha: Float = 1f }

    @Composable fun Layer(block: LayerScope.() -> Unit) { }

    @Composable fun animateAlpha(target: Float): State<Float> = remember { mutableStateOf(target) }

    // Button's `graphicsLayer { this.alpha = alpha }` over `val alpha by animateFloatAsState(…)`, in stub form.
    @Composable fun FadeHost(enabled: Boolean) {
      val alpha by animateAlpha(if (enabled) 1f else 0.5f)
      Layer { this.alpha = alpha }
    }
  """

  @Suppress("UNCHECKED_CAST")
  @Test
  fun `a lambda reading a value-returning composable's State delegate registers and reads the live State`() {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("value-delegate"),
      moduleName = "app-value-delegate",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Fade.kt" to valueDelegateSource),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val loader = RealComposeK2Compiler.classLoaderFor(r)
    val registered = RealComposeK2Compiler.runRegistrarAndCollectLambdas(r, loader)
    val snapshotKt = loader.loadClass("androidx.compose.runtime.SnapshotStateKt")
    val policy = snapshotKt.getMethod("structuralEqualityPolicy").invoke(null)
    val state = snapshotKt.methods
      .single { it.name == "mutableStateOf" && it.parameterCount == 2 }
      .invoke(null, 0.25f, policy)
    val caps = java.lang.reflect.Array.newInstance(Any::class.java, 1).also { java.lang.reflect.Array.set(it, 0, state) }
    val function1 = loader.loadClass("kotlin.jvm.functions.Function1")
    val layerClass = loader.loadClass("demo.LayerScope")
    fun alphaAfter(factory: Any): Float? = runCatching {
      val layer = layerClass.getConstructor().newInstance()
      val product = function1.getMethod("invoke", Any::class.java).invoke(factory, caps)
      function1.getMethod("invoke", Any::class.java).invoke(product, layer)
      layerClass.getMethod("getAlpha").invoke(layer) as Float
    }.getOrNull()
    val setters = registered.filterValues { alphaAfter(it) == 0.25f }
    assertEquals(
      "exactly ONE registered factory (the layer block) must set its receiver from the captured State; " +
        "registered ids: ${registered.keys}",
      1,
      setters.size,
    )
    // Live, not baked: the same factory after the State moves.
    state.javaClass.getMethod("setValue", Any::class.java).invoke(state, 0.75f)
    assertEquals(0.75f, alphaAfter(setters.values.single()))
  }

  // ── a `by` delegate the lambda declares itself is its own local, not a capture ──────────────────

  private val ownDelegateSource = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.State
    import androidx.compose.runtime.getValue

    object Seen { var last: String = "" }
    fun record(s: String) { Seen.last = s }

    @Composable fun Button(onClick: () -> Unit, label: String) { }

    @Composable fun OwnDelegateHost(s: State<Float>, label: String) {
      Button(onClick = { val alpha by s; record(label + ":" + alpha) }, label = "Go")
    }
  """

  /**
   * The lambda declares its own `by` delegate over a captured `State`. Counted as a capture, the delegate would get a
   * memo key outside the lambda and the module would not compile. It is the lambda's own local, so the factory
   * registers under the producer's fingerprint over the two outer captures, `s` and `label` (the same host is
   * `OpStreamProducerMakeLambdaGoldenTest`'s), and its product reads the live State through its own delegate.
   */
  @Test
  fun `a delegate the lambda declares itself is not a capture, and the factory runs on the outer two`() {
    val workDir = tmp.newFolder("own-delegate")
    val r = RealComposeK2Compiler.compile(
      workDir = workDir,
      moduleName = "app-own-delegate",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Own.kt" to ownDelegateSource),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val src = java.io.File(java.io.File(workDir, "src"), "Own.kt")
    val fp = MakeLambdaFingerprintOracle.fingerprintOf(
      src.absolutePath,
      src.readText(),
      "OwnDelegateHost",
      "Button(",
      "s:androidx.compose.runtime.State,label:kotlin.String",
    )
    val loader = RealComposeK2Compiler.classLoaderFor(r)
    val registered = RealComposeK2Compiler.runRegistrarAndCollectLambdas(r, loader)
    val factory = registered[fp] ?: error("nothing registered under the producer's fingerprint $fp: ${registered.keys}")

    val snapshotKt = loader.loadClass("androidx.compose.runtime.SnapshotStateKt")
    val policy = snapshotKt.getMethod("structuralEqualityPolicy").invoke(null)
    val state = snapshotKt.methods
      .single { it.name == "mutableStateOf" && it.parameterCount == 2 }
      .invoke(null, 0.5f, policy)
    val caps = java.lang.reflect.Array.newInstance(Any::class.java, 2).also {
      java.lang.reflect.Array.set(it, 0, state)
      java.lang.reflect.Array.set(it, 1, "lbl")
    }
    val function1 = loader.loadClass("kotlin.jvm.functions.Function1")
    val function0 = loader.loadClass("kotlin.jvm.functions.Function0")
    val seen = loader.loadClass("demo.Seen").let { it.getField("INSTANCE").get(null) to it.getMethod("getLast") }
    val product = function1.getMethod("invoke", Any::class.java).invoke(factory, caps)
    function0.getMethod("invoke").invoke(product)
    assertEquals("lbl:0.5", seen.second.invoke(seen.first))
    // Live, not baked: the same product after the State moves.
    state.javaClass.getMethod("setValue", Any::class.java).invoke(state, 0.75f)
    function0.getMethod("invoke").invoke(product)
    assertEquals("lbl:0.75", seen.second.invoke(seen.first))
  }
}
