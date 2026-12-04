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
import java.io.File
import java.security.MessageDigest

/**
 * **A file-private factory or `val` is registered from a function generated in its own file.** A private's
 * signature is anchored to its file, so a reference from the registrar's file does not link on Kotlin/Native. Each
 * file with one gets `internal fun hotSwanFilePrivates$<salt>()` holding its registrations, which the module
 * registrar calls; the ids carry the same file salt the producer appends
 * (`"<contract>@<first 8 bytes of SHA-256 of the file's path, hex>"`), so two files' `private val sharedName` are
 * two ids. The salt is recomputed here from its definition, not read off the output.
 */
class FilePrivateRegistrationTest {

  @get:Rule val tmp = TemporaryFolder()

  private val runtimeSources = mapOf(
    "Runtime.kt" to """
      package com.skydoves.compose.hotswan.reload
      annotation class ComposableThunk
      annotation class HotSwanExitRegistrarFn
      object HotSwanDefaultOmitted
    """,
    "Composer.kt" to """
      package androidx.compose.runtime
      interface Composer
      annotation class Composable
      annotation class Stable
      annotation class Immutable
    """,
    "Registry.kt" to """
      package com.skydoves.compose.hotswan.reload
      import androidx.compose.runtime.Composer
      object HotSwanExitRegistry {
        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Unit) {}
        fun registerContent(id: Int, invoker: (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit) {}
      }
      object HotSwanFunctionRegistry {
        fun register(id: Int, fn: (Array<Any?>) -> Any?) {}
      }
      object HotSwanGetterRegistry {
        fun register(id: Int, getter: (Any?) -> Any?) {}
      }
    """,
  )

  private val screenSource = "Screen.kt" to """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    import androidx.compose.runtime.Immutable
    import androidx.compose.runtime.Stable

    @Immutable class Spec(val v: Int)
    class Style(val v: Int)
    private val style = Style(1)
    private val sharedName = Spec(2)
    @Stable private fun makeSpec(v: Int): Spec = Spec(v)
    private fun unused(v: Int): Spec = Spec(v)
    val publicStyle = Style(3)

    @Composable
    fun Screen(`${'$'}composer`: Composer) {
      style
      sharedName
      makeSpec(1)
      publicStyle
    }
  """

  private val otherSource = "Other.kt" to """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer

    private val sharedName = Spec(5)

    @Composable
    fun Other(`${'$'}composer`: Composer) {
      sharedName
    }
  """

  private fun saltOf(file: File): String =
    MessageDigest.getInstance("SHA-256").digest(file.absolutePath.toByteArray(Charsets.UTF_8))
      .take(8).joinToString("") { "%02x".format(it) }

  private fun intConstant(value: Int): String = String(
    byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte()),
    Charsets.ISO_8859_1,
  )

  /**
   * The module registrar's auto budget (500) bounds its body; a file-private registration lives in its file's function.
   * If it drew on the budget, a large module would lose its last omitted-slot shapes, whose streams would then
   * reference ids nothing registers. Here 498 module factories leave 2 slots: the five private `val`s read first must
   * take neither, so both public `val`s read after them still register, and so do all five privates.
   */
  @Test fun `file-private registrations take none of the module registrar's budget`() {
    val workDir = tmp.newFolder("budget")
    val factories = (0 until 498).joinToString("\n") { "@Stable fun f$it(): Spec = Spec($it)" }
    val calls = (0 until 498).joinToString("\n") { "  f$it()" }
    val source = "Budget.kt" to """
      package demo
      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.Composer
      import androidx.compose.runtime.Immutable
      import androidx.compose.runtime.Stable

      @Immutable class Spec(val v: Int)
      $factories
      private val p0 = Spec(0)
      private val p1 = Spec(1)
      private val p2 = Spec(2)
      private val p3 = Spec(3)
      private val p4 = Spec(4)
      val pub0 = Spec(5)
      val pub1 = Spec(6)

      @Composable
      fun Budget(`${'$'}composer`: Composer) {
      $calls
        p0
        p1
        p2
        p3
        p4
        pub0
        pub1
      }
    """
    val app = K2PluginCompiler.compile(
      workDir = workDir,
      moduleName = "app-budget",
      sources = runtimeSources + source,
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("app compile must succeed: ${app.errors}", app.exitOk)
    val salt = saltOf(File(workDir, "src/Budget.kt"))
    val facade = String(app.bytesOf("demo/BudgetKt")!!, Charsets.ISO_8859_1)
    val registrar = app.emittedClassInternalNames()
      .filter { it.startsWith("com/skydoves/compose/hotswan/reload/generated/") }
      .joinToString("\n") { String(app.bytesOf(it)!!, Charsets.ISO_8859_1) }
    for (i in 0 until 5) {
      assertTrue("p$i registers from its file", facade.contains(intConstant("demo.p$i()@$salt".hashCode())))
    }
    for (i in 0 until 2) {
      assertTrue("pub$i still fits the module budget", registrar.contains(intConstant("demo.pub$i()".hashCode())))
    }
    assertTrue("the last module factory fits too", registrar.contains(intConstant("demo.f497()".hashCode())))
  }

  @Test fun `each file registers its own privates from a function in that file, called by the registrar`() {
    val workDir = tmp.newFolder("file-privates")
    val app = K2PluginCompiler.compile(
      workDir = workDir,
      moduleName = "app-ui",
      sources = runtimeSources + screenSource + otherSource,
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("app compile must succeed: ${app.errors}", app.exitOk)
    val screenSalt = saltOf(File(workDir, "src/Screen.kt"))
    val otherSalt = saltOf(File(workDir, "src/Other.kt"))
    val screenFacade = String(app.bytesOf("demo/ScreenKt")!!, Charsets.ISO_8859_1)
    val otherFacade = String(app.bytesOf("demo/OtherKt")!!, Charsets.ISO_8859_1)
    val registrar = app.emittedClassInternalNames()
      .filter { it.startsWith("com/skydoves/compose/hotswan/reload/generated/") }
      .joinToString("\n") { String(app.bytesOf(it)!!, Charsets.ISO_8859_1) }
    assertTrue("the module registrar must be emitted", registrar.isNotEmpty())

    val screenFn = "hotSwanFilePrivates\$$screenSalt"
    val otherFn = "hotSwanFilePrivates\$$otherSalt"
    assertTrue("Screen.kt's own registration function lives in its facade", screenFacade.contains(screenFn))
    assertTrue("Other.kt's own registration function lives in its facade", otherFacade.contains(otherFn))
    assertTrue("the module registrar calls both", registrar.contains(screenFn) && registrar.contains(otherFn))

    val style = "demo.style()@$screenSalt".hashCode()
    val sharedInScreen = "demo.sharedName()@$screenSalt".hashCode()
    val sharedInOther = "demo.sharedName()@$otherSalt".hashCode()
    val makeSpec = "demo.makeSpec(kotlin.Int)@$screenSalt".hashCode()
    for ((what, id) in listOf("style" to style, "Screen.kt's sharedName" to sharedInScreen, "makeSpec" to makeSpec)) {
      assertTrue("$what is registered from Screen.kt", screenFacade.contains(intConstant(id)))
      assertFalse("$what is not registered from the registrar's file", registrar.contains(intConstant(id)))
    }
    assertTrue("Other.kt's sharedName is its own id, registered from Other.kt", otherFacade.contains(intConstant(sharedInOther)))
    assertTrue("the two sharedNames are two ids", sharedInScreen != sharedInOther)
    assertFalse(
      "a private function no composable calls is not registered",
      screenFacade.contains(intConstant("demo.unused(kotlin.Int)@$screenSalt".hashCode())),
    )
    val publicStyle = "demo.publicStyle()".hashCode()
    assertTrue("a public val stays with the module registrar", registrar.contains(intConstant(publicStyle)))
    assertFalse("and is not in the file's function", screenFacade.contains(intConstant(publicStyle)))
    assertEquals(
      "a file with no registered private gets no function",
      emptyList<String>(),
      app.emittedClassInternalNames().filter { it.startsWith("com/skydoves/compose/hotswan/reload/") && !it.contains("generated") }
        .filter { String(app.bytesOf(it)!!, Charsets.ISO_8859_1).contains("hotSwanFilePrivates") },
    )
  }
}
