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
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import org.objectweb.asm.Opcodes
import java.io.BufferedOutputStream
import java.util.TreeSet
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.zip.Deflater

/**
 * AGP `ScopedArtifacts.Scope.PROJECT` `ScopedArtifact.CLASSES` transform: receives the variant's compiled project
 * classes (jars and directories) and rewrites the merged stream before DEX:
 *
 *  1. Strips `*_INTERP.class`. The `Foo_INTERP` siblings the IR plugin emits are dead weight in the APK: the
 *     runtime reads their bytes (renamed to the original FQN) via the IDE push path and never loads them as JVM
 *     classes. Dropping them also removes their R8 surface. Genuine-sibling guard (as in `BytecodeExtractorTask`):
 *     `Foo_INTERP.class` is dropped only when `Foo.class` is also in the stream; a hand-written `…_INTERP` class
 *     with no matching owner is kept.
 *  2. Substitutes coroutine-impl subclasses with their shim-rewritten versions. When [coroutineShimDir]
 *     ([SuspendLambdaShimRewriteTask]'s `rewrittenOutputDir`) holds a `<internalName>.class`, that copy (whose
 *     `invokeSuspend`/`create`/`invoke` bodies dispatch through `Interpreter.dispatch`) replaces the original in
 *     the APK. The original state machine is what the runtime registers in its `ClassTable`, so the coroutine
 *     resumes through the interpreter and the lambda is hot-reloadable.
 *  3. Rewrites the hoisted `@Composable` lambda bodies of `ComposableSingletons$<File>Kt` to dispatch stubs.
 *
 * `_INTERP`-nested classes with a real ART superclass are renamed and kept instead of stripped (see `consider`).
 * That carve-out has a JVM/desktop twin, [RestoreNestedInterpClassesTask], because this transform runs only on an
 * AGP variant (`AndroidVariantWiring.wireClassTransform`). Both read one predicate set,
 * [ClassFileAsmUtils.CARRIER_ELIGIBLE_ART_SUPERS], and one rename helper, [ClassFileAsmUtils.renameClass]; change
 * them together.
 *
 * Gated by [dispatchRewriteEnabled]: when off, the transform is an identity copy (kept registered so the artifact
 * wiring is stable). Deterministic: entries are written in sorted order with a fixed compression level and
 * entry timestamps.
 *
 * A directory-to-jar transform is required rather than `instrumentation.transformClassesWith(...)`: the AGP
 * `AsmClassVisitorFactory` API can only modify classes one at a time; it cannot remove or add a class.
 */
@DisableCachingByDefault(because = "Mostly copies the variant's classes into one jar, so a cache entry would be as large as its inputs")
public abstract class HotswanClassTransformTask : DefaultTask() {

  /** Input project-classes jars (from AGP `toTransform(ScopedArtifact.CLASSES, …)`). */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val inputJars: ListProperty<RegularFile>

  /** Input project-classes directories (from AGP `toTransform(ScopedArtifact.CLASSES, …)`). */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val inputDirs: ListProperty<org.gradle.api.file.Directory>

  /**
   * The [SuspendLambdaShimRewriteTask] `rewrittenOutputDir` for this variant: rewritten coroutine-impl subclasses
   * keyed by internal-name path. Empty or absent when the shim rewrite is off or there are no suspend lambdas.
   */
  @get:InputDirectory
  @get:Optional
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val coroutineShimDir: DirectoryProperty

  /** Kill switch, mirroring `InterpreterExtension.dispatchRewriteEnabled`. */
  @get:Input
  public abstract val dispatchRewriteEnabled: Property<Boolean>

  /** The single output jar AGP feeds into DEX. */
  @get:OutputFile
  public abstract val outputJar: RegularFileProperty

  @TaskAction
  internal fun transform() {
    val out = outputJar.get().asFile
    out.parentFile?.mkdirs()

    val enabled = dispatchRewriteEnabled.get()
    val shimRoot = coroutineShimDir.orNull?.asFile?.takeIf { it.isDirectory }

    // Every class/resource entry across all inputs, keyed by entry path. Last writer wins on a collision
    // (not expected for project classes); the final entry set is sorted before writing.
    val collected = LinkedHashMap<String, ByteArray>()
    // For the owner stubs added after pass 2: each user class's `_INTERP` sibling methods (name + desc to access
    // flags), and the static methods of that user class the kept `_INTERP`-nested classes call. Sorted, so the stubs'
    // order in the user class does not follow the order the inputs list the kept classes in.
    val siblingMethods = HashMap<String, Map<String, Int>>()
    val ownerStaticCalls = HashMap<String, TreeSet<String>>()

    // Two passes: collect all entry paths first so the `_INTERP` strip can be a genuine-sibling check, then
    // materialize bytes.
    val allEntryPaths = HashSet<String>()
    fun normalizePath(path: String) = path.replace('\\', '/')

    fun consider(path: String, readBytes: () -> ByteArray) {
      val normalized = normalizePath(path)
      if (enabled && normalized.endsWith(".class")) {
        // Strip the `_INTERP` sibling and any class generated inside its deep-copied body (e.g. an anonymous
        // `@Composable` lambda `Foo_INTERP$Bar$1.class`); the runtime gets all of them as IDE-pushed bytes renamed
        // to `Foo`/`Foo$_INTERP$Bar$1`. Genuine-sibling guard: drop only when the outermost user class is in the
        // stream. Uses `ClassFileAsmUtils.INTERP_SUFFIX`: `BytecodeExtractorTask`'s configurable
        // `interpClassSuffix` is not threaded here (both default to `_INTERP`); add an `@Input` if that changes.
        val internalName = normalized.removeSuffix(".class")
        val userEq = ClassFileAsmUtils.userEquivalentOfInterpClass(internalName)
        if (userEq != null && (userEq.substringBefore('$') + ".class") in allEntryPaths) {
          // Real-ART-instance model. A nested `_INTERP` class extending a non-trivial ART class (anything
          // outside [CARRIER_ELIGIBLE_ART_SUPERS], e.g. `AndroidLogAdapter`, `ContentProvider`) is renamed to the
          // name the interpreted body uses (`Foo$_INTERP$Bar$1`, every `Foo_INTERP` reference mapped to `Foo`)
          // and kept in the DEX. The IR rewrite replaced the original allocation in the user class with a
          // dispatch stub, so this copy is the only place the class exists. Stripping it would make the
          // interpreter fall back to an `InterpreterInstance` carrier wrapped as a `java.lang.reflect.Proxy` over
          // the parent's interfaces only, so inherited methods (like `AndroidLogAdapter.log`) would fail at the
          // first ART call. Kept, `NEW` creates a real ART instance: overridden methods still dispatch through
          // `Interpreter.dispatch`, inherited ones resolve natively. Carrier-eligible supers (`Lambda`,
          // `SuspendLambda`, `PropertyReference`, …) stay on the strip path; they have no meaningful real-instance
          // form.
          val bytes = readBytes()
          if (internalName.endsWith(INTERP_SUFFIX)) siblingMethods[userEq] = ClassFileAsmUtils.declaredMethodAccess(bytes)
          val supername = ClassFileAsmUtils.readSuperName(bytes)
          if (supername != null && supername !in CARRIER_ELIGIBLE_ART_SUPERS) {
            // Rename mapping: `Foo_INTERP` to `Foo` (the top-level prefix).
            val splitAt = internalName.commonPrefixWith(userEq).length
            val interpPrefix = internalName.substring(0, splitAt + INTERP_SUFFIX.length)
            val userPrefix = interpPrefix.removeSuffix(INTERP_SUFFIX)
            val renamed = ClassFileAsmUtils.renameClass(
              bytes = bytes,
              oldInternalName = interpPrefix,
              newInternalName = userPrefix,
            )
            val outPath = "${ClassFileAsmUtils.readInternalName(renamed)}.class"
            // Never overwrite a class the stream already holds. The shipped name keeps `_INTERP` in it, so this
            // fires only for a user class named that way; warn rather than drop it silently.
            if (outPath !in allEntryPaths && !collected.containsKey(outPath)) {
              collected[outPath] = renamed
              ownerStaticCalls.getOrPut(userPrefix) { TreeSet() } += ClassFileAsmUtils.staticCallsOnto(renamed, userPrefix)
            } else {
              logger.warn(
                "[HotSwan v2] not keeping '{}' in the DEX as '{}': the build already holds a class of that name",
                internalName,
                outPath.removeSuffix(".class"),
              )
            }
            return
          }
          // Carrier-eligible super: strip.
          return
        }
      }
      if (enabled && normalized.endsWith(".class") && shimRoot != null) {
        val internalName = normalized.removeSuffix(".class")
        val shimFile = shimRoot.resolve("$internalName.class")
        if (shimFile.isFile) {
          collected[normalized] = shimFile.readBytes()
          return
        }
      }
      val raw = readBytes()
      // Hoisted `@Composable {}` lambda bodies. A content lambda that captures nothing (`Crossfade { … }`,
      // `AnimatedContent { … }`) is hoisted by Compose into `<pkg>/ComposableSingletons$<File>Kt`, its body in a
      // `private static final …$lambda$<idx>(…)Lkotlin/Unit;` method bound to a `ComposableLambdaImpl` field via
      // `LambdaMetafactory`, at `<clinit>` through Kotlin 2.4 and in the field's getter on 2.5. When ART builds that
      // instance, the `MethodHandle` resolves against the DEX-resident class, not through `Interpreter.dispatch`, so
      // an edited body would keep running the old bytecode. Each hoisted-lambda-body method is rewritten here to an `Interpreter.dispatch` stub, mirroring
      // the in-place rewrite for user classes. The verbatim bytes still ship via `BytecodeExtractorTask` into the
      // interpreter baseline, so dispatch resolves to the original body, and a reload pushes the new class.
      if (enabled && normalized.endsWith(".class")) {
        val internalName = normalized.removeSuffix(".class")
        if (ClassFileAsmUtils.isComposableSingletonsClass(internalName)) {
          val bodyMethods = ClassFileAsmUtils.hoistedLambdaBodyMethods(raw)
          if (bodyMethods.isNotEmpty()) {
            collected[normalized] = ClassFileAsmUtils.rewriteMethodBodiesToDispatch(raw, bodyMethods)
            return
          }
        }
      }
      collected[normalized] = raw
    }

    // Pass 1: index all entry paths.
    for (jarFile in inputJars.get()) {
      JarFile(jarFile.asFile).use { jar ->
        val entries = jar.entries()
        while (entries.hasMoreElements()) {
          val e = entries.nextElement()
          if (!e.isDirectory) allEntryPaths += normalizePath(e.name)
        }
      }
    }
    for (dir in inputDirs.get()) {
      val root = dir.asFile
      if (!root.isDirectory) continue
      root.walkTopDown().filter { it.isFile }.forEach { allEntryPaths += normalizePath(it.relativeTo(root).path) }
    }
    // Pass 2: materialize (with strip and shim substitution).
    for (jarFile in inputJars.get()) {
      JarFile(jarFile.asFile).use { jar ->
        val entries = jar.entries()
        while (entries.hasMoreElements()) {
          val e = entries.nextElement()
          if (e.isDirectory) continue
          consider(e.name) { jar.getInputStream(e).use { it.readBytes() } }
        }
      }
    }
    for (dir in inputDirs.get()) {
      val root = dir.asFile
      if (!root.isDirectory) continue
      root.walkTopDown().filter { it.isFile }.forEach { f ->
        consider(f.relativeTo(root).path) { f.readBytes() }
      }
    }

    // A kept class runs its own bytecode when ART code calls it (an SDK listener, a `TimerTask`), and the rename
    // points its calls into the sibling at the user class. Static methods only the sibling declares (the accessor
    // of a local function, `access$load$deliver`) are missing there: the user class has the twin's
    // `access$load_hotswanCompiled$deliver` instead. Give the user class a dispatch stub for each, so the call runs
    // the baseline's method.
    for ((owner, calls) in ownerStaticCalls) {
      val ownerPath = "$owner.class"
      val ownerBytes = collected[ownerPath] ?: continue
      val sibling = siblingMethods[owner] ?: continue
      val declared = ClassFileAsmUtils.declaredMethodAccess(ownerBytes).keys
      val stubs = calls.filter { it !in declared }.mapNotNull { call ->
        sibling[call]?.takeIf { it and Opcodes.ACC_STATIC != 0 }?.let { call to it }
      }.toMap()
      if (stubs.isEmpty()) continue
      collected[ownerPath] = ClassFileAsmUtils.addStaticDispatchStubs(ownerBytes, stubs)
      logger.info("[HotSwan v2] added dispatch stubs to '{}' for its kept `_INTERP` classes: {}", owner, stubs.keys)
    }

    JarOutputStream(BufferedOutputStream(out.outputStream())).use { jos ->
      jos.setLevel(Deflater.DEFAULT_COMPRESSION)
      for (path in collected.keys.sorted()) {
        val entry = JarEntry(path).apply { time = ZERO_ENTRY_TIME }
        jos.putNextEntry(entry)
        jos.write(collected.getValue(path))
        jos.closeEntry()
      }
    }

    if (enabled) {
      logger.lifecycle(
        "[HotSwan v2] transformed ${collected.size} class/resource entries " +
          "(stripped *_INTERP.class; substituted coroutine-impl shims from " +
          "${shimRoot ?: "<none>"}) → $out.",
      )
    }
  }

  internal companion object {
    /** Fixed entry timestamp for byte-deterministic jar output (Jan 1 2000). */
    private const val ZERO_ENTRY_TIME: Long = 946684800000L

    /** Mirrors `ClassFileAsmUtils.INTERP_SUFFIX` (`"_INTERP"`). */
    private const val INTERP_SUFFIX: String = "_INTERP"

    /**
     * Superclasses for which the interpreter's carrier is the correct representation (no real class needed).
     * Defined in [ClassFileAsmUtils.CARRIER_ELIGIBLE_ART_SUPERS] so this AGP leg and the JVM/desktop leg
     * ([RestoreNestedInterpClassesTask]) read one set.
     */
    private val CARRIER_ELIGIBLE_ART_SUPERS: Set<String>
      get() = ClassFileAsmUtils.CARRIER_ELIGIBLE_ART_SUPERS
  }
}
