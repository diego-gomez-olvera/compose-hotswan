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

import com.skydoves.compose.hotswan.interpreter.runtime.testutil.StubArtBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Handle
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode
import java.lang.invoke.MethodHandles
import java.lang.reflect.InvocationTargetException
import java.util.function.Function
import java.util.function.Predicate

/**
 * A `java.lang.reflect.Proxy` intercepts every interface method, including inherited `default`
 * ones, so [InterpreterLambda] must send only the SAM method to the lambda body.
 *
 * `Comparator.reversed()` is a `default` method, yet a `Proxy` routes it to the same
 * [java.lang.reflect.InvocationHandler] as `compare`. Dispatching it to the one `implMethod` the
 * `LambdaMetafactory` call site bound runs a zero-argument call through a `compare`-shaped body:
 * `args` holds only the captures, and [StackInterpreter.loadArgsIntoLocals] walks off the end at the
 * first SAM slot (`ArrayIndexOutOfBoundsException: length=4; index=4`, captureCount twice). The
 * fixture below reproduces those numbers: 4 captured `String`s, an `(SSSSII)I` impl, one
 * `reversed()` call.
 *
 * Both directions are pinned. The SAM method must still reach the interpreted body, so every
 * default-method test is paired with a SAM-method test on the same proxy, and the default-method
 * assertions check the value (`reversed()` really reverses, `negate()` really negates) rather than
 * merely "did not throw": a handler that returned `null` for every default method would also not
 * throw. Three unrelated SAM families ([Comparator], [Function], [Predicate]) keep the handling from
 * being `Comparator`-specific.
 */
class InterpreterLambdaDefaultMethodTest {

  private companion object {
    const val OWNER = "com/example/SortKt"

    /** The `LambdaMetafactory` impl: 4 captured `String`s, then the two SAM `int`s. */
    const val IMPL_NAME = "getComparator\$lambda\$0"
    const val IMPL_DESC = "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;II)I"

    /** The enclosing method whose INVOKEDYNAMIC binds [IMPL_NAME]. */
    const val FACTORY_NAME = "getComparator"
    const val FACTORY_DESC =
      "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/util/Comparator;"

    val LAMBDA_METAFACTORY = Handle(
      Opcodes.H_INVOKESTATIC,
      "java/lang/invoke/LambdaMetafactory",
      "metafactory",
      "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;" +
        "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)" +
        "Ljava/lang/invoke/CallSite;",
      false,
    )

    /**
     * Defined once: `Lookup.defineClass` refuses a duplicate name in the same loader, and three
     * tests need this interface.
     */
    val DOUBLER: Class<*> by lazy { InterpreterLambdaDefaultMethodTest().defineDoublerInterface() }
  }

  /** Hands the interpreter the real host `Class` for the SAM interfaces the fixtures bind. */
  private class SamBridge : StubArtBridge() {
    override fun loadArtClass(internalName: String): Class<*> = when (internalName) {
      "java/util/Comparator" -> Comparator::class.java
      "java/util/function/Function" -> Function::class.java
      "java/util/function/Predicate" -> Predicate::class.java
      else -> super.loadArtClass(internalName)
    }
  }

  // ── fixtures ────────────────────────────────────────────────────────────────────────────────

  private fun staticMethod(
    name: String,
    desc: String,
    maxStack: Int,
    maxLocals: Int,
    build: InsnList.() -> Unit,
  ): MethodNode = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, name, desc, null, null).apply {
    instructions = InsnList().apply(build)
    tryCatchBlocks = mutableListOf()
    this.maxStack = maxStack
    this.maxLocals = maxLocals
  }

  /**
   * `com/example/SortKt` as kotlinc would emit it for
   * `fun getComparator(a: String, b: String, c: String, d: String): Comparator<Int> = Comparator { x, y -> x - y }`:
   * one INVOKEDYNAMIC factory plus the synthetic static body it binds.
   */
  private fun sortKt(): Pair<InterpretedClass, MethodNode> {
    val impl = staticMethod(IMPL_NAME, IMPL_DESC, maxStack = 2, maxLocals = 6) {
      add(VarInsnNode(Opcodes.ILOAD, 4))
      add(VarInsnNode(Opcodes.ILOAD, 5))
      add(InsnNode(Opcodes.ISUB))
      add(InsnNode(Opcodes.IRETURN))
    }
    val factory = staticMethod(FACTORY_NAME, FACTORY_DESC, maxStack = 4, maxLocals = 4) {
      repeat(4) { add(VarInsnNode(Opcodes.ALOAD, it)) }
      add(
        InvokeDynamicInsnNode(
          "compare",
          FACTORY_DESC,
          LAMBDA_METAFACTORY,
          Type.getMethodType("(Ljava/lang/Object;Ljava/lang/Object;)I"),
          Handle(Opcodes.H_INVOKESTATIC, OWNER, IMPL_NAME, IMPL_DESC, false),
          Type.getMethodType("(Ljava/lang/Integer;Ljava/lang/Integer;)I"),
        ),
      )
      add(InsnNode(Opcodes.ARETURN))
    }
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = OWNER
      superName = "java/lang/Object"
      methods.add(factory)
      methods.add(impl)
    }
    return InterpretedClass(cn) to factory
  }

  /** Runs the INVOKEDYNAMIC factory through a real [StackInterpreter] and returns the synthesised SAM. */
  @Suppress("UNCHECKED_CAST")
  private fun comparator(): Comparator<Int> {
    val (ic, factory) = sortKt()
    val classTable = ClassTable().apply { installNew(ic) }
    val interpreter = StackInterpreter(classTable, SamBridge())
    return interpreter.interpret(ic, factory, arrayOf("a", "b", "c", "d")) as Comparator<Int>
  }

  // ── the SAM method: must keep working, in every test below ──────────────────────────────────

  @Test
  fun `the SAM method still reaches the interpreted body`() {
    assertEquals("compare(7, 3) is the interpreted `x - y`", 4, comparator().compare(7, 3))
    assertEquals(-4, comparator().compare(3, 7))
    assertEquals(0, comparator().compare(5, 5))
  }

  // ── default methods ─────────────────────────────────────────────────────────────────────────

  @Test
  fun `a default method is not dispatched into the lambda body`() {
    // Dispatched into the lambda body, this throws
    // ArrayIndexOutOfBoundsException: length=4; index=4  (4 captures, 6-param impl descriptor).
    val reversed = comparator().reversed()
    assertNotNull("Comparator.reversed() must produce a comparator, not crash", reversed)
  }

  @Test
  fun `reversed runs the interface's own default body and calls back into the SAM`() {
    val cmp = comparator()
    val reversed = cmp.reversed()
    // Not merely "did not throw": `Collections.reverseOrder(this)` must have wrapped this proxy,
    // so every answer is the interpreted body's, negated.
    assertEquals(-4, reversed.compare(7, 3))
    assertEquals(4, reversed.compare(3, 7))
    assertEquals(0, reversed.compare(5, 5))
    assertEquals("the un-reversed comparator is unaffected", 4, cmp.compare(7, 3))
  }

  @Test
  fun `a default method that takes arguments forwards them`() {
    val cmp = comparator()
    // thenComparing's default body captures `other` (a second interpreted proxy) and consults it
    // only when `cmp` ties, which pins that the argument array crossed intact.
    val other = comparator()
    val chained = cmp.thenComparing(other)
    assertEquals("primary decides when it can", 4, chained.compare(7, 3))
    assertEquals("tie in the primary falls through to the secondary", 0, chained.compare(5, 5))
  }

  @Test
  fun `default methods work for Function too`() {
    val (ic, _) = sortKt()
    val classTable = ClassTable().apply { installNew(ic) }
    val interpreter = StackInterpreter(classTable, SamBridge())

    @Suppress("UNCHECKED_CAST")
    val f = InterpreterLambda.synthesize(
      samInterface = Function::class.java,
      implHandle = Handle(Opcodes.H_INVOKESTATIC, OWNER, IMPL_NAME, IMPL_DESC, false),
      captures = arrayOf<Any?>("a", "b", "c", "d", 10),
      classLoader = Function::class.java.classLoader ?: ClassLoader.getSystemClassLoader(),
      dispatcher = { _, _, args -> (args[4] as Int) - (args[5] as Int) },
    ) as Function<Int, Int>
    assertEquals("the SAM method still reaches the body", 6, f.apply(4))
    assertEquals("andThen composes without touching the body's arity", 7, f.andThen { it + 1 }.apply(4))
    assertEquals("compose composes on the input side", 5, f.compose<Int> { it + 1 }.apply(4))
    // `interpreter` is deliberately unused here: this case is about the Proxy seam alone.
    assertNotNull(interpreter)
  }

  @Test
  fun `default methods work for Predicate too`() {
    @Suppress("UNCHECKED_CAST")
    val p = InterpreterLambda.synthesize(
      samInterface = Predicate::class.java,
      implHandle = Handle(Opcodes.H_INVOKESTATIC, OWNER, IMPL_NAME, IMPL_DESC, false),
      captures = emptyArray(),
      classLoader = Predicate::class.java.classLoader ?: ClassLoader.getSystemClassLoader(),
      dispatcher = { _, _, args -> (args[0] as Int) > 0 },
    ) as Predicate<Int>
    assertTrue(p.test(1))
    assertFalse("negate() must run Predicate's own default body", p.negate().test(1))
    assertTrue(p.negate().test(-1))
    assertTrue("and() must run Predicate's own default body", p.and { it < 10 }.test(5))
    assertFalse(p.and { it < 10 }.test(50))
  }

  // ── the dispatcher must not even be consulted for a default method ──────────────────────────

  @Test
  fun `the lambda impl dispatcher is never consulted for a default method`() {
    val seen = mutableListOf<String>()

    @Suppress("UNCHECKED_CAST")
    val cmp = InterpreterLambda.synthesize(
      samInterface = Comparator::class.java,
      implHandle = Handle(Opcodes.H_INVOKESTATIC, OWNER, IMPL_NAME, IMPL_DESC, false),
      captures = arrayOf<Any?>("a", "b", "c", "d"),
      classLoader = Comparator::class.java.classLoader ?: ClassLoader.getSystemClassLoader(),
      dispatcher = { _, nameAndDesc, args ->
        seen += nameAndDesc
        (args[4] as Int) - (args[5] as Int)
      },
    ) as Comparator<Int>

    cmp.reversed()
    assertEquals("reversed() must not reach the impl dispatcher at all", emptyList<String>(), seen)

    cmp.compare(9, 2)
    assertEquals("…while the SAM method must", listOf(IMPL_NAME + IMPL_DESC), seen)
  }

  // ── Object methods: pinned so default-method handling cannot disturb them ───────────────────

  @Test
  fun `Object methods never reach the lambda body`() {
    val seen = mutableListOf<String>()
    val cmp = InterpreterLambda.synthesize(
      samInterface = Comparator::class.java,
      implHandle = Handle(Opcodes.H_INVOKESTATIC, OWNER, IMPL_NAME, IMPL_DESC, false),
      captures = arrayOf<Any?>("a", "b", "c", "d"),
      classLoader = Comparator::class.java.classLoader ?: ClassLoader.getSystemClassLoader(),
      dispatcher = { _, nameAndDesc, _ ->
        seen += nameAndDesc
        0
      },
    )
    assertTrue(cmp.toString().startsWith("InterpreterLambda<java.util.Comparator>@"))
    assertEquals(System.identityHashCode(cmp), cmp.hashCode())
    assertTrue("identity equality", cmp == cmp)
    // `java.util.Comparator` re-declares `equals(Object)` as abstract, so it is not enough to key
    // off `declaringClass === Object` if a JVM ever resolves the Method to the interface's copy.
    assertFalse(cmp == Any())
    assertSame(cmp, cmp)
    assertEquals("no Object method may reach the impl dispatcher", emptyList<String>(), seen)
  }

  // ── route 2: the only route Android can take ────────────────────────────────────────────────

  /**
   * `InvocationHandler.invokeDefault` (route 1) does not exist in any Android `android.jar`, so
   * Android always runs route 2 (`Lookup.unreflectSpecial` + `bindTo`), while every test above runs
   * route 1 because it executes on JDK 21. The tests below force route 2 so the shipped path is
   * covered.
   *
   * The interface is ASM-generated into this package rather than borrowed from the JDK because
   * HotSpot's `privateLookupIn` also requires the target's module to be open to the caller's, and
   * `java.base` is not. ART has no modules, so on Android route 2 reaches `java.util.Comparator`
   * just as easily. Generating the interface makes the mechanism (invokespecial of a default onto a
   * Proxy receiver, without re-entering its handler) testable on the host; acquiring the lookup is
   * [PrivateAccessLookup]'s job.
   */
  /**
   * ```java
   * public interface Doubler {
   *   int applyIt(int x);                                     // the SAM
   *   default int twice(int x) { return applyIt(applyIt(x)); } // calls back through the proxy
   *   default int plus(int x, int y) { return applyIt(x) + y; }
   * }
   * ```
   */
  private fun doublerInterface(): Class<*> = DOUBLER

  private fun defineDoublerInterface(): Class<*> {
    val internal = "com/skydoves/compose/hotswan/interpreter/runtime/GeneratedDoubler"
    val cw = ClassWriter(0)
    cw.visit(
      Opcodes.V17,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT or Opcodes.ACC_INTERFACE,
      internal,
      null,
      "java/lang/Object",
      null,
    )
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT, "applyIt", "(I)I", null, null).visitEnd()
    cw.visitMethod(Opcodes.ACC_PUBLIC, "twice", "(I)I", null, null).apply {
      visitCode()
      visitVarInsn(Opcodes.ALOAD, 0)
      visitVarInsn(Opcodes.ALOAD, 0)
      visitVarInsn(Opcodes.ILOAD, 1)
      visitMethodInsn(Opcodes.INVOKEINTERFACE, internal, "applyIt", "(I)I", true)
      visitMethodInsn(Opcodes.INVOKEINTERFACE, internal, "applyIt", "(I)I", true)
      visitInsn(Opcodes.IRETURN)
      visitMaxs(3, 2)
      visitEnd()
    }
    cw.visitMethod(Opcodes.ACC_PUBLIC, "plus", "(II)I", null, null).apply {
      visitCode()
      visitVarInsn(Opcodes.ALOAD, 0)
      visitVarInsn(Opcodes.ILOAD, 1)
      visitMethodInsn(Opcodes.INVOKEINTERFACE, internal, "applyIt", "(I)I", true)
      visitVarInsn(Opcodes.ILOAD, 2)
      visitInsn(Opcodes.IADD)
      visitInsn(Opcodes.IRETURN)
      visitMaxs(3, 3)
      visitEnd()
    }
    cw.visitEnd()
    val bytes = cw.toByteArray()
    // Same package as this test => the lookup can define it and `privateLookupIn` can open it.
    return MethodHandles.lookup().defineClass(bytes)
  }

  private fun doubler(iface: Class<*>, seen: MutableList<String>): Any =
    InterpreterLambda.synthesize(
      samInterface = iface,
      implHandle = Handle(Opcodes.H_INVOKESTATIC, OWNER, IMPL_NAME, IMPL_DESC, false),
      captures = emptyArray(),
      classLoader = iface.classLoader ?: ClassLoader.getSystemClassLoader(),
      dispatcher = { _, nameAndDesc, args ->
        seen += nameAndDesc
        (args[0] as Int) * 2
      },
    )

  @Test
  fun `route 2 - the device route - runs the default body via unreflectSpecial`() {
    val saved = InterfaceDefaultInvoker.forceSpecialLookupRoute
    InterfaceDefaultInvoker.forceSpecialLookupRoute = true
    try {
      val iface = doublerInterface()
      val seen = mutableListOf<String>()
      val d = doubler(iface, seen)

      val applyIt = iface.getMethod("applyIt", Int::class.javaPrimitiveType)
      assertEquals("the SAM still reaches the body on route 2", 6, applyIt.invoke(d, 3))
      seen.clear()

      // `twice` is a real JVM default method; its body calls `applyIt` twice back through the proxy.
      val twice = iface.getMethod("twice", Int::class.javaPrimitiveType)
      assertTrue("fixture sanity: twice must be a default method", twice.isDefault)
      // `specialHandles` is process-global and never self-clears, and `Method.equals` is
      // declaringClass+name+params, so a sibling test that resolved the same key first would make
      // the assertion below pass on a stale cache entry. Clear, assert absent, then assert present,
      // so the proof holds under any JUnit method ordering.
      InterfaceDefaultInvoker.clearSpecialHandles()
      assertFalse("precondition: the route-2 cache must start empty", InterfaceDefaultInvoker.hasSpecialHandleFor(twice))
      assertEquals("2 * (2 * 3) — the default body ran, and re-entered the SAM", 12, twice.invoke(d, 3))
      assertTrue(
        "positive proof route 2 ran: only unreflectSpecial caches a handle, invokeDefault does not",
        InterfaceDefaultInvoker.hasSpecialHandleFor(twice),
      )
      assertEquals(
        "the default body itself must not be dispatched; only its two SAM callbacks",
        listOf(IMPL_NAME + IMPL_DESC, IMPL_NAME + IMPL_DESC),
        seen,
      )

      seen.clear()
      val plus = iface.getMethod("plus", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
      assertEquals("a two-argument default body gets both arguments", 11, plus.invoke(d, 4, 3))
      assertEquals(listOf(IMPL_NAME + IMPL_DESC), seen)
    } finally {
      InterfaceDefaultInvoker.forceSpecialLookupRoute = saved
    }
  }

  // ── the kill switch ─────────────────────────────────────────────────────────────────────────

  @Test
  fun `the kill switch turns the default-method path off`() {
    val saved = InterpreterLambda.defaultMethodsEnabled
    InterpreterLambda.defaultMethodsEnabled = false
    try {
      val ex = runCatching { comparator().reversed() }.exceptionOrNull()
      assertTrue(
        "with the switch OFF the ArrayIndexOutOfBoundsException must come back verbatim — that is " +
          "what makes it a real switch rather than dead code; got: $ex",
        ex is ArrayIndexOutOfBoundsException,
      )
      // …and back on. Set it explicitly rather than restoring `saved`: this test's subject is the
      // ambient flag, so it must not assert default-on behaviour by trusting it.
      InterpreterLambda.defaultMethodsEnabled = true
      assertEquals(-4, comparator().reversed().compare(7, 3))
    } finally {
      InterpreterLambda.defaultMethodsEnabled = saved
    }
  }

  /**
   * Pins the kill switch's input path. The two constants below are what the
   * [InterfaceDefaultInvoker] diagnostic prints and what a user types into `adb shell setprop`; a
   * typo in either would make that instruction silently do nothing while every other test, which
   * exercises only the default-on path, stays green.
   */
  @Test
  fun `the kill switch property names and parsing are exactly what we tell users to type`() {
    assertEquals("debug.hotswan.lambdaDefaults", InterpreterLambda.DEFAULT_METHODS_SYSTEM_PROPERTY)
    assertEquals("hotswan.lambdaDefaults", InterpreterLambda.DEFAULT_METHODS_JVM_PROPERTY)
    // <= 31 chars: the Android property-name limit that applied before API 26, and the envelope
    // every sibling `debug.hotswan.*` knob in this repo stays inside.
    assertTrue(
      "property name must stay within the pre-API-26 31-char limit, was " +
        InterpreterLambda.DEFAULT_METHODS_SYSTEM_PROPERTY.length,
      InterpreterLambda.DEFAULT_METHODS_SYSTEM_PROPERTY.length <= 31,
    )

    val saved = System.getProperty(InterpreterLambda.DEFAULT_METHODS_JVM_PROPERTY)
    try {
      for (off in listOf("false", "FALSE", "False", "0", "off", "OFF", "no", "NO")) {
        System.setProperty(InterpreterLambda.DEFAULT_METHODS_JVM_PROPERTY, off)
        assertFalse("'$off' must disable the route", InterpreterLambda.readDefaultMethodsFlagForTest())
      }
      for (on in listOf("true", "TRUE", "", "  ", "yes", "1", "anything")) {
        System.setProperty(InterpreterLambda.DEFAULT_METHODS_JVM_PROPERTY, on)
        assertTrue("'$on' must leave the route ON (fail-safe default)", InterpreterLambda.readDefaultMethodsFlagForTest())
      }
      System.clearProperty(InterpreterLambda.DEFAULT_METHODS_JVM_PROPERTY)
      assertTrue("unset must default ON", InterpreterLambda.readDefaultMethodsFlagForTest())
    } finally {
      if (saved == null) {
        System.clearProperty(InterpreterLambda.DEFAULT_METHODS_JVM_PROPERTY)
      } else {
        System.setProperty(InterpreterLambda.DEFAULT_METHODS_JVM_PROPERTY, saved)
      }
    }
  }

  // ── exception transparency across the seam ──────────────────────────────────────────────────

  /**
   * The default body must be able to throw through us. `Doubler.twice` calls the SAM from inside its
   * own body, so an exception raised by the interpreted lambda has to cross the seam, and the app
   * must see its own exception, not a reflective wrapper. Route 1 goes through
   * `Method.invoke(InvocationHandler::invokeDefault)`, which wraps in [InvocationTargetException];
   * route 2 goes through `MethodHandle.invokeWithArguments`, which does not. Both are asserted,
   * because only route 2 runs on Android.
   *
   * (The outer [InvocationTargetException] below is the test's own `Method.invoke` on the proxy,
   * one unavoidable level. The assertion is that there is exactly one: `cause` is already the app's
   * exception rather than a second wrapper.)
   */
  private fun assertBodyExceptionIsTransparent(forceRoute2: Boolean) {
    val saved = InterfaceDefaultInvoker.forceSpecialLookupRoute
    InterfaceDefaultInvoker.forceSpecialLookupRoute = forceRoute2
    try {
      val iface = doublerInterface()
      val d = InterpreterLambda.synthesize(
        samInterface = iface,
        implHandle = Handle(Opcodes.H_INVOKESTATIC, OWNER, IMPL_NAME, IMPL_DESC, false),
        captures = emptyArray(),
        classLoader = iface.classLoader ?: ClassLoader.getSystemClassLoader(),
        dispatcher = { _, _, _ -> throw IllegalStateException("from the lambda body") },
      )
      val twice = iface.getMethod("twice", Int::class.javaPrimitiveType)
      InterfaceDefaultInvoker.clearSpecialHandles()
      val outer = runCatching { twice.invoke(d, 3) }.exceptionOrNull()
      // Without this the route-2 case asserts exactly what its route-1 twin does, and a mutant that
      // made `forceSpecialLookupRoute` a no-op would leave it green.
      assertEquals(
        "the route under test must actually be the one that ran",
        forceRoute2,
        InterfaceDefaultInvoker.hasSpecialHandleFor(twice),
      )
      assertTrue("the test's own reflective call wraps once; got: $outer", outer is InvocationTargetException)
      val cause = (outer as InvocationTargetException).cause
      assertTrue(
        "route${if (forceRoute2) " 2" else " 1"}: expected the body's own IllegalStateException with " +
          "no extra wrapper, got: $cause",
        cause is IllegalStateException,
      )
      assertEquals("from the lambda body", cause?.message)
    } finally {
      InterfaceDefaultInvoker.forceSpecialLookupRoute = saved
    }
  }

  /**
   * Route 1 reports the default body's own exception as an [InvocationTargetException], the same
   * shape as route 1 refusing the call. If the route-1 to route-2 fallback treated a thrown body as
   * a route failure, it would re-run the body on route 2: silent corruption for a side-effecting
   * body, since the second run throws the same exception and the caller still sees the right type.
   */
  @Test
  fun `a throwing default body runs exactly once - never re-run by the route fallback`() {
    val iface = doublerInterface()
    var samCalls = 0
    val d = InterpreterLambda.synthesize(
      samInterface = iface,
      implHandle = Handle(Opcodes.H_INVOKESTATIC, OWNER, IMPL_NAME, IMPL_DESC, false),
      captures = emptyArray(),
      classLoader = iface.classLoader ?: ClassLoader.getSystemClassLoader(),
      dispatcher = { _, _, _ ->
        samCalls++
        throw IllegalStateException("boom")
      },
    )
    val twice = iface.getMethod("twice", Int::class.javaPrimitiveType)
    runCatching { twice.invoke(d, 3) }
    assertEquals("the default body must not be executed twice by a route fallback", 1, samCalls)
  }

  @Test
  fun `route 1 - an exception from the lambda body crosses the default body unwrapped`() =
    assertBodyExceptionIsTransparent(forceRoute2 = false)

  @Test
  fun `route 2 - an exception from the lambda body crosses the default body unwrapped`() =
    assertBodyExceptionIsTransparent(forceRoute2 = true)
}
