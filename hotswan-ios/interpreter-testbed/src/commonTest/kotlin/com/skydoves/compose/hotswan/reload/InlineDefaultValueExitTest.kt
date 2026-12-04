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
package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.Composable
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.CoroutineScope
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A call site, so this blanket test compile collects `rememberCoroutineScope()` as a zero-arg value exit. */
@Composable
fun InlineDefaultCallSite(sink: MutableList<CoroutineScope>) {
  sink += rememberCoroutineScope()
}

/** Filled by the compiler with this compile's registrations: the only way the invoker below exists. */
object InlineDefaultRegistrar {
  @HotSwanExitRegistrarFn
  fun registerAll() {}
}

/**
 * The registered invoker of an inline `@Composable` with an omitted default runs on Kotlin/Native.
 * Compose lowers an inline composable's defaults into a `$default` word like any other (`rememberCoroutineScope`'s
 * `getContext` carries no default in the runtime klib). If the invoker left that argument unset for an inliner that
 * never sees a default, the Kotlin/Native linker would replace the call with an `IrLinkageError` throw, and every
 * interpreted body calling it would be installed and then reverted. This invokes the compiler-generated invoker in a
 * real composition on a real Kotlin/Native link, where that stub would throw.
 */
class InlineDefaultValueExitTest {

  @AfterTest
  fun tearDown() {
    // The registrar fills every registry this compile registers into; later tests assume them empty.
    HotSwanValueExitRegistry.clear()
    HotSwanExitRegistry.clear()
    HotSwanFunctionRegistry.clear()
    HotSwanGetterRegistry.clear()
    HotSwanLambdaRegistry.clear()
    HotSwanCompositionLocalRegistry.clear()
    HotSwanSetterRegistry.clear()
    HotSwanBlocks.clear()
  }

  @Test
  fun theRegisteredRememberCoroutineScopeInvokerRunsTheCalleesOwnDefault() = runComposition {
    HotSwanValueExitRegistry.clear()
    val id = "androidx.compose.runtime.rememberCoroutineScope(#fn)".hashCode()
    assertNull(HotSwanValueExitRegistry.lookup(id), "the registry is empty before registerAll")
    InlineDefaultRegistrar.registerAll()
    val invoker = assertNotNull(HotSwanValueExitRegistry.lookup(id), "the compiler registered rememberCoroutineScope(#fn)")
    var scope: Any? = null
    setContent { scope = invoker(emptyArray(), currentComposer, 0) }
    advance()
    assertTrue(scope is CoroutineScope, "the invoker returned the remembered scope, got $scope")
  }
}
