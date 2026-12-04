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

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Nullable primitives in baked dispatch keys. A top-level `getIndex(): Int?` / `getConcentration(): Double?`
 * renders blank if the dispatch stub bakes its `Interpreter.dispatch(internalName, nameAndDesc, …)` key with
 * a non-existent JVM type `Lkotlin/Int;` / `Lkotlin/Double;` for the nullable primitive return/param. That
 * key never matches the real method descriptor `…)Ljava/lang/Integer;` (the boxed form kotlinc emits for
 * `Int?`), so [InterpreterDispatcher] reports method-not-found and returns the type default (null), and the
 * Composition slot paints nothing every frame.
 *
 * `IrType.isInt()` & co. are non-null-strict (`isNotNullClassType`), so a `type.isInt()` check never sees a
 * nullable primitive, which would fall through to the reference branch where `kotlin.Int` (not a mapped
 * reference type) becomes `Lkotlin/Int;`. [JvmDescriptors.PRIMITIVE_FQN_TO_BOXED] boxes nullable
 * primitives by nullability-agnostic FQN.
 *
 * This compiles a no-Compose fixture with such top-level functions and asserts the baked dispatch keys are
 * boxed wrappers and that no `Lkotlin/<primitive>;` leaks into any descriptor.
 */
class JvmDescriptorsNullablePrimitiveTest {

  @get:Rule val tmp = TemporaryFolder()

  /** Minimal `Interpreter.dispatch` symbol so the rewrite's INVOKESTATIC resolves. */
  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """.trimIndent()

  @Test
  fun `nullable primitive dispatch keys box to wrapper, never a Lkotlin primitive`() {
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder("nullable-prim"),
      sources = mapOf(
        "Interpreter.kt" to interpreterStub,
        // Top-level functions returning / taking nullable primitives.
        "Pollutant.kt" to """
          package demo
          fun pollutantIndex(level: Int?): Int? = level
          fun concentration(): Double? = null
          fun flag(b: Boolean?): Boolean? = b
          fun count(n: Long?): Long? = n
          // sanity: a NON-null primitive must stay single-letter, not box.
          fun nonNull(x: Int): Int = x
        """.trimIndent(),
      ),
    )
    assertTrue("compile failed: ${r.messages}", r.success)
    val bytes = r.bytesOf("demo/PollutantKt")
    assertNotNull("demo/PollutantKt stub not emitted (dispatch rewrite expected)", bytes)
    // ISO-8859-1 keeps bytes 1:1 so constant-pool UTF8 entries (the baked
    // nameAndDesc dispatch keys) are searchable as literal substrings.
    val pool = String(bytes!!, Charsets.ISO_8859_1)

    // The baked dispatch key (method-name + JVM descriptor concatenated into one
    // string constant) must use the boxed wrapper for every nullable primitive.
    assertTrue(
      "nullable Int? must box to Integer in BOTH param and return of the dispatch key",
      pool.contains("pollutantIndex(Ljava/lang/Integer;)Ljava/lang/Integer;"),
    )
    assertTrue("nullable Double? must box to Double", pool.contains("concentration()Ljava/lang/Double;"))
    assertTrue("nullable Boolean? must box to Boolean", pool.contains("flag(Ljava/lang/Boolean;)Ljava/lang/Boolean;"))
    assertTrue("nullable Long? must box to Long", pool.contains("count(Ljava/lang/Long;)Ljava/lang/Long;"))
    // Non-null primitive stays a single-letter descriptor (not boxed).
    assertTrue("non-null Int dispatch key stays primitive I", pool.contains("nonNull(I)I"))

    // A non-existent `Lkotlin/<primitive>;` JVM type must never appear in any baked
    // descriptor: that is what renders the slot blank.
    for (bad in listOf(
      "Lkotlin/Int;",
      "Lkotlin/Long;",
      "Lkotlin/Double;",
      "Lkotlin/Float;",
      "Lkotlin/Boolean;",
      "Lkotlin/Byte;",
      "Lkotlin/Char;",
      "Lkotlin/Short;",
    )) {
      assertTrue("regression: baked descriptor leaked non-existent JVM type $bad", !pool.contains(bad))
    }
  }
}
