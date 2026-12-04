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

import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.jetbrains.org.objectweb.asm.tree.TypeInsnNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * **The function-arity probe must never guard a dispatch stub's return.**
 *
 * A rewritten `object` property getter that returns a `@Composable (A, B) -> Unit` can throw
 * `ClassCastException: ComposableLambdaImpl cannot be cast to kotlin.jvm.functions.Function4`. Compose's
 * live-edit boundary swallows it, so the user sees a blank screen with a live process and no FATAL.
 *
 * The mechanism is not "ComposableLambdaImpl is not a Function4" (it is one). `irAs` emits
 * `IrTypeOperator.CAST`, and the JVM backend puts
 * `TypeIntrinsics.beforeCheckcastToFunctionOfArity(value, N)` in front of the `CHECKCAST` for a
 * `kotlin.FunctionN` target. That probe resolves the arity with `TypeIntrinsics.getFunctionArity`, a linear
 * ascending `instanceof` cascade that returns at the first match, so it reports the lowest `FunctionN` a
 * value implements. Compose's `ComposableLambda` extends `Function2` through `Function21`, so every
 * `ComposableLambdaImpl` answers 2 and every arity != 2 probe throws, while the `CHECKCAST` on the very
 * next instruction would have passed.
 *
 * The three tests below form one chain:
 *  1. [`the arity probe is unsound for a real ComposableLambdaImpl`] pins the *premise* against the real
 *     Compose runtime and the real kotlin-stdlib. If Compose ever collapses `ComposableLambda` to a single
 *     `FunctionN`, or the stdlib stops answering the lowest arity, this test reports it.
 *  2. [`no dispatch stub carries the arity probe, and every other guard survives`] pins the *emitted
 *     bytecode*, shape by shape, including the guards that must not change.
 *  3. [`a rewritten getter really returns a ComposableLambdaImpl`] executes the emitted stub against a real
 *     `ComposableLambdaImpl`, the closest in-process analogue of the on-device symptom.
 */
class RealComposeDispatchReturnCastTest {

  @get:Rule val tmp = TemporaryFolder()

  /**
   * `Interpreter` must be an `object` (the builder emits `irGetObject`), and `dispatch` must resolve.
   * The handler is a `@JvmField` (a plain static field, never a method), so [HANDLER_FIELD] can be set
   * from the test even though everything in this package is exclude-patterned out of instrumentation
   * (which it must be: a rewritten `Interpreter.dispatch` would dispatch to itself forever).
   */
  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime

    object Interpreter {
      @JvmField var handler: ((String, String, Array<Any?>) -> Any?)? = null
      fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? =
        handler?.invoke(internalName, nameAndDesc, args)
    }
  """.trimIndent()

  /**
   * `Fallbacks` is the crashing shape: a top-level Kotlin `object` whose `DEFINED` property getter
   * returns a `@Composable` function type. The rest are the controls that pin what the carve-out must
   * not touch.
   */
  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable

    interface Handler : (Int) -> Unit

    object Fallbacks {
      val errorFallback: @Composable (Throwable, () -> Unit) -> Unit
        get() = { _, _ -> }

      val oneArgFallback: @Composable (Throwable) -> Unit
        get() = { _ -> }

      val nullableFallback: (@Composable (Throwable, () -> Unit) -> Unit)?
        get() = null

      val plainFn: (Int, Int, Int, Int) -> Unit
        get() = { _, _, _, _ -> }

      val suspendFn: suspend (Int) -> Unit
        get() = { _ -> }

      val handler: Handler
        get() = object : Handler { override fun invoke(p1: Int) {} }

      val marker: Function<Unit>
        get() = { }

      val name: String get() = "n"

      val count: Int get() = 7

      val boxedCount: Int? get() = 7
    }
  """.trimIndent()

  // ── 1. the premise: the probe is unsound for a real ComposableLambdaImpl ─────────────────────────

  @Test fun `the arity probe is unsound for a real ComposableLambdaImpl`() {
    val loader = RealComposeK2Compiler.classLoaderFor(compileFixture("premise"))
    val lambda = newComposableLambdaImpl(loader)

    // (a) It genuinely is a Function4: the CHECKCAST the probe precedes would have passed.
    assertTrue(
      "ComposableLambdaImpl must implement Function4 — if this ever fails the premise of the whole " +
        "carve-out changed and the KDoc on DispatchBodyBuilder.irDispatchResultAs is stale",
      Class.forName("kotlin.jvm.functions.Function4").isInstance(lambda),
    )

    // (b) …but the stdlib reports its arity as the lowest FunctionN it implements.
    val typeIntrinsics = Class.forName("kotlin.jvm.internal.TypeIntrinsics")
    val arity = typeIntrinsics
      .getMethod("getFunctionArity", Any::class.java)
      .invoke(null, lambda) as Int
    assertEquals(
      "getFunctionArity must answer the LOWEST implemented FunctionN (ComposableLambda starts at " +
        "Function2), not the declared arity",
      2,
      arity,
    )

    // (c) …so the probe a checked cast to Function4 would emit throws, on a value that is a Function4.
    val probe = typeIntrinsics
      .getMethod("beforeCheckcastToFunctionOfArity", Any::class.java, Int::class.javaPrimitiveType)
    try {
      probe.invoke(null, lambda, 4)
      fail("beforeCheckcastToFunctionOfArity(composableLambda, 4) was expected to throw")
    } catch (e: java.lang.reflect.InvocationTargetException) {
      assertTrue(
        "expected a ClassCastException naming Function4, got ${e.targetException}",
        e.targetException is ClassCastException &&
          e.targetException.message.orEmpty().contains("kotlin.jvm.functions.Function4"),
      )
    }
    // Control: the same probe at the arity the cascade actually reports does not throw.
    probe.invoke(null, lambda, 2)
  }

  // ── 2. the emitted bytecode ─────────────────────────────────────────────────────────────────────

  @Test fun `no dispatch stub carries the arity probe, and every other guard survives`() {
    val cn = ClassNode().also {
      ClassReader(requireNotNull(compileFixture("emit").bytesOf("demo/Fallbacks")) { "demo/Fallbacks" })
        .accept(it, ClassReader.SKIP_FRAMES)
    }

    // Blanket: not one method in the rewritten class may probe an arity.
    val probing = cn.methods.filter { ARITY_PROBE in calls(it) }
    assertTrue("no method may emit the arity probe, but these do: ${probing.map { it.name }}", probing.isEmpty())

    // The crashing shape: null check kept, probe gone, CHECKCAST kept.
    assertGuards(
      cn,
      "getErrorFallback",
      nullChecked = true,
      probed = false,
      checkCast = "kotlin/jvm/functions/Function4",
    )
    assertGuards(
      cn,
      "getOneArgFallback",
      nullChecked = true,
      probed = false,
      checkCast = "kotlin/jvm/functions/Function3",
    )
    // A nullable target never had a null check to begin with; it must not acquire one.
    assertGuards(
      cn,
      "getNullableFallback",
      nullChecked = false,
      probed = false,
      checkCast = "kotlin/jvm/functions/Function4",
    )
    // The carve-out is keyed on the mechanism, not on `@Composable`: a plain function type of the same
    // JVM arity is just as unsound a probe target and gets the same treatment.
    assertGuards(
      cn,
      "getPlainFn",
      nullChecked = true,
      probed = false,
      checkCast = "kotlin/jvm/functions/Function4",
    )

    // ── controls: everything the carve-out must leave byte-identical ──
    // A suspend function type is not a `kotlin.FunctionN` classifier, so the backend never probed it;
    // it must stay on the fully checked path.
    assertGuards(
      cn,
      "getSuspendFn",
      nullChecked = true,
      probed = false,
      checkCast = "kotlin/jvm/functions/Function2",
    )
    // `kotlin.Function` (the arity-less marker) is outside the regex too.
    assertGuards(cn, "getMarker", nullChecked = true, probed = false, checkCast = "kotlin/Function")
    // Plain reference type: fully checked.
    assertGuards(cn, "getName", nullChecked = true, probed = false, checkCast = "java/lang/String")
    // Primitive: fully checked and still unboxed.
    assertGuards(cn, "getCount", nullChecked = true, probed = false, checkCast = "java/lang/Integer")
    assertTrue(
      "the primitive return must still unbox",
      "java/lang/Integer.intValue()I" in calls(method(cn, "getCount")),
    )
  }

  // ── 3. the symptom, executed ────────────────────────────────────────────────────────────────────

  @Test fun `a rewritten getter really returns a ComposableLambdaImpl`() {
    val result = compileFixture("exec")
    val loader = RealComposeK2Compiler.classLoaderFor(result)
    val lambda = newComposableLambdaImpl(loader)

    // Stand in for the interpreter: hand the stub back the ComposableLambdaImpl a reloaded body would
    // have produced. With the arity probe in the stub, the getter call below throws the CCE.
    val interpreter = loader.loadClass("com.skydoves.compose.hotswan.interpreter.runtime.Interpreter")
    interpreter.getField(HANDLER_FIELD).set(
      interpreter.getField("INSTANCE").get(null),
      { _: String, _: String, _: Array<Any?> -> lambda },
    )

    val fallbacks = loader.loadClass("demo.Fallbacks")
    val instance = fallbacks.getField("INSTANCE").get(null)
    val getter = fallbacks.getMethod("getErrorFallback")
    assertEquals(
      "the stub must still be typed Function4 — a widened signature would make this vacuous",
      "kotlin.jvm.functions.Function4",
      getter.returnType.name,
    )

    val returned = try {
      getter.invoke(instance)
    } catch (e: java.lang.reflect.InvocationTargetException) {
      throw AssertionError(
        "the rewritten getter must hand the ComposableLambdaImpl straight through; instead it threw " +
          "${e.targetException} — this is the blank-screen failure",
        e.targetException,
      )
    }
    assertSame("the very object the interpreter returned must come back out", lambda, returned)
  }

  // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

  private fun compileFixture(dirName: String): RealComposeK2Compiler.Result {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(dirName),
      moduleName = "arity$dirName",
      sources = mapOf("Interpreter.kt" to interpreterStub, "Fallbacks.kt" to fixture),
      hotswanPluginOptions = listOf(
        "dispatchRewriteEnabled=true",
        "instrumentObjects=true",
        // The stub `Interpreter` is itself an `object`; instrumenting it would rewrite `dispatch` into a
        // call to `dispatch`. Production never faces this: the real facade ships pre-compiled.
        "excludePatterns=com.skydoves.compose.hotswan.interpreter.runtime.**",
      ),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    assertNotNull("demo/Fallbacks must be emitted; got ${r.emittedClassInternalNames()}", r.bytesOf("demo/Fallbacks"))
    return r
  }

  /**
   * A real `ComposableLambdaImpl` from the resolved Compose runtime, built through its public
   * `(key, tracked, block)` constructor. Loaded through [loader] so its `kotlin.jvm.functions.*`
   * supertypes are the same classes this test sees (the loader is parented to the test's own).
   */
  private fun newComposableLambdaImpl(loader: ClassLoader): Any =
    loader.loadClass("androidx.compose.runtime.internal.ComposableLambdaImpl")
      .getConstructor(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Any::class.java)
      .newInstance(1, false, null)

  private fun method(cn: ClassNode, name: String): MethodNode =
    cn.methods.singleOrNull { it.name == name }
      ?: throw AssertionError("no single method named $name in ${cn.methods.map { m -> m.name }}")

  private fun calls(m: MethodNode): List<String> =
    m.instructions.toArray().filterIsInstance<MethodInsnNode>().map { "${it.owner}.${it.name}${it.desc}" }

  private fun checkCasts(m: MethodNode): List<String> =
    m.instructions.toArray().filterIsInstance<TypeInsnNode>()
      .filter { it.opcode == Opcodes.CHECKCAST }.map { it.desc }

  /**
   * Assert the exact guard set on one rewritten accessor: whether it null-checks, whether it probes an
   * arity, and what it `CHECKCAST`s to. Every argument is asserted in both directions, so flipping any
   * one of them fails.
   */
  private fun assertGuards(cn: ClassNode, name: String, nullChecked: Boolean, probed: Boolean, checkCast: String) {
    val m = method(cn, name)
    val called = calls(m)
    assertEquals(
      "$name: Intrinsics.checkNotNull presence — a non-null return must keep its null check, a nullable " +
        "one must not gain one. calls=$called",
      nullChecked,
      called.any { it.startsWith("kotlin/jvm/internal/Intrinsics.checkNotNull") },
    )
    assertEquals("$name: arity-probe presence. calls=$called", probed, ARITY_PROBE in called)
    assertTrue(
      "$name: must still CHECKCAST to $checkCast — dropping it would make the cast unchecked, which is " +
        "NOT what the carve-out does. checkcasts=${checkCasts(m)}",
      checkCast in checkCasts(m),
    )
    assertTrue(
      "$name: must still be a dispatch stub, or this assertion proves nothing. calls=$called",
      called.any { it.startsWith("com/skydoves/compose/hotswan/interpreter/runtime/Interpreter.dispatch") },
    )
  }

  private companion object {
    const val ARITY_PROBE: String =
      "kotlin/jvm/internal/TypeIntrinsics.beforeCheckcastToFunctionOfArity(Ljava/lang/Object;I)Ljava/lang/Object;"

    /** `@JvmField var handler` on the stub object: a static field, so it is never dispatch-rewritten. */
    const val HANDLER_FIELD: String = "handler"
  }
}
