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

import androidx.compose.runtime.Composer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Registry plumbing for registered calls: [HotSwanFunctionRegistry] and [HotSwanValueExitRegistry] follow
 * the [HotSwanExitRegistry] CoW/CAS map contract (register → lookup → isRegistered → clear, idempotent
 * re-register, last-write-wins replacement), the shapes the compiler-generated per-module registrar emits
 * `register` calls against (`HotSwanFunctionRegistry.register(<id>) { args -> Modifier.padding(…) }` /
 * `HotSwanValueExitRegistry.register(<id>) { args, c, changed -> target(args…, c, changed) }`). Same shape
 * as [ValueOpsRegistryTest].
 */
class RegisteredCallOpsRegistryTest {

  private val fnId = 0xF13A
  private val valueId = 0xE14B

  @BeforeTest
  fun setUp() {
    HotSwanFunctionRegistry.clear()
    HotSwanValueExitRegistry.clear()
  }

  @AfterTest
  fun tearDown() {
    HotSwanFunctionRegistry.clear()
    HotSwanValueExitRegistry.clear()
  }

  @Test
  fun functionRegistryBehavesAsAMap() {
    assertFalse(HotSwanFunctionRegistry.isRegistered(fnId))
    assertNull(HotSwanFunctionRegistry.lookup(fnId))

    // A Modifier-factory-like closure: args[0] is the receiver (the extension-function convention).
    val fn: (Array<Any?>) -> Any? = { args -> "${args[0]}.padding(${args[1]})" }
    HotSwanFunctionRegistry.register(fnId, fn)
    assertTrue(HotSwanFunctionRegistry.isRegistered(fnId))
    assertSame(fn, HotSwanFunctionRegistry.lookup(fnId))

    // Idempotent: a registrar firing twice (a warm restart re-running the aggregator) is a no-op.
    HotSwanFunctionRegistry.register(fnId, fn)
    assertSame(fn, HotSwanFunctionRegistry.lookup(fnId))

    // The registered closure is the one applied (compile-time-resolved call semantics, receiver-first).
    assertEquals("Modifier.padding(8)", HotSwanFunctionRegistry.lookup(fnId)?.invoke(arrayOf("Modifier", 8)))

    // Re-register with a different closure: last write wins (as with HotSwanExitRegistry.register).
    val replacement: (Array<Any?>) -> Any? = { args -> "${args[0]}.clip()" }
    HotSwanFunctionRegistry.register(fnId, replacement)
    assertSame(replacement, HotSwanFunctionRegistry.lookup(fnId))

    // Independent ids coexist.
    val other: (Array<Any?>) -> Any? = { args -> args.size }
    HotSwanFunctionRegistry.register(fnId + 1, other)
    assertSame(replacement, HotSwanFunctionRegistry.lookup(fnId))
    assertSame(other, HotSwanFunctionRegistry.lookup(fnId + 1))

    HotSwanFunctionRegistry.clear()
    assertFalse(HotSwanFunctionRegistry.isRegistered(fnId))
    assertNull(HotSwanFunctionRegistry.lookup(fnId))
    assertNull(HotSwanFunctionRegistry.lookup(fnId + 1))
  }

  @Test
  fun valueExitRegistryBehavesAsAMap() {
    assertFalse(HotSwanValueExitRegistry.isRegistered(valueId))
    assertNull(HotSwanValueExitRegistry.lookup(valueId))

    // The value-returning invoker shape the compiler generates (`return target(args…, c, changed)`); the
    // registry stores and serves it by identity. Invoking it needs a live composer, which
    // [RegisteredCallOpsInterpreterTest] covers.
    val invoker: (Array<Any?>, Composer, Int) -> Any? = { args, _, _ -> "collected:${args.size}" }
    HotSwanValueExitRegistry.register(valueId, invoker)
    assertTrue(HotSwanValueExitRegistry.isRegistered(valueId))
    assertSame(invoker, HotSwanValueExitRegistry.lookup(valueId))

    // Idempotent re-register of the same invoker instance is a no-op.
    HotSwanValueExitRegistry.register(valueId, invoker)
    assertSame(invoker, HotSwanValueExitRegistry.lookup(valueId))

    // Re-register with a different invoker: last write wins.
    val replacement: (Array<Any?>, Composer, Int) -> Any? = { _, _, _ -> "replaced" }
    HotSwanValueExitRegistry.register(valueId, replacement)
    assertSame(replacement, HotSwanValueExitRegistry.lookup(valueId))

    // Independent ids coexist.
    val other: (Array<Any?>, Composer, Int) -> Any? = { _, _, _ -> 42 }
    HotSwanValueExitRegistry.register(valueId + 1, other)
    assertSame(replacement, HotSwanValueExitRegistry.lookup(valueId))
    assertSame(other, HotSwanValueExitRegistry.lookup(valueId + 1))

    HotSwanValueExitRegistry.clear()
    assertFalse(HotSwanValueExitRegistry.isRegistered(valueId))
    assertNull(HotSwanValueExitRegistry.lookup(valueId))
    assertNull(HotSwanValueExitRegistry.lookup(valueId + 1))
  }
}
