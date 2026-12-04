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
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.net.URLClassLoader

/**
 * **A local class in a constructor body or a field initializer.** The `_INTERP` sibling's constructor helper
 * (`hotswanInit`) deep-copies the owning class's initializers, and the JVM backend names a copied local class after
 * its original, so the owning class's code and the sibling's copy both use one class name, and one class file
 * survives for the two copies.
 *
 * That is only safe while both copies would have compiled to the same constructor. This pins it over the capture
 * shapes that could differ (the outer instance, a constructor parameter, an init block's local, both, in either order):
 * every constructor call the owning class and the sibling make on a shared class must be one the surviving file
 * declares, and the owning class must construct natively.
 */
class CtorHelperLocalClassTest {

  @get:Rule val tmp = TemporaryFolder()

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """.trimIndent()

  private val shapes = """
    package lc

    class OuterOnly {
      private val q = 1
      val r: Runnable = object : Runnable { override fun run() { println(q) } }
      fun use(): Any = r
    }

    class ParamThenOuter(p: String) {
      private val q = 1
      val r: Runnable = object : Runnable { override fun run() { println(p + q) } }
      fun use(): Any = r
    }

    class OuterThenParam(p: String) {
      private val q = 1
      val r: Runnable = object : Runnable { override fun run() { println(q.toString() + p) } }
      fun use(): Any = r
    }

    class InitLambda(p: String) {
      private val q = 1
      val job: suspend () -> String
      init { job = suspend { p + q } }
      fun use(): Any = job
    }

    class InitLocal(p: String) {
      private val q = 1
      val r: Runnable
      init {
        val local = p.length
        r = object : Runnable { override fun run() { println(local + q) } }
      }
      fun use(): Any = r
    }
  """.trimIndent()

  /** Every `<init>` call [bytes] makes, as owner to descriptors. */
  private fun ctorCalls(bytes: ByteArray): Map<String, Set<String>> {
    val calls = HashMap<String, MutableSet<String>>()
    ClassReader(bytes).accept(
      object : ClassVisitor(Opcodes.ASM9) {
        override fun visitMethod(a: Int, n: String?, d: String?, s: String?, e: Array<out String>?): MethodVisitor =
          object : MethodVisitor(Opcodes.ASM9) {
            override fun visitMethodInsn(op: Int, owner: String, name: String, desc: String, itf: Boolean) {
              if (name == "<init>") calls.getOrPut(owner) { HashSet() } += desc
            }
          }
      },
      0,
    )
    return calls
  }

  private fun declaredCtors(bytes: ByteArray): Set<String> {
    val ctors = HashSet<String>()
    ClassReader(bytes).accept(
      object : ClassVisitor(Opcodes.ASM9) {
        override fun visitMethod(a: Int, n: String?, d: String?, s: String?, e: Array<out String>?): MethodVisitor? {
          if (n == "<init>" && d != null) ctors += d
          return null
        }
      },
      0,
    )
    return ctors
  }

  @Test fun `a local class both copies use is constructed alike by both, and the owner still constructs`() {
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder("lc"),
      sources = mapOf("Interpreter.kt" to interpreterStub, "Shapes.kt" to shapes),
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    val names = r.emittedClassInternalNames().toSet()
    val owners = listOf("OuterOnly", "ParamThenOuter", "OuterThenParam", "InitLambda", "InitLocal").map { "lc/$it" }

    val sharedBy = HashMap<String, Int>()
    val problems = ArrayList<String>()
    for (owner in owners) {
      val sibling = "${owner}_INTERP"
      assertTrue("$owner has no sibling; emitted = $names", sibling in names)
      val siblingCalls = ctorCalls(r.bytesOf(sibling)!!)
      val ownerCalls = ctorCalls(r.bytesOf(owner)!!)
      for ((cls, descs) in siblingCalls) {
        if (!cls.startsWith("$owner$") || "_INTERP" in cls || cls !in names) continue
        sharedBy[owner] = (sharedBy[owner] ?: 0) + 1
        val declared = declaredCtors(r.bytesOf(cls)!!)
        val all = descs + ownerCalls[cls].orEmpty()
        if (!declared.containsAll(all)) problems += "$cls declares $declared, owner calls ${ownerCalls[cls]}, sibling calls $descs"
      }
    }
    // Guards the guard: a shape that shares nothing would pass every assertion below. Anonymous objects share (in a
    // field initializer and in an init block); an init block's suspend lambda does not: the sibling's copy gets a name
    // of its own, `InitLambda_INTERP$hotswanInit$1`, which the build ships apart from the owning class's.
    assertEquals("the shapes that share a local class; emitted = $names", owners.toSet() - "lc/InitLambda", sharedBy.keys)
    assertTrue("the suspend lambda's sibling copy must have its own name", "lc/InitLambda_INTERP\$hotswanInit\$1" in names)
    assertEquals("a shared local class the two copies construct differently", emptyList<String>(), problems)

    // And natively, as ART would: each owner's real constructor builds its local class.
    URLClassLoader(arrayOf(r.classesDir.toURI().toURL()), javaClass.classLoader).use { loader ->
      loader.loadClass("lc.OuterOnly").getConstructor().newInstance()
      for (owner in owners.drop(1)) loader.loadClass(owner.replace('/', '.')).getConstructor(String::class.java).newInstance("p")
    }
  }
}
