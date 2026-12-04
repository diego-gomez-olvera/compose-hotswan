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

/**
 * Build-side detection of class-shape changes that require an app restart.
 *
 * Pure helpers (no Gradle, filesystem or ASM) for comparing the original class shape across builds, kept
 * separate from [BytecodeExtractorTask] so they are unit-testable.
 *
 * Detection has to happen at build time: the `_INTERP` transform normalizes every instrumented class's
 * shape before it is pushed (superclass forced to `java/lang/Object`, declared interfaces stripped), so a
 * source-level supertype change never reaches the runtime as a non-empty `ShapeDiff`. Only the build still
 * sees the original shape and can persist the previous build's.
 *
 * For an instrumented class that already existed in the prior build (a first build or a brand-new class
 * never restarts):
 *  - superclass changed: vtable / field-offset corruption or `ClassCastException` in-process;
 *  - an interface was removed: `ClassCastException` / dispatch breakage in-process;
 *  - an interface was added: uncertain, so conservatively also a restart;
 *  - a method of an `object` kept its key but turned static or instance (`@JvmStatic` added or removed): the installed
 *    stub passes its argument list without or with the receiver, and the reloaded copy expects the other.
 *
 * Body, `@Composable` add/remove, `<clinit>` and literal edits do not change a class's original superclass,
 * interface list or a kept method's static flag, so they never trigger this detector. A method that is new or removed
 * is not a flip either.
 */
internal object ShapeFingerprint {

  /**
   * The original (pre-`_INTERP`-normalization) shape of one instrumented class. [objectMethods] is set for an `object`
   * only: each method's `name + desc` to whether it is static.
   */
  data class Shape(
    val superName: String,
    val interfaces: List<String>,
    val objectMethods: Map<String, Boolean> = emptyMap(),
  ) {
    /** Interfaces are order-insensitive; sorted for stable persistence and comparison. */
    val sortedInterfaces: List<String> get() = interfaces.sorted()
  }

  /**
   * Serializes a `fqn -> Shape` map to the persisted fingerprint file body.
   * One class per line: `<internalName>\t<superName>\t<comma-joined-sorted-ifaces>`. Classes are sorted
   * so two clean builds of the same source yield a byte-identical file. A leading version line guards
   * format evolution; its exact text, `#67` included, is the on-disk format released plugins write.
   */
  fun serialize(shapes: Map<String, Shape>): String = buildString {
    appendLine("# HotSwan v2 #67 original-shape fingerprint v1")
    shapes.entries.sortedBy { it.key }.forEach { (name, shape) ->
      append(name).append('\t')
        .append(shape.superName).append('\t')
        .append(shape.sortedInterfaces.joinToString(","))
      // An optional fourth column, which a plugin that predates it ignores: `s:<key>` or `i:<key>` per method.
      if (shape.objectMethods.isNotEmpty()) {
        append('\t').append(shape.objectMethods.entries.sortedBy { it.key }.joinToString(",") { (if (it.value) "s:" else "i:") + it.key })
      }
      append('\n')
    }
  }

  /**
   * Parses a previously [serialize]d fingerprint body. Unknown or malformed lines are skipped: a corrupt
   * prior fingerprint must never force a false restart, and missing prior data means "no change" under the
   * first-build rule. A blank or unparseable body yields an empty map.
   */
  fun parse(text: String?): Map<String, Shape> {
    if (text.isNullOrBlank()) return emptyMap()
    val out = LinkedHashMap<String, Shape>()
    for (raw in text.lineSequence()) {
      val line = raw.trim()
      if (line.isEmpty() || line.startsWith("#")) continue
      val parts = line.split('\t')
      if (parts.size < 2) continue
      val name = parts[0]
      val superName = parts[1]
      if (name.isEmpty() || superName.isEmpty()) continue
      val ifaces = if (parts.size >= 3 && parts[2].isNotEmpty()) {
        parts[2].split(',').filter { it.isNotEmpty() }
      } else {
        emptyList()
      }
      val objectMethods = if (parts.size >= 4 && parts[3].isNotEmpty()) {
        parts[3].split(',').filter { it.length > 2 && it[1] == ':' }.associate { it.substring(2) to (it[0] == 's') }
      } else {
        emptyMap()
      }
      out[name] = Shape(superName, ifaces, objectMethods)
    }
    return out
  }

  /** A single must-restart finding for the marker file / `RESTART_REQUIRED` reason. */
  data class RestartFinding(val className: String, val reason: String)

  /**
   * Cross-build diff. For every class present in both [prior] and [current], reports a must-restart finding
   * when the original superclass changed or an interface was removed or added. Classes only in [current]
   * (new) or only in [prior] (deleted) never require a restart: a new class cannot corrupt an existing
   * in-process identity, and a deleted class has no live push.
   *
   * An empty [prior] (first build, or no or corrupt prior fingerprint) yields no findings. Findings are
   * ordered by class name so the marker file is reproducible.
   */
  fun diff(prior: Map<String, Shape>, current: Map<String, Shape>): List<RestartFinding> {
    if (prior.isEmpty()) return emptyList()
    val findings = ArrayList<RestartFinding>()
    for ((name, now) in current.entries.sortedBy { it.key }) {
      val before = prior[name] ?: continue // brand-new class: never restart
      if (before.superName != now.superName) {
        findings += RestartFinding(
          name,
          "superclass of existing instrumented class '${name.replace('/', '.')}' " +
            "changed ${before.superName} -> ${now.superName} " +
            "(in-process vtable/field-offset incompatible)",
        )
        continue // one finding per class is enough to force restart
      }
      val beforeIfaces = before.sortedInterfaces.toSet()
      val nowIfaces = now.sortedInterfaces.toSet()
      val removed = beforeIfaces - nowIfaces
      val added = nowIfaces - beforeIfaces
      // A method an installed stub calls with or without the receiver, while the reloaded copy expects the other.
      val flipped = now.objectMethods.filter { (key, static) -> before.objectMethods[key]?.let { it != static } == true }.keys
      when {
        flipped.isNotEmpty() -> findings += RestartFinding(
          name,
          "method(s) of object '${name.replace('/', '.')}' changed between static and instance (`@JvmStatic` added or " +
            "removed): ${flipped.sorted().joinToString(",")} (installed callers pass the other argument list)",
        )
        removed.isNotEmpty() -> findings += RestartFinding(
          name,
          "interface(s) removed from existing instrumented class " +
            "'${name.replace('/', '.')}': ${removed.sorted().joinToString(",")} " +
            "(in-process dispatch/CCE incompatible)",
        )
        added.isNotEmpty() -> findings += RestartFinding(
          name,
          "interface(s) added to existing instrumented class " +
            "'${name.replace('/', '.')}': ${added.sorted().joinToString(",")} " +
            "(uncertain in-process; conservative restart)",
        )
      }
    }
    return findings
  }

  /** The marker-file body the extractor writes and [HotReloadTask] reads. */
  fun renderMarker(findings: List<RestartFinding>): String = buildString {
    appendLine("# HotSwan v2 #67 restart-required marker")
    findings.forEach { appendLine("${it.className}\t${it.reason}") }
  }

  /**
   * Parses a [renderMarker] body back into the reason string used for the `RESTART_REQUIRED`
   * `GradleException` (and surfaced in the IDE log). Multiple findings are joined with `; `; no findings
   * yields `null`.
   */
  fun parseMarkerReason(text: String?): String? {
    if (text.isNullOrBlank()) return null
    val reasons = text.lineSequence()
      .map { it.trim() }
      .filter { it.isNotEmpty() && !it.startsWith("#") }
      .mapNotNull { line ->
        val tab = line.indexOf('\t')
        if (tab < 0) line else line.substring(tab + 1)
      }
      .filter { it.isNotEmpty() }
      .toList()
    return if (reasons.isEmpty()) null else reasons.joinToString("; ")
  }
}
