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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Producer half of nested-content outer-slot captures (op-38/39); the runtime half is
 * `CapturedContentInterpreterTest` on the Kotlin/Native iOS-simulator runtime.
 *
 * The `<get-textColor>` family: `val textColor by animateColorAsState(…)` in the outer body, read inside
 * nested content. What these pin:
 *
 *  1. an outer stored local read inside content converts: the outer stream pushes the slot
 *     (`[OP_LOAD_LOCAL, slot]`) after the regular args and takes op-38 with capCount; the nested read is an
 *     extra-param load past the enclosing params;
 *  2. an outer delegate read inside content captures the delegate slot (the live State) and keeps the
 *     `State.value` getter hop nested-side: the stream must carry op-38 and the getter id inside the
 *     nested const, never a baked value;
 *  3. capture-free content is byte-identical op-6 (no op-38 appears);
 *  4. a read of a local declared two contents up converts, relayed through the middle content.
 */
class OpStreamProducerCapturedContentGoldenTest {

  @get:Rule
  public val tmp: TemporaryFolder = TemporaryFolder()

  private val OP_CONTENT_CAPTURED = 38
  private val stateValueGetterId = "androidx.compose.runtime.State.value".hashCode()

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.getValue
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember

    @Composable fun Label(text: String) { }
    @Composable fun Container(content: @Composable () -> Unit) { content() }

    // (1) an outer STORED LOCAL read inside content.
    class Palette(val tone: Int)
    @Composable fun StoredCaptureHost() {
      val palette = remember { Palette(3) }
      Container { Label(palette.tone.toString()) }
    }

    // (2) the textColor shape — an outer DELEGATE read inside content.
    @Composable fun DelegateCaptureHost() {
      val tone by remember { mutableStateOf(7) }
      Container { Label(tone.toString()) }
    }

    // (3) capture-free content stays byte-identical op-6.
    @Composable fun PlainContentHost(text: String) {
      Container { Label(text) }
    }

    // (4) a 2-DEEP outer read: the middle content captures the body's slot and relays its own capture.
    @Composable fun TwoDeepHost() {
      val palette = remember { Palette(9) }
      Container { Container { Label(palette.tone.toString()) } }
    }

    // ── the leaf-ARG twins: the SAME outer reads but as a BARE argument of a leaf EXIT (no member
    //    hop in between, so the read classifies in [argSource] itself, not in a chain's receiver recursion).
    @Composable fun SinkPalette(p: Palette) { }
    @Composable fun SinkInt(v: Int) { }

    // (5) a bare outer STORED-LOCAL read in leaf-ARG position.
    @Composable fun BareLocalArgHost() {
      val palette = remember { Palette(5) }
      Container { SinkPalette(palette) }
    }

    // (6) an outer DELEGATED read in leaf-ARG position (the vm-chain `val state by …` shape).
    @Composable fun DelegateArgHost() {
      val tone by remember { mutableStateOf(7) }
      Container { SinkInt(tone) }
    }

    // (7) the 2-DEEP read in ARG position, relayed the same way.
    @Composable fun TwoDeepArgHost() {
      val palette = remember { Palette(9) }
      Container { Container { SinkPalette(palette) } }
    }
  """

  private fun manifestText(): String {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("captured-content"),
      moduleName = "pre-captured-content",
      sources = mapOf("Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return r.opStreamManifest.readText()
  }

  @Test
  fun `an outer stored local read inside content converts through op-38`() {
    val text = manifestText()
    assertTrue(
      "StoredCaptureHost must be covered — the fresh-locals boundary must not refuse it; $text",
      Regex("\"key\": \"demo\\.StoredCaptureHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val stream = Regex("\\{[^{]*\"funKey\": ${"demo.StoredCaptureHost()".hashCode()}.*?\\]", RegexOption.DOT_MATCHES_ALL)
      .find(text)?.value ?: error("no stream for StoredCaptureHost in $text")
    assertTrue(
      "the captured variant [38, id, nested, 1] must appear; stream: $stream",
      Regex("$OP_CONTENT_CAPTURED, -?\\d+, \\d+, 1").containsMatchIn(stream),
    )
  }

  @Test
  fun `the textColor shape converts — the delegate slot captures and the value hop stays nested`() {
    val text = manifestText()
    assertTrue(
      "DelegateCaptureHost must be covered — this is the most common outer-read shape",
      Regex("\"key\": \"demo\\.DelegateCaptureHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    // The window must span the consts too (the nested stream lives there); cut at the next composable.
    val stream = Regex(
      "\\{[^{]*\"funKey\": ${"demo.DelegateCaptureHost()".hashCode()}.*?(?=\\{[^{]*\"funKey\"|\"reloadableDecls\")",
      RegexOption.DOT_MATCHES_ALL,
    ).find(text)?.value ?: error("no stream for DelegateCaptureHost in $text")
    assertTrue(
      "op-38 must carry the capture; stream: $stream",
      Regex("$OP_CONTENT_CAPTURED, -?\\d+, \\d+, 1").containsMatchIn(stream),
    )
    assertTrue(
      "the State.value getter hop ($stateValueGetterId) must ride INSIDE the nested const (a live read, " +
        "never a baked snapshot); stream: $stream",
      stream.contains(stateValueGetterId.toString()),
    )
  }

  @Test
  fun `capture-free content stays byte-identical op-6`() {
    val text = manifestText()
    val stream = Regex("\\{[^{]*\"funKey\": ${"demo.PlainContentHost(kotlin.String)".hashCode()}.*?\\]", RegexOption.DOT_MATCHES_ALL)
      .find(text)?.value ?: error("no stream for PlainContentHost in $text")
    assertTrue(
      "no op-38 may appear in a capture-free stream — op-6 is the canonical encoding; stream: $stream",
      !Regex("\\b$OP_CONTENT_CAPTURED, ").containsMatchIn(stream),
    )
  }

  /**
   * A deeper read needs the middle stream to re-push: the middle content captures the body's slot and relays its own
   * capture (param 0), and the renumbering pass puts the inner capture past the middle's (param 1), where the runtime
   * has it.
   */
  @Test
  fun `a two-deep outer read converts, relayed through the middle content`() {
    assertRelayedTwoDeep("TwoDeepHost")
  }

  // ── The leaf-arg twins of the outer-capture routes ([argSource]'s IrGetValue / outer-delegate arms).

  @Test
  fun `a bare outer stored-local read in leaf-ARG position converts through op-38`() {
    val text = manifestText()
    assertTrue(
      "BareLocalArgHost must be covered — the bare IrGetValue leaf-arg must classify in argSource; $text",
      Regex("\"key\": \"demo\\.BareLocalArgHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val stream = Regex(
      "\\{[^{]*\"funKey\": ${"demo.BareLocalArgHost()".hashCode()}.*?(?=\\{[^{]*\"funKey\"|\"reloadableDecls\")",
      RegexOption.DOT_MATCHES_ALL,
    ).find(text)?.value ?: error("no stream for BareLocalArgHost in $text")
    assertTrue(
      "the captured variant [38, id, nested, 1] must carry the outer slot; stream: $stream",
      Regex("$OP_CONTENT_CAPTURED, -?\\d+, \\d+, 1").containsMatchIn(stream),
    )
    assertTrue(
      "the nested stream must reach SinkPalette through the value-stack EXIT; stream: $stream",
      stream.contains("demo.SinkPalette(demo.Palette)".hashCode().toString()),
    )
  }

  @Test
  fun `an outer delegated read in leaf-ARG position captures the delegate and keeps the value hop`() {
    val text = manifestText()
    assertTrue(
      "DelegateArgHost must be covered — the `val state by vmChain` leaf-arg shape is this coverage's target",
      Regex("\"key\": \"demo\\.DelegateArgHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val stream = Regex(
      "\\{[^{]*\"funKey\": ${"demo.DelegateArgHost()".hashCode()}.*?(?=\\{[^{]*\"funKey\"|\"reloadableDecls\")",
      RegexOption.DOT_MATCHES_ALL,
    ).find(text)?.value ?: error("no stream for DelegateArgHost in $text")
    assertTrue(
      "op-38 must carry the capture; stream: $stream",
      Regex("$OP_CONTENT_CAPTURED, -?\\d+, \\d+, 1").containsMatchIn(stream),
    )
    assertTrue(
      "the State.value getter hop ($stateValueGetterId) must ride INSIDE the nested const (the DELEGATE " +
        "slot crosses live, never a `.value` snapshot); stream: $stream",
      stream.contains(stateValueGetterId.toString()),
    )
  }

  @Test
  fun `a two-deep outer read in leaf-ARG position converts, relayed the same way`() {
    assertRelayedTwoDeep("TwoDeepArgHost")
  }

  /** [host]'s record is covered, its middle content relays capture 0 by an op-38, and its inner stream reads param 1. */
  private fun assertRelayedTwoDeep(host: String) {
    val text = manifestText()
    assertTrue(
      "$host converts; $text",
      Regex("\"key\": \"demo\\.$host\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val at = text.indexOf("\"funKey\": ${"demo.$host()".hashCode()}")
    assertTrue("no stream for $host in $text", at >= 0)
    val next = text.indexOf("\"funKey\":", at + 1)
    val stream = if (next < 0) text.substring(at) else text.substring(at, next)
    assertTrue(
      "the middle content pushes its own capture 0 into the inner one's op-38; stream: $stream",
      Regex("\"ops\": \\[8, 0, $OP_CONTENT_CAPTURED, -?\\d+, \\d+, 1\\]").containsMatchIn(stream),
    )
    assertTrue(
      "the inner stream reads its capture at param 1, past the middle's; stream: $stream",
      Regex("\"ops\": \\[8, 1,").containsMatchIn(stream),
    )
  }
}
