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
import java.lang.reflect.InvocationTargetException

/**
 * Whether this compile's Compose plugin runs with strong skipping; [on] is null when it could not be read, and
 * [unreadable] then says why. See [read].
 */
internal class ComposeStrongSkipping(val on: Boolean?, val unreadable: String? = null) {
  internal companion object {
    /**
     * Reads strong skipping with Compose's own classes, as its registrar computes it (feature flags, then the older
     * `strongSkipping` option where present). Uses only the class loader of this compile's Compose registrar, because the
     * configuration is keyed by key instance and another loader's copy would answer wrongly.
     *
     * It matters because the memo model assumes every capturing lambda is memoized, which holds only with strong
     * skipping (Compose's default since Kotlin 2.0.20). Without it, memoization depends on capture stability, which the
     * producer cannot infer, so sharing keys with the compiled body would promise an unknown layout.
     */
    @OptIn(ExperimentalCompilerApi::class)
    fun read(configuration: CompilerConfiguration): ComposeStrongSkipping {
      val registrar = runCatching {
        configuration.getList(CompilerPluginRegistrar.COMPILER_PLUGIN_REGISTRARS)
          .firstOrNull { it.javaClass.name == "$COMPOSE_PACKAGE.ComposePluginRegistrar" }
      }.getOrElse { return ComposeStrongSkipping(null, "the plugin registrars could not be listed: ${it.described()}") }
        ?: return ComposeStrongSkipping(null, "Compose's registrar is not among this compile's plugin registrars")
      return runCatching {
        val loader = registrar.javaClass.classLoader
        val composeConfiguration = Class.forName("$COMPOSE_PACKAGE.ComposeConfiguration", false, loader)
        val instance = composeConfiguration.getField("INSTANCE").get(null)

        @Suppress("UNCHECKED_CAST")
        fun <T> key(getter: String) =
          composeConfiguration.getMethod(getter).invoke(instance) as CompilerConfigurationKey<T>
        val flag = Class.forName("$COMPOSE_PACKAGE.FeatureFlag", false, loader)
        val strongSkipping = try {
          flag.getField("StrongSkipping").get(null)
        } catch (_: NoSuchFieldException) {
          // Kotlin 2.5's Compose removed the flag along with every non-strong-skipping code path: always on.
          return@runCatching ComposeStrongSkipping(true)
        }
        val flags = Class.forName("$COMPOSE_PACKAGE.FeatureFlags", false, loader)
        val state = flags.getConstructor(List::class.java)
          .newInstance(configuration.get(key<List<String>>("getFEATURE_FLAGS")).orEmpty())
        val legacyKey = runCatching { key<Boolean>("getSTRONG_SKIPPING_ENABLED_KEY") }.getOrNull()
        val legacy = legacyKey?.let { configuration.get(it) }
          ?: flag.getMethod("getDefault").invoke(strongSkipping) as Boolean
        flags.getMethod("setFeature", flag, Boolean::class.javaPrimitiveType).invoke(state, strongSkipping, legacy)
        ComposeStrongSkipping(flags.getMethod("isEnabled", flag).invoke(state, strongSkipping) as Boolean)
      }.getOrElse { ComposeStrongSkipping(null, it.described()) }
    }
  }
}

private fun Throwable.described(): String =
  ((this as? InvocationTargetException)?.targetException ?: this).let { "${it.javaClass.simpleName}: ${it.message}" }

private const val COMPOSE_PACKAGE = "androidx.compose.compiler.plugins.kotlin"
