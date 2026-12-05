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

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Renders the dependency modules' exit registrars, as [HotSwanIosCrossModuleExitRegistrarsTask] last wrote them, into
 * the `-P plugin:<pre>:crossModuleExitRegistrars=<fq1>;<fq2>;...` compiler-arg tokens, or an empty list when there are
 * none or the file does not exist yet.
 *
 * Why a ValueSource: a plain `project.provider { ... }` has no producer, so the configuration cache stores it as a
 * fixed value computed at store time, before this build's aggregation ran. The cache instead serializes a
 * ValueSource's class and parameters, and [obtain] runs when the value is first queried: normally the entry compile's
 * input fingerprinting, after the aggregation task it depends on.
 *
 * Its only parameter is a file path, so a query resolves nothing. Another plugin may query it during configuration
 * (KGP hands a compilation's `freeCompilerArgs` to every framework link task, and SKIE reads those in a KGP lifecycle
 * stage). The value is then fixed for the whole build: whatever an earlier build left in the file, or nothing after a
 * clean. It also becomes a configuration-cache input, so the next build reconfigures and recompiles with the set this
 * build's task wrote. [HotSwanIosCrossModuleExitRegistrarsTask] says so when the two differ.
 */
internal abstract class CrossModuleExitRegistrarAggregationSource :
  ValueSource<List<String>, CrossModuleExitRegistrarAggregationSource.Params> {

  interface Params : ValueSourceParameters {
    /** [HotSwanIosCrossModuleExitRegistrarsTask.registrarsFile]: one fqName per line. */
    val registrarsFile: RegularFileProperty
  }

  override fun obtain(): List<String> {
    val file = parameters.registrarsFile.asFile.orNull
    val fqNames = if (file != null && file.isFile) {
      file.readLines().map { it.trim() }.filter { it.isNotEmpty() }
    } else {
      emptyList()
    }
    return InterpreterCompilerGradlePlugin.crossModuleExitRegistrarArgs(fqNames)
  }
}

/**
 * Aggregates the dependency modules' `exit-registrars.json` ([manifestFiles]; an absent, blank or malformed file
 * contributes nothing) into [registrarsFile], de-duplicated and sorted, one fqName per line.
 *
 * [manifestFiles] is a view of the iOS compile classpath, so only this task resolves it: when Gradle builds the task
 * graph and when the task runs, never while something reads the entry compile's arguments (issue #62).
 */
@DisableCachingByDefault(because = "Reads a few small files; running it is cheaper than a cache round trip")
internal abstract class HotSwanIosCrossModuleExitRegistrarsTask : DefaultTask() {

  /** The dependency modules' `exit-registrars.json` locations, existing or not. Only their contents matter. */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val manifestFiles: ConfigurableFileCollection

  @get:OutputFile
  abstract val registrarsFile: RegularFileProperty

  /**
   * The args the entry compile carries ([CrossModuleExitRegistrarAggregationSource]), read after [registrarsFile] is
   * written. Unread until then, they pick up this run's file; read during configuration by another plugin, they are
   * what that read saw, and [aggregate] reports the difference.
   */
  @get:Internal
  abstract val compileArgs: ListProperty<String>

  @TaskAction
  fun aggregate() {
    // Deterministic read order; a missing or unreadable file contributes `null`.
    val jsonContents = manifestFiles.files
      .sortedBy { it.path }
      .map { file ->
        if (file.isFile) runCatching { file.readText() }.getOrNull() else null
      }
    val fqNames = InterpreterCompilerGradlePlugin.aggregateCrossModuleExitRegistrars(jsonContents)
    val out = registrarsFile.get().asFile
    out.parentFile?.mkdirs()
    out.writeText(fqNames.joinToString(separator = "\n"))
    InterpreterCompilerGradlePlugin.staleCrossModuleExitRegistrarsWarning(
      taskPath = path,
      carried = compileArgs.orNull ?: return,
      expected = InterpreterCompilerGradlePlugin.crossModuleExitRegistrarArgs(fqNames),
    )?.let { logger.warn(it) }
  }
}
