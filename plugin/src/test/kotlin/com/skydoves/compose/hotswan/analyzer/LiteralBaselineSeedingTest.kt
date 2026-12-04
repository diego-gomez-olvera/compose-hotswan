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

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * **The session's first save.**
 *
 * `LiteralDiffAnalyzer` keeps its baselines in memory, so a cold IDE has nothing to diff the first
 * edit against: `analyze` caches the new text and returns `isLiteralOnly = false`, with no log line.
 * That is not a verdict about the edit, but it costs a full reload leg, many times slower than a warm
 * literal edit, on the save that forms the user's first impression of the session.
 *
 * The baselines are therefore filled before any edit, from the key manifests the compiler wrote.
 * These pin the rule that makes that safe: seed a file only while it still hashes to what its
 * manifest claims.
 */
class LiteralBaselineSeedingTest {

  @get:Rule val tmp = TemporaryFolder()

  @After fun tearDown() = LiteralDiffAnalyzer.clearBaseline()

  private fun module(): File = tmp.newFolder("mod").also { File(it, "build.gradle.kts").writeText("") }

  /** Write [text] as a source file plus the manifest a build of [text] would have produced. */
  private fun sourceWithManifest(mod: File, name: String, text: String, keyOffsets: List<Int>): File {
    val src = File(File(mod, "src").apply { mkdirs() }, name)
    src.writeText(text)
    val dir = File(mod, "build/${LiteralKeyManifestReader.RELATIVE_DIR}").apply { mkdirs() }
    File(dir, "$name-deadbeef${LiteralKeyManifestReader.FILE_SUFFIX}").writeText(
      buildString {
        appendLine(LiteralKeyManifestReader.HEADER)
        appendLine("version: ${LiteralKeyManifestReader.SCHEMA_VERSION}")
        appendLine("${LiteralKeyManifestReader.SOURCE_FIELD}: ${src.absolutePath}")
        appendLine("${LiteralKeyManifestReader.SOURCE_HASH_FIELD}: ${LiteralKeyManifestReader.sourceHash(text)}")
        appendLine("count: ${keyOffsets.size}")
        keyOffsets.forEach { appendLine("$name:$it") }
      },
    )
    return src
  }

  @Test fun `a file that still matches its manifest is seeded`() {
    val mod = module()
    val text = ComposableFixtures.wrap("""    Box(2.dp)""")
    val src = sourceWithManifest(mod, "Foo.kt", text, listOf(text.indexOf("2.dp")))

    assertEquals(1, LiteralDiffAnalyzer.seedBaselinesFromCompiledSources(tmp.root.path))
    assertEquals(text, LiteralDiffAnalyzer.baselineTextFor(src.absolutePath))
  }

  @Test fun `THE_POINT a seeded file's FIRST edit is literal instead of a full leg`() {
    val mod = module()
    val text = ComposableFixtures.wrap("""    Box(2.dp)""")
    val offset = text.indexOf("2.dp")
    val src = sourceWithManifest(mod, "Foo.kt", text, listOf(offset))
    LiteralDiffAnalyzer.seedBaselinesFromCompiledSources(tmp.root.path)

    // What `analyze` would now hold for this file, fed through the same two calls it makes. Without
    // seeding, `oldContent` is null here and the whole save falls through to Gradle.
    val old = LiteralDiffAnalyzer.baselineTextFor(src.absolutePath)
    assertTrue("nothing was seeded, so this asserts nothing", old != null)
    val new = old!!.replace("2.dp", "5.dp")
    val keys = LiteralDiffAnalyzer.knownKeysForBaseline(src.absolutePath, old, old)
    assertEquals(setOf("Foo.kt:$offset"), keys)

    val r = LiteralDiffAnalyzer.analyzeFileDiff(src.absolutePath, old, new, old, keys)
    assertTrue("the first save after a cold IDE must now ride the literal path", r.isLiteralOnly)
    assertEquals("Foo.kt:$offset", r.changes.single().key)
  }

  @Test fun `a file edited while the IDE was closed is NOT seeded`() {
    // The safety argument. Its manifest describes text the file no longer has, so the artifact on the
    // device was not built from these bytes: seeding them would make the next edit diff against a
    // baseline that never existed, and the offsets it derives would name wrappers that are not there.
    // Skipping costs one full leg, after which the analyzer is correct.
    val mod = module()
    val text = ComposableFixtures.wrap("""    Box(2.dp)""")
    val src = sourceWithManifest(mod, "Foo.kt", text, listOf(text.indexOf("2.dp")))
    src.writeText(text.replace("Box(2.dp)", "Box(7.dp)"))

    assertEquals(0, LiteralDiffAnalyzer.seedBaselinesFromCompiledSources(tmp.root.path))
    assertNull(LiteralDiffAnalyzer.baselineTextFor(src.absolutePath))
  }

  @Test fun `seeding never overwrites a baseline this session already holds`() {
    // A baseline in the map came from this session and is newer than any manifest on disk. Priming
    // runs in the background at WATCHING, so it can land after the first save has already been
    // analyzed; overwriting there would rewind the analyzer to a text the user has moved past.
    val mod = module()
    val text = ComposableFixtures.wrap("""    Box(2.dp)""")
    val src = sourceWithManifest(mod, "Foo.kt", text, listOf(text.indexOf("2.dp")))
    val live = text.replace("2.dp", "9.dp")
    LiteralDiffAnalyzer.updateBaseline(src.absolutePath, live)

    LiteralDiffAnalyzer.seedBaselinesFromCompiledSources(tmp.root.path)
    assertEquals(live, LiteralDiffAnalyzer.baselineTextFor(src.absolutePath))
  }

  @Test fun `a scope never seeds a file its shared manifest does not describe`() {
    // Seeding decides which text the app runs. A scope left behind while scoping was switched off can hold an older
    // compile of a text the file was reverted to, so only the shared manifest (the last compile that ran) seeds.
    val mod = module()
    val text = ComposableFixtures.wrap("""    Box(2.dp)""")
    val src = sourceWithManifest(mod, "Foo.kt", text.replace("2.dp", "7.dp"), listOf(text.indexOf("2.dp")))
    src.writeText(text)
    val scope = File(mod, "build/${LiteralKeyManifestReader.RELATIVE_DIR}/compileKotlinIosSimulatorArm64").apply { mkdirs() }
    File(scope, "Foo.kt-deadbeef${LiteralKeyManifestReader.FILE_SUFFIX}").writeText(
      buildString {
        appendLine(LiteralKeyManifestReader.HEADER)
        appendLine("version: ${LiteralKeyManifestReader.SCHEMA_VERSION}")
        appendLine("${LiteralKeyManifestReader.SOURCE_FIELD}: ${src.absolutePath}")
        appendLine("${LiteralKeyManifestReader.SOURCE_HASH_FIELD}: ${LiteralKeyManifestReader.sourceHash(text)}")
        appendLine("count: 1")
        appendLine("Foo.kt:${text.indexOf("2.dp")}")
      },
    )

    assertEquals(0, LiteralDiffAnalyzer.seedBaselinesFromCompiledSources(tmp.root.path))
    assertNull(LiteralDiffAnalyzer.baselineTextFor(src.absolutePath))
  }

  // ── a previous session's literal edits ─────────────────────────────────────────────────────────

  private val t0 = ComposableFixtures.wrap("    Box(2.dp)\n    Box(3.dp)")
  private val k1 = "Foo.kt:${t0.indexOf("2.dp")}"
  private val k2 = "Foo.kt:${t0.indexOf("3.dp")}"

  /** The module after a compile of [t0], then a literal patch the IDE pushed ([pushed], now on disk and in [store]). */
  private fun literalEditedLastSession(store: LiteralBaselineStore?, pushed: String): File {
    val src = sourceWithManifest(module(), "Foo.kt", t0, listOf(t0.indexOf("2.dp"), t0.indexOf("3.dp")))
    src.writeText(pushed)
    store?.write(src.absolutePath, t0, pushed)
    return src
  }

  private fun store() = LiteralBaselineStore(File(tmp.root, "store"))

  private fun keysOf(r: LiteralDiffAnalyzer.AnalysisResult) = r.changes.associate { it.key to it.newValue }

  @Test fun `THE_POINT a file literal-edited last session is seeded from its record`() {
    val pushed = t0.replace("2.dp", "5.dp")
    val store = store()
    val src = literalEditedLastSession(store, pushed)
    val report = LiteralDiffAnalyzer.primeBaselines(tmp.root.path, store)
    assertEquals(1, report.fromRecords)
    assertEquals(0, report.fromDisk)
    assertEquals("the diff baseline is what was pushed", pushed, LiteralDiffAnalyzer.baselineTextFor(src.absolutePath))
    assertEquals("keys come from the compiled text", t0, LiteralDiffAnalyzer.compileBaselineTextFor(src.absolutePath))
    assertTrue(LiteralDiffAnalyzer.restatePendingFor(src.absolutePath))
  }

  @Test fun `a file whose last push was a literal patch away from its compile is overlaid, and only that one`() {
    // What an instant push may also carry: the file's text differs from what the app was built with.
    val store = store()
    val src = literalEditedLastSession(store, t0.replace("2.dp", "5.dp"))
    val clean = sourceWithManifest(
      tmp.newFolder("mod2").also { File(it, "build.gradle.kts").writeText("") },
      "Bar.kt",
      t0,
      listOf(t0.indexOf("2.dp")),
    )
    LiteralDiffAnalyzer.primeBaselines(tmp.root.path, store)
    // Seeding keys every spelling of the path (a symlinked layout), so the set is compared by the file it names.
    assertEquals(setOf(src.canonicalPath), LiteralDiffAnalyzer.overlaidFiles().map { File(it).canonicalPath }.toSet())
    LiteralDiffAnalyzer.updateBaseline(src.absolutePath, t0.replace("2.dp", "5.dp"))
    assertFalse("a structural reload compiles the pushed text", src.absolutePath in LiteralDiffAnalyzer.overlaidFiles())
    assertEquals("a file seeded from its own compile is not overlaid", t0, LiteralDiffAnalyzer.baselineTextFor(clean.absolutePath))
  }

  // ── the patches this IDE still holds in the app when a structural reload lands ────────────────────────────────

  @Test fun `the keys this IDE's patches still hold are the literals its pushed text changed from the compile`() {
    val store = store()
    val src = literalEditedLastSession(store, t0.replace("2.dp", "5.dp"))
    LiteralDiffAnalyzer.primeBaselines(tmp.root.path, store)
    assertEquals(listOf(k1), LiteralDiffAnalyzer.patchedKeysBeforeSave(src.absolutePath))
  }

  @Test fun `a top-level property's patch is left, since an instant reload does not carry its getter`() {
    val text = "val Pad = 4\n" + ComposableFixtures.wrap("    Box(2.dp)")
    val pad = text.indexOf("4")
    val box = text.indexOf("2.dp")
    val src = sourceWithManifest(module(), "Foo.kt", text, listOf(pad, box))
    val pushed = text.replace("val Pad = 4", "val Pad = 7").replace("Box(2.dp)", "Box(5.dp)")
    val store = store()
    src.writeText(pushed)
    store.write(src.absolutePath, text, pushed)
    LiteralDiffAnalyzer.primeBaselines(tmp.root.path, store)
    assertEquals(listOf("Foo.kt:$box"), LiteralDiffAnalyzer.patchedKeysBeforeSave(src.absolutePath))
  }

  @Test fun `nothing outstanding is empty, and a file with no baselines is unknown`() {
    val src = sourceWithManifest(module(), "Foo.kt", t0, listOf(t0.indexOf("2.dp")))
    LiteralDiffAnalyzer.seedBaselinesFromCompiledSources(tmp.root.path)
    assertEquals(emptyList<String>(), LiteralDiffAnalyzer.patchedKeysBeforeSave(src.absolutePath))
    assertNull(LiteralDiffAnalyzer.patchedKeysBeforeSave(File(tmp.root, "Else.kt").absolutePath))
  }

  @Test fun `the kill switch's arm - without a store the same file is not seeded, as before`() {
    val src = literalEditedLastSession(store(), t0.replace("2.dp", "5.dp"))
    val report = LiteralDiffAnalyzer.primeBaselines(tmp.root.path, null)
    assertEquals(0, report.total)
    assertNull(LiteralDiffAnalyzer.baselineTextFor(src.absolutePath))
  }

  @Test fun `a record the module was rebuilt past is not used, and the disk rule applies`() {
    val pushed = t0.replace("2.dp", "5.dp")
    val store = store()
    val mod = module()
    // The last compile was of the pushed text itself (a later reload rebuilt the module), so the record's
    // compile text no longer names what the build ran.
    val src = sourceWithManifest(mod, "Foo.kt", pushed, listOf(pushed.indexOf("5.dp")))
    store.write(src.absolutePath, t0, pushed)
    val report = LiteralDiffAnalyzer.primeBaselines(tmp.root.path, store)
    assertEquals(1, report.staleRecords)
    assertEquals(1, report.fromDisk)
    assertEquals(pushed, LiteralDiffAnalyzer.compileBaselineTextFor(src.absolutePath))
    assertFalse(LiteralDiffAnalyzer.restatePendingFor(src.absolutePath))
  }

  @Test fun `an unreadable record is named and never seeds`() {
    val store = store()
    val src = literalEditedLastSession(store, t0.replace("2.dp", "5.dp"))
    val record = File(tmp.root, "store").listFiles()!!.single()
    record.writeText(record.readText().replace("5.dp", "6.dp"))
    val report = LiteralDiffAnalyzer.primeBaselines(tmp.root.path, store)
    assertEquals(0, report.total)
    assertEquals(1, report.unreadableRecords.size)
    assertNull(LiteralDiffAnalyzer.baselineTextFor(src.absolutePath))
  }

  @Test fun `a record wins over a disk that matches, because only the record knows what was pushed`() {
    // Reverted on disk while the IDE was closed: the disk hashes to the manifest again, but the app may still
    // show the pushed 5. Seeding from the disk would send only the next edit and leave that 5 on screen.
    val pushed = t0.replace("2.dp", "5.dp")
    val store = store()
    val src = literalEditedLastSession(store, pushed)
    src.writeText(t0)
    val report = LiteralDiffAnalyzer.primeBaselines(tmp.root.path, store)
    assertEquals(1, report.fromRecords)
    val old = LiteralDiffAnalyzer.baselineTextFor(src.absolutePath)!!
    val compile = LiteralDiffAnalyzer.compileBaselineTextFor(src.absolutePath)!!
    val edited = t0.replace("3.dp", "7.dp")
    val r = LiteralDiffAnalyzer.restated(
      LiteralDiffAnalyzer.analyzeFileDiff("Foo.kt", old, edited, compile),
      LiteralDiffAnalyzer.analyzeFileDiff("Foo.kt", compile, edited, compile),
    )
    assertEquals(mapOf(k1 to "2", k2 to "7"), keysOf(r))
  }

  @Test fun `after a relaunch the first save re-sends every literal the relaunch lost`() {
    val pushed = t0.replace("2.dp", "5.dp")
    val edited = pushed.replace("3.dp", "7.dp")
    val sinceLastPush = LiteralDiffAnalyzer.analyzeFileDiff("Foo.kt", pushed, edited, t0)
    val sinceCompile = LiteralDiffAnalyzer.analyzeFileDiff("Foo.kt", t0, edited, t0)
    assertEquals("the pushed-text diff alone misses k1", mapOf(k2 to "7"), keysOf(sinceLastPush))
    val r = LiteralDiffAnalyzer.restated(sinceLastPush, sinceCompile)
    assertTrue(r.isLiteralOnly)
    assertEquals(mapOf(k1 to "5", k2 to "7"), keysOf(r))
  }

  @Test fun `a literal reverted to its compiled value over a live patch is sent`() {
    val pushed = t0.replace("2.dp", "5.dp")
    val sinceLastPush = LiteralDiffAnalyzer.analyzeFileDiff("Foo.kt", pushed, t0, t0)
    val sinceCompile = LiteralDiffAnalyzer.analyzeFileDiff("Foo.kt", t0, t0, t0)
    assertFalse("the compile diff alone sees nothing", sinceCompile.isLiteralOnly)
    val r = LiteralDiffAnalyzer.restated(sinceLastPush, sinceCompile)
    assertEquals(mapOf(k1 to "2"), keysOf(r))
  }

  @Test fun `an edit that is not literal over the compiled text is structural whatever the pushed text says`() {
    // A stale record's pushed text can differ from the compile in structure; the device runs the compile.
    val pushed = t0.replace("Box(2.dp)", "Row(2.dp)")
    val edited = pushed.replace("Row(2.dp)", "Row(5.dp)")
    val sinceLastPush = LiteralDiffAnalyzer.analyzeFileDiff("Foo.kt", pushed, edited, t0)
    val r = LiteralDiffAnalyzer.restated(sinceLastPush, LiteralDiffAnalyzer.analyzeFileDiff("Foo.kt", t0, edited, t0))
    assertFalse(r.isLiteralOnly)
    assertEquals("non-literal-token-changed", r.declineReason)
    assertTrue(r.declineDetail!!.contains("compiled text"))
  }

  @Test fun `an applied patch saves the record the next session seeds from, and a return to the compile removes it`() {
    val pushed = t0.replace("2.dp", "5.dp")
    val store = store()
    val src = literalEditedLastSession(store, pushed)
    LiteralDiffAnalyzer.primeBaselines(tmp.root.path, store)
    // The fixture wrote a record already; what the next session reads must come from this push.
    store.delete(src.absolutePath)
    LiteralDiffAnalyzer.literalPatchApplied(listOf(src.absolutePath), store)
    assertFalse("the restate is owed once", LiteralDiffAnalyzer.restatePendingFor(src.absolutePath))
    val saved = (store.read(src.absolutePath) as LiteralBaselineStore.Read.Found).record
    assertEquals(t0, saved.compileText)
    assertEquals(pushed, saved.pushedText)

    LiteralDiffAnalyzer.updateBaseline(src.absolutePath, t0)
    LiteralDiffAnalyzer.literalPatchApplied(listOf(src.absolutePath), store)
    assertTrue(store.read(src.absolutePath) is LiteralBaselineStore.Read.Absent)
  }

  @Test fun `a project that was never built seeds nothing and does not fail`() {
    module()
    assertEquals(0, LiteralDiffAnalyzer.seedBaselinesFromCompiledSources(tmp.root.path))
    assertFalse(File(tmp.root, "mod/build").exists())
  }
}
