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

import com.skydoves.compose.hotswan.protocol.Version
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The version guard compares two constants that two generator tasks write from one `VERSION_NAME`: a push states
 * `HotswanBuildConfig.VERSION` (the plugin's `compilerPluginVersion` convention) and the app reports and checks
 * `Version.LIBRARY_VERSION`. If they ever drift, every save of a matching build is refused in both directions, and no
 * other test can see it: they all put the same string on both ends.
 */
class VersionGuardContractTest {

  @Test fun `the version a push states is the version the runtime reports`() {
    assertEquals(Version.LIBRARY_VERSION, HotswanBuildConfig.VERSION)
  }

  @Test fun `every hotReload task states the plugin's own version`() {
    val code = pluginSource()
    assertTrue("the plugin's VERSION must be the generated one", code.contains("private val VERSION: String = HotswanBuildConfig.VERSION"))
    assertTrue("each reload task must state it", code.contains("task.compilerPluginVersion.convention(VERSION)"))
  }

  private fun pluginSource(): String {
    val rel = "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/InterpreterCompilerGradlePlugin.kt"
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var source: File? = null
    while (dir != null && source == null) {
      source = File(dir, rel).takeIf { it.isFile } ?: File(dir, "interpreter-compiler-gradle/$rel").takeIf { it.isFile }
      dir = dir.parentFile
    }
    assertNotNull("InterpreterCompilerGradlePlugin.kt not found from user.dir=${System.getProperty("user.dir")}", source)
    return source!!.readText()
  }
}
