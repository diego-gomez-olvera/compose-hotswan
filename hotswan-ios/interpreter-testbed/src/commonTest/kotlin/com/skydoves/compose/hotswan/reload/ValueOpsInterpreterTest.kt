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

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The fake theme object a [CompositionLocalProvider] supplies: the value the interpreted body consumes. */
private data class FakeTheme(val label: String)

/**
 * End-to-end: an interpreted body reads a `CompositionLocal` on the device and pipes it through a
 * compile-time-resolved getter into a real compiled `@Composable` exit:
 *
 * `OP_CONSUME_COMPOSITION_LOCAL(localId)` → `OP_INVOKE_GETTER(getterId)` → `OP_INVOKE_COMPOSABLE_STACK(LABEL_ID, 1)`
 *
 * This is the chain a theme-token body like `Label(LocalAppTheme.current.label)` lowers to. A fake local,
 * getter and exit invoker are registered in the test (the shapes the compiler registrar emits). Covers:
 *
 *  (a) the value [Label] receives is the live provided value's getter projection; it appears in no const
 *      pool (the stream's consts hold only the OP_EMIT prefix), so only a genuine on-device `c.consume` +
 *      registered-getter apply can produce it;
 *  (b) a provider change re-invalidates the interpreted body and the new value flows through (the reason
 *      the op consumes on the device instead of shipping a snapshot);
 *  (c) slot fidelity holds: the outer interpreter counter and [Label]'s own `remember` token survive the
 *      reload and the provider change (consume is read-only and slot-neutral; no group is opened);
 *  (d) with no provider above the composable, `c.consume` yields the local's default value
 *      (compositionLocalOf defaultFactory semantics).
 */
class ValueOpsInterpreterTest {

  private val localId = 0xFA7E
  private val getterId = 0x9E77

  private val localFakeTheme = compositionLocalOf { FakeTheme("default-theme") }

  /**
   * The reload body: keep the outer counter (`OP_REMEMBER_STATE`/`OP_EMIT`), then consume the registered
   * local, project it through the registered getter, and hand the result to the real compiled [Label].
   * The const pool holds only the OP_EMIT prefix; the theme labels appear in no const, so a const-path
   * bug could never fake the assertions.
   */
  private fun themeChainStream(): OpStream =
    OpStream(
      intArrayOf(
        OP_REMEMBER_STATE, 0,
        OP_EMIT, 0,
        OP_CONSUME_COMPOSITION_LOCAL, localId,
        OP_INVOKE_GETTER, getterId,
        OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1,
      ),
      arrayOf("World"),
    )

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanCompositionLocalRegistry.clear()
    HotSwanGetterRegistry.clear()
    HotSwanBlocks.clear()
    LabelRecorder.reset()
    // Register the fake local, getter and exit: the three registrations the compiler-generated per-module
    // registrar emits for a real `Label(LocalAppTheme.current.label)` body.
    HotSwanCompositionLocalRegistry.register(localId, localFakeTheme)
    HotSwanGetterRegistry.register(getterId) { r -> (r as FakeTheme).label }
    HotSwanExitRegistry.register(LABEL_ID) { args, c, changed ->
      HotSwanComposableThunks.invokeComposable(LABEL_ID, args, c, changed)
    }
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanCompositionLocalRegistry.clear()
    HotSwanGetterRegistry.clear()
    HotSwanBlocks.clear()
    LabelRecorder.reset()
    Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
  }

  @Test
  fun interpreterConsumesLiveLocalThroughGetterIntoRealComposablePreservingState() = runComposition {
    val sink = Sink()
    val themeLabel = mutableStateOf("alpha")
    setContent {
      CompositionLocalProvider(localFakeTheme provides FakeTheme(themeLabel.value)) {
        GreetingV3(sink)
      }
    }
    advance()
    assertEquals("Hello 0", sink.text, "compiled baseline renders under the provider")

    Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
    advance()
    assertEquals("Hello 5", sink.text, "state advances through the baseline")

    // Reload to the interpreted theme-token chain body.
    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, themeChainStream(), valueParamCount = 1),
      "the registered consume→getter→EXIT chain must install",
    )
    advance()

    // (c) outer slot fidelity: the interpreter counter survived the reload.
    assertEquals("World 5", sink.text, "outer counter preserved through the value-op body")
    // (a) Label received the provided value's getter projection, from no const pool.
    assertEquals(
      "alpha",
      LabelRecorder.lastText,
      "c.consume read the LIVE provided FakeTheme and OP_INVOKE_GETTER projected .label into the EXIT",
    )
    val token1 = LabelRecorder.rememberToken
    assertNotNull(token1, "Label did its OWN remember (a real composer was threaded through the chain)")

    // (b) Provider change: the interpreted body re-runs and the new provided value flows through.
    Snapshot.withMutableSnapshot { themeLabel.value = "beta" }
    advance()
    assertEquals(
      "beta",
      LabelRecorder.lastText,
      "a provider change re-invalidated the interpreted body — the on-device consume tracks the live provider",
    )
    // (c) consume/getter are slot-neutral: Label re-entered the same slot across the provider change.
    assertSame(
      token1,
      LabelRecorder.rememberToken,
      "Label's remember slot persisted across the provider change (consume opened no group)",
    )
    assertEquals("World 5", sink.text, "outer counter still preserved after the provider change")

    // (c) A second install (a genuine reload) also keeps Label's slot.
    HotSwanBlocks.install(GREETINGV3_KEY, themeChainStream(), valueParamCount = 1)
    advance()
    assertSame(token1, LabelRecorder.rememberToken, "Label's slot persisted across a second reload")
  }

  @Test
  fun consumeYieldsTheLocalDefaultWhenNoProviderIsAbove() = runComposition {
    // (d) No CompositionLocalProvider wraps the composable, so c.consume returns the defaultFactory value.
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, themeChainStream(), valueParamCount = 1),
      "the chain installs without a provider present",
    )
    advance()

    assertEquals(
      "default-theme",
      LabelRecorder.lastText,
      "with no provider above, c.consume yields the compositionLocalOf default and the getter projects it",
    )
  }
}
