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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * A private composable the running app never registered is expanded, not called by its id. A resident save
 * compiles against the installed build and hands the producer the ids that build registered (`installedIds`). A
 * file-private callee's EXIT id is its key salted by its file ([OpStreamProducerFilePrivateExitGoldenTest]); one added
 * since the install is in no registry on the device, so a stream naming it would be refused there.
 *
 * Oracles, none derived from the output under test: without the option the stream is the one a compile without it
 * makes; with an id file that holds the callee's salted id it is that same stream byte for byte; with one that does
 * not, the call is the inline expansion the producer already falls back to for a call no EXIT takes (op-20 in the
 * callee's `HotSwanInlineCall|<key>` group, [OpStreamProducerInlineExpandGoldenTest]), and the salted id is absent.
 */
class OpStreamProducerAddedPrivateGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val screen = """
    package demo

    import androidx.compose.runtime.Composable

    @Composable fun Leaf(text: String) { }

    @Composable private fun Badge(text: String) { Leaf(text) }
    @Composable private fun Outer(text: String) { Leaf("o"); Badge(text) }

    @Composable fun Host(s: String) { Badge(s) }
    @Composable fun OuterHost(s: String) { Outer(s) }
  """

  private class Compiled(val manifest: String, val messages: List<String>, val salt: String)

  private fun compiled(tag: String, installed: ((salt: String) -> String?)? = null): Compiled {
    val workDir = tmp.newFolder("added-private-$tag")
    val salt = MessageDigest.getInstance("SHA-256")
      .digest(File(workDir, "src/Screen.kt").absolutePath.toByteArray(Charsets.UTF_8))
      .take(8).joinToString("") { "%02x".format(it) }
    val options = mutableListOf("enabled=false", "emitOpStreamManifest=true")
    if (installed != null) {
      val file = File(workDir, "installed-ids.txt")
      installed(salt)?.let { file.writeText(it) }
      options += "installedIds=${file.absolutePath}"
    }
    val r = RealComposePreK2Compiler.compile(
      workDir = workDir,
      moduleName = "pre-added-private-$tag",
      sources = mapOf("Screen.kt" to screen),
      prePluginOptions = options,
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return Compiled(r.opStreamManifest.readText(), r.messages, salt)
  }

  /** The manifest record of [hostKey]'s stream from its `"valueParamCount"` on (its funKey dropped), or null. */
  private fun recordOf(manifest: String, hostKey: String): String? {
    val at = manifest.indexOf("\"funKey\": ${hostKey.hashCode()},").takeIf { it >= 0 } ?: return null
    val open = manifest.lastIndexOf('{', at)
    var depth = 0
    for (i in open until manifest.length) {
      when (manifest[i]) {
        '{' -> depth++
        '}' -> if (--depth == 0) return manifest.substring(manifest.indexOf("\"valueParamCount\"", at), i + 1)
      }
    }
    error("unbalanced record for $hostKey")
  }

  private fun salted(key: String, salt: String): Int = "demo.$key@$salt".hashCode()

  private val leaf = "demo.Leaf(kotlin.String)".hashCode()

  @Test
  fun `without the installed ids a private callee is called by its salted id, as before`() {
    val c = compiled("none")
    val record = recordOf(c.manifest, "demo.Host(kotlin.String)")
    assertNotNull("Host converts", record)
    assertTrue("Host calls Badge by its salted id: $record", record!!.contains(salted("Badge(kotlin.String)", c.salt).toString()))
    assertFalse("and does not inline it: $record", record.contains("HotSwanInlineCall"))
  }

  @Test
  fun `an installed build that registered the callee keeps the call, byte for byte`() {
    val before = compiled("before")
    val after = compiled("registered") { salt ->
      listOf(salted("Badge(kotlin.String)", salt), salted("Outer(kotlin.String)", salt), leaf).joinToString("\n")
    }
    for (host in listOf("demo.Host(kotlin.String)", "demo.OuterHost(kotlin.String)")) {
      val a = recordOf(before.manifest, host)
      val b = recordOf(after.manifest, host)
      assertNotNull("$host converts without the option", a)
      // The two compiles salt from different paths, so the ids are compared through each one's own salt.
      val normalized = b!!.replace(Regex("-?\\d+")) { m ->
        when (m.value.toInt()) {
          salted("Badge(kotlin.String)", after.salt) -> salted("Badge(kotlin.String)", before.salt).toString()
          salted("Outer(kotlin.String)", after.salt) -> salted("Outer(kotlin.String)", before.salt).toString()
          else -> m.value
        }
      }
      assertEquals("$host is the stream it was", a, normalized)
    }
  }

  @Test
  fun `a callee the installed build never registered is expanded in its own group`() {
    val c = compiled("added") { leaf.toString() }
    val record = recordOf(c.manifest, "demo.Host(kotlin.String)")
    assertNotNull("Host converts through the expansion", record)
    assertFalse("no id the app lacks: $record", record!!.contains(salted("Badge(kotlin.String)", c.salt).toString()))
    val group = "HotSwanInlineCall|demo.Badge(kotlin.String)".hashCode()
    assertTrue("op-20 in Badge's own group, its arg the param: $record", record.contains("\"ops\": [7, 0, 31, $group, 8, 0, 20, 1, 1, 32]"))
    assertTrue("the nested stream is Badge's body, Leaf of its param: $record", record.contains("\"ops\": [8, 0, 9, $leaf, 1]"))
  }

  @Test
  fun `a registered callee inside an expansion is still called by its id`() {
    // Outer is new, Badge was installed: Outer expands, and inside it Badge keeps its EXIT.
    val c = compiled("nested") { salt -> listOf(salted("Badge(kotlin.String)", salt), leaf).joinToString("\n") }
    val record = recordOf(c.manifest, "demo.OuterHost(kotlin.String)")
    assertNotNull("OuterHost converts", record)
    assertFalse("Outer is expanded: $record", record!!.contains(salted("Outer(kotlin.String)", c.salt).toString()))
    assertTrue("Outer runs in its own group: $record", record.contains("HotSwanInlineCall|demo.Outer(kotlin.String)".hashCode().toString()))
    assertTrue("Badge is called by its id inside it: $record", record.contains(salted("Badge(kotlin.String)", c.salt).toString()))
  }

  @Test
  fun `an unreadable id file keeps the calls and says why`() {
    val c = compiled("unreadable") { null }
    val record = recordOf(c.manifest, "demo.Host(kotlin.String)")
    assertTrue("Host still calls Badge by its id: $record", record!!.contains(salted("Badge(kotlin.String)", c.salt).toString()))
    assertTrue(
      "the compile names the unread file: ${c.messages}",
      c.messages.any { "the ids the running app registered could not be read" in it },
    )
  }
}
