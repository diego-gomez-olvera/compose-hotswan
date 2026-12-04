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
import java.io.File

/**
 * Op 19 takes a lambda that references its own file's privates. A top-level `private` has a file-local klib
 * signature, so a copy hoisted into the registrar's file could not link it. The registrar hoists such a lambda into
 * its own file's registration function (`hotSwanFilePrivates$<salt>`), where the reference is an ordinary same-file
 * one, and the producer mirrors the rule. The `try` keeps op 47, which carries a plain body as data, out of the way.
 * Real Compose plugin.
 */
class OpStreamProducerOwnFilePrivateLambdaGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable

    @Composable fun Btn(onClick: () -> Unit) { }
    private fun secret(n: Int) { }
    private object Vault { fun open() { } }
    private class Card(val n: Int)
    fun sinkAny(a: Any?) { }

    @Composable fun OwnPrivateHost(n: Int) {
      Btn(onClick = { try { secret(n) } catch (t: Throwable) { } })
    }
    @Composable fun OwnPrivateObjectHost() {
      Btn(onClick = { try { Vault.open() } catch (t: Throwable) { } })
    }
    @Composable fun OwnPrivateClassHost(n: Int) {
      Btn(onClick = { try { sinkAny(Card(n)) } catch (t: Throwable) { } })
    }
    // A private composable taking content: no EXIT is ever registered for it, so it must never be called as one.
    @Composable private fun Frame(content: @Composable () -> Unit) { content() }
    @Composable fun FrameHost() { Frame { Btn(onClick = { }) } }
    class Panel {
      private fun hidden() { }
      @Composable fun ClassPrivateHost() {
        Btn(onClick = { try { hidden() } catch (t: Throwable) { } })
      }
    }
  """

  private lateinit var src: File

  private fun compiled(): String {
    val workDir = tmp.newFolder("own-file-private")
    val r = RealComposePreK2Compiler.compile(
      workDir = workDir,
      moduleName = "pre-own-file-private",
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
  fun `a lambda calling its own file's private function rides op-19`() {
    val text = compiled()
    val s = stream(text, "demo.OwnPrivateHost(kotlin.Int)")
    val fp = MakeLambdaFingerprintMirror.fingerprintOf(src.absolutePath, src.readText(), "OwnPrivateHost", "Btn(onClick = ", "n:kotlin.Int")
    assertTrue("the param, then the hoisted lambda under both halves' fingerprint; $s", s.contains("8, 0, 19, $fp, 1, "))
  }

  /** A private callee taking content goes through inline expansion like any private callee, never its own EXIT id. */
  @Test
  fun `a private composable taking content is never called by its id`() {
    val text = compiled()
    val frameId = "demo.Frame(kotlin.Function2)".hashCode()
    // Frame's own stream is keyed by that id; FrameHost's must not name it. Inline expansion does not take a callee's
    // content, so FrameHost is excluded; a stream it gains later must still not call Frame by id.
    val at = text.indexOf("\"funKey\": ${"demo.FrameHost()".hashCode()},")
    if (at >= 0) {
      val host = stream(text, "demo.FrameHost()")
      assertTrue("FrameHost must not call Frame by its id $frameId: $host", !Regex("\\b$frameId\\b").containsMatchIn(host))
    } else {
      assertTrue("FrameHost is excluded with a record: $text", text.contains("\"key\": \"demo.FrameHost()\",\n      \"fqName\""))
    }
  }

  /** A class-private member is out of reach of any function outside its class, the file's own included. */
  @Test
  fun `a class-private member still refuses it, named`() {
    val text = compiled()
    assertTrue(
      "ClassPrivateHost: $text",
      Regex(
        "ClassPrivateHost[^}]*op-19 refuses it: it references `hidden`, which is or sits in a class-private or local " +
          "declaration",
      ).containsMatchIn(text),
    )
  }

  @Test
  fun `a private object or class of its own file does not refuse it either`() {
    val text = compiled()
    assertTrue("OwnPrivateObjectHost: $text", Regex("\\b19, -?\\d+, 0, ").containsMatchIn(stream(text, "demo.OwnPrivateObjectHost()")))
    assertTrue("OwnPrivateClassHost: $text", Regex("8, 0, 19, -?\\d+, 1, ").containsMatchIn(stream(text, "demo.OwnPrivateClassHost(kotlin.Int)")))
  }
}
