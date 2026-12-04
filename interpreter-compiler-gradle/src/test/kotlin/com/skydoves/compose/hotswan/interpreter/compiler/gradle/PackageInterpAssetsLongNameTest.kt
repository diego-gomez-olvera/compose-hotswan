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

import com.skydoves.compose.hotswan.protocol.BaselineFileName
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A baseline class whose dotted name is over the file system's 255-byte limit is packaged, not a build failure
 * (#34: `packageDebugInterpAssets` threw `File name too long`). Both packaging tasks write the name
 * [BaselineFileName] gives, and the index keeps the real internal name, which a shortened file name no longer spells.
 */
class PackageInterpAssetsLongNameTest {

  @get:Rule val tmp = TemporaryFolder()

  private val long = "com/example/repro/ui/components/PasswordResetVerificationScreenKt\$PasswordResetVerification" +
    "ScreenContainer\$\$inlined\$callScreenLifecycleFunctions\$1\$1\$1\$wm\$ScreenLifecycleHelpersKt\$callScreen" +
    "LifecycleFunctions\$1\$1\$eventObserver\$1\$WhenMappings\$Real\$World\$Names\$Are\$Longer"
  private val short = "com/example/repro/Short"
  private val longBytes = byteArrayOf(1, 2, 3)
  private val shortBytes = byteArrayOf(4, 5)

  private fun interpDir(): File = tmp.newFolder("interp").also { root ->
    root.resolve("$long.class").apply { parentFile.mkdirs() }.writeBytes(longBytes)
    root.resolve("$short.class").apply { parentFile.mkdirs() }.writeBytes(shortBytes)
  }

  private fun assertPackaged(classesDir: File, index: File) {
    assertTrue("the fixture must be over 255 bytes", (long.replace('/', '.') + ".bytes").toByteArray().size > 255)
    val names = classesDir.listFiles().orEmpty().map { it.name }.sorted()
    assertEquals(listOf(BaselineFileName.of(long), BaselineFileName.of(short)).sorted(), names)
    assertTrue(names.all { it.toByteArray().size <= BaselineFileName.MAX_BYTES })
    assertArrayEquals(longBytes, classesDir.resolve(BaselineFileName.of(long)).readBytes())
    assertEquals("the index keeps the real names", listOf(long, short).sorted(), index.readText().lines())
  }

  @Test fun `the Android packaging task writes a shortened name and indexes the real one`() {
    val out = tmp.newFolder("out")
    val t = ProjectBuilder.builder().build().tasks
      .register("packageDebugInterpAssets", PackageInterpAssetsTask::class.java).get()
    t.interpClassDir.set(interpDir())
    t.outputDir.set(out)
    t.pack()
    assertPackaged(out.resolve(PackageInterpAssetsTask.ASSET_CLASSES_DIR), out.resolve(PackageInterpAssetsTask.INDEX_RESOURCE_PATH))
  }

  @Test fun `the desktop packaging task does the same`() {
    val out = tmp.newFolder("out")
    val t = ProjectBuilder.builder().build().tasks
      .register("packageMainInterpResources", PackageInterpAssetsTaskJvm::class.java).get()
    t.interpClassDir.set(interpDir())
    t.outputDir.set(out)
    t.pack()
    assertPackaged(out.resolve(PackageInterpAssetsTaskJvm.CLASSES_DIR), out.resolve(PackageInterpAssetsTaskJvm.INDEX_RESOURCE_PATH))
  }
}
