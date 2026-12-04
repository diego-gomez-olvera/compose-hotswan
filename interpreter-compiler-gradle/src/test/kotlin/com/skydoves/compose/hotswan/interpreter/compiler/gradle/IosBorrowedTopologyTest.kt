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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/**
 * A leaf module builds its reload delta in the app module's klib topology.
 *
 * HotSwan's iOS runtime scopes many dependencies `compileOnly`, so only the module that owns the
 * framework resolves a linkable closure. A leaf module therefore borrows that closure instead of
 * resolving its own.
 */
class IosBorrowedTopologyTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  private fun klib(path: String, uniqueName: String, vararg depends: String): File {
    val root = File(tmp.root, path).apply { mkdirs() }
    File(root, "default").mkdirs()
    File(root, "default/manifest").writeText(
      "unique_name=${uniqueName.replace(":", "\\:")}\n" +
        "depends=${depends.joinToString(" ") { it.replace(":", "\\:") }}\n",
    )
    return root
  }

  private fun topology(
    lender: String,
    cacheRoot: File,
    stubs: File? = null,
    klibs: List<File>,
  ) = IosBorrowedTopology(lender, cacheRoot, stubs, klibs)

  @Test
  fun `a descriptor survives a round trip through the file it is published in`() {
    val registry = tmp.newFolder("registry")
    val cacheRoot = tmp.newFolder("shared-cache")
    val stubs = tmp.newFolder("shared-stubs")
    val klibs = listOf(klib("k/shared", "shared"), klib("k/ui", "ui-components"))
    topology(":app:shared", cacheRoot, stubs, klibs).writeTo(registry)

    val read = IosBorrowedTopology.readAll(registry).single()
    assertEquals(":app:shared", read.lenderProjectPath)
    assertEquals(cacheRoot.absoluteFile.normalize(), read.cacheRoot)
    assertEquals(stubs.absoluteFile.normalize(), read.stubFrameworkDir)
    assertEquals(klibs.map { it.absoluteFile.normalize() }, read.klibs)
    // No `.tmp` left behind: a borrower reading a half-written descriptor would resolve half a closure.
    assertEquals(
      listOf("app.shared.topology"),
      registry.list().orEmpty().sorted(),
    )
  }

  @Test
  fun `a descriptor from a schema this build does not understand is ignored, not half-read`() {
    val registry = tmp.newFolder("registry")
    File(registry, "app.shared${IosBorrowedTopology.DESCRIPTOR_SUFFIX}").writeText(
      "schemaVersion=${IosBorrowedTopology.SCHEMA_VERSION + 1}\n" +
        "projectPath=:app:shared\ncacheRoot=/tmp/x\nklib=/tmp/y\n",
    )
    assertTrue(IosBorrowedTopology.readAll(registry).isEmpty())
  }

  @Test
  fun `a truncated descriptor is ignored rather than resolving half a closure`() {
    val registry = tmp.newFolder("registry")
    File(registry, "app.shared${IosBorrowedTopology.DESCRIPTOR_SUFFIX}").writeText(
      "schemaVersion=${IosBorrowedTopology.SCHEMA_VERSION}\nprojectPath=:app:shared\ncacheRoot=/tmp/x\n",
    )
    assertTrue("no klib lines at all is not a topology", IosBorrowedTopology.readAll(registry).isEmpty())
  }

  /**
   * The selection predicate is the relationship. Gradle can say what a module depends on and never
   * who depends on it, so the lender publishes and the borrower picks the closure that contains its own
   * klib. Nothing has to discover anything, and no evaluation order can change the answer.
   */
  @Test
  fun `a leaf borrows the closure that contains its own klib, and never a stranger's`() {
    val registry = tmp.newFolder("registry")
    val leafKlib = klib("leaf/ui-components", "ui-components", "stdlib")
    val appCache = tmp.newFolder("app-cache")
    val strangerCache = tmp.newFolder("stranger-cache")
    val leafCache = tmp.newFolder("leaf-cache")

    topology(":other:app", strangerCache, null, listOf(klib("o/other", "other"))).writeTo(registry)
    topology(":app:shared", appCache, null, listOf(klib("a/shared", "shared"), leafKlib)).writeTo(registry)

    val chosen = IosBorrowedTopology.forBorrower(registry, leafCache, leafKlib)
    assertEquals(":app:shared", chosen?.lenderProjectPath)
  }

  @Test
  fun `the module that published a topology does not borrow its own`() {
    val registry = tmp.newFolder("registry")
    val appKlib = klib("a/shared", "shared")
    val appCache = tmp.newFolder("app-cache")
    topology(":app:shared", appCache, null, listOf(appKlib)).writeTo(registry)
    assertNull(IosBorrowedTopology.forBorrower(registry, appCache, appKlib))
  }

  @Test
  fun `no registry and no match both mean this module keeps its own topology`() {
    val leafKlib = klib("leaf/ui", "ui-components")
    assertNull(IosBorrowedTopology.forBorrower(null, tmp.newFolder("c1"), leafKlib))
    assertNull(IosBorrowedTopology.forBorrower(tmp.newFolder("empty"), tmp.newFolder("c2"), leafKlib))
  }

  @Test
  fun `two candidate lenders resolve the same way on every run`() {
    val registry = tmp.newFolder("registry")
    val leafKlib = klib("leaf/ui", "ui-components")
    topology(":z:app", tmp.newFolder("z"), null, listOf(leafKlib)).writeTo(registry)
    topology(":a:app", tmp.newFolder("a"), null, listOf(leafKlib)).writeTo(registry)
    assertEquals(
      ":a:app",
      IosBorrowedTopology.forBorrower(registry, tmp.newFolder("leaf-cache"), leafKlib)?.lenderProjectPath,
    )
  }

  /**
   * Rule 2 of [IosDynamicCacheLayout] applied to a borrower. `-Xadd-cache` exits 0 and writes
   * nothing when a cache for that library is already visible; the borrower's own cache sits in the
   * lender's `deps/`, next to every other cache it needs. So one entry is hidden, by a view, without
   * touching the lender's tree.
   */
  @Test
  fun `the deps view carries every cache except the borrower's own, and never moves the lender's`() {
    val deps = tmp.newFolder("deps")
    listOf("stdlib-cache", "ui-components-cache", "ui-components-per-file-cache", "skiko-cache")
      .forEach {
        File(deps, it).mkdirs()
        File(deps, "$it/metadata.properties").writeText("x")
      }
    val view = File(tmp.newFolder("leaf-cache"), BORROWED_DEPS_DIR)

    prepareIosBorrowedDepsView(deps, view, iosBorrowedDepsExclusions("ui-components"))

    assertEquals(listOf("skiko-cache", "stdlib-cache"), view.list().orEmpty().sorted())
    assertTrue("the view must be links, never copies", Files.isSymbolicLink(File(view, "stdlib-cache").toPath()))
    assertEquals(
      "nothing under the lender's own tree may be moved or deleted",
      listOf("skiko-cache", "stdlib-cache", "ui-components-cache", "ui-components-per-file-cache"),
      deps.list().orEmpty().sorted(),
    )
  }

  @Test
  fun `a view refreshes rather than accumulating links to caches the lender has dropped`() {
    val deps = tmp.newFolder("deps")
    listOf("stdlib-cache", "gone-cache")
      .forEach {
        File(deps, it).mkdirs()
        File(deps, "$it/metadata.properties").writeText("x")
      }
    val view = File(tmp.newFolder("leaf-cache"), BORROWED_DEPS_DIR)
    prepareIosBorrowedDepsView(deps, view, emptySet())
    assertEquals(listOf("gone-cache", "stdlib-cache"), view.list().orEmpty().sorted())

    File(deps, "gone-cache").deleteRecursively()
    prepareIosBorrowedDepsView(deps, view, emptySet())
    assertEquals(listOf("stdlib-cache"), view.list().orEmpty().sorted())
  }

  /**
   * Dropping a stale link must not take the lender's cache with it.
   *
   * Every entry in the view is a symlink into the lender's `deps/`, and a recursive delete follows one.
   * The borrower must never move, rename or delete anything under the tree it borrows from: an app whose
   * `deps/` lost a cache would have nothing for the running delta to bind against.
   */
  @Test
  fun `a link that leaves the view is unlinked, never followed into the lender's tree`() {
    val deps = tmp.newFolder("deps")
    val cache = File(deps, "stdlib-cache").apply { mkdirs() }
    File(cache, "metadata.properties").writeText("x")
    File(cache, "bin").mkdirs()
    File(cache, "bin/libstdlib-cache.dylib").writeText("mach-o")
    val view = File(tmp.newFolder("leaf-cache"), BORROWED_DEPS_DIR)
    prepareIosBorrowedDepsView(deps, view, emptySet())
    assertTrue(Files.isSymbolicLink(File(view, "stdlib-cache").toPath()))

    // The next save excludes it (the borrower's own cache, or a library that left the closure).
    prepareIosBorrowedDepsView(deps, view, setOf("stdlib-cache"))

    assertTrue("the link is gone from the view", view.list().orEmpty().isEmpty())
    assertTrue("…and the lender still has its cache", File(cache, "bin/libstdlib-cache.dylib").isFile)
    assertEquals(listOf("bin", "metadata.properties"), cache.list().orEmpty().sorted())
  }

  @Test
  fun `both spellings of a library's cache are hidden, because the no-op rule is about the library`() {
    assertEquals(
      setOf("ui-components-cache", "ui-components-per-file-cache"),
      iosBorrowedDepsExclusions("ui-components"),
    )
  }

  /**
   * The whole decision, end to end: a leaf with a lender present takes the lender's cache root, stubs
   * and closure, plus a `deps` view its own cache is missing from; a module with no lender takes
   * exactly what it was given.
   */
  @Test
  fun `the delta topology is the lender's for a leaf and the module's own for everyone else`() {
    val registry = tmp.newFolder("registry")
    val leafKlib = klib("leaf/ui-components", "ui-components", "stdlib")
    val appCache = tmp.newFolder("app-cache")
    val appStubs = tmp.newFolder("app-stubs")
    val leafCache = tmp.newFolder("leaf-cache")
    val leafStubs = tmp.newFolder("leaf-stubs")
    val stdlib = klib("a/stdlib", "stdlib")
    val appDeps = File(appCache, IosDynamicCacheLayout.DEPS_DIR).apply { mkdirs() }
    listOf("stdlib-cache", "ui-components-cache")
      .forEach {
        File(appDeps, it).mkdirs()
        File(appDeps, "$it/metadata.properties").writeText("x")
      }
    topology(":app:shared", appCache, appStubs, listOf(klib("a/shared", "shared"), leafKlib, stdlib))
      .writeTo(registry)

    val borrowed = iosDeltaTopologyFor(
      registryDir = registry,
      ownCacheRoot = leafCache,
      ownKlib = leafKlib,
      ownKlibFiles = setOf(stdlib),
      ownStubFrameworkDir = leafStubs,
    )
    assertEquals(":app:shared", borrowed.borrowedFrom)
    assertEquals(appCache, borrowed.cacheRoot)
    assertEquals(appStubs, borrowed.stubFrameworkDir)
    assertTrue("the lender's closure, not the leaf's classpath", borrowed.klibFiles.contains(leafKlib))
    assertEquals(3, borrowed.klibFiles.size)
    assertNotNull(borrowed.depsView)
    assertEquals(listOf("stdlib-cache"), borrowed.depsView?.list().orEmpty().sorted())
    // …and the view is what the layout hands konanc, so `-Xadd-cache` for the leaf will actually run.
    val layout = IosDynamicCacheLayout(borrowed.cacheRoot, depsView = borrowed.depsView)
    assertNull(layout.existingCacheFor("ui-components", IosCachePurpose.RELOAD))
    assertNotNull(
      "the real deps still hold it — the view hides it, nothing deletes it",
      IosDynamicCacheLayout(borrowed.cacheRoot).existingCacheFor("ui-components", IosCachePurpose.RELOAD),
    )

    val own = iosDeltaTopologyFor(
      registryDir = registry,
      ownCacheRoot = appCache,
      ownKlib = klib("a/shared2", "shared2"),
      ownKlibFiles = setOf(stdlib),
      ownStubFrameworkDir = appStubs,
    )
    assertNull(own.borrowedFrom)
    assertEquals(appCache, own.cacheRoot)
    assertEquals(setOf(stdlib), own.klibFiles)
    assertNull(own.depsView)
  }

  @Test
  fun `a klib with no readable manifest never triggers a borrow it cannot name a cache for`() {
    val registry = tmp.newFolder("registry")
    val notAKlib = tmp.newFolder("leaf", "classes", "klib")
    topology(":app:shared", tmp.newFolder("app-cache"), null, listOf(notAKlib)).writeTo(registry)
    val resolved = iosDeltaTopologyFor(
      registryDir = registry,
      ownCacheRoot = tmp.newFolder("leaf-cache"),
      ownKlib = notAKlib,
      ownKlibFiles = emptySet(),
      ownStubFrameworkDir = null,
    )
    assertNull("without a unique_name there is no cache name to hide", resolved.borrowedFrom)
  }

  // ── the borrow's own freshness ──
  //
  // Every freshness witness on this leg is about the borrower: `deltaFreshnessInputs` carries this
  // module's own klib, there is no task edge to the lender's dynamic cache, and the device's
  // `ClosureMoved` rule cannot see a relocated delta's caches (every reference is `@rpath/...` by the time
  // it ships). A lender rebuilt since the app launched is therefore caught here or nowhere.

  /** `deps/<name>/bin/lib<name>.dylib`, the on-disk layout of one dependency cache. */
  private fun cache(cacheRoot: File, name: String, stampMillis: Long): File {
    val bin = File(cacheRoot, "${IosDynamicCacheLayout.DEPS_DIR}/$name/bin").apply { mkdirs() }
    return File(bin, "lib$name.dylib").apply {
      writeText("mach-o")
      assertTrue(setLastModified(stampMillis))
    }
  }

  @Test
  fun `the lender's cache stamp is the NEWEST cache image, and 0 when there is nothing to read`() {
    val cacheRoot = tmp.newFolder("lender-cache")
    val t = topology(":app:shared", cacheRoot, klibs = listOf(klib("k/s", "shared")))
    assertEquals("no deps tree at all is not a stamp", 0L, t.newestCacheStampMillis())
    cache(cacheRoot, "androidx.collection:collection-cache", 4_000_000L)
    cache(cacheRoot, "io.ktor:ktor-client-core-cache", 6_000_000L)
    cache(cacheRoot, "AboutLibraries:aboutlibraries-core-cache", 5_000_000L)
    assertEquals("the newest of them, whatever order they are listed in", 6_000_000L, t.newestCacheStampMillis())
  }

  @Test
  fun `an unfamiliar cache entry degrades to a COARSER witness, never to a silent zero`() {
    val cacheRoot = tmp.newFolder("lender-odd")
    val t = topology(":app:shared", cacheRoot, klibs = listOf(klib("k/s2", "shared")))
    val odd = File(cacheRoot, "${IosDynamicCacheLayout.DEPS_DIR}/weird-cache").apply { mkdirs() }
    assertTrue(odd.setLastModified(7_000_000L))
    assertEquals("the entry's own mtime stands in for the image it does not hold", 7_000_000L, t.newestCacheStampMillis())
  }

  @Test
  fun `a lender rebuilt AFTER the app process started may not be borrowed from`() {
    val refusal = iosBorrowedTopologyStaleOrNull(":app:shared", newestCacheStampMillis = 5_001L, appLaunchStampMillis = 5_000L)
    assertNotNull("a cache the running process cannot contain may not be compiled against", refusal)
    assertTrue("it must name the lender — got: $refusal", ":app:shared" in refusal!!)
    assertTrue("…and both clocks — got: $refusal", "5001" in refusal && "5000" in refusal)
    assertTrue("…and the remedy — got: $refusal", "elaunch the app" in refusal)
    assertTrue(
      "it rides the diagnostic-note head, which the IDE streams but never picks as a failure reason",
      refusal.startsWith(IOS_DIAGNOSTIC_NOTE_HEAD),
    )
  }

  @Test
  fun `NO OVER-REFUSAL — a cache older than the launch, a tie, and a missing clock all borrow`() {
    // The ordinary flow: caches built, then the app linked and launched, and a reload moves nothing
    // under `deps/`. This must always stay a borrow.
    assertNull("built before the app started — it IS inside the running process", iosBorrowedTopologyStaleOrNull(":a", 4_000L, 9_000L))
    assertNull("a tie is not proof of exclusion, and coarse mtimes make ties ordinary", iosBorrowedTopologyStaleOrNull(":a", 5_000L, 5_000L))
    assertNull("an unstattable cache tree is missing information, not staleness", iosBorrowedTopologyStaleOrNull(":a", 0L, 9_000L))
    assertNull("an app with neither startup file cannot date itself", iosBorrowedTopologyStaleOrNull(":a", 9_000L, 0L))
  }

  @Test
  fun `the topology decision carries the refusal, and only ever for a BORROWED one`() {
    val registry = tmp.newFolder("registry-fresh")
    val lenderCache = tmp.newFolder("lender-cache-2")
    val mine = klib("k/mine", "ui-components")
    topology(":app:shared", lenderCache, klibs = listOf(klib("k/theirs", "shared"), mine)).writeTo(registry)
    cache(lenderCache, "androidx.collection:collection-cache", 8_000_000L)

    val stale = iosDeltaTopologyFor(
      registryDir = registry,
      ownCacheRoot = tmp.newFolder("own-cache-stale"),
      ownKlib = mine,
      ownKlibFiles = emptySet(),
      ownStubFrameworkDir = null,
      appLaunchStamp = 7_000_000L, // the app started before the lender was rebuilt
    )
    assertEquals(":app:shared", stale.borrowedFrom)
    assertNotNull("the borrow is identified, then refused — got: ${stale.borrowRefusal}", stale.borrowRefusal)

    val fresh = iosDeltaTopologyFor(
      registryDir = registry,
      ownCacheRoot = tmp.newFolder("own-cache-fresh"),
      ownKlib = mine,
      ownKlibFiles = emptySet(),
      ownStubFrameworkDir = null,
      appLaunchStamp = 9_000_000L, // relaunched since
    )
    assertEquals(":app:shared", fresh.borrowedFrom)
    assertNull("the healthy borrow must survive untouched", fresh.borrowRefusal)

    // A module with its own topology is never judged against this clock: its closure is rebuilt by the
    // same invocation that is about to use it.
    val own = iosDeltaTopologyFor(
      registryDir = registry,
      ownCacheRoot = lenderCache,
      ownKlib = mine,
      ownKlibFiles = emptySet(),
      ownStubFrameworkDir = null,
      appLaunchStamp = 1L,
    )
    assertNull("own topology", own.borrowedFrom)
    assertNull("…and therefore no borrow refusal, however old its caches look", own.borrowRefusal)
  }

  @Test
  fun `the borrowed note names the lender and what to rebuild`() {
    val note = iosBorrowedTopologyNote(":app:shared")
    assertTrue("it must name the lender — got: $note", ":app:shared" in note)
    assertTrue("…and say what to do when it stops applying — got: $note", "rebuild :app:shared" in note)
    assertFalse("it must not read as a failure — got: $note", "error" in note.lowercase())
  }
}
