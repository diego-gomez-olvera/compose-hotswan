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
package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.compositionLocalOf
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Registry plumbing for the value ops: [HotSwanCompositionLocalRegistry] and [HotSwanGetterRegistry]
 * follow the [HotSwanExitRegistry] CoW/CAS map contract (register → lookup → isRegistered → clear,
 * idempotent re-register, last-write-wins replacement), the shapes the compiler-generated per-module
 * registrar emits `register` calls against (`HotSwanCompositionLocalRegistry.register(<id>, <LocalX>)` /
 * `HotSwanGetterRegistry.register(<id>) { r -> (r as T).prop }`). Same shape as
 * [ExitRegistryTest.registerLookupClearBehavesAsAMap].
 */
class ValueOpsRegistryTest {

  private val localId = 0x10CA1
  private val getterId = 0x6E7

  @BeforeTest
  fun setUp() {
    HotSwanCompositionLocalRegistry.clear()
    HotSwanGetterRegistry.clear()
  }

  @AfterTest
  fun tearDown() {
    HotSwanCompositionLocalRegistry.clear()
    HotSwanGetterRegistry.clear()
  }

  @Test
  fun compositionLocalRegistryBehavesAsAMap() {
    assertFalse(HotSwanCompositionLocalRegistry.isRegistered(localId))
    assertNull(HotSwanCompositionLocalRegistry.lookup(localId))

    val local = compositionLocalOf { "default" }
    HotSwanCompositionLocalRegistry.register(localId, local)
    assertTrue(HotSwanCompositionLocalRegistry.isRegistered(localId))
    assertSame(local, HotSwanCompositionLocalRegistry.lookup(localId))

    // Idempotent: a registrar firing twice (a warm restart re-running the aggregator) is a no-op.
    HotSwanCompositionLocalRegistry.register(localId, local)
    assertSame(local, HotSwanCompositionLocalRegistry.lookup(localId))

    // Re-register with a different instance: last write wins (as with HotSwanExitRegistry.register).
    val replacement = compositionLocalOf { "replacement" }
    HotSwanCompositionLocalRegistry.register(localId, replacement)
    assertSame(replacement, HotSwanCompositionLocalRegistry.lookup(localId))

    // Independent ids coexist.
    val other = compositionLocalOf { 42 }
    HotSwanCompositionLocalRegistry.register(localId + 1, other)
    assertSame(replacement, HotSwanCompositionLocalRegistry.lookup(localId))
    assertSame(other, HotSwanCompositionLocalRegistry.lookup(localId + 1))

    HotSwanCompositionLocalRegistry.clear()
    assertFalse(HotSwanCompositionLocalRegistry.isRegistered(localId))
    assertNull(HotSwanCompositionLocalRegistry.lookup(localId))
    assertNull(HotSwanCompositionLocalRegistry.lookup(localId + 1))
  }

  @Test
  fun getterRegistryBehavesAsAMap() {
    assertFalse(HotSwanGetterRegistry.isRegistered(getterId))
    assertNull(HotSwanGetterRegistry.lookup(getterId))

    val getter: (Any?) -> Any? = { r -> (r as String).uppercase() }
    HotSwanGetterRegistry.register(getterId, getter)
    assertTrue(HotSwanGetterRegistry.isRegistered(getterId))
    assertSame(getter, HotSwanGetterRegistry.lookup(getterId))

    // Idempotent re-register of the same closure instance is a no-op.
    HotSwanGetterRegistry.register(getterId, getter)
    assertSame(getter, HotSwanGetterRegistry.lookup(getterId))

    // Re-register with a different closure: last write wins.
    val replacement: (Any?) -> Any? = { r -> (r as String).lowercase() }
    HotSwanGetterRegistry.register(getterId, replacement)
    assertSame(replacement, HotSwanGetterRegistry.lookup(getterId))

    // The registered closure is the one applied (compile-time-resolved getter semantics).
    assertTrue(HotSwanGetterRegistry.lookup(getterId)?.invoke("MiXeD") == "mixed")

    HotSwanGetterRegistry.clear()
    assertFalse(HotSwanGetterRegistry.isRegistered(getterId))
    assertNull(HotSwanGetterRegistry.lookup(getterId))
  }
}
