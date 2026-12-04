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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader

/**
 * A rewritten method still runs where no dispatcher exists (#30).
 *
 * Android Studio's Compose Preview renders through layoutlib with no app and no packaged baseline, so
 * `Interpreter.dispatch` had nothing to dispatch to and every instrumented call threw. Each rewritten body now
 * keeps its compiled statements behind `if (Interpreter.dispatchReady(...))`: ready, it dispatches exactly as
 * before; not ready, it runs as compiled.
 *
 * The classes are compiled with the plugin and then run on this JVM against a stand-in `Interpreter` whose
 * `ready` flag the test sets, so both branches are observed, not inferred from bytecode.
 */
class CompiledBodyFallbackTest {

  @get:Rule val tmp = TemporaryFolder()

  /** The runtime facade with `dispatchReady`, as shipped since #30. `dispatch` records and returns a marker. */
  private val readyRuntime = "Interpreter.kt" to """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmField var ready: Boolean = false
      @JvmField val dispatched: MutableList<String> = mutableListOf()
      @JvmStatic fun dispatchReady(internalName: String): Boolean = ready
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? {
        dispatched += "${'$'}internalName.${'$'}nameAndDesc"
        return when {
          nameAndDesc.endsWith(")I") -> -1
          nameAndDesc.endsWith(")Ljava/lang/String;") -> "dispatched"
          else -> null
        }
      }
    }
  """

  /** An older runtime with no `dispatchReady`: the plugin must keep the stub alone. */
  private val oldRuntime = "Interpreter.kt" to """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? =
        throw IllegalStateException("dispatched")
    }
  """

  private val user = "Demo.kt" to """
    package demo
    var calls = 0
    fun double(n: Int): Int = n * 2
    fun greet(name: String): String = "hi ${'$'}name"
    fun bump() { calls += 1 }
    fun makeRunner(): Runnable = object : Runnable { override fun run() { calls += 10 } }
    fun adder(n: Int): (Int) -> Int = { it + n }
    fun nested(): () -> Runnable = { object : Runnable { override fun run() { calls += 100 } } }
    inline fun runInlined(block: () -> Int): Int { val r = object : Runnable { override fun run() { calls += 1000 } }; r.run(); return block() }
    fun usesInline(n: Int): Int = runInlined { n * 3 }
    tailrec fun down(n: Int, acc: Int = 0): Int = if (n == 0) acc else down(n - 1, acc + 1)
    class Node(val parent: Node?)
    tailrec fun root(node: Node, depth: Int = 0): Node = if (node.parent == null) node else root(node.parent)
    tailrec fun hops(n: Int, k: Int = 1): Int {
      if (n <= 0) return k
      val shallow = if (n == 1) hops(0) else 0
      return hops(n - 1, k + shallow)
    }
    fun String.shout(times: Int = 2): String = this.repeat(times) + "!"
    @JvmInline value class Meters(val v: Int)
    fun grow(m: Meters): Meters = Meters(m.v + 1)
    inline fun <T> viaRunner(crossinline block: () -> T): T {
      var out: T? = null
      val r = object : Runnable { override fun run() { out = block() } }
      r.run()
      @Suppress("UNCHECKED_CAST")
      return out as T
    }
    fun mangled(m: Meters): Int {
      val f: (Int) -> Int = { it + m.v }
      val g = { object : Runnable { override fun run() { calls += m.v } } }
      g().run()
      return viaRunner { f(m.v) }
    }
    object Registry {
      @JvmStatic fun twice(n: Int): Int = n * 2
      fun thrice(n: Int = 3): Int = n * 3
    }
    open class Base { open fun name(): String = "base" }
    class Derived : Base() { override fun name(): String = "derived+" + super.name() }
    class Counter(private val start: Int) {
      private var total = start
      fun add(n: Int): Int { total += n; return total }
      val label: String get() = "c${'$'}total"
    }
  """

  private class Run(val loader: URLClassLoader) {
    private val interpreter = loader.loadClass("com.skydoves.compose.hotswan.interpreter.runtime.Interpreter")
    var ready: Boolean
      get() = interpreter.getField("ready").getBoolean(null)
      set(v) = interpreter.getField("ready").setBoolean(null, v)

    @Suppress("UNCHECKED_CAST")
    val dispatched: List<String> get() = interpreter.getField("dispatched").get(null) as List<String>

    fun top(name: String, vararg args: Any?): Any? {
      val facade = loader.loadClass("demo.DemoKt")
      return facade.methods.single { it.name == name }.invoke(null, *args)
    }

    fun counter(start: Int): Any = loader.loadClass("demo.Counter").getConstructor(Int::class.javaPrimitiveType).newInstance(start)
  }

  private fun compileAndLoad(dir: String, runtime: Pair<String, String>, keep: Boolean = true, objects: Boolean = false): Run {
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder(dir),
      sources = mapOf(runtime.first to runtime.second.trimIndent(), user.first to user.second.trimIndent()),
      keepCompiledBodies = keep,
      instrumentObjects = objects,
      // The stand-in runtime compiles with the plugin here; instrumented as an object, its own `dispatchReady`
      // would call itself. The real runtime is never compiled with the plugin.
      excludePatterns = listOf("com.skydoves.compose.hotswan.interpreter.runtime.**"),
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    assertTrue("the plugin rewrote the module", r.emittedClassInternalNames().contains("demo/Counter_INTERP"))
    return Run(URLClassLoader(arrayOf(r.classesDir.toURI().toURL()), javaClass.classLoader))
  }

  @Test
  fun `with no dispatcher a rewritten method runs as compiled`() {
    val run = compileAndLoad("notready", readyRuntime)
    run.ready = false
    assertEquals(14, run.top("double", 7))
    assertEquals("hi ann", run.top("greet", "ann"))
    run.top("bump")
    assertEquals("a Unit body ran exactly once", 1, run.top("getCalls"))
    val c = run.counter(10)
    assertEquals(13, c.javaClass.getMethod("add", Int::class.javaPrimitiveType).invoke(c, 3))
    assertEquals("c13", c.javaClass.getMethod("getLabel").invoke(c))
    assertEquals("nothing may reach the dispatcher", emptyList<String>(), run.dispatched)
  }

  @Test
  fun `classes and lambdas of a kept body carry the twin's suffix, and still work`() {
    val dir = tmp.newFolder("names")
    val r = InProcessKotlinCompiler.compile(
      workDir = dir,
      sources = mapOf(readyRuntime.first to readyRuntime.second.trimIndent(), user.first to user.second.trimIndent()),
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    val names = r.emittedClassInternalNames()
    assertTrue("the anonymous object of the kept body is the twin's: $names", "demo/DemoKt\$makeRunner\$hotswanCompiled\$1" in names)
    assertTrue("the sibling keeps its own: $names", "demo/DemoKt_INTERP\$makeRunner\$1" in names)
    assertFalse("no unmarked copy, which the build could not tell from live code: $names", "demo/DemoKt\$makeRunner\$1" in names)
    assertTrue("a class inside a lambda of the kept body is marked too: $names", "demo/DemoKt\$nested\$hotswanCompiled\$1\$1" in names)
    assertTrue("the sibling keeps its own: $names", "demo/DemoKt_INTERP\$nested\$1\$1" in names)
    assertFalse("no unmarked copy: $names", "demo/DemoKt\$nested\$1\$1" in names)
    // A value-class parameter mangles the twin (`mangled$hotswanCompiled-<hash>`), and an inlined copy takes the
    // mangled spelling; the Gradle side's `ClassFileAsmUtils.isCompiledFallbackClass` must read these as the twin's.
    val inlined = names.filter { "\$\$inlined\$viaRunner" in it }
    assertEquals(
      "the kept body's inlined copy carries the mangled twin name, the sibling's its own: $names",
      listOf("demo/DemoKt\$mangled\$hotswanCompiled-", "demo/DemoKt_INTERP\$mangled-"),
      inlined.map { it.substringBefore('-') + "-" },
    )
    assertTrue("a class in a lambda of a mangled twin: $names", "demo/DemoKt\$mangled\$hotswanCompiled\$g\$1\$1" in names)

    val run = Run(URLClassLoader(arrayOf(r.classesDir.toURI().toURL()), javaClass.classLoader))
    val facade = run.loader.loadClass("demo.DemoKt")
    val twin = facade.declaredMethods.single { it.name == "makeRunner\$hotswanCompiled" }
    assertTrue("the twin is private", java.lang.reflect.Modifier.isPrivate(twin.modifiers))
    val methods = facade.declaredMethods.map { it.name }
    // The backend spells `$` as `_` in a lambda body's method name.
    assertTrue("the lambda body lowers inside the twin: $methods", methods.any { it.startsWith("adder_hotswanCompiled\$lambda") })
    assertFalse("and nowhere else: $methods", methods.any { it.startsWith("adder\$lambda") })
    assertTrue("a mangled twin's lambdas spell `-` as `_` too: $methods", methods.any { it.startsWith("mangled_hotswanCompiled_") && "\$lambda\$" in it })
    assertTrue("the mangled twin: $methods", methods.any { it.startsWith("mangled\$hotswanCompiled-") })

    run.ready = false
    (run.top("makeRunner") as Runnable).run()
    assertEquals(10, run.top("getCalls"))
    @Suppress("UNCHECKED_CAST")
    assertEquals(12, (run.top("adder", 5) as (Int) -> Int)(7))
    @Suppress("UNCHECKED_CAST")
    (run.top("nested") as () -> Runnable)().run()
    assertEquals(110, run.top("getCalls"))
    assertEquals(12, run.top("usesInline", 4))
    assertEquals(1110, run.top("getCalls"))
    val mangled = facade.methods.single { it.name.startsWith("mangled-") }
    assertEquals("a mangled twin with a lambda, an object in a lambda and an inlined copy", 8, mangled.invoke(null, 4))
    assertEquals(1114, run.top("getCalls"))
    assertEquals("nothing may reach the dispatcher", emptyList<String>(), run.dispatched)
  }

  @Test
  fun `shapes whose call into the twin is easy to get wrong run as compiled`() {
    val run = compileAndLoad("shapes", readyRuntime, objects = true)
    run.ready = false
    val facade = run.loader.loadClass("demo.DemoKt")
    assertEquals("an extension with its default argument", "abab!", facade.getMethod("shout\$default", String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Any::class.java).invoke(null, "ab", 0, 1, null))
    assertEquals("an extension with every argument", "ababab!", facade.getMethod("shout", String::class.java, Int::class.javaPrimitiveType).invoke(null, "ab", 3))
    val grow = facade.methods.single { it.name.startsWith("grow") }
    assertEquals("a value class in and out, erased to its Int", 5, grow.invoke(null, 4))
    val registry = run.loader.loadClass("demo.Registry")
    assertEquals("a @JvmStatic object member", 14, registry.getMethod("twice", Int::class.javaPrimitiveType).invoke(null, 7))
    val instance = registry.getField("INSTANCE").get(null)
    assertEquals("an object member through its default", 9, registry.getMethod("thrice\$default", registry, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Any::class.java).invoke(null, instance, 0, 1, null))
    val derived = run.loader.loadClass("demo.Derived").getConstructor().newInstance()
    assertEquals("an override calling super", "derived+base", derived.javaClass.getMethod("name").invoke(derived))
    assertEquals("nothing may reach the dispatcher", emptyList<String>(), run.dispatched)
    // Non-vacuity: each shape above was rewritten, so the call went through its twin.
    fun twins(c: Class<*>) = c.declaredMethods.map { it.name }.filter { it.contains("\$hotswanCompiled") }.sorted()
    assertEquals(listOf("grow\$hotswanCompiled", "shout\$hotswanCompiled"), twins(facade).filter { it.startsWith("grow") || it.startsWith("shout") }.map { it.substringBefore('-') })
    assertEquals(listOf("thrice\$hotswanCompiled", "twice\$hotswanCompiled"), twins(registry))
    assertEquals(listOf("name\$hotswanCompiled"), twins(derived.javaClass))
    // The twins are private, so none overrides another or is reached from outside its class. A tailrec twin keeps
    // its defaults, so the backend adds its `$default` stub, static and synthetic like any private function's.
    for (c in listOf(facade, registry, derived.javaClass)) {
      for (m in c.declaredMethods.filter { it.name.contains("\$hotswanCompiled") }) {
        if (m.name.endsWith("\$default")) {
          assertTrue("${c.name}.${m.name} is a static synthetic stub", java.lang.reflect.Modifier.isStatic(m.modifiers) && m.isSynthetic)
          continue
        }
        assertTrue("${c.name}.${m.name} is private", java.lang.reflect.Modifier.isPrivate(m.modifiers))
      }
    }
  }

  @Test
  fun `a tailrec function still loops in its twin`() {
    val run = compileAndLoad("tailrec", readyRuntime)
    run.ready = false
    val facade = run.loader.loadClass("demo.DemoKt")
    assertTrue("rewritten, so the call goes through the twin", facade.declaredMethods.any { it.name == "down\$hotswanCompiled" })
    // Deep enough to overflow a default thread stack if each level re-entered `down` and its guard.
    assertEquals(200_000, facade.getMethod("down", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(null, 200_000, 0))
  }

  /**
   * A self-call that leaves a defaulted argument out. The twin used to drop its defaults, so retargeting such a
   * call at it failed the build in `TailrecLowering` (tail call) or in the default-argument lowering (non-tail call).
   * The chain is deep enough that a twin calling back through [root]'s guard instead of looping would overflow.
   */
  @Test
  fun `a tailrec self-call that leaves a default out compiles and still loops in its twin`() {
    val run = compileAndLoad("tailrecdefault", readyRuntime)
    run.ready = false
    val facade = run.loader.loadClass("demo.DemoKt")
    val node = run.loader.loadClass("demo.Node")
    val ctor = node.getConstructor(node)
    val head = ctor.newInstance(null)
    var leaf = head
    repeat(200_000) { leaf = ctor.newInstance(leaf) }
    assertTrue(head === facade.getMethod("root", node, Int::class.javaPrimitiveType).invoke(null, leaf, 0))
    val hops = facade.getMethod("hops", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
    assertEquals("the non-tail `hops(0)` reads the default k = 1", 2, hops.invoke(null, 5, 1))
    assertEquals(2, hops.invoke(null, 200_000, 1))
  }

  @Test
  fun `the twins compile to the same bytes every time`() {
    // A warm daemon compiles in one JVM; an identity-ordered map appended the twins in a different order each time.
    val outputs = (1..3).map { i ->
      val r = InProcessKotlinCompiler.compile(
        workDir = tmp.newFolder("same$i"),
        sources = mapOf(readyRuntime.first to readyRuntime.second.trimIndent(), user.first to user.second.trimIndent()),
      )
      assertTrue("compile must succeed: ${r.messages}", r.success)
      listOf("demo/DemoKt", "demo/Counter", "demo/Registry").associateWith { java.io.File(r.classesDir, "$it.class").readBytes().toList() }
    }
    assertTrue("twins were emitted", outputs.first().getValue("demo/DemoKt").size > 0)
    assertEquals(outputs[0], outputs[1])
    assertEquals(outputs[0], outputs[2])
  }

  @Test
  fun `with a dispatcher every rewritten method dispatches, and its compiled body does not run`() {
    val run = compileAndLoad("ready", readyRuntime)
    run.ready = true
    assertEquals(-1, run.top("double", 7))
    assertEquals("dispatched", run.top("greet", "ann"))
    run.top("bump")
    val c = run.counter(10)
    assertEquals(-1, c.javaClass.getMethod("add", Int::class.javaPrimitiveType).invoke(c, 3))
    assertEquals(
      listOf("demo/DemoKt.double(I)I", "demo/DemoKt.greet(Ljava/lang/String;)Ljava/lang/String;", "demo/DemoKt.bump()V", "demo/Counter.add(I)I"),
      run.dispatched,
    )
    run.ready = false
    assertEquals("the compiled Unit body must not run after a dispatch", 0, run.top("getCalls"))
  }

  @Test
  fun `an older runtime without dispatchReady keeps the stub alone`() {
    val run = compileAndLoad("old", oldRuntime)
    try {
      run.top("double", 7)
      fail("the stub must dispatch, and this runtime's dispatch throws")
    } catch (e: InvocationTargetException) {
      assertEquals("dispatched", e.targetException.message)
    }
  }

  @Test
  fun `the switch off restores stub-only bodies`() {
    val run = compileAndLoad("off", readyRuntime, keep = false)
    run.ready = false
    assertEquals("stub-only: dispatches regardless of readiness", -1, run.top("double", 7))
    assertFalse(run.dispatched.isEmpty())
  }
}
