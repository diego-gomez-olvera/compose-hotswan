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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.IosCacheRelocation.MachOImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `install_name` relocation for the dynamic-cache closure and for a reload delta. */
class IosCacheRelocationTest {

  private val build = "/Users/dev/build/hotswan-caches"
  private val runtimeCache = "libandroidx.compose.runtime:runtime-cache.dylib"
  private val stdlibCache = "libstdlib-cache.dylib"
  private val appCache = "libExampleApp.app:shared-cache.dylib"
  private val names = setOf(runtimeCache, stdlibCache, appCache)

  private fun cachePath(name: String) = "$build/${name.removePrefix("lib").removeSuffix(".dylib")}/bin/$name"

  @Test
  fun `a cache dylib gets an rpath id and rpath references to its siblings`() {
    val image = MachOImage(
      path = cachePath(runtimeCache),
      installName = cachePath(runtimeCache),
      loadCommands = listOf(
        cachePath(runtimeCache), // self-reference, carried by LC_ID_DYLIB
        cachePath(stdlibCache),
        "/usr/lib/libSystem.B.dylib",
        "/System/Library/Frameworks/Foundation.framework/Foundation",
      ),
    )
    val call = IosCacheRelocation.relocate(image, names)!!
    assertEquals(
      listOf(
        "-id",
        "@rpath/hotswan-caches/$runtimeCache",
        "-change",
        cachePath(stdlibCache),
        "@rpath/hotswan-caches/$stdlibCache",
      ),
      call.arguments,
    )
    assertEquals(image.path, call.image)
    assertEquals(
      listOf("install_name_tool") + call.arguments + image.path,
      call.commandLine(),
    )
  }

  @Test
  fun `system libraries are never rewritten`() {
    val image = MachOImage(
      path = cachePath(stdlibCache),
      installName = cachePath(stdlibCache),
      loadCommands = listOf("/usr/lib/libc++.1.dylib", "/usr/lib/libobjc.A.dylib"),
    )
    val call = IosCacheRelocation.relocate(image, names)!!
    assertTrue(call.arguments.none { it.startsWith("/usr/lib") })
    assertEquals(listOf("-id", "@rpath/hotswan-caches/$stdlibCache"), call.arguments)
  }

  @Test
  fun `an already-relative reference is left alone`() {
    val image = MachOImage(
      path = cachePath(runtimeCache),
      installName = "@rpath/hotswan-caches/$runtimeCache",
      loadCommands = listOf(
        "@rpath/hotswan-caches/$stdlibCache",
        "@loader_path/Frameworks/x.dylib",
        "@executable_path/Frameworks/y.dylib",
      ),
    )
    assertNull("nothing to do must not exec install_name_tool", IosCacheRelocation.relocate(image, names))
  }

  @Test
  fun `the framework keeps its own identity but its cache references are rewritten`() {
    val framework = MachOImage(
      path = "/Users/dev/App.app/Frameworks/shared.framework/shared",
      installName = "@rpath/shared.framework/shared",
      loadCommands = listOf(cachePath(appCache), cachePath(runtimeCache)),
    )
    val call = IosCacheRelocation.relocate(framework, names, rewriteInstallName = false)!!
    assertTrue("the framework's own install_name must survive", call.arguments.none { it == "-id" })
    // two rewrites, each `-change <old> <new>`
    assertEquals(2, call.arguments.count { it == "-change" })
    assertEquals(6, call.arguments.size)
    assertTrue(call.arguments.contains("@rpath/hotswan-caches/$appCache"))
    assertTrue(call.arguments.contains("@rpath/hotswan-caches/$runtimeCache"))
  }

  @Test
  fun `a reload delta is relocated exactly like a cache dylib`() {
    // Skipping this loads a second copy of the whole Kotlin world (+131 images)
    // and the first call into the delta kills the process.
    val delta = MachOImage(
      path = "$build/../reload/shared-per-file-cache/com.example.app.1a2b3c/bin/libcom.example.app.1a2b3c.dylib",
      installName = "$build/../reload/shared-per-file-cache/com.example.app.1a2b3c/bin/libcom.example.app.1a2b3c.dylib",
      loadCommands = listOf(cachePath(appCache), cachePath(runtimeCache), cachePath(stdlibCache)),
    )
    val call = IosCacheRelocation.relocate(delta, names)!!
    assertEquals("-id", call.arguments[0])
    assertEquals("@rpath/hotswan-caches/libcom.example.app.1a2b3c.dylib", call.arguments[1])
    assertEquals(3, call.arguments.count { it == "-change" })
    assertTrue(IosCacheRelocation.residualBuildDirectoryReferences(delta, names).size == 3)
  }

  @Test
  fun `relocateAll skips images that need nothing and honours keepsOwnIdentity`() {
    val clean = MachOImage("/x/clean.dylib", "@rpath/hotswan-caches/clean.dylib", emptyList())
    val fw = MachOImage("/x/shared", "@rpath/shared.framework/shared", listOf(cachePath(stdlibCache)))
    val cache = MachOImage(cachePath(stdlibCache), cachePath(stdlibCache), emptyList())
    val calls = IosCacheRelocation.relocateAll(
      images = listOf(clean, fw, cache),
      cacheBasenames = names,
      keepsOwnIdentity = setOf("shared"),
    )
    assertEquals(2, calls.size)
    assertTrue(calls.none { it.image == clean.path })
    assertTrue(calls.first { it.image == fw.path }.arguments.none { it == "-id" })
    assertTrue(calls.first { it.image == cache.path }.arguments.contains("-id"))
  }

  @Test
  fun `residual build-directory references are what packaging must assert away`() {
    val relocated = MachOImage(
      path = cachePath(runtimeCache),
      installName = "@rpath/hotswan-caches/$runtimeCache",
      loadCommands = listOf("@rpath/hotswan-caches/$stdlibCache", "/usr/lib/libSystem.B.dylib"),
    )
    assertEquals(emptyList<String>(), IosCacheRelocation.residualBuildDirectoryReferences(relocated, names))
  }

  @Test
  fun `rpathReference uses the bundle-relative subdirectory`() {
    assertEquals("@rpath/hotswan-caches/a.dylib", IosCacheRelocation.rpathReference("a.dylib"))
    assertEquals("@rpath/kc/a.dylib", IosCacheRelocation.rpathReference("a.dylib", "kc"))
  }

  // ══ The delivered reload framework ═══════════════════════════════════════════════════════════════

  /**
   * A reload framework linked shared-world: `LC_ID_DYLIB` already `@rpath/<name>.framework/<name>`,
   * 101 absolute references into the dynamic cache, and system libraries beside them.
   */
  private fun reloadFrameworkImage(name: String = "hotswanreload1789908835") = MachOImage(
    path = "/Users/x/Documents/.stg_$name.framework/$name",
    installName = "@rpath/$name.framework/$name",
    loadCommands = listOf(
      cachePath(stdlibCache),
      cachePath(runtimeCache),
      "/usr/lib/libSystem.B.dylib",
      "/System/Library/Frameworks/UIKit.framework/UIKit",
    ),
  )

  @Test
  fun `a delivered reload framework keeps its own identity and rewrites only the caches`() {
    val name = "hotswanreload1789908835"
    val call = IosCacheRelocation.relocate(
      image = reloadFrameworkImage(name),
      cacheBasenames = names,
      rewriteInstallName = false,
    )!!
    // The identity is not touched. A reload framework is not a cache dylib: it ships as
    // `@rpath/<name>.framework/<name>` and lives in the app's Documents, so an `-id` pointing at
    // `@rpath/hotswan-caches/<name>` would name a directory it is never in.
    assertTrue("the framework's own identity must survive: ${call.arguments}", "-id" !in call.arguments)
    assertEquals(
      listOf(
        "-change",
        cachePath(stdlibCache),
        "@rpath/hotswan-caches/$stdlibCache",
        "-change",
        cachePath(runtimeCache),
        "@rpath/hotswan-caches/$runtimeCache",
      ),
      call.arguments,
    )
    // The name set comes from the cache directory rather than from the image because
    // `isAbsoluteBuildPath` is true of a system library too: a set built from "every absolute
    // reference" would rewrite UIKit and libSystem to `@rpath/hotswan-caches/…`.
    assertTrue(
      "no system library may be rewritten: ${call.arguments}",
      call.arguments.none { it.startsWith("/usr/") || it.startsWith("/System/") },
    )
  }

  @Test
  fun `an unrelocated delivered framework is exactly what residualBuildDirectoryReferences reports`() {
    // This is the crash, as a value. Two references still pointing into the build directory are two
    // extra copies of the Kotlin world at runtime: duplicate cache images mapped at once, and a SIGSEGV
    // in CallInitGlobalPossiblyLock.
    val residual = IosCacheRelocation.residualBuildDirectoryReferences(reloadFrameworkImage(), names)
    assertEquals(listOf(cachePath(stdlibCache), cachePath(runtimeCache)), residual)
    // …and after the rewrite there is nothing left to load a second world from.
    val relocated = reloadFrameworkImage().copy(
      loadCommands = listOf(
        "@rpath/hotswan-caches/$stdlibCache",
        "@rpath/hotswan-caches/$runtimeCache",
        "/usr/lib/libSystem.B.dylib",
        "/System/Library/Frameworks/UIKit.framework/UIKit",
      ),
    )
    assertEquals(emptyList<String>(), IosCacheRelocation.residualBuildDirectoryReferences(relocated, names))
  }

  @Test
  fun `the delivery path relocates the staged bundle BEFORE it is published`() {
    // Registration is not reachability. The relocation exists and is correct above; this pins that the
    // reload task actually calls it, on the staged bundle, before the rename that makes the bundle
    // visible to the container's poll. Reversed, the container could dlopen an unrelocated framework.
    val src = taskSource()
    val copy = src.indexOf("sourceFramework.copyRecursively(staging, overwrite = true)")
    val reloc = src.indexOf("iosRelocateDeliveredFrameworkNow(staging, base)")
    val rename = src.indexOf("staging.renameTo(destination)")
    assertTrue("the copy must still exist", copy > 0)
    assertTrue("the delivery must relocate the staged bundle", reloc > 0)
    assertTrue("the publish must still exist", rename > 0)
    assertTrue("relocation goes AFTER the copy and BEFORE the publish", copy < reloc && reloc < rename)
    // `base`, never `staging.name`. The staging directory is prefixed (`.stg_<base>.framework`), so
    // deriving the binary name from the bundle reads a file that does not exist and returns a
    // confident 0 rewrites, the silent version of the crash above.
    assertTrue(
      "the Mach-O name must be the reload base name, not the staging directory's",
      "iosRelocateDeliveredFrameworkNow(staging, staging.name)" !in src,
    )
  }

  private fun taskSource(): String {
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (prefix in listOf("src/main/kotlin", "interpreter-compiler-gradle/src/main/kotlin")) {
        java.io.File(dir, "$prefix/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadIosTask.kt")
          .takeIf { it.isFile }?.let { return it.readText() }
      }
      dir = dir.parentFile
    }
    throw AssertionError("HotReloadIosTask.kt not found from user.dir=${System.getProperty("user.dir")}")
  }
}
