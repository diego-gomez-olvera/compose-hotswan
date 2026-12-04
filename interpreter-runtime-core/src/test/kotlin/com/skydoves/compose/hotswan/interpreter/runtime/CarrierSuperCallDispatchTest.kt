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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode
import java.lang.invoke.MethodHandles

/**
 * A non-`<init>` INVOKESPECIAL on an [InterpreterInstance] carrier must dispatch on the declared
 * owner. Re-resolving `super.foo()` from the receiver's class picks the subclass override, which is
 * the frame that just issued the call, and recurses without bound (or, from a method that does not
 * override `foo`, silently runs the override).
 *
 * `StackInterpreter.invokeWithReceiver` routes every call on a carrier through
 * `dispatchOnInterpreterInstance`, whose `walkInterpreterDispatch` starts at the receiver's class.
 * That is right for INVOKEVIRTUAL/INVOKEINTERFACE and wrong for INVOKESPECIAL, which JVMS resolves
 * from the declared owner.
 *
 * Pinned here, with no Compose and no device:
 *  1. an ART interface's `default` body reached through `super.` must run (value-checked, since
 *     returning the type default would be silent corruption), both through
 *     [StackInterpreter.dispatchOnInterpreterInstance] and through a real [java.lang.reflect.Proxy],
 *     and on route 2 (`unreflectSpecial`), the only route ART has;
 *  2. a `default` inherited from a super-interface, since kotlinc spells the `super.` owner as the
 *     direct supertype and the resolution has to walk;
 *  3. an interpreted superclass reached through `super.` must run the super's body, not the
 *     subclass override;
 *  4. an ART class super (`super.toString()`), which nothing can bind to on a carrier, must
 *     degrade to the carrier-shape answer rather than recurse.
 *
 * Two routes must not change: INVOKEVIRTUAL keeps receiver-class semantics (an override still
 * wins, including when a native `default` body calls back in), and a `private` INVOKESPECIAL on
 * the carrier's own class still resolves.
 */
class CarrierSuperCallDispatchTest {

  private companion object {
    const val CARRIER = "com/example/screen/ScreenKt\$Screen\$connection\$1"
    const val BASE = "com/example/screen/BaseRow"
    const val SUB = "com/example/screen/StickyRow"

    /**
     * Defined once: `Lookup.defineClass` refuses a duplicate name in the same loader, and
     * more than one test needs the interface.
     *
     * Generated into this package so route 2 (`MethodHandles.privateLookupIn` +
     * `unreflectSpecial`, the only route an ART device has) can be granted on a host JVM,
     * where `privateLookupIn` also demands an open module. The shape follows
     * `androidx.compose.ui.input.nestedscroll.NestedScrollConnection`: a `default`
     * `onPreScroll` whose body is a constant "consumed nothing", plus a second default that
     * calls back through the interface so a proxy re-entry is exercised too.
     */
    val SCROLL_SINK: Class<*> by lazy {
      // Force the super-interface into the loader first: `defineClass` does not resolve
      // supertypes, but building a `Proxy` over this one does.
      SCROLL_BASE
      defineScrollSinkInterface()
    }

    /**
     * The super-interface. `onPostScroll`'s `default` body lives here, but kotlinc spells a
     * `super.onPostScroll(...)` in the carrier with the direct supertype as owner, so the
     * resolution has to walk (JVMS 5.4.3.3).
     */
    val SCROLL_BASE: Class<*> by lazy { defineScrollBaseInterface() }

    /** Written by the `void` default's body so the test can prove it actually ran. */
    const val STOP_PROPERTY = "hotswan.test.carrierSuperCall.onStop"

    const val SINK_INTERNAL = "com/skydoves/compose/hotswan/interpreter/runtime/GeneratedScrollSink"
    const val BASE_INTERNAL = "com/skydoves/compose/hotswan/interpreter/runtime/GeneratedScrollBase"

    private fun defineScrollBaseInterface(): Class<*> {
      val cw = ClassWriter(0)
      cw.visit(
        Opcodes.V17,
        Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT or Opcodes.ACC_INTERFACE,
        BASE_INTERNAL,
        null,
        "java/lang/Object",
        null,
      )
      // `default int onPostScroll(int consumed) { return 7; }`
      cw.visitMethod(Opcodes.ACC_PUBLIC, "onPostScroll", "(I)I", null, null).apply {
        visitCode()
        visitIntInsn(Opcodes.BIPUSH, 7)
        visitInsn(Opcodes.IRETURN)
        visitMaxs(1, 2)
        visitEnd()
      }
      cw.visitEnd()
      return MethodHandles.lookup().defineClass(cw.toByteArray())
    }

    private fun defineScrollSinkInterface(): Class<*> {
      val cw = ClassWriter(0)
      cw.visit(
        Opcodes.V17,
        Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT or Opcodes.ACC_INTERFACE,
        SINK_INTERNAL,
        null,
        "java/lang/Object",
        arrayOf(BASE_INTERNAL),
      )
      // `default int onPreScroll(int available) { return 100; }`: the parent body a
      // `super.onPreScroll(...)` must reach.
      cw.visitMethod(Opcodes.ACC_PUBLIC, "onPreScroll", "(I)I", null, null).apply {
        visitCode()
        visitIntInsn(Opcodes.BIPUSH, 100)
        visitInsn(Opcodes.IRETURN)
        visitMaxs(1, 2)
        visitEnd()
      }
      // A value-class-mangled signature, `onPreScroll-OzD1aCk(JI)J`. Kotlin mangles a function
      // whose parameter or return type is a value class (`Offset` -> `J`), and `-` is legal in a
      // JVM method name precisely so the result is uncallable from Java. Dispatch must not
      // assume an identifier-shaped name. Body: `return available + 1L`.
      cw.visitMethod(Opcodes.ACC_PUBLIC, "onPreScroll-OzD1aCk", "(JI)J", null, null).apply {
        visitCode()
        visitVarInsn(Opcodes.LLOAD, 1)
        visitInsn(Opcodes.LCONST_1)
        visitInsn(Opcodes.LADD)
        visitInsn(Opcodes.LRETURN)
        visitMaxs(4, 4)
        visitEnd()
      }
      // A `void`-returning default: `InterfaceDefaultInvoker` hands back `null` for it, which
      // has to meet `pushReturnValue`'s 'V' arm rather than its `mismatch()`. The body writes a
      // system property so "it ran" is provable; a silent no-op would otherwise pass too.
      cw.visitMethod(Opcodes.ACC_PUBLIC, "onStop", "()V", null, null).apply {
        visitCode()
        visitLdcInsn(STOP_PROPERTY)
        visitLdcInsn("ran")
        visitMethodInsn(
          Opcodes.INVOKESTATIC,
          "java/lang/System",
          "setProperty",
          "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
          false,
        )
        visitInsn(Opcodes.POP)
        visitInsn(Opcodes.RETURN)
        visitMaxs(2, 1)
        visitEnd()
      }
      // `default int twice(int a) { return onPreScroll(a) + onPreScroll(a); }`: a default
      // whose body re-enters the receiver virtually, i.e. lands back on the override.
      cw.visitMethod(Opcodes.ACC_PUBLIC, "twice", "(I)I", null, null).apply {
        visitCode()
        visitVarInsn(Opcodes.ALOAD, 0)
        visitVarInsn(Opcodes.ILOAD, 1)
        visitMethodInsn(Opcodes.INVOKEINTERFACE, SINK_INTERNAL, "onPreScroll", "(I)I", true)
        visitVarInsn(Opcodes.ALOAD, 0)
        visitVarInsn(Opcodes.ILOAD, 1)
        visitMethodInsn(Opcodes.INVOKEINTERFACE, SINK_INTERNAL, "onPreScroll", "(I)I", true)
        visitInsn(Opcodes.IADD)
        visitInsn(Opcodes.IRETURN)
        visitMaxs(4, 2)
        visitEnd()
      }
      cw.visitEnd()
      return MethodHandles.lookup().defineClass(cw.toByteArray())
    }
  }

  /**
   * Resolves the generated interfaces for the transitive-interface walk, plus `java/lang/Object`,
   * which is not incidental: without it `tryArtInterfaceSuperDefault` bails at its `runCatching`
   * on [StubArtBridge]'s `NotImplementedError`, and the `isInterface` guard (the only thing keeping
   * an ART-class `super.` off the wrong route on a device, where `Object` always loads) is never
   * reached. Everything else still throws, so a stray ART touch is still pinned.
   */
  private class SinkBridge : StubArtBridge() {
    override fun loadArtClass(internalName: String): Class<*> = when (internalName) {
      SINK_INTERNAL -> SCROLL_SINK
      BASE_INTERNAL -> SCROLL_BASE
      "java/lang/Object" -> Any::class.java
      else -> super.loadArtClass(internalName)
    }
  }

  private fun method(
    name: String,
    desc: String,
    maxStack: Int,
    maxLocals: Int,
    build: MethodNode.() -> Unit,
  ): MethodNode = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC, name, desc, null, null).apply {
    tryCatchBlocks = mutableListOf()
    this.maxStack = maxStack
    this.maxLocals = maxLocals
    build()
  }

  // ── 1. `super.<default>()` into an ART interface ──────────────────────────────────────

  /**
   * `object : GeneratedScrollSink { override fun onPreScroll(a: Int) = super.onPreScroll(a) + a }`
   * as the AGP transform leaves it: DEX-absent, so `NEW` produces a carrier and the body's
   * `super` call is a raw `INVOKESPECIAL <iface>.onPreScroll(I)I`.
   */
  private fun scrollCarrier(): InterpretedClass {
    val onPreScroll = method("onPreScroll", "(I)I", maxStack = 2, maxLocals = 2) {
      instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
      instructions.add(VarInsnNode(Opcodes.ILOAD, 1))
      instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, SINK_INTERNAL, "onPreScroll", "(I)I", true))
      instructions.add(VarInsnNode(Opcodes.ILOAD, 1))
      instructions.add(InsnNode(Opcodes.IADD))
      instructions.add(InsnNode(Opcodes.IRETURN))
    }
    // `override fun twice(a: Int) = super.twice(a)`: a second `super.` hop whose parent
    // body calls back through the receiver virtually, so the round trip is
    // interpreted -> native default -> proxy -> interpreted -> native default.
    val twice = method("twice", "(I)I", maxStack = 2, maxLocals = 2) {
      instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
      instructions.add(VarInsnNode(Opcodes.ILOAD, 1))
      instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, SINK_INTERNAL, "twice", "(I)I", true))
      instructions.add(InsnNode(Opcodes.IRETURN))
    }
    // `override fun onPostScroll(c: Int) = super.onPostScroll(c) + 1`: the `super.` owner is
    // the direct supertype `GeneratedScrollSink`, but the body lives on `GeneratedScrollBase`.
    val onPostScroll = method("onPostScroll", "(I)I", maxStack = 2, maxLocals = 2) {
      instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
      instructions.add(VarInsnNode(Opcodes.ILOAD, 1))
      instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, SINK_INTERNAL, "onPostScroll", "(I)I", true))
      instructions.add(InsnNode(Opcodes.ICONST_1))
      instructions.add(InsnNode(Opcodes.IADD))
      instructions.add(InsnNode(Opcodes.IRETURN))
    }
    // `override fun toString() = super.toString()`: an ART *class* super, which no native
    // body can bind to on a carrier. Must degrade, not recurse.
    val toString = method("toString", "()Ljava/lang/String;", maxStack = 1, maxLocals = 1) {
      instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
      instructions.add(
        MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/Object", "toString", "()Ljava/lang/String;", false),
      )
      instructions.add(InsnNode(Opcodes.ARETURN))
    }
    // A value-class-mangled override closing with `super.`.
    val mangled = method("onPreScroll-OzD1aCk", "(JI)J", maxStack = 4, maxLocals = 4) {
      instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
      instructions.add(VarInsnNode(Opcodes.LLOAD, 1))
      instructions.add(VarInsnNode(Opcodes.ILOAD, 3))
      instructions.add(
        MethodInsnNode(Opcodes.INVOKESPECIAL, SINK_INTERNAL, "onPreScroll-OzD1aCk", "(JI)J", true),
      )
      instructions.add(InsnNode(Opcodes.LRETURN))
    }
    // `override fun onStop() { super.onStop() }`: a `void` default through `super.`.
    val onStop = method("onStop", "()V", maxStack = 1, maxLocals = 1) {
      instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
      instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, SINK_INTERNAL, "onStop", "()V", true))
      instructions.add(InsnNode(Opcodes.RETURN))
    }
    // `fun peekParent(a: Int) = super.onPreScroll(a)`: a method that is not an override of
    // `onPreScroll` yet issues `super.onPreScroll`. A receiver-rooted walk would silently return
    // the override's 105 here, with no crash at all.
    val peekParent = method("peekParent", "(I)I", maxStack = 2, maxLocals = 2) {
      instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
      instructions.add(VarInsnNode(Opcodes.ILOAD, 1))
      instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, SINK_INTERNAL, "onPreScroll", "(I)I", true))
      instructions.add(InsnNode(Opcodes.IRETURN))
    }
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = CARRIER
      superName = "java/lang/Object"
      interfaces = mutableListOf(SINK_INTERNAL)
      methods.add(onPreScroll)
      methods.add(twice)
      methods.add(onPostScroll)
      methods.add(toString)
      methods.add(mangled)
      methods.add(onStop)
      methods.add(peekParent)
    }
    return InterpretedClass(cn)
  }

  @Test
  fun `super into an ART interface default runs the parent body, not the override`() {
    val ic = scrollCarrier()
    val interpreter = StackInterpreter(ClassTable().apply { installNew(ic) }, SinkBridge())

    // The ART-side entry: `NestedScrollNode.onPreScroll` -> the carrier's proxy -> here.
    val result = interpreter.dispatchOnInterpreterInstance(
      InterpreterInstance(ic),
      "onPreScroll(I)I",
      arrayOf<Any?>(5),
    )

    // 100 (the interface default's own body) + 5 (the override's own contribution). A
    // receiver-rooted walk resolves the `super` call straight back to the override and never
    // returns (StackOverflowError).
    assertEquals(105, result)
  }

  @Test
  fun `the same call through the real ART Proxy - the device route`() {
    val ic = scrollCarrier()
    val interpreter = StackInterpreter(ClassTable().apply { installNew(ic) }, SinkBridge())
    val proxy = interpreter.coerceForArtBoundary(InterpreterInstance(ic))

    val onPreScroll = SCROLL_SINK.getMethod("onPreScroll", Int::class.javaPrimitiveType)
    assertEquals(105, onPreScroll.invoke(proxy, 5))

    // `twice`'s override delegates with `super.twice(a)`; the interface's own body then
    // calls `onPreScroll` virtually, twice, which must land back on the interpreted
    // override (105 each) rather than on the interface default (100 each). This pins that
    // dispatch is opcode-scoped: declared owner for the `super.` hop, receiver class for the
    // virtual calls the parent body makes on its way back in. 210, never 200.
    val twice = SCROLL_SINK.getMethod("twice", Int::class.javaPrimitiveType)
    assertEquals(210, twice.invoke(proxy, 5))
  }

  @Test
  fun `route 2 - the device route - the super hop runs via unreflectSpecial`() {
    // Route 1 (`InvocationHandler.invokeDefault`) exists only on a host JVM (it is absent from
    // `android.jar`), so a pass through it would verify a path that never ships. Force the
    // route every ART device takes.
    //
    // `forceSpecialLookupRoute` and `specialHandles` are process-global mutable statics, written
    // by this class and by `InterpreterLambdaDefaultMethodTest`. That is safe only because this
    // module runs the default single-fork sequential test runner; adding `maxParallelForks`
    // would make both files' route-2 checks flaky rather than red.
    val saved = InterfaceDefaultInvoker.forceSpecialLookupRoute
    InterfaceDefaultInvoker.forceSpecialLookupRoute = true
    try {
      val ic = scrollCarrier()
      val interpreter = StackInterpreter(ClassTable().apply { installNew(ic) }, SinkBridge())
      val onPreScroll = SCROLL_SINK.getMethod("onPreScroll", Int::class.javaPrimitiveType)
      assertTrue("fixture sanity: onPreScroll must be a default method", onPreScroll.isDefault)

      // `specialHandles` is process-global and `Method.equals` is declaringClass+name+params,
      // so a sibling test that resolved this key first would leave the proof below true for
      // the wrong reason. Clear, assert absent, then assert present.
      InterfaceDefaultInvoker.clearSpecialHandles()
      assertFalse("precondition: the route-2 cache must start empty", InterfaceDefaultInvoker.hasSpecialHandleFor(onPreScroll))

      assertEquals(
        105,
        interpreter.dispatchOnInterpreterInstance(InterpreterInstance(ic), "onPreScroll(I)I", arrayOf<Any?>(5)),
      )
      assertTrue(
        "positive proof route 2 ran: only unreflectSpecial caches a handle, invokeDefault does not",
        InterfaceDefaultInvoker.hasSpecialHandleFor(onPreScroll),
      )
    } finally {
      InterfaceDefaultInvoker.forceSpecialLookupRoute = saved
    }
  }

  @Test
  fun `an interp-resident declared owner with no matching body falls through to the ART default`() {
    val ic = scrollCarrier()
    // `lazyBaselineProbe` makes almost any class interp-resident on demand, so the declared
    // owner of a `super.` call can be both registered here and still not carry the body; its
    // `_INTERP` sibling only holds what the source declared. Arm 1 must miss and hand over to
    // arm 2 rather than stopping at the interp lookup.
    val emptySink = InterpretedClass(
      ClassNode().apply {
        version = Opcodes.V17
        access = Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT or Opcodes.ACC_INTERFACE
        name = SINK_INTERNAL
        superName = "java/lang/Object"
      },
    )
    val interpreter = StackInterpreter(
      ClassTable().apply {
        installNew(ic)
        installNew(emptySink)
      },
      SinkBridge(),
    )

    assertEquals(
      105,
      interpreter.dispatchOnInterpreterInstance(InterpreterInstance(ic), "onPreScroll(I)I", arrayOf<Any?>(5)),
    )
  }

  @Test
  fun `super resolves a default inherited from a SUPER-interface`() {
    val ic = scrollCarrier()
    val interpreter = StackInterpreter(ClassTable().apply { installNew(ic) }, SinkBridge())

    // 7 (GeneratedScrollBase's body, reached through the GeneratedScrollSink spelling) + 1.
    assertEquals(
      8,
      interpreter.dispatchOnInterpreterInstance(InterpreterInstance(ic), "onPostScroll(I)I", arrayOf<Any?>(0)),
    )
  }

  @Test
  fun `the literal device signature - a value-class-mangled name`() {
    val ic = scrollCarrier()
    val interpreter = StackInterpreter(ClassTable().apply { installNew(ic) }, SinkBridge())

    // `onPreScroll-OzD1aCk(JI)J` is the name a real `NestedScrollConnection` override compiles
    // to: `Offset` erases to `J` and `-OzD1aCk` is Kotlin's value-class mangle. `available + 1`.
    assertEquals(
      42L,
      interpreter.dispatchOnInterpreterInstance(
        InterpreterInstance(ic),
        "onPreScroll-OzD1aCk(JI)J",
        arrayOf<Any?>(41L, 0),
      ),
    )
  }

  @Test
  fun `a void default through super returns the V sentinel and actually runs`() {
    System.clearProperty(STOP_PROPERTY)
    val ic = scrollCarrier()
    val interpreter = StackInterpreter(ClassTable().apply { installNew(ic) }, SinkBridge())

    // `InterfaceDefaultInvoker` hands back `null` for a void body; it must reach
    // `pushReturnValue`'s 'V' arm, not its `mismatch()`.
    interpreter.dispatchOnInterpreterInstance(InterpreterInstance(ic), "onStop()V", arrayOf<Any?>())
    assertEquals("the default body must actually have run", "ran", System.getProperty(STOP_PROPERTY))
    System.clearProperty(STOP_PROPERTY)
  }

  @Test
  fun `super from a method that does NOT override it - the silent half of the defect`() {
    val ic = scrollCarrier()
    val interpreter = StackInterpreter(ClassTable().apply { installNew(ic) }, SinkBridge())

    // `peekParent` issues `super.onPreScroll` without being an override of it, so a
    // receiver-rooted walk does not recurse: it quietly runs the override and returns 105.
    // No crash, wrong value. 100 is the only right answer.
    assertEquals(
      100,
      interpreter.dispatchOnInterpreterInstance(InterpreterInstance(ic), "peekParent(I)I", arrayOf<Any?>(5)),
    )
  }

  @Test
  fun `super into an ART CLASS degrades instead of recursing`() {
    val ic = scrollCarrier()
    val interpreter = StackInterpreter(ClassTable().apply { installNew(ic) }, SinkBridge())

    // A carrier is not an ART instance, so `java.lang.Object.toString()` has nothing to bind
    // to. The contract is the carrier-shape answer, not the StackOverflowError a receiver-rooted
    // walk produces by re-finding this very override.
    val result = interpreter.dispatchOnInterpreterInstance(
      InterpreterInstance(ic),
      "toString()Ljava/lang/String;",
      arrayOf<Any?>(),
    )
    assertTrue("expected the carrier-shape toString, got: $result", (result as String).contains(CARRIER))
  }

  @Test
  fun `the super# facade agrees with the raw opcode on a carrier`() {
    val ic = scrollCarrier()
    val interpreter = StackInterpreter(ClassTable().apply { installNew(ic) }, SinkBridge())

    // `SiblingBodyRetargeter` folds a `super.` call inside an anonymous object in a copied
    // method body into the `super#<owner>#<name+desc>` facade, but leaves one in a field
    // initializer as a raw INVOKESPECIAL. The same source construct therefore reaches the
    // runtime by two doors, and they must agree. The facade must not hand a carrier to
    // `ArtBridge.invoke`: its `findSpecial` binds against the receiver's runtime class
    // (`InterpreterInstance`, which implements nothing) and throws `NoSuchMethodError` into the
    // composition.
    assertEquals(
      100,
      interpreter.dispatchSuperCall(SINK_INTERNAL, "onPreScroll", "(I)I", InterpreterInstance(ic), arrayOf<Any?>(5)),
    )
  }

  @Test
  fun `the super# facade normalizes a void default to Unit, never null`() {
    System.clearProperty(STOP_PROPERTY)
    val ic = scrollCarrier()
    val interpreter = StackInterpreter(ClassTable().apply { installNew(ic) }, SinkBridge())

    // The IR-rewritten call site coerces the dispatch result to the call's declared type; for
    // `Unit` that is `null as Unit` -> NPE. The ART-default route returns a bare `null` for a
    // void body, so the facade's existing normalization has to cover it.
    val result = interpreter.dispatchSuperCall(SINK_INTERNAL, "onStop", "()V", InterpreterInstance(ic), arrayOf<Any?>())
    assertEquals(Unit, result)
    assertEquals("the default body must actually have run", "ran", System.getProperty(STOP_PROPERTY))
    System.clearProperty(STOP_PROPERTY)
  }

  // ── 2. `super.foo()` into an interpreted superclass (no proxy, no interface) ───────────

  private fun baseClass(): InterpretedClass {
    val describe = method("describe", "()I", maxStack = 1, maxLocals = 1) {
      instructions.add(InsnNode(Opcodes.ICONST_1))
      instructions.add(InsnNode(Opcodes.IRETURN))
    }
    // `fun report() = describe()`: an INVOKEVIRTUAL on `this`, declared on the base.
    val report = method("report", "()I", maxStack = 1, maxLocals = 1) {
      instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
      instructions.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, BASE, "describe", "()I", false))
      instructions.add(InsnNode(Opcodes.IRETURN))
    }
    return InterpretedClass(
      ClassNode().apply {
        version = Opcodes.V17
        access = Opcodes.ACC_PUBLIC
        name = BASE
        superName = "java/lang/Object"
        methods.add(describe)
        methods.add(report)
      },
    )
  }

  /** `override fun describe() = super.describe() + 10`, plus a `private` helper. */
  private fun subClass(): InterpretedClass {
    val describe = method("describe", "()I", maxStack = 2, maxLocals = 1) {
      instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
      instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, BASE, "describe", "()I", false))
      instructions.add(IntInsnNode(Opcodes.BIPUSH, 10))
      instructions.add(InsnNode(Opcodes.IADD))
      instructions.add(InsnNode(Opcodes.IRETURN))
    }
    val secret = MethodNode(Opcodes.ASM9, Opcodes.ACC_PRIVATE, "secret", "()I", null, null).apply {
      tryCatchBlocks = mutableListOf()
      maxStack = 1
      maxLocals = 1
      instructions.add(InsnNode(Opcodes.ICONST_3))
      instructions.add(InsnNode(Opcodes.IRETURN))
    }
    // `fun callSecret() = secret()`: kotlinc emits INVOKESPECIAL for a private member.
    val callSecret = method("callSecret", "()I", maxStack = 1, maxLocals = 1) {
      instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
      instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, SUB, "secret", "()I", false))
      instructions.add(InsnNode(Opcodes.IRETURN))
    }
    return InterpretedClass(
      ClassNode().apply {
        version = Opcodes.V17
        access = Opcodes.ACC_PUBLIC
        name = SUB
        superName = BASE
        methods.add(describe)
        methods.add(secret)
        methods.add(callSecret)
      },
    )
  }

  /** A fresh (interpreter, `StickyRow` carrier) pair over the two-class hierarchy. */
  private fun hierarchy(): Pair<StackInterpreter, InterpreterInstance> {
    val sub = subClass()
    val table = ClassTable().apply {
      installNew(baseClass())
      installNew(sub)
    }
    return StackInterpreter(table, StubArtBridge()) to InterpreterInstance(sub)
  }

  @Test
  fun `super into an interpreted superclass runs the SUPER body`() {
    val (interpreter, sub) = hierarchy()

    // 1 (Base.describe) + 10 (the override's own contribution). A receiver-rooted
    // `walkInterpreterDispatch(sub.ic, "describe()I")` re-finds the override and overflows the
    // stack: the same dispatch decision with no interface, no Proxy and no Compose.
    assertEquals(11, interpreter.dispatchOnInterpreterInstance(sub, "describe()I", arrayOf<Any?>()))
  }

  // ── the routes that must not change ───────────────────────────────────────────────────

  @Test
  fun `INVOKEVIRTUAL on a carrier still dispatches on the receiver class`() {
    val (interpreter, sub) = hierarchy()

    // `report()` is declared on Base and does `INVOKEVIRTUAL Base.describe()`. The receiver
    // is a `StickyRow` carrier, so the override must win: 11, not Base's 1.
    assertEquals(11, interpreter.dispatchOnInterpreterInstance(sub, "report()I", arrayOf<Any?>()))
  }

  @Test
  fun `private INVOKESPECIAL on the carrier's own class still resolves`() {
    val (interpreter, sub) = hierarchy()

    assertEquals(3, interpreter.dispatchOnInterpreterInstance(sub, "callSecret()I", arrayOf<Any?>()))
  }
}
