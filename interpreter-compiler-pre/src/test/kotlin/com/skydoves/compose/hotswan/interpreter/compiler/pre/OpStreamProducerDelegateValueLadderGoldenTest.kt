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

import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A delegated local's initializer is read through the value ladder, so a delegate converts whenever its `getValue` is
 * `State.getValue`, a `var`'s `setValue` is `MutableState`'s, and the initializer pushes. This covers shapes like
 * `var firstScrollPerformed by rememberSaveable(isSearch, searchQuery) { … }` and
 * `val computedDayIndex by derivedStateOf { … }`, which convert as delegates just as the same calls convert as plain
 * locals. Real Compose plugin; the saveable package is a stub, as in [OpStreamProducerRememberDelegateGoldenTest].
 */
class OpStreamProducerDelegateValueLadderGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val saveableStub = """
    package androidx.compose.runtime.saveable

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.remember

    interface Saver<Original, Saveable : Any>
    private object AutoSaver : Saver<Any?, Any>
    @Suppress("UNCHECKED_CAST")
    fun <T> autoSaver(): Saver<T, Any> = AutoSaver as Saver<T, Any>

    @Composable
    fun <T : Any> rememberSaveable(
      vararg inputs: Any?,
      saver: Saver<T, out Any> = autoSaver(),
      key: String? = null,
      init: () -> T,
    ): T = remember { init() }

    @Composable
    fun <T : Any> rememberSaveable(
      vararg inputs: Any?,
      init: () -> T,
    ): T = remember { init() }
  """

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.derivedStateOf
    import androidx.compose.runtime.getValue
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.setValue
    import androidx.compose.runtime.saveable.rememberSaveable
    import kotlin.reflect.KProperty

    @Composable fun Label(text: String) { }
    @Composable fun Button(onClick: () -> Unit, label: String) { }

    // A keyed rememberSaveable `var`, read in a condition, written from a lambda.
    @Composable fun KeyedVarHost(a: Int, b: String) {
      var done by rememberSaveable(a, b) { mutableStateOf(false) }
      if (!done) {
        Button(onClick = { done = true }, label = "go")
      }
    }

    // A plain factory delegate.
    @Composable fun DerivedHost(n: Int) {
      val doubled by derivedStateOf { n * 2 }
      Label(doubled.toString())
    }

    class Box(val v: Int) {
      operator fun getValue(thisRef: Any?, property: KProperty<*>): Int = v
    }

    @Composable fun ForeignDelegateHost() {
      val x by Box(1)
      Label(x.toString())
    }

    // A body-position write still refuses at that statement.
    @Composable fun BodyWriteHost(a: Int) {
      var n by rememberSaveable(a) { mutableStateOf(0) }
      n = a
      Label(n.toString())
    }
  """

  // A `var` whose `setValue` is not the compose-runtime one: its writes would run code the stream cannot reproduce.
  private val foreignSetter = """
    package demo2

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.MutableState
    import androidx.compose.runtime.getValue
    import androidx.compose.runtime.mutableStateOf
    import kotlin.reflect.KProperty

    operator fun <T> MutableState<T>.setValue(thisRef: Any?, property: KProperty<*>, value: T) {
      this.value = value
    }

    @Composable fun Label2(text: String) { }

    @Composable fun ForeignSetterHost() {
      var n by mutableStateOf(0)
      Label2(n.toString())
    }
  """

  private fun compiled(): String {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("delegate-ladder"),
      moduleName = "pre-delegate-ladder",
      sources = mapOf("Saveable.kt" to saveableStub, "Screen.kt" to fixture, "Setter.kt" to foreignSetter),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return r.opStreamManifest.readText() + "\n=== exclusions ===\n" + r.producerExclusions.readText()
  }

  /** [key]'s manifest entry, its nested consts included (up to the next entry). */
  private fun stream(text: String, key: String): String {
    val start = text.indexOf("\"funKey\": ${key.hashCode()},")
    if (start < 0) error("no stream for $key in $text")
    val next = text.indexOf("\"funKey\":", start + 1)
    return text.substring(start, if (next < 0) text.length else next)
  }

  @Test
  fun `a keyed rememberSaveable var converts with its keys threaded and its setter bound`() {
    val text = compiled()
    val s = stream(text, "demo.KeyedVarHost(kotlin.Int,kotlin.String)")
    val id = "androidx.compose.runtime.saveable.rememberSaveable(kotlin.Array,kotlin.Function0)".hashCode()
    // Source order: the `inputs` list (op-35), then `init` as data (op-47), into the arg-carrying op-14, stored.
    assertTrue(
      "both keys ride one list into the arg-carrying op-14; $s",
      Regex("8, 0, 8, 1, 35, 2, 47, \\d+, 0, 0, 14, $id, 2, 15, \\d+").containsMatchIn(s),
    )
    assertTrue("the read hops State.value; $s", s.contains("androidx.compose.runtime.State.value".hashCode().toString()))
    assertTrue(
      "the lambda's write is MutableState's setter on that slot; $s",
      s.contains("androidx.compose.runtime.MutableState.value=".hashCode().toString()),
    )
  }

  @Test
  fun `a derivedStateOf delegate converts through its registered factory`() {
    val text = compiled()
    val s = stream(text, "demo.DerivedHost(kotlin.Int)")
    val id = "androidx.compose.runtime.derivedStateOf(kotlin.Function0)".hashCode()
    assertTrue("the factory call, then the slot; $s", Regex("13, $id, 1, 15, \\d+").containsMatchIn(s))
  }

  @Test
  fun `a foreign getValue or setValue and a body-position write still refuse, each named`() {
    val text = compiled()
    assertTrue(
      "ForeignDelegateHost: $text",
      Regex("ForeignDelegateHost[^}]*its `getValue` is not the compose-runtime `State.getValue`").containsMatchIn(text),
    )
    assertTrue(
      "ForeignSetterHost: $text",
      Regex("ForeignSetterHost[^}]*its `setValue` is not the compose-runtime `MutableState.setValue`").containsMatchIn(text),
    )
    assertTrue(
      "BodyWriteHost stays uncovered: $text",
      Regex("\"key\": \"demo\\.BodyWriteHost\\(kotlin\\.Int\\)\"[^}]*\"covered\": false").containsMatchIn(text),
    )
  }
}
