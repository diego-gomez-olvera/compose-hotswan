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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The three-directory dynamic-cache layout, and the one rule that makes it mandatory:
 * `-Xadd-cache` silently no-ops when a cache for the library is already visible.
 */
class IosDynamicCacheLayoutTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  private fun layout() = IosDynamicCacheLayout(tmp.root)

  @Test
  fun `a reload view is the write target of both reload purposes, and nothing else moves`() {
    val view = tmp.newFolder("view")
    val plain = layout()
    val viewed = IosDynamicCacheLayout(tmp.root, reloadView = view)
    assertEquals(view, viewed.reload)
    assertEquals(listOf(view, plain.deps), viewed.directories(IosCachePurpose.RELOAD))
    assertEquals(listOf(view, plain.app, plain.deps), viewed.directories(IosCachePurpose.UNIT_RELOAD))
    for (purpose in listOf(IosCachePurpose.DEPS, IosCachePurpose.APP, IosCachePurpose.LINK)) {
      assertEquals(purpose.name, plain.directories(purpose), viewed.directories(purpose))
    }
    assertEquals(File(tmp.root, IosDynamicCacheLayout.RELOAD_DIR), plain.reload)
  }

  @Test
  fun `the reload path never sees the app's own monolithic cache`() {
    val l = layout()
    val reload = l.directories(IosCachePurpose.RELOAD)
    assertEquals(listOf(l.reload, l.deps), reload)
    assertTrue(
      "the app cache must never be on the reload build's cache path",
      l.app !in reload,
    )
  }

  @Test
  fun `the write target is the first cache directory for every purpose`() {
    val l = layout()
    assertEquals(l.deps, l.writeDirectory(IosCachePurpose.DEPS))
    assertEquals(l.app, l.writeDirectory(IosCachePurpose.APP))
    assertEquals(l.reload, l.writeDirectory(IosCachePurpose.RELOAD))
    for (p in IosCachePurpose.values()) {
      assertEquals(
        "the produced cache goes to the FIRST -Xcache-directory",
        l.cacheDirectoryArgs(p).first(),
        "-Xcache-directory=" + l.writeDirectory(p).path,
      )
    }
  }

  @Test
  fun `a resident unit's reload sees the app cache, since the module it depends on is only there`() {
    val l = layout()
    assertEquals(listOf(l.reload, l.app, l.deps), l.directories(IosCachePurpose.UNIT_RELOAD))
    assertEquals(l.reload, l.writeDirectory(IosCachePurpose.UNIT_RELOAD))
  }

  @Test
  fun `the app link reads the app cache and the closure, in that order`() {
    val l = layout()
    assertEquals(
      listOf("-Xcache-directory=" + l.app.path, "-Xcache-directory=" + l.deps.path),
      l.cacheDirectoryArgs(IosCachePurpose.LINK),
    )
  }

  @Test
  fun `cache directory names follow konanc's monolithic and per-file conventions`() {
    val l = layout()
    assertEquals("ExampleApp.app:shared-cache", l.cacheDirectoryName("ExampleApp.app:shared", false))
    assertEquals(
      "ExampleApp.app:shared-per-file-cache",
      l.cacheDirectoryName("ExampleApp.app:shared", true),
    )
  }

  @Test
  fun `an existing cache on the path is detected so -Xadd-cache cannot silently no-op`() {
    val l = layout()
    val name = "ExampleApp.app:shared"
    assertNull(l.existingCacheFor(name, IosCachePurpose.RELOAD))

    // the app's own monolithic cache, in the directory it belongs in
    File(l.app, l.cacheDirectoryName(name, perFile = false)).apply {
      mkdirs()
      File(this, "bin").mkdirs()
    }
    // it is visible to an APP build (which is why that build must be a no-op-free rebuild)
    assertNotNull(l.existingCacheFor(name, IosCachePurpose.APP))
    // and invisible to the RELOAD build, which is the whole point of the split
    assertNull(l.existingCacheFor(name, IosCachePurpose.RELOAD))
  }

  @Test
  fun `an empty cache directory does not count as an existing cache`() {
    val l = layout()
    File(l.reload, l.cacheDirectoryName("m", perFile = true)).mkdirs()
    assertNull(l.existingCacheFor("m", IosCachePurpose.RELOAD, perFile = true))
  }

  @Test
  fun `requireAddCacheWillRun explains the no-op instead of letting the build look green`() {
    val l = layout()
    File(l.reload, l.cacheDirectoryName("m", perFile = true)).apply {
      mkdirs()
      File(this, "bin").mkdirs()
    }
    val e = runCatching { l.requireAddCacheWillRun("m", IosCachePurpose.RELOAD, perFile = true) }
      .exceptionOrNull()
    assertNotNull("a pre-existing cache must fail the build, not no-op", e)
    assertTrue(e!!.message!!.contains("SILENTLY NO-OP"))
    assertTrue(e.message!!.contains("m"))
  }

  @Test
  fun `requireAddCacheWillRun passes on a clean reload directory`() {
    layout().requireAddCacheWillRun("m", IosCachePurpose.RELOAD, perFile = true)
  }

  @Test
  fun `addCacheArgs produces the dynamic-cache prelude a reload delta needs`() {
    val l = layout()
    val klib = tmp.newFile("shared.klib")
    val args = IosDynamicCacheLayout.addCacheArgs(
      layout = l,
      purpose = IosCachePurpose.RELOAD,
      klib = klib,
      perFile = true,
      fileToCache = IosDeltaEntry.KLIB_FILE_PATH,
    )
    assertEquals(listOf("-p", "dynamic_cache"), args.take(2))
    assertTrue(args.contains("-Xadd-cache=" + klib.path))
    assertTrue(args.contains("-Xmake-per-file-cache"))
    assertTrue(args.contains("-Xfile-to-cache=" + IosDeltaEntry.KLIB_FILE_PATH))
    assertEquals("-Xcache-directory=" + l.reload.path, args.first { it.startsWith("-Xcache-directory=") })
    assertTrue(
      "the app cache must not appear on a delta command line",
      args.none { it == "-Xcache-directory=" + l.app.path },
    )
  }

  @Test
  fun `a monolithic app cache build names app first and omits per-file flags`() {
    val l = layout()
    val klib = tmp.newFile("shared2.klib")
    val args = IosDynamicCacheLayout.addCacheArgs(l, IosCachePurpose.APP, klib)
    assertEquals("-Xcache-directory=" + l.app.path, args.first { it.startsWith("-Xcache-directory=") })
    assertTrue(args.none { it == "-Xmake-per-file-cache" })
    assertTrue(args.none { it.startsWith("-Xfile-to-cache=") })
  }

  @Test
  fun `prepare creates every directory on the purpose's path`() {
    val l = layout()
    val write = l.prepare(IosCachePurpose.RELOAD)
    assertEquals(l.reload, write)
    assertTrue(l.reload.isDirectory)
    assertTrue(l.deps.isDirectory)
  }
}
