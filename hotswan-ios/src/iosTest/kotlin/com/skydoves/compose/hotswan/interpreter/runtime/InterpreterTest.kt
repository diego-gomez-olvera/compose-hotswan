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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pins the KN [Interpreter] literal runtime: an un-patched key returns the compiled default; an applied
 * patch is read back by `literalXxx`; `applyLiteralPatch` reports only keys with a registered consumer site
 * (a prior `literalXxx` read) while still storing every key for late-mounting wrappers; and the wire
 * `{value, type}` → typed-value parse handles the source forms the IDE forwards (hex Long for `Color(0x…)`,
 * hex Int incl. the unsigned-32 wrap, float/double/…).
 *
 * The `object Interpreter` snapshot map and site registry are a process singleton, so each test uses unique
 * keys to stay isolated. There is no `clear()`: a patch is sticky within an image and a wrapper site never
 * un-registers, because it is compiled into the running binary. [Interpreter.resetForWarmRestart] is scoped
 * to a shared-world warm restart and nothing in this binary calls it; read its KDoc before assuming a patch
 * stays sticky across a swap, which holds only while the swapped-in image gets its own copy of this object.
 */
class InterpreterTest {

  @Test
  fun unpatchedKey_returnsDefault() {
    assertEquals(7, Interpreter.literalInt("t1:int", 7))
    assertEquals(0xE58755B1L, Interpreter.literalLong("t1:long", 0xE58755B1L))
    assertEquals("d", Interpreter.literalString("t1:str", "d"))
    assertEquals(1.5f, Interpreter.literalFloat("t1:float", 1.5f))
  }

  @Test
  fun applyPatch_isReadBack() {
    // Mount the wrapper sites first: a `literalXxx` read is what registers a key as consumable, like a
    // composed screen whose wrapped literals rendered their compiled defaults.
    assertEquals(1, Interpreter.literalInt("t2:int", 1))
    assertEquals(0L, Interpreter.literalLong("t2:long", 0L))
    assertEquals("d", Interpreter.literalString("t2:str", "d"))
    val n = Interpreter.applyLiteralPatch(
      mapOf("t2:int" to 42, "t2:long" to 3850356145L, "t2:str" to "patched"),
    )
    assertEquals(3, n)
    assertTrue(Interpreter.hasLiteralPatches)
    assertEquals(42, Interpreter.literalInt("t2:int", 1))
    assertEquals(3850356145L, Interpreter.literalLong("t2:long", 0L))
    assertEquals("patched", Interpreter.literalString("t2:str", "d"))
    // A key not in the patch still returns its default.
    assertEquals(99, Interpreter.literalInt("t2:absent", 99))
  }

  @Test
  fun resOnlyPatch_reportsZeroConsumable() {
    // Mixed-session scenario: the IDE pushes an Android resource-value edit over the same 0x0F frame with
    // `res:{type}:{name}` keys. This runtime has no resource wrappers (no `resourceXxx` here), so nothing
    // ever reads a `res:*` key → no consumer site can register → the reply must be an honest 0, which the
    // IDE turns into its full-reload fallback instead of a false "N value(s) live on iOS" green.
    val n = Interpreter.applyLiteralPatch(
      mapOf("res:string:app_name" to "HotSwan", "res:color:primary" to 0xFF112233L),
    )
    assertEquals(0, n)
  }

  @Test
  fun mixedPatch_countsOnlyRegisteredWrapperSites() {
    // One real (read → registered) literal site, one Android-only res key, one never-read literal key:
    // only the registered site may count.
    assertEquals("hello", Interpreter.literalString("t5:Mounted.kt:120", "hello"))
    val n = Interpreter.applyLiteralPatch(
      mapOf(
        "t5:Mounted.kt:120" to "world",
        "res:string:app_name" to "X",
        "t5:NeverMounted.kt:999" to 1,
      ),
    )
    assertEquals(1, n)
    // The registered site reads the patched value; the deferred literal key was still stored.
    assertEquals("world", Interpreter.literalString("t5:Mounted.kt:120", "hello"))
    assertEquals(1, Interpreter.literalInt("t5:NeverMounted.kt:999", 7))
  }

  @Test
  fun latePatch_isStored_pickedUpOnFirstRead_andCountsThereafter() {
    // Late-mount semantic: a patch for a not-yet-read site is reported 0 (deferred) but stored. The site's
    // first read returns the patched value (a screen composed after the push still shows the edit) and
    // registers the site, so the next patch counts it.
    assertEquals(0, Interpreter.applyLiteralPatch(mapOf("t6:Late.kt:10" to 42)))
    assertEquals(42, Interpreter.literalInt("t6:Late.kt:10", 7))
    assertEquals(1, Interpreter.applyLiteralPatch(mapOf("t6:Late.kt:10" to 43)))
    assertEquals(43, Interpreter.literalInt("t6:Late.kt:10", 7))
  }

  @Test
  fun deltaInstall_dropsExactlyTheKeysItsBodiesRead() {
    // A delta's install entry drops the keys its recompiled bodies read: their defaults are the current
    // source's, and a patch made before the edit would shadow them. A key it does not name keeps its patch,
    // because the compiled body reading it did not change.
    assertEquals("a", Interpreter.literalString("t10:Screen.kt:10", "a"))
    assertEquals("b", Interpreter.literalString("t10:Screen.kt:20", "b"))
    Interpreter.applyLiteralPatch(mapOf("t10:Screen.kt:10" to "patchedA", "t10:Screen.kt:20" to "patchedB"))
    assertEquals(1, Interpreter.dropLiteralOverlayKeys("t10:Screen.kt:10\nt10:NeverPatched.kt:5"))
    assertEquals("a2", Interpreter.literalString("t10:Screen.kt:10", "a2"), message = "the recompiled body's default shows")
    assertEquals("patchedB", Interpreter.literalString("t10:Screen.kt:20", "b"))
    assertEquals(0, Interpreter.dropLiteralOverlayKeys("t10:Screen.kt:10"), message = "already gone")
    assertEquals(0, Interpreter.dropLiteralOverlayKeys(""))
  }

  @Test
  fun applyPatch_wrongTypeInMap_fallsBackToDefault() {
    // A value stored under the "wrong" runtime type is ignored by the typed `as?` read → default.
    Interpreter.applyLiteralPatch(mapOf("t3:k" to "not-an-int"))
    assertEquals(5, Interpreter.literalInt("t3:k", 5))
  }

  @Test
  fun emptyPatch_mergesNothing() {
    assertEquals(0, Interpreter.applyLiteralPatch(emptyMap()))
  }

  @Test
  fun parse_hexLong_forColor() {
    val typed = Interpreter.parseLiteralPatchValues(
      patches = mapOf("k" to "0xE58755B1"),
      types = mapOf("k" to "long"),
    )
    assertEquals(0xE58755B1L, typed["k"])
  }

  @Test
  fun parse_hexInt_unsigned32Wraps() {
    val typed = Interpreter.parseLiteralPatchValues(
      patches = mapOf("a" to "0x7FFFFFFF", "b" to "0xFFFFFFFF", "c" to "-16"),
      types = mapOf("a" to "int", "b" to "int", "c" to "int"),
    )
    assertEquals(Int.MAX_VALUE, typed["a"])
    assertEquals(-1, typed["b"]) // unsigned 32-bit hex → two's-complement Int
    assertEquals(-16, typed["c"])
  }

  @Test
  fun parse_floatDoubleBooleanCharString() {
    val typed = Interpreter.parseLiteralPatchValues(
      patches = mapOf("f" to "0.7", "d" to "3.14159", "b" to "true", "ch" to "Z", "s" to "hi"),
      types = mapOf("f" to "float", "d" to "double", "b" to "boolean", "ch" to "char", "s" to "string"),
    )
    assertEquals(0.7f, typed["f"])
    assertEquals(3.14159, typed["d"])
    assertEquals(true, typed["b"])
    assertEquals('Z', typed["ch"])
    assertEquals("hi", typed["s"])
  }

  @Test
  fun parse_unparseable_isDropped() {
    val typed = Interpreter.parseLiteralPatchValues(
      patches = mapOf("bad" to "xyz", "good" to "12"),
      types = mapOf("bad" to "int", "good" to "int"),
    )
    assertFalse(typed.containsKey("bad"))
    assertEquals(12, typed["good"])
  }

  @Test
  fun parse_nullType_treatedAsString() {
    val typed = Interpreter.parseLiteralPatchValues(
      patches = mapOf("k" to "raw"),
      types = emptyMap(),
    )
    assertEquals("raw", typed["k"])
  }
}
