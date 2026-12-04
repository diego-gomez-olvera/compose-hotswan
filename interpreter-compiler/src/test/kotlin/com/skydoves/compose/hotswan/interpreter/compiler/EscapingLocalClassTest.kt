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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.URLClassLoader

/**
 * A function returning a local or anonymous class (`private fun make() = object : X {}`) stays native.
 *
 * Rewritten, every reference to the class named the `_INTERP` sibling's copy (`Foo_INTERP$make$1`): on a device the
 * APK strips that class, so the call failed with `TypeNotPresentException` and Compose blanked the screen around it
 * (measured on the emulator), and in Compose Preview, where no dispatcher exists, the compiled twin built its own copy
 * (`Foo$make$hotswanCompiled$1`) and failed the cast. Native, the class stays in the original body under its own name.
 */
class EscapingLocalClassTest {

  @get:Rule val tmp = TemporaryFolder()

  private val runtime = "Interpreter.kt" to """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmField var ready: Boolean = false
      @JvmStatic fun dispatchReady(internalName: String): Boolean = ready
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? =
        throw IllegalStateException("dispatched " + nameAndDesc)
    }
  """

  private val user = "Holder.kt" to """
    package demo
    interface Handler { fun handle(): Int }
    class Holder {
      private fun make() = object : Handler { override fun handle() = 8; fun extra() = 1 }
      private fun wrap() = make()
      private fun boxed() = listOf(object : Handler { override fun handle() = 4 })
      private fun typed(): Handler = object : Handler { override fun handle() = 2 }
      private fun innerOf() = object { inner class I : Handler { override fun handle() = 6 } }.I()
      private fun <T> gen(t: T) = object : Handler { override fun handle() = 1 }
      fun use(): Int = make().handle() + make().extra() + wrap().handle() + boxed().first().handle() + typed().handle() +
        innerOf().handle() + gen("x").handle()
    }
    private fun topMake() = object : Handler { override fun handle() = 5 }
    fun useTop(): Int = topMake().handle()
  """

  @Test fun `a function returning its own anonymous object runs as compiled and is reported`() {
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder("escaping"),
      sources = mapOf(runtime.first to runtime.second.trimIndent(), user.first to user.second.trimIndent()),
      excludePatterns = listOf("com.skydoves.compose.hotswan.interpreter.runtime.**"),
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    val loader = URLClassLoader(arrayOf(r.classesDir.toURI().toURL()), javaClass.classLoader)

    // Compose Preview: no dispatcher, every rewritten method runs its compiled twin.
    val holder = loader.loadClass("demo.Holder")
    assertEquals(30, holder.getMethod("use").invoke(holder.getConstructor().newInstance()))
    assertEquals(5, loader.loadClass("demo.HolderKt").getMethod("useTop").invoke(null))

    // Not vacuous: the callers and the explicitly typed control are rewritten, the escaping ones are not.
    val methods = holder.declaredMethods.map { it.name }.toSet()
    assertTrue("the caller is rewritten: $methods", "use\$hotswanCompiled" in methods)
    assertTrue("an explicitly typed object is still rewritten: $methods", "typed\$hotswanCompiled" in methods)
    for (native in listOf("make", "wrap", "boxed", "innerOf")) {
      assertFalse("$native stays native: $methods", "$native\$hotswanCompiled" in methods)
    }
    val names = r.emittedClassInternalNames()
    assertTrue("the class keeps its original name, which ships: $names", "demo/Holder\$make\$1" in names)
    assertFalse("no sibling copy names it: $names", names.any { it.startsWith("demo/Holder_INTERP\$make") })

    // An independent check on the bytes: no dispatch key spells an unnamed class.
    val keys = names.mapNotNull { r.bytesOf(it) }.map { String(it, Charsets.ISO_8859_1) }
    assertFalse("a dispatch key names `<no name provided>`", keys.any { "<no name provided>" in it })

    val reported = r.messages.filter { "ESCAPING_LOCAL_CLASS" in it }.joinToString("\n")
    for (fn in listOf("make", "wrap", "boxed", "innerOf", "topMake")) assertTrue("$fn is reported: $reported", ".$fn" in reported)
    // A generic one stays native for being generic: the remedy this reason names would not make it reloadable.
    assertFalse("gen is reported as generic only: $reported", ".gen" in reported)
  }
}
