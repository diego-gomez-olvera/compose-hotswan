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
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode

// Fixtures compiled by the real Kotlin compiler: the overloads below lower to identical descriptors and
// differ only in their mangle hash.

@JvmInline
value class HsUserId(val value: String)

@JvmInline
value class HsPostId(val value: String)

@JvmInline
value class HsMillis(val value: Long)

@JvmInline
value class HsNanos(val value: Long)

class HsOverloads {
  fun load(id: HsUserId): String = "user:" + id.value

  fun load(id: HsPostId): String = "post:" + id.value

  fun load(raw: String): String = "raw:$raw"

  fun span(d: HsMillis): String = "millis:" + d.value

  fun span(d: HsNanos): String = "nanos:" + d.value

  fun span(n: Long): String = "long:$n"

  fun pair(a: HsUserId, b: HsPostId?): String = "user-post"

  fun pair(a: HsPostId, b: HsUserId?): String = "post-user"

  fun swap(id: HsUserId): HsPostId = HsPostId("post-of-" + id.value)

  fun swap(id: HsPostId): HsUserId = HsUserId("user-of-" + id.value)

  internal fun scoped(id: HsUserId): String = "scoped-user"

  internal fun scoped(id: HsPostId): String = "scoped-post"
}

/** Only the plain overload: what a class looks like after a reload edited `only(id: HsUserId)`. */
class HsLonePlain {
  fun only(raw: String): String = "plain:$raw"
}

/**
 * A stub keys its call with the pre-lowering signature, so `load(UserId)` and `load(PostId)` over
 * `String` both reach the class as candidates `load-<h1>(String)` and `load-<h2>(String)`. Resolving
 * to whichever the method table yields first ran the other overload's body, silently, once the
 * argument binding stopped failing on the box. Each pair below shares its candidate set, so a
 * first-match resolver gets at least one of them wrong whatever the table order.
 */
class ValueClassOverloadResolutionTest {

  private val owner = Type.getInternalName(HsOverloads::class.java)
  private val user = "L${Type.getInternalName(HsUserId::class.java)};"
  private val post = "L${Type.getInternalName(HsPostId::class.java)};"
  private val millis = "L${Type.getInternalName(HsMillis::class.java)};"
  private val nanos = "L${Type.getInternalName(HsNanos::class.java)};"

  private val dispatcher = InterpreterDispatcher(ClassTable(), ReflectionArtBridge(HsOverloads::class.java.classLoader)).also {
    it.register(HsOverloads::class.java.getResourceAsStream("/$owner.class")!!.use { s -> s.readBytes() })
  }

  private fun call(key: String, vararg args: Any?): Any? = dispatcher.dispatch(owner, key, arrayOf(HsOverloads(), *args))

  @Test fun `the fixtures are overloads that lower alike`() {
    val names = HsOverloads::class.java.declaredMethods.map { it.name }
    assertEquals(2, names.count { it.startsWith("load-") })
    assertEquals(1, names.count { it == "load" })
    assertEquals(2, names.count { it.startsWith("span-") })
    assertEquals(2, names.count { it.startsWith("swap-") })
    // `internal` appends the module name after the hash.
    assertEquals(2, names.count { it.startsWith("scoped-") && it.contains('$') })
  }

  @Test fun `overloads over the same reference type resolve by value class`() {
    assertEquals("user:a", call("load($user)Ljava/lang/String;", HsUserId("a")))
    assertEquals("post:a", call("load($post)Ljava/lang/String;", HsPostId("a")))
    assertEquals("raw:a", call("load(Ljava/lang/String;)Ljava/lang/String;", "a"))
  }

  @Test fun `overloads over the same primitive resolve by value class, not to the plain one`() {
    assertEquals("millis:5", call("span($millis)Ljava/lang/String;", HsMillis(5)))
    assertEquals("nanos:5", call("span($nanos)Ljava/lang/String;", HsNanos(5)))
    assertEquals("long:5", call("span(J)Ljava/lang/String;", 5L))
  }

  @Test fun `nullable value-class parameters and value-class returns are part of the hash`() {
    assertEquals("user-post", call("pair($user$post)Ljava/lang/String;", HsUserId("a"), null))
    assertEquals("post-user", call("pair($post$user)Ljava/lang/String;", HsPostId("a"), null))
    assertEquals("post-of-a", call("swap($user)$post", HsUserId("a")))
    assertEquals("user-of-a", call("swap($post)$user", HsPostId("a")))
  }

  @Test fun `a lone plain method still answers a value-class key`() {
    val lone = Type.getInternalName(HsLonePlain::class.java)
    val d = InterpreterDispatcher(ClassTable(), ReflectionArtBridge(HsLonePlain::class.java.classLoader))
    d.register(HsLonePlain::class.java.getResourceAsStream("/$lone.class")!!.use { it.readBytes() })
    assertEquals("plain:a", d.dispatch(lone, "only($user)Ljava/lang/String;", arrayOf(HsLonePlain(), HsUserId("a"))))
  }

  @Test fun `a reload's table answers the next lookup of the same key`() {
    fun method(name: String) = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC, name, "(Ljava/lang/String;)V", null, null)
    val ic = InterpretedClass(
      ClassNode().apply {
        version = Opcodes.V17
        this.name = "demo/Reloaded"
        superName = "java/lang/Object"
      },
    )
    ic.replaceMethodTable(hashMapOf("load-AAAAAAA(Ljava/lang/String;)V" to method("load-AAAAAAA")))
    val key = "load($user)V"
    assertEquals("load-AAAAAAA", ic.findDeclaredMethod(key)?.name)
    // The edit renamed the overload; a cached answer from the old table would keep running the old body.
    ic.replaceMethodTable(hashMapOf("load-BBBBBBB(Ljava/lang/String;)V" to method("load-BBBBBBB")))
    assertEquals("load-BBBBBBB", ic.findDeclaredMethod(key)?.name)
  }

  @Test fun `internal overloads resolve past the module suffix`() {
    assertEquals("scoped-user", call("scoped($user)Ljava/lang/String;", HsUserId("a")))
    assertEquals("scoped-post", call("scoped($post)Ljava/lang/String;", HsPostId("a")))
  }
}
