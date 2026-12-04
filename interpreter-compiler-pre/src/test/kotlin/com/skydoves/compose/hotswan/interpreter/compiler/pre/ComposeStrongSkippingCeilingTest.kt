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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.CompilerConfigurationKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.net.URLClassLoader

/**
 * [ComposeStrongSkipping.read] against the real Compose registrar of the catalog Kotlin and of the newest Kotlin a
 * consumer may use. Kotlin 2.5's Compose removed `FeatureFlag.StrongSkipping` with every non-strong-skipping code
 * path, so a reader that needs the flag reported "could not read" on every 2.5 module with composables, with a warning
 * that a reload could crash.
 */
@OptIn(ExperimentalCompilerApi::class, CompilerConfiguration.Internals::class)
class ComposeStrongSkippingCeilingTest {

  @Test fun `the catalog Compose reads on by default and off when a module turns it off`() {
    val loader = loaderFor("hotswan.test.composePluginClasspath")
    val default = ComposeStrongSkipping.read(configurationWith(loader))
    assertEquals(true, default.on)
    assertNull(default.unreadable)
    // The positive control: the reader really reads the flag, or the ceiling case below proves nothing.
    val off = ComposeStrongSkipping.read(configurationWith(loader, featureFlags = listOf("-StrongSkipping")))
    assertEquals("a module that turns strong skipping off must read as off: ${off.unreadable}", false, off.on)
  }

  @Test fun `the ceiling Compose, which has no strong skipping flag, reads on`() {
    val loader = loaderFor("hotswan.test.ceilingComposePluginClasspath")
    val flag = Class.forName("androidx.compose.compiler.plugins.kotlin.FeatureFlag", false, loader)
    assertEquals(
      "arrange: the ceiling Compose must be the one without the flag, or this tests the catalog case again",
      emptyList<String>(),
      flag.fields.map { it.name }.filter { it == "StrongSkipping" },
    )
    val read = ComposeStrongSkipping.read(configurationWith(loader))
    assertEquals("unreadable: ${read.unreadable}", true, read.on)
    assertNull(read.unreadable)
  }

  private fun loaderFor(property: String): ClassLoader {
    val jars = System.getProperty(property).orEmpty().split(File.pathSeparator).filter { it.isNotBlank() }
    check(jars.isNotEmpty()) { "-D$property was not set; see interpreter-compiler-pre/build.gradle.kts" }
    return URLClassLoader(jars.map { File(it).toURI().toURL() }.toTypedArray(), javaClass.classLoader)
  }

  private fun configurationWith(loader: ClassLoader, featureFlags: List<String>? = null): CompilerConfiguration {
    val registrar = Class.forName("androidx.compose.compiler.plugins.kotlin.ComposePluginRegistrar", true, loader)
      .getConstructor().newInstance() as CompilerPluginRegistrar
    return CompilerConfiguration().apply {
      add(CompilerPluginRegistrar.COMPILER_PLUGIN_REGISTRARS, registrar)
      if (featureFlags != null) {
        val composeConfiguration = Class.forName("androidx.compose.compiler.plugins.kotlin.ComposeConfiguration", true, loader)
        val instance = composeConfiguration.getField("INSTANCE").get(null)

        @Suppress("UNCHECKED_CAST")
        val key = composeConfiguration.getMethod("getFEATURE_FLAGS").invoke(instance) as CompilerConfigurationKey<List<String>>
        put(key, featureFlags)
      }
    }
  }
}
