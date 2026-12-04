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
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Resolving the klib closure a `konanc` dynamic-cache build is driven from, out of the Gradle-side
 * file set rather than out of a captured command line.
 */
class IosKlibClosureTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  /** A dir-form klib, the shape a project output and the distribution's platform libs take. */
  private fun dirKlib(name: String, uniqueName: String, vararg depends: String): File {
    val root = File(tmp.root, name).apply { mkdirs() }
    File(root, "default").mkdirs()
    File(root, "default/manifest").writeText(manifest(uniqueName, depends.toList()))
    return root
  }

  /** A zip-form `.klib`, the shape every published and cinterop library ships as. */
  private fun zipKlib(name: String, uniqueName: String, vararg depends: String): File {
    val file = File(tmp.root, name)
    file.parentFile.mkdirs()
    ZipOutputStream(file.outputStream()).use { zip ->
      zip.putNextEntry(ZipEntry("default/manifest"))
      zip.write(manifest(uniqueName, depends.toList()).toByteArray())
      zip.closeEntry()
    }
    return file
  }

  /** Real manifests escape the `:` in a maven-style unique name; `Properties` un-escapes it. */
  private fun manifest(uniqueName: String, depends: List<String>): String =
    "unique_name=${uniqueName.replace(":", "\\:")}\n" +
      "depends=${depends.joinToString(" ") { it.replace(":", "\\:") }}\n" +
      "abi_version=1.8.0\n"

  @Test
  fun `a maven-style unique name survives manifest escaping in both klib shapes`() {
    val zipped = IosKlibClosure.nodeOf(
      zipKlib("runtime.klib", "androidx.compose.runtime:runtime", "stdlib", "androidx.collection:collection"),
    )
    val onDisk = IosKlibClosure.nodeOf(dirKlib("shared", "ExampleApp.app:shared", "stdlib"))
    assertEquals("androidx.compose.runtime:runtime", zipped?.uniqueName)
    assertEquals(listOf("stdlib", "androidx.collection:collection"), zipped?.dependencies)
    assertEquals("ExampleApp.app:shared", onDisk?.uniqueName)
  }

  @Test
  fun `a classpath entry that is not a klib is skipped instead of throwing`() {
    val notAKlib = File(tmp.root, "notes.txt").apply { writeText("hello") }
    assertNull(IosKlibClosure.nodeOf(notAKlib))
    assertNull(IosKlibClosure.nodeOf(File(tmp.root, "absent")))
  }

  @Test
  fun `platform klibs enter the closure only where a manifest actually reaches one`() {
    // The Gradle side hands over every platform klib the distribution ships (281 entries for a
    // 128-library closure in a large app); caching all of them would cost several times what the
    // topology needs.
    val stdlib = dirKlib("konan/klib/common/stdlib", "stdlib")
    val used = dirKlib(
      "konan/klib/platform/ios_simulator_arm64/UIKit",
      IosKlibClosure.PLATFORM_UNIQUE_NAME_PREFIX + "UIKit",
      "stdlib",
    )
    val unused = dirKlib(
      "konan/klib/platform/ios_simulator_arm64/ARKit",
      IosKlibClosure.PLATFORM_UNIQUE_NAME_PREFIX + "ARKit",
      "stdlib",
    )
    val skiko = zipKlib("skiko.klib", "org.jetbrains.skiko:skiko", "stdlib", "${IosKlibClosure.PLATFORM_UNIQUE_NAME_PREFIX}UIKit")

    val closure = IosKlibClosure.resolve(libraries = listOf(stdlib, used, unused, skiko))

    assertTrue("${IosKlibClosure.PLATFORM_UNIQUE_NAME_PREFIX}UIKit" in closure.nodes)
    assertFalse(
      "an unreferenced platform klib must not be cached",
      "${IosKlibClosure.PLATFORM_UNIQUE_NAME_PREFIX}ARKit" in closure.nodes,
    )
    assertEquals(3, closure.size)
  }

  @Test
  fun `the app's own module is a root even though it is not on the compile classpath`() {
    val stdlib = dirKlib("konan/klib/common/stdlib", "stdlib")
    val app = dirKlib("build/klib/shared", "ExampleApp.app:shared", "stdlib")
    val closure = IosKlibClosure.resolve(libraries = listOf(stdlib), roots = listOf(app))
    assertEquals("ExampleApp.app:shared", closure.uniqueNameOf(app))
    assertEquals(setOf("stdlib", "ExampleApp.app:shared"), closure.nodes.keys)
  }

  @Test
  fun `an unreadable root is reported, not silently dropped like a non-klib library entry`() {
    // The asymmetry is the point. `libraries` is a native compile classpath: entries that are not
    // klibs at all belong there and are skipped without a word. A root is mandatory ("klibs that
    // must be in the closure whatever their kind"), so dropping one silently yields a closure that
    // looks complete and is missing the library the caller asked to cache.
    val stdlib = dirKlib("konan/klib/common/stdlib", "stdlib")
    val app = dirKlib("build/classes/kotlin/iosSimulatorArm64/main/klib/shared", "app:shared", "stdlib")
    // The canonical unreadable-root shape: the parent of a dir-form klib. `build/.../main/klib` holds
    // `<name>/default/manifest`, never `default/manifest`, so `readManifest` yields null for it.
    val parentOfKlib = app.parentFile
    assertNull(IosKlibClosure.readManifest(parentOfKlib))

    // A second, valid root is present: without it the caller's own `uniqueNameOf(app)` guard would
    // mask the drop.
    val closure = IosKlibClosure.resolve(libraries = listOf(stdlib), roots = listOf(app, parentOfKlib))

    assertEquals(listOf(parentOfKlib.absoluteFile.normalize()), closure.unreadableRoots)
    assertEquals("app:shared", closure.uniqueNameOf(app))
  }

  @Test
  fun `a well-formed closure reports no unreadable roots`() {
    val stdlib = dirKlib("konan/klib/common/stdlib", "stdlib")
    val app = dirKlib("build/klib/shared", "app:shared", "stdlib")
    // The negative control: a `libraries` entry that is not a klib still costs nothing to say, so the
    // report must stay empty for it and fire only for a root.
    val notAKlib = File(tmp.root, "resources.txt").apply { writeText("not a klib") }
    val closure = IosKlibClosure.resolve(libraries = listOf(stdlib, notAKlib), roots = listOf(app))
    assertTrue(closure.unreadableRoots.isEmpty())
  }

  @Test
  fun `caches are ordered dependencies first`() {
    val stdlib = dirKlib("konan/klib/common/stdlib", "stdlib")
    val collection = zipKlib("collection.klib", "androidx.collection:collection", "stdlib")
    val runtime = zipKlib("runtime.klib", "androidx.compose.runtime:runtime", "androidx.collection:collection")
    val order = IosKlibClosure.resolve(listOf(runtime, collection, stdlib)).topologicalOrder()
    assertTrue(order.indexOf("stdlib") < order.indexOf("androidx.collection:collection"))
    assertTrue(
      order.indexOf("androidx.collection:collection") < order.indexOf("androidx.compose.runtime:runtime"),
    )
  }

  @Test
  fun `a dependency cycle is broken instead of hanging the build`() {
    val a = zipKlib("a.klib", "a", "b")
    val b = zipKlib("b.klib", "b", "a")
    val order = IosKlibClosure.resolve(listOf(a, b)).topologicalOrder()
    assertEquals(setOf("a", "b"), order.toSet())
    assertEquals(2, order.size)
  }

  // ── dependencyLevels: the barrier the parallel cold-closure build rests on ─────────────────────────

  @Test
  fun `levels are a valid dependencies-first order, one level per depth`() {
    val stdlib = dirKlib("konan/klib/common/stdlib", "stdlib")
    val collection = zipKlib("collection.klib", "androidx.collection:collection", "stdlib")
    val runtime = zipKlib("runtime.klib", "androidx.compose.runtime:runtime", "androidx.collection:collection")
    val levels = IosKlibClosure.resolve(listOf(runtime, collection, stdlib)).dependencyLevels()

    assertEquals(
      listOf(listOf("stdlib"), listOf("androidx.collection:collection"), listOf("androidx.compose.runtime:runtime")),
      levels,
    )
  }

  @Test
  fun `independent libraries share one level — that is the whole point`() {
    // Two leaves over a common root: a real closure is mostly this shape, and building such leaves one
    // after another is what makes a serial cold-closure build slow.
    val stdlib = dirKlib("konan/klib/common/stdlib", "stdlib")
    val a = zipKlib("a.klib", "a", "stdlib")
    val b = zipKlib("b.klib", "b", "stdlib")
    val levels = IosKlibClosure.resolve(listOf(a, b, stdlib)).dependencyLevels()

    assertEquals(listOf(listOf("stdlib"), listOf("a", "b")), levels)
  }

  @Test
  fun `every name appears exactly once and the concatenation is dependencies-first`() {
    val stdlib = dirKlib("konan/klib/common/stdlib", "stdlib")
    val collection = zipKlib("collection.klib", "androidx.collection:collection", "stdlib")
    val runtime = zipKlib("runtime.klib", "androidx.compose.runtime:runtime", "androidx.collection:collection")
    val closure = IosKlibClosure.resolve(listOf(runtime, collection, stdlib))
    val flat = closure.dependencyLevels().flatten()

    assertEquals(closure.nodes.keys.size, flat.size)
    assertEquals(closure.nodes.keys, flat.toSet())
    for (name in flat) {
      for (dep in closure.nodes.getValue(name).dependencies.filter { it in closure.nodes }) {
        assertTrue("$dep must be built before $name", flat.indexOf(dep) < flat.indexOf(name))
      }
    }
  }

  @Test
  fun `a subset only waits on members of that subset`() {
    // The caller drops the app's own module, so a dependency that is not being built in this call must
    // not hold its dependents back; otherwise the walk stalls and dumps everything into the cycle
    // fallback, silently losing the ordering the caller depends on.
    //
    // The subset must contain a real edge and an out-of-subset dependency, or this test cannot tell
    // the correct answer from the stall: with a single-element subset both produce `[[x]]`.
    val stdlib = dirKlib("konan/klib/common/stdlib", "stdlib")
    val a = zipKlib("a.klib", "a", "stdlib")
    val b = zipKlib("b.klib", "b", "a", "stdlib")
    val closure = IosKlibClosure.resolve(listOf(b, a, stdlib))

    // `stdlib` is outside the subset, so it is ignored as a barrier; `a → b` is inside, so it is still ordered.
    assertEquals(listOf(listOf("a"), listOf("b")), closure.dependencyLevels(listOf("a", "b")))
  }

  @Test
  fun `a dependency cycle is emitted as one level instead of looping forever`() {
    val a = zipKlib("a.klib", "a", "b")
    val b = zipKlib("b.klib", "b", "a")
    val levels = IosKlibClosure.resolve(listOf(a, b)).dependencyLevels()

    assertEquals(listOf(listOf("a", "b")), levels)
  }

  @Test
  fun `the -l set is transitive, not direct — konanc rejects a partial one`() {
    // CachedBitcodeDependenciesComputer walks the whole reachable graph; a missing entry fails the
    // cache build with `Unknown library: <name>`.
    val stdlib = dirKlib("konan/klib/common/stdlib", "stdlib")
    val collection = zipKlib("collection.klib", "androidx.collection:collection", "stdlib")
    val runtime = zipKlib("runtime.klib", "androidx.compose.runtime:runtime", "androidx.collection:collection")
    val closure = IosKlibClosure.resolve(listOf(runtime, collection, stdlib))

    val transitive = closure.transitiveDependenciesOf("androidx.compose.runtime:runtime")
    assertEquals(setOf("androidx.collection:collection", "stdlib"), transitive.toSet())
    assertEquals(
      listOf("-l", collection.path, "-l", stdlib.path),
      closure.libraryArgumentsOf("androidx.compose.runtime:runtime"),
    )
    assertTrue(closure.transitiveDependenciesOf("stdlib").isEmpty())
  }

  @Test
  fun `a dependency nobody supplies is reported before konanc is ever run`() {
    val orphan = zipKlib("orphan.klib", "orphan", "nowhere:at-all")
    val missing = IosKlibClosure.missingDependencies(IosKlibClosure.resolve(listOf(orphan)))
    assertEquals(mapOf("orphan" to listOf("nowhere:at-all")), missing)
  }

  @Test
  fun `the Kotlin-Native distribution is derived from the closure, not guessed`() {
    val konan = File(tmp.root, "konan-2.4.10")
    File(konan, "bin").mkdirs()
    File(konan, "bin/konanc").writeText("#!/bin/sh\n")
    val stdlib = dirKlib("konan-2.4.10/klib/common/stdlib", "stdlib")
    val platform = dirKlib(
      "konan-2.4.10/klib/platform/ios_simulator_arm64/UIKit",
      IosKlibClosure.PLATFORM_UNIQUE_NAME_PREFIX + "UIKit",
      "stdlib",
    )
    val closure = IosKlibClosure.resolve(listOf(stdlib, platform))
    assertEquals(konan, closure.konanHome())
    assertEquals(File(konan, "bin/konanc"), IosKonanInvocation.konanCompiler(closure.konanHome()!!))
  }

  @Test
  fun `a project's own klib output never passes for a Kotlin-Native distribution`() {
    // A native project output lives at `build/classes/kotlin/<target>/main/klib/<name>`, so a naive
    // "walk up to a directory named klib" derives `.../main` and then looks for konanc inside the
    // consumer's build directory, failing with `Cannot run program .../main/bin/konanc`.
    val app = dirKlib("build/classes/kotlin/iosSimulatorArm64/main/klib/shared", "ExampleApp.app:shared")
    assertNull(IosKlibClosure.distributionRootOf(app))
    assertNull(IosKlibClosure.resolve(libraries = emptyList(), roots = listOf(app)).konanHome())
  }

  @Test
  fun `a closure with no distribution entry admits it instead of inventing a path`() {
    assertNull(IosKlibClosure.resolve(listOf(zipKlib("a.klib", "a"))).konanHome())
  }

  @Test
  fun `the live klib wins over a stale duplicate of the same unique name`() {
    val live = dirKlib("live/shared", "ExampleApp.app:shared")
    val stale = dirKlib("stale/shared", "ExampleApp.app:shared")
    val closure = IosKlibClosure.resolve(libraries = listOf(stale), roots = listOf(live))
    assertEquals(live.absoluteFile.normalize(), closure["ExampleApp.app:shared"]?.file)
  }

  @Test
  fun `cinterop archives are extracted from a zip klib and found in place in a dir klib`() {
    val zipped = File(tmp.root, "cinterop.klib")
    ZipOutputStream(zipped.outputStream()).use { zip ->
      zip.putNextEntry(ZipEntry("default/manifest"))
      zip.write(manifest("cinterop", emptyList()).toByteArray())
      zip.closeEntry()
      zip.putNextEntry(ZipEntry("targets/ios_simulator_arm64/included/libCMPUIKitUtils.a"))
      zip.write(ByteArray(8))
      zip.closeEntry()
    }
    val extracted = IosKlibClosure.includedArchives(zipped, File(tmp.root, "extract"))
    assertEquals(1, extracted.size)
    assertEquals("libCMPUIKitUtils.a", extracted.single().name)
    assertTrue(extracted.single().isFile)

    val onDisk = dirKlib("dirklib", "dirklib")
    File(onDisk, "targets/ios_simulator_arm64/included").mkdirs()
    File(onDisk, "targets/ios_simulator_arm64/included/libX.a").writeBytes(ByteArray(4))
    assertEquals(
      listOf("libX.a"),
      IosKlibClosure.includedArchives(onDisk, File(tmp.root, "extract")).map { it.name },
    )
  }

  @Test
  fun `a klib with no cinterop archives yields none`() {
    assertTrue(
      IosKlibClosure.includedArchives(zipKlib("plain.klib", "plain"), File(tmp.root, "e")).isEmpty(),
    )
    assertNotNull(IosKlibClosure.readManifest(zipKlib("plain2.klib", "plain2")))
  }
}
