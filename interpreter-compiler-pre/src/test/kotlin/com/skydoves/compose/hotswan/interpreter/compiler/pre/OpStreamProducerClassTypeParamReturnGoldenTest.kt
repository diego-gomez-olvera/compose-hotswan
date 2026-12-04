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
 * A member of a generic class returning the class's type parameter (`Map.get`'s `V?`, `List.get`'s `E`) is a
 * registered call: the registrar's invoker types the call by the erasure, so it returns the value the compiled
 * generic call produces. A function value's `invoke` returns its class's `R` too and stays op-50's, and `let` keeps
 * its own encoding. Real Compose plugin; the `MapData` shapes come from real map and session screens.
 */
class OpStreamProducerClassTypeParamReturnGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable

    class RoomData(val floorIndex: Int)
    class MapData(val rooms: Map<String, RoomData>, val defaultFloorIndex: Int)
    @Composable fun Label(text: String) { }
    @Composable fun Floor(index: Int) { }

    @Composable fun MapGetHost(rooms: Map<String, String>, key: String) { Label(rooms[key] ?: "none") }
    @Composable fun ListGetHost(items: List<String>) { Label(items[0]) }
    @Composable fun LetGetHost(mapData: MapData, roomName: String?) {
      val room = roomName?.let { mapData.rooms[it] }
      Floor(room?.floorIndex ?: mapData.defaultFloorIndex)
    }
    @Composable fun SafeGetHost(mapData: MapData?, roomName: String) {
      val room = mapData?.rooms?.get(roomName)
      Floor(room?.floorIndex ?: 0)
    }
    @Composable fun InvokeHost(format: (Int) -> String) { Label(format(1)) }
    class Outer<T>(val t: T) { inner class Inner { fun value(): T = t } }
    @Composable fun OuterHost(inner: Outer<String>.Inner) { Label(inner.value()) }
    class Bag<E>(val e: E)
    // Refused by its vararg: a file-private callee is registrable, so its visibility is not the reason.
    fun <E> Bag<E>.peek(vararg skip: Int): E = e
    @Composable fun PrivatePeekHost(bag: Bag<String>) { Label(bag.peek()) }
    @Composable fun Effect(key: Any?, block: suspend () -> Unit) { }
    // The anonymous object declares a class, which op-19 cannot hoist, so op-42's refusal of `peek` stays the record.
    @Composable fun PrivatePeekEffectHost(bag: Bag<String>) { Effect(1) { bag.peek(); object {} } }
  """

  private fun manifestText(): String {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("class-tp-return"),
      moduleName = "pre-class-tp-return",
      sources = mapOf("Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val exclusions = r.opStreamManifest.parentFile.parentFile
      .walkTopDown().firstOrNull { it.name == "op-stream-producer-exclusions.json" }
    return r.opStreamManifest.readText() + "\n=== exclusions ===\n" + (exclusions?.readText() ?: "(none)")
  }

  private fun streamOf(text: String, host: String, paramSig: String): String =
    Regex(
      "\\{[^{]*\"funKey\": ${"demo.$host($paramSig)".hashCode()}.*?(?=\\{[^{]*\"funKey\"|\"reloadableDecls\")",
      RegexOption.DOT_MATCHES_ALL,
    ).find(text)?.value ?: error("no stream for $host in $text")

  private val mapGet = "kotlin.collections.Map.get(?c0)".hashCode()
  private val listGet = "kotlin.collections.List.get(kotlin.Int)".hashCode()
  private val label = "demo.Label(kotlin.String)".hashCode()
  private val floor = "demo.Floor(kotlin.Int)".hashCode()
  private val rooms = "demo.MapData.rooms".hashCode()
  private val floorIndex = "demo.RoomData.floorIndex".hashCode()
  private val defaultFloorIndex = "demo.MapData.defaultFloorIndex".hashCode()

  @Test
  fun `Map get and List get are registered calls`() {
    val text = manifestText()
    val map = streamOf(text, "MapGetHost", "kotlin.collections.Map,kotlin.String")
    assertTrue(
      "`rooms[key] ?: \"none\"`: the receiver and the key, `Map.get` with the class-parameter token, then the elvis; " +
        "stream: $map",
      map.contains("\"ops\": [8, 0, 8, 1, 13, $mapGet, 2, 26, 0, 9, $label, 1]"),
    )
    val list = streamOf(text, "ListGetHost", "kotlin.collections.List")
    assertTrue("`items[0]` calls `List.get`; stream: $list", list.contains("\"ops\": [8, 0, 7, 0, 13, $listGet, 2, 9, $label, 1]"))
  }

  @Test
  fun `a let over a map get and a safe-call map get convert`() {
    val text = manifestText()
    val let = streamOf(text, "LetGetHost", "demo.MapData,kotlin.String")
    assertTrue(
      "`roomName?.let { mapData.rooms[it] }`: the non-null arm binds `it` to slot 1 (let's own encoding, not a " +
        "registered `let`) and calls `Map.get`; stream: $let",
      let.contains(
        "\"ops\": [8, 1, 15, 0, 16, 0, 25, 23, 22, 0, 1, 15, 2, 16, 2, 15, 3, 16, 3, 25, 23, 22, 2, 3, 26, 4, 9, $floor, 1]",
      ) &&
        let.contains("{\"ops\": [16, 0, 15, 1, 8, 0, 11, $rooms, 16, 1, 13, $mapGet, 2], ") &&
        let.contains("{\"ops\": [8, 0, 11, $defaultFloorIndex], "),
    )
    val safe = streamOf(text, "SafeGetHost", "demo.MapData,kotlin.String")
    assertTrue(
      "`mapData?.rooms?.get(roomName)`: two safe calls, the second's non-null arm calls `Map.get`; stream: $safe",
      safe.contains(
        "\"ops\": [8, 0, 15, 0, 16, 0, 25, 23, 22, 0, 1, 15, 1, 16, 1, 25, 23, 22, 2, 3, 15, 2, 16, 2, 15, 3, 16, 3, " +
          "25, 23, 22, 4, 5, 26, 6, 9, $floor, 1]",
      ) &&
        safe.contains("{\"ops\": [16, 1, 8, 1, 13, $mapGet, 2], ") &&
        safe.contains("{\"ops\": [16, 3, 11, $floorIndex], "),
    )
  }

  @Test
  fun `a function value's invoke stays op-50 though it returns its class's parameter`() {
    val text = manifestText()
    val invoke = streamOf(text, "InvokeHost", "kotlin.Function1")
    assertTrue("`format(1)` is op-50, never a registered `Function1.invoke`; stream: $invoke", invoke.contains("\"ops\": [8, 0, 7, 0, 50, 1, 9, $label, 1]"))
  }

  @Test
  fun `an outer class's type parameter is not erased`() {
    val text = manifestText()
    assertTrue(
      "`Outer.Inner.value()` returns the OUTER class's `T`, which the registrar's erasure cannot name; $text",
      text.contains("its return type is a bare type parameter that is neither the callee's nor its class's non-reified one"),
    )
  }

  @Test
  fun `an erasable type parameter return refused for another reason is named by that reason alone`() {
    val text = manifestText()
    assertTrue(
      "`peek` returns its own `E`, which erases, so the refusal is its vararg and nothing else; $text",
      text.contains("callee `demo.peek` has no op encoding (its arguments are all pushable; it has a vararg parameter)"),
    )
    assertTrue(
      "the same callee as a data lambda's statement, named by the plain-call describer; $text",
      text.contains("the callee is refused BEFORE its arguments are ever encoded — `skip` is a VARARG parameter, which no opcode carries\""),
    )
  }
}
