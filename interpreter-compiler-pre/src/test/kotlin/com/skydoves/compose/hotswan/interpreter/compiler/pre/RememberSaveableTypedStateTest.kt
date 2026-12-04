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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A user `rememberSaveable` carries its state type in its inputs and its key.
 *
 * Without that, `rememberSaveable { mutableStateOf("abc") }` edited to `{ mutableIntStateOf(7) }` and reloaded would
 * keep its holder, and the new code would cast the old `String` state (`ClassCastException`). The pass gives each such
 * call its type's fingerprint as one more input (a holder whose inputs moved re-initializes) and
 * `hotswanStateKey(ordinal, fp)` as its key, moving a call that bound an overload without `key` onto the one with it.
 * The runtime functions are declared in the fixture, as the app's `interpreter-runtime` declares them.
 */
class RememberSaveableTypedStateTest {

  private val runtime = """
    package com.skydoves.compose.hotswan.interpreter.runtime

    import androidx.compose.runtime.Composable

    @Composable fun hotswanStateKey(ordinal: Int, fp: Int): String? = null
    fun hotswanStateInput(fp: Int): Any = fp
  """.trimIndent()

  private val screen = """
    import androidx.compose.runtime.getValue
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.saveable.autoSaver
    import androidx.compose.runtime.saveable.rememberSaveable
    import androidx.compose.runtime.setValue

    fun typeString() = rememberSaveable { mutableStateOf("abc") }
    fun typeStringEdited() = rememberSaveable { mutableStateOf("xyz") }
    fun typeInt() = rememberSaveable { mutableStateOf(7) }
    fun withInput(k: Int) = rememberSaveable(k) { mutableStateOf("abc") }
    fun withSaver() = rememberSaveable(saver = autoSaver<String>()) { "x" }
    fun userKeyed() = rememberSaveable(key = "mine") { mutableStateOf("abc") }
    fun siblings(): Any {
      val a = rememberSaveable { mutableStateOf(1) }
      val b = rememberSaveable { mutableStateOf("b") }
      return listOf(a, b)
    }
    fun inserted(): Any {
      val above = rememberSaveable { mutableStateOf("x") }
      val a = rememberSaveable { mutableStateOf(1) }
      val b = rememberSaveable { mutableStateOf("b") }
      return listOf(above, a, b)
    }
    fun delegated(): Int {
      var count by rememberSaveable { mutableStateOf(0) }
      count += 1
      return count
    }
  """.trimIndent()

  private fun workDir(name: String): File =
    File("build/typed-saveable-test/$name-${System.nanoTime()}").apply {
      deleteRecursively()
      mkdirs()
    }

  private fun compile(name: String, withRuntime: Boolean = true, pass: Boolean = true): PreInProcessCompiler.Result {
    val sources = mapOf("Screen.kt" to screen) + if (withRuntime) mapOf("TypedStateRuntime.kt" to runtime) else emptyMap()
    return PreInProcessCompiler.compile(workDir(name), sources, promote = false, typedSaveable = pass).also {
      // The harness's exit code alone does not see a frontend error.
      assertTrue("compile failed: ${it.messages}", it.success && it.messages.none { m -> m.startsWith("ERROR") })
    }
  }

  @Test
  fun `each call carries its type's fingerprint as an input and in its key`() {
    val r = compile("typed")
    val typed = listOf("typeString", "typeStringEdited", "typeInt", "withInput", "withSaver")
    val fp = typed.associateWith { fn ->
      val input = r.intArgsOf(fn, "hotswanStateInput")
      assertEquals("$fn: one input fingerprint", 1, input.size)
      assertEquals("$fn: an unnamed call's slot is its place, and the same fingerprint", listOf("#0".hashCode()) + input, r.intArgsOf(fn, "hotswanStateKey"))
      assertEquals("$fn: bound to the overload with a key", "inputs,saver,key,init", r.saveableShapeIn(fn)?.params)
      assertTrue("$fn: its key is filled", r.saveableShapeIn(fn)!!.keyFilled)
      input.single()
    }
    assertEquals("a value edit keeps the fingerprint", fp["typeString"], fp["typeStringEdited"])
    assertNotEquals("String and Int differ", fp["typeString"], fp["typeInt"])
    assertEquals("an input of the user's stays, the type's is added", PreInProcessCompiler.InputsShape(2, false), r.inputsShapeIn("withInput"))
    assertTrue("a given saver is passed on", r.saveableShapeIn("withSaver")!!.saverFilled)
    assertFalse("a defaulted saver stays defaulted", r.saveableShapeIn("typeString")!!.saverFilled)
    assertEquals(
      "siblings: each named state's slot is its name, with its own type",
      listOf("a".hashCode(), fp.getValue("typeInt"), "b".hashCode(), fp.getValue("typeString")),
      r.intArgsOf("siblings", "hotswanStateKey"),
    )
  }

  /**
   * With slots counted per call, a state inserted above a form would move one field's typed value into another field
   * across a scoped replace. A named state keeps its slot whatever is above it.
   */
  @Test
  fun `a state inserted above keeps every named state's slot`() {
    val r = compile("inserted")
    val siblings = r.intArgsOf("siblings", "hotswanStateKey")
    val inserted = r.intArgsOf("inserted", "hotswanStateKey")
    assertEquals("above, then a and b exactly as without it", listOf("above".hashCode()), inserted.take(1))
    assertEquals(siblings, inserted.drop(2))
  }

  @Test
  fun `a delegated state's slot is its delegate's name`() {
    val r = compile("delegated")
    assertEquals("count\$delegate".hashCode(), r.intArgsOf("delegated", "hotswanStateKey").first())
  }

  @Test
  fun `a call with the user's own key is left as written`() {
    val r = compile("user-key")
    assertFalse("hotswanStateKey" in r.calleesIn("userKeyed"))
    assertFalse("hotswanStateInput" in r.calleesIn("userKeyed"))
    assertEquals("no input added", null, r.inputsShapeIn("userKeyed"))
    assertTrue("its own key stays", r.saveableShapeIn("userKeyed")!!.keyFilled)
  }

  @Test
  fun `without the runtime functions, or with the pass off, nothing changes`() {
    for ((label, r) in listOf("no runtime" to compile("no-runtime", withRuntime = false), "pass off" to compile("off", pass = false))) {
      for (fn in listOf("typeString", "typeInt", "siblings")) {
        assertFalse("$label: $fn gets no key", "hotswanStateKey" in r.calleesIn(fn))
        assertFalse("$label: $fn gets no input", "hotswanStateInput" in r.calleesIn(fn))
      }
      assertEquals("$label: the overload the user's call bound", "inputs,init", r.saveableShapeIn("typeString")?.params)
    }
  }
}
