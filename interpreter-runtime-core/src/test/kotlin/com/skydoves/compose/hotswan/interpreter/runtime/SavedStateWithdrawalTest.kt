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
package com.skydoves.compose.hotswan.interpreter.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * A reload's saved-state injection does not outlive the reload.
 *
 * A reload captures every saved-state key of the screen (a grid's scroll position among them) and injects them
 * into the registry's `restored` map. If that reload re-creates only the edited item lambda, the grid's key stays
 * there; after the user scrolls on, the next reload that replaces the grid's owner would hand the re-created
 * `rememberSaveable` the earlier position. The withdrawal takes back, after the reload's recompose, every injected
 * key nothing consumed.
 */
class SavedStateWithdrawalTest {

  /** The shape the injector reflects on: `set`/`get`/`remove`, as `androidx.collection.MutableScatterMap` has. */
  class FakeScatterMap {
    val entries = LinkedHashMap<String, Any?>()
    fun set(key: String, value: Any?) { entries[key] = value }
    fun get(key: String): Any? = entries[key]
    fun remove(key: String): Any? = entries.remove(key)
  }

  /** A `SaveableStateRegistryImpl`-shaped registry: the injector writes into its `restored` field. */
  class FakeRegistry(@JvmField var restored: FakeScatterMap?)

  private fun inject(registry: FakeRegistry, saved: Map<String, List<Any?>>): SaveableRegistryInjector.Injection =
    SaveableRegistryInjector.inject(
      SaveableRegistryInjector.Captured(java.util.IdentityHashMap<Any, Map<String, List<Any?>>>().apply { put(registry, saved) }, 1, 1),
    )

  @Test fun `a key the reload did not consume is taken back`() {
    val map = FakeScatterMap()
    val injection = inject(FakeRegistry(map), mapOf("grid" to listOf(listOf(4, 713))))
    assertEquals(1, injection.keyCount)

    assertEquals(1, SaveableRegistryInjector.withdrawUnconsumed(injection))
    assertNull("nothing re-created the grid in this reload, so a later one must not be handed this position", map.get("grid"))
  }

  @Test fun `a key the reload consumed is left alone`() {
    val map = FakeScatterMap()
    val injection = inject(FakeRegistry(map), mapOf("grid" to listOf(listOf(4, 713)), "item" to listOf("x")))
    map.remove("item") // `consumeRestored("item")`: the re-created group took it

    assertEquals(1, SaveableRegistryInjector.withdrawUnconsumed(injection))
    assertFalse(map.entries.containsKey("item"))
    assertFalse(map.entries.containsKey("grid"))
  }

  @Test fun `a value a configuration change left unconsumed is put back`() {
    val pending = listOf("from the last configuration change")
    val map = FakeScatterMap().apply { set("tab", pending) }
    val injection = inject(FakeRegistry(map), mapOf("tab" to listOf("captured by the reload")))

    SaveableRegistryInjector.withdrawUnconsumed(injection)
    assertSame("the key held a value before the reload, and gets that value back", pending, map.get("tab"))
  }

  @Test fun `a key written again after the injection is left alone`() {
    val map = FakeScatterMap()
    val injection = inject(FakeRegistry(map), mapOf("tab" to listOf("captured")))
    val later = listOf("written by someone else")
    map.set("tab", later)

    assertEquals(0, SaveableRegistryInjector.withdrawUnconsumed(injection))
    assertSame(later, map.get("tab"))
  }

  @Test fun `the kill switch leaves every injected value in place`() {
    val before = System.getProperty("hotswan.withdrawInjected")
    System.setProperty("hotswan.withdrawInjected", "false")
    try {
      val map = FakeScatterMap()
      val injection = inject(FakeRegistry(map), mapOf("grid" to listOf(listOf(4, 713))))
      assertEquals(0, SaveableRegistryInjector.withdrawUnconsumed(injection))
      assertEquals(listOf(listOf(4, 713)), map.get("grid"))
    } finally {
      if (before == null) System.clearProperty("hotswan.withdrawInjected") else System.setProperty("hotswan.withdrawInjected", before)
    }
  }
}
