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

import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters

/**
 * Aggregates the dependency modules' exit registrars at execution time, as a [ValueSource].
 *
 * Reads every dependency module's `exit-registrars.json` ([Params.manifestFiles]; an absent, blank or
 * malformed file contributes nothing), de-duplicates and sorts the registrar fqNames, and yields the
 * `-P plugin:<pre>:crossModuleExitRegistrars=<fq1>;<fq2>;...` compiler-arg tokens, or an empty list when
 * no dependency contributed. The parsing and rendering are the plugin companion's pure helpers; this class
 * only adds file I/O.
 *
 * Why a ValueSource: a plain `project.provider { ... }` has no producer, so the configuration cache stores
 * it as a fixed value computed at store time. On a clean build the dependency compiles have not written
 * their manifests yet, so the entry compile would miss the registrars until the next build. The cache
 * instead serializes a ValueSource's class and parameters, and [obtain] runs when the value is first
 * queried: for a provider wired only into `freeCompilerArgs`, that is the entry compile's input
 * fingerprinting at execution, after its dependency compiles have written or restored their manifests.
 * Queried only at execution, it never becomes a configuration input, so it is recomputed every build
 * without invalidating the cache.
 */
internal abstract class CrossModuleExitRegistrarAggregationSource :
  ValueSource<List<String>, CrossModuleExitRegistrarAggregationSource.Params> {

  interface Params : ValueSourceParameters {
    /** The dependency modules' `exit-registrars.json` locations, existing or not. */
    val manifestFiles: ConfigurableFileCollection
  }

  override fun obtain(): List<String> {
    // Deterministic read order; a missing or unreadable file contributes `null`.
    val jsonContents = parameters.manifestFiles.files
      .sortedBy { it.path }
      .map { file ->
        if (file.isFile) runCatching { file.readText() }.getOrNull() else null
      }
    return InterpreterCompilerGradlePlugin.crossModuleExitRegistrarArgs(
      InterpreterCompilerGradlePlugin.aggregateCrossModuleExitRegistrars(jsonContents),
    )
  }
}
