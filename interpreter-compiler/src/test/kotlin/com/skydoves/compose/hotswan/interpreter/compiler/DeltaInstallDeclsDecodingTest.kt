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

import com.skydoves.compose.hotswan.interpreter.compiler.InterpreterCommandLineProcessor.Companion.parseDeltaInstallDecls
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The decoder that runs inside the compiler, for the `deltaInstallDecls` option.
 *
 * The producer is `IosDeltaEntry.encodeOptionValue` in `:interpreter-compiler-gradle`, a module this one
 * cannot see: `:interpreter-compiler` is `compileOnly` on the Kotlin compiler and depends on nothing of
 * ours, so a consumer links this bytecode against their compiler. The codec is therefore written twice,
 * and `IosDeltaEntryTest` pins the two sources against each other. What is checked here is the behaviour
 * on this side of the wire.
 *
 * `-P` is `CommonCompilerArguments.pluginOptions`, which inherits `@Argument(delimiter = ",")`, so the
 * compiler's argument parser comma-splits the value before `processOption` ever runs. Choosing `;` as the
 * separator is not enough while the subject keys still carry commas, which they do for every composable
 * with more than one parameter (most declarations), so commas inside a key are escaped.
 */
class DeltaInstallDeclsDecodingTest {

  @Test
  fun `a multi-parameter subject key comes back with its commas intact`() {
    assertEquals(
      listOf("com.example.app.App(com.example.app.AppGraph,kotlin.Function1)"),
      parseDeltaInstallDecls(
        "com.example.app.App(com.example.app.AppGraph%2Ckotlin.Function1)",
      ),
    )
  }

  @Test
  fun `THE ORDER — unescaping is the reverse of escaping, so a key that LOOKS like an escape survives`() {
    // `%25` before `%2C` would restore the escape character and then re-read it as the start of an
    // escape sequence, turning the literal key `a.B(%2C)` into `a.B(,)`. One line, invisible in
    // review, and it corrupts only the inputs that resemble the encoding.
    assertEquals(listOf("a.B(%2C)"), parseDeltaInstallDecls("a.B(%252C)"))
    assertEquals(listOf("a.B(%25)"), parseDeltaInstallDecls("a.B(%2525)"))
    assertEquals(listOf("a.B(100%)"), parseDeltaInstallDecls("a.B(100%25)"))
  }

  @Test
  fun `the separator still separates, with escaped keys on either side`() {
    assertEquals(
      listOf("a.B(x,y)", "c.D()", "e.F(g,h,i)"),
      parseDeltaInstallDecls("a.B(x%2Cy);c.D();e.F(g%2Ch%2Ci)"),
    )
  }

  @Test
  fun `order is preserved, blanks dropped, duplicates dropped`() {
    // The emitted `installNative` calls follow this order, so a delta is reproducible from its list;
    // and the entry returns how many blocks it installed, so a repeated key would report two installs
    // for one composable, a count that overstates what happened.
    assertEquals(
      listOf("z.A(kotlin.Int,kotlin.Int)", "a.B()"),
      parseDeltaInstallDecls(" z.A(kotlin.Int%2Ckotlin.Int) ; a.B() ;; z.A(kotlin.Int%2Ckotlin.Int) "),
    )
    assertEquals(emptyList<String>(), parseDeltaInstallDecls("   "))
  }

  @Test
  fun `an unescaped value is still accepted, because a hand-typed one parameter key has no comma`() {
    // Nothing about the encoding makes the ordinary case unreadable: a key with no `%` and no comma
    // encodes to itself, so a developer passing one by hand is unaffected.
    assertEquals(listOf("a.B(kotlin.Int)", "c.D()"), parseDeltaInstallDecls("a.B(kotlin.Int);c.D()"))
  }
}
