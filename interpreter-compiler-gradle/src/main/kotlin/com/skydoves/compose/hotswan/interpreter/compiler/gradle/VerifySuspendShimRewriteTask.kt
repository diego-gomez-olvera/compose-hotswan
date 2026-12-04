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
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode

/**
 * Verification gate for the coroutine-impl shim rewrite ([SuspendLambdaShimRewriteTask]).
 *
 * A byte-compare against kotlinc's own output would be circular (the rewrite deliberately changes
 * `invokeSuspend`). Instead, for every coroutine-impl subclass in [rewrittenInputDir]
 * (`<Enclosing>$<method>$N extends SuspendLambda` / `ContinuationImpl` / `RestrictedSuspendLambda`) it checks:
 *  - rewrite shape: `invokeSuspend(Ljava/lang/Object;)Ljava/lang/Object;` and every non-abstract
 *    `create`/`invoke` override and bridge is the deterministic dispatch shim (`LDC <cn.name>`,
 *    `LDC "<name+desc>"`, exactly one `INVOKESTATIC …Interpreter.dispatch`), so a regression in
 *    `rewriteMethodBodiesToDispatch` (swapped LDC operands, dropped argument, leftover original body) fails;
 *  - spill-field convention: the rewrite touches only method bodies, so the class keeps kotlinc's
 *    coroutine-lowering field layout: exactly one `label: int` plus spill slots `<L|I|J|F|D>$<n>` whose
 *    descriptor matches the prefix. The interpreter reads these by name and descriptor when resuming, so a
 *    kotlinc that renamed or retyped them would silently break resumption. The
 *    `:interpreter-fixtures:suspend-coverage` shapes are checked against an exact spill set
 *    ([EXPECTED_SPILL_SETS]); other classes get only the generic convention check.
 *
 * The report file is always written ("OK" when clean) so the task has an output and can be up to date.
 */
@DisableCachingByDefault(because = "Verification gate whose only output is a report over local bytecode; not made cacheable yet")
public abstract class VerifySuspendShimRewriteTask : DefaultTask() {

  /**
   * The [SuspendLambdaShimRewriteTask.rewrittenOutputDir]: coroutine-impl subclasses with their
   * `invokeSuspend` bodies rewritten to dispatch.
   */
  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val rewrittenInputDir: DirectoryProperty

  /** Report file (header + count + per-class status; always written). */
  @get:OutputFile
  public abstract val report: org.gradle.api.file.RegularFileProperty

  @TaskAction
  internal fun verify() {
    val dir = rewrittenInputDir.get().asFile
    val findings = mutableListOf<String>()
    var checked = 0
    var failures = 0
    if (dir.isDirectory) {
      dir.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.forEach { f ->
        val bytes = f.readBytes()
        val cn = ClassNode()
        ClassReader(bytes).accept(cn, 0)
        // The rewrite task only writes coroutine-impl subclasses; skip anything else defensively.
        if (cn.superName !in ClassFileAsmUtils.COROUTINE_IMPL_PARENTS_INTERNAL) return@forEach
        checked += 1
        // The state machine plus every create/invoke override and bridge that the rewrite targets
        // (`ClassFileAsmUtils.coroutineRewriteTargets`); names and descriptors are unchanged by the rewrite.
        val toCheck = cn.methods.filter {
          (it.access and org.objectweb.asm.Opcodes.ACC_ABSTRACT) == 0 &&
            (it.name == "invokeSuspend" || it.name == "create" || it.name == "invoke")
        }
        if (toCheck.none { it.name == "invokeSuspend" && it.desc == EXPECTED_INVOKE_SUSPEND_DESC }) {
          findings += "  FAIL ${cn.name}: no invokeSuspend(Object)Object method"
          failures += 1
          return@forEach
        }
        for (mn in toCheck) {
          val nameAndDesc = mn.name + mn.desc
          // Check the exact shim shape, not just that a dispatch call exists: `LDC <cn.name>`, then
          // `LDC "<name+desc>"`, and exactly one `INVOKESTATIC Interpreter.dispatch`.
          val realInsns = mn.instructions.toArray().filterNot {
            it is org.objectweb.asm.tree.LabelNode ||
              it is org.objectweb.asm.tree.LineNumberNode ||
              it is org.objectweb.asm.tree.FrameNode
          }
          val ldc0 = realInsns.getOrNull(0) as? LdcInsnNode
          val ldc1 = realInsns.getOrNull(1) as? LdcInsnNode
          val dispatchCalls = realInsns.count { insn ->
            insn is MethodInsnNode && insn.owner == ClassFileAsmUtils.INTERPRETER_OWNER && insn.name == "dispatch"
          }
          val ok = ldc0?.cst == cn.name && ldc1?.cst == nameAndDesc && dispatchCalls == 1
          if (ok) {
            findings += "  OK   ${cn.name}.$nameAndDesc → Interpreter.dispatch (shape verified)"
          } else {
            findings += "  FAIL ${cn.name}.$nameAndDesc rewrite shape mismatch " +
              "(ldc0=${ldc0?.cst}, ldc1=${ldc1?.cst}, dispatchCalls=$dispatchCalls)"
            failures += 1
          }
        }
        // Spill-field convention (see the class KDoc). Capture fields do not follow the spill naming and are
        // not checked.
        val fieldFailures = mutableListOf<String>()
        var labelCount = 0
        val observedSpills = sortedSetOf<String>()
        for (fld in cn.fields) {
          if ((fld.access and org.objectweb.asm.Opcodes.ACC_STATIC) != 0) continue
          when {
            fld.name == "label" -> {
              labelCount += 1
              if (fld.desc != "I") fieldFailures += "`label` field descriptor is ${fld.desc}, expected I"
            }
            isSpillFieldName(fld.name) -> {
              observedSpills += fld.name
              val expectedDesc = SPILL_PREFIX_DESCRIPTOR[fld.name[0]]
              if (fld.desc != expectedDesc) {
                fieldFailures += "spill field ${fld.name} descriptor is ${fld.desc}, expected $expectedDesc"
              }
            }
            // Otherwise a capture field, not checked.
          }
        }
        if (labelCount != 1) fieldFailures += "expected exactly one `label: int` field, found $labelCount"
        val expectedSpillSet = EXPECTED_SPILL_SETS.entries.firstOrNull { cn.name.endsWith(it.key) }?.value
        if (expectedSpillSet != null && observedSpills != expectedSpillSet) {
          fieldFailures += "spill-field set $observedSpills != expected $expectedSpillSet " +
            "(kotlinc coroutine-lowering convention changed? — update EXPECTED_SPILL_SETS / Spill.kt's spillComparator)"
        }
        if (fieldFailures.isEmpty()) {
          findings += "  OK   ${cn.name} spill fields: " +
            (if (observedSpills.isEmpty()) "(none)" else observedSpills.joinToString(",")) +
            (if (expectedSpillSet != null) " [matrix-checked]" else "")
        } else {
          fieldFailures.forEach { findings += "  FAIL ${cn.name}: $it" }
          failures += fieldFailures.size
        }
      }
    }
    val text = buildString {
      appendLine("# HotSwan v2 (d) — coroutine-impl shim rewrite-parity report")
      appendLine("checked: $checked")
      appendLine("failures: $failures")
      findings.forEach { appendLine(it) }
      if (checked == 0) appendLine("# (no coroutine-impl subclasses found — kill switch off, or no suspend lambdas in this module)")
    }
    report.get().asFile.apply {
      parentFile.mkdirs()
      writeText(text)
    }
    if (failures > 0) {
      throw GradleException(
        "$failures coroutine-impl subclass(es) were not correctly rewritten to dispatch " +
          "through Interpreter.dispatch. See ${report.get().asFile}.",
      )
    }
    logger.lifecycle("[HotSwan v2] $checked coroutine-impl subclass(es) verified rewritten to dispatch.")
  }

  internal companion object {
    private const val EXPECTED_INVOKE_SUSPEND_DESC = "(Ljava/lang/Object;)Ljava/lang/Object;"

    /** Spill-slot prefix char → JVM field descriptor (kotlinc coroutine-lowering convention). */
    private val SPILL_PREFIX_DESCRIPTOR: Map<Char, String> =
      mapOf('L' to "Ljava/lang/Object;", 'I' to "I", 'J' to "J", 'F' to "F", 'D' to "D")

    /** `true` if [name] is a coroutine spill slot `<L|I|J|F|D>$<digits>` (e.g. `L$0`, `I$3`). */
    private fun isSpillFieldName(name: String): Boolean =
      name.length >= 3 && name[0] in SPILL_PREFIX_DESCRIPTOR && name[1] == '$' &&
        name.substring(2).all { it.isDigit() }

    /**
     * Internal-name suffix of each `:interpreter-fixtures:suspend-coverage` shape mapped to its exact set of
     * spill fields (the `label: int` field is checked separately). Derived from kotlinc's coroutine lowering of
     * `SuspendShapes.kt`; update this (and `Spill.kt`'s `spillComparator`) if a supported kotlinc changes the
     * spill-field convention.
     */
    private val EXPECTED_SPILL_SETS: Map<String, Set<String>> = mapOf(
      "/suspendcoverage/SuspendShapesKt\$startObjSpill\$1" to setOf("L\$0"),
      "/suspendcoverage/SuspendShapesKt\$startIntSpill\$1" to setOf("I\$0"),
      "/suspendcoverage/SuspendShapesKt\$startLongSpill\$1" to setOf("J\$0"),
      "/suspendcoverage/SuspendShapesKt\$startFloatSpill\$1" to setOf("F\$0"),
      "/suspendcoverage/SuspendShapesKt\$startDoubleSpill\$1" to setOf("D\$0"),
      "/suspendcoverage/SuspendShapesKt\$startArity1\$1" to setOf("I\$0", "I\$1"),
      "/suspendcoverage/SuspendShapesKt\$startArity2\$1" to setOf("J\$0", "J\$1", "I\$0"),
      "/suspendcoverage/SuspendShapesKt\$suspendFunMulti\$1" to setOf("L\$0", "L\$1"),
      "/suspendcoverage/SuspendShapesKt\$startSequence\$1" to setOf("L\$0"),
    )
  }
}
