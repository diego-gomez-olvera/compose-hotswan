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

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A capture-free `@Composable` lambda inside a non-private `inline` function (for example one `item { }` in a
 * `LazyVerticalGrid`) must not make the whole module fail to compile:
 *
 * ```
 * e: java.lang.RuntimeException: Exception while generating code for:
 * FUN name:getLambda-1 ... declared in ...ComposableSingletons$PlaylistGridKt_INTERP
 *   RETURN
 *     CALL 'internal final fun <get-lambda$-1195403241> () ... declared in
 *           ...ComposableSingletons$PlaylistGridKt'
 * Caused by: java.lang.IllegalStateException: No argument for parameter
 *   VALUE_PARAMETER INSTANCE_RECEIVER kind:DispatchReceiver name:<this> index:0
 * ```
 *
 * Not a reload defect: the app cannot be built at all, which is strictly worse.
 *
 * ### The mechanism
 *
 * `ComposerLambdaMemoization` hoists every capture-free `@Composable` lambda into `ComposableSingletons$<File>Kt`
 * as `lambda$<durableKey>` with a default accessor. When the lambda sits in a non-private `inline` function
 * (`isInPublicInlineScope`), it also emits a second, alias property `lambda-N` whose getter body is built with
 * `ExpressionHelpers.irCall(builder, callee)`, the overload that sets no arguments, dispatch receiver included.
 * That IR is generatable only inside the declaring class, where the JVM backend's accessor-inline optimisation
 * folds the call into a bare `getstatic` of the same class's backing field before `ExpressionCodegen` asks for a
 * receiver. Relocated onto the `_INTERP` sibling the fold cannot happen (the field is `private static` on a class
 * the sibling is not a member of), the raw call survives to codegen, and it fails on the argument Compose never
 * supplied.
 *
 * Every other member of that holder is a default backing-field accessor, which `admitAccessor` refuses, so the
 * holder's sibling is dropped-empty and the holder stays native, which is what the runtime model assumes. The
 * alias getter is the one member that would get in.
 *
 * `ClassSplitter.bodyCallsMemberWithoutReceiver` is the guard; `hotswan.test.receiverlessCallGuard` is its
 * test-only override, and the second test here is the A/B that shows the guard is load-bearing.
 */
class RealComposeReceiverlessCallGuardTest {

  @get:Rule val tmp = TemporaryFolder()

  private val overrideProperty = "hotswan.test.receiverlessCallGuard"

  @After fun clearOverride() {
    System.clearProperty(overrideProperty)
  }

  /** Minimal `Interpreter.dispatch` symbol so the rewrite's INVOKESTATIC resolves. */
  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """.trimIndent()

  /**
   * Shared prelude. `Host` takes an `@[ExtensionFunctionType]` `@Composable` lambda (the `LazyGridScope.item { }`
   * shape, whose hoisted type is `Function3<Scope, Composer, Int, Unit>`) and `Plain` takes a receiver-free one
   * (`Function2<Composer, Int, Unit>`), so a single fixture family can show that the receiver is not the
   * discriminator.
   */
  private val prelude = """
    package demo
    import androidx.compose.runtime.Composable

    interface MyScope
    @Composable fun Host(content: @Composable MyScope.() -> Unit) {}
    @Composable fun Plain(content: @Composable () -> Unit) { content() }
    @Composable fun Leaf() {}
  """.trimIndent()

  private fun compile(dir: String, screen: String): RealComposeK2Compiler.Result =
    RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(dir),
      moduleName = "probe",
      sources = RealComposeK2Compiler.hotswanRuntimeStub +
        ("Interpreter.kt" to interpreterStub) +
        ("Screen.kt" to (prelude + "\n" + screen.trimIndent() + "\n")),
      hotswanPluginOptions = listOf("dispatchRewriteEnabled=true", "instrumentObjects=true"),
    )

  // ── The reproducer ────────────────────────────────────────────────────────────────────────────

  /**
   * The shape in miniature: `internal inline fun <reified T>` holding one capture-free `@Composable` lambda with an
   * extension receiver.
   *
   * Three assertions, because "it compiled" is not the whole claim:
   *  1. the build succeeds;
   *  2. the holder gets no `_INTERP` sibling, the dropped-empty state the runtime's "the holder stays native" model
   *     assumes;
   *  3. the holder's own `getLambda-1$probe` is still Compose's body, folded to a `getstatic`, and not an
   *     `Interpreter.dispatch` stub. Gating only the copy would leave an orphan stub that compiles green and throws
   *     at first paint, so the artifact is asserted, not the exit code.
   */
  @Test fun `a capture-free composable lambda in a non-private inline fun compiles`() {
    val r = compile(
      "internal-inline",
      "@Composable internal inline fun <reified T> Screen() { Host { Leaf() } }",
    )
    assertTrue("build must SUCCEED: ${r.errors}", r.exitOk)
    assertTrue(
      "Compose's lambda holder must stay native — no sibling: ${r.emittedClassInternalNames()}",
      r.bytesOf("demo/ComposableSingletons\$ScreenKt_INTERP") == null,
    )
    val alias = holderMethodNames(r).singleOrNull { it.startsWith("getLambda-") }
    assertEquals(
      "the fixture must actually produce Compose's alias accessor, or this test proves nothing " +
        "(holder methods: ${holderMethodNames(r)})",
      "getLambda-1\$probe",
      alias,
    )
    assertFalse(
      "the alias accessor must keep Compose's body, not a dispatch stub — an orphan stub compiles " +
        "green and throws at first paint",
      holderMethodCallsDispatch(r, alias!!),
    )
  }

  /**
   * Non-vacuity, the A/B. The identical fixture with `hotswan.test.receiverlessCallGuard=false` must reproduce the
   * backend crash verbatim. Without this, the test above could pass for an unrelated reason.
   */
  @Test fun `with the guard disabled the reported backend crash comes straight back`() {
    System.setProperty(overrideProperty, "false")
    val r = compile(
      "guard-off",
      "@Composable internal inline fun <reified T> Screen() { Host { Leaf() } }",
    )
    assertFalse("the guard OFF must still reproduce the crash: ${r.errors}", r.exitOk)
    val crash = r.messages.firstOrNull { "Exception while generating code for" in it }
    assertTrue("expected the codegen crash; messages were ${r.errors}", crash != null)
    assertTrue(
      "…on the SIBLING's copy of the alias accessor: $crash",
      "getLambda-1" in crash!! && "ComposableSingletons\$ScreenKt_INTERP" in crash,
    )
    assertTrue(
      "…and for the reason reported: $crash",
      "No argument for parameter" in crash && "kind:DispatchReceiver" in crash,
    )
  }

  /**
   * The `public inline fun` half of `isInPublicInlineScope`. `reified` is not the trigger and
   * neither is `internal`: an ordinary public `inline fun` with a value parameter is the same shape.
   */
  @Test fun `a public inline fun is the same shape and also compiles`() {
    val r = compile("public-inline", "@Composable inline fun Screen(x: Int) { Host { Leaf() } }")
    assertTrue("build must SUCCEED: ${r.errors}", r.exitOk)
    assertTrue(
      "the holder must still be native: ${r.emittedClassInternalNames()}",
      r.bytesOf("demo/ComposableSingletons\$ScreenKt_INTERP") == null,
    )
  }

  /**
   * The receiver is not the discriminator, and neither is the arity. The same enclosing shape with a receiver-free
   * `@Composable () -> Unit` (hoisted as `Function2<Composer, Int, Unit>`) crashes identically without the guard, so
   * a fix aimed at `@[ExtensionFunctionType]`, at `Function3`, or at the callee's `internal` visibility would leave
   * the family open.
   */
  @Test fun `a receiver-free composable lambda in the same inline fun compiles too`() {
    val r = compile("plain-lambda", "@Composable internal inline fun <reified T> Screen() { Plain { Leaf() } }")
    assertTrue("build must SUCCEED: ${r.errors}", r.exitOk)
    assertTrue(
      "the holder must still be native: ${r.emittedClassInternalNames()}",
      r.bytesOf("demo/ComposableSingletons\$ScreenKt_INTERP") == null,
    )
  }

  // ── Not over-skipping ─────────────────────────────────────────────────────────────────────────

  /**
   * Not over-skipping #1: the enclosing function is what matters. The identical lambda in a non-inline function
   * must be untouched: Compose emits no alias at all, so the holder carries only the durable-key accessor.
   * Asserting the absence of the alias is what makes the reproducer above a discriminator rather than a
   * coincidence.
   */
  @Test fun `the same lambda in a NON-inline function never produces the alias`() {
    val r = compile("non-inline", "@Composable internal fun Screen() { Host { Leaf() } }")
    assertTrue("build must SUCCEED: ${r.errors}", r.exitOk)
    assertTrue(
      "no alias accessor is expected here: ${holderMethodNames(r)}",
      holderMethodNames(r).none { it.startsWith("getLambda-") },
    )
  }

  /**
   * Not over-skipping #2: `private inline` is out of scope too. `isInPublicInlineScope` is false for a `private`
   * inline function, so Compose emits no alias and nothing changes.
   */
  @Test fun `the same lambda in a PRIVATE inline function never produces the alias`() {
    val r = compile(
      "private-inline",
      """
      @Composable private inline fun <reified T> Screen() { Host { Leaf() } }
      @Composable fun Entry() { Screen<Int>() }
      """,
    )
    assertTrue("build must SUCCEED: ${r.errors}", r.exitOk)
    assertTrue(
      "no alias accessor is expected here: ${holderMethodNames(r)}",
      holderMethodNames(r).none { it.startsWith("getLambda-") },
    )
  }

  /**
   * Not over-skipping #3: the guard must not cost an ordinary method its sibling, and a static callee is not the
   * shape it looks for.
   *
   * A member call written in source always carries its receiver, so a normal class is unaffected. The load-bearing
   * half is `viaTopLevel`: a call to a top-level (JVM-`static`) function is receiver-less by design and is legal as
   * it stands, so the predicate must look at whether the callee declares a dispatch-receiver parameter, not merely
   * at whether the call supplies one. A version that skipped that half would leave the other tests green while
   * refusing, in a real app, almost every method (every one that calls a top-level function).
   */
  @Test fun `an ordinary member call still reaches the sibling, and so does a static one`() {
    val r = compile(
      "ordinary",
      """
      fun topLevelHelper(): Int = 7
      class Widget {
        fun outer(): Int = inner() + 1
        fun inner(): Int = 41
        fun viaTopLevel(): Int = topLevelHelper() + 1
      }
      """,
    )
    assertTrue("build must SUCCEED: ${r.errors}", r.exitOk)
    val methods = siblingMethodNames(r, "demo/Widget_INTERP")
    assertTrue(
      "all three members must be copied to the sibling; got $methods",
      methods.containsAll(listOf("outer", "inner", "viaTopLevel")),
    )
    assertTrue(
      "the top-level function's own facade sibling must survive too; got " +
        "${siblingMethodNames(r, "demo/ScreenKt_INTERP")}",
      "topLevelHelper" in siblingMethodNames(r, "demo/ScreenKt_INTERP"),
    )
  }

  // ── Helpers ───────────────────────────────────────────────────────────────────────────────────

  /** The method names Compose's lambda holder actually carries, read off the emitted `.class`. */
  private fun holderMethodNames(r: RealComposeK2Compiler.Result): List<String> {
    val bytes = r.bytesOf("demo/ComposableSingletons\$ScreenKt") ?: return emptyList()
    val node = org.objectweb.asm.tree.ClassNode()
    org.objectweb.asm.ClassReader(bytes).accept(node, 0)
    return node.methods.map { it.name }
  }

  private fun siblingMethodNames(r: RealComposeK2Compiler.Result, internalName: String): List<String> {
    val bytes = r.bytesOf(internalName) ?: return emptyList()
    val node = org.objectweb.asm.tree.ClassNode()
    org.objectweb.asm.ClassReader(bytes).accept(node, 0)
    return node.methods.map { it.name }
  }

  /** `true` if [method] on the holder calls `Interpreter.dispatch`, i.e. it is a dispatch stub. */
  private fun holderMethodCallsDispatch(r: RealComposeK2Compiler.Result, method: String): Boolean {
    val bytes = r.bytesOf("demo/ComposableSingletons\$ScreenKt") ?: return false
    val node = org.objectweb.asm.tree.ClassNode()
    org.objectweb.asm.ClassReader(bytes).accept(node, 0)
    val m = node.methods.firstOrNull { it.name == method } ?: return false
    return m.instructions.any {
      it is org.objectweb.asm.tree.MethodInsnNode &&
        it.owner == "com/skydoves/compose/hotswan/interpreter/runtime/Interpreter" &&
        it.name == "dispatch"
    }
  }
}
