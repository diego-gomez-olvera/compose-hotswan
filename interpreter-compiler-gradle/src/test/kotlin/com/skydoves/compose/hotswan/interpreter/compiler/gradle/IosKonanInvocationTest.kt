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
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The `konanc` command lines the dynamic-cache topology is built from. */
class IosKonanInvocationTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  private fun klib(name: String, uniqueName: String, vararg depends: String): File {
    val file = File(tmp.root, name)
    file.parentFile.mkdirs()
    ZipOutputStream(file.outputStream()).use { zip ->
      zip.putNextEntry(ZipEntry("default/manifest"))
      zip.write(
        (
          "unique_name=${uniqueName.replace(":", "\\:")}\n" +
            "depends=${depends.joinToString(" ") { it.replace(":", "\\:") }}\n"
          ).toByteArray(),
      )
      zip.closeEntry()
    }
    return file
  }

  private fun platformKlib(simpleName: String): File =
    klib("$simpleName.klib", IosKlibClosure.PLATFORM_UNIQUE_NAME_PREFIX + simpleName, "stdlib")

  private val konanHome get() = File(tmp.root, "konan")
  private val konanc get() = File(konanHome, "bin/konanc").path

  @Test
  fun `a Gradle target name becomes the konanc target id`() {
    assertEquals("ios_simulator_arm64", IosKonanInvocation.konanTargetName("iosSimulatorArm64"))
    assertEquals("ios_arm64", IosKonanInvocation.konanTargetName("iosArm64"))
    assertEquals("ios_x64", IosKonanInvocation.konanTargetName("iosX64"))
    assertEquals("macos_arm64", IosKonanInvocation.konanTargetName("macosArm64"))
  }

  @Test
  fun `a single cinterop archive is force-loaded and several are not`() {
    val one = File(tmp.root, "libCMPUIKitUtils.a")
    assertEquals(
      listOf("-linker-option", "-Wl,-force_load,${one.path}"),
      IosKonanInvocation.archiveLinkerArguments(listOf(one)),
    )
    // skiko ships 21 overlapping Skia archives: force-loading them all makes `ld` report tens of
    // thousands of duplicate symbols.
    val many = listOf(File(tmp.root, "a.a"), File(tmp.root, "b.a"))
    assertEquals(
      listOf("-linker-option", many[0].path, "-linker-option", many[1].path),
      IosKonanInvocation.archiveLinkerArguments(many),
    )
    assertTrue(IosKonanInvocation.archiveLinkerArguments(emptyList()).isEmpty())
  }

  @Test
  fun `a dependency cache writes into deps and reads nothing else`() {
    val stdlib = klib("stdlib.klib", "stdlib")
    val collection = klib("collection.klib", "androidx.collection:collection", "stdlib")
    val closure = IosKlibClosure.resolve(listOf(stdlib, collection))
    val layout = IosDynamicCacheLayout(tmp.root)
    val args = IosKonanInvocation.dynamicCacheArguments(
      konanHome = konanHome,
      target = "ios_simulator_arm64",
      layout = layout,
      purpose = IosCachePurpose.DEPS,
      klib = collection,
      uniqueName = "androidx.collection:collection",
      closure = closure,
    )
    assertEquals(konanc, args.first())
    assertEquals(listOf("-p", "dynamic_cache"), args.subList(1, 3))
    assertTrue("-Xadd-cache=${collection.path}" in args)
    assertEquals(
      listOf("-Xcache-directory=${layout.deps.path}"),
      args.filter { it.startsWith("-Xcache-directory=") },
    )
    assertEquals(listOf("-l", stdlib.path), args.dropWhile { it != "-l" })
    assertFalse("-Xmake-per-file-cache" in args)
  }

  @Test
  fun `the app cache writes into app and reads deps, in that order`() {
    val stdlib = klib("stdlib.klib", "stdlib")
    val app = klib("shared.klib", "ExampleApp.app:shared", "stdlib")
    val closure = IosKlibClosure.resolve(listOf(stdlib, app))
    val layout = IosDynamicCacheLayout(tmp.root)
    val args = IosKonanInvocation.dynamicCacheArguments(
      konanHome = konanHome,
      target = "ios_simulator_arm64",
      layout = layout,
      purpose = IosCachePurpose.APP,
      klib = app,
      uniqueName = "ExampleApp.app:shared",
      closure = closure,
      backendThreads = 8,
    )
    assertEquals(
      listOf("-Xcache-directory=${layout.app.path}", "-Xcache-directory=${layout.deps.path}"),
      args.filter { it.startsWith("-Xcache-directory=") },
    )
    assertTrue("-Xbackend-threads=8" in args)
  }

  @Test
  fun `a reload delta names one file and never sees the app cache`() {
    val stdlib = klib("stdlib.klib", "stdlib")
    val app = klib("shared.klib", "ExampleApp.app:shared", "stdlib")
    val closure = IosKlibClosure.resolve(listOf(stdlib, app))
    val layout = IosDynamicCacheLayout(tmp.root)
    val args = IosKonanInvocation.dynamicCacheArguments(
      konanHome = konanHome,
      target = "ios_simulator_arm64",
      layout = layout,
      purpose = IosCachePurpose.RELOAD,
      klib = app,
      uniqueName = "ExampleApp.app:shared",
      closure = closure,
      perFile = true,
      fileToCache = IosDeltaEntry.KLIB_FILE_PATH,
    )
    assertEquals(
      listOf("-Xcache-directory=${layout.reload.path}", "-Xcache-directory=${layout.deps.path}"),
      args.filter { it.startsWith("-Xcache-directory=") },
    )
    assertFalse(
      "the app's own cache on the reload path makes -Xadd-cache silently no-op",
      "-Xcache-directory=${layout.app.path}" in args,
    )
    assertTrue("-Xmake-per-file-cache" in args)
    assertTrue("-Xfile-to-cache=${IosDeltaEntry.KLIB_FILE_PATH}" in args)
  }

  @Test
  fun `every cache build leaves cross-image symbols to the flat namespace and can see the stubs`() {
    val stdlib = klib("stdlib.klib", "stdlib")
    val stubs = File(tmp.root, "stubs")
    val args = IosKonanInvocation.dynamicCacheArguments(
      konanHome = konanHome,
      target = "ios_simulator_arm64",
      layout = IosDynamicCacheLayout(tmp.root),
      purpose = IosCachePurpose.DEPS,
      klib = stdlib,
      uniqueName = "stdlib",
      closure = IosKlibClosure.resolve(listOf(stdlib)),
      stubFrameworkDir = stubs,
    )
    assertTrue("-Wl,-undefined,dynamic_lookup" in args)
    assertTrue("-F${stubs.path}" in args)
  }

  @Test
  fun `the framework is dynamic and consumes the app module instead of including it`() {
    val stdlib = klib("stdlib.klib", "stdlib")
    val runtime = klib("hotswan.klib", "com.skydoves:interpreter-runtime-ios", "stdlib")
    val uiKit = platformKlib("UIKit")
    val app = klib("shared.klib", "ExampleApp.app:shared", "stdlib", "com.skydoves:interpreter-runtime-ios")
    val closure = IosKlibClosure.resolve(listOf(stdlib, runtime, uiKit), roots = listOf(app))
    val layout = IosDynamicCacheLayout(tmp.root)
    val framework = File(tmp.root, "bin/debugFramework/shared.framework")
    val placeholder = File(tmp.root, "placeholder.kt")

    val args = IosKonanInvocation.frameworkLinkArguments(
      konanHome = konanHome,
      target = "ios_simulator_arm64",
      layout = layout,
      outputFramework = framework,
      closure = closure,
      appKlib = app,
      exportedKlibs = listOf(runtime),
      placeholderSource = placeholder,
    )

    assertEquals(listOf("-produce", "framework"), args.subList(1, 3))
    assertTrue("-output" in args)
    assertEquals(framework.path, args[args.indexOf("-output") + 1])
    assertFalse("a static framework cannot carry a cache closure", "-Xstatic-framework" in args)
    assertTrue(
      "compiling the app module in would put a SECOND copy of it in the process",
      args.none { it.startsWith("-Xinclude=") },
    )
    // the app module arrives as an ordinary cached library, and stays on the ObjC surface
    assertTrue("-library" in args)
    assertTrue(app.path in args)
    assertTrue("-Xexport-library=${app.path}" in args)
    assertTrue("-Xexport-library=${runtime.path}" in args)
    assertEquals(
      listOf("-Xcache-directory=${layout.app.path}", "-Xcache-directory=${layout.deps.path}"),
      args.filter { it.startsWith("-Xcache-directory=") },
    )
    assertEquals("the module to compile comes last", placeholder.path, args.last())
  }

  @Test
  fun `platform klibs are left to konanc's own defaults on the framework link`() {
    val stdlib = klib("stdlib.klib", "stdlib")
    val uiKit = platformKlib("UIKit")
    val app = klib("shared.klib", "ExampleApp.app:shared", "stdlib", uiKitName)
    val closure = IosKlibClosure.resolve(listOf(stdlib, uiKit), roots = listOf(app))
    assertTrue("the closure still caches it", uiKitName in closure.nodes)

    val args = IosKonanInvocation.frameworkLinkArguments(
      konanHome = konanHome,
      target = "ios_simulator_arm64",
      layout = IosDynamicCacheLayout(tmp.root),
      outputFramework = File(tmp.root, "shared.framework"),
      closure = closure,
      appKlib = app,
      placeholderSource = File(tmp.root, "placeholder.kt"),
    )
    assertFalse("konanc adds the distribution's platform libraries itself", uiKit.path in args)
    assertTrue(stdlib.path in args)
  }

  @Test
  fun `extra compiler arguments reach the link ahead of the compiled module`() {
    val stdlib = klib("stdlib.klib", "stdlib")
    val app = klib("shared.klib", "ExampleApp.app:shared", "stdlib")
    val placeholder = File(tmp.root, "placeholder.kt")
    val args = IosKonanInvocation.frameworkLinkArguments(
      konanHome = konanHome,
      target = "ios_simulator_arm64",
      layout = IosDynamicCacheLayout(tmp.root),
      outputFramework = File(tmp.root, "shared.framework"),
      closure = IosKlibClosure.resolve(listOf(stdlib), roots = listOf(app)),
      appKlib = app,
      placeholderSource = placeholder,
      extraArguments = listOf("-Xbinary=gc=cms"),
    )
    assertTrue(args.indexOf("-Xbinary=gc=cms") < args.indexOf(placeholder.path))
  }

  private val uiKitName = IosKlibClosure.PLATFORM_UNIQUE_NAME_PREFIX + "UIKit"
}
