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
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** Written by [Arity2Callee]'s default content, so a test can tell the callee ran its own default. */
object Arity2Recorder {
  var defaultRan = 0
  var lastText: String? = null

  fun reset() {
    defaultRan = 0
    lastText = null
  }
}

/** A callee whose arity-2 content (`Function4` once lowered) a call may omit. */
@Composable
fun Arity2Callee(t: String, cell: @Composable (Int, String) -> Unit = { _, s -> Arity2Recorder.defaultRan++; Arity2Recorder.lastText = s }) {
  cell(0, t)
}

/**
 * A call site, so this test compile collects [ExternalArity2Callee] (from the `main` klib) as an
 * external exit.
 */
@Composable
fun ExternalArity2CallSite() {
  ExternalArity2Callee("site")
}

/**
 * An omitted arity-2 content reaches the callee's own default through the leaf form. The producer
 * sends every omitted content to the leaf form and op 9 reads only the leaf map, so an arity-2
 * content registered only under `registerScoped2Content` would pass the install check and render
 * nothing. This runs the compiler-registered leaf invoker with the sentinel in the content slot, on a
 * real Kotlin/Native link, and reads the default content's own write.
 */
class OmittedArity2ContentExitTest {

  @AfterTest
  fun tearDown() {
    HotSwanValueExitRegistry.clear()
    HotSwanExitRegistry.clear()
    HotSwanFunctionRegistry.clear()
    HotSwanGetterRegistry.clear()
    HotSwanLambdaRegistry.clear()
    HotSwanCompositionLocalRegistry.clear()
    HotSwanSetterRegistry.clear()
    HotSwanBlocks.clear()
    Arity2Recorder.reset()
    ExternalArity2Recorder.reset()
  }

  @Test
  fun theLeafInvokerOfAnOmittedArity2ContentRunsTheCalleesDefault() = runComposition {
    HotSwanExitRegistry.clear()
    InlineDefaultRegistrar.registerAll()
    val id = "com.skydoves.compose.hotswan.reload.Arity2Callee(kotlin.String,kotlin.Function4)".hashCode()
    val invoker = assertNotNull(HotSwanExitRegistry.lookup(id), "the omitted form is registered on the leaf map op-9 reads")
    Arity2Recorder.reset()
    setContent { invoker(arrayOf("hello", HotSwanDefaultOmitted), currentComposer, 0) }
    advance()
    assertEquals(1, Arity2Recorder.defaultRan, "the callee ran its own default content once")
    assertEquals("hello", Arity2Recorder.lastText, "…with the supplied value")
  }

  /** The same for a callee in another klib, which the registrar serves through its external partition. */
  @Test
  fun theLeafInvokerOfAnExternalOmittedArity2ContentRunsTheCalleesDefault() = runComposition {
    HotSwanExitRegistry.clear()
    InlineDefaultRegistrar.registerAll()
    val id = "com.skydoves.compose.hotswan.reload.ExternalArity2Callee(kotlin.String,kotlin.Function4)".hashCode()
    val invoker = assertNotNull(HotSwanExitRegistry.lookup(id), "the external omitted form is registered on the leaf map")
    ExternalArity2Recorder.reset()
    setContent { invoker(arrayOf("remote", HotSwanDefaultOmitted), currentComposer, 0) }
    advance()
    assertEquals(1, ExternalArity2Recorder.defaultRan, "the external callee ran its own default content once")
    assertEquals("remote", ExternalArity2Recorder.lastText, "…with the supplied value")
  }
}
