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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.asm.ClassFileAsmUtils
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * JVM/desktop counterpart of the `_INTERP`-nested "real-instance" carve-out in [HotswanClassTransformTask].
 * Keep the two in step; they share one predicate set, [ClassFileAsmUtils.CARRIER_ELIGIBLE_ART_SUPERS].
 *
 * `ClassSplitter` replaces `Foo.bar()`'s body with an `Interpreter.dispatch(...)` stub and deep-copies the
 * original body onto the `Foo_INTERP` sibling. A local or anonymous class declared inside that body
 * (`fun bar(): Base = object : Base() { … }`) is therefore lowered out of the sibling as `Foo_INTERP$bar$1`.
 * `BytecodeExtractorTask` renames the sibling to `Foo` and that class to `Foo$_INTERP$bar$1` for the
 * interpreter baseline, so the interpreted body executes `NEW Foo$_INTERP$bar$1`, a name that without this
 * task exists only in the runtime `ClassTable`. (Not `Foo$bar$1`: the enclosing class can compile a different
 * class under that name; see `ClassFileAsmUtils.renameClass`.)
 *
 * The interpreter's `NEW` then sees the class as absent from the runtime, allocates an `InterpreterInstance`
 * carrier, and `coerceForArtBoundary` hands it to native code as a [java.lang.reflect.Proxy] over the class's
 * interfaces only (a `Proxy` cannot extend a class). Every `CHECKCAST` to the concrete supertype then fails,
 * for example:
 * ```
 * java.lang.ClassCastException: class jdk.proxy1.$Proxy7 cannot be cast to class
 *   dev.zacsweers.metrox.viewmodel.MetroViewModelFactory
 * ```
 * from `@Provides fun …(…): MetroViewModelFactory = object : MetroViewModelFactory() { … }`, where the
 * supertype is an abstract class implementing exactly one interface.
 *
 * On Android the AGP `ScopedArtifacts` transform renames `Foo_INTERP$bar$1` to `Foo$_INTERP$bar$1` and keeps
 * it in the DEX. That transform is registered only under the AGP plugin ids
 * (`AndroidVariantWiring.wireClassTransform`), so compilations without an AGP variant (Compose Desktop, any
 * plain `kotlin("jvm")` module) need this task instead.
 *
 * For every `.class` in [compiledClassDirs] (the Kotlin compile output, i.e. the pre-rename stream, the same
 * input shape the AGP transform sees):
 *  1. `ClassFileAsmUtils.userEquivalentOfInterpClass(name)` must be non-null: only `_INTERP`-derived classes
 *     are candidates.
 *  2. Genuine-sibling guard (same as `BytecodeExtractorTask` and `HotswanClassTransformTask`): the outermost
 *     user class (`userEq.substringBefore('$')`) must also be in the compile output. A hand-written
 *     `…_INTERP` class with no matching owner is the user's own and is left alone.
 *  3. Nested only. The top-level sibling `Foo_INTERP` is never restored. Its super is forced to `Object` by
 *     `ClassSplitter.buildInterpShell`, so guard 4 would already exclude it, but emitting a second
 *     `Foo.class` onto the runtime classpath would shadow the real dispatch-stub class and break the app.
 *  4. Direct superclass not in [ClassFileAsmUtils.CARRIER_ELIGIBLE_ART_SUPERS]: the same direct-super test
 *     the AGP leg uses, deliberately not a super-chain walk, so both legs agree on
 *     `X extends Y, Y extends kotlin.jvm.internal.Lambda`. A carrier-eligible super means a kotlinc-synthetic
 *     lambda / reference / continuation whose only correct representation is the `InterpreterInstance`
 *     carrier; restoring it would make the carrier's `getReceiver`/`getArity`/`invokeSuspend` emulation
 *     unreachable and break `EffectRestarter`'s identity match.
 *  5. The restored name must not already exist in the compile output: overwriting a class would be wrong.
 *     Only a user class named `…$_INTERP$…` can match, and it is reported rather than dropped silently.
 *
 * Qualifying bytes are rewritten with the same helper the AGP leg uses,
 * `ClassFileAsmUtils.renameClass(bytes, "…Foo_INTERP", "…Foo")`, which remaps the whole constant pool
 * (class header, supertypes, member owners, descriptors, inner-class attributes, `LocalVariableTable`). A
 * runtime name alias could not do this: the class's captured-outer field is typed `LFoo_INTERP;` and its
 * constructor is `(LFoo_INTERP;)V`, while the interpreted (renamed) body calls `(LFoo;)V`.
 *
 * [outputDir] is added to the JVM compilation's `output.classesDirs` by
 * `InterpreterCompilerGradlePlugin.applyToCompilation`, so the restored classes are on the runtime classpath
 * of a `run`/`hotRun`, inside the module's jar, and visible to every consumer, just as the AGP leg's renamed
 * class sits in the DEX. Deterministic and cacheable: the output directory is cleared at task start and
 * entries are written in sorted order.
 */
@CacheableTask
public abstract class RestoreNestedInterpClassesTask : DefaultTask() {

  /**
   * The Kotlin compile task's class output for this compilation: the pre-rename stream holding `Foo.class`,
   * `Foo_INTERP.class` and `Foo_INTERP$bar$1.class` side by side, the same input the AGP transform receives.
   */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val compiledClassDirs: ConfigurableFileCollection

  /** Restored, fully-renamed `.class` files at their real package paths. */
  @get:OutputDirectory
  public abstract val outputDir: DirectoryProperty

  @TaskAction
  internal fun restore() {
    val out = outputDir.get().asFile
    // A class that no longer qualifies must not linger on the runtime classpath.
    out.deleteRecursively()
    out.mkdirs()

    val roots = compiledClassDirs.files.filter { it.isDirectory }
    // Pass 1: index every class entry across all roots, so guards 2 and 5 can ask whether a name is in the
    // compile output.
    val entryNames = HashSet<String>()
    for (root in roots) {
      root.walkTopDown().filter { it.isFile && it.extension == "class" }.forEach {
        entryNames += internalNameOf(root, it)
      }
    }

    val restored = sortedMapOf<String, ByteArray>()
    for (root in roots) {
      root.walkTopDown().filter { it.isFile && it.extension == "class" }.forEach { file ->
        val internalName = internalNameOf(root, file)
        val userEq = ClassFileAsmUtils.userEquivalentOfInterpClass(internalName) ?: return@forEach
        // (2) Genuine-sibling guard: the outermost user class must exist in this compile output.
        if (userEq.substringBefore('$') !in entryNames) return@forEach
        // (3) Nested only. `emitInterpSiblings` appends the suffix to the top-level name, so a class nested
        // under a sibling contains `_INTERP$`, while the sibling itself merely ends with `_INTERP`.
        if (!internalName.contains("${ClassFileAsmUtils.INTERP_SUFFIX}$")) return@forEach
        val bytes = file.readBytes()
        // (4) The direct superclass decides carrier vs real instance, as on the AGP leg.
        val superName = ClassFileAsmUtils.readSuperName(bytes) ?: return@forEach
        if (superName in ClassFileAsmUtils.CARRIER_ELIGIBLE_ART_SUPERS) return@forEach
        // Prefix mapping, computed as `HotswanClassTransformTask` does:
        // `com/x/Foo_INTERP$bar$1` + `com/x/Foo$bar$1` renames `com/x/Foo_INTERP` to `com/x/Foo`.
        val splitAt = internalName.commonPrefixWith(userEq).length
        val interpPrefix = internalName.substring(0, splitAt + ClassFileAsmUtils.INTERP_SUFFIX.length)
        val userPrefix = interpPrefix.removeSuffix(ClassFileAsmUtils.INTERP_SUFFIX)
        if (interpPrefix == userPrefix) return@forEach // suffix not where expected: leave alone.
        val renamed = ClassFileAsmUtils.renameClass(
          bytes = bytes,
          oldInternalName = interpPrefix,
          newInternalName = userPrefix,
        )
        val restoredName = ClassFileAsmUtils.readInternalName(renamed)
        // (5) Never overwrite a class the compile output already holds.
        if (restoredName in entryNames || restoredName in restored) {
          logger.warn(
            "[HotSwan v2] JVM: not restoring '{}' as '{}': the compile output already holds a class of that name",
            internalName,
            restoredName,
          )
          return@forEach
        }
        restored[restoredName] = renamed
      }
    }

    for ((internalName, bytes) in restored) {
      val target = File(out, "$internalName.class")
      target.parentFile?.mkdirs()
      target.writeBytes(bytes)
    }

    if (restored.isNotEmpty()) {
      logger.lifecycle(
        "[HotSwan v2] JVM: restored ${restored.size} nested class(es) the dispatch rewrite left only " +
          "under their `_INTERP` name (e.g. ${restored.keys.first()}) → ${out.absolutePath}.",
      )
    }
  }

  private fun internalNameOf(root: File, file: File): String =
    file.relativeTo(root).invariantSeparatorsPath.removeSuffix(".class")
}
