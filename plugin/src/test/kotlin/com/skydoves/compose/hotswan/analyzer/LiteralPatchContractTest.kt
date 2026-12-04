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
package com.skydoves.compose.hotswan.analyzer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * **The single-source-of-truth lock for literal patchability.**
 *
 * `LiteralWrapTransformer` (`:interpreter-compiler`) is the authority: it alone decides which constants
 * become `Interpreter.literalXxx(key, default)` sites, and only such a constant has a key the device can
 * patch. [LiteralPatchRules] restates those rules over text for the IDE. The two modules cannot share code
 * (`:plugin` is an IntelliJ plugin and does not, and should not, depend on the Kotlin-compiler-embeddable
 * world `:interpreter-compiler` lives in), so the mirror is locked here instead: this test reads the
 * compiler's source and fails if the rule sets have drifted.
 *
 * ### Why drift is not cosmetic
 *
 * `Interpreter.applyLiteralPatch` returns `typedValues.size` and `parseLiteralPatchValues` only drops a key
 * whose value fails to parse; neither checks that the key names a wrapper. So a key the compiler never
 * emitted comes back `applied = 1/1`, `HotSwanService`'s `applied >= changes.size` success gate passes, and
 * the IDE reports a green *"literal hot reload"* over a screen that did not change. Drift in this direction
 * is a silent stale, which is why the mirror is locked rather than trusted.
 *
 * (Same technique as `HotReloadIosSignalContractTest`, which pins the iOS Gradle→IDE marker strings.)
 *
 * ### What this test cannot catch, and what does
 *
 * Reading source pins the rule tables, not the behaviour: a rule the mirror implements differently still
 * passes here, and so does a divergence a third party creates between the two halves (Compose's own
 * `ComposerLambdaMemoization` rewrites lambdas into `remember` wrappers the mirror's text can never see).
 * `RealComposeLiteralWrapParityTest` in `:interpreter-compiler` closes both: it compiles a shape corpus
 * with the real Compose plugin, reads the keys actually emitted into bytecode, and asks
 * [LiteralPatchRules] about the same offsets. Keep the two: this one is cheap and runs in the IDE
 * module; that one is the ground truth.
 */
class LiteralPatchContractTest {

  private companion object {
    const val TRANSFORMER_REL =
      "interpreter-compiler/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/" +
        "LiteralWrapTransformer.kt"
  }

  private fun transformerSource(): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, TRANSFORMER_REL).takeIf { it.isFile }?.let { return it.readText() }
      dir = dir.parentFile
    }
    fail("$TRANSFORMER_REL not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  @Test fun `the remember-like exclusion list matches the compiler's, name for name`() {
    val src = transformerSource()
    val block = Regex("""REMEMBER_LIKE_NAMES:\s*Set<String>\s*=\s*setOf\(([^)]*)\)""")
      .find(src)?.groupValues?.get(1)
      ?: fail("could not locate REMEMBER_LIKE_NAMES in $TRANSFORMER_REL").let { error("unreachable") }
    val compilerNames = Regex(""""([^"]+)"""").findAll(block).map { it.groupValues[1] }.toSet()

    assertTrue("the compiler's remember-like list must not be empty", compilerNames.isNotEmpty())
    assertEquals(
      "LiteralPatchRules.REMEMBER_LIKE_NAMES has drifted from LiteralWrapTransformer's. A name only the " +
        "COMPILER knows means the IDE offers a key inside a `remember { }` that no wrapper backs — the " +
        "device reports it applied and the edit goes silently stale. Add it to the mirror.",
      compilerNames.sorted(),
      LiteralPatchRules.REMEMBER_LIKE_NAMES.sorted(),
    )
  }

  @Test fun `the effect list matches the compiler's, name for name`() {
    val block = Regex("""EFFECT_NAMES:\s*Set<String>\s*=\s*setOf\(([^)]*)\)""")
      .find(transformerSource())?.groupValues?.get(1)
      ?: fail("could not locate EFFECT_NAMES in $TRANSFORMER_REL").let { error("unreachable") }
    val compilerNames = Regex(""""([^"]+)"""").findAll(block).map { it.groupValues[1] }.toSet()

    assertTrue("the compiler's effect list must not be empty", compilerNames.isNotEmpty())
    assertEquals(
      "LiteralPatchRules.EFFECT_NAMES has drifted from LiteralWrapTransformer's. A name only the COMPILER knows " +
        "means the IDE offers a key inside an effect block that no wrapper backs: the patch reports applied and " +
        "the effect never runs the edit. Add it to the mirror.",
      compilerNames.sorted(),
      LiteralPatchRules.EFFECT_NAMES.sorted(),
    )
  }

  @Test fun `the trivial-constant and unwrappable-type rules match the compiler's`() {
    val src = transformerSource().replace(Regex("\\s+"), " ")
    // The exact `when (value)` arms of `LiteralWrapTransformer.visitConst`.
    for (rule in listOf(
      "is Int -> if (value == 0 || value == 1) return expression",
      "is Long -> if (value == 0L || value == 1L) return expression",
      "is Boolean -> return expression",
      "is Char -> return expression",
    )) {
      assertTrue(
        "LiteralWrapTransformer no longer carries the rule `$rule`. LiteralPatchRules mirrors it " +
          "(isTrivialConstant / isWrappableType) — update BOTH or the IDE will offer keys the compiler " +
          "never emitted.",
        rule in src,
      )
    }
    // …and the mirror really implements them.
    assertTrue("Int 0 must be trivial", LiteralPatchRules.isTrivialConstant("int", "0"))
    assertTrue("Int 1 must be trivial", LiteralPatchRules.isTrivialConstant("int", "1"))
    assertTrue("Long 0L must be trivial", LiteralPatchRules.isTrivialConstant("long", "0L"))
    assertTrue("hex 0x0 must be trivial", LiteralPatchRules.isTrivialConstant("int", "0x0"))
    assertTrue("Int 2 must NOT be trivial", !LiteralPatchRules.isTrivialConstant("int", "2"))
    assertTrue("Float 1f must NOT be trivial", !LiteralPatchRules.isTrivialConstant("float", "1"))
    assertTrue("boolean is never wrappable", !LiteralPatchRules.isWrappableType("boolean"))
    assertTrue("char is never wrappable", !LiteralPatchRules.isWrappableType("char"))
  }

  @Test fun `the wrappable type set matches the compiler's getter table`() {
    val src = transformerSource()
    val table = src.substringAfter("val getter = when (value) {").substringBefore("} ?: return expression")
    val compilerTypes = Regex("""is (\w+) -> literal(\w+)""").findAll(table)
      .map { it.groupValues[1].lowercase() }.toSet()
    assertEquals(
      "LiteralPatchRules.WRAPPABLE_TYPES must equal the types LiteralWrapTransformer has a getter for.",
      compilerTypes.sorted(),
      LiteralPatchRules.WRAPPABLE_TYPES.sorted(),
    )
  }

  @Test fun `the compiler still gates on composable, remember and annotation scope`() {
    val src = transformerSource().replace(Regex("\\s+"), " ")
    assertTrue(
      "LiteralWrapTransformer.visitConst no longer opens with the remember/annotation gate that " +
        "LiteralPatchRules.scan mirrors — if the compiler widened, the mirror must widen too, or the " +
        "IDE will keep falling back where the fast path is now legal.",
      "val reachableReader = insideComposable || inliningConstValRead > 0 " +
        "if (!available || !reachableReader || insideRememberInit > 0 || insideAnnotation > 0) " +
        "return expression" in src,
    )
    // The gate includes `|| inliningConstValRead > 0`, and the scan cannot mirror that disjunct: it fires
    // while rewriting an inlined copy of a top-level constant `val`, so admitting it means deciding
    // whether a file-scope initialiser is a cheap constant, which needs the resolved return type of its
    // callee. The reconciliation is the key manifest instead: `LiteralDiffAnalyzer` lets a manifest that
    // names the key outrank this scan, and `TOP_LEVEL_PROPERTY_PATTERN` steps aside on the same
    // condition. Widening `scan` to match would admit `val n = compute(4295)`, which the compiler
    // refuses: an IDE-only key, i.e. a silent stale.

    assertTrue(
      "the patch key format changed; LiteralDiffAnalyzer derives `\$fileName:\$charOffset` to match it",
      """val key = "${'$'}currentFileName:${'$'}{expression.startOffset}"""" in transformerSource(),
    )
  }
}
