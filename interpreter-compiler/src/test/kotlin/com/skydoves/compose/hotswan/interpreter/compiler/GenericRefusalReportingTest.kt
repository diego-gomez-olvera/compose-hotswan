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
 * A generic declaration that cannot be reloaded is reported, so the manifest does not call the file clean.
 *
 * Generic `@Composable`s are a common cause of reload misses, and without a record the user has no way to
 * learn a function is frozen: `recordIneligibility` takes an `IrClass`, and the file's manifest would report
 * `count: 0`.
 *
 * Two things this pins:
 *
 * 1. The recording site. `whyCannotCopyToSibling`'s `SkipReason.TypeParam` is too late:
 *    `originalBodies` is populated only for functions `shouldRewrite` accepted, and `copyMethodsToSibling`
 *    opens with `originalBodies[member] ?: continue`, so a generic function is filtered a stage earlier and
 *    never arrives. The live gate is `shouldRewrite`, and that is where the record is emitted from.
 *
 * 2. Fake overrides must not be reported. Without the filter, an ordinary Activity reports inherited
 *    framework members (`findViewById`, `getSystemService`, `requireViewById`, `registerForActivityResult`,
 *    …) that the reader never wrote and cannot act on.
 *
 * Non-vacuity: remove the `isFakeOverride` guard and `case 3` fails; remove the
 * `recordGenericDeclarationSkipIfGeneric` call from the `!shouldRewrite` sites and cases 1–2 fail.
 */
class GenericRefusalReportingTest {

  @get:Rule val tmp = TemporaryFolder()

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """.trimIndent()

  private fun refusalsOf(label: String, source: String): List<SkipRecord> {
    val sink = mutableListOf<SkipRecord>()
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder(label.filter { it.isLetterOrDigit() }),
      sources = mapOf("Interpreter.kt" to interpreterStub, "Demo.kt" to source.trimIndent()),
      skipSink = sink,
    )
    assertTrue("$label must compile: ${r.messages}", r.success)
    return sink.filter { it.reasonCode == SkipReasonCode.GENERIC_DECLARATION }
  }

  @Test
  fun `case 1 - a generic function the user wrote is named in the manifest`() {
    val refusals = refusalsOf(
      "case1",
      """
      package demo
      fun <T> onetimeStateIn(value: T): T = value
      fun plain(n: Int): Int = n + 1
      """,
    )
    assertEquals(
      "exactly the generic declaration is reported; the ordinary one is untouched",
      listOf("demo.DemoKt.onetimeStateIn"),
      refusals.map { it.fqClassName },
    )
    // The phrase must name which generic position, so "make it non-generic" is actionable.
    assertTrue(
      "the detail names the type parameter: ${refusals[0].detail}",
      refusals[0].detail.contains("declares type parameter(s) <T>"),
    )
    assertTrue(
      "and says the code still WORKS — a refusal here is a staleness warning, not a breakage",
      refusals[0].detail.contains("keeps working"),
    )
  }

  @Test
  fun `case 2 - a type variable in the return or a parameter counts too`() {
    val refusals = refusalsOf(
      "case2",
      """
      package demo
      class Box<T>(val v: T) {
        fun unwrap(): T = v
        fun swallow(other: T): Int = 1
      }
      """,
    )
    assertEquals(
      "both type-variable positions are reported, not just a declared <T> on the function",
      listOf("demo.Box.swallow", "demo.Box.unwrap"),
      refusals.map { it.fqClassName }.sorted(),
    )
  }

  @Test
  fun `case 3 - an INHERITED generic member is never reported`() {
    // `Sub` carries a fake override of `Base.pick`. It is not in the user's source for `Sub`, so
    // naming it would be an accusation about code they did not write. Without this guard every Activity
    // reports findViewById/getSystemService.
    val refusals = refusalsOf(
      "case3",
      """
      package demo
      open class Base { fun <T> pick(a: T, b: T): T = a }
      class Sub : Base() { fun own(n: Int): Int = n }
      """,
    )
    assertEquals(
      "only Base, which DECLARES it — Sub's fake override must not be reported",
      listOf("demo.Base.pick"),
      refusals.map { it.fqClassName },
    )
  }

  @Test
  fun `case 4 - a file with no generics reports nothing`() {
    assertEquals(
      "no refusal row may appear for a fully reloadable file",
      emptyList<String>(),
      refusalsOf(
        "case4",
        """
        package demo
        fun a(n: Int): Int = n
        class C { fun b(s: String): String = s }
        """,
      ).map { it.fqClassName },
    )
  }
}
