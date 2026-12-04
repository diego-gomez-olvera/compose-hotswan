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

import java.io.File

/**
 * Builds the command line of the resident one-file compile from the module's recorded argv
 * ([IosResidentArgv]) and nothing else.
 *
 * Each rule avoids a refusal konanc or the runtime would otherwise make later:
 *  - the unit is renamed (`<module>$hsunit`): under the module's own name it depends on itself and konanc refuses
 *    ("Cyclic dependency in library graph");
 *  - it compiles against the installed module klib (`-library` and `-friend-modules`), the one the running app's
 *    module cache was built from: konanc does not check a dependency's cache against its klib, so a mismatch is silent;
 *  - it keeps the real source paths, because a promoted file-local's exported name hashes its file's path. HotSwan's
 *    plugins would then write the module's own sidecars from a one-file view, so each is given `sidecarBuildDir`;
 *  - `-Xfragment-sources` is narrowed to the unit, so the compiler is not told about members it was not given.
 * Pure: every refusal is a [Refused] with the reason, and nothing here touches the disk.
 */
internal object IosResidentUnit {

  const val MODULE_SUFFIX: String = "\$hsunit"

  /** The option both HotSwan compiler plugins read; it must match their command-line processors. */
  const val SIDECAR_BUILD_DIR_OPTION: String = "sidecarBuildDir"

  /** The pre plugin's option naming the installed build's ids; it must match its command-line processor. */
  const val INSTALLED_IDS_OPTION: String = "installedIds"

  private val HOTSWAN_PLUGIN_IDS = listOf(
    InterpreterCompilerGradlePlugin.PRE_COMPILER_PLUGIN_ID,
    InterpreterCompilerGradlePlugin.COMPILER_PLUGIN_ID,
  )

  sealed interface Plan {
    /** [unitKlib] is where konanc puts the klib: `-o` itself under `-nopack`, `<-o>.klib` otherwise. */
    data class Compile(val argv: List<String>, val unitKlib: File) : Plan
    data class Refused(val reason: String) : Plan
  }

  /**
   * @param recorded the module's argv, as [IosResidentArgv] recorded it (no launcher, sources last)
   * @param unit the source paths to compile, each spelled exactly as [recorded] spells it
   * @param installedKlib the klib the app's module cache was built from
   * @param sidecarBuildDir where the unit's HotSwan sidecars go, in place of the module's `build/`
   * @param output where the unit klib goes
   * @param extra plugin options the caller adds (the delta's install set), appended as given
   */
  fun plan(
    recorded: List<String>,
    unit: List<String>,
    installedKlib: File,
    sidecarBuildDir: File,
    output: File,
    extra: List<String> = emptyList(),
  ): Plan {
    if (unit.isEmpty()) return Plan.Refused("no source file differs from the installed build")
    val sources = recorded.filter { isSource(it) }
    unit.firstOrNull { it !in sources }?.let {
      return Plan.Refused("${File(it).name} is not a source of the module's last compile, so its fragment is unknown")
    }
    val unitSet = unit.toHashSet()
    val out = ArrayList<String>(recorded.size)
    val hotswanPlugins = LinkedHashSet<String>()
    var moduleNamed = false
    var placed = 0
    val friends = ArrayList<String>()
    var i = 0
    while (i < recorded.size) {
      val a = recorded[i]
      when {
        isSource(a) -> {}
        a == "-o" || a == "-output" -> i++
        a.startsWith("-Xdump-perf") -> {}
        a == "-module-name" && i + 1 < recorded.size -> {
          out += a
          out += recorded[i + 1] + MODULE_SUFFIX
          moduleNamed = true
          i++
        }
        a.startsWith("-Xshort-module-name=") ->
          out += "-Xshort-module-name=" + a.removePrefix("-Xshort-module-name=") + "_hsunit"
        a.startsWith("-Xfragment-sources=") -> {
          val kept = a.removePrefix("-Xfragment-sources=").split(',').filter { it.substringAfter(':') in unitSet }
          placed += kept.size
          if (kept.isNotEmpty()) out += "-Xfragment-sources=" + kept.joinToString(",")
        }
        // KGP writes this one as two tokens; the `=` spelling is konanc's too.
        a == "-friend-modules" && i + 1 < recorded.size -> {
          friends += recorded[i + 1]
          i++
        }
        a.startsWith("-friend-modules=") -> friends += a.removePrefix("-friend-modules=")
        a == "-P" && i + 1 < recorded.size -> {
          // KGP joins some plugins' options into one `-P` with commas, so each option is judged on its own.
          val options = recorded[i + 1].split(',')
          options.mapNotNullTo(hotswanPlugins) { option -> HOTSWAN_PLUGIN_IDS.firstOrNull { option.startsWith("plugin:$it:") } }
          val kept = options.filterNot { isReplacedOption(it) || isReportDestination(it) }
          if (kept.isNotEmpty()) {
            out += a
            out += kept.joinToString(",")
          }
          i++
        }
        else -> out += a
      }
      i++
    }
    if (!moduleNamed) return Plan.Refused("the recorded argv names no -module-name, so the unit cannot be renamed")
    if (placed != unit.size) {
      return Plan.Refused("the module's fragment map places $placed of the ${unit.size} changed file(s)")
    }
    if (InterpreterCompilerGradlePlugin.COMPILER_PLUGIN_ID !in hotswanPlugins) {
      return Plan.Refused("the module's last compile did not run HotSwan's compiler plugin, which builds the delta")
    }
    out += listOf("-library", installedKlib.path)
    out += "-friend-modules=" + (friends.filter { it.isNotEmpty() } + installedKlib.path).joinToString(File.pathSeparator)
    for (id in hotswanPlugins) out += listOf("-P", "plugin:$id:$SIDECAR_BUILD_DIR_OPTION=${sidecarBuildDir.path}")
    out += extra
    out += listOf("-o", output.path)
    out += unit
    return Plan.Compile(out, if ("-nopack" in recorded) output else File(output.path + ".klib"))
  }

  /** A free argument naming a Kotlin source. `-Xfragment-sources=…` ends in `.kt` too, which is why the dash matters. */
  private fun isSource(a: String): Boolean = a.endsWith(".kt") && !a.startsWith("-")

  /**
   * A plugin option naming where the compile writes a report of the whole module: a unit would overwrite it with a
   * report of one file. Compose's metrics and reports are the ones HotSwan knows of.
   */
  private fun isReportDestination(option: String): Boolean =
    option.startsWith("plugin:$COMPOSE_PLUGIN_ID:metricsDestination=") ||
      option.startsWith("plugin:$COMPOSE_PLUGIN_ID:reportsDestination=")

  private const val COMPOSE_PLUGIN_ID = "androidx.compose.compiler.plugins.kotlin"

  /** The options the unit sets itself: the delta's install and absent sets, where its sidecars go, the installed ids. */
  private fun isReplacedOption(option: String): Boolean =
    option.contains(":${IosDeltaEntry.OPTION_KEY}=") || option.contains(":${IosDeltaEntry.ABSENT_OPTION_KEY}=") ||
      option.contains(":$SIDECAR_BUILD_DIR_OPTION=") || option.contains(":$INSTALLED_IDS_OPTION=")
}
