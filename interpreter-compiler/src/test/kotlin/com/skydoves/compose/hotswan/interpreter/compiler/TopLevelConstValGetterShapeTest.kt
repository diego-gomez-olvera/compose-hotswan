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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Where a top-level `val` is actually read, in bytecode.
 *
 * `LiteralWrapTransformer` can only rewrite reads it can see, so "which instruction performs the read"
 * decides what the whole feature covers. Kotlin does not answer this uniformly, and the answer is not
 * guessable from source:
 *
 *  - a read in the declaring file compiles to `getstatic` straight at the private backing field, for
 *    `public`, `internal` and `private` alike: the getter is bypassed entirely;
 *  - a read from any other file compiles to `invokestatic` on the synthetic static getter;
 *  - the getter's own body is itself a `getstatic`, which makes the getter a read site too.
 *
 * That last point is why no getter has to be rewritten by hand: wrapping the getter's field read makes
 * every cross-file read (same module or not) return the patched value, and inlining the direct `getstatic`
 * sites covers the declaring file. Together they leave no read on the frozen field.
 *
 * These are pinned rather than reasoned about because the design changes completely if any of them
 * changes: if same-file reads went through the getter, the read-site inlining would be unnecessary; if
 * cross-file reads used `getstatic`, the feature could not work cross-module at all.
 */
class TopLevelConstValGetterShapeTest {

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

  /**
   * `Tint` is clean. `Poisoned` is read from another property's initialiser, so it must stay frozen. So must
   * `PoisonedElsewhere` and `PoisonedByObject`, read from another file's top-level initialiser and object field; `CleanInt`
   * is their positive control, an `Int` read the same way by nothing but a function.
   */
  private val declaring = """
    package probe
    import androidx.compose.runtime.Composable
    @JvmInline value class Hue(val bits: Long)
    val Tint: Hue = Hue(4290L)
    val Poisoned: Int = 4283
    val Derived: Int = Poisoned + 1
    val PoisonedElsewhere: Int = 4285
    val PoisonedByObject: Int = 4287
    val CleanInt: Int = 4289
    fun sink(v: Any?) { }
    fun SameFilePlain() { sink(Tint); sink(Poisoned) }
    @Composable fun SameFileComposable() { sink(Tint); sink(Poisoned) }
    fun ReadsPoisonedElsewhere() { sink(PoisonedElsewhere) }
    fun ReadsPoisonedByObject() { sink(PoisonedByObject) }
    fun ReadsCleanInt() { sink(CleanInt) }
  """.trimIndent()

  private val consumer = """
    package probe
    import androidx.compose.runtime.Composable
    fun OtherFilePlain() { sink(Tint); sink(Poisoned) }
    @Composable fun OtherFileComposable() { sink(Tint); sink(Poisoned) }
    val DerivedElsewhere: Int = PoisonedElsewhere + 1
    object Holder { val d: Int = PoisonedByObject + 1 }
  """.trimIndent()

  private lateinit var cache: Map<String, String>

  private fun disassemble(name: String): String {
    if (!::cache.isInitialized) {
      val r = RealComposeK2Compiler.compile(
        workDir = tmp.newFolder("shape"),
        moduleName = "shape",
        sources = mapOf(
          "Interpreter.kt" to interpreterStub,
          "Declaring.kt" to declaring,
          "Consumer.kt" to consumer,
        ),
        hotswanPluginOptions = listOf("literalPatching=true"),
        jvmTarget = "11",
      )
      assertTrue("the corpus must compile: ${r.errors}", r.exitOk)
      cache = listOf("DeclaringKt.class", "ConsumerKt.class").associateWith { n ->
        val cls = r.classesDir.walkTopDown().first { it.name == n }
        val p = ProcessBuilder("javap", "-p", "-c", cls.absolutePath).redirectErrorStream(true).start()
        p.inputStream.bufferedReader().readText().also { p.waitFor() }
      }
    }
    return cache.getValue(name)
  }

  /** One method's disassembly, so a claim about one reader cannot be satisfied by another. */
  private fun method(classFile: String, name: String): String {
    val all = disassemble(classFile)
    assertTrue("$name is not in $classFile", all.contains(" $name("))
    return all.substringAfter(" $name(").substringBefore("\n\n")
  }

  @Test fun `a clean token is patchable from every reader, in both files and in both colours`() {
    // No reader of a cheap constant `val` is left on the frozen field. Within the module every read is
    // rewritten at the read site: the pass is handed the whole module fragment, so a cross-file read reaches
    // it as an `IrCall` to the getter and is inlined just like the declaring file's `getstatic`. Neither
    // reader ends up calling the getter at all.
    for (m in listOf("SameFilePlain", "SameFileComposable")) {
      assertTrue("$m must read the wrapper", method("DeclaringKt.class", m).contains("literalLong"))
    }
    for (m in listOf("OtherFilePlain", "OtherFileComposable")) {
      assertTrue("$m must read the wrapper", method("ConsumerKt.class", m).contains("literalLong"))
    }
  }

  @Test fun `the getter carries the wrapper too — the only reader a separate module can have`() {
    // A module compiled on its own cannot be rewritten from here, so its reads stay as `invokestatic`
    // on this getter. The getter's body is a `getstatic` on the backing field, which makes it a read
    // site like any other, so it is wrapped by the same rule and no hand-written getter rewrite is
    // needed. This is what extends the fix past the module boundary.
    assertTrue(
      "the getter must return the wrapper, or a separate module could never see a patch",
      method("DeclaringKt.class", "getTint").contains("literalLong"),
    )
  }

  @Test fun `a same-file read bypasses the getter — which is why read-site inlining is required`() {
    // If this ever flips to `invokestatic getTint`, the read-site inlining becomes dead code.
    val plain = method("DeclaringKt.class", "SameFilePlain")
    assertFalse("a same-file read went through the getter", plain.contains("getTint"))
  }

  @Test fun `a token read from another property's initialiser is refused outright`() {
    // `Derived` is computed once in `<clinit>`. Patching `Poisoned` could never move it, so admitting
    // the edit would leave a screen half-updated under a green log. Refusing costs one full reload,
    // which does re-run `<clinit>`, and is the only answer that keeps the two values agreeing.
    for (m in listOf("SameFilePlain", "SameFileComposable")) {
      val body = method("DeclaringKt.class", m)
      assertTrue("$m must still read the frozen field for a poisoned token", body.contains("Poisoned"))
      assertFalse("a poisoned token must not be wrapped", body.contains("literalInt"))
    }
    assertFalse(
      "the poisoned token's getter must not be wrapped either",
      method("DeclaringKt.class", "getPoisoned").contains("literalInt"),
    )
  }

  @Test fun `a token another FILE's initialiser reads is refused too, anywhere in the module`() {
    // A derived value computed in another file's initialiser is the same silent-stale shape as a same-file
    // one, so the rule applies anywhere in the module.
    assertTrue("the positive control: a clean Int is wrapped", method("DeclaringKt.class", "ReadsCleanInt").contains("literalInt"))
    for (m in listOf("ReadsPoisonedElsewhere", "ReadsPoisonedByObject")) {
      assertFalse("$m wrapped a token another file's initialiser reads", method("DeclaringKt.class", m).contains("literalInt"))
    }
    for (g in listOf("getPoisonedElsewhere", "getPoisonedByObject")) {
      assertFalse("$g wrapped a token another file's initialiser reads", method("DeclaringKt.class", g).contains("literalInt"))
    }
  }

  @Test fun `no wrapper is ever evaluated inside clinit`() {
    // A wrapper there would be called exactly once and its result frozen: a key the IDE would offer
    // and the device would answer `patched:1` to, over a field that never moves.
    val clinit = disassemble("DeclaringKt.class").substringAfter("static {}", "").substringBefore("\n\n")
    assertTrue("fixture no longer has a <clinit>", clinit.isNotBlank())
    assertFalse("a wrapper leaked into <clinit>", clinit.contains("literal"))
  }
}
