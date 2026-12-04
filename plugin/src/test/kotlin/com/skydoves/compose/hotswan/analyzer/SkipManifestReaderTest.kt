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
package com.skydoves.compose.hotswan.analyzer

import com.skydoves.compose.hotswan.LogColor
import com.skydoves.compose.hotswan.classifyLogColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * **The skip-manifest consumer.**
 *
 * Two failure directions, and they pull opposite ways:
 *  - **silence**: an edit to a refused class would vanish behind a green `reloaded (N)`, so a manifest
 *    that provably names a refusal must produce a line;
 *  - **noise would be worse than the silence it replaces**: this fires on every save, so every
 *    unprovable case must return `null`, and a healthy file must produce nothing at all.
 *
 * Most tests below are therefore negative: they take a manifest that is *almost* usable and
 * assert the reader refuses to say anything from it.
 */
class SkipManifestReaderTest {

  @get:Rule val tmp = TemporaryFolder()

  private val source = "package demo\nclass HomeViewModel : ScreenModel()\n"

  private val vmRow = "demo.HomeViewModel\tVIEW_RECEIVER_SUBTYPE\tandroidx.lifecycle.ViewModel\t" +
    "it extends androidx.lifecycle.ViewModel, a type this module does not compile"

  /** Lays out `<root>/<dirName>/{build.gradle.kts, src/Foo.kt, build/…/Foo.kt-*.refused}`. */
  private fun layout(
    rows: List<String> = listOf(vmRow),
    text: String = source,
    hashOf: String = source,
    header: String = SkipManifestReader.HEADER,
    version: Int = SkipManifestReader.SCHEMA_VERSION,
    declaredCount: Int? = null,
    recordedPath: String? = null,
    dirName: String = "mod",
    fileName: String = "HomeViewModel.kt",
    writeManifest: Boolean = true,
  ): String {
    val mod = tmp.newFolder(dirName)
    File(mod, "build.gradle.kts").writeText("plugins { id(\"x\") }")
    val src = File(mod, "src").apply { mkdirs() }
    val kt = File(src, fileName).apply { writeText(text) }
    if (!writeManifest) return kt.absolutePath
    val dir = File(mod, "build/${SkipManifestReader.RELATIVE_DIR}").apply { mkdirs() }
    val path = recordedPath ?: kt.absolutePath
    val body = buildString {
      append(header).append('\n')
      append("version: ").append(version).append('\n')
      append("source: ").append(path).append('\n')
      append("sourceHash: ").append(SkipManifestReader.sourceHash(hashOf)).append('\n')
      append("count: ").append(declaredCount ?: rows.size).append('\n')
      rows.forEach { append(it).append('\n') }
    }
    File(dir, SkipManifestReader.fileNameFor(path)).writeText(body)
    return kt.absolutePath
  }

  private fun notice(vararg paths: String): String? =
    SkipManifestReader.refusalNoticeFor(paths.toList()) { File(it).takeIf { f -> f.isFile }?.readText() }

  // ── the provable cases ───────────────────────────────────────────────────

  @Test
  fun `THE POINT — a refusal in a file the user just edited is named, with its reason`() {
    val path = layout()
    val line = notice(path)
    assertNotNull("a refusal in an edited file must be reported, never silent", line)
    assertTrue("must name the class: $line", line!!.contains("HomeViewModel"))
    assertTrue("must say it is not hot-reloadable: $line", line.contains("NOT hot-reloadable"))
    assertTrue("must give the reason: $line", line.contains("androidx.lifecycle.ViewModel"))
    assertTrue("must give the remedy: $line", line.contains("rebuild"))
  }

  @Test
  fun `a manifest that describes THIS text yields its complete refusal list`() {
    val path = layout(rows = listOf(vmRow, "demo.Other\tINVALID_IR\t-\tw"))
    val refusals = SkipManifestReader.refusalsFor(path, source)
    assertEquals(listOf("demo.HomeViewModel", "demo.Other"), refusals!!.map { it.fqName })
    assertEquals("VIEW_RECEIVER_SUBTYPE", refusals[0].reasonCode)
    assertEquals("androidx.lifecycle.ViewModel", refusals[0].superClass)
  }

  @Test
  fun `a file the compiler refused NOTHING in is proven clean, not unknown`() {
    // The distinction the whole design rests on: an empty manifest is a proof, a missing one
    // is ignorance. Without it a healthy file and an uncompiled one look identical.
    val path = layout(rows = emptyList())
    assertEquals(emptyList<SkipManifestReader.Refusal>(), SkipManifestReader.refusalsFor(path, source))
  }

  // ── #41: only the refusals the edit changed ──

  @Test
  fun `a reload that says which refusals its edit changed narrows the notice to those it could compare`() {
    val path = layout(
      rows = listOf(
        vmRow,
        "demo.HomeScreenKt.sectionItems\tGENERIC_DECLARATION\t-\tit is generic",
        "demo.HomeScreenKt.other\tGENERIC_DECLARATION\t-\tit is generic",
      ),
    )
    // The compiler fingerprinted the two generic functions only, so a reload could compare those and not the class.
    val manifest = File(SkipManifestReader.manifestDirFor(path), SkipManifestReader.fileNameFor(path))
    File(manifest.path + SkipManifestReader.FINGERPRINT_SUFFIX).writeText("demo.HomeScreenKt.other\tf1\ndemo.HomeScreenKt.sectionItems\tf2\n")
    fun narrowed(only: Set<String>?) =
      SkipManifestReader.refusalNoticeFor(listOf(path), only = only) { File(it).takeIf { f -> f.isFile }?.readText() }
    val line = narrowed(setOf("demo.HomeScreenKt.sectionItems"))!!
    assertTrue(line, line.startsWith("2 declarations") && line.contains("sectionItems") && line.contains("HomeViewModel"))
    assertFalse("a compared, unedited refusal beside it is not named: $line", line.contains("HomeScreenKt.other"))
    val clean = narrowed(emptySet())!!
    assertTrue("what could not be compared is still named: $clean", clean.startsWith("1 declaration") && clean.contains("HomeViewModel"))
    assertTrue("no word from the build: every refusal, as before", narrowed(null)!!.startsWith("3 declarations"))
  }

  @Test
  fun `the refused-edits lines are read back, and anything short of a full comparison is not a zero`() {
    assertEquals(
      setOf("demo.HomeScreenKt.sectionItems", "demo.Vm", "demo.Lib"),
      SkipManifestReader.refusedEditsIn(
        "> Task :app:hotReloadDebug\nhotswan: refused-edits=2 modules=2/2 [demo.HomeScreenKt.sectionItems; demo.Vm]: " +
          "demo.HomeScreenKt.sectionItems (it is generic); demo.Vm (why). The app keeps running their installed code; " +
          "rebuild and reinstall to run the edit.\nhotReload: applied — reloadedCount=3\n" +
          "hotswan: refused-edits=1 modules=1/1 [demo.Lib]: demo.Lib (why).\n",
      ),
    )
    assertEquals(emptySet<String>(), SkipManifestReader.refusedEditsIn("hotswan: refused-edits=0 modules=3/3\n"))
    assertNull("a module the install did not describe", SkipManifestReader.refusedEditsIn("hotswan: refused-edits=0 modules=1/2\n"))
    assertNull(SkipManifestReader.refusedEditsIn("hotswan: refused-edits=unchecked (no data)\n"))
    assertNull(SkipManifestReader.refusedEditsIn("hotswan: refused-edits=0 modules=1/1\nhotswan: refused-edits=unchecked (x)\n"))
    assertNull(SkipManifestReader.refusedEditsIn("hotReload: applied — reloadedCount=3\n"))
    // The Gradle plugin's `HotReloadMarkers.REFUSED_EDITS_HEAD` and the compiler's `SkipManifest.FINGERPRINT_SUFFIX`.
    assertEquals("hotswan: refused-edits=", SkipManifestReader.REFUSED_EDITS_HEAD)
    assertEquals(".fp", SkipManifestReader.FINGERPRINT_SUFFIX)
  }

  // ── the plus-only gate: the reason this cannot spam a healthy reload ──

  @Test
  fun `THE PLUS-ONLY GUARANTEE — a healthy file produces NO line at all`() {
    val path = layout(rows = emptyList())
    assertNull("a clean file must be silent, not '0 classes were skipped'", notice(path))
  }

  @Test
  fun `a file HotSwan never compiled produces no line — ignorance is not an accusation`() {
    val path = layout(writeManifest = false)
    assertNull(notice(path))
  }

  @Test
  fun `a file edited AFTER the build produces no line — the manifest describes other text`() {
    // The sidecar is not a declared Gradle output, so an UP-TO-DATE or cache-restored compile leaves it
    // describing whatever kotlinc last actually saw.
    val path = layout(hashOf = "$source// saved again while the build ran\n")
    assertNull(notice(path))
  }

  @Test
  fun `one refused file among many healthy ones names only the refused one`() {
    val bad = layout(dirName = "bad")
    val good = layout(rows = emptyList(), dirName = "good", fileName = "Screen.kt")
    val unknown = layout(dirName = "unknown", fileName = "Other.kt", writeManifest = false)
    val line = notice(good, unknown, bad)!!
    assertTrue(line.contains("HomeViewModel"))
    assertFalse(line.contains("Screen"))
    assertFalse(line.contains("Other"))
    assertTrue("exactly one: $line", line.startsWith("1 declaration you just edited is"))
  }

  @Test
  fun `the same class arriving twice is named once`() {
    val path = layout()
    assertTrue(notice(path, path)!!.startsWith("1 declaration you just edited is"))
  }

  @Test
  fun `the line caps the names and says how many it dropped — a JLabel truncates the END`() {
    val many = (1..7).map { "demo.C$it\tINVALID_IR\t-\twhy $it" }
    val line = notice(layout(rows = many))!!
    assertTrue(line.startsWith("7 declarations you just edited are"))
    assertTrue("must name the first ${SkipManifestReader.NOTICE_NAME_CAP}: $line", line.contains("C1 —"))
    assertTrue(line.contains("C3 —"))
    assertFalse("must stop at the cap: $line", line.contains("C4 —"))
    assertTrue(line.endsWith("and 4 more"))
    assertTrue("the count, the consequence and the remedy must precede the names", line.indexOf("rebuild") < line.indexOf("C1 —"))
  }

  @Test
  fun `the line never promises that everything ELSE in the file reloads`() {
    // The notice may not promise that everything else in the file reloads, because two cases make that
    // false:
    //  - `EXCLUDED_FILE_FACADE` refuses the carrier of every top-level function in the
    //    file, so there may be nothing else that reloads at all;
    //  - the emit filter also refuses nested/local classes, interfaces and enums with no
    //    record, by design (`SkipReasonCode.reportedToUser`), and those are often co-located
    //    with a reported refusal.
    val facade = notice(
      layout(
        rows = listOf(
          "demo.ui.ScreenKt\tEXCLUDED_FILE_FACADE\t-\t" +
            "your build excludes this file, so its top-level functions (and @Composable) do not reload",
        ),
        dirName = "facade",
      ),
    )!!
    assertFalse(
      "the head must not claim the rest of the file reloads: $facade",
      facade.contains("everything else"),
    )
    assertTrue(
      "it must still reassure about what IS hot-reloadable: $facade",
      facade.contains("any hot-reloadable code in the same file is unaffected"),
    )
    // The reassurance is unconditional wording, so the ordinary single-class case keeps it.
    assertTrue(notice(layout())!!.contains("any hot-reloadable code in the same file is unaffected"))
  }

  @Test
  fun `the line renders AMBER — never a false red, never a misleading green`() {
    // `classifyLogColor` reads message text only. A word like `failed` or `error` in this
    // sentence would paint a healthy-but-partial reload as a hard failure.
    val line = notice(layout())!!
    assertEquals(LogColor.WARN, classifyLogColor(line))
    assertEquals(LogColor.WARN, classifyLogColor(notice(layout(rows = (1..7).map { "demo.C$it\tINVALID_IR\t-\twhy $it" }, dirName = "many"))!!))
  }

  @Test
  fun `THE FALSE RED — a user class named Error, or a supertype in a package called error, stays AMBER`() {
    // Half this sentence is the user's text. `classifyLogColor`'s `\b(failed|error)\b` matches
    // `com.foo.error.BaseVm` (dots are word boundaries) and a class simply named `Error`, so
    // without the notice's own marker an informational line renders as a hard failure.
    val pkg = notice(
      layout(rows = listOf("demo.Vm\tVIEW_RECEIVER_SUBTYPE\tcom.foo.error.BaseVm\tit extends com.foo.error.BaseVm, a type this module does not compile"), dirName = "pkg"),
    )!!
    assertTrue("the trigger must really be present, or this test proves nothing", pkg.lowercase().contains(".error."))
    assertEquals(LogColor.WARN, classifyLogColor(pkg))

    val named = notice(layout(rows = listOf("demo.Error\tINVALID_IR\t-\tthe copy failed validation"), dirName = "named"))!!
    assertTrue(named.contains("Error —"))
    assertEquals(LogColor.WARN, classifyLogColor(named))

    // …and the marker is not a blanket amnesty: an ordinary failure line is still RED.
    assertEquals(LogColor.ERROR, classifyLogColor("hot reload failed: boom"))
  }

  @Test
  fun `THE AMNESTY IS EXACT — no OTHER message the plugin emits carries either marker token`() {
    // `contains(NOTICE_MARK)` on a line this very function built is a tautology, so the property
    // worth testing is the one that can actually break: `classifyLogColor` force-ambers any
    // message carrying both tokens, and `selectGradleLinesForToolWindow` relays every Gradle line
    // containing "HotSwan" into the same log. If a future message picks up both tokens, a real
    // failure goes quietly amber. Scanned over source text, like HotReloadMarkerContractTest does.
    val src = File("src/main/kotlin/com/skydoves/compose/hotswan")
    assertTrue("run from the :plugin module dir", src.isDirectory)
    val offenders = src.walkTopDown().filter { it.isFile && it.extension == "kt" }
      .filterNot { it.name == "SkipManifestReader.kt" }
      .filter { f ->
        val text = f.readText()
        text.contains(SkipManifestReader.NOTICE_MARK) && text.contains(SkipManifestReader.NOTICE_MARK_2)
      }
      .map { it.name }.toList()
    assertEquals(emptyList<String>(), offenders)
    assertTrue(
      "the markers must survive an em-dash mangling, so neither may contain one",
      !SkipManifestReader.NOTICE_MARK.contains('—') && !SkipManifestReader.NOTICE_MARK_2.contains('—'),
    )
  }

  @Test
  fun `a manifest whose last row was cut mid-write is rejected, not quoted half-way`() {
    // `writeText` truncates then writes; a cut inside the last row's last column leaves
    // `rows.size == declared` and four columns, so `count:` alone accepts it and the user is
    // shown a `why` chopped mid-word.
    val path = layout()
    val f = File(File(File(path).parentFile.parentFile, "build/${SkipManifestReader.RELATIVE_DIR}"), SkipManifestReader.fileNameFor(path))
    val full = f.readText()
    f.writeText(full.dropLast(20))
    assertNull("a truncated tail must not read as a complete manifest", SkipManifestReader.refusalsFor(path, source))
    f.writeText(full)
    assertNotNull("control: the intact file still parses", SkipManifestReader.refusalsFor(path, source))
  }

  @Test
  fun `a manifest with MORE rows than it declares proves nothing either`() {
    assertNull(SkipManifestReader.refusalsFor(layout(rows = listOf(vmRow, "demo.B\tC\t-\tw"), declaredCount = 1), source))
  }

  @Test
  fun `a changed file whose read THROWS is skipped, never reported on a guess`() {
    val path = layout()
    assertNull(SkipManifestReader.refusalNoticeFor(listOf(path)) { error("VFS exploded") })
    assertNotNull("control: the same file reports when it CAN be read", notice(path))
  }

  @Test
  fun `a method-keyed refusal keeps its owner — a bare accessor name cannot be located`() {
    // `INVALID_SIBLING_NAME` keys the record `<dottedOwner>.<get-x>`.
    val line = notice(
      layout(rows = listOf("a.b.PlayerExtKt.<get-mediaItems>\tINVALID_SIBLING_NAME\t-\tit is a property accessor whose copy would need a JVM-invalid class name"), dirName = "method"),
    )!!
    assertTrue("must keep the owner: $line", line.contains("PlayerExtKt.<get-mediaItems>"))
    assertTrue("must not call a method a class: $line", line.startsWith("1 declaration"))
    // …while an ordinary class still loses its package.
    assertTrue(notice(layout(dirName = "plain"))!!.contains("HomeViewModel — "))
  }

  @Test
  fun `two DISTINCT refusals sharing one name are both kept — KMP expect-actual`() {
    val a = layout(rows = listOf("demo.Vm\tVIEW_RECEIVER_SUBTYPE\tandroidx.lifecycle.ViewModel\tandroid reason"), dirName = "actualA")
    val b = layout(rows = listOf("demo.Vm\tINVALID_IR\t-\tdesktop reason"), dirName = "actualB")
    val line = notice(a, b)!!
    assertTrue("must not collapse two distinct refusals: $line", line.startsWith("2 declarations"))
    assertTrue(line.contains("android reason"))
    assertTrue(line.contains("desktop reason"))
    // …but the same row arriving twice is still named once.
    assertTrue(notice(a, a)!!.startsWith("1 declaration"))
  }

  @Test
  fun `THE AMNESTY IS NOT INHERITED — one marker token alone never un-reddens a failure`() {
    // `classifyLogColor` sees every Gradle stdout line containing `HotSwan` verbatim, so a
    // one-token `contains` would silently downgrade any future line embedding it.
    assertEquals(
      LogColor.ERROR,
      classifyLogColor("hot reload failed: ${SkipManifestReader.NOTICE_MARK} a class during the push"),
    )
    assertEquals(
      LogColor.ERROR,
      classifyLogColor("hot reload failed: the class is ${SkipManifestReader.NOTICE_MARK_2} after this error"),
    )
  }

  // ── everything that must stay silent ─────────────────────────────────────

  @Test
  fun `a manifest for DIFFERENT source text proves nothing`() {
    assertNull(SkipManifestReader.refusalsFor(layout(hashOf = "$source// x\n"), source))
  }

  @Test
  fun `no manifest directory at all proves nothing`() {
    assertNull(SkipManifestReader.refusalsFor(layout(writeManifest = false), source))
  }

  @Test
  fun `a file with no owning module build script proves nothing`() {
    val loose = File(tmp.newFolder("loose"), "Foo.kt").apply { writeText(source) }
    assertNull(SkipManifestReader.refusalsFor(loose.absolutePath, source))
  }

  @Test
  fun `a truncated manifest — fewer rows than it declares — proves nothing`() {
    assertNull(SkipManifestReader.refusalsFor(layout(declaredCount = 3), source))
  }

  @Test
  fun `a row with the wrong column count rejects the WHOLE manifest`() {
    // A half-understood row is a half-true sentence; guessing at it is how a diagnostic
    // starts naming the wrong class.
    assertNull(SkipManifestReader.refusalsFor(layout(rows = listOf("demo.A\tCODE")), source))
    assertNull(SkipManifestReader.refusalsFor(layout(rows = listOf(vmRow, "demo.A\tCODE"), dirName = "m2"), source))
  }

  @Test
  fun `a manifest from a future schema proves nothing`() {
    assertNull(SkipManifestReader.refusalsFor(layout(version = SkipManifestReader.SCHEMA_VERSION + 1), source))
  }

  @Test
  fun `a file that is not a manifest at all proves nothing`() {
    assertNull(SkipManifestReader.refusalsFor(layout(header = "# something else"), source))
  }

  @Test
  fun `two manifests claiming the same file prove nothing`() {
    val mod = tmp.newFolder("dup")
    File(mod, "build.gradle.kts").writeText("")
    val kt = File(mod, "HomeViewModel.kt").apply { writeText(source) }
    val dir = File(mod, "build/${SkipManifestReader.RELATIVE_DIR}").apply { mkdirs() }
    val body = { p: String ->
      "${SkipManifestReader.HEADER}\nversion: 1\nsource: $p\n" +
        "sourceHash: ${SkipManifestReader.sourceHash(source)}\ncount: 1\n$vmRow\n"
    }
    // Two genuinely different spellings that both claim this file: `claimsSamePath` accepts a
    // suffix match, so the trailing-segment form claims it too. Neither is the direct-hit name, so
    // the scan finds both and must refuse to pick.
    File(dir, "HomeViewModel.kt-aaaaaaaaaaaa.refused").writeText(body("dup/HomeViewModel.kt"))
    File(dir, "HomeViewModel.kt-bbbbbbbbbbbb.refused").writeText(body(kt.absolutePath))
    assertNull(SkipManifestReader.refusalsFor(kt.absolutePath, source))
  }

  @Test
  fun `a manifest claiming a DIFFERENT file is never used for this one`() {
    val mod = tmp.newFolder("other")
    File(mod, "build.gradle.kts").writeText("")
    val kt = File(mod, "HomeViewModel.kt").apply { writeText(source) }
    val dir = File(mod, "build/${SkipManifestReader.RELATIVE_DIR}").apply { mkdirs() }
    File(dir, SkipManifestReader.fileNameFor(kt.absolutePath)).writeText(
      "${SkipManifestReader.HEADER}\nversion: 1\nsource: /elsewhere/Nope.kt\n" +
        "sourceHash: ${SkipManifestReader.sourceHash(source)}\ncount: 1\n$vmRow\n",
    )
    assertNull(SkipManifestReader.refusalsFor(kt.absolutePath, source))
  }

  @Test
  fun `an unreadable changed file is skipped, never reported on a guess`() {
    assertNull(SkipManifestReader.refusalNoticeFor(listOf(layout())) { null })
  }

  // ── the wire contract with :interpreter-compiler ─────────────────────────

  @Test
  fun `the reader parses byte-for-byte what the compiler renders`() {
    // Golden: this string is the same shape asserted in :interpreter-compiler
    // `SkipManifestTest.a manifest states its schema…`. The two modules share no code, so
    // this pair of goldens is the wire contract; edit one side and exactly one test goes red.
    val mod = tmp.newFolder("golden")
    File(mod, "build.gradle.kts").writeText("")
    val kt = File(mod, "Foo.kt").apply { writeText(source) }
    val dir = File(mod, "build/${SkipManifestReader.RELATIVE_DIR}").apply { mkdirs() }
    File(dir, SkipManifestReader.fileNameFor(kt.absolutePath)).writeText(
      "# HotSwan v2 refused class manifest\n" +
        "version: 1\n" +
        "source: ${kt.absolutePath}\n" +
        "sourceHash: ${SkipManifestReader.sourceHash(source)}\n" +
        "count: 2\n" +
        "demo.Alpha\tVIEW_RECEIVER_SUBTYPE\tfw.Base\twhy a\n" +
        "demo.Zeta\tINVALID_IR\t-\twhy z\n",
    )
    val refusals = SkipManifestReader.refusalsFor(kt.absolutePath, source)!!
    assertEquals(listOf("demo.Alpha", "demo.Zeta"), refusals.map { it.fqName })
    assertEquals("Alpha — why a", refusals[0].describe())
  }

  @Test
  fun `the reader's constants and hash agree with the producer's, which live in another artifact`() {
    assertEquals("generated/hotswan-v2/refused-classes", SkipManifestReader.RELATIVE_DIR)
    assertEquals(".refused", SkipManifestReader.FILE_SUFFIX)
    assertEquals("# HotSwan v2 refused class manifest", SkipManifestReader.HEADER)
    // SHA-256("/m/src/Foo.kt")[0..11], pinned so a change to the naming rule on either side
    // cannot pass unnoticed while the two artifacts stop finding each other's files.
    assertEquals("Foo.kt-7bf74c5fc2af", SkipManifestReader.fileNameFor("/m/src/Foo.kt").removeSuffix(".refused"))
    val lf = "class A\n"
    assertEquals(SkipManifestReader.sourceHash(lf), SkipManifestReader.sourceHash("${Char(0xFEFF)}class A\r\n"))
    assertEquals(
      // The same normalization the literal-key reader uses; the two must not drift.
      LiteralKeyManifestReader.sourceHash(lf),
      SkipManifestReader.sourceHash(lf),
    )
  }
}
