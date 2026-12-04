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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * **A context-parameter content slot is a binder shape, not an unconvertible body.**
 *
 * A lambda for a `context(Ctx) () -> Unit` slot has one parameter of kind `IrParameterKind.Context`, named
 * `$context-Ctx`; under `-Xcontext-parameters` with the real Compose plugin this fixture reads
 * ```
 * slotFq=androidx.compose.runtime.internal.ComposableFunction1 arity=1
 * lambdaParams=[Context:$context-Ctx:demo.Ctx]
 * ```
 * It is neither an extension receiver nor a source value param (`sourceValueParams()` drops it twice over:
 * kind is not `Regular`, name starts with `$`), so `appendContentCall`'s arity-1 binder predicate must
 * recognise it explicitly. Otherwise the body is never walked and `classifyCall` falls through to
 * `CONTENT_BODY_UNSUPPORTED` with no inner cause. `sourceValueParams()` itself must not be widened: it feeds
 * the block-param space that must stay byte-identical to `FunKey.hotswanSourceValueParams`.
 *
 * ### Why no wire change is needed
 * `javap` on this fixture: `CtxBox` and `ExtBox` compile to the same descriptor,
 * `(Function3<? super Ctx, ? super Composer, ? super Integer, Unit>, Composer, int)`, and `CtxBox`'s
 * `with(Ctx(1)) { content() }` lowers to the same `Function3.invoke(ctx, composer, changed)` that
 * `ExtBox`'s `Ctx(1).content()` does. The runtime's op-18 handler builds the content lambda as
 * `(Any?, Composer, Int) -> Unit` and puts whatever it is handed at `params'[0]` with no type check, so a
 * context binder rides the pinned scope-as-`params[0]` contract unchanged. No opcode, no operand layout.
 *
 * The arity-2 order is the same: `CtxArgBox` compiles to
 * `Function4<? super Ctx, ? super String, ? super Composer, ? super Integer, Unit>` and its
 * `with(Ctx(1)) { content("x") }` emits `Function4.invoke(ctx, "x", composer, changed)`, so the context
 * parameter is op-40's `scope` and the value param is its `item`.
 */
class ProducerContextParameterContentTest {

  @get:Rule val tmp = TemporaryFolder()

  /**
   * `CtxBox` is a preview-container wrapper reduced to its load-bearing parts: public (so
   * `isRegistrarVisible` holds and the call is never inline-expanded), one arity-1 `@Composable` content
   * slot whose type carries a context parameter, and a body that hands the context in through `with(…)`.
   * Every arm below is a call over a wrapper of that family, differing only in the binder shape of the slot.
   */
  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable

    @Composable fun Leaf(text: String) { }

    class Ctx(val n: Int)
    class Ctx2(val s: String)

    // ── THE REAL-WORLD SHAPE (a preview container). arity 1, binder = one context parameter.
    @Composable fun CtxBox(content: @Composable context(Ctx) () -> Unit) {
      with(Ctx(1)) { content() }
    }
    @Composable fun Caller() { CtxBox { Leaf("hi") } }

    // ── THE EXTENSION-RECEIVER CONTROL, arity 1. Byte-identical slot after lowering, as an EXTENSION receiver.
    @Composable fun ExtBox(content: @Composable Ctx.() -> Unit) { Ctx(1).content() }
    @Composable fun CallerExt() { ExtBox { Leaf("hi") } }

    // ── THE NON-CONTEXT CONTROL, arity 2. Both of the context arms below exercise the arity-2 binder
    //    branch, so it needs a non-context twin of its own or that branch has
    //    no control. `[ext, value]` is the op-40 pair with no context parameter anywhere in it.
    @Composable fun ExtArgBox(content: @Composable Ctx.(String) -> Unit) { Ctx(1).content("x") }
    @Composable fun CallerExtArg() { ExtArgBox { _ -> Leaf("e") } }

    // ── THE op-40 TWIN. arity 2, binders = the context parameter THEN the value param, the
    //    `[scope, item]` layout, in the order the callee's `invoke` passes them.
    @Composable fun CtxArgBox(content: @Composable context(Ctx) (String) -> Unit) {
      with(Ctx(1)) { content("x") }
    }
    @Composable fun CallerCtxArg() { CtxArgBox { _ -> Leaf("a") } }

    // ── THE op-37 TWIN. Two arity-1 context-parameter slots on one callee.
    @Composable fun MultiCtxBox(
      header: @Composable context(Ctx) () -> Unit,
      content: @Composable context(Ctx) () -> Unit,
    ) {
      with(Ctx(1)) { header(); content() }
    }
    @Composable fun CallerMulti() { MultiCtxBox(header = { Leaf("h") }) { Leaf("c") } }

    // ── THE RESIDUAL. TWO context parameters on one arity-2 slot. op-40's layout is [scope, item] and
    //    the binder resolution takes the FIRST receiver-kind param, so the second has nowhere to land.
    @Composable fun Ctx2Box(content: @Composable context(Ctx, Ctx2) () -> Unit) {
      with(Ctx(1)) { with(Ctx2("s")) { content() } }
    }
    @Composable fun CallerCtx2() { Ctx2Box { Leaf("b") } }
  """

  private fun sidecar(): String {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("context-parameter-content"),
      moduleName = "pre-context-parameter-content",
      sources = mapOf("Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      contextParameters = true,
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val f = File(r.moduleBuildDir, ProducerExclusionsWriter.RELATIVE_PATH)
    assertTrue("the producer exclusion sidecar must be written to $f", f.isFile)
    return f.readText()
  }

  private fun reasonOf(json: String, simpleName: String): String? =
    Regex("\"fqName\": \"demo\\.$simpleName\",\\s*\"reason\": \"([A-Z_]+)\"").find(json)?.groupValues?.get(1)

  private fun detailOf(json: String, simpleName: String): String =
    Regex("\"fqName\": \"demo\\.$simpleName\",.*?\"detail\": \"(.*?)\"", RegexOption.DOT_MATCHES_ALL)
      .find(json)?.groupValues?.get(1).orEmpty()

  /**
   * A caller whose content slot carries a context parameter is covered, i.e. absent from the exclusion list
   * entirely. A message change cannot make this green.
   *
   * Without context-binder support, `demo.Caller` is excluded with a bare `CONTENT_BODY_UNSUPPORTED`
   * reading "`demo.CtxBox { … }`'s content lambda body did not convert".
   */
  @Test fun `a context-parameter content slot converts, and its extension-receiver twin always did`() {
    val json = sidecar()

    // The control, first. Without it the fixture proves nothing about the context parameter specifically:
    // an arm that converts with no context binder shows that everything else here (the wrapper being
    // uncoverable, the `with(…)` in its body, the trivially convertible leaf call) is not what decides
    // coverage.
    assertFalse(
      "the arity-1 EXTENSION-receiver twin must be covered, independently of context-parameter support. " +
        "If this is ever excluded, the context arm below proves nothing about context parameters\n$json",
      json.contains("\"fqName\": \"demo.CallerExt\""),
    )
    assertFalse(
      "…and the arity-2 one, which is the control for the op-40 branch the same rewrite touched. Both " +
        "context arity-2 arms below would still pass if that branch had been broken for every non-context " +
        "shape, so this arm is what makes them mean something\n$json",
      json.contains("\"fqName\": \"demo.CallerExtArg\""),
    )

    // The context-parameter shape itself.
    assertFalse(
      "a caller whose content slot is `@Composable context(Ctx) () -> Unit` must be COVERED. Its lambda " +
        "binds one `IrParameterKind.Context` param, which is the op-18 scope at `params'[0]` exactly as " +
        "an extension receiver is, because the callee's `with(ctx) { content() }` lowers to the same " +
        "`invoke(ctx, composer, changed)`\n$json",
      json.contains("\"fqName\": \"demo.Caller\""),
    )

    // The op-40 twin: a context parameter plus a value binder, in the `[scope, item]` order op-40 pins.
    assertFalse(
      "an arity-2 slot binding a context parameter AND a value param must be covered: the binders land " +
        "in declaration order, which is the order the callee's `invoke(ctx, item, composer, changed)` " +
        "passes them\n$json",
      json.contains("\"fqName\": \"demo.CallerCtxArg\""),
    )

    // The op-37 twin: the same gate, one level out, on each multi-content slot.
    assertFalse(
      "a MULTI-content callee whose slots carry context parameters must be covered: op-37 shape 1 is the " +
        "op-18 contract per slot, so the binder rule is the same rule\n$json",
      json.contains("\"fqName\": \"demo.CallerMulti\""),
    )

    // The named residual, which also keeps the `classifyCall` mirror from being dead code. Two context
    // parameters on one arity-2 slot: op-40's nested space is [scope, item] and the binder resolution takes
    // the first receiver-kind param, so the second has nowhere to land. It must refuse by name, under its
    // own reason code: both histograms group on the code (`ProducerExclusionsWriter.renderExclusions`), so
    // a binder refusal filed under `CONTENT_BODY_UNSUPPORTED` would merge two independent gates into one
    // bucket.
    assertEquals(
      "a two-context-parameter slot is still refused, and under the BINDER code\n$json",
      "CONTENT_BINDER_SHAPE",
      reasonOf(json, "CallerCtx2"),
    )
    val residual = detailOf(json, "CallerCtx2")
    assertTrue(
      "the refusal must name the BINDER gate that actually fired, and the slot kind it fired on, not " +
        "\"…'s content lambda body did not convert\", which would blame the callee's body for a " +
        "slot-shape refusal\n$residual",
      residual.contains("CONTEXT parameter") && residual.contains("Context:demo.Ctx2"),
    )
    assertFalse(
      "the misattributing sentence must not come back for a lambda whose body was never walked\n$residual",
      residual.contains("content lambda body did not convert"),
    )
    // …and the body bucket must be empty here: the binder refusal has its own bucket, so
    // `CONTENT_BODY_UNSUPPORTED` counts only bodies that were actually read.
    assertFalse(
      "no record in this fixture may be filed as a body failure: the one refusal here never walked a " +
        "body\n$json",
      json.contains("CONTENT_BODY_UNSUPPORTED"),
    )

    // Set equality over the whole exclusion list, not membership: with only the assertions above, a shape
    // falling silently out of scope would make every one of them vacuous with nothing turning red. The
    // wrappers are each excluded on their own account (`with(…)` is a plain call, and `ExtArgBox`'s arity-2
    // slot is one op-52 cannot carry). `ExtBox` converts: its `Ctx(1).content()` is an unmarked class's
    // constructor and a scoped op-52 invoke. A registrar-visible callee is never inlined, so its blocker is
    // not its caller's.
    assertEquals(
      "the excluded set must be exactly the five wrappers plus the one residual caller\n$json",
      listOf(
        "demo.CallerCtx2",
        "demo.Ctx2Box",
        "demo.CtxArgBox",
        "demo.CtxBox",
        "demo.ExtArgBox",
        "demo.MultiCtxBox",
      ),
      Regex("\"fqName\": \"(demo\\.[A-Za-z0-9_.]+)\"").findAll(json).map { it.groupValues[1] }.toList().sorted(),
    )
    assertEquals(
      "the exclusion sidecar must account for all thirteen subjects. Read off the run, not guessed; if a fixture arm " +
        "moves these, read the new ones off the run and say what moved\n$json",
      "subjects=13 covered=7 count=6",
      Regex("\"subjects\": (\\d+),\\s*\"covered\": (\\d+),\\s*\"count\": (\\d+)").find(json)
        ?.let { "subjects=${it.groupValues[1]} covered=${it.groupValues[2]} count=${it.groupValues[3]}" },
    )
  }
}
