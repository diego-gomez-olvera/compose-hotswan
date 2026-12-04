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

import com.skydoves.compose.hotswan.protocol.Messages

/**
 * Checks the false-covered invariant: every id an op stream carries must be one the registrar registered.
 *
 * The producer (`OpStreamProducer`, in `:interpreter-compiler-pre`) emits `[opcode, id, …]` triples, and the
 * registrar (`ComposableThunkInjector`, in `:interpreter-compiler`) emits the `register(id, invoker)` calls the
 * device resolves them against. Both derive ids from the same contract strings independently, in copies of the
 * formula across two modules that cannot share a compile-time constant (each is `compileOnly` against the Kotlin
 * compiler and loaded on its own plugin classpath).
 *
 * When they disagree, the build reports the composable as covered, the device rejects the stream at install
 * because the id resolves to nothing, and the edit silently stays stale under a green build.
 *
 * The check lives on the Gradle side, not in the compiler: a stream may legitimately reference an id registered
 * by a dependency module's registrar (cross-module exits are supported), and the compiler is given no
 * dependency registry data. An in-compiler audit would flag every cross-module id. Gradle already aggregates the
 * dependency modules' sidecars (the published iOS manifests, `iosDependencyManifests`), so it is
 * the first place the union is complete; the caller feeds the full union in.
 *
 * Pure and side-effect free: [audit] takes the two id sets and returns what diverged; parsing and reporting are
 * the caller's job. Emitting a subset of the registered ids is expected (most registered ids are never
 * referenced by a stream); only the other direction is a defect.
 */
internal object OpStreamIdParityAudit {

  /**
   * The outcome of one module's audit.
   *
   * @property emitted how many distinct ids the module's op streams reference.
   * @property registered how many distinct ids the registrar registered (this module + its dependencies).
   * @property unregistered the ids that are emitted but not registered, each one a stream the device will
   *   reject while the build calls it covered. Ascending, so a diff between two builds is stable.
   */
  data class Result(
    val emitted: Int,
    val registered: Int,
    val unregistered: List<Int>,
  ) {
    /** True when the invariant holds. */
    val isClean: Boolean get() = unregistered.isEmpty()
  }

  /**
   * Cross-checks [emittedIds] against [registeredIds]. Both are treated as sets: a stream referencing one id
   * ten times is one potential divergence, not ten.
   */
  fun audit(emittedIds: Collection<Int>, registeredIds: Collection<Int>): Result {
    val emitted = emittedIds.toSet()
    // Union the universal ids the runtime primes itself (State-family setters and the like): no registrar
    // sidecar lists them, so without this every op-43 stream would be reported unregistered.
    val registered = registeredIds.toSet() + OpStreamWireTable.UNIVERSAL_SETTER_IDS + OpStreamWireTable.UNIVERSAL_GETTER_IDS
    return Result(
      emitted = emitted.size,
      registered = registered.size,
      unregistered = (emitted - registered).sorted(),
    )
  }

  /**
   * The message for a failed audit, or null when [result] is clean.
   *
   * Written for a reader of the build log: it names the mechanism, the user-visible symptom (a stale edit
   * under a green build) and the next step (which sidecars to compare). [truncateAt] bounds the id list so a
   * systemic divergence cannot flood the log, and the message says how many were left out.
   */
  fun messageFor(result: Result, truncateAt: Int = MAX_REPORTED_IDS): String? {
    if (result.isClean) return null
    val shown = result.unregistered.take(truncateAt)
    val hidden = result.unregistered.size - shown.size
    val idList = shown.joinToString(", ") + if (hidden > 0) " (+$hidden more)" else ""
    return "op-stream/registrar ID PARITY BROKEN: ${result.unregistered.size} of ${result.emitted} emitted " +
      "id(s) are not registered, so their op streams will be REJECTED on device while this build reports " +
      "them covered — the edit would silently stay stale. Unregistered: $idList. " +
      "The producer (:interpreter-compiler-pre) and the registrar (:interpreter-compiler) derive ids from the " +
      "same contract strings independently and cannot share a constant, so one side admitting a shape the " +
      "other does not is the recurring cause. Compare " +
      "`op-stream-manifest.json` against `exit-registry-ids.json` in this module's " +
      "`build/generated/hotswan-v2/` to find the shape that diverged."
  }

  /** Bound on ids named in one message. A systemic break can emit hundreds; the count is still exact. */
  const val MAX_REPORTED_IDS: Int = 12

  /**
   * A walkable op stream: the flat `ops` array plus the nested sub-streams its const slots point at.
   *
   * [nestedAt] resolves a const index to the sub-stream stored there, or null when that const is not a nested
   * stream. A lambda keeps this independent of how the manifest is parsed (the JSON tags them
   * `{"type": "NESTED", "stream": {...}}`) and unit-testable without JSON.
   */
  class Stream(
    val ops: List<Int>,
    val nestedAt: (Int) -> Stream? = { null },
  )

  /**
   * Every registered id [stream] references, including inside nested sub-streams, or null if the walk could
   * not complete.
   *
   * A partial parse is never returned: a desynchronised walk would read later operands as ids and report false
   * divergences. The caller reports "declined" instead, the same refuse-rather-than-guess rule
   * `HotReloadIosTask.manifestOpStream` follows for an unparseable op. Nested streams are recursed into, not
   * skipped, or most ids would never be inspected.
   *
   * @param maxDepth guards against a malformed manifest whose nested consts form a cycle. Exceeding it declines
   *   the stream rather than looping, so a corrupt manifest cannot hang a build.
   */
  fun idsIn(stream: Stream, maxDepth: Int = MAX_NESTING_DEPTH): List<Int>? {
    if (maxDepth < 0) return null
    val out = ArrayList<Int>()
    val ops = stream.ops
    var i = 0
    while (i < ops.size) {
      val shape = OpStreamWireTable.shapeAt(ops, i) ?: return null
      // Operands occupy i+1 .. i+width, so the last one must be in range. This also holds trivially for a
      // zero-width opcode (i < ops.size is the loop condition), so no special case is needed.
      if (i + shape.width >= ops.size) return null
      for (slot in shape.idSlots) out.add(ops[i + slot])
      for (slot in shape.nestedSlots) {
        val nested = stream.nestedAt(ops[i + slot]) ?: return null // declared nested but not resolvable
        out.addAll(idsIn(nested, maxDepth - 1) ?: return null)
      }
      i += shape.width + 1
    }
    return out
  }

  /** Convenience for a stream with no nested consts, used by tests and for leaf sub-streams. */
  fun idsIn(ops: List<Int>): List<Int>? = idsIn(Stream(ops))

  /**
   * Adapts an already-parsed wire stream into a walkable [Stream].
   *
   * `HotReloadIosTask.manifestOpStream` already parses the manifest JSON into `Messages.SerializedOpStream`,
   * resolving `{"type": "NESTED"}` consts into [Messages.SerializedConst.NestedConst], so the audit reads that
   * instead of re-parsing; a second parser would be a second place to drift.
   *
   * A const index pointing at a non-nested const returns null, which makes the walk decline: the wire table
   * lists a slot as nested only when the runtime dereferences it as a sub-stream, so a mismatch means the
   * stream does not match the table and must not be walked on a guess.
   */
  fun streamOf(serialized: Messages.SerializedOpStream): Stream = Stream(
    ops = serialized.ops.toList(),
    nestedAt = { idx ->
      (serialized.consts.getOrNull(idx) as? Messages.SerializedConst.NestedConst)?.let { streamOf(it.stream) }
    },
  )

  /**
   * Audits a whole module's parsed streams against the cross-module registered-id union.
   *
   * @param streams `funKey` to stream, the same map the reload path builds before pushing.
   * @param registeredIds the full union across this module and its dependency modules. A partial union
   *   produces false divergences.
   * @return the audit plus the funKeys whose streams could not be walked. [declined] is part of the result on
   *   purpose: "0 unregistered" with every stream declined looks like a clean result in a log, so a caller
   *   that reports the clean case must report the declined count with it.
   */
  fun auditStreams(
    streams: Map<Int, Messages.SerializedOpStream>,
    registeredIds: Collection<Int>,
  ): StreamsResult {
    val emitted = LinkedHashSet<Int>()
    val declined = ArrayList<Int>()
    for ((funKey, stream) in streams) {
      val ids = idsIn(streamOf(stream))
      if (ids == null) declined.add(funKey) else emitted.addAll(ids)
    }
    return StreamsResult(
      audit = audit(emitted, registeredIds),
      walked = streams.size - declined.size,
      declined = declined.sorted(),
    )
  }

  /**
   * [audit] plus the walk's own coverage. Never report the audit without the coverage: a zero from a walk
   * that examined nothing is not a result.
   */
  data class StreamsResult(
    val audit: Result,
    val walked: Int,
    val declined: List<Int>,
  ) {
    /** Clean and actually examined something. A vacuous pass is not a pass. */
    val isClean: Boolean get() = audit.isClean && declined.isEmpty()

    /**
     * The declined-stream note, or null when every stream walked. Separate from [messageFor] because a decline
     * is not a divergence: a stream used an opcode the wire table does not model, so the audit did not check
     * it, and staying silent would misreport that as verified.
     */
    fun declinedNoteOrNull(): String? {
      if (declined.isEmpty()) return null
      val shown = declined.take(MAX_REPORTED_IDS)
      val hidden = declined.size - shown.size
      return "op-stream ID audit NOT APPLIED to ${declined.size} of ${walked + declined.size} stream(s) — " +
        "their ops use an opcode this build's wire table does not model, so those streams are UNCHECKED " +
        "rather than verified. funKey(s): ${shown.joinToString(", ")}" +
        (if (hidden > 0) " (+$hidden more)" else "") +
        ". Add the opcode to OpStreamWireTable; a declined walk is safe but blind."
    }
  }

  /** Nesting bound. Real streams nest a handful deep; this only has to stop a cycle. */
  const val MAX_NESTING_DEPTH: Int = 32
}
