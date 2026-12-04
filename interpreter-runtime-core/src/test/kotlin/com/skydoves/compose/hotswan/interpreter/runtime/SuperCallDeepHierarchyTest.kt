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

import org.junit.Assert.assertEquals
import org.junit.Test
import org.objectweb.asm.Opcodes

/**
 * A super call through three or more class levels must bind the declaration directly above the
 * class that lexically holds the `super` call.
 *
 * `Lookup.findSpecial(refc, name, mt, specialCaller)` re-applies the JVMS `invokespecial` selection
 * relative to `specialCaller`: when `refc != specialCaller.superclass` and
 * `refc.isAssignableFrom(specialCaller)`, the JDK restarts the search at
 * `specialCaller.getSuperclass()` and binds the first declaration it finds walking up to `refc`.
 * Passing the receiver's runtime class therefore starts the search below the class holding the call
 * and selects the intervening override, which on a hot-reloadable class is HotSwan's own dispatch
 * stub (stub, interpreted body, same super call, stub, and so on without bound).
 * [ReflectionArtBridge.invokespecialCurrentClassFor] derives the correct current class instead: the
 * unique class on the receiver's chain whose direct superclass is `refc`.
 *
 * Two-level hierarchies such as [DesktopSuperCallDefaultSdkTest] and
 * [PrivateMethodInvokespecialOnSubclassReceiverTest] cannot catch this: there
 * `refc == specialCaller.superclass`, the one condition under which the JDK skips the re-selection.
 *
 * These tests use the real [ReflectionArtBridge], not [testutil.StubArtBridge], so the `findSpecial`
 * behaviour under test is the shipped one.
 */
class SuperCallDeepHierarchyTest {

  open class A {
    open fun foo(): String = "A.foo"
  }

  /**
   * The intervening override. In a real app this body is HotSwan's dispatch stub, so "selected
   * B.foo" and "recursed forever" are the same event; here it is a plain sentinel so the failure
   * is an assertion rather than a stack overflow.
   */
  open class B : A() {
    override fun foo(): String = "B.foo(this-is-the-dispatch-stub)"
  }

  class C : B()

  /** Four levels: the search must not stop at `B` just because it is nearer to `E`. */
  open class D : B()
  class E : D()

  private val ownerA = A::class.java.name.replace('.', '/')

  private fun superFoo(receiver: Any): Any? =
    ReflectionArtBridge(javaClass.classLoader!!).invoke(
      Opcodes.INVOKESPECIAL,
      ownerA,
      "foo",
      "()Ljava/lang/String;",
      receiver,
      arrayOf<Any?>(),
    )

  @Test
  fun `two levels — the historic case, still correct`() {
    // receiver.javaClass == B and refc (A) is B's direct superclass, so the JDK does not re-select.
    assertEquals("A.foo", superFoo(B()))
  }

  @Test
  fun `three levels — a super-call on a receiver BELOW the overriding class must reach A, not the override`() {
    // Binding the receiver class returns "B.foo(this-is-the-dispatch-stub)": the interpreted body's
    // `super.foo()` re-enters the method it was called from, a StackOverflowError on a real
    // three-level `Fragment` subclass.
    assertEquals("A.foo", superFoo(C()))
  }

  @Test
  fun `four levels — the walk must not stop at the nearest override either`() {
    assertEquals("A.foo", superFoo(E()))
  }

  @Test
  fun `the derived current class is the direct subclass of the owner, not the receiver class`() {
    // Pins the rule itself, so a future refactor that reverts to `receiver.javaClass` fails here
    // with a readable message rather than only through the behavioural tests above.
    val bridge = ReflectionArtBridge(javaClass.classLoader!!)
    val m = ReflectionArtBridge::class.java
      .getDeclaredMethod("invokespecialCurrentClassFor", Class::class.java, Class::class.java)
      .apply { isAccessible = true }
    assertEquals(B::class.java, m.invoke(bridge, A::class.java, C::class.java))
    assertEquals(B::class.java, m.invoke(bridge, A::class.java, E::class.java))
    assertEquals(B::class.java, m.invoke(bridge, A::class.java, B::class.java))
    // No such class on the chain (unrelated receiver): falls back to the receiver class.
    assertEquals(String::class.java, m.invoke(bridge, A::class.java, String::class.java))
    // An interface owner (a `super.<interfaceDefault>()` call) also falls back: an interface can
    // never be a `superclass`, so the walk finds nothing and no separate `isInterface` check is
    // needed.
    assertEquals(C::class.java, m.invoke(bridge, Runnable::class.java, C::class.java))
  }
}
