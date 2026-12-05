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
import com.skydoves.compose.hotswan.protocol.ClassCodeDigest
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Packages the interpreter-side baseline bytecode into a generated assets directory so it ships inside the
 * consuming APK.
 *
 * Inputs are the two side-output directories the plugin produces for a module with
 * `dispatchRewriteEnabled = true`:
 *  - [interpClassDir] = `build/hotswan-v2/interp/<variant>/`: [BytecodeExtractorTask]'s output, the
 *    `_INTERP` siblings renamed back to their user-class internal name and laid out under FQN paths, plus a
 *    `manifest.txt` (skipped here).
 *  - [interpCoroutineDir] = `build/hotswan-v2/interp-coroutine/<variant>/`:
 *    [SuspendLambdaShimRewriteTask]'s `originalsOutputDir`, the original coroutine-impl subclass bytes
 *    (`Foo$method$1 extends SuspendLambda`) whose APK copies [HotswanClassTransformTask] replaced with
 *    dispatch shims; the runtime needs the originals to interpret them.
 *
 * Every `.class` is flattened into [outputDir]`/hotswan-v2/classes/<dotted-fqn>.bytes`
 * (`com/skydoves/Foo.class` becomes `com.skydoves.Foo.bytes`). FQN-derived names are globally unique, so the
 * merged APK ends up with one flat `assets/hotswan-v2/classes/` directory that the runtime's
 * `InterpreterAssetLoader` enumerates with a single non-recursive `AssetManager.list(...)`. The on-disk name
 * is cosmetic: `ClassTable` keys on the internal name from the constant pool.
 *
 * [outputDir]'s location is assigned by AGP via
 * `variant.sources.assets.addGeneratedSourceDirectory(taskProvider, ::outputDir)`, which also wires this
 * task into the variant's asset merge. A library variant with no assets source (an AGP-KMP library with
 * Android resources off) publishes [outputDir] instead, and the application's task copies it in
 * ([libraryBaselines]).
 *
 * The verbatim user classes ([userClassesDir]) ship as digests only, under [INSTALLED_DIGESTS_DIR]. Their
 * bytes stay out of the APK (registering a DEX-resident class at install breaks its identity), but the
 * digests let the app answer "do you already hold these bytes?" so the first push after an app start does
 * not re-send every one of them.
 */
@CacheableTask
public abstract class PackageInterpAssetsTask : DefaultTask() {

  /**
   * [BytecodeExtractorTask]'s output directory for this variant. `@InputFiles` (not `@InputDirectory`) so a
   * build where the directory was not produced is treated as empty input instead of failing.
   */
  @get:InputFiles
  @get:Optional
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val interpClassDir: DirectoryProperty

  /** [SuspendLambdaShimRewriteTask.originalsOutputDir] for this variant. */
  @get:InputFiles
  @get:Optional
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val interpCoroutineDir: DirectoryProperty

  /** [BytecodeExtractorTask.extraUserClassesOutputDir] for this variant; only digested. */
  @get:InputFiles
  @get:Optional
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val userClassesDir: DirectoryProperty

  /**
   * File name of this module's digest index under [INSTALLED_DIGESTS_DIR]. Unique per module and variant
   * because AGP merges every module's assets into one directory, where a shared name would keep one module's
   * index and silently drop the rest.
   */
  @get:Input
  @get:Optional
  public abstract val digestIndexName: Property<String>

  /**
   * Other modules' baselines, each one this task's own output layout, merged into [outputDir]: for an application
   * variant, those of the libraries on its runtime classpath that have no assets source to ship them in; for a
   * variant's unit tests, those of every library on the test runtime classpath. Empty for a library's own assets.
   */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val libraryBaselines: ConfigurableFileCollection

  /**
   * Generated assets root: placed by AGP's `addGeneratedSourceDirectory`, or for a library with no assets source a
   * directory under `build/hotswan-v2/baseline/` that the application packages.
   */
  @get:OutputDirectory
  public abstract val outputDir: DirectoryProperty

  @TaskAction
  internal fun pack() {
    val out = outputDir.get().asFile
    // Clear this task's output contents (not the AGP-managed directory itself) so a class that is no longer
    // rewritten does not linger from a previous run.
    out.listFiles()?.forEach { it.deleteRecursively() }
    val classesDir = out.resolve(ASSET_CLASSES_DIR).apply { mkdirs() }

    var copied = 0
    val internalNames = sortedSetOf<String>()
    // The two roots produce disjoint internal names (`Foo` vs `Foo$method$1`); the fixed order only keeps
    // logging deterministic.
    for (root in listOfNotNull(interpClassDir.orNull?.asFile, interpCoroutineDir.orNull?.asFile)) {
      if (!root.isDirectory) continue
      root.walkTopDown()
        .filter { it.isFile && it.name.endsWith(".class") }
        .sortedBy { it.invariantSeparatorsPath }
        .forEach { classFile ->
          val internalName = classFile.relativeTo(root).invariantSeparatorsPath.removeSuffix(".class")
          // `com/skydoves/Foo` becomes `com.skydoves.Foo.bytes`, shortened with a hash when too long for a file
          // system. Not `.class`: AGP's java-res merge silently strips class files.
          classesDir.resolve(BaselineFileName.of(internalName)).writeBytes(classFile.readBytes())
          internalNames += internalName
          copied += 1
        }
    }
    val ownCount = copied
    for (library in libraryBaselines.files.filter { it.isDirectory }.sortedBy { it.invariantSeparatorsPath }) {
      library.resolve(ASSET_CLASSES_DIR).listFiles { f -> f.isFile && f.name.endsWith(BYTES_SUFFIX) }
        ?.sortedBy { it.name }
        ?.forEach { entry ->
          entry.copyTo(classesDir.resolve(entry.name), overwrite = true)
          copied += 1
        }
      library.resolve(INDEX_RESOURCE_PATH).takeIf { it.isFile }?.readLines()?.filter { it.isNotBlank() }?.let { internalNames += it }
      library.resolve(INSTALLED_DIGESTS_DIR).listFiles { f -> f.isFile }?.forEach { digest ->
        digest.copyTo(out.resolve("$INSTALLED_DIGESTS_DIR/${digest.name}"), overwrite = true)
      }
      library.resolve(RefusedDeclarations.ASSET_DIR).listFiles { f -> f.isFile }?.forEach { refused ->
        refused.copyTo(out.resolve("${RefusedDeclarations.ASSET_DIR}/${refused.name}"), overwrite = true)
      }
    }
    // The install-time copy of the module's refused declarations, which a reload compares with its own (#41).
    val refused = interpClassDir.orNull?.asFile?.resolve(RefusedDeclarations.FILE_NAME)
    val refusedName = digestIndexName.orNull?.takeIf { it.isNotBlank() }
    if (refused != null && refused.isFile && refusedName != null) {
      refused.copyTo(out.resolve("${RefusedDeclarations.ASSET_DIR}/$refusedName.txt"), overwrite = true)
    }
    // The classpath-source index (one baseline internal name per line), the same sidecar the JVM desktop
    // packaging writes. Android's AssetManager ignores it, but it makes this directory a valid classpath
    // baseline source too: the local unit-test wiring (`test<Variant>UnitTest`) puts it on the test runtime
    // classpath, and the runtime's host-JVM self-bootstrap (`ClasspathBytesSource`) enumerates this index, so
    // plain JVM unit tests over instrumented debug classes find the interpreter initialized.
    // From the class files, not the file names: a shortened name cannot be reversed.
    out.resolve(INDEX_RESOURCE_PATH).writeText(internalNames.joinToString("\n"))
    val digested = writeInstalledDigests(out)
    // No `project.*` access, for configuration-cache compatibility.
    val fromLibraries = if (copied > ownCount) " (${copied - ownCount} from other modules' baselines)" else ""
    logger.lifecycle(
      "[HotSwan v2] packaged $copied interpreter baseline class(es)$fromLibraries → " +
        "${classesDir.absolutePath} (asset path: $ASSET_CLASSES_DIR/, + $INDEX_RESOURCE_PATH), " +
        "and the install-time digests of $digested verbatim user class(es).",
    )
  }

  /**
   * Writes `internalName sha256` for every verbatim user class, sorted, and returns how many. The digest is
   * [EmittedClassFingerprint.hash] of the file's bytes, the same function the pusher uses, so an unedited
   * class matches by construction and an edited one cannot.
   *
   * Beside it, `internalName codeDigest` ([ClassCodeDigest], debug information left out) goes in a separate
   * file, so an older runtime reads the first file unchanged. The runtime treats a pushed class whose code
   * digest equals this one as already held, so a class differing only in line numbers is not re-sent.
   */
  private fun writeInstalledDigests(out: java.io.File): Int {
    val root = userClassesDir.orNull?.asFile?.takeIf { it.isDirectory } ?: return 0
    val name = digestIndexName.orNull?.takeIf { it.isNotBlank() } ?: return 0
    val lines = ArrayList<String>()
    val codeLines = ArrayList<String>()
    root.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.forEach { classFile ->
      val internalName = classFile.relativeTo(root).invariantSeparatorsPath.removeSuffix(".class")
      val bytes = classFile.readBytes()
      lines += internalName + " " + EmittedClassFingerprint.hash(bytes)
      ClassCodeDigest.of(bytes)?.let { codeLines += "$internalName $it" }
    }
    if (lines.isEmpty()) return 0
    out.resolve("$INSTALLED_DIGESTS_DIR/$name$INSTALLED_DIGESTS_SUFFIX").apply { parentFile.mkdirs() }
      .writeText(lines.sorted().joinToString("\n"))
    if (codeLines.isNotEmpty()) {
      out.resolve("$INSTALLED_DIGESTS_DIR/$name$INSTALLED_CODE_DIGESTS_SUFFIX").writeText(codeLines.sorted().joinToString("\n"))
    }
    return lines.size
  }

  internal companion object {
    /** Asset sub-path; must match `InterpreterAssetLoader.CLASSES_DIR` in `:interpreter-runtime`. */
    const val ASSET_CLASSES_DIR: String = "hotswan-v2/classes"

    /** The classpath-source index sidecar; must match `ClassBytesSource.INDEX_RESOURCE_PATH`. */
    const val INDEX_RESOURCE_PATH: String = "hotswan-v2/classes.index"

    /** Baseline entry extension, [BaselineFileName.SUFFIX]. */
    const val BYTES_SUFFIX: String = BaselineFileName.SUFFIX

    /** Digest index directory; must match `InstalledDigestIndex.DIGESTS_DIR` in `:interpreter-runtime`. */
    const val INSTALLED_DIGESTS_DIR: String = "hotswan-v2/installed-digests"

    /** Digest index extension; must match `InstalledDigestIndex.SUFFIX` in `:interpreter-runtime`. */
    const val INSTALLED_DIGESTS_SUFFIX: String = ".sha256"

    /** Code digest index extension; must match `InstalledDigestIndex.CODE_SUFFIX` in `:interpreter-runtime`. */
    const val INSTALLED_CODE_DIGESTS_SUFFIX: String = ".code"

    /**
     * One module's index name: its Gradle path plus the compilation, reduced to characters that are
     * safe in an asset name. `:app:shared` + `main` -> `app_shared-main`.
     */
    fun digestIndexNameFor(projectPath: String, compilationName: String): String =
      (projectPath.trim(':').ifEmpty { "root" } + "-" + compilationName).replace(Regex("[^A-Za-z0-9._-]"), "_")
  }
}
