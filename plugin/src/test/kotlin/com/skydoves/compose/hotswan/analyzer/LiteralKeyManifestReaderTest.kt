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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * **Literal-key manifest consumer: every unprovable case must return `null` (fail open).**
 *
 * The failure direction is the whole point. Without a manifest the defect is a false success; a naive
 * gate would manufacture false failures, pushing a genuinely patchable literal into a full Gradle
 * build. So the tests below are mostly negative: each one takes a manifest that is *almost* usable and
 * asserts the reader refuses to draw a conclusion from it.
 */
class LiteralKeyManifestReaderTest {

  @get:Rule val tmp = TemporaryFolder()

  private val source = "@Composable\nfun A() { Text(\"hi\") }\n"

  /** Lays out `<root>/mod/{build.gradle.kts, src/Foo.kt, build/generated/.../Foo.kt-*.keys}`. */
  private fun layout(
    keys: List<String> = listOf("Foo.kt:12", "Foo.kt:20"),
    text: String = source,
    hashOf: String = source,
    header: String = LiteralKeyManifestReader.HEADER,
    version: Int = LiteralKeyManifestReader.SCHEMA_VERSION,
    declaredCount: Int? = null,
    recordedPath: String? = null,
    dirName: String = "mod",
  ): Pair<String, File> {
    val mod = tmp.newFolder(dirName)
    File(mod, "build.gradle.kts").writeText("plugins { id(\"x\") }")
    val src = File(mod, "src").apply { mkdirs() }
    val kt = File(src, "Foo.kt").apply { writeText(text) }
    val dir = File(mod, "build/${LiteralKeyManifestReader.RELATIVE_DIR}").apply { mkdirs() }
    val path = recordedPath ?: kt.absolutePath
    val body = buildString {
      append(header).append('\n')
      append("version: ").append(version).append('\n')
      append("source: ").append(path).append('\n')
      append("sourceHash: ").append(LiteralKeyManifestReader.sourceHash(hashOf)).append('\n')
      append("count: ").append(declaredCount ?: keys.size).append('\n')
      keys.forEach { append(it).append('\n') }
    }
    File(dir, LiteralKeyManifestReader.fileNameFor(path)).writeText(body)
    return kt.absolutePath to dir
  }

  // ── the one provable case ────────────────────────────────────────────────

  @Test
  fun `a manifest that describes THIS text yields its complete key set`() {
    val (path, _) = layout()
    assertEquals(setOf("Foo.kt:12", "Foo.kt:20"), LiteralKeyManifestReader.knownKeysFor(path, source))
  }

  @Test
  fun `a file the compiler wrapped NOTHING in is proven empty, not unknown`() {
    val (path, _) = layout(keys = emptyList())
    assertEquals(emptySet<String>(), LiteralKeyManifestReader.knownKeysFor(path, source))
  }

  // ── everything that must fail open ───────────────────────────────────────

  @Test
  fun `a manifest for DIFFERENT source text proves nothing`() {
    val (path, _) = layout(hashOf = "$source// edited after the build\n")
    assertNull(LiteralKeyManifestReader.knownKeysFor(path, source))
  }

  @Test
  fun `no manifest directory at all proves nothing`() {
    val mod = tmp.newFolder("nomanifest")
    File(mod, "build.gradle.kts").writeText("")
    val kt = File(mod, "Foo.kt").apply { writeText(source) }
    assertNull(LiteralKeyManifestReader.knownKeysFor(kt.absolutePath, source))
  }

  @Test
  fun `a file with no owning module build script proves nothing`() {
    val kt = File(tmp.newFolder("loose"), "Foo.kt").apply { writeText(source) }
    assertNull(LiteralKeyManifestReader.knownKeysFor(kt.absolutePath, source))
  }

  @Test
  fun `a truncated manifest — fewer keys than it declares — proves nothing`() {
    val (path, _) = layout(declaredCount = 5)
    assertNull(LiteralKeyManifestReader.knownKeysFor(path, source))
  }

  @Test
  fun `a manifest from a future schema proves nothing`() {
    val (path, _) = layout(version = LiteralKeyManifestReader.SCHEMA_VERSION + 1)
    assertNull(LiteralKeyManifestReader.knownKeysFor(path, source))
  }

  @Test
  fun `a file that is not a manifest at all proves nothing`() {
    val (path, _) = layout(header = "# something else entirely")
    assertNull(LiteralKeyManifestReader.knownKeysFor(path, source))
  }

  @Test
  fun `two manifests claiming the same file prove nothing`() {
    val (path, dir) = layout()
    // A second, differently-named file claiming the same source: we cannot tell which one
    // describes it, and picking the wrong one is exactly a false refusal.
    File(dir, "Foo.kt-ffffffffffff.keys").writeText(File(dir, LiteralKeyManifestReader.fileNameFor(path)).readText())
    File(dir, LiteralKeyManifestReader.fileNameFor(path)).delete()
    File(dir, "Foo.kt-eeeeeeeeeeee.keys").writeText(File(dir, "Foo.kt-ffffffffffff.keys").readText())
    assertNull(LiteralKeyManifestReader.knownKeysFor(path, source))
  }

  // ── the path-spelling fallback ───────────────────────────────────────────

  @Test
  fun `a manifest recorded under a differently spelled path is still found by its claim`() {
    // The producer hashed some other spelling of the path, so the direct hit misses and only
    // the scan can find it. Without this, a Windows VFS path would silently disable the gate.
    val mod = tmp.newFolder("spelled")
    File(mod, "build.gradle.kts").writeText("")
    val kt = File(mod, "Foo.kt").apply { writeText(source) }
    val dir = File(mod, "build/${LiteralKeyManifestReader.RELATIVE_DIR}").apply { mkdirs() }
    val odd = kt.absolutePath.replace('/', '\\')
    File(dir, "Foo.kt-abcabcabcabc.keys").writeText(
      "${LiteralKeyManifestReader.HEADER}\nversion: 1\nsource: $odd\n" +
        "sourceHash: ${LiteralKeyManifestReader.sourceHash(source)}\ncount: 1\nFoo.kt:7\n",
    )
    assertEquals(setOf("Foo.kt:7"), LiteralKeyManifestReader.knownKeysFor(kt.absolutePath, source))
  }

  @Test
  fun `a manifest claiming a DIFFERENT file is never used for this one`() {
    val mod = tmp.newFolder("otherfile")
    File(mod, "build.gradle.kts").writeText("")
    val kt = File(mod, "Foo.kt").apply { writeText(source) }
    val dir = File(mod, "build/${LiteralKeyManifestReader.RELATIVE_DIR}").apply { mkdirs() }
    File(dir, "Foo.kt-abcabcabcabc.keys").writeText(
      "${LiteralKeyManifestReader.HEADER}\nversion: 1\nsource: /elsewhere/deep/Foo.kt\n" +
        "sourceHash: ${LiteralKeyManifestReader.sourceHash(source)}\ncount: 1\nFoo.kt:7\n",
    )
    assertNull(LiteralKeyManifestReader.knownKeysFor(kt.absolutePath, source))
  }

  // ── the cross-module format contract ─────────────────────────────────────

  @Test
  fun `the reader parses byte-for-byte what the compiler renders`() {
    // Golden: this string is duplicated verbatim in
    // :interpreter-compiler `LiteralKeyManifestTest.a manifest states its schema…`.
    // The two modules share no code, so this pair of goldens is the wire contract; if one side
    // is edited without the other, exactly one of the two tests goes red.
    val mod = tmp.newFolder("golden")
    File(mod, "build.gradle.kts").writeText("")
    val kt = File(mod, "Foo.kt").apply { writeText(source) }
    val dir = File(mod, "build/${LiteralKeyManifestReader.RELATIVE_DIR}").apply { mkdirs() }
    val rendered = "# HotSwan v2 literal key manifest\n" +
      "version: 1\n" +
      "source: ${kt.absolutePath}\n" +
      "sourceHash: ${LiteralKeyManifestReader.sourceHash(source)}\n" +
      "count: 2\n" +
      "Foo.kt:3\n" +
      "Foo.kt:9\n"
    File(dir, LiteralKeyManifestReader.fileNameFor(kt.absolutePath)).writeText(rendered)
    assertEquals(setOf("Foo.kt:3", "Foo.kt:9"), LiteralKeyManifestReader.knownKeysFor(kt.absolutePath, source))
  }

  @Test
  fun `no Kotlin source in the repository holds a literal byte-order mark`() {
    // A formatting pass can erase an invisible U+FEFF inside the compiler's `removePrefix("…")` and its tests;
    // the compiler would then hash a BOM file with the mark and this reader without it, so the manifest would
    // never prove for such a file. The code spells it as the `\ufeff` escape and the tests as `Char(0xFEFF)`,
    // which nothing can erase; this keeps a literal one from coming back.
    var root: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    while (root != null && !java.io.File(root, "settings.gradle.kts").isFile) root = root.parentFile
    val repo = checkNotNull(root) { "repository root not found from ${System.getProperty("user.dir")}" }
    val scanned = mutableListOf<java.io.File>()
    val offenders = listOf("plugin/src", "interpreter-compiler/src", "interpreter-compiler-gradle/src", "protocol/src")
      .map { java.io.File(repo, it) }
      .filter { it.isDirectory }
      .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
      .onEach { scanned += it }
      .filter { it.readText().contains(Char(0xFEFF)) }
      .map { it.relativeTo(repo).path }
    assertTrue("scanned nothing: the guard would be blind", scanned.size > 100)
    assertEquals(emptyList<String>(), offenders)
  }

  @Test
  fun `the hash normalizes BOM and CRLF exactly as the compiler does`() {
    val lf = "@Composable\nfun A() {}\n"
    assertEquals(LiteralKeyManifestReader.sourceHash(lf), LiteralKeyManifestReader.sourceHash("${Char(0xFEFF)}$lf"))
    assertEquals(
      LiteralKeyManifestReader.sourceHash(lf),
      LiteralKeyManifestReader.sourceHash("@Composable\r\nfun A() {}\r\n"),
    )
    // Golden: plain SHA-256 of the normalized UTF-8 bytes, pinned so a normalization change
    // on one side of the contract cannot go unnoticed (the compiler side pins the same value).
    assertEquals(
      "8e6809b445bebd8bec67b28287966096b23c14fc0a4a834624319a7de7fc4691",
      LiteralKeyManifestReader.sourceHash(lf),
    )
  }

  // ── which baseline the analyzer proves the manifest against ──────────────

  @Test
  fun `the analyzer proves the manifest against the COMPILE baseline, not the drifted diff one`() {
    // After one literal patch the diff baseline has advanced and the compile baseline has not.
    // `analyzeFileDiff` derives its keys from the compile text, so the manifest has to be proven
    // against that same text; hashing the diff baseline would make every lookup miss and leave
    // the whole artifact silently inert.
    val (path, _) = layout(text = source, hashOf = source)
    val drifted = source.replace("hi", "yo")
    assertEquals(
      setOf("Foo.kt:12", "Foo.kt:20"),
      LiteralDiffAnalyzer.knownKeysForBaseline(path, oldContent = drifted, compileContent = source),
    )
  }

  @Test
  fun `with no compile baseline yet, the diff baseline is what gets proven`() {
    val (path, _) = layout(text = source, hashOf = source)
    assertEquals(
      setOf("Foo.kt:12", "Foo.kt:20"),
      LiteralDiffAnalyzer.knownKeysForBaseline(path, oldContent = source, compileContent = null),
    )
    assertNull(
      LiteralDiffAnalyzer.knownKeysForBaseline(path, oldContent = "different", compileContent = null),
    )
  }

  @Test
  fun `the manifest directory is the OWNING module's, not the project root's`() {
    val root = tmp.newFolder("multi")
    File(root, "build.gradle.kts").writeText("")
    File(root, "build/${LiteralKeyManifestReader.RELATIVE_DIR}").mkdirs()
    val feature = File(root, "feature/home").apply { mkdirs() }
    File(feature, "build.gradle.kts").writeText("")
    val expected = File(feature, "build/${LiteralKeyManifestReader.RELATIVE_DIR}").apply { mkdirs() }
    val kt = File(feature, "src/Foo.kt").apply { parentFile.mkdirs(); writeText(source) }
    val dir = LiteralKeyManifestReader.manifestDirFor(kt.absolutePath)
    assertNotNull(dir)
    assertEquals(expected.canonicalPath, dir!!.canonicalPath)
    assertTrue(dir.absolutePath.contains("feature"))
  }

  // ── another file's claim on the same key ─────────────────────────────────

  @Test
  fun `a key another file of the same name also stamped is reported with that file`() {
    val (path, ownDir) = layout(dirName = "a", keys = listOf("Foo.kt:12", "Foo.kt:20"))
    val (sibling, siblingDir) = layout(dirName = "b", keys = listOf("Foo.kt:12"))
    assertEquals(
      mapOf("Foo.kt:12" to setOf(sibling)),
      LiteralKeyManifestReader.otherClaimants(path, setOf("Foo.kt:12", "Foo.kt:20"), listOf(ownDir, siblingDir)),
    )
  }

  @Test
  fun `the file's own manifest, a sibling with other keys and a deleted sibling claim nothing`() {
    val (path, ownDir) = layout(dirName = "a", keys = listOf("Foo.kt:12"))
    val (_, otherKeysDir) = layout(dirName = "b", keys = listOf("Foo.kt:99"))
    val (gone, goneDir) = layout(dirName = "c", keys = listOf("Foo.kt:12"))
    assertTrue(File(gone).delete())
    assertEquals(
      emptyMap<String, Set<String>>(),
      LiteralKeyManifestReader.otherClaimants(path, setOf("Foo.kt:12"), listOf(ownDir, otherKeysDir, goneDir)),
    )
  }

  @Test
  fun `a manifest another checkout's build left in this module claims nothing`() {
    val (path, ownDir) = layout(dirName = "a", keys = listOf("Foo.kt:12", "Foo.kt:20"))
    // A second checkout of the same project on this machine: the same module, the same file, on disk.
    val otherFoo = File(tmp.newFolder("checkout2", "a", "src"), "Foo.kt").apply { writeText(source) }
    // Its compile's scope, restored into this module by a hit in the build cache both checkouts share: the
    // manifest names the other checkout's file, with this file's keys.
    manifestIn(File(ownDir, "compileKotlinIosSimulatorArm64"), otherFoo.absolutePath, source, listOf("Foo.kt:12"))
    assertEquals(
      emptyMap<String, Set<String>>(),
      LiteralKeyManifestReader.otherClaimants(path, setOf("Foo.kt:12"), LiteralKeyManifestReader.withScopes(ownDir)),
    )
    // Control: a same-named file of another module of this build still claims the key.
    val (sibling, siblingDir) = layout(dirName = "b", keys = listOf("Foo.kt:12"))
    assertEquals(
      mapOf("Foo.kt:12" to setOf(sibling)),
      LiteralKeyManifestReader.otherClaimants(path, setOf("Foo.kt:12"), LiteralKeyManifestReader.withScopes(ownDir) + siblingDir),
    )
  }

  // ── each compile's own scope, `literal-keys/<compile task>/` ───────────────────────────────

  /** A manifest for [path] in [dir] claiming [hashOf]'s hash, as the compile that writes [dir] would. */
  private fun manifestIn(dir: File, path: String, hashOf: String, keys: List<String>) {
    dir.mkdirs()
    File(dir, LiteralKeyManifestReader.fileNameFor(path)).writeText(
      buildString {
        append(LiteralKeyManifestReader.HEADER).append('\n')
        append("version: ").append(LiteralKeyManifestReader.SCHEMA_VERSION).append('\n')
        append("source: ").append(path).append('\n')
        append("sourceHash: ").append(LiteralKeyManifestReader.sourceHash(hashOf)).append('\n')
        append("count: ").append(keys.size).append('\n')
        keys.forEach { append(it).append('\n') }
      },
    )
  }

  private val otherText = "$source// the text another compile read\n"

  @Test
  fun `a scope a build-cache hit restored stands in for a shared copy another compile overwrote`() {
    // The shared copy is the last compile that ran (another text); the cache hit put this text's keys in its scope only.
    val (path, dir) = layout(hashOf = otherText, keys = listOf("Foo.kt:99"))
    manifestIn(File(dir, "compileKotlinIosSimulatorArm64"), path, source, listOf("Foo.kt:12", "Foo.kt:20"))
    assertEquals(setOf("Foo.kt:12", "Foo.kt:20"), LiteralKeyManifestReader.knownKeysFor(path, source))
    assertEquals(setOf("Foo.kt:99"), LiteralKeyManifestReader.knownKeysFor(path, otherText))
  }

  @Test
  fun `two compiles of one text give only the keys both wrapped`() {
    // A key one compile has no wrapper for answers `patched:1` on its app with nothing on screen.
    val (path, dir) = layout(keys = listOf("Foo.kt:12", "Foo.kt:20"))
    manifestIn(File(dir, "compileDebugKotlinAndroid"), path, source, listOf("Foo.kt:12", "Foo.kt:20"))
    manifestIn(File(dir, "compileKotlinIosSimulatorArm64"), path, source, listOf("Foo.kt:12"))
    assertEquals(setOf("Foo.kt:12"), LiteralKeyManifestReader.knownKeysFor(path, source))
  }

  @Test
  fun `a scope that describes another text changes nothing, and none describing this one proves nothing`() {
    val (path, dir) = layout(keys = listOf("Foo.kt:12", "Foo.kt:20"))
    manifestIn(File(dir, "compileKotlinIosSimulatorArm64"), path, otherText, listOf("Foo.kt:12"))
    assertEquals(setOf("Foo.kt:12", "Foo.kt:20"), LiteralKeyManifestReader.knownKeysFor(path, source))
    val (loose, looseDir) = layout(dirName = "stale", hashOf = otherText)
    manifestIn(File(looseDir, "compileKotlinIosSimulatorArm64"), loose, otherText, listOf("Foo.kt:12"))
    assertNull(LiteralKeyManifestReader.knownKeysFor(loose, source))
  }

  @Test
  fun `a scope's manifests are read, the shared directory first, and a claim only a scope holds is reported`() {
    val (path, ownDir) = layout(dirName = "a", keys = listOf("Foo.kt:12"))
    val (sibling, siblingDir) = layout(dirName = "b", keys = emptyList())
    manifestIn(File(siblingDir, "compileKotlinIosSimulatorArm64"), sibling, source, listOf("Foo.kt:12"))
    File(siblingDir, "not-a-scope.txt").writeText("")
    val scoped = LiteralKeyManifestReader.withScopes(siblingDir)
    assertEquals(listOf(siblingDir, File(siblingDir, "compileKotlinIosSimulatorArm64")), scoped)
    assertEquals(
      mapOf("Foo.kt:12" to setOf(sibling)),
      LiteralKeyManifestReader.otherClaimants(path, setOf("Foo.kt:12"), listOf(ownDir) + scoped),
    )
  }
}
