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
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.net.URLClassLoader
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/**
 * [SkipReasonCode.UNCOPYABLE_LOCAL_CLASS]: a class whose constructor code creates a local class or anonymous object
 * that HotSwan copies, and that no copy can compile to the APK's class, stays native (#39:
 * `private val store = object : ChunkStore { override suspend fun … }`).
 *
 * The oracles read the compiled classes, not the guard: D8 rejects a class with a field declared twice or more than
 * one `@DebugMetadata`, and the APK strips `_INTERP` classes, so an app class whose code uses one throws
 * `NoClassDefFoundError`. With the guard off, the classes those oracles flag must be exactly the ones the guard
 * refuses with it on. This harness compiles with the catalog Kotlin (2.4); 2.3 is covered on a device.
 */
class UncopyableLocalClassTest {

  @get:Rule val tmp = TemporaryFolder()

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """.trimIndent()

  // Each `fetch` suspends and then reads the result, so it is not a tail call and needs a continuation class. Each
  // refused owner has a field initializer or a constructor property, so it gets constructor helpers that copy it.
  private val shapes = """
    package lc

    import kotlin.coroutines.Continuation
    import kotlin.coroutines.suspendCoroutine

    class Envelope<T>(val data: T)

    class Source {
      var pending: Continuation<Unit>? = null
      suspend fun load(id: String, flag: Boolean): Envelope<String> {
        suspendCoroutine<Unit> { pending = it }
        return Envelope(id + flag)
      }
      suspend fun text(id: String): String {
        suspendCoroutine<Unit> { pending = it }
        return id
      }
      fun describe(): String = "d"
      fun work() {}
    }

    interface Store {
      suspend fun fetch(id: String, flag: Boolean): String
    }

    interface Starter {
      fun start(): suspend () -> String
    }

    interface Plain {
      fun start(): () -> String
    }

    class FieldObject(private val source: Source) {
      private val store = object : Store {
        override suspend fun fetch(id: String, flag: Boolean) = source.load(id, flag).data
      }
      private val tag = "t"
      fun use(): String = tag + store
    }

    class InitObject(source: Source) {
      private val store: Store
      init {
        store = object : Store {
          override suspend fun fetch(id: String, flag: Boolean) = source.load(id, flag).data
        }
      }
      private val tag = "t"
      fun use(): String = tag + store
    }

    class InitLocalClass(source: Source) {
      private val store: Store
      init {
        class Local : Store {
          override suspend fun fetch(id: String, flag: Boolean) = source.load(id, flag).data
        }
        store = Local()
      }
      private val tag = "t"
      fun use(): String = tag + store
    }

    class DefaultParam(
      private val source: Source,
      private val store: Store = object : Store {
        override suspend fun fetch(id: String, flag: Boolean) = source.load(id, flag).data
      },
    ) {
      fun use(): String = "t" + store
    }

    class NestedLambda(private val source: Source) {
      private val store = object : Store {
        override suspend fun fetch(id: String, flag: Boolean): String {
          val wrap: suspend () -> String = { source.load(id, flag).data + "!" }
          return wrap() + "?"
        }
      }
      private val tag = "t"
      fun use(): String = tag + store
    }

    class LambdaInObject(private val source: Source) {
      private val store = object : Starter {
        override fun start(): suspend () -> String = { source.load("id", true).data + "#" }
      }
      private val tag = "t"
      fun use(): String = tag + store
    }

    class RefInObject(private val source: Source) {
      private val store = object : Plain {
        override fun start(): () -> String = source::toString
      }
      private val tag = "t"
      fun use(): String = tag + store
    }

    class TailCallObject(private val source: Source) {
      private val store = object : Store {
        override suspend fun fetch(id: String, flag: Boolean): String = source.text(id)
      }
      private val tag = "t"
      fun use(): String = tag + store
    }

    class InlineRefInObject(private val source: Source) {
      private val store = object : Plain {
        override fun start(): () -> String {
          val names = listOf(source).map(Source::describe)
          val thread = Thread(source::work)
          return { names.first() + thread.name }
        }
      }
      private val tag = "t"
      fun use(): String = tag + store
    }

    class PlainLambdaInObject(private val source: Source) {
      private val store = object : Plain {
        override fun start(): () -> String = { source.toString() + "#" }
      }
      private val tag = "t"
      fun use(): String = tag + store
    }

    class DirectSuspendLambda(private val source: Source) {
      private val job: suspend () -> String = { source.load("id", true).data }
      private val tag = "t"
      fun use(): String = tag + job
    }

    class MethodObject(private val source: Source) {
      private val tag = "t"
      fun make(): Store = object : Store {
        override suspend fun fetch(id: String, flag: Boolean) = source.load(id, flag).data + tag
      }
    }

    class ExternalSuper(private val source: Source) : java.lang.Thread() {
      private val store = object : Store {
        override suspend fun fetch(id: String, flag: Boolean) = source.load(id, flag).data
      }
      fun use(): String = "t" + store
    }

    class InitOnly(source: Source) {
      private val store: Store
      init {
        store = object : Store {
          override suspend fun fetch(id: String, flag: Boolean) = source.load(id, flag).data
        }
      }
      fun use(): String = "t" + store
    }
  """.trimIndent()

  private val refused = setOf(
    "FieldObject",
    "InitObject",
    "InitLocalClass",
    "DefaultParam",
    "NestedLambda",
    "LambdaInObject",
    "RefInObject",
    "TailCallObject",
  )

  /**
   * Refused although it compiles fine without the guard: a suspend function that only tail-calls writes no
   * continuation class, but tail calls are decided in bytecode, after the guard runs.
   */
  private val refusedWithoutDefect = setOf("TailCallObject")

  /**
   * Keep their siblings: no local class (a lambda directly in the initializer), a reference that is inlined or
   * SAM-converted, a class copied out of a method rather than the constructor, or a constructor HotSwan does not copy
   * (an external super, state set only in `init`).
   */
  private val admitted = setOf(
    "PlainLambdaInObject",
    "InlineRefInObject",
    "DirectSuspendLambda",
    "MethodObject",
    "ExternalSuper",
    "InitOnly",
  )

  private class Compiled(val result: InProcessKotlinCompiler.Result, val skips: List<SkipRecord>) {
    val names: List<String> = result.emittedClassInternalNames()
    fun bytes(name: String): ByteArray = result.bytesOf(name)!!
  }

  private fun compile(name: String): Compiled {
    val skips = ArrayList<SkipRecord>()
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder(name),
      sources = mapOf("Interpreter.kt" to interpreterStub, "Shapes.kt" to shapes),
      skipSink = skips,
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    return Compiled(r, skips)
  }

  private class Shape(val duplicateFields: List<String>, val debugMetadata: Int, val codeReferences: Set<String>)

  private fun shapeOf(bytes: ByteArray): Shape {
    val seen = HashSet<String>()
    val duplicates = ArrayList<String>()
    val references = HashSet<String>()
    var debugMetadata = 0
    ClassReader(bytes).accept(
      object : ClassVisitor(Opcodes.ASM9) {
        override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
          if (descriptor == "Lkotlin/coroutines/jvm/internal/DebugMetadata;") debugMetadata++
          return null
        }

        override fun visitField(a: Int, n: String, d: String, s: String?, v: Any?): FieldVisitor? {
          if (!seen.add("$n:$d")) duplicates += "$n:$d"
          return null
        }

        override fun visitMethod(a: Int, n: String?, d: String?, s: String?, e: Array<out String>?): MethodVisitor =
          object : MethodVisitor(Opcodes.ASM9) {
            override fun visitTypeInsn(opcode: Int, type: String) {
              references += type
            }

            override fun visitMethodInsn(op: Int, owner: String, name: String, desc: String, itf: Boolean) {
              references += owner
            }

            override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
              references += owner
            }
          }
      },
      0,
    )
    return Shape(duplicates, debugMetadata, references)
  }

  /** The owner a class belongs to: `lc/FieldObject$store$1$fetch$1` and `lc/FieldObject_INTERP$…` to `FieldObject`. */
  private fun ownerOf(name: String): String = name.removePrefix("lc/").substringBefore('$').removeSuffix("_INTERP")

  /** Owners with a class D8 rejects: a field declared twice or more than one `@DebugMetadata`. */
  private fun d8Rejects(c: Compiled): Set<String> = c.names.filter { name ->
    val shape = shapeOf(c.bytes(name))
    shape.duplicateFields.isNotEmpty() || shape.debugMetadata > 1
  }.map(::ownerOf).toSet()

  /** Owners with an app class whose code uses an `_INTERP` class, which the APK strips. */
  private fun danglingInApk(c: Compiled): Set<String> = c.names
    .filter { "_INTERP" !in it && it.startsWith("lc/") }
    .filter { name -> shapeOf(c.bytes(name)).codeReferences.any { "_INTERP" in it } }
    .map(::ownerOf).toSet()

  private fun siblingOwners(c: Compiled): Set<String> = (refused + admitted).filter { "lc/${it}_INTERP" in c.names }.toSet()

  @Test fun `a class whose constructor creates an uncopyable object stays native and still runs`() {
    val c = compile("guarded")

    assertEquals("owners that got a sibling", admitted, siblingOwners(c))
    assertEquals(
      "classes refused as uncopyable",
      refused.map { "lc.$it" }.toSet(),
      c.skips.filter { it.reasonCode == SkipReasonCode.UNCOPYABLE_LOCAL_CLASS }.map { it.fqClassName }.toSet(),
    )
    assertEquals("owners with a class D8 rejects", emptySet<String>(), d8Rejects(c))
    assertEquals("owners with an app class that uses a stripped class", emptySet<String>(), danglingInApk(c))

    // Natively, as ART would: each refused owner's own instance runs its object, and the suspending ones resume
    // through their continuation and return the value read after the suspension.
    URLClassLoader(arrayOf(c.result.classesDir.toURI().toURL()), javaClass.classLoader).use { loader ->
      val sourceClass = loader.loadClass("lc.Source")
      val storeClass = loader.loadClass("lc.Store")
      val expected = mapOf(
        "FieldObject" to "idtrue",
        "InitObject" to "idtrue",
        "InitLocalClass" to "idtrue",
        "DefaultParam" to "idtrue",
        "NestedLambda" to "idtrue!?",
        "LambdaInObject" to "idtrue#",
        "TailCallObject" to "id",
      )
      for ((owner, want) in expected) {
        val source = sourceClass.getConstructor().newInstance()
        val ownerClass = loader.loadClass("lc.$owner")
        val instance = if (owner == "DefaultParam") {
          // The `$default` constructor, as `DefaultParam(source)` compiles: bit 1 of the mask omits `store`.
          ownerClass.declaredConstructors.single { it.parameterCount == 4 }
            .apply { isAccessible = true }
            .newInstance(source, null, 2, null)
        } else {
          ownerClass.getConstructor(sourceClass).newInstance(source)
        }
        val store = ownerClass.getDeclaredField("store").apply { isAccessible = true }.get(instance)
        var result: Result<Any?>? = null
        val completion = object : Continuation<Any?> {
          override val context: CoroutineContext = EmptyCoroutineContext
          override fun resumeWith(outcome: Result<Any?>) {
            result = outcome
          }
        }
        if (owner == "LambdaInObject") {
          @Suppress("UNCHECKED_CAST")
          val block = loader.loadClass("lc.Starter").getMethod("start").invoke(store) as suspend () -> Any?
          block.startCoroutine(completion)
        } else {
          val fetch = storeClass
            .getMethod("fetch", String::class.java, Boolean::class.javaPrimitiveType, Continuation::class.java)
          assertEquals("$owner must suspend", "COROUTINE_SUSPENDED", fetch.invoke(store, "id", true, completion).toString())
        }
        assertEquals("$owner completed before it was resumed", null, result)
        @Suppress("UNCHECKED_CAST")
        val pending = sourceClass.getMethod("getPending").invoke(source) as Continuation<Unit>
        pending.resumeWith(Result.success(Unit))
        assertEquals("$owner result", Result.success(want), result)
      }
      val source = sourceClass.getConstructor().newInstance()
      val ref = loader.loadClass("lc.RefInObject").let { cls ->
        val instance = cls.getConstructor(sourceClass).newInstance(source)
        val store = cls.getDeclaredField("store").apply { isAccessible = true }.get(instance)
        loader.loadClass("lc.Plain").getMethod("start").invoke(store) as () -> Any?
      }
      assertEquals("RefInObject result", source.toString(), ref())
    }
  }

  @Test fun `without the guard exactly the refused classes compile to classes D8 rejects or the APK cannot load`() {
    val property = "hotswan.test.uncopyableLocalClassGuard"
    System.setProperty(property, "false")
    val c = try {
      compile("unguarded")
    } finally {
      System.clearProperty(property)
    }
    assertEquals("owners that got a sibling", refused + admitted, siblingOwners(c))
    assertEquals(
      "owners with a class D8 rejects",
      setOf("FieldObject", "InitObject", "InitLocalClass", "DefaultParam", "NestedLambda"),
      d8Rejects(c),
    )
    // Kotlin 2.4 names a copy's suspend lambda or reference class after the copy; the class that wins the shared
    // name uses it.
    assertTrue("owners with an app class that uses a stripped class: ${danglingInApk(c)}", danglingInApk(c).containsAll(setOf("LambdaInObject", "RefInObject")))
    assertEquals("refused by the guard = flagged without it", refused - refusedWithoutDefect, d8Rejects(c) + danglingInApk(c))
  }
}
