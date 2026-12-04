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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A top-level constant `val` read in the module rides the literal fast path.
 *
 * Top-level colour and numeric `val`s are common edit targets, and their reads compile to `getstatic`, so
 * without this pass no literal wrapper exists to patch and only the full relink can carry such an edit.
 *
 * The declaration itself is deliberately not changed: only reads are rewritten, so the field survives and
 * nothing else in the program moves.
 */
class TopLevelConstValInliningTest {

  @get:Rule val tmp = TemporaryFolder()

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      fun literalInt(key: String, default: Int): Int = default
      fun literalLong(key: String, default: Long): Long = default
      fun literalString(key: String, default: String): String = default
      fun literalFloat(key: String, default: Float): Float = default
      fun literalDouble(key: String, default: Double): Double = default
      fun literalBoolean(key: String, default: Boolean): Boolean = default
      fun literalChar(key: String, default: Char): Char = default
    }
  """.trimIndent()

  /** `Color`/`Dp` stand in as a local value class, so this pins the predicate and not a Compose artifact. */
  private val corpus = """
    package probe
    import androidx.compose.runtime.Composable

    @JvmInline value class Hue(val bits: Long)
    class Aggregate(val a: Int)

    // ── should be inlined: cheap constant initialisers ──
    private val AccentPurple: Int = 4283
    private val Label: String = "probe-4285"
    private val Blossom: Hue = Hue(4290L)             // value class over a constant

    // ── must NOT be inlined ──
    private val Agg: Aggregate = Aggregate(4291)      // reference type: identity is observable
    private var Mutable: Int = 4292                   // a `var` is not a constant
    const val Compile: Int = 4293                     // const: inlined at the use site already
    private val Derived: Int = compute()              // non-constant initialiser

    // Two cases that separate the two guards. With only `Derived` above, each guard hides the other's
    // absence and neither can be shown to be load-bearing.
    private val DerivedWithArg: Int = compute2(4295)  // HAS a const arg, but a primitive result
    private val ZeroArgHue: Hue = makeHue()           // value-class result, but NO const to patch

    fun compute(): Int = 4294
    fun compute2(x: Int): Int = x
    fun makeHue(): Hue = Hue(4296L)
    fun sink(v: Any?) { }

    @Composable fun Screen() {
      sink(AccentPurple); sink(Label); sink(Blossom)
      sink(Agg); sink(Mutable); sink(Compile); sink(Derived)
      sink(DerivedWithArg); sink(ZeroArgHue)
    }

    // A read from OUTSIDE composition, which is rewritten too.
    fun Plain() { sink(AccentPurple) }
  """.trimIndent()

  private fun compileAndDisassemble(): String {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("toplevel-const"),
      moduleName = "toplevel-const",
      sources = mapOf("Interpreter.kt" to interpreterStub, "Probe.kt" to corpus),
      hotswanPluginOptions = listOf("literalPatching=true"),
      jvmTarget = "11",
    )
    assertTrue("the corpus must compile: ${r.errors}", r.exitOk)
    val cls = r.classesDir.walkTopDown().first { it.name == "ProbeKt.class" }
    val p = ProcessBuilder("javap", "-p", "-c", cls.absolutePath).redirectErrorStream(true).start()
    return p.inputStream.bufferedReader().readText().also { p.waitFor() }
  }

  /** The disassembly of one method, so a claim about `Screen` cannot be satisfied by `Plain`. */
  private fun methodBody(all: String, name: String): String =
    all.substringAfter(" $name(").substringBefore("\n\n")

  @Test fun `a cheap constant val read from a composable becomes a patchable literal call`() {
    val screen = methodBody(compileAndDisassemble(), "Screen")
    // Non-vacuity first: if the pass no-opped, every assertion below would pass by absence.
    assertTrue("no literal wrapper at all — the pass did not run", screen.contains("Interpreter.literalInt"))
    assertTrue("Int val was not inlined: $screen", screen.contains("4283") && !screen.contains("Field AccentPurple"))
    assertTrue("String val was not inlined", screen.contains("literalString"))
    assertTrue("value-class val was not inlined", screen.contains("4290"))
  }

  @Test fun `everything whose recomputation could be observed is refused`() {
    val screen = methodBody(compileAndDisassemble(), "Screen")
    assertTrue("a reference type must keep its field", screen.contains("Field Agg"))
    assertTrue("a `var` must keep its field", screen.contains("Field Mutable"))
    assertTrue("a non-constant initialiser must keep its field", screen.contains("Field Derived:"))
    // Separates the two guards. A primitive result from a call with a const argument is refused by the
    // value-class rule alone; a value-class result from a call with no constant is refused by the
    // at-least-one-constant rule alone. Without both cases each guard hides the other's absence.
    assertTrue("a primitive-returning call must be refused", screen.contains("Field DerivedWithArg"))
    assertTrue("a call with no constant to patch must be refused", screen.contains("Field ZeroArgHue"))
  }

  @Test fun `a read from outside composition is rewritten too`() {
    // Reads are rewritten by the property's shape, not by whether the reader is composable: the field keeps
    // the value frozen at `<clinit>`, so a patched screen and an unpatched `fun accent() = AccentPurple` would
    // silently disagree under a green log. The genuinely unpatchable reads are guarded by
    // `frozenByInitializer` (see `TopLevelConstValGetterShapeTest`), which refuses the property outright
    // rather than rewriting some of its readers and not others.
    val plain = methodBody(compileAndDisassemble(), "Plain")
    assertTrue("a non-composable reader must reach the wrapper too: $plain", plain.contains("Interpreter.literal"))
    assertTrue("and must no longer read the frozen field", !plain.contains("Field AccentPurple"))
  }

  @Test fun `the declaration itself is never rewritten — every field survives`() {
    // Not asserted through `<clinit>`: a `private static final int` with a compile-time constant is emitted
    // as a ConstantValue attribute and never written in `<clinit>` at all. The claim is about the
    // declarations surviving, so that is what is checked.
    val all = compileAndDisassemble()
    assertEquals(
      "every field must survive as a declaration — this pass rewrites READS, never the property",
      7,
      listOf("AccentPurple", "Label", "Blossom", "Agg", "Derived", "DerivedWithArg", "ZeroArgHue")
        .count { all.contains(" $it;") },
    )
  }
}
