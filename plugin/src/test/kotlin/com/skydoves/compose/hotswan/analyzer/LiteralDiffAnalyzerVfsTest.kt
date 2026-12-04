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

import com.intellij.testFramework.fixtures.BasePlatformTestCase

/**
 * **The entry point the IDE actually calls, and the reason it reports.**
 *
 * Everything else in this package tests `analyzeFileDiff` and `analyzeResourceXmlDiff` directly. Neither
 * is what the IDE calls: `analyze(changedFiles, project)` is, and it owns four decline codes of its own
 * plus the branch that forwards the other eleven.
 *
 * That forwarding branch must forward the reason the analyzer computed. Returning `"baseline-seeded"`
 * for every non-literal save would leave the decline histogram one bucket wide and invert the
 * distinction `baseline-seeded` exists to draw (*a cold start is not a refusal*) into *every refusal is
 * a cold start*.
 *
 * [LiteralDiffAnalyzer] keeps its baselines in singleton maps with no reset, so each test here uses a
 * unique file name. Sharing one would make the tests order-dependent, which is its own silent failure.
 */
class LiteralDiffAnalyzerVfsTest : BasePlatformTestCase() {

  /** Files live on the real disk under the module's own build dir, never /tmp, and are deleted after. */
  private lateinit var work: java.io.File

  override fun setUp() {
    super.setUp()
    work = java.io.File("build/tmp/vfs-analyzer-test").apply { mkdirs() }
  }

  override fun tearDown() {
    try { work.deleteRecursively() } finally { super.tearDown() }
  }

  /**
   * A real file, not `myFixture.addFileToProject`. The light fixture writes into an in-memory
   * `TempFileSystem`, and [LiteralDiffAnalyzer.analyze] resolves through `LocalFileSystem`, so a fixture
   * file is invisible to it and every call returns `file-not-in-vfs`, which is a real code, pinned
   * separately below, and would make every assertion here vacuous.
   */
  private fun seedThenEdit(name: String, original: String, edited: String): Pair<String?, String?> {
    val file = java.io.File(work, name).apply { parentFile.mkdirs(); writeText(original) }
    val path = file.absolutePath
    com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath(path)
      ?: error("the test's own file is not in the VFS: $path")
    val first = LiteralDiffAnalyzer.analyze(listOf(path), project).declineReason
    file.writeText(edited)
    com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath(path)
      ?.refresh(false, false)
    val second = LiteralDiffAnalyzer.analyze(listOf(path), project).declineReason
    return first to second
  }

  fun `test a path no filesystem has declines as file-not-in-vfs`() {
    val r = LiteralDiffAnalyzer.analyze(listOf("/no/such/path/Absent.kt"), project)
    assertFalse(r.isLiteralOnly)
    assertEquals("file-not-in-vfs", r.declineReason)
  }

  fun `test a cold start reports baseline-seeded, and a later structural edit does NOT`() {
    val (first, second) = seedThenEdit(
      "VfsA.kt",
      "@Composable\nfun Screen() {\n    Text(\"A\")\n}\n",
      "@Composable\nfun Screen() {\n    Label(\"A\")\n}\n",
    )
    assertEquals("the first sighting of a file is a cold start and must say so", "baseline-seeded", first)
    assertFalse(
      "a structural edit reported itself as a cold start — the histogram can only have one bucket. " +
        "Got: $second",
      second == "baseline-seeded",
    )
    assertEquals(
      // `Text("A")` -> `Label("A")` is one non-literal token changed at equal token count, which has its
      // own precise decline code. The assertion tests that the entry point forwards the analyzer's own
      // reason rather than replacing it with a generic one.
      "the reason must be the one the refusing analyzer computed, forwarded unchanged",
      "non-literal-token-changed",
      second,
    )
  }

  fun `test a resource-XML refusal keeps its own code through the entry point`() {
    val (first, second) = seedThenEdit(
      "res/values/vfs_dims.xml",
      "<resources>\n<dimen name=\"a\">1dp</dimen>\n</resources>\n",
      "<resources>\n<dimen name=\"a\">wide</dimen>\n</resources>\n",
    )
    assertEquals("baseline-seeded", first)
    assertEquals(
      "the XML analyzer's code must survive the forwarding branch, not be overwritten. Got: $second",
      "dimen-unparseable",
      second,
    )
  }

  /**
   * One module under [work] holding `src/<name>` with [text], and the manifest its compile would write, naming
   * [key]. Returns the source file.
   */
  private fun compiledModule(module: String, name: String, text: String, key: String): java.io.File {
    val dir = java.io.File(work, module).apply { mkdirs() }
    java.io.File(dir, "build.gradle.kts").writeText("")
    val source = java.io.File(dir, "src/$name").apply { parentFile.mkdirs(); writeText(text) }
    val manifests = java.io.File(dir, "build/${LiteralKeyManifestReader.RELATIVE_DIR}").apply { mkdirs() }
    java.io.File(manifests, LiteralKeyManifestReader.fileNameFor(source.absolutePath)).writeText(
      "${LiteralKeyManifestReader.HEADER}\nversion: ${LiteralKeyManifestReader.SCHEMA_VERSION}\n" +
        "source: ${source.absolutePath}\nsourceHash: ${LiteralKeyManifestReader.sourceHash(text)}\n" +
        "count: 1\n$key\n",
    )
    com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath(source.absolutePath)
    return source
  }

  private fun editAndAnalyze(file: java.io.File, edited: String): LiteralDiffAnalyzer.AnalysisResult {
    file.writeText(edited)
    com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath(file.absolutePath)
      ?.refresh(false, false)
    return LiteralDiffAnalyzer.analyze(listOf(file.absolutePath), project)
  }

  fun `test a literal key another copy of the file also stamped takes the structural reload`() {
    // Two copies of one file in two modules put their literals at the same offsets, and a key is
    // `<basename>:<offset>`: a patch for one would land in both.
    val original = "@Composable\nfun Screen() {\n    Text(\"A\")\n}\n"
    val edited = original.replace("\"A\"", "\"B\"")
    val key = LiteralDiffAnalyzer.analyzeFileDiff("/x/VfsDup.kt", original, edited).changes.single().key
    val mine = compiledModule("dupA", "VfsDup.kt", original, key)
    val copy = compiledModule("dupB", "VfsDup.kt", original, key)
    LiteralDiffAnalyzer.seedBaselinesFromCompiledSources(work.absolutePath)
    val r = editAndAnalyze(mine, edited)
    assertFalse("a shared key must not take the literal path: $r", r.isLiteralOnly)
    assertEquals("ambiguous-literal-key", r.declineReason)
    assertTrue("the detail names the other file: ${r.declineDetail}", r.declineDetail!!.contains(copy.absolutePath))
  }

  fun `test the same edit with a copy that stamped other keys stays on the literal path`() {
    // The control for the test above: the only difference is the copy's key.
    val original = "@Composable\nfun Screen() {\n    Text(\"A\")\n}\n"
    val edited = original.replace("\"A\"", "\"B\"")
    val key = LiteralDiffAnalyzer.analyzeFileDiff("/x/VfsSolo.kt", original, edited).changes.single().key
    val mine = compiledModule("soloA", "VfsSolo.kt", original, key)
    compiledModule("soloB", "VfsSolo.kt", original, "VfsSolo.kt:1")
    LiteralDiffAnalyzer.seedBaselinesFromCompiledSources(work.absolutePath)
    val r = editAndAnalyze(mine, edited)
    assertTrue("a key only this file stamped keeps the fast path: $r", r.isLiteralOnly)
    assertEquals(listOf(key), r.changes.map { it.key })
  }

  /**
   * A module compiled from [compiled], whose literal keys are those an edit of each literal would name, with
   * [onDisk] written over it afterwards, as a literal patch leaves it. [store] gets the record that patch wrote.
   */
  private fun literalEditedModule(
    module: String,
    name: String,
    compiled: String,
    onDisk: String,
    store: LiteralBaselineStore?,
  ): java.io.File {
    val keys = listOf("2.dp" to "4.dp", "3.dp" to "6.dp").map { (from, to) ->
      LiteralDiffAnalyzer.analyzeFileDiff("/x/$name", compiled, compiled.replace(from, to)).changes.single().key
    }
    val dir = java.io.File(work, module).apply { mkdirs() }
    java.io.File(dir, "build.gradle.kts").writeText("")
    val source = java.io.File(dir, "src/$name").apply { parentFile.mkdirs(); writeText(onDisk) }
    val manifests = java.io.File(dir, "build/${LiteralKeyManifestReader.RELATIVE_DIR}").apply { mkdirs() }
    java.io.File(manifests, LiteralKeyManifestReader.fileNameFor(source.absolutePath)).writeText(
      "${LiteralKeyManifestReader.HEADER}\nversion: ${LiteralKeyManifestReader.SCHEMA_VERSION}\n" +
        "source: ${source.absolutePath}\nsourceHash: ${LiteralKeyManifestReader.sourceHash(compiled)}\n" +
        "count: ${keys.size}\n${keys.joinToString("\n")}\n",
    )
    store?.write(source.absolutePath, compiled, onDisk)
    com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath(source.absolutePath)
    return source
  }

  fun `test a file literal-edited last session takes the literal path on its first save, restating it`() {
    val compiled = "@Composable\nfun Screen() {\n    Box(2.dp)\n    Box(3.dp)\n}\n"
    val pushed = compiled.replace("2.dp", "5.dp")
    val store = LiteralBaselineStore(java.io.File(work, "store-on"))
    val src = literalEditedModule("restateOn", "VfsRestateOn.kt", compiled, pushed, store)
    LiteralDiffAnalyzer.primeBaselines(work.absolutePath, store)

    val r = editAndAnalyze(src, pushed.replace("3.dp", "7.dp"))
    assertTrue("the first save after a restart must not pay the structural reload: $r", r.isLiteralOnly)
    assertEquals(
      "both literals, so a relaunched app that lost the earlier patch gets it back",
      listOf("VfsRestateOn.kt:${compiled.indexOf("2.dp")}" to "5", "VfsRestateOn.kt:${compiled.indexOf("3.dp")}" to "7"),
      r.changes.map { it.key to it.newValue },
    )

    LiteralDiffAnalyzer.literalPatchApplied(listOf(src.absolutePath), store)
    val saved = (store.read(src.absolutePath) as LiteralBaselineStore.Read.Found).record
    assertEquals("the next session seeds from this push", pushed.replace("3.dp", "7.dp"), saved.pushedText)
    assertEquals(compiled, saved.compileText)
    val second = editAndAnalyze(src, pushed.replace("3.dp", "8.dp"))
    assertEquals(
      "once pushed, the next save sends only its own edit",
      listOf("VfsRestateOn.kt:${compiled.indexOf("3.dp")}" to "8"),
      second.changes.map { it.key to it.newValue },
    )
  }

  fun `test the same session without the store declines baseline-seeded, as before`() {
    val compiled = "@Composable\nfun Screen() {\n    Box(2.dp)\n    Box(3.dp)\n}\n"
    val pushed = compiled.replace("2.dp", "5.dp")
    val src = literalEditedModule("restateOff", "VfsRestateOff.kt", compiled, pushed, LiteralBaselineStore(java.io.File(work, "store-off")))
    LiteralDiffAnalyzer.primeBaselines(work.absolutePath, null)

    val r = editAndAnalyze(src, pushed.replace("3.dp", "7.dp"))
    assertFalse(r.isLiteralOnly)
    assertEquals("baseline-seeded", r.declineReason)
  }

  /** A file seen once, as a cold start does: both baselines are [text]. */
  private fun seeded(name: String, text: String): java.io.File {
    val file = java.io.File(work, name).apply { parentFile.mkdirs(); writeText(text) }
    com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath(file.absolutePath)
      ?: error("the test's own file is not in the VFS: ${file.absolutePath}")
    assertEquals("baseline-seeded", LiteralDiffAnalyzer.analyze(listOf(file.absolutePath), project).declineReason)
    return file
  }

  fun `test after a compile that failed, a literal edit inside code the app never ran is structural`() {
    val compiled = "@Composable\nfun Screen() {\n    Text(\"A\")\n}\n"
    val src = seeded("VfsD3Failed.kt", compiled)
    val broken = compiled.replace("    Text(\"A\")\n", "    Text(\"A\")\n    Text(\"x\")\n")
    assertFalse("adding a call is structural", editAndAnalyze(src, broken).isLiteralOnly)
    LiteralDiffAnalyzer.structuralReloadFailed(listOf(src.absolutePath))
    assertEquals("the app still runs its last compile", compiled, LiteralDiffAnalyzer.compileBaselineTextFor(src.absolutePath))
    // Keyed against the text that never compiled, "x" -> "y" would read as a literal patch for a call the app does not have.
    val r = editAndAnalyze(src, broken.replace("\"x\"", "\"y\""))
    assertFalse("the new call is still structural over what the app runs: $r", r.isLiteralOnly)
  }

  fun `test a reload that lands keeps the text it compiled, not a save made while it ran`() {
    val compiled = "@Composable\nfun Screen() {\n    Text(\"A\")\n}\n"
    val src = seeded("VfsD3Landed.kt", compiled)
    val handed = compiled.replace("Text(", "Label(")
    assertFalse(editAndAnalyze(src, handed).isLiteralOnly)
    src.writeText(handed.replace("\"A\"", "\"B\"")) // the next save, not yet analyzed
    LiteralDiffAnalyzer.structuralReloadLanded(listOf(src.absolutePath)) { error("an analyzed save is never read again") }
    assertEquals(handed, LiteralDiffAnalyzer.compileBaselineTextFor(src.absolutePath))
    assertEquals(handed, LiteralDiffAnalyzer.baselineTextFor(src.absolutePath))
  }

  fun `test a save the analyzer did not see lands with the disk, never another save's text`() {
    val compiled = "@Composable\nfun Screen() {\n    Text(\"A\")\n}\n"
    val src = seeded("VfsD3Unseen.kt", compiled)
    assertFalse(editAndAnalyze(src, compiled.replace("Text(", "Label(")).isLiteralOnly)
    LiteralDiffAnalyzer.beginSave(listOf(src.absolutePath)) // the next save, with the literal gate closed
    LiteralDiffAnalyzer.structuralReloadLanded(listOf(src.absolutePath)) { "DISK" }
    assertEquals("DISK", LiteralDiffAnalyzer.compileBaselineTextFor(src.absolutePath))
    assertEquals("DISK", LiteralDiffAnalyzer.baselineTextFor(src.absolutePath))
  }

  fun `test last session's patches are restated until a structural reload of the file lands`() {
    val compiled = "@Composable\nfun Screen() {\n    Box(2.dp)\n    Box(3.dp)\n}\n"
    val pushed = compiled.replace("2.dp", "5.dp")
    val store = LiteralBaselineStore(java.io.File(work, "store-d3"))
    val src = literalEditedModule("restateD3", "VfsRestateD3.kt", compiled, pushed, store)
    LiteralDiffAnalyzer.primeBaselines(work.absolutePath, store)

    assertFalse(editAndAnalyze(src, pushed.replace("    Box(3.dp)\n", "    Box(3.dp)\n    Box(4.dp)\n")).isLiteralOnly)
    LiteralDiffAnalyzer.structuralReloadFailed(listOf(src.absolutePath))
    assertTrue("the app may still hold last session's patch", LiteralDiffAnalyzer.restatePendingFor(src.absolutePath))
    val r = editAndAnalyze(src, pushed.replace("3.dp", "7.dp"))
    assertEquals(
      "the literal save after the failed compile still restates the earlier patch",
      listOf("VfsRestateD3.kt:${compiled.indexOf("2.dp")}" to "5", "VfsRestateD3.kt:${compiled.indexOf("3.dp")}" to "7"),
      r.changes.map { it.key to it.newValue },
    )

    assertFalse(editAndAnalyze(src, compiled.replace("Box(3.dp)", "Row(3.dp)")).isLiteralOnly)
    assertTrue("a structural save that has not landed owes it still", LiteralDiffAnalyzer.restatePendingFor(src.absolutePath))
    LiteralDiffAnalyzer.structuralReloadLanded(listOf(src.absolutePath)) { error("an analyzed save is never read again") }
    assertFalse("the compile now matches the disk", LiteralDiffAnalyzer.restatePendingFor(src.absolutePath))
  }

  fun `test a delivered compile of a literal-edited file moves its compile baseline, and the next literal keys into it`() {
    // A literal patch moved the file (8 -> 40, one character wider), then a reload of another file delivered
    // this file's compiled bodies from the patched text. The next literal edit must be keyed into that text.
    val compiled = "@Composable\nfun Screen() {\n    Box(8.dp)\n    Row(2.dp)\n}\n"
    val src = seeded("VfsD3Delivered.kt", compiled)
    val wider = compiled.replace("Box(8.dp)", "Box(40.dp)")
    assertTrue(editAndAnalyze(src, wider).isLiteralOnly)
    LiteralDiffAnalyzer.literalPatchApplied(listOf(src.absolutePath), null)
    LiteralDiffAnalyzer.compileDelivered(mapOf(src.absolutePath to LiteralKeyManifestReader.sourceHash(wider)))
    assertEquals(wider, LiteralDiffAnalyzer.compileBaselineTextFor(src.absolutePath))
    val r = editAndAnalyze(src, wider.replace("Row(2.dp)", "Row(24.dp)"))
    assertEquals(
      "keyed into the delivered text, one past the old compile's offset",
      listOf("VfsD3Delivered.kt:${wider.indexOf("2.dp")}" to "24"),
      r.changes.map { it.key to it.newValue },
    )
  }

  fun `test a delivered compile the analyzer cannot vouch for holds the file's literal edits until a structural reload lands`() {
    val compiled = "@Composable\nfun Screen() {\n    Box(8.dp)\n}\n"
    val src = seeded("VfsD3Unvouched.kt", compiled)
    LiteralDiffAnalyzer.compileDelivered(mapOf(src.absolutePath to "0".repeat(64)))
    assertEquals("compile-moved", editAndAnalyze(src, compiled.replace("8.dp", "9.dp")).declineReason)
    LiteralDiffAnalyzer.structuralReloadLanded(listOf(src.absolutePath)) { error("an analyzed save is never read again") }
    assertTrue(editAndAnalyze(src, compiled.replace("8.dp", "10.dp")).isLiteralOnly)
    // A claim with no hash is unvouched too.
    LiteralDiffAnalyzer.compileDelivered(mapOf(src.absolutePath to null))
    assertTrue(LiteralDiffAnalyzer.compileUnknownFor(src.absolutePath))
  }

  fun `test a delta that names no file holds every file the literal path moved, and only those`() {
    val movedText = "@Composable\nfun A() {\n    Box(8.dp)\n}\n"
    val moved = seeded("VfsD3MovedA.kt", movedText)
    val still = seeded("VfsD3StillB.kt", "@Composable\nfun B() {\n    Box(8.dp)\n}\n")
    assertTrue(editAndAnalyze(moved, movedText.replace("8.dp", "9.dp")).isLiteralOnly)
    LiteralDiffAnalyzer.literalPatchApplied(listOf(moved.absolutePath), null)
    LiteralDiffAnalyzer.compileDelivered(emptyMap(), unnamed = true)
    assertTrue(LiteralDiffAnalyzer.compileUnknownFor(moved.absolutePath))
    assertFalse(LiteralDiffAnalyzer.compileUnknownFor(still.absolutePath))
  }

  fun `test the reload flow lands, fails and begins every save through the analyzer`() {
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    var flow: String? = null
    while (dir != null && flow == null) {
      flow = java.io.File(dir, "plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotSwanService.kt").takeIf { it.isFile }?.readText()
      dir = dir.parentFile
    }
    val code = requireNotNull(flow) { "HotSwanService.kt not found" }
    val failed = "LiteralDiffAnalyzer.structuralReloadFailed(changedFiles)"
    assertEquals("a cancelled, a thrown and a not-ok reload each put the diff baseline back", 3, code.split(failed).size - 1)
    assertTrue(code.contains("LiteralDiffAnalyzer.structuralReloadLanded(changedFiles)"))
    assertTrue(code.indexOf("LiteralDiffAnalyzer.beginSave(changedFiles)") in 0 until code.indexOf("val literalGateOpen ="))
  }
}
