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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.Type

// Fixtures compiled by the real Kotlin compiler, so InlineClassLowering is ground truth.

@JvmInline
value class HsStubId(val value: String)

@JvmInline
value class HsStubLongId(val value: Long)

@JvmInline
value class HsStubOuter(val inner: HsStubId)

@JvmInline
value class HsStubItems(val items: List<String>)

class HsStubHolder {
  var raw: String = ""

  fun put(id: HsStubId) {
    raw = id.value
  }

  fun putNullable(id: HsStubId?) {
    raw = id?.value ?: "<null>"
  }

  fun keyOf(id: HsStubId): Any = id.value

  fun echoAny(x: Any): Any = x

  fun longOr(id: HsStubLongId?): Long = id?.value ?: -1L

  fun outer(o: HsStubOuter): Any = o.inner.value

  fun itemsOf(i: HsStubItems): Any = i.items
}

open class HsStubBase {
  open fun label(id: HsStubId): String = id.value

  open fun echo(id: HsStubId): HsStubId = id
}

class HsStubDerived : HsStubBase()

/**
 * Reported as: `copy()` on a data class with a `String`-backed value class threw "Can not set final
 * java.lang.String field ... to ItemId".
 *
 * A dispatch stub is built before `InlineClassLowering`, so it keys `copy(LItemId;I)` and its
 * `arrayOf(...)` hands over `ItemId.box-impl(selected)`, while the interpreted body is
 * `copy-<hash>(Ljava/lang/String;I)`. Each call below is that stub's call: the pre-lowering key with
 * the boxed argument. Before the fix the box was bound into the `String` local as is, and every
 * consumer saw it: a reflective PUTFIELD threw (the report), and an `Any` position silently got the
 * box instead of the string.
 */
class ValueClassStubArgBindingTest {

  private val id = Type.getInternalName(HsStubId::class.java)
  private val longId = Type.getInternalName(HsStubLongId::class.java)
  private val outer = Type.getInternalName(HsStubOuter::class.java)
  private val items = Type.getInternalName(HsStubItems::class.java)
  private val holder = Type.getInternalName(HsStubHolder::class.java)
  private val base = Type.getInternalName(HsStubBase::class.java)
  private val derived = Type.getInternalName(HsStubDerived::class.java)

  private fun dispatcherWith(vararg classes: Class<*>): InterpreterDispatcher {
    val d = InterpreterDispatcher(ClassTable(), ReflectionArtBridge(HsStubHolder::class.java.classLoader))
    for (c in classes) {
      d.register(c.getResourceAsStream("/${Type.getInternalName(c)}.class")!!.use { it.readBytes() })
    }
    return d
  }

  private fun holderCall(key: String, vararg args: Any?): Pair<HsStubHolder, Any?> {
    val h = HsStubHolder()
    val result = dispatcherWith(HsStubHolder::class.java).dispatch(holder, key, arrayOf(h, *args))
    return h to result
  }

  @Test fun `the fixtures lower the way the stub keys assume`() {
    val names = HsStubHolder::class.java.declaredMethods.associate { it.name.substringBefore('-') to Type.getMethodDescriptor(it) }
    assertEquals("(Ljava/lang/String;)V", names["put"])
    // A nullable value class over a non-null reference is unboxed too: the issue's `ItemId?`.
    assertEquals("(Ljava/lang/String;)V", names["putNullable"])
    // Over a primitive, the nullable one stays boxed, so its key and its method agree.
    assertEquals("(L$longId;)J", names["longOr"])
    assertEquals("(Ljava/lang/String;)Ljava/lang/Object;", names["outer"])
    assertEquals("(Ljava/util/List;)Ljava/lang/Object;", names["itemsOf"])
  }

  @Test fun `a boxed String-backed argument reaches PUTFIELD as the String`() {
    val (h, _) = holderCall("put(L$id;)V", HsStubId("a"))
    assertEquals("a", h.raw)
  }

  @Test fun `a nullable String-backed argument binds its String and its null`() {
    assertEquals("b", holderCall("putNullable(L$id;)V", HsStubId("b")).first.raw)
    assertEquals("<null>", holderCall("putNullable(L$id;)V", null).first.raw)
  }

  @Test fun `an Any position receives the underlying String, not the box`() {
    assertEquals("a", holderCall("keyOf(L$id;)Ljava/lang/Object;", HsStubId("a")).second)
  }

  @Test fun `nested value classes unwrap to the leaf the method declares`() {
    assertEquals("a", holderCall("outer(L$outer;)Ljava/lang/Object;", HsStubOuter(HsStubId("a"))).second)
  }

  @Test fun `the match uses the declared underlying type, not the runtime class`() {
    val list = listOf("x")
    assertSame(list, holderCall("itemsOf(L$items;)Ljava/lang/Object;", HsStubItems(list)).second)
  }

  @Test fun `a box the method itself declares is kept`() {
    // `Any` stays `Any` after lowering, so the box is the value. Compared by equality: a value class
    // has no identity.
    val echoed = holderCall("echoAny(Ljava/lang/Object;)Ljava/lang/Object;", HsStubId("a")).second
    assertTrue("expected a box, got ${echoed?.javaClass}", echoed is HsStubId)
    assertEquals(HsStubId("a"), echoed)
    // A nullable primitive-underlying value class stays `L<Vc>;`, and the body unboxes it itself.
    assertEquals(7L, holderCall("longOr(L$longId;)J", HsStubLongId(7L)).second)
  }

  @Test fun `a super call binds its arguments and returns the box its stub casts to`() {
    val d = dispatcherWith(HsStubBase::class.java)
    val receiver = HsStubDerived()
    assertEquals("a", d.dispatch(derived, "super#$base#label(L$id;)Ljava/lang/String;", arrayOf(receiver, HsStubId("a"))))
    // The `super#` stub casts `as HsStubId`, as the ART route's `maybeBoxReturn` provides.
    val echoed = d.dispatch(derived, "super#$base#echo(L$id;)L$id;", arrayOf(receiver, HsStubId("a")))
    assertTrue("expected a box, got ${echoed?.javaClass}", echoed is HsStubId)
    assertEquals(HsStubId("a"), echoed)
  }
}
