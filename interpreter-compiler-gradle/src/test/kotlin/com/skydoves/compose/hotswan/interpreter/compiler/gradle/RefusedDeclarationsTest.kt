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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * [RefusedDeclarations], #41: which refused declarations a reload's edit changed since the install, read
 * from the compiler's manifests the way the plugin writes them.
 */
class RefusedDeclarationsTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun sha(text: String) =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

  /** A manifest and its fingerprints, as the compiler writes them, for [source] as it is on disk now. */
  private fun manifest(dir: File, name: String, source: File, rows: Map<String, String>, sourceHash: String = sha(source.readText())) {
    dir.mkdirs()
    File(dir, "$name.refused").writeText(
      "# HotSwan v2 refused class manifest\nversion: 1\nsource: ${source.path}\nsourceHash: $sourceHash\ncount: ${rows.size}\n" +
        rows.keys.joinToString("") { "$it\tGENERIC_DECLARATION\t-\tit is generic\n" },
    )
    File(dir, "$name.refused.fp").writeText(rows.entries.joinToString("") { "${it.key}\t${it.value}\n" })
  }

  private fun gathered(dir: File, key: String = ":app-debug", compiled: Set<String> = setOf("demo.LiveKt", "demo.EditedKt", "demo.GoneKt", "demo.SharedKt")): RefusedDeclarations.Module {
    val out = File(tmp.root, "out-${System.nanoTime()}.txt")
    RefusedDeclarations.gather(dir, key, compiled, out)
    return RefusedDeclarations.parse(out.readText())!!
  }

  @Test fun `a manifest made from the text on disk counts, a stale or orphaned one does not`() {
    val dir = tmp.newFolder("refused")
    val live = tmp.newFile("Live.kt").apply { writeText("fun <T> a(x: T) = x\n") }
    val edited = tmp.newFile("Edited.kt").apply { writeText("fun <T> b(x: T) = x\n") }
    manifest(dir, "Live.kt-1", live, mapOf("demo.LiveKt.a" to "f1"))
    manifest(dir, "Edited.kt-2", edited, mapOf("demo.EditedKt.b" to "f2"), sourceHash = sha("the text before the edit"))
    manifest(dir, "Gone.kt-3", File(tmp.root, "Gone.kt"), mapOf("demo.GoneKt.c" to "f3"), sourceHash = "0")
    val module = gathered(dir)
    assertEquals(":app-debug", module.key)
    assertEquals(mapOf("demo.LiveKt.a" to RefusedDeclarations.Entry("demo.LiveKt.a", "f1", "it is generic")), module.entries)
  }

  @Test fun `only declarations this compilation compiled count, and a name two manifests give is dropped`() {
    val dir = tmp.newFolder("shared")
    val android = tmp.newFile("Live.kt").apply { writeText("fun <T> a(x: T) = x\n") }
    val jvm = tmp.newFile("Jvm.kt").apply { writeText("fun <T> j(x: T) = x\n") }
    val debug = tmp.newFile("SharedDebug.kt").apply { writeText("fun <T> s(x: T) = x\n") }
    val release = tmp.newFile("SharedRelease.kt").apply { writeText("fun <T> s(x: T) = x // release\n") }
    manifest(dir, "Live.kt-1", android, mapOf("demo.LiveKt.a" to "f1"))
    manifest(dir, "Jvm.kt-2", jvm, mapOf("demo.JvmKt.j" to "f2"))
    manifest(dir, "Shared.kt-3", debug, mapOf("demo.SharedKt.s" to "f3"))
    manifest(dir, "Shared.kt-4", release, mapOf("demo.SharedKt.s" to "f4"))
    assertEquals(setOf("demo.LiveKt.a"), gathered(dir).entries.keys)
  }

  @Test fun `a module with nothing refused still says so`() {
    assertEquals(RefusedDeclarations.Module(":lib-debug", emptyMap()), gathered(tmp.newFolder("empty"), ":lib-debug"))
  }

  private fun module(key: String, vararg entries: Pair<String, String>) =
    RefusedDeclarations.Module(key, entries.associate { (n, f) -> n to RefusedDeclarations.Entry(n, f, "why") })

  @Test fun `compare names a changed declaration of a module both sides describe, and says how many it covered`() {
    val installed = listOf(module(":app-debug", "a.Kt.same" to "1", "a.Kt.changed" to "2"))
    val current = listOf(
      module(":app-debug", "a.Kt.same" to "1", "a.Kt.changed" to "3", "a.Kt.notThenGathered" to "4"),
      module(":lib-debug", "b.Kt.unknown" to "5"),
    )
    val result = RefusedDeclarations.compare(current, installed)
    assertEquals(listOf("a.Kt.changed"), result.changed.map { it.fqName })
    assertEquals(1, result.comparedModules)
    assertEquals(2, result.currentModules)
    assertEquals(emptyList<RefusedDeclarations.Entry>(), RefusedDeclarations.compare(current, emptyList()).changed)
  }

  @Test fun `a gathered file and a seen store round-trip, and anything else is not one`() {
    val module = RefusedDeclarations.Module(":app-debug", mapOf("a.B.c" to RefusedDeclarations.Entry("a.B.c", "ff", "why\twith a tab")))
    assertEquals(module, RefusedDeclarations.parse(RefusedDeclarations.render(module)))
    assertNull(RefusedDeclarations.parse("not a gathered file\n"))
    val seen = RefusedDeclarations.parseSeen(RefusedDeclarations.renderSeen("d1", listOf(module, module(":empty-debug"))))!!
    assertEquals("d1", seen.first)
    assertEquals(listOf(":app-debug" to mapOf("a.B.c" to "ff"), ":empty-debug" to emptyMap()), seen.second.map { m -> m.key to m.entries.mapValues { it.value.fingerprint } })
    assertNull(RefusedDeclarations.parseSeen("x\n"))
  }

  @Test fun `the reload line pins the head and the separator the IDE reads`() {
    assertEquals("hotswan: refused-edits=0 modules=2/2", HotReloadMarkers.refusedEdits(emptyList(), 2, 2))
    val line = HotReloadMarkers.refusedEdits(listOf("a.BKt.c" to "it is generic", "a.D" to "why"), 1, 2)
    assertEquals("hotswan: refused-edits=2 modules=1/2 [a.BKt.c; a.D]", line.substring(0, line.indexOf(']') + 1))
  }

  /** The compiler plugin writes these; this artifact cannot see its classes, so both sides pin the same literals. */
  @Test fun `the compiler's file names and source hash are pinned`() {
    val dir = tmp.newFolder("pin")
    val src = tmp.newFile("Pin.kt").apply { writeText("\uFEFFfun <T> p(x: T) = x\r\n") }
    // The compiler's `SkipManifest.sourceHash`: BOM dropped, line separators normalized.
    manifest(dir, "Pin.kt-1.refused".removeSuffix(".refused"), src, mapOf("demo.PinKt.p" to "fp"), sourceHash = sha("fun <T> p(x: T) = x\n"))
    assertEquals(setOf("demo.PinKt.p"), gathered(dir, compiled = setOf("demo.PinKt")).entries.keys)
    assertTrue(File(dir, "Pin.kt-1.refused.fp").isFile)
  }
}
