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
import java.lang.reflect.Method

/**
 * Issue #35: a function returning a value class whose constructor is private, declared in ANOTHER module
 * (Compose's `KeyboardType`, `ImeAction`), crashed the build: the class from another module keeps only its non-private
 * constructors in the IR, so the dispatch return bridge found no constructor to call.
 *
 * The value classes live in a separately compiled library on purpose: in the same module the constructor is in the IR
 * and the crash cannot happen. A public-constructor class in the same library is the control that the old bridge still
 * serves it. Every stub is executed against a stand-in interpreter that returns the underlying value, as the real one
 * does; the stand-in's `boxValueClass` boxes with `box-impl`, as the runtime's does (its own test covers the real one).
 */
class ExternalValueClassReturnTest {

  @get:Rule val tmp = TemporaryFolder()

  @Test fun `a value class with a private constructor from another module returns through its box`() {
    val lib = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("lib"),
      moduleName = "vclib",
      sources = mapOf("Lib.kt" to LIB_SRC),
    )
    assertTrue("the library must compile: ${lib.errors}", lib.exitOk)
    val app = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("app"),
      moduleName = "vcapp",
      sources = mapOf("Interpreter.kt" to INTERPRETER_STUB, "App.kt" to APP_SRC),
      hotswanPluginOptions = listOf(
        "dispatchRewriteEnabled=true",
        // The stand-in facade must not be rewritten into a call to itself.
        "excludePatterns=com.skydoves.compose.hotswan.interpreter.runtime.**",
      ),
      extraClasspath = listOf(lib.classesDir),
    )
    assertTrue("the app must compile (it crashed with \"has no primary constructor\"): ${app.errors}", app.exitOk)

    val loader = RealComposeK2Compiler.classLoaderFor(app, listOf(lib.classesDir))
    val interpreter = loader.loadClass("com.skydoves.compose.hotswan.interpreter.runtime.Interpreter")
    val underlying = mapOf("kb" to 3, "name" to "a", "big" to 9L, "open" to 2, "wrap" to 5, "maybeTag" to "t", "keyboardType" to 3, "useKeyboardType" to 3)
    val dispatched = mutableListOf<String>()
    interpreter.getField("handler").set(
      null,
      { _: String, nameAndDesc: String, _: Array<Any?> ->
        dispatched += nameAndDesc
        underlying.entries.first { nameAndDesc.startsWith(it.key + "-") || nameAndDesc.startsWith(it.key + "(") }.value
      },
    )

    val shapes = loader.loadClass("demo.Shapes")
    val receiver = shapes.getDeclaredConstructor().newInstance()
    fun call(owner: Class<*>, name: String, vararg args: Any?): Any? {
      val m: Method = owner.declaredMethods.single { it.name == name || it.name.startsWith("$name-") }
      m.isAccessible = true
      return m.invoke(if (java.lang.reflect.Modifier.isStatic(m.modifiers)) null else receiver, *args)
    }
    assertEquals(3, call(shapes, "kb"))
    assertEquals("a", call(shapes, "name"))
    assertEquals(9L, call(shapes, "big"))
    assertEquals("a value class over another value class, both private", 5, call(shapes, "wrap"))
    assertEquals("a nullable one the JVM passes unboxed", "t", call(shapes, "maybeTag"))
    assertEquals("the control: a public constructor keeps the constructor bridge", 2, call(shapes, "open"))
    val facade = loader.loadClass("demo.AppKt")
    assertEquals("the reporter's snippet", 3, call(facade, "useKeyboardType"))
    assertTrue("every call went through the stand-in, so no compiled body answered: $dispatched", dispatched.size >= 7)
  }

  /**
   * A runtime older than the plugin has no `boxValueClass`: such a function stays native, so the version skew costs it
   * its reload, never the build (an `error()` used to fail the compile).
   */
  @Test fun `a runtime without boxValueClass keeps such a function native`() {
    val lib = RealComposeK2Compiler.compile(workDir = tmp.newFolder("lib"), moduleName = "vclib", sources = mapOf("Lib.kt" to LIB_SRC))
    assertTrue("the library must compile: ${lib.errors}", lib.exitOk)
    val oldRuntime = INTERPRETER_STUB.substringBefore("        fun boxValueClass") + "      }\n    "
    val app = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("app"),
      moduleName = "vcapp",
      sources = mapOf("Interpreter.kt" to oldRuntime, "App.kt" to APP_SRC),
      hotswanPluginOptions = listOf("dispatchRewriteEnabled=true", "excludePatterns=com.skydoves.compose.hotswan.interpreter.runtime.**"),
      extraClasspath = listOf(lib.classesDir),
    )
    assertTrue("the app must compile against the older runtime: ${app.errors}", app.exitOk)
    val loader = RealComposeK2Compiler.classLoaderFor(app, listOf(lib.classesDir))
    // No handler is planted: a rewritten function would dispatch, get `null`, and fail the cast.
    val facade = loader.loadClass("demo.AppKt")
    val m = facade.declaredMethods.single { it.name == "useKeyboardType" || it.name.startsWith("useKeyboardType-") }
    assertEquals("it ran as compiled", 3, m.invoke(null))
  }

  private companion object {
    val LIB_SRC = """
      package lib

      @JvmInline value class Kb private constructor(private val value: Int) {
        companion object { val Number = Kb(3); val Text = Kb(1) }
      }
      @JvmInline value class Name private constructor(private val raw: String) {
        companion object { val A = Name("a") }
      }
      @JvmInline value class Big private constructor(private val raw: Long) {
        companion object { val Max = Big(9L) }
      }
      @JvmInline value class Open(val v: Int)
      @JvmInline value class Wrap private constructor(private val inner: Open) {
        companion object { val W = Wrap(Open(5)) }
      }
      @JvmInline value class TagP private constructor(private val raw: String) {
        companion object { val T = TagP("t") }
      }
    """

    val APP_SRC = """
      package demo

      import lib.Big
      import lib.Kb
      import lib.Name
      import lib.Open
      import lib.TagP
      import lib.Wrap

      class Shapes {
        fun kb(): Kb = Kb.Number
        fun name(): Name = Name.A
        fun big(): Big = Big.Max
        fun open(): Open = Open(2)
        fun wrap(): Wrap = Wrap.W
        fun maybeTag(): TagP? = TagP.T
      }

      private fun keyboardType(isNumeric: Boolean): Kb = if (isNumeric) Kb.Number else Kb.Text

      fun useKeyboardType(): Kb = keyboardType(isNumeric = true)
    """

    val INTERPRETER_STUB = """
      package com.skydoves.compose.hotswan.interpreter.runtime

      object Interpreter {
        @JvmField var handler: ((String, String, Array<Any?>) -> Any?)? = null
        fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? =
          handler?.invoke(internalName, nameAndDesc, args)
        fun boxValueClass(value: Any?, valueClass: kotlin.reflect.KClass<*>): Any? {
          if (value == null || valueClass.java.isInstance(value)) return value
          val box = valueClass.java.declaredMethods.single { it.name == "box-impl" }
          return box.invoke(null, value)
        }
      }
    """
  }
}
