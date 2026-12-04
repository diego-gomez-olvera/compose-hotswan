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

import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Issue #36: an AGP-KMP library with Android resources off has no assets source, so its baseline reaches the
 * APK only through the application's package task. Each library directory has this task's own output layout.
 */
class PackageInterpAssetsLibraryBaselineTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun task(name: String): PackageInterpAssetsTask =
    ProjectBuilder.builder().build().tasks.register(name, PackageInterpAssetsTask::class.java).get()

  private fun writeClass(root: File, internalName: String, bytes: ByteArray) {
    root.resolve("$internalName.class").apply { parentFile.mkdirs() }.writeBytes(bytes)
  }

  /** A library's own packaging, as it publishes it. */
  private fun libraryBaseline(name: String, internalName: String, bytes: ByteArray): File {
    val interp = tmp.newFolder("$name-interp")
    val userClasses = tmp.newFolder("$name-user")
    writeClass(interp, internalName, bytes)
    writeClass(userClasses, "$internalName\$Verbatim", byteArrayOf(9))
    val out = tmp.newFolder("$name-out")
    task("package${name}InterpAssets").apply {
      interpClassDir.set(interp)
      userClassesDir.set(userClasses)
      digestIndexName.set("$name-main")
      outputDir.set(out)
    }.pack()
    return out
  }

  @Test fun `an application packages the baselines of libraries with no assets of their own`() {
    val shared = libraryBaseline("shared", "demo/shared/SharedKt", byteArrayOf(1, 2))
    val ui = libraryBaseline("ui", "demo/ui/UiKt", byteArrayOf(3))
    val appInterp = tmp.newFolder("app-interp")
    writeClass(appInterp, "demo/app/MainKt", byteArrayOf(4))
    val out = tmp.newFolder("app-out")

    task("packageDebugInterpAssets").apply {
      interpClassDir.set(appInterp)
      libraryBaselines.from(shared, ui)
      outputDir.set(out)
    }.pack()

    val classes = out.resolve(PackageInterpAssetsTask.ASSET_CLASSES_DIR)
    assertEquals(
      setOf("demo.app.MainKt.bytes", "demo.shared.SharedKt.bytes", "demo.ui.UiKt.bytes"),
      classes.listFiles().orEmpty().map { it.name }.toSet(),
    )
    assertEquals(listOf<Byte>(1, 2), classes.resolve("demo.shared.SharedKt.bytes").readBytes().toList())
    assertEquals(
      "the classpath index lists every class the directory holds, for the host-JVM bootstrap",
      listOf("demo/app/MainKt", "demo/shared/SharedKt", "demo/ui/UiKt"),
      out.resolve(PackageInterpAssetsTask.INDEX_RESOURCE_PATH).readText().lines(),
    )
    assertEquals(
      "each library's install-time digests come along under its own name",
      setOf("shared-main.sha256", "ui-main.sha256"),
      out.resolve(PackageInterpAssetsTask.INSTALLED_DIGESTS_DIR).listFiles().orEmpty().map { it.name }.toSet(),
    )
  }
}
