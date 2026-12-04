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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.IdentityHashMap

/**
 * **A scoped replace carries a registry only when its keys say which state each value belongs to.**
 *
 * Carrying every registry lets a state inserted above a form move a typed value into a different field, and
 * without typed keys the shuffled value types can crash the app. A [TypedStateKey] is the state's group, name
 * and type, so a registry holding one (an app with the typed state) is carried, whole: a lazy list's item states live
 * inside its default-keyed `SaveableStateHolder`. A registry without one is keyed by position and starts over.
 */
class TypedStateKeyCarryTest {

  private val group = -1_862_870_799
  private val stringFp = 649_072_000
  private val intFp = 649_072_038

  @Test
  fun `a typed key is told apart from a default and a user key`() {
    assertTrue(TypedStateKey.isTyped(TypedStateKey.of(group, "usernameInput\$delegate".hashCode(), stringFp)))
    assertFalse("a default rememberSaveable key is the group's hash in base 36", TypedStateKey.isTyped(group.toString(36)))
    assertFalse(TypedStateKey.isTyped("mine"))
  }

  @Test
  fun `a key is the group, the name and the type`() {
    val username = TypedStateKey.of(group, "usernameInput\$delegate".hashCode(), stringFp)
    assertEquals(username, TypedStateKey.of(group, "usernameInput\$delegate".hashCode(), stringFp))
    assertNotEquals("another name", username, TypedStateKey.of(group, "roomCodeInput\$delegate".hashCode(), stringFp))
    assertNotEquals("another type", username, TypedStateKey.of(group, "usernameInput\$delegate".hashCode(), intFp))
    assertNotEquals("another group", username, TypedStateKey.of(group + 1, "usernameInput\$delegate".hashCode(), stringFp))
  }

  @Test
  fun `a registry holding a typed key is carried whole, one without is not`() {
    val typed = TypedStateKey.of(group, "usernameInput\$delegate".hashCode(), stringFp)
    val lazyHolder = group.toString(36)
    val typedRegistry = Any()
    val saved = IdentityHashMap<Any, Map<String, List<Any?>>>().apply {
      put(typedRegistry, mapOf(typed to listOf("hotswan"), lazyHolder to listOf("item states")))
      put(Any(), mapOf("-3k9x2" to listOf(false), "-3k9x2b" to listOf("positional")))
    }
    val only = SaveableRegistryInjector.Captured(saved, registryCount = 2, holdersSeen = 3).onlyRegistriesWith(TypedStateKey::isTyped)

    assertEquals("only the typed registry", listOf(typedRegistry), only.implToSaved.keys.toList())
    assertEquals("and all of it: the lazy list's holder rides with the typed key", 2, only.keyCount)
  }
}
