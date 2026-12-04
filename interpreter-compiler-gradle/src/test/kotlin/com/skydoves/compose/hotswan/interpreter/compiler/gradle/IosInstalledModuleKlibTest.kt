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

/**
 * The klib the app's module cache was built from, kept for the resident compile with the sidecars of the same
 * compile. konanc will not notice a resident unit compiled against a different klib, so the copy must follow the
 * cache and nothing else, and a sidecar from any other compile would be just as silent.
 */
class IosInstalledModuleKlibTest {

  @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

  private fun dirKlib(name: String, body: String): File {
    val root = tmp.newFolder(name)
    File(root, "default").mkdirs()
    File(root, "default/manifest").writeText("unique_name=app\ndepends=\n")
    File(root, "default/ir.bin").writeText(body)
    return root
  }

  private fun driver(cacheRoot: File, app: File) = IosDynamicCacheDriver(
    layout = IosDynamicCacheLayout(cacheRoot),
    closure = IosKlibClosure.resolve(libraries = listOf(app), roots = listOf(app)),
    konanHome = tmp.newFolder(),
    target = "ios_simulator_arm64",
    appKlib = app,
    appUniqueName = "app",
    stubFrameworkDir = null,
    archiveExtractRoot = tmp.newFolder(),
    backendThreads = null,
    log = {},
  )

  /** The app cache as `buildAppCache` leaves it: a directory with its metadata marker, stamped [at]. */
  private fun builtCache(cacheRoot: File, at: Long) {
    val marker = File(cacheRoot, "app/app-cache/metadata.properties")
    marker.parentFile.mkdirs()
    marker.writeText("hash=x\n")
    marker.setLastModified(at)
  }

  private fun kept(cacheRoot: File): File? =
    IosDynamicCacheDriver.installedModuleKlib(IosDynamicCacheLayout(cacheRoot), "app")

  private fun keptSidecars(cacheRoot: File): File? =
    IosDynamicCacheDriver.installedModuleSidecars(IosDynamicCacheLayout(cacheRoot), "app")

  /** The module's `generated/hotswan-v2` as the compile that produced klib [tag] left it. */
  private fun sidecars(tag: String): File {
    val dir = tmp.newFolder()
    File(dir, "op-stream-manifest.json").writeText("manifest $tag")
    File(dir, "op-stream-promotion-set.json").writeText("promotion $tag")
    File(dir, "resident-argv.txt").writeText(IosResidentArgv.encode(listOf("-module-name", tag)))
    File(dir, "literal-keys").mkdirs()
    File(dir, "literal-keys/Screen.kt-abc.keys").writeText("keys $tag")
    File(dir, EXIT_REGISTRY_IDS_FILE_NAME).writeText("ids $tag")
    File(dir, "op-stream-baseline.json").writeText("session state, not a compile's")
    return dir
  }

  @Test fun `the klib the cache was built from is kept under its own name`() {
    val root = tmp.newFolder("layout")
    val app = dirKlib("shared", "v1")
    builtCache(root, at = 1_000_000L)
    driver(root, app).keepInstalledModuleKlib(sidecars("v1"))
    val copy = kept(root)
    assertNotNull("nothing was kept", copy)
    assertEquals("shared", copy!!.name)
    assertEquals("v1", File(copy, "default/ir.bin").readText())
  }

  @Test fun `the same compile's sidecars are kept with it, and session state is not`() {
    val root = tmp.newFolder("layout")
    builtCache(root, at = 1_000_000L)
    driver(root, dirKlib("shared", "v1")).keepInstalledModuleKlib(sidecars("v1"))
    val copy = keptSidecars(root)
    assertNotNull("no sidecars were kept", copy)
    assertEquals("manifest v1", File(copy, "op-stream-manifest.json").readText())
    assertEquals("promotion v1", File(copy, "op-stream-promotion-set.json").readText())
    assertEquals(listOf("-module-name", "v1"), IosResidentArgv.read(File(copy, "resident-argv.txt")))
    assertEquals("keys v1", File(copy, "literal-keys/Screen.kt-abc.keys").readText())
    // What the installed app registered: a resident instant push is checked against it, never the live copy.
    assertEquals("ids v1", File(copy, EXIT_REGISTRY_IDS_FILE_NAME).readText())
    assertTrue("the baseline is the reload task's, not the compile's", !File(copy, "op-stream-baseline.json").exists())
    assertEquals("the klib stays the one visible entry", "shared", kept(root)!!.name)
  }

  @Test fun `the snapshot stamps the libraries its argv compiled against, as they were then`() {
    val root = tmp.newFolder("layout")
    builtCache(root, at = 1_000_000L)
    val lib = tmp.newFolder("ui-components").apply {
      File(this, "default").mkdirs()
      File(this, "default/manifest").writeText("v1")
    }
    val side = sidecars("v1").apply {
      File(this, "resident-argv.txt").writeText(IosResidentArgv.encode(listOf("-library", lib.path, "/m/A.kt")))
    }
    driver(root, dirKlib("shared", "v1")).keepInstalledModuleKlib(side)
    val stamps = IosResidentInputs.parse(File(keptSidecars(root), IosResidentInputs.FILE_NAME).readText())!!
    assertEquals(setOf(lib.path), stamps.keys)
    assertEquals("nothing moved yet", null, IosResidentInputs.changed(stamps))
    File(lib, "default/manifest").writeText("v2, recompiled")
    assertEquals(lib.path, IosResidentInputs.changed(stamps))
  }

  @Test fun `the snapshot keeps the closure the caches were built over, less the module's own klib`() {
    val root = tmp.newFolder("layout")
    builtCache(root, at = 1_000_000L)
    val lib = tmp.newFolder("platform-UIKit").apply {
      File(this, "default").mkdirs()
      File(this, "default/manifest").writeText("unique_name=UIKit\ndepends=\n")
    }
    val app = dirKlib("shared", "v1").apply { File(this, "default/manifest").writeText("unique_name=app\ndepends=UIKit\n") }
    val driver = IosDynamicCacheDriver(
      layout = IosDynamicCacheLayout(root),
      closure = IosKlibClosure.resolve(libraries = listOf(app, lib), roots = listOf(app)),
      konanHome = tmp.newFolder(),
      target = "ios_simulator_arm64",
      appKlib = app,
      appUniqueName = "app",
      stubFrameworkDir = null,
      archiveExtractRoot = tmp.newFolder(),
      backendThreads = null,
      log = {},
    )
    driver.keepInstalledModuleKlib(sidecars("v1"))
    val closure = File(keptSidecars(root), IosDynamicCacheDriver.INSTALLED_CLOSURE_NAME).readLines().filter(String::isNotBlank)
    assertEquals(listOf(lib.absolutePath), closure)
  }

  @Test fun `a later compile of the module does not move the copy until the cache is rebuilt`() {
    val root = tmp.newFolder("layout")
    val app = dirKlib("shared", "v1")
    builtCache(root, at = 1_000_000L)
    driver(root, app).keepInstalledModuleKlib(sidecars("v1"))
    // A Gradle compile after the install rewrites the module's klib and sidecars; the app still runs the first cache.
    File(app, "default/ir.bin").writeText("v2")
    driver(root, app).keepInstalledModuleKlib(sidecars("v2"))
    assertEquals("the copy follows the cache, not the klib", "v1", File(kept(root)!!, "default/ir.bin").readText())
    assertEquals("manifest v1", File(keptSidecars(root)!!, "op-stream-manifest.json").readText())
    // The next Xcode build rebuilds the cache from the rewritten klib, and only then does the copy move.
    builtCache(root, at = 2_000_000L)
    driver(root, app).keepInstalledModuleKlib(sidecars("v2"))
    assertEquals("v2", File(kept(root)!!, "default/ir.bin").readText())
    assertEquals("manifest v2", File(keptSidecars(root)!!, "op-stream-manifest.json").readText())
  }

  @Test fun `a current cache with no whole snapshot takes one, and a whole one is kept as it is`() {
    // A cache is current only while its klib is older than its marker, and the cache task runs after the module
    // compile, which re-executes whenever a resident merge rewrote its declared outputs: the sidecars beside a
    // current cache are that compile's, so a current cache with no whole snapshot takes one.
    val root = tmp.newFolder("layout")
    builtCache(root, at = 1_000_000L)
    val app = dirKlib("shared", "v1")
    driver(root, app).keepInstalledModuleKlib(sidecars("v1"))
    assertEquals("manifest v1", File(keptSidecars(root)!!, "op-stream-manifest.json").readText())
    driver(root, app).keepInstalledModuleKlib(sidecars("v9"))
    assertEquals("a whole snapshot of this cache is not taken again", "manifest v1", File(keptSidecars(root)!!, "op-stream-manifest.json").readText())
  }

  @Test fun `a snapshot missing a file a newer plugin keeps, or marked stale, is taken again`() {
    val root = tmp.newFolder("layout")
    builtCache(root, at = 1_000_000L)
    val app = dirKlib("shared", "v1")
    driver(root, app).keepInstalledModuleKlib(sidecars("v1"))
    File(keptSidecars(root)!!, IosDynamicCacheDriver.INSTALLED_CLOSURE_NAME).delete()
    driver(root, app).keepInstalledModuleKlib(sidecars("v2"))
    assertEquals("an older plugin's snapshot", "manifest v2", File(keptSidecars(root)!!, "op-stream-manifest.json").readText())
    File(keptSidecars(root)!!, IosDynamicCacheDriver.INSTALLED_STALE_NAME).writeText("/p/ui-components\n")
    driver(root, app).keepInstalledModuleKlib(sidecars("v3"))
    assertEquals("a library moved since", "manifest v3", File(keptSidecars(root)!!, "op-stream-manifest.json").readText())
    assertFalse("the new snapshot is not stale", File(keptSidecars(root)!!, IosDynamicCacheDriver.INSTALLED_STALE_NAME).exists())
  }

  @Test fun `no cache, no copy`() {
    val root = tmp.newFolder("layout")
    driver(root, dirKlib("shared", "v1")).keepInstalledModuleKlib(sidecars("v1"))
    assertNull(kept(root))
  }

  @Test fun `a packed klib keeps the extension konanc reads it by`() {
    val root = tmp.newFolder("layout")
    val packed = File(tmp.newFolder("packed"), "shared.klib").apply { writeText("zip") }
    builtCache(root, at = 1_000_000L)
    driver(root, packed).keepInstalledModuleKlib(sidecars("v1"))
    assertEquals("shared.klib", kept(root)!!.name)
    assertTrue(kept(root)!!.isFile)
  }
}
