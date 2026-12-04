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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/**
 * A dynamic cache is read only by the compiler that built it. Measured on a sample app: after a switch from
 * Kotlin 2.5.0 to 2.4.10, the 2.5.0 caches still read as fresh (they compare by time against klibs the distribution
 * dates 1970), konanc 2.4.10 crashed on them, and the reload delta stayed off until a clean.
 */
class IosCacheCompilerStampTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun cacheTree(root: File) {
    for (dir in listOf("deps/lib-cache", "app/app-cache", "reload/r", "installed-klib/app")) {
      File(root, "$dir/${IosDynamicCacheDriver.CACHE_METADATA}").apply { parentFile.mkdirs() }.writeText("x")
    }
  }

  @Test fun `caches another compiler built are removed, and the new compiler is recorded`() {
    val root = tmp.newFolder("cache")
    val k250 = tmp.newFolder("kotlin-native-prebuilt-macos-aarch64-2.5.0")
    val k2410 = tmp.newFolder("kotlin-native-prebuilt-macos-aarch64-2.4.10")
    cacheTree(root)
    assertTrue("caches of unknown origin go", IosDynamicCacheDriver.invalidateCachesOfAnotherCompiler(root, k250))
    assertEquals(k250.canonicalPath, File(root, IosDynamicCacheDriver.COMPILER_STAMP).readText())

    cacheTree(root)
    assertFalse("the same compiler keeps its caches", IosDynamicCacheDriver.invalidateCachesOfAnotherCompiler(root, k250))
    assertTrue(File(root, "deps/lib-cache/${IosDynamicCacheDriver.CACHE_METADATA}").isFile)

    assertTrue("a Kotlin switch removes them", IosDynamicCacheDriver.invalidateCachesOfAnotherCompiler(root, k2410))
    for (dir in listOf("deps", "app", "reload", "installed-klib")) assertFalse(dir, File(root, dir).exists())
    assertEquals(k2410.canonicalPath, File(root, IosDynamicCacheDriver.COMPILER_STAMP).readText())
  }

  @Test fun `a reload path names another compiler's caches instead of removing them`() {
    val root = tmp.newFolder("cache")
    val k250 = tmp.newFolder("kotlin-native-prebuilt-macos-aarch64-2.5.0")
    val k2410 = tmp.newFolder("kotlin-native-prebuilt-macos-aarch64-2.4.10")
    assertEquals("no record: read as before", null, IosDynamicCacheDriver.cachesOfAnotherCompiler(root, k2410))
    cacheTree(root)
    IosDynamicCacheDriver.invalidateCachesOfAnotherCompiler(root, k250)
    assertEquals(null, IosDynamicCacheDriver.cachesOfAnotherCompiler(root, k250))
    assertEquals(k250.canonicalPath, IosDynamicCacheDriver.cachesOfAnotherCompiler(root, k2410))
  }

  @Test fun `the borrowed view is never followed into the module it borrows from`() {
    val lender = tmp.newFolder("lender")
    val lenderCache = File(lender, "deps/lib-cache/${IosDynamicCacheDriver.CACHE_METADATA}").apply {
      parentFile.mkdirs()
      writeText("x")
    }
    val root = tmp.newFolder("borrower")
    val view = File(root, BORROWED_DEPS_DIR).apply { mkdirs() }
    Files.createSymbolicLink(File(view, "lib-cache").toPath(), File(lender, "deps/lib-cache").toPath())
    cacheTree(root)

    IosDynamicCacheDriver.invalidateCachesOfAnotherCompiler(root, tmp.newFolder("konan"))

    assertTrue("the lender's cache survives", lenderCache.isFile)
    assertTrue("the view itself is left as it was", Files.isSymbolicLink(File(view, "lib-cache").toPath()))
  }
}
