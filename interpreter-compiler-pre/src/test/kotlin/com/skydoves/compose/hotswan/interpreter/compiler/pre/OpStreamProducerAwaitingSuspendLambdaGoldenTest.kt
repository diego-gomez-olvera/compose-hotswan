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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A suspend lambda that awaits rides op 19. Op 42 interprets a suspend body, so it carries only one that never
 * suspends; one that awaits (`LaunchedEffect { listState.scrollToItem(0) }`, a `collect { }`) needs another route.
 * Op 19 hoists the compiled lambda instead, and the copy suspends as compiled code. Op 42 is still tried first, so an
 * edited suspension-free body keeps re-encoding as data. Real Compose plugin; `Effect` has `LaunchedEffect`'s block
 * shape.
 */
class OpStreamProducerAwaitingSuspendLambdaGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.getValue
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember
    import androidx.compose.runtime.setValue

    @Composable fun Label(text: String) { }
    class Scope
    suspend fun pause() { }
    fun sink() { }
    fun sinkInt(n: Int) { }
    @Composable fun Effect(key: Any?, block: suspend Scope.() -> Unit) { }

    @Composable fun AwaitHost() {
      Effect("a") {
        pause()
        sink()
      }
      Label("x")
    }

    @Composable fun AwaitWriteHost() {
      var done by remember { mutableStateOf(false) }
      Effect("w") {
        pause()
        done = true
      }
      Label(done.toString())
    }

    @Composable fun FreeHost() {
      Effect("f") { sink() }
      Label("x")
    }

    // op-19's capture cap is 16: sixteen convert, seventeen refuse.
    @Composable fun SixteenHost(a: Int, b: Int, c: Int, d: Int, e: Int, f: Int, g: Int, h: Int, i: Int, j: Int, k: Int, l: Int, m: Int, n: Int, o: Int, p: Int) {
      Effect("s") {
        pause()
        sinkInt(a + b + c + d + e + f + g + h + i + j + k + l + m + n + o + p)
      }
    }
    @Composable fun WideHost(a: Int, b: Int, c: Int, d: Int, e: Int, f: Int, g: Int, h: Int, i: Int, j: Int, k: Int, l: Int, m: Int, n: Int, o: Int, p: Int, q: Int) {
      Effect("n") {
        pause()
        sinkInt(a + b + c + d + e + f + g + h + i + j + k + l + m + n + o + p + q)
      }
    }

    // op-19 recovers the lambda, then a later argument of the same call refuses (an anonymous object).
    @Composable fun EffectTail(block: suspend Scope.() -> Unit, tail: Any?) { }
    fun wrap(block: suspend Scope.() -> Unit, tail: Any?): Int = 1
    @Composable fun TailHost() {
      EffectTail({ pause() }, object {})
    }
    @Composable fun TailValueHost() {
      Label(wrap({ pause() }, object {}).toString())
    }
  """

  private lateinit var src: File

  private fun compiled(): String {
    val workDir = tmp.newFolder("awaiting-suspend")
    val r = RealComposePreK2Compiler.compile(
      workDir = workDir,
      moduleName = "pre-awaiting-suspend",
      sources = mapOf("Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    src = File(workDir, "src/Screen.kt")
    return r.opStreamManifest.readText() + "\n=== exclusions ===\n" + r.producerExclusions.readText()
  }

  private fun stream(text: String, key: String): String {
    val start = text.indexOf("\"funKey\": ${key.hashCode()},")
    if (start < 0) error("no stream for $key in $text")
    val next = text.indexOf("\"funKey\":", start + 1)
    return text.substring(start, if (next < 0) text.length else next)
  }

  @Test
  fun `a suspend lambda that awaits rides op-19 under the fingerprint both halves compute`() {
    val text = compiled()
    val s = stream(text, "demo.AwaitHost()")
    val fp = MakeLambdaFingerprintMirror.fingerprintOf(src.absolutePath, src.readText(), "AwaitHost", "Effect(\"a\") ")
    assertTrue("the hoisted lambda, no captures; $s", s.contains("19, $fp, 0"))
    assertFalse("never op-42; $s", Regex("\\b42, ").containsMatchIn(s.substringBefore("\"consts\"")))
  }

  @Test
  fun `an awaiting lambda that writes an outer delegate takes the delegate as its capture`() {
    val text = compiled()
    val s = stream(text, "demo.AwaitWriteHost()")
    assertTrue("one capture, the delegate's slot; $s", Regex("16, \\d+, 19, -?\\d+, 1\\b").containsMatchIn(s))
  }

  @Test
  fun `a suspension-free body stays op-42 data`() {
    val text = compiled()
    val s = stream(text, "demo.FreeHost()")
    assertTrue("op-42; $s", Regex("\\b42, ").containsMatchIn(s))
    assertFalse("not op-19; $s", Regex("\\b19, ").containsMatchIn(s.substringBefore("\"consts\"")))
  }

  @Test
  fun `op-19's own gate still refuses, and the exclusion sidecar names it for a suspend lambda`() {
    val text = compiled()
    assertTrue(
      "WideHost: $text",
      Regex(
        "WideHost[^}]*a suspend lambda converts neither from its compiled baseline nor as data — deepest cause: " +
          "op-19 refuses it: it captures 17 values, more than the 16",
      ).containsMatchIn(text),
    )
    assertTrue("its data form is named op-42: $text", Regex("WideHost[^}]*; as data \\(op-42\\): ").containsMatchIn(text))
  }

  @Test
  fun `sixteen captures ride op-19`() {
    val text = compiled()
    val s = stream(text, "demo.SixteenHost(${List(16) { "kotlin.Int" }.joinToString(",")})")
    assertTrue("the sixteen params, then the hoisted lambda; $s", Regex("19, -?\\d+, 16, ").containsMatchIn(s))
  }

  /** A recovered lambda leaves no cause behind: op-42's note is not what a later refusal in the same call reports. */
  @Test
  fun `op-42's note does not outlive a lambda op-19 recovered`() {
    val text = compiled()
    for (host in listOf("TailHost", "TailValueHost")) {
      val record = Regex("\"key\": \"demo\\.$host\\(\\)\"[^}]*?\"detail\": \"([^\"]*)\"").find(text)?.groupValues?.get(1)
        ?: error("no exclusion record for $host in $text")
      assertFalse("$host must not blame the recovered lambda's suspend call; got: $record", record.contains("is a `suspend` call"))
    }
  }
}
