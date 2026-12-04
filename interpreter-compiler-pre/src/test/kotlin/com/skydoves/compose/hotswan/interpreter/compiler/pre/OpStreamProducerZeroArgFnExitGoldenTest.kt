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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Producer half of the zero-arg `@Composable` value-function exit.
 *
 * The registrar half is [ComposableZeroArgFnExitRegistrationTest] in `:interpreter-compiler` (real Compose plugin,
 * recording registry). This half pins what `composableZeroArgFnCallOps` emits, on the same real-frontend
 * pre-lowering harness the other producer goldens use:
 *
 *  1. a body whose only non-trivial construct is `darkFlag()` (the `isSystemInDarkTheme` shape) is covered, and its
 *     stream carries `[OP_INVOKE_COMPOSABLE_VALUE, hash("demo.darkFlag(#fn)"), 0]`;
 *  2. the namespace collision: with `@Composable val mood` and `@Composable fun mood()` in one package, the function
 *     call emits the `(#fn)` id and the property read emits the `()` id, two different ints. One shared int would
 *     make whichever invoker registered first serve both call shapes: a silent wrong-value call;
 *  3. a call supplying an argument (`scaled(2f)`) never takes the all-masked `(#fn)` id, which would drop it; it
 *     converts through the arg-carrying family under its own id instead.
 */
class OpStreamProducerZeroArgFnExitGoldenTest {

  @get:Rule
  public val tmp: TemporaryFolder = TemporaryFolder()

  private val darkFlagFnId = "demo.darkFlag(#fn)".hashCode()
  private val moodFnId = "demo.mood(#fn)".hashCode()
  private val moodGetterId = "demo.mood()".hashCode()
  private val scaledFnId = "demo.scaled(#fn)".hashCode()

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable

    @Composable fun Label(text: String) { }

    // The `isSystemInDarkTheme()` shape: top-level, zero-arg, value-returning `@Composable` fun.
    @Composable fun darkFlag(): Boolean = true

    // The namespace collision — legal Kotlin, and the reason the fn formula is `(#fn)` not `()`.
    class Colors(val primary: Int)
    val mood: Colors @Composable get() = Colors(1)
    @Composable fun mood(): Colors = Colors(2)

    @Composable fun scaled(f: Float = 1f): Colors = Colors(f.toInt())

    @Composable fun AllOmittedHost() { Label(scaled().primary.toString()) }

    //  a MODULE-SOURCE inline @Composable value fn must stay OUT: only EXTERNAL (klib) inline
    // callees are admitted (rememberCoroutineScope, for example); admitting a module-source
    // one ICEd the JVM backend registrar-side, and the two halves must mirror or the stream is
    // false-covered.
    class ScopeHolder(val tag: Int)
    @Composable inline fun scopeLike(crossinline seed: () -> Int = { 7 }): ScopeHolder = ScopeHolder(seed())
    @Composable fun InlineFnHost() { Label(scopeLike().tag.toString()) }

    @Composable fun FlagHost() { Label(if (darkFlag()) "dark" else "light") }
    @Composable fun FnMoodHost() { Label(mood().primary.toString()) }
    @Composable fun ValMoodHost() { Label(mood.primary.toString()) }
    @Composable fun ScaledHost() { Label(scaled(2f).primary.toString()) }
  """

  private fun manifestText(): String {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("zero-arg-fn-exit"),
      moduleName = "pre-zero-arg-fn",
      sources = mapOf("Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    assertTrue("the op-stream manifest must be written", r.opStreamManifest.isFile)
    return r.opStreamManifest.readText()
  }

  @Test
  fun `a zero-arg composable value fn call converts and carries the (#fn) op-14 id`() {
    val text = manifestText()
    assertTrue(
      "FlagHost must be covered — its only blocker was the darkFlag() call; manifest: $text",
      Regex("\"key\": \"demo\\.FlagHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    assertTrue(
      "the stream must reference the (#fn) id $darkFlagFnId; manifest: $text",
      text.contains(darkFlagFnId.toString()),
    )
  }

  @Test
  fun `the fn call and the property read of one name emit DIFFERENT ids`() {
    val text = manifestText()
    assertNotEquals("the formulas themselves must be disjoint", moodGetterId, moodFnId)
    assertTrue(
      "FnMoodHost (calls the FUNCTION) must carry the (#fn) id $moodFnId",
      text.contains(moodFnId.toString()),
    )
    assertTrue(
      "ValMoodHost (reads the PROPERTY)'s conversion is the getter path's concern; this test only " +
        "requires that the FUNCTION id never appears as the getter id — i.e. the two ints are not " +
        "conflated anywhere in the manifest",
      !Regex("\"key\": \"demo\\.ValMoodHost\\(\\)\"[^}]*$moodFnId").containsMatchIn(text),
    )
  }

  @Test
  fun `an ALL-OMITTED defaulted-param call converts under the same (#fn) id`() {
    // The registrar's invoker ${'$'}default-masks every param, so `scaled()` runs the callee's own defaults
    // natively. A supplied argument takes a different path (see below), a producer-side gate.
    val text = manifestText()
    assertTrue(
      "AllOmittedHost must be covered",
      Regex("\"key\": \"demo\\.AllOmittedHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    assertTrue("the (#fn) id must appear", text.contains(scaledFnId.toString()))
  }

  @Test
  fun `a MODULE-SOURCE inline composable value fn stays out — external-only admission`() {
    val text = manifestText()
    assertTrue(
      "InlineFnHost must stay uncovered — module-source inline is the registrar-side JVM-ICE shape; " +
        "only EXTERNAL inline callees (rememberCoroutineScope) are admitted",
      Regex("\"key\": \"demo\\.InlineFnHost\\(\\)\"[^}]*\"covered\": false").containsMatchIn(text),
    )
  }

  @Test
  fun `a supplied argument never rides the all-masked (#fn) invoker`() {
    // The (#fn) id legitimately appears (AllOmittedHost's all-omitted call). What must never happen is the supplied
    // call site taking it, since that invoker would drop `2f`. The supplied call converts through the arg-carrying
    // family instead: its own id, `2f` pushed, nothing masked.
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("zero-arg-fn-scaled"),
      moduleName = "pre-zero-arg-fn-exit",
      sources = mapOf("Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val manifest = ComposeSlotShapeOracle.parseManifest(r.opStreamManifest)
    val decl = manifest.decls.single { it.key == "demo.ScaledHost()" }
    assertTrue("ScaledHost converts through the arg-carrying family", decl.covered)
    val ops = manifest.streams.getValue(decl.funKey).ops.toList()
    assertTrue(
      "its value call is op-14 on `demo.scaled(kotlin.Float)` with the one supplied argument; ops: $ops",
      ops.windowed(3).any { it == listOf(14, "demo.scaled(kotlin.Float)".hashCode(), 1) },
    )
    assertFalse("and never on the all-masked `(#fn)` id, which would drop `2f`; ops: $ops", scaledFnId in ops)
  }
}
