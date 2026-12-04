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
 * The producer half of sibling nested-class naming. The split leaves a member native (suspend, generic, inline) or
 * keeps a part of a member on the owning class (its default arguments, the field initializers it copies) while the
 * `_INTERP` sibling copies the rest. Kotlin numbers local classes per function or property name, so the owning class
 * and the sibling each emit a class with the same tail: `Gen$token$1` (the private suspend overload's continuation)
 * and `Gen_INTERP$token$1` (the public overload's lambda).
 *
 * This compiler is not where the naming is resolved; the build names those classes (`BytecodeExtractorTask`), and
 * `SiblingNestedClassNamingTest` in `:interpreter-compiler-gradle` pins that the names it ships stay apart. This test
 * pins the other half with the real ClassSplitter: each channel still produces a same-tail pair, so the naming there
 * stays necessary and its fixture describes compiler output rather than an imagined shape.
 */
class SiblingNestedClassNameProducerTest {

  @get:Rule val tmp = TemporaryFolder()

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """.trimIndent()

  private val shapes = """
    package d1

    import kotlin.coroutines.resume
    import kotlin.coroutines.suspendCoroutine

    suspend fun pause(): Unit = suspendCoroutine { it.resume(Unit) }

    // A public overload whose body builds a suspend lambda, beside a private suspend overload (left native).
    class Gen {
      fun token(id: String): Any = suspend { token(id, false) }

      private suspend fun token(id: String, force: Boolean): String {
        pause()
        return "tok-${'$'}id-${'$'}force"
      }
    }

    // A generic overload (left native) beside one the split copies.
    class Fav {
      fun <T> add(x: T): Any = suspend { "generic ${'$'}x" }

      fun add(x: Int): Any = suspend { "int ${'$'}x" }
    }

    // No overload: the default argument's lambda stays on the owner, the copied body builds another.
    class Defaults {
      fun go(block: suspend () -> Unit = { pause() }): Any = suspend { block() }
    }

    // An inline overload (left native) beside one the split copies.
    class Inl {
      inline fun fire(crossinline f: () -> Unit): Any = suspend { f() }

      fun fire(x: Int): Any = suspend { x }
    }

    // A field initializer the sibling copies, inlining a function that regenerates an anonymous class.
    abstract class TypeRef<T>

    inline fun <reified T> typeRef(): TypeRef<T> = object : TypeRef<T>() {}

    class Fields {
      private val t = typeRef<String>()

      fun use(): Any = t
    }

    // Control: the suspend function has a name of its own.
    class GenControl {
      fun token(id: String): Any = suspend { tokenImpl(id, false) }

      private suspend fun tokenImpl(id: String, force: Boolean): String {
        pause()
        return "tok-${'$'}id-${'$'}force"
      }
    }
  """.trimIndent()

  @Test fun `each channel emits a nested sibling class whose tail the owner also emits`() {
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder("d1"),
      sources = mapOf("Interpreter.kt" to interpreterStub, "Shapes.kt" to shapes),
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    val names = r.emittedClassInternalNames().toSet()

    // A nested class of a genuine sibling: `X_INTERP$tail` whose owner `X` is in the same output.
    val nested = names.filter { "_INTERP$" in it && it.substringBefore("_INTERP$") in names }
    assertTrue("examined no nested sibling class; emitted = $names", nested.isNotEmpty())
    val sameTail = nested.filter { it.replaceFirst("_INTERP$", "$") in names }
    assertEquals(
      "owners whose sibling and native code both emit `<Owner>\$<tail>`; emitted = $names",
      setOf("d1/Gen", "d1/Fav", "d1/Defaults", "d1/Inl", "d1/Fields"),
      sameTail.mapTo(HashSet()) { it.substringBefore("_INTERP$") },
    )
    assertTrue("the control's sibling lambda must exist", nested.any { it.startsWith("d1/GenControl_INTERP$") })
  }
}
