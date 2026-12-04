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
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FrameNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.LineNumberNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode

/**
 * Verification gate for the `@Composable` sibling copy (companion to [VerifySuspendShimRewriteTask]).
 *
 * `@Composable` function bodies are rewritten to `Interpreter.dispatch(...)` stubs and the originals are
 * deep-copied into `_INTERP` siblings. A regression (for example re-adding a `$composer`-parameter skip to
 * `ClassSplitter.shouldRewrite`) would make `@Composable` functions native again while the APK still builds.
 * This gate checks the consumer's compile output and the extracted `_INTERP` siblings:
 *
 *  1. Compiled side: every user `@Composable` method (non-synthetic, not `<init>`, descriptor mentions
 *     `Landroidx/compose/runtime/Composer;`) on a class that has a sibling under [extractedInterpDir] must be
 *     the deterministic dispatch stub: exactly one `INVOKESTATIC com/.../Interpreter.dispatch` plus an
 *     `LDC "<name+desc>"`. With a runtime that has `dispatchReady`, the stub is followed by a call to the
 *     method's compiled twin (#30); the gate checks the dispatch, not that call. A native body on a
 *     siblinged class fails. The twin (`bar$hotswanCompiled`) and the lambdas inside it are skipped and counted.
 *  2. Sibling side: every user `@Composable` method in [extractedInterpDir] (the `Foo_INTERP` siblings
 *     renamed to `Foo`, plus their nested lambda classes) must not be a dispatch stub; it carries the original
 *     Compose machinery (`$composer.startRestartGroup(...)`, `ComposableSingletons$<File>Kt` getters, …).
 *  3. Coverage: if the module compiles `@Composable` code but the siblings carry no `@Composable` body, the
 *     gate fails unless every such method is an intentional skip (see the coverage block below).
 *
 * Synthetic methods (`ACC_SYNTHETIC` / `ACC_BRIDGE`, e.g. Compose's `Foo$default` forwarder and lifted
 * `Foo$lambda$N` impls) and `<init>`/`<clinit>` are excluded; those stay native. The
 * `:interpreter-fixtures:rewrite-canary` fixture's `@Composable fun Banner` is the controlled shape this gate
 * is calibrated against. The report file is always written ("OK" when clean).
 */
@DisableCachingByDefault(because = "Verification gate whose only output is a report over local bytecode; not made cacheable yet")
public abstract class VerifyComposableSiblingTask : DefaultTask() {

  /** The consumer Kotlin compilation's output classes (where `Foo.<Composable>` is the dispatch stub). */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val compiledClassDirs: ConfigurableFileCollection

  /**
   * [BytecodeExtractorTask.outputDir]: the siblings renamed from `Foo_INTERP` to `Foo` (plus their nested
   * `Foo$_INTERP$Bar$1` lambda classes), holding the original bodies. `@Optional`/`@InputFiles` so a build
   * that produced nothing is treated as empty input rather than failing.
   */
  @get:InputFiles
  @get:Optional
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val extractedInterpDir: DirectoryProperty

  /** Report file (header + counts + per-method status; always written). */
  @get:OutputFile
  public abstract val report: RegularFileProperty

  @TaskAction
  internal fun verify() {
    val findings = mutableListOf<String>()
    var failures = 0

    // Sibling side: index extracted classes and check their @Composable bodies are not stubs.
    val siblingedInternalNames = HashSet<String>()
    // Per class, the `name+desc` of every method present in the extracted sibling. `ClassSplitter`
    // guarantees the rewrite set is a subset of the sibling set, so a compiled method with a native body
    // that the sibling does not carry either is an intentional skip (generic `<T>` function, lambda inside a
    // generic, …); if the sibling does carry it, the rewrite failed to fire.
    val siblingedMethodsByClass = HashMap<String, HashSet<String>>()
    var composableBodiesInSiblings = 0
    extractedInterpDir.orNull?.asFile?.takeIf { it.isDirectory }
      ?.walkTopDown()?.filter { it.isFile && it.name.endsWith(".class") }?.forEach { f ->
        val cn = ClassNode().also { ClassReader(f.readBytes()).accept(it, ClassReader.SKIP_FRAMES) }
        // `ComposableSingletons$<File>Kt` (and nested) classes are verbatim copies of the Compose
        // hoisted-lambda holder with no `_INTERP` sibling form and no dispatch stub; skip them.
        if ("ComposableSingletons$" in cn.name) return@forEach
        siblingedInternalNames += cn.name
        val classMethods = siblingedMethodsByClass.getOrPut(cn.name) { HashSet() }
        for (mn in cn.methods) {
          // Record every method on the sibling, not just @Composable ones (see siblingedMethodsByClass).
          classMethods += mn.name + mn.desc
          if (!isUserComposableMethod(mn)) continue
          composableBodiesInSiblings += 1
          if (isDispatchStub(mn)) {
            findings += "  FAIL ${cn.name}.${mn.name}${mn.desc} — sibling carries a DISPATCH STUB, expected the original @Composable body"
            failures += 1
          } else {
            findings += "  OK   ${cn.name}.${mn.name}${mn.desc} — sibling carries the original @Composable body"
          }
        }
      }

    // Compiled side: @Composable user methods on siblinged classes must be dispatch stubs.
    var composableMethodsInCompiled = 0
    var dispatchStubsVerified = 0
    var compiledFallbacks = 0
    compiledClassDirs.asFileTree.files.filter { it.isFile && it.name.endsWith(".class") }.forEach { f ->
      val cn = ClassNode().also { ClassReader(f.readBytes()).accept(it, ClassReader.SKIP_FRAMES) }
      val composableMethods = cn.methods.filter { isUserComposableMethod(it) }
      composableMethodsInCompiled += composableMethods.size
      // Orphan-stub guard: a class whose compiled output carries a dispatch-stub method must also have an
      // extracted `_INTERP` sibling, or the stub dispatches to a class that was never registered. Kotlin's
      // incremental codegen can drop the plugin-synthesised `Foo_INTERP` on a recompile of `Foo` that
      // mangles a method (e.g. a composable with a `@JvmInline value class` parameter): `Foo.class` keeps the
      // dispatch rewrite while `Foo_INTERP.class` disappears. Fail loudly; a clean build re-emits the sibling.
      val stubMethods = cn.methods.filter { isDispatchStub(it) }
      if (stubMethods.isNotEmpty() && cn.name !in siblingedInternalNames) {
        findings += "  FAIL ${cn.name} — has ${stubMethods.size} dispatch-stub method(s) " +
          "(${stubMethods.joinToString { it.name + it.desc }}) but NO extracted _INTERP sibling. " +
          "Stale incremental compile? Run a clean build (`./gradlew clean` / `--rerun-tasks`)."
        failures += 1
      }
      if (cn.name !in siblingedInternalNames) return@forEach
      val siblingMethodKeys = siblingedMethodsByClass[cn.name].orEmpty()
      for (mn in composableMethods) {
        if (isDispatchStub(mn)) {
          dispatchStubsVerified += 1
          findings += "  OK   ${cn.name}.${mn.name}${mn.desc} — dispatch stub in compiled output"
        } else if (ClassFileAsmUtils.isCompiledFallbackMethod(mn.name)) {
          // A rewritten method's compiled body, moved to its private twin (#30), or a lambda inside
          // it. Reached only where no dispatcher exists.
          compiledFallbacks += 1
          findings += "  SKIP ${cn.name}.${mn.name}${mn.desc} — compiled fallback of a rewritten method"
        } else if ((mn.name + mn.desc) !in siblingMethodKeys) {
          // `ClassSplitter.shouldRewrite` intentionally returns `false` for some @Composable shapes
          // (generic `<T>` functions, synthetic lambdas captured inside them, value-class returns flagged by
          // `whyCannotCopyToSibling`, synthetic-accessor-call bodies, …), leaving the body native and also
          // dropping it from the sibling. Sibling absence is therefore the signal for a deliberate skip:
          // report it, do not fail.
          findings += "  SKIP ${cn.name}.${mn.name}${mn.desc} — intentionally native (sibling does not carry; ClassSplitter shouldRewrite=false)"
        } else {
          findings += "  FAIL ${cn.name}.${mn.name}${mn.desc} — NOT a dispatch stub but its class IS siblinged " +
            "(sibling-copy regressed? @Composable not rewritten in-place?)"
          failures += 1
        }
      }
    }

    // Coverage backstop. A rewritten @Composable whose sibling is missing is already failed by the
    // orphan-stub guard above. So with zero siblinged bodies and no failures, every compiled @Composable was
    // an intentional skip (e.g. a module whose only @Composable is a generic `Decoration<T>` the splitter
    // cannot deep-copy) and zero is correct. Failing that build would force the user to find an internal
    // knob, so it is reported as a warning instead.
    if (composableMethodsInCompiled > 0 && composableBodiesInSiblings == 0) {
      if (failures == 0) {
        findings += "  WARN module compiles @Composable code ($composableMethodsInCompiled \$composer-param method(s)) " +
          "but ALL are intentionally native (ClassSplitter shouldRewrite=false — e.g. generic `<T>` / " +
          "framework-interface-override @Composable). 0 _INTERP @Composable bodies is correct here; " +
          "this module simply has nothing for the interpreter to hot-reload."
      } else {
        findings += "  FAIL module compiles @Composable code ($composableMethodsInCompiled \$composer-param methods) " +
          "but the extracted _INTERP siblings carry ZERO @Composable bodies — @Composable sibling-copy regressed?"
        failures += 1
      }
    }

    val text = buildString {
      appendLine("# HotSwan v2 @Composable sibling-copy verification report")
      appendLine("compiled @Composable user methods: $composableMethodsInCompiled")
      appendLine("siblinged @Composable bodies (extracted): $composableBodiesInSiblings")
      appendLine("dispatch stubs verified (compiled, on siblinged classes): $dispatchStubsVerified")
      appendLine("compiled fallbacks skipped (compiled, on siblinged classes): $compiledFallbacks")
      appendLine("failures: $failures")
      findings.forEach { appendLine(it) }
      if (composableMethodsInCompiled == 0) appendLine("# (module compiles no @Composable code — nothing to verify)")
    }
    report.get().asFile.apply {
      parentFile.mkdirs()
      writeText(text)
    }
    if (failures > 0) {
      throw GradleException(
        "@Composable sibling-copy verification: $failures assertion(s) failed. See ${report.get().asFile}.",
      )
    }
    logger.lifecycle(
      "[HotSwan v2] @Composable sibling-copy verified — $dispatchStubsVerified dispatch stub(s) on " +
        "siblinged classes, $composableBodiesInSiblings original @Composable body/bodies in the _INTERP siblings.",
    )
  }

  internal companion object {
    /** A `@Composable` function carries Compose's synthetic `$composer: Composer` parameter. */
    private const val COMPOSER_PARAM_DESCRIPTOR: String = "Landroidx/compose/runtime/Composer;"

    private const val SYNTHETIC_OR_BRIDGE: Int = Opcodes.ACC_SYNTHETIC or Opcodes.ACC_BRIDGE or Opcodes.ACC_ABSTRACT

    /**
     * A user `@Composable` method: has a `$composer` parameter, is not synthetic, bridge or abstract
     * (excludes Compose's `Foo$default` forwarder, lifted `Foo$lambda$N` impls and fake overrides), and is
     * not `<init>`/`<clinit>`. These are the methods `ClassSplitter.shouldRewrite` rewrites to dispatch.
     */
    private fun isUserComposableMethod(mn: MethodNode): Boolean =
      mn.desc.contains(COMPOSER_PARAM_DESCRIPTOR) &&
        (mn.access and SYNTHETIC_OR_BRIDGE) == 0 &&
        mn.name != "<init>" && mn.name != "<clinit>"

    /**
     * `true` if [mn]'s body is the deterministic dispatch stub: exactly one
     * `INVOKESTATIC <Interpreter>.dispatch` and an `LDC "<name+desc>"` (the runtime dispatch key for this
     * method). A native body has neither.
     */
    private fun isDispatchStub(mn: MethodNode): Boolean {
      val real = mn.instructions.toArray().filterNot {
        it is LabelNode || it is LineNumberNode || it is FrameNode
      }
      val dispatchCalls = real.count {
        it is MethodInsnNode && it.owner == ClassFileAsmUtils.INTERPRETER_OWNER && it.name == "dispatch"
      }
      // For a method with a `@JvmInline value class` parameter, `InlineClassLowering` (which runs after
      // `ClassSplitter`) mangles `mn.name` to `foo-<hash>` and erases value-class params in `mn.desc`, while
      // the baked-in key is the pre-mangle `foo(LColor;…)V`. Accept an exact match or an `LDC` string that
      // starts with the unmangled base name and looks like a JVM method signature.
      val baseName = mn.name.substringBefore('-')
      val hasNameDescLdc = real.any {
        it is LdcInsnNode && it.cst is String &&
          (it.cst == (mn.name + mn.desc) || ((it.cst as String).startsWith("$baseName(") && (it.cst as String).contains(')')))
      }
      return dispatchCalls == 1 && hasNameDescLdc
    }
  }
}
