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

import java.security.MessageDigest

/**
 * Cross-build emitted-class change detection.
 *
 * Pure helpers (no Gradle, no filesystem) for deciding which of this build's emitted interpreter `.class` files changed
 * since the previous hot-reload push, kept separate from [BytecodeExtractorTask] so they are unit-testable (like
 * [ShapeFingerprint]).
 *
 * A cross-module top-level `val` edit (module A's `val ProbeBg = Color(...)` read by a `@Composable` in module B)
 * rebuilds A's file facade on disk, but the app's `hotReload<V>` push would only aggregate the app's own outputs. So
 * the app push also carries propagated subprojects' emitted classes, but only those that changed this build: a
 * top-level `val` edit ships only `<File>Kt`, never the whole module's class set, and unchanged containers that
 * reference `R$*` are never shipped (and so never trip the per-class R guard).
 *
 * A class has changed if its emitted bytes differ from the previously pushed bytes or it is new. A SHA-256 over the
 * full class bytes covers every kind of edit (a `<clinit>` value, a `@Composable` body, a structural or literal change)
 * while excluding untouched siblings. A deleted class is simply absent from [changedSince]'s output; the runtime keeps
 * its install-time DEX copy.
 *
 * Fail-safe: a missing, blank or corrupt prior fingerprint reports every current class as changed (a "first push").
 * That can only ship more of the module's own classes, never produce a false "nothing changed" that silently skips an
 * edit.
 *
 * Push-confirmed advance: the committed fingerprint represents the last confirmed-delivered push, not the last extract.
 * `extract` computes the changed set against the committed prior and stages this build's full fingerprint into a
 * pending sidecar ([serializePending] / [committedBodyOf]) without overwriting the committed file. Only after the
 * server returns `ok`/`partial` does `HotReloadTask` promote the pending body into the committed file
 * ([promoteTargetOf]). If the push fails (device down, EOF, adb forward down, restart required) the committed
 * fingerprint keeps its old value, so the next build reports the undelivered change again and re-delivers it.
 */
internal object EmittedClassFingerprint {

  /**
   * Leading marker line that guards format evolution; ignored by [parse]. The exact text, `#59` included, is part of
   * the on-disk format that released plugins write, so it stays as it is.
   */
  private const val HEADER = "# HotSwan v2 #59 emitted-class fingerprint v1"

  /**
   * The app-process identity the committed body was recorded against.
   *
   * The committed fingerprint claims "the running app already holds these exact bytes". Nothing on the host invalidates
   * that when the app is reinstalled, force-stopped or killed, yet the new process starts from the install-time DEX and
   * holds none of what was pushed, so the filters would drop classes the app does not have. Stamping the record with
   * the process id it was confirmed against (`Messages.Ok.processSessionId`) makes the claim checkable: the filters
   * drop nothing unless this line matches the session the app currently reports on its heartbeat.
   *
   * It is a `#` comment line, so [parse] skips it and older readers are unaffected; a record without it reports `null`
   * from [sessionOf] ("unprovable", so nothing is filtered and everything ships).
   */
  private const val SESSION_HEADER_PREFIX = "# app-session="

  /**
   * Pending-sidecar header prefix. The pending sidecar (written by `extract` into the cross-module mirror directory,
   * promoted by `HotReloadTask` after a confirmed ok/partial push) carries on its first line the absolute path of the
   * committed fingerprint file it is promoted into, so a consumer that only sees the mirror directory can promote it
   * without re-deriving any task wiring. Format: this prefix followed by the absolute path.
   */
  private const val PENDING_HEADER_PREFIX = "# HotSwan v2 #59 pending-fingerprint v1 target="

  /** Well-known sidecar file name inside the cross-module mirror directory. */
  const val PENDING_SIDECAR_NAME: String = ".emitted-fingerprint.pending"

  /**
   * SHA-256 (lowercase hex) of [bytes]. Identical bytes give an identical digest, so two clean rebuilds of the same
   * source yield the same fingerprint and a no-op edit ships nothing.
   */
  fun hash(bytes: ByteArray): String {
    val md = MessageDigest.getInstance("SHA-256")
    md.update(bytes)
    return md.digest().joinToString("") { "%02x".format(it) }
  }

  /**
   * Serializes an `internalName -> sha256hex` map to the persisted fingerprint body. One class per line:
   * `<internalName>\t<sha256hex>`, sorted, so two clean builds of the same source yield a byte-identical file.
   */
  fun serialize(fingerprints: Map<String, String>): String = serialize(fingerprints, null)

  /**
   * [serialize] with the app-session stamp. A null or blank [sessionId] gives the same bytes as the unstamped overload,
   * so a pusher that could not learn the app's identity records no claim it cannot back.
   */
  fun serialize(fingerprints: Map<String, String>, sessionId: String?): String = buildString {
    appendLine(HEADER)
    if (!sessionId.isNullOrBlank()) appendLine(SESSION_HEADER_PREFIX + sessionId.trim())
    fingerprints.entries.sortedBy { it.key }.forEach { (name, sha) ->
      append(name).append('\t').append(sha).append('\n')
    }
  }

  /**
   * The app-process id [text] was recorded against, or `null` when it carries none (an older record, one promoted by a
   * pusher whose app reported no id, or malformed input). `null` means unprovable, and every caller must treat it like
   * a mismatch: drop nothing.
   */
  fun sessionOf(text: String?): String? {
    if (text.isNullOrBlank()) return null
    for (raw in text.lineSequence()) {
      val line = raw.trim()
      if (!line.startsWith(SESSION_HEADER_PREFIX)) continue
      return line.removePrefix(SESSION_HEADER_PREFIX).trim().ifEmpty { null }
    }
    return null
  }

  /**
   * Re-stamps a plain [serialize] body with [sessionId] (replacing any existing stamp), keeping its class lines. Used
   * by `HotReloadTask.promotePendingFingerprints` to record which process confirmed the push; the pending sidecar is
   * written at extract time, before any app has been contacted, so the stamp cannot come from there.
   */
  fun withSession(body: String, sessionId: String?): String = serialize(parse(body), sessionId)

  /**
   * Parses a previously [serialize]d body. Unknown or malformed lines are skipped. A blank, null or unparseable body
   * yields an empty map (the fail-safe "no prior": [changedSince] then reports everything changed).
   */
  fun parse(text: String?): Map<String, String> {
    if (text.isNullOrBlank()) return emptyMap()
    val out = LinkedHashMap<String, String>()
    for (raw in text.lineSequence()) {
      val line = raw.trim()
      if (line.isEmpty() || line.startsWith("#")) continue
      val tab = line.indexOf('\t')
      if (tab <= 0 || tab + 1 >= line.length) continue
      val name = line.substring(0, tab)
      val sha = line.substring(tab + 1).trim()
      if (name.isEmpty() || sha.isEmpty()) continue
      out[name] = sha
    }
    return out
  }

  /**
   * Serializes this build's full fingerprint into a pending sidecar body: a header line naming the absolute
   * [committedTargetPath] the body is promoted into, followed by the normal [serialize] payload. Written by `extract`
   * into the cross-module mirror directory; promoted (body only) by `HotReloadTask` after a confirmed push.
   */
  fun serializePending(committedTargetPath: String, fingerprints: Map<String, String>): String =
    buildString {
      append(PENDING_HEADER_PREFIX).append(committedTargetPath).append('\n')
      append(serialize(fingerprints))
    }

  /**
   * The committed-target absolute path from a [serializePending] body's first line, or `null` if [text] is blank or
   * the header is absent or malformed. The caller then skips promotion, so the change is re-delivered next build.
   */
  fun promoteTargetOf(text: String?): String? {
    if (text.isNullOrBlank()) return null
    val first = text.lineSequence().firstOrNull()?.trim() ?: return null
    if (!first.startsWith(PENDING_HEADER_PREFIX)) return null
    return first.removePrefix(PENDING_HEADER_PREFIX).trim().ifEmpty { null }
  }

  /**
   * The committed-file body to write when promoting a [serializePending] body: everything after the pending header line
   * (a plain [serialize] payload). `null` when [text] has no valid pending header (the caller skips promotion).
   */
  fun committedBodyOf(text: String?): String? {
    if (text.isNullOrBlank()) return null
    val lines = text.lineSequence().toList()
    if (lines.isEmpty() || !lines.first().trim().startsWith(PENDING_HEADER_PREFIX)) return null
    return lines.drop(1).joinToString("\n")
  }

  /**
   * [committedBody] with every class in [skippedInternalNames] removed, for a partial push (the server applied some
   * classes and skipped others). Promoting the full body would advance the skipped classes' committed fingerprint even
   * though they were never applied, so they would never be re-delivered. Dropping their lines keeps the prior value, so
   * [changedSince] flags them again next build.
   *
   * Name matching tolerates `/` vs `.` (the server reports internal names, a caller may hold dotted FQNs) and a
   * trailing `.class`. A skipped name absent from the body is a no-op. An empty [skippedInternalNames] returns
   * [committedBody] unchanged.
   */
  fun bodyWithoutSkipped(
    committedBody: String,
    skippedInternalNames: Collection<String>,
  ): String {
    if (skippedInternalNames.isEmpty()) return committedBody
    val skip = skippedInternalNames.mapTo(HashSet()) { normalizeName(it) }
    val kept = parse(committedBody).filterKeys { normalizeName(it) !in skip }
    // serialize() re-emits the standard header and sorted body, the shape parse() reads back. The app-session stamp is
    // kept: removing classes does not change which process confirmed the remaining entries.
    return serialize(kept, sessionOf(committedBody))
  }

  /**
   * A fingerprint may only advance for a class that was actually delivered.
   *
   * [bodyWithoutSkipped] covers classes the app refused. Two host-side paths drop a class from the push after the
   * changed-set diff has run:
   *  1. `-Dhotswan.only=<substr>` (`HotReloadTask.push`) filters the gathered classes down to the named ones;
   *  2. a `.class` ASM cannot parse is skipped in the encode loop (and cannot even be named, so a skip list cannot
   *     express it).
   *
   * Promoting the full pending body would advance the committed fingerprint of bytecode that was never pushed, and the
   * next build would report those classes unchanged, leaving the edit stale until the file changes again.
   *
   * This uses the delivered set, which needs no name for a dropped class. For every entry of [pendingBody]:
   *  - delivered ([deliveredInternalNames], the push payload's keys): advance to the pending hash;
   *  - not delivered but already committed at that exact hash: advance (a no-op; the app already holds these bytes,
   *    which keeps a full push identical to a plain promote);
   *  - not delivered with a different or absent committed hash: keep the last confirmed hash (or leave the class
   *    absent), so it is re-delivered next build.
   *
   * An under-reported [deliveredInternalNames] can only cause a re-delivery, never a silent drop. Matching tolerates
   * `/` vs `.` and a trailing `.class`, as in [bodyWithoutSkipped].
   */
  fun bodyHoldingUndelivered(
    pendingBody: String,
    priorCommitted: Map<String, String>,
    deliveredInternalNames: Collection<String>,
  ): String {
    val delivered = deliveredInternalNames.mapTo(HashSet()) { normalizeName(it) }
    val prior = HashMap<String, String>(priorCommitted.size)
    for ((name, sha) in priorCommitted) prior[normalizeName(name)] = sha
    val out = LinkedHashMap<String, String>()
    for ((name, sha) in parse(pendingBody)) {
      val key = normalizeName(name)
      when {
        key in delivered -> out[name] = sha
        prior[key] == sha -> out[name] = sha
        else -> prior[key]?.let { out[name] = it }
      }
    }
    return serialize(out)
  }

  /**
   * [pendingBody] plus each [gathered] class it does not name; the body's own entry wins. The promote runs the result
   * through the same delivered / held / refused rules as the rest, so a named class enters the record only when the
   * app proved it holds those bytes. See `appOwnClassesTheRecordMisses`.
   */
  fun bodyNamingAlso(pendingBody: String, gathered: Map<String, String>): String {
    if (gathered.isEmpty()) return pendingBody
    val merged = LinkedHashMap(parse(pendingBody))
    for ((name, sha) in gathered) merged.putIfAbsent(name, sha)
    return serialize(merged)
  }

  /**
   * Internal-name normalisation shared by [bodyWithoutSkipped] and [bodyHoldingUndelivered]: the server reports JVM
   * internal names, but a caller may hold dotted FQNs or a `Foo.class` file name.
   */
  private fun normalizeName(s: String): String =
    s.trim().removeSuffix(".class").replace('.', '/')

  /**
   * The subset of [current] (internalName -> sha256hex) that changed vs [prior]: different bytes, or absent from
   * [prior]. An empty [prior] (first build, missing or corrupt) yields all of [current]. Ordered as [current].
   */
  fun changedSince(
    prior: Map<String, String>,
    current: Map<String, String>,
  ): Set<String> {
    if (prior.isEmpty()) return current.keys.toCollection(LinkedHashSet())
    val changed = LinkedHashSet<String>()
    for ((name, sha) in current) {
      if (prior[name] != sha) changed += name
    }
    return changed
  }
}
