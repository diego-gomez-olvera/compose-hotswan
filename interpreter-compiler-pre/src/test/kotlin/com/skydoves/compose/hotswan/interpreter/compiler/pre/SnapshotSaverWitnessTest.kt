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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The snapshot savers' element-type witness, at the injection site.
 *
 * The two snapshot savers wrap their restore cast in a `try`, so a wrong-shaped payload resets the slot
 * instead of throwing. That cannot catch a wrong-typed one: `saved as List<T>` erases to a checked
 * `as List<*>`, so the elements are never examined. The reload-to-reload skew that produces them is an
 * ordinary edit (`mutableStateListOf<String>()` becomes `mutableStateListOf<Int>()`), and the promoted
 * `rememberSaveable` keeps the same slot, because the promote forwards the original `remember`'s source key
 * (normally `null`), leaving Compose's positional hash, which is not type-derived. Without a witness the
 * previous world's payload lands in the new world's saver, gets planted, and throws `ClassCastException` in
 * the caller's frame on the first frame after the swap. (The map case does not even crash: it plants a
 * wrong-keyed map and every correctly-typed read then returns `null`.)
 *
 * Only the compiler knows `T`, so the pass materialises each element/key/value type as an `X::class`
 * argument the saver checks with `KClass.isInstance`. These tests pin what is emitted: the witness is
 * present, it is derived from the collection's real type arguments, and it is in the parameter order the
 * saver reads (a swapped key/value witness would reset every correct map restore). The runtime half (a
 * mismatched witness resets rather than plants) is pinned on the iOS simulator by `HotSwanSnapshotSaversTest`.
 */
class SnapshotSaverWitnessTest {

  private val snippet = mapOf(
    "Witness.kt" to """
      import androidx.compose.runtime.mutableStateListOf
      import androidx.compose.runtime.mutableStateMapOf
      import androidx.compose.runtime.remember
      import androidx.compose.runtime.saveable.rememberSaveable
      import androidx.compose.runtime.snapshots.SnapshotStateList
      import androidx.compose.runtime.snapshots.SnapshotStateMap

      fun listOfInt(): SnapshotStateList<Int> = remember { mutableStateListOf(1, 2, 3) }
      fun listOfString(): SnapshotStateList<String> = remember { mutableStateListOf("a") }
      fun mapOfStringInt(): SnapshotStateMap<String, Int> = remember { mutableStateMapOf("a" to 1) }
      // Deliberately ASYMMETRIC key/value types: a key/value witness emitted in the wrong ORDER would
      // still be "two witnesses", and would reset every correct restore of this map at runtime.
      fun mapOfLongBoolean(): SnapshotStateMap<Long, Boolean> = remember { mutableStateMapOf(1L to true) }
      // A user-written `rememberSaveable` on the default autoSaver is re-savered by the same path, so
      // it must carry the witness too.
      fun saveableListOfInt(): SnapshotStateList<Int> = rememberSaveable { mutableStateListOf(1) }
      // A NESTED element: the witness is the element's own CLASS (`List`), never its type arguments —
      // a class literal cannot carry them. This is the documented residual, pinned so it stays known.
      fun listOfLists(): SnapshotStateList<List<Int>> = remember { mutableStateListOf(listOf(1)) }
      // A NULLABLE element type is refused before any witness is built (`isPromotableSaveableType`
      // rejects a nullable leaf), which is what makes `isInstance(null) == false` safe in the saver.
      fun nullableElement(): SnapshotStateList<Int?> = remember { mutableStateListOf<Int?>(1, null) }
    """.trimIndent(),
  )

  private val listSaver = "hotswanSnapshotStateListSaver"
  private val mapSaver = "hotswanSnapshotStateMapSaver"

  @Test
  fun everyPromotedSnapshotCollectionCarriesItsElementTypeWitness() {
    val result = PreInProcessCompiler.compile(freshWorkDir("witness"), snippet, promote = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    // The saver is injected and witnessed; a saver with no witness would plant wrong-typed payloads.
    assertTrue(listSaver in result.calleesIn("listOfInt"))
    assertEquals(listOf("kotlin.Int"), result.classArgsOf("listOfInt", listSaver))

    // Derived from the collection's real type argument, not a constant: the same call shape with a
    // different element type must witness that other type.
    assertEquals(listOf("kotlin.String"), result.classArgsOf("listOfString", listSaver))

    // Map: two witnesses, key first then value, the order the saver reads them in.
    assertTrue(mapSaver in result.calleesIn("mapOfStringInt"))
    assertEquals(listOf("kotlin.String", "kotlin.Int"), result.classArgsOf("mapOfStringInt", mapSaver))
    assertEquals(listOf("kotlin.Long", "kotlin.Boolean"), result.classArgsOf("mapOfLongBoolean", mapSaver))

    // The re-savered user-written `rememberSaveable` takes the identical path, so it is witnessed too.
    assertTrue(listSaver in result.calleesIn("saveableListOfInt"))
    assertEquals(listOf("kotlin.Int"), result.classArgsOf("saveableListOfInt", listSaver))

    // The residual, made explicit: a nested element is witnessed by its own class only.
    assertEquals(listOf("kotlin.collections.List"), result.classArgsOf("listOfLists", listSaver))
  }

  @Test
  fun aNullableElementTypeIsRefusedBeforeAWitnessIsEverBuilt() {
    val result = PreInProcessCompiler.compile(freshWorkDir("witness-nullable"), snippet, promote = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    // `isInstance(null)` is false, so a witness for a nullable element would reset every slot that
    // legitimately held a null. It never comes up: the promote refuses the shape one gate earlier and
    // the call stays a plain `remember`. Checked here rather than assumed, because the saver's
    // null-is-skew rule rests on it.
    val callees = result.calleesIn("nullableElement")
    assertTrue("nullableElement must stay a plain remember, saw $callees", "remember" in callees)
    assertFalse("nullableElement must NOT be promoted, saw $callees", "rememberSaveable" in callees)
    assertTrue(result.classArgsOf("nullableElement", listSaver).isEmpty())
  }

  private fun freshWorkDir(name: String): File =
    File("build/promoter-test/$name-${System.nanoTime()}").apply {
      deleteRecursively()
      mkdirs()
    }
}
