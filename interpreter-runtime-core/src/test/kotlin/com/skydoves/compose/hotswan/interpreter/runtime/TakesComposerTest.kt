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
import org.junit.Test

/**
 * Which interpreted methods read a code token unconditionally ([Interpreter.takesComposer]).
 *
 * A composable read too few: its first edit would miss the scopes that ran it. A helper read too many:
 * every composition pays for it. One row per descriptor shape the Compose compiler emits, and per
 * near-miss that is not a composable.
 */
class TakesComposerTest {

  private val c = "Landroidx/compose/runtime/Composer;"

  @Test
  fun `the Compose compiler's shapes, and the near misses`() {
    val rows = mapOf(
      "(Ljava/lang/String;${c}I)V" to true,
      "(${c}I)V" to true, // a composable lambda's invoke
      "(Ljava/lang/String;${c}II)V" to true, // + \$default
      "(IJF${c}III)V" to true, // primitives before it, several \$changed
      "(${c}I)Ljava/lang/String;" to true, // returns a value
      "(Lkotlin/jvm/functions/Function2;${c}I)Landroidx/compose/ui/graphics/Color;" to true,
      "()V" to false,
      "(I)I" to false,
      "(Ljava/lang/String;)Ljava/lang/String;" to false,
      "($c)V" to false, // no \$changed after it: not what the compiler emits
      "(${c}J)V" to false,
      "($c[I)V" to false,
      "(Lcom/example/MyComposer;I)V" to false,
      "(Lcom/example/FooI;)V" to false,
      "(Landroidx/compose/runtime/Composer;ILjava/lang/String;)V" to false, // Composer not last
    )
    rows.forEach { (desc, expected) -> assertEquals(desc, expected, Interpreter.takesComposer(desc)) }
  }
}
