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
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Desktop counterpart of [PackageInterpAssetsTask]: packages the interpreter baseline for a KMP `jvm()`
 * compilation.
 *
 * Same inputs and the same flattened layout ([CLASSES_DIR]`/<dotted-fqn>.bytes`), but written into a
 * `processResources` input dir instead of an AGP asset dir, so the baseline ships as classpath resources
 * that [ClasspathBytesSource][com.skydoves.compose.hotswan.interpreter.runtime.ClasspathBytesSource] reads
 * with `getResourceAsStream`.
 *
 * It also writes a plain-text [INDEX_RESOURCE_PATH] index (one JVM internal name per line): a classpath
 * resource inside a jar cannot be listed, so the desktop loader enumerates the baseline from it. An empty
 * baseline still writes an empty index.
 *
 * The path constants are duplicated from `BaselineClassNaming` because the Gradle plugin must not depend
 * on the runtime; `PackageInterpAssetsTaskJvmTest` pins them to match.
 */
@CacheableTask
public abstract class PackageInterpAssetsTaskJvm : DefaultTask() {

  /** [BytecodeExtractorTask]'s output dir for this compilation (the `_INTERP` baseline). */
  @get:InputFiles
  @get:Optional
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val interpClassDir: DirectoryProperty

  /** [SuspendLambdaShimRewriteTask.originalsOutputDir] for this compilation. */
  @get:InputFiles
  @get:Optional
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val interpCoroutineDir: DirectoryProperty

  /** Generated resources root, added to the jvm compilation's `processResources` srcDirs. */
  @get:OutputDirectory
  public abstract val outputDir: DirectoryProperty

  @TaskAction
  internal fun pack() {
    val out = outputDir.get().asFile
    // Clean prior contents so a class that stopped being rewritten doesn't linger.
    out.listFiles()?.forEach { it.deleteRecursively() }
    val classesDir = out.resolve(CLASSES_DIR).apply { mkdirs() }

    // Sorted, so the index is deterministic and the task stays cacheable.
    val internalNames = sortedSetOf<String>()
    for (root in listOfNotNull(interpClassDir.orNull?.asFile, interpCoroutineDir.orNull?.asFile)) {
      if (!root.isDirectory) continue
      root.walkTopDown()
        .filter { it.isFile && it.name.endsWith(".class") }
        .sortedBy { it.invariantSeparatorsPath }
        .forEach { classFile ->
          val relative = classFile.relativeTo(root).invariantSeparatorsPath // e.g. com/skydoves/Foo$1.class
          // `.bytes`, not `.class`: AGP java-res merges strip `.class` resources and relocators mangle
          // them. Shortened with a hash when too long for a file system; see BaselineFileName.
          classesDir.resolve(BaselineFileName.of(relative.removeSuffix(".class"))).writeBytes(classFile.readBytes())
          internalNames.add(relative.removeSuffix(".class"))
        }
    }
    // Always written: an empty baseline yields an empty index, never a stale one.
    out.resolve(INDEX_RESOURCE_PATH).writeText(internalNames.joinToString("\n"))

    logger.lifecycle(
      "[HotSwan v2] Desktop: packaged ${internalNames.size} interpreter baseline class(es) → " +
        "${classesDir.absolutePath} (+ $INDEX_RESOURCE_PATH).",
    )
  }

  internal companion object {
    /** Must match `BaselineClassNaming.CLASSES_DIR` in `:interpreter-runtime-core`. */
    const val CLASSES_DIR: String = "hotswan-v2/classes"

    /** Must match `BaselineClassNaming.INDEX_RESOURCE_PATH` in `:interpreter-runtime-core`. */
    const val INDEX_RESOURCE_PATH: String = "hotswan-v2/classes.index"
  }
}
