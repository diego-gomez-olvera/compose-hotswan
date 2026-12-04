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
package com.skydoves.compose.hotswan.interpreter.compiler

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
 * The refusal manifest, producer half.
 *
 * `ClassSplitter` refuses to make some classes hot-reloadable and says so in a
 * `CompilerMessageSeverity.INFO` line, but the IDE runs Gradle with `-q`, which shows only `ERROR` and
 * `QUIET`. Without the manifest the user is never told, and their next edit to that class vanishes
 * behind a green `reloaded (N)`.
 *
 * These tests drive the real compiler in-process ([InProcessKotlinCompiler]) rather than hand-feeding
 * [SkipRecord]s, because the two properties that make the artifact usable (a refused class is named, and
 * a clean file says so explicitly) are properties of a compilation, not of a data class.
 */
class SkipManifestTest {

  @get:Rule val tmp = TemporaryFolder()

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """.trimIndent()

  /**
   * A separately compiled base class, the shape `firstExternalNonAnyClassSupertype` keys off. Compiled
   * with the rewrite off so it is a plain dependency, as an `androidx.lifecycle.ViewModel` in an aar is.
   * No `Assume`, so this cannot silently skip.
   */
  private fun externalBase(dirName: String): File {
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder(dirName),
      sources = mapOf(
        "Base.kt" to """
          package framework
          open class ScreenModel {
            protected fun tick(): Int = 1
          }
        """.trimIndent(),
      ),
      dispatchRewriteEnabled = false,
    )
    check(r.success) { "precompile failed: ${r.messages}" }
    return r.classesDir
  }

  /** A module with one refused class (`HomeViewModel`) and one clean file (`Screen.kt`). */
  private fun compileMixed(dirName: String): InProcessKotlinCompiler.Result {
    val lib = externalBase("$dirName-lib")
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder(dirName),
      sources = mapOf(
        "Interpreter.kt" to interpreterStub,
        "HomeViewModel.kt" to """
          package demo
          import framework.ScreenModel
          class HomeViewModel : ScreenModel() {
            fun refresh(): Int = tick() + 1
          }
        """.trimIndent(),
        "Screen.kt" to """
          package demo
          class Screen {
            fun title(): String = "Home"
          }
        """.trimIndent(),
      ),
      extraClasspath = listOf(lib),
    )
    check(r.success) { "compile failed: ${r.messages}" }
    return r
  }

  private fun rowsFor(r: InProcessKotlinCompiler.Result, fileName: String): List<String>? =
    r.refusalManifests().entries.firstOrNull { it.key.endsWith("/$fileName") }?.value

  // ── The format itself ────────────────────────────────────────────────────

  @Test
  fun `a manifest states its schema, its source, its source hash and its refusals`() {
    val text = SkipManifest.render(
      "/x/Foo.kt",
      "abc123",
      listOf(
        SkipManifest.Refusal("demo.Zeta", "INVALID_IR", "-", "why z"),
        SkipManifest.Refusal("demo.Alpha", "VIEW_RECEIVER_SUBTYPE", "fw.Base", "why a"),
      ),
    )
    assertEquals(
      "# HotSwan v2 refused class manifest\n" +
        "version: 1\n" +
        "source: /x/Foo.kt\n" +
        "sourceHash: abc123\n" +
        "count: 2\n" +
        "demo.Alpha\tVIEW_RECEIVER_SUBTYPE\tfw.Base\twhy a\n" +
        "demo.Zeta\tINVALID_IR\t-\twhy z\n",
      text,
    )
  }

  @Test
  fun `a tab or newline in a field can never break a row into two`() {
    // `SkipRecord.detail` is free-form compiler prose; one stray separator would make the
    // consumer's column count wrong and (by its own rule) reject the whole manifest.
    val row = SkipManifest.Refusal("a.B", "X\tY", "-", "line one\nline two").render()
    assertEquals(4, row.split('\t').size)
    assertFalse(row.contains('\n'))
  }

  @Test
  fun `two same-named sources in one module get DIFFERENT manifest files`() {
    assertFalse(
      SkipManifest.fileNameFor("/m/src/main/Foo.kt") ==
        SkipManifest.fileNameFor("/m/src/demoDebug/Foo.kt"),
    )
    assertTrue(SkipManifest.fileNameFor("/m/src/main/Foo.kt").startsWith("Foo.kt-"))
    assertTrue(SkipManifest.fileNameFor("/m/src/main/Foo.kt").endsWith(".refused"))
  }

  @Test
  fun `the source hash agrees with the literal key manifest, BOM and line separators included`() {
    // Both sidecars are read by the same IDE against the same text; a divergence here would
    // silently disable one of them.
    val lf = "class A\n"
    assertEquals(LiteralKeyManifest.sourceHash(lf), SkipManifest.sourceHash(lf))
    assertEquals(SkipManifest.sourceHash(lf), SkipManifest.sourceHash("${Char(0xFEFF)}$lf"))
    assertEquals(SkipManifest.sourceHash(lf), SkipManifest.sourceHash("class A\r\n"))
    assertFalse(SkipManifest.sourceHash(lf) == SkipManifest.sourceHash("$lf// x\n"))
  }

  @Test
  fun `THE WIRE CONTRACT — the constants are pinned to LITERALS the other artifact hard-codes`() {
    // The IDE plugin does not depend on this module, so only a pair of literal pins stops the two halves
    // from silently drifting apart. `SkipManifestReaderTest` hard-codes the same four strings; change
    // either side alone and exactly one of the two tests goes red. Asserting the constant against itself
    // (a symbolic comparison) pins nothing.
    assertEquals("generated/hotswan-v2/refused-classes", SkipManifest.RELATIVE_DIR)
    assertEquals(".refused", SkipManifest.FILE_SUFFIX)
    assertEquals("# HotSwan v2 refused class manifest", SkipManifest.HEADER)
    assertEquals(1, SkipManifest.SCHEMA_VERSION)
    assertEquals("source", SkipManifest.SOURCE_FIELD)
    assertEquals("sourceHash", SkipManifest.SOURCE_HASH_FIELD)
    assertEquals("Foo.kt-7bf74c5fc2af.refused", SkipManifest.fileNameFor("/m/src/Foo.kt"))
  }

  @Test
  fun `dirFor anchors on the module build dir, exactly like the other two sidecars`() {
    val out = File("/p/m/build/tmp/kotlin-classes/debug")
    assertEquals(File("/p/m/build/${SkipManifest.RELATIVE_DIR}"), SkipManifest.dirFor(out))
    assertEquals(
      LiteralKeyManifest.dirFor(out).parentFile,
      SkipManifest.dirFor(out).parentFile,
    )
  }

  // ── What a real compilation writes ───────────────────────────────────────

  @Test
  fun `THE POINT — a refused class is named, by name, with its reason and its supertype`() {
    val r = compileMixed("named")
    assertNull("the refused class must be left native", r.bytesOf("demo/HomeViewModel_INTERP"))
    val rows = rowsFor(r, "HomeViewModel.kt")
    assertNotNull("HomeViewModel.kt was compiled, so it must be covered", rows)
    assertEquals(1, rows!!.size)
    val cols = rows[0].split('\t')
    // Member-keyed because the framework-receiver guard is per member: `refresh` is the member that
    // reaches into `ScreenModel`, so it is the member that is named. The supertype column is still
    // filled: "which framework type could HotSwan not follow" is the actionable half, and dropping it
    // would make the manifest less useful than the JSON.
    assertEquals("demo.HomeViewModel.refresh", cols[0])
    assertEquals(SkipReasonCode.VIEW_RECEIVER_SUBTYPE.code, cols[1])
    assertEquals("framework.ScreenModel", cols[2])
    assertTrue("the phrase must name the supertype: ${cols[3]}", cols[3].contains("framework.ScreenModel"))
  }

  /**
   * The test below pins the row and the flags, which would still pass if the gate that consumes them were
   * deleted. `writeRefusalManifests` is private and runs inside an IR extension no unit test here drives,
   * so the wiring is pinned by a comment-stripped source scan, the same approach `IosFailureReasonWiringTest`
   * uses in `:plugin`.
   */
  @Test
  fun `the extension actually gates adapter declines on reportedToUser before writing them`() {
    val src = File(repoRoot(), EXTENSION_PATH).readText().lines()
      .filterNot {
        val t = it.trimStart()
        t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
      }
      .joinToString("\n") { it.replace(Regex("""(?<!:)//.*"""), "") }

    assertTrue(
      "the declines must reach writeRefusalManifests at all, not stop at the JSON sidecar",
      src.contains("writeRefusalManifests(moduleFragment, splitter.skipRecords, adapterDeclines)"),
    )
    assertTrue(
      "and each must be GATED: without this every one of the 22 arms is reported, including " +
        "EXIT_THUNK_TARGET, which is not a failure at all",
      src.contains("if (!decline.reasonCode.reportedToUser) continue"),
    )
    assertTrue(
      "a decline with no source file cannot be attributed to an edit, so it is skipped rather " +
        "than attached to an arbitrary file",
      src.contains("val path = decline.sourceFile ?: continue"),
    )
    assertTrue(
      "…and the gated decline must actually be ADDED to the per-file map",
      src.contains("byFile.getOrPut(path) { mutableListOf() } += SkipManifest.refusalOf(decline)"),
    )
  }

  @Test
  fun `an ADAPTER decline reaches the same per-file manifest, and only when it is reportable`() {
    // An adapter decline the user should hear about joins the class refusals in this manifest, which
    // already proves freshness with `sourceHash` and already has a consumer. Otherwise the composable the
    // injector refused to make a reload site is invisible to whoever edits it and watches nothing move.
    val reportable = AdapterExclusionRecord(
      key = "demo.Screen(kotlin.String)",
      fqName = "demo.Screen",
      reasonCode = AdapterSkipReasonCode.SLOT_WRITING_DEFAULT,
      detail = "a default expression writes a slot",
      sourceFile = "/p/Screen.kt",
    )
    val row = SkipManifest.refusalOf(reportable)
    assertEquals("demo.Screen", row.fqName)
    assertEquals("SLOT_WRITING_DEFAULT", row.reasonCode)
    assertEquals(
      "a function has no supertype, so the class column is the explicit no-super marker rather " +
        "than an empty field that would shift every column after it",
      SkipManifest.NO_SUPER,
      row.superClass,
    )
    assertTrue(row.render().split("\t").size == 4)

    // ...and the gate is a real gate. Adapter skips are rare, so reporting the surprising ones cannot bury a
    // healthy reload the way the class splitter's many `NESTED_OR_LOCAL_CLASS` hits would.
    assertTrue(
      "a composable the user edits and sees nothing happen to must be sayable",
      AdapterSkipReasonCode.SLOT_WRITING_DEFAULT.reportedToUser,
    )
    assertFalse(
      "EXIT_THUNK_TARGET is not a failure — the thunk injector owns that declaration — so calling " +
        "it refused would be wrong, not merely noisy",
      AdapterSkipReasonCode.EXIT_THUNK_TARGET.reportedToUser,
    )
    assertFalse(
      "NON_UNIT_RETURN is the most frequent arm (10 of 24) and a value-returning composable is a " +
        "helper whose edit lands through its caller; a false alarm here would cost the most",
      AdapterSkipReasonCode.NON_UNIT_RETURN.reportedToUser,
    )
  }

  @Test
  fun `a visited file that refuses NOTHING gets an EMPTY manifest, not no manifest`() {
    // "No manifest" must mean "unknown, say nothing". Without this a consumer cannot tell a healthy file
    // from one the compiler never looked at, which is the whole point of the manifest.
    val r = compileMixed("clean")
    val rows = rowsFor(r, "Screen.kt")
    assertNotNull("Screen.kt was compiled, so it must be covered", rows)
    assertEquals(emptyList<String>(), rows)
  }

  @Test
  fun `the recorded sourceHash is the hash of the source the compiler actually read`() {
    val r = compileMixed("hash")
    val f = r.refusalManifestDir.listFiles()!!.first { it.name.startsWith("HomeViewModel.kt-") && it.name.endsWith(SkipManifest.FILE_SUFFIX) }
    val lines = f.readLines()
    val source = lines.first { it.startsWith("source: ") }.removePrefix("source: ")
    val hash = lines.first { it.startsWith("sourceHash: ") }.removePrefix("sourceHash: ")
    assertEquals(SkipManifest.sourceHash(File(source).readText()), hash)
  }

  @Test
  fun `the manifest agrees with skipped-patterns_json — the two sidecars cannot drift`() {
    val r = compileMixed("agree")
    val json = r.skippedPatternsJson.readText()
    assertTrue("the JSON must still name it: $json", json.contains("demo.HomeViewModel"))
    assertTrue(rowsFor(r, "HomeViewModel.kt")!!.single().startsWith("demo.HomeViewModel.refresh\t"))
  }

  @Test
  fun `the dispatch rewrite OFF writes no manifest at all — absence is the say-nothing signal`() {
    val lib = externalBase("off-lib")
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder("off"),
      sources = mapOf(
        "Interpreter.kt" to interpreterStub,
        "HomeViewModel.kt" to """
          package demo
          import framework.ScreenModel
          class HomeViewModel : ScreenModel() { fun refresh(): Int = tick() + 1 }
        """.trimIndent(),
      ),
      dispatchRewriteEnabled = false,
      extraClasspath = listOf(lib),
    )
    assertTrue(r.success)
    assertFalse(
      "with the guard not running there is nothing to report, and a directory of empty " +
        "manifests would claim otherwise",
      r.refusalManifestDir.isDirectory,
    )
  }

  // ── Staleness / merge behaviour ──────────────────────────────────────────

  @Test
  fun `an unreadable source writes NO manifest rather than an unverifiable one`() {
    val dir = tmp.newFolder("unreadable")
    val n = SkipManifest.writeAll(
      dir,
      mapOf("/definitely/not/here/Ghost.kt" to listOf(SkipManifest.Refusal("a.B", "X", "-", "w"))),
    )
    assertEquals(0, n)
    assertFalse(File(dir, SkipManifest.fileNameFor("/definitely/not/here/Ghost.kt")).exists())
  }

  @Test
  fun `THE RESURRECTION — a refusal the compiler no longer makes is DROPPED, even at an unchanged hash`() {
    // The hash covers the source text only, never the compiler version, `excludePatterns`,
    // `instrumentObjects` or the classpath. A union-on-equal-hash (which the literal key manifest uses,
    // correctly, for the opposite failure direction) would keep naming a class as unreloadable after a
    // HotSwan upgrade, an `exclude(...)`, or a supertype moving into this module, until that file is edited
    // or the tree is cleaned. Losing a row costs only silence; keeping one costs a false accusation.
    val src = tmp.newFile("Same.kt").also { it.writeText("class A\n") }
    val dir = tmp.newFolder("resurrect")
    SkipManifest.writeAll(dir, mapOf(src.path to listOf(SkipManifest.Refusal("a.A", "C1", "-", "w1"))))
    // Same file, same bytes, recompiled after the environment changed: nothing is refused now.
    SkipManifest.writeAll(dir, mapOf(src.path to emptyList()))
    val lines = File(dir, SkipManifest.fileNameFor(src.path)).readLines()
    assertEquals("count: 0", lines[4])
    assertEquals(5, lines.size)
  }

  @Test
  fun `a later compilation of the SAME source states what IT found, not the union`() {
    val src = tmp.newFile("Var.kt").also { it.writeText("class A\n") }
    val dir = tmp.newFolder("latest")
    SkipManifest.writeAll(dir, mapOf(src.path to listOf(SkipManifest.Refusal("a.A", "C1", "-", "w1"))))
    SkipManifest.writeAll(dir, mapOf(src.path to listOf(SkipManifest.Refusal("a.B", "C2", "-", "w2"))))
    val f = File(dir, SkipManifest.fileNameFor(src.path))
    assertEquals(listOf("a.B\tC2\t-\tw2"), f.readLines().drop(5))
    assertEquals("count: 1", f.readLines()[4])
  }

  @Test
  fun `a DIFFERENT source text replaces the manifest outright`() {
    val src = tmp.newFile("Change.kt").also { it.writeText("class A\n") }
    val dir = tmp.newFolder("replace")
    SkipManifest.writeAll(dir, mapOf(src.path to listOf(SkipManifest.Refusal("a.A", "C1", "-", "w1"))))
    src.writeText("class A { fun b() {} }\n")
    SkipManifest.writeAll(dir, mapOf(src.path to emptyList()))
    val lines = File(dir, SkipManifest.fileNameFor(src.path)).readLines()
    assertEquals("count: 0", lines[4])
    assertEquals(5, lines.size)
  }

  @Test
  fun `INVALID_SIBLING_NAME names a METHOD, so its phrase must read with an accessor as subject`() {
    // `recordInvalidSiblingNameSkip` keys the record `<dottedOwner>.<get-x>` (for example a `PlayerExt.kt`
    // accessor). "a property accessor in it" would make the accessor contain itself.
    val why = SkipManifest.refusalOf(
      SkipRecord("a.b.PlayerExtKt.<get-mediaItems>", SkipReasonCode.INVALID_SIBLING_NAME, "d", "/x/P.kt", null, "validation", null),
    ).why
    assertTrue("reads as if the accessor contained itself: $why", !why.contains(" in it"))
    assertTrue(why.startsWith("it is a property accessor"))
  }

  // ── The phrase the user actually reads ───────────────────────────────────

  @Test
  fun `every reason code produces a SHORT phrase — the tool window truncates the end`() {
    for (code in SkipReasonCode.entries) {
      val why = SkipManifest.refusalOf(
        SkipRecord("a.B", code, "d".repeat(400), "/x/B.kt", "fw.Base", "extension", null),
      ).why
      assertTrue("$code has no phrase", why.isNotBlank())
      assertTrue("$code's phrase is $why — too long for a JLabel entry", why.length <= 110)
      assertFalse("$code leaks the 400-char compiler detail", why.contains("dddd"))
    }
  }

  /**
   * The phrase must not say "it extends X" and stop.
   *
   * Extending an external type is only the precondition: the class is refused because a copied body also
   * issues a `super.<method>()` call or reads a non-public inherited member. Wording that names only the
   * supertype reads as "every subclass of that type is refused", which is false and sends the user chasing
   * their supertype instead of the call. The other phrase tests only check non-blankness and the 110-char
   * JLabel budget, so this one pins the content.
   */
  @Test
  fun `the framework-supertype phrase names the REACH, not merely the supertype`() {
    val why = SkipManifest.refusalOf(
      SkipRecord(
        "demo.HomeViewModel",
        SkipReasonCode.VIEW_RECEIVER_SUBTYPE,
        "d",
        "/x/HomeViewModel.kt",
        "androidx.lifecycle.ViewModel",
        "extension",
        null,
      ),
    ).why
    assertTrue("the phrase must still name the supertype, got: $why", why.contains("androidx.lifecycle.ViewModel"))
    assertTrue("the phrase must name the REACH into the supertype, got: $why", why.contains("reaches into it"))
    assertFalse(
      "the phrase must NOT imply that extending the type is itself the reason, got: $why",
      why.contains("a type this module does not compile"),
    )
    // The JLabel budget still has to hold with a realistic (long) FQN in it.
    assertTrue("phrase is $why — too long for a JLabel entry", why.length <= 110)
  }

  @Test
  fun `a refusal with no supertype still renders a complete row`() {
    val ref = SkipManifest.refusalOf(
      SkipRecord("a.BKt.getX", SkipReasonCode.INVALID_SIBLING_NAME, "d", "/x/B.kt", null, "validation", null),
    )
    assertEquals(SkipManifest.NO_SUPER, ref.superClass)
    assertEquals(4, ref.render().split('\t').size)
  }
  private companion object {
    const val EXTENSION_PATH: String =
      "interpreter-compiler/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/" +
        "InterpreterIrGenerationExtension.kt"
  }

  private fun repoRoot(): File {
    var d = File(System.getProperty("user.dir")).absoluteFile
    while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
    check(File(d, "settings.gradle.kts").isFile) { "repo root not found from ${System.getProperty("user.dir")}" }
    return d
  }
}
