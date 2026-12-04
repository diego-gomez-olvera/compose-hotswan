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
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class IosResidentInputsTest {

  @get:Rule val tmp = TemporaryFolder()

  @Test fun `only what can change in place is stamped, a project klib and a local Maven jar, not a cache or the stdlib`() {
    val argv = listOf(
      "-library",
      "/u/.gradle/caches/modules-2/files-2.1/g/a/1.0/abc/a.klib",
      "-library",
      "/u/.konan/kotlin-native-prebuilt-macos-aarch64-2.4.10/klib/common/stdlib",
      "-library",
      "/p/core/build/classes/kotlin/iosSimulatorArm64/main/klib/core",
      "-Xplugin=/u/.gradle/caches/modules-2/files-2.1/c/compose.jar,/u/.m2/repository/h/compiler-SNAPSHOT.jar",
      "/p/src/A.kt",
    )
    assertEquals(
      listOf("/p/core/build/classes/kotlin/iosSimulatorArm64/main/klib/core", "/u/.m2/repository/h/compiler-SNAPSHOT.jar"),
      IosResidentInputs.stampedPaths(argv),
    )
  }

  @Test fun `a klib directory rewritten under the same path reads as changed, an untouched one does not`() {
    val klib = tmp.newFolder("core").apply { File(this, "default/ir").mkdirs() }
    val ir = File(klib, "default/ir/bodies.knb").apply { writeText("v1") }
    val jar = tmp.newFile("compiler-SNAPSHOT.jar").apply { writeText("jar") }
    val recorded = IosResidentInputs.stampsOf(listOf("-library", klib.path, "-Xplugin=${jar.path}"))
    assertEquals(2, recorded.size)
    assertNull("nothing moved", IosResidentInputs.changed(recorded))
    ir.writeText("v2, longer")
    assertEquals(klib.path, IosResidentInputs.changed(recorded))
    val again = IosResidentInputs.stampsOf(listOf("-library", klib.path, "-Xplugin=${jar.path}"))
    jar.setLastModified(jar.lastModified() + 5_000)
    assertEquals("a SNAPSHOT republished over itself", jar.path, IosResidentInputs.changed(again))
    jar.delete()
    assertEquals(jar.path, IosResidentInputs.changed(again))
  }

  @Test fun `the stamps read back, and a partial file reads as absent`() {
    val stamps = mapOf("/p/a b/klib" to "0123456789abcdef0123456789abcdef", "/p/jar.jar" to "missing")
    assertEquals(stamps, IosResidentInputs.parse(IosResidentInputs.render(stamps)))
    assertNull(IosResidentInputs.parse(IosResidentInputs.render(stamps).lines().dropLast(2).joinToString("\n")))
    assertNull(IosResidentInputs.parse("not stamps"))
  }
}
