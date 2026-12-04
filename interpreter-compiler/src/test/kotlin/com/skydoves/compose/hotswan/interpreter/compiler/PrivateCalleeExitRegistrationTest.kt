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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Private called-`@Composable`s are never EXIT-registered; inline-expand replaces the EXIT reference.
 *
 * A covered public `@Composable` that calls a same-module `private @Composable` (e.g. `TopMenuButton` →
 * `private TopMenuButtonImpl`) must not drive an EXIT reference to the private callee. Registering such
 * callees as EXITs on the Kotlin/Native leg is klib-correct on a standalone framework link, but the
 * app-embedding xcodebuild link partial-linkage-stubs the generated private-callee invoker body ("No function
 * found for symbol …Impl"), so the caller's stream install-rejects on device. The injector therefore keeps the
 * strict public/internal EXIT bar on every leg, and the producer inline-expands a same-module private callee
 * instead (`OP_INVOKE_INLINE_COMPOSABLE`, which references no private symbol).
 *
 * This in-process harness ([K2PluginCompiler]) is a real-K2 JVM compile, i.e. the `isNativeCompile == false`
 * leg. It pins the invariant that holds on both legs: the private callee is not EXIT-registered and the
 * compile stays clean (no illegal cross-class private call is ever generated). The runtime op-20 execution
 * and the producer's inline-expand golden are covered by their own tests (`:interpreter-testbed`,
 * `:interpreter-compiler-pre`).
 */
class PrivateCalleeExitRegistrationTest {

  @get:Rule val tmp = TemporaryFolder()

  private val runtimeSources = mapOf(
    "Runtime.kt" to """
      package com.skydoves.compose.hotswan.reload
      annotation class ComposableThunk
      annotation class HotSwanExitRegistrarFn
    """,
    "Composer.kt" to """
      package androidx.compose.runtime
      interface Composer
    """,
    "Composable.kt" to """
      package androidx.compose.runtime
      annotation class Composable
    """,
    "Registry.kt" to """
      package com.skydoves.compose.hotswan.reload
      import androidx.compose.runtime.Composer
      object HotSwanExitRegistry {
        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Unit) {}
        fun registerContent(id: Int, invoker: (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit) {}
      }
    """,
  )

  private val cmp = "`" + "\$composer" + "`"

  // A public composable `Public` calls a same-module `private` `Impl`. Both are already lowered (a `$composer`
  // param). `Impl` is a top-level, Unit-returning, receiverless leaf, eligible in every respect except its
  // private visibility, which excludes it from EXIT registration.
  private val appSource = "Screen.kt" to """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    @Composable private fun Impl(label: String, $cmp: Composer) { }
    @Composable fun Public(label: String, $cmp: Composer) { Impl(label, $cmp) }
  """

  private val implKey = "demo.Impl(kotlin.String)".hashCode()
  private val publicKey = "demo.Public(kotlin.String)".hashCode()

  private fun allEmittedText(r: K2PluginCompiler.Result): String =
    r.emittedClassInternalNames().mapNotNull { r.bytesOf(it) }
      .joinToString("\n") { String(it, Charsets.ISO_8859_1) }

  private fun containsIntConstant(text: String, value: Int): Boolean {
    val bytes = byteArrayOf(
      (value ushr 24).toByte(),
      (value ushr 16).toByte(),
      (value ushr 8).toByte(),
      value.toByte(),
    )
    return text.contains(String(bytes, Charsets.ISO_8859_1))
  }

  @Test fun `a private callee is NOT EXIT-registered and the compile stays clean`() {
    val app = K2PluginCompiler.compile(
      workDir = tmp.newFolder("private-noexit-blanket"),
      moduleName = "app-ui",
      sources = runtimeSources + appSource,
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    // The compile must succeed: no illegal cross-class private call is ever generated (the private callee is
    // never admitted as an EXIT target on any leg).
    assertTrue("compile must succeed: ${app.errors}", app.exitOk)
    val text = allEmittedText(app)
    // The private callee is not registered (the strict public/internal EXIT bar).
    assertFalse(
      "a same-module private callee must NOT be EXIT-registered (inline-expand replaces the EXIT reference)",
      containsIntConstant(text, implKey),
    )
    // The public caller's own registration is untouched.
    assertTrue("the public caller must still be registered", containsIntConstant(text, publicKey))
  }

  @Test fun `marker mode does not register a private callee`() {
    // Marker (non-blanket) mode: only hand-marked @ComposableThunk targets register; a private, unmarked
    // callee is never discovered.
    val app = K2PluginCompiler.compile(
      workDir = tmp.newFolder("private-noexit-marker"),
      moduleName = "app-ui",
      sources = runtimeSources + appSource,
      pluginOptions = listOf("injectReloadAdapter=true"),
    )
    assertTrue("compile must succeed: ${app.errors}", app.exitOk)
    val text = allEmittedText(app)
    assertFalse(
      "marker mode must NOT register an unmarked private callee",
      containsIntConstant(text, implKey),
    )
  }
}
