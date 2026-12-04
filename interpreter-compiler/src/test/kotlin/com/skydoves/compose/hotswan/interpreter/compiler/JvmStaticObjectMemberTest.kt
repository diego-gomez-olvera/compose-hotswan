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
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import java.net.URLClassLoader

/**
 * Issuetracker #48: kotlinc compiles a `@JvmStatic` member of an `object` as a static method, and every call to it as
 * `INVOKESTATIC` with no receiver. The `_INTERP` copy was an instance method, so interpreted code calling the member
 * found a method that expects `this` and got no argument (`ArrayIndexOutOfBoundsException` in `loadArgsIntoLocals`).
 *
 * The oracle is kotlinc's own output for the original class: each copy must be static exactly when the method kotlinc
 * emitted is, and each stub must hand the interpreter exactly the arguments its copy takes. Stubs are paired with
 * copies by the dispatch key the stub carries, so a mangled name (`internal`) is paired too.
 */
class JvmStaticObjectMemberTest {

  @get:Rule val tmp = TemporaryFolder()

  /** The shipped facade's shape (with `dispatchReady`, so the stub is the guarded one apps get); records each call. */
  private val runtime = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmField var ready: Boolean = false
      @JvmField val dispatched: MutableList<String> = mutableListOf()
      @JvmStatic fun dispatchReady(internalName: String): Boolean = ready
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? {
        dispatched += internalName + "." + nameAndDesc + " args=" + args.size
        return when {
          nameAndDesc.endsWith(")Z") -> true
          nameAndDesc.endsWith(")I") -> 0
          nameAndDesc.endsWith(")Ljava/lang/String;") -> ""
          else -> null
        }
      }
    }
  """.trimIndent()

  private val source = """
    package demo

    object Flags {
      private var cached: Boolean? = null

      @JvmStatic fun enabled(): Boolean = cached ?: compute().also { cached = it }

      private fun compute(): Boolean = factor() > 1

      @JvmStatic fun scaled(x: Int): Int = x * factor()

      fun factor(): Int = 2

      @JvmStatic val label: String get() = "flags:" + factor()

      @get:JvmStatic val count: Int get() = 3

      @JvmStatic fun self(): Any = this

      fun plainSelf(): Any = this

      @JvmStatic fun withDefault(x: Int = 3): Int = x + factor()

      @JvmStatic fun sum(vararg xs: Int): Int = xs.sum() + factor()

      @JvmStatic fun String.shout(): String = this + factor()

      @JvmStatic internal fun hidden(): Int = secret() + 1

      @JvmStatic private fun secret(): Int = factor()
    }

    object Analytics {
      @JvmStatic fun init(): Int = if (Flags.enabled()) Flags.scaled(1) else 0
    }
  """.trimIndent()

  /** Copied members whose original kotlinc made static; each must be paired, or a copy that went missing passes. */
  private val staticKeys = setOf(
    "demo/Flags.enabled()Z",
    "demo/Flags.scaled(I)I",
    "demo/Flags.getLabel()Ljava/lang/String;",
    "demo/Flags.getCount()I",
    "demo/Flags.self()Ljava/lang/Object;",
    "demo/Flags.withDefault(I)I",
    "demo/Flags.sum([I)I",
    "demo/Flags.shout(Ljava/lang/String;)Ljava/lang/String;",
    "demo/Flags.hidden()I",
    "demo/Flags.secret()I",
    "demo/Analytics.init()I",
  )

  /** The controls: plain members of the same object stay instance methods. */
  private val instanceKeys = setOf(
    "demo/Flags.compute()Z",
    "demo/Flags.factor()I",
    "demo/Flags.plainSelf()Ljava/lang/Object;",
  )

  private fun compile(dir: String): InProcessKotlinCompiler.Result {
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder(dir),
      sources = mapOf("Interpreter.kt" to runtime, "Flags.kt" to source),
      instrumentObjects = true,
      // The stand-in runtime is an object too; instrumented, its own `dispatchReady` would dispatch.
      excludePatterns = listOf("com.skydoves.compose.hotswan.interpreter.runtime.**"),
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    return r
  }

  private fun node(r: InProcessKotlinCompiler.Result, internalName: String): ClassNode =
    ClassNode().also { ClassReader(r.bytesOf(internalName) ?: error("no $internalName")).accept(it, 0) }

  private fun MethodNode.isStatic() = access and Opcodes.ACC_STATIC != 0

  /** The `owner.nameAndDesc` key a stub dispatches with, or null for a method that is not a stub. */
  private fun MethodNode.dispatchKey(): String? {
    val insns = instructions.toArray()
    if (insns.none { it is MethodInsnNode && it.name == "dispatch" && it.owner.endsWith("/Interpreter") }) return null
    val strings = insns.filterIsInstance<LdcInsnNode>().mapNotNull { it.cst as? String }
    val owner = strings.firstOrNull { '/' in it && '(' !in it } ?: return null
    val key = strings.firstOrNull { '(' in it } ?: return null
    return "$owner.$key"
  }

  /**
   * Every stub of the two objects, by key, to whether kotlinc made the stub's method static and whether the copy its key
   * names is static (null when the copy is missing).
   */
  private fun pairs(r: InProcessKotlinCompiler.Result): Map<String, Pair<Boolean, Boolean?>> {
    val out = HashMap<String, Pair<Boolean, Boolean?>>()
    for (owner in listOf("demo/Flags", "demo/Analytics")) {
      val copies = node(r, "${owner}_INTERP").methods.associateBy { it.name + it.desc }
      for (m in node(r, owner).methods) {
        val key = m.dispatchKey() ?: continue
        out[key] = m.isStatic() to copies[key.substringAfter('.')]?.isStatic()
      }
    }
    return out
  }

  @Test fun `each copy is static exactly when kotlinc made the original static`() {
    val pairs = pairs(compile("fixed"))
    assertEquals("the stubs found", staticKeys + instanceKeys, pairs.keys)
    assertEquals("kotlinc's own shapes (the oracle)", staticKeys, pairs.filterValues { it.first }.keys)
    assertEquals("copies shaped otherwise", emptyMap<String, Pair<Boolean, Boolean?>>(), pairs.filterValues { it.first != it.second })
  }

  @Test fun `a ready stub hands the interpreter exactly the arguments its copy takes`() {
    val r = compile("stub-args")
    val loader = URLClassLoader(arrayOf(r.classesDir.toURI().toURL()), javaClass.classLoader)
    val interpreter = loader.loadClass("com.skydoves.compose.hotswan.interpreter.runtime.Interpreter")
    interpreter.getField("ready").setBoolean(null, true)
    val flags = loader.loadClass("demo.Flags")
    flags.getMethod("enabled").invoke(null)
    flags.getMethod("scaled", Int::class.javaPrimitiveType).invoke(null, 4)
    flags.getMethod("sum", IntArray::class.java).invoke(null, intArrayOf(1, 2))
    flags.getMethod("shout", String::class.java).invoke(null, "a")
    loader.loadClass("demo.Analytics").getMethod("init").invoke(null)
    flags.getMethod("factor").invoke(flags.getField("INSTANCE").get(null))
    @Suppress("UNCHECKED_CAST")
    val dispatched = interpreter.getField("dispatched").get(null) as List<String>
    assertEquals(
      listOf(
        "demo/Flags.enabled()Z args=0",
        "demo/Flags.scaled(I)I args=1",
        "demo/Flags.sum([I)I args=1",
        "demo/Flags.shout(Ljava/lang/String;)Ljava/lang/String; args=1",
        "demo/Analytics.init()I args=0",
        "demo/Flags.factor()I args=1",
      ),
      dispatched,
    )
  }

  @Test fun `a static copy reads this as the object itself`() {
    val copy = node(compile("self"), "demo/Flags_INTERP").methods.single { it.name == "self" }
    val reads = copy.instructions.toArray().filterIsInstance<FieldInsnNode>()
      .filter { it.opcode == Opcodes.GETSTATIC }.map { "${it.owner}.${it.name}" }
    assertEquals(listOf("demo/Flags.INSTANCE"), reads)
    assertEquals(Type.getMethodDescriptor(Type.getType(Any::class.java)), copy.desc)
  }

  /** The A/B: without the fix every static member's copy is an instance method again, so the checks above can fail. */
  @Test fun `with the fix switched off the copies are instance methods`() {
    val previous = System.setProperty("hotswan.test.jvmStaticInObject", "false")
    try {
      val pairs = pairs(compile("switched-off"))
      assertEquals(staticKeys, pairs.filterValues { it.first != it.second }.keys)
    } finally {
      if (previous == null) System.clearProperty("hotswan.test.jvmStaticInObject") else System.setProperty("hotswan.test.jvmStaticInObject", previous)
    }
  }
}
