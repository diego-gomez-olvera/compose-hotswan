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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * A file-private composable that inlining cannot take rides its exit under a salted id. A screen calling
 * `private fun Header(startContent: @Composable RowScope.() -> Unit, …)`, whose body calls a two-content composable
 * that op 37 does not take, cannot inline it. Header's own file registers it under `"<key>@<file salt>"`
 * (`ComposableThunkInjector.buildFilePrivateRegistrars`), so the call rides the exit paths.
 *
 * The oracle is a public twin of each callee: a public callee rides the exit paths, so the private call's stream must
 * be the twin call's, with the salted id in the twin's id's place. The salt is recomputed from its definition (the
 * first 8 bytes of SHA-256 of the file's path). Real Compose plugin.
 */
class OpStreamProducerFilePrivateExitGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  // Each callee's body reassigns a `var`, which the producer cannot express, so no private one inlines.
  private val screen = """
    package demo

    import androidx.compose.runtime.Composable

    interface PanelScope
    object PanelScopeImpl : PanelScope

    @Composable fun Leaf(text: String) { }

    @Composable private fun Plain(text: String) { var n = text; n = "b"; Leaf(n) }
    @Composable fun PlainPub(text: String) { var n = text; n = "b"; Leaf(n) }
    @Composable private fun Framed(title: String, content: @Composable () -> Unit) { var n = title; n = "b"; Leaf(n); content() }
    @Composable fun FramedPub(title: String, content: @Composable () -> Unit) { var n = title; n = "b"; Leaf(n); content() }
    @Composable private fun Scoped(title: String, content: @Composable PanelScope.() -> Unit) {
      var n = title; n = "b"; Leaf(n); PanelScopeImpl.content()
    }
    @Composable fun ScopedPub(title: String, content: @Composable PanelScope.() -> Unit) {
      var n = title; n = "b"; Leaf(n); PanelScopeImpl.content()
    }
    @Composable private fun Two(a: @Composable () -> Unit, b: @Composable () -> Unit) { var n = "a"; n = "b"; Leaf(n); a(); b() }
    @Composable fun TwoPub(a: @Composable () -> Unit, b: @Composable () -> Unit) { var n = "a"; n = "b"; Leaf(n); a(); b() }
    @Composable private fun Opt(title: String, content: @Composable () -> Unit = { }) { var n = title; n = "b"; Leaf(n); content() }
    @Composable fun OptPub(title: String, content: @Composable () -> Unit = { }) { var n = title; n = "b"; Leaf(n); content() }
    // A conditional before the blocker: the failed inline numbers it, and the numbering must not leak past the call.
    @Composable private fun Branchy(flag: Boolean) { if (flag) Leaf("y") else Leaf("n"); var n = "a"; n = "b"; Leaf(n) }
    @Composable fun BranchyPub(flag: Boolean) { if (flag) Leaf("y") else Leaf("n"); var n = "a"; n = "b"; Leaf(n) }
    @Composable private fun <T : Comparable<T>> Ranked(value: T) { var n = "a"; n = "b"; Leaf(n) }
    @Composable private inline fun Inl(text: String) { var n = text; n = "b"; Leaf(n) }
    @Composable private fun Counted(): Int { var n = 1; n = 2; return n }
    @Composable private fun NullableUnit(): Unit? { var n = 1; n = 2; return null }

    @Composable fun PlainHost(s: String) { Plain(s) }
    @Composable fun PlainPubHost(s: String) { PlainPub(s) }
    @Composable fun FramedHost() { Framed("t") { Leaf("in") } }
    @Composable fun FramedPubHost() { FramedPub("t") { Leaf("in") } }
    @Composable fun ScopedHost() { Scoped("t") { Leaf("in") } }
    @Composable fun ScopedPubHost() { ScopedPub("t") { Leaf("in") } }
    @Composable fun TwoHost() { Two({ Leaf("a") }, { Leaf("b") }) }
    @Composable fun TwoPubHost() { TwoPub({ Leaf("a") }, { Leaf("b") }) }
    @Composable fun OptHost() { Opt("t") }
    @Composable fun OptPubHost() { OptPub("t") }
    @Composable fun ForwardHost(c: @Composable () -> Unit) { Framed("t", c) }
    // No EXIT path takes a forwarded content, and this body converts: the inline expansion is the fallback.
    @Composable private fun FwdBox(content: @Composable () -> Unit) { Leaf("box"); content() }
    @Composable fun FwdBoxHost(c: @Composable () -> Unit) { FwdBox(c) }
    @Composable fun ForwardPubHost(c: @Composable () -> Unit) { FramedPub("t", c) }
    @Composable fun BranchyHost(flag: Boolean) { Branchy(flag); if (flag) Leaf("after") }
    @Composable fun BranchyPubHost(flag: Boolean) { BranchyPub(flag); if (flag) Leaf("after") }
    @Composable fun RankedHost() { Ranked(1) }
    @Composable fun InlHost() { Inl("a") }
    @Composable fun CountedHost() { Counted() }
    @Composable fun NullableUnitHost() { NullableUnit() }
  """

  private class Compiled(val manifest: String, val exclusions: String, val salt: String)

  private fun compiled(): Compiled {
    val workDir = tmp.newFolder("file-private-exit")
    val r = RealComposePreK2Compiler.compile(
      workDir = workDir,
      moduleName = "pre-file-private-exit",
      sources = mapOf("Screen.kt" to screen),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val salt = MessageDigest.getInstance("SHA-256")
      .digest(File(workDir, "src/Screen.kt").absolutePath.toByteArray(Charsets.UTF_8))
      .take(8).joinToString("") { "%02x".format(it) }
    return Compiled(r.opStreamManifest.readText(), r.producerExclusions.readText(), salt)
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

  private fun withId(record: String, from: Int, to: Int): String =
    record.replace(Regex("(?<![0-9-])$from(?![0-9])"), to.toString())

  private fun excludedReason(exclusions: String, fq: String): String? =
    Regex("\\{[^{}]*\"fqName\": \"$fq\"[^{}]*?\"reason\": \"([A-Z_]+)\"").find(exclusions)?.groupValues?.get(1)

  @Test
  fun `each shape's call rides the EXIT its public twin rides, under the salted id`() {
    val c = compiled()
    val twins = listOf(
      Triple("PlainHost(kotlin.String)", "PlainPubHost(kotlin.String)", "Plain(kotlin.String)" to "PlainPub(kotlin.String)"),
      Triple("FramedHost()", "FramedPubHost()", "Framed(kotlin.String,kotlin.Function2)" to "FramedPub(kotlin.String,kotlin.Function2)"),
      Triple("ScopedHost()", "ScopedPubHost()", "Scoped(kotlin.String,kotlin.Function3)" to "ScopedPub(kotlin.String,kotlin.Function3)"),
      Triple("TwoHost()", "TwoPubHost()", "Two(kotlin.Function2,kotlin.Function2)" to "TwoPub(kotlin.Function2,kotlin.Function2)"),
      Triple("OptHost()", "OptPubHost()", "Opt(kotlin.String,kotlin.Function2)" to "OptPub(kotlin.String,kotlin.Function2)"),
      // The host's own conditional keeps the key its twin's has: the failed inline's branch ordinal is rolled back.
      Triple("BranchyHost(kotlin.Boolean)", "BranchyPubHost(kotlin.Boolean)", "Branchy(kotlin.Boolean)" to "BranchyPub(kotlin.Boolean)"),
    )
    for ((host, twinHost, callees) in twins) {
      val privateId = "demo.${callees.first}@${c.salt}".hashCode()
      val publicId = "demo.${callees.second}".hashCode()
      val twin = recordOf(c.manifest, "demo.$twinHost")
      assertNotNull("the public twin $twinHost converts (else this row compares nothing)", twin)
      assertTrue("$twinHost calls its callee by the public id", twin!!.contains(publicId.toString()))
      val record = recordOf(c.manifest, "demo.$host")
      assertNotNull("$host converts, calling its private callee through its EXIT", record)
      assertEquals("$host is its twin's stream under the salted id", twin, withId(record!!, privateId, publicId))
    }
  }

  @Test
  fun `a call no EXIT path takes falls back to inline expansion`() {
    val c = compiled()
    // The forwarded content is the nested stream's param 0, which it invokes (op-33) after its own Leaf.
    val record = recordOf(c.manifest, "demo.FwdBoxHost(kotlin.Function2)")
    assertNotNull("FwdBoxHost converts through the inline fallback: ${c.exclusions}", record)
    val leaf = "demo.Leaf(kotlin.String)".hashCode()
    // Inside a movable group of its own keyed by the callee: FwdBox is restartable.
    val group = "HotSwanInlineCall|demo.FwdBox(kotlin.Function2)"
    assertTrue(
      "the host inlines FwdBox (op-20) with the content as its one arg, in the callee's group: $record",
      record!!.contains("\"ops\": [7, 0, 31, ${group.hashCode()}, 8, 0, 20, 1, 1, 32]"),
    )
    assertTrue("the nested stream is FwdBox's own body: $record", record.contains("\"ops\": [4, $leaf, 1, 0, 33, 0]"))
  }

  @Test
  fun `an admissible private callee's refusal is its public twin's, and an inadmissible one takes no EXIT`() {
    val c = compiled()
    // A forwarded content does not ride op-6; the private call refuses for that, not for the inline it fell back from.
    val twinReason = excludedReason(c.exclusions, "demo.ForwardPubHost")
    assertNotNull("ForwardPubHost is excluded (else this compares nothing): ${c.exclusions}", twinReason)
    assertEquals("ForwardHost is refused for its twin's reason", twinReason, excludedReason(c.exclusions, "demo.ForwardHost"))
    // `Ranked`'s self-referential bound bars its EXIT as it bars a public callee's, so it takes no EXIT, and the reason
    // is the one the inline hit in its body (the reassigned `var`).
    assertEquals("RankedHost takes no EXIT", null, recordOf(c.manifest, "demo.RankedHost()"))
    assertEquals("LOCAL_VAR", excludedReason(c.exclusions, "demo.RankedHost"))
    // The registrar's other bars, mirrored: an inline callee and a value-returning one take no EXIT either.
    assertEquals("InlHost takes no EXIT", null, recordOf(c.manifest, "demo.InlHost()"))
    assertEquals("CountedHost takes no EXIT", null, recordOf(c.manifest, "demo.CountedHost()"))
    // `Unit?` is not the registrar's `Unit`, so it bars the EXIT too.
    assertEquals("NullableUnitHost takes no EXIT", null, recordOf(c.manifest, "demo.NullableUnitHost()"))
  }
}
