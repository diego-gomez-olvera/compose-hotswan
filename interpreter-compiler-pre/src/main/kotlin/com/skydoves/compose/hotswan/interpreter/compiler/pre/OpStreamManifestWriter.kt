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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import java.io.File
import java.security.MessageDigest

/**
 * One `reloadableDecls[]` entry: a top-level declaration's [key], content fingerprint [fp], and whether it is [covered]
 * (a converted composable in `composables[]`). For a covered declaration, a missing [sigFp] means the signature half is
 * unknown, which the gate must treat as "cannot prove the socket can carry this edit".
 */
internal data class ReloadableDecl(
  val key: String,
  val fp: String,
  val covered: Boolean,
  /**
   * SHA-256 of the signature span alone (everything before the body, defaults included); covered composables only. The
   * op-stream comes from the body while defaults live in the compiled shell, so a signature change is one the socket
   * push cannot carry and must take the full reload.
   */
  val sigFp: String? = null,
  /**
   * The source file the declaration was compiled from. Recorded by the compile that saw it, because "absent from the
   * manifest" cannot tell a deleted declaration from an uncompiled file. Omitted when null.
   */
  val source: String? = null,
  /** For a file-private function or property, the sorted keys of rows referencing it ([FilePrivateCallers]). */
  val callers: List<String>? = null,
  /**
   * The literal keys a covered row's op-stream reads as constants, which a literal patch cannot reach. Null when literal
   * reads are off (the IDE then assumes every literal of the file).
   */
  val blindLiterals: List<String>? = null,
  /** The keys the op-stream reads through the overlay (`OP_LOAD_LITERAL`), sorted. Null with [blindLiterals]. */
  val literalReads: List<String>? = null,
  /** The [literalReads] in the declaration's own body ([OpStreamProducer.ownLiteralKeysOf]). */
  val literalOwn: List<String>? = null,
  /** The paths of other files whose literals the op-stream reads as constants, sorted. Null with [blindLiterals]. */
  val literalForeign: List<String>? = null,
)

/** One `build.sources[]` entry: a source path and the SHA-256 of the bytes this compile read. */
internal data class ManifestStampSource(val path: String, val fp: String)

/**
 * The manifest's build-provenance stamp. [token] is a content digest of ([module], [status], [sources]), not a nonce, so
 * the reload task (in another daemon) can recompute it from the files on disk, and an up-to-date module still verifies.
 * Any [status] other than [OpStreamManifestWriter.STAMP_STATUS_OK] means the walk was degraded; it is part of the
 * token, so it cannot be edited away.
 */
internal data class ManifestStamp(
  val module: String,
  val status: String,
  val sources: List<ManifestStampSource>,
) {
  /** The content-derived provenance token; see [OpStreamManifestWriter.stampToken]. */
  val token: String get() = OpStreamManifestWriter.stampToken(module, status, sources)
}

/**
 * Writes `op-stream-manifest.json` (hand-rolled JSON: kotlinx.serialization is not on the compiler classpath).
 *
 * ```json
 * {
 *   "schemaVersion": 4,
 *   "count": <N>,
 *   "build": {"token": "<sha256>", "module": "<name>", "status": "ok", "sources": [{"path": "...", "fp": "<sha256>"}]},
 *   "composables": [
 *     {"funKey": <int>, "valueParamCount": <int>, "ops": [<int>, ...], "consts": [<const>, ...]}
 *   ],
 *   "reloadableDecls": [
 *     {"key": "com.app.HomeKt.Home(kotlin.String)", "fp": "<sha256>", "covered": true, "sigFp": "<sha256>"},
 *     {"key": "com.app.HomeKt.helper()", "fp": "<sha256>", "covered": false}
 *   ]
 * }
 * ```
 *
 * A const is `{"type":"I"|"B"|"S","value":...}`, `{"type":"VC","kind":<int>,"bits":<long>}`, `{"type":"FL"|"DB",
 * "bits":<long>}`, `{"type":"LN","value":<long>}` or `{"type":"NESTED","stream":{...}}`. `funKey` is the runtime's
 * `hotswanFunKey`; the fast-path wire request reads only `composables[]`, so every other key is additive. Optional
 * `reloadableDecls` fields are omitted when null.
 */
internal object OpStreamManifestWriter {

  const val SCHEMA_VERSION: Int = 4

  /** The path relative to the module's `build/` dir. */
  const val RELATIVE_PATH: String = "generated/hotswan-v2/op-stream-manifest.json"

  /** [ManifestStamp.status] for a complete, trustworthy walk; the only value the reload gate accepts. */
  const val STAMP_STATUS_OK: String = "ok"

  /** [ManifestStamp.status] when no source file could be hashed: freshness cannot be proven. */
  const val STAMP_STATUS_NO_SOURCES: String = "degraded:no-source-files"

  /** [ManifestStamp.status] when a declaration threw and was dropped, which must not read as "removed". */
  const val STAMP_STATUS_PARTIAL_WALK: String = "degraded:declaration-walk-failed"

  /** Domain prefix for [stampToken]; changing it invalidates every stamp (the safe direction). */
  private const val STAMP_TOKEN_DOMAIN: String = "hotswan-op-stream-manifest-stamp/v1"

  /**
   * `sha256(domain \n module \n status (\n path \t fp)*)` over path-sorted [sources]. Duplicated in
   * `:interpreter-compiler-gradle`'s `manifestStampToken` (no shared dependency); a drift reads as "not from this build".
   */
  fun stampToken(module: String, status: String, sources: List<ManifestStampSource>): String =
    sha256Hex(
      buildString {
        append(STAMP_TOKEN_DOMAIN).append('\n')
        append(module).append('\n')
        append(status)
        for (source in sources.sortedBy { it.path }) {
          append('\n').append(source.path).append('\t').append(source.fp)
        }
      },
    )

  /**
   * The manifest path, or null. Anchors on the source path's `src` ancestor (works on Kotlin/Native), else on the
   * class-output dir's `build` ancestor (JVM only); same strategy as `ExitRegistrarManifestWriter.outputFileFor`.
   */
  fun outputFileFor(sourceFilePath: String?, outputDirectory: File?): File? {
    if (sourceFilePath != null && sourceFilePath.isNotBlank()) {
      var dir: File? = File(sourceFilePath).absoluteFile.parentFile
      while (dir != null) {
        if (dir.name == "src") {
          val moduleRoot = dir.parentFile
          if (moduleRoot != null) return File(File(moduleRoot, "build"), RELATIVE_PATH)
        }
        dir = dir.parentFile
      }
    }
    if (outputDirectory != null) {
      var dir: File? = outputDirectory.absoluteFile
      while (dir != null) {
        if (dir.name == "build") return File(dir, RELATIVE_PATH)
        dir = dir.parentFile
      }
    }
    return null
  }

  /** Renders the manifest; `composables[]` sorted by funKey, [reloadableDecls] in the caller's order. */
  fun render(
    entries: Map<Int, OpStreamModel>,
    reloadableDecls: List<ReloadableDecl> = emptyList(),
    stamp: ManifestStamp? = null,
  ): String {
    val sorted = entries.entries.sortedBy { it.key }
    val sb = StringBuilder()
    sb.append("{\n")
    sb.append("  \"schemaVersion\": ").append(SCHEMA_VERSION).append(",\n")
    sb.append("  \"count\": ").append(sorted.size).append(",\n")
    if (stamp != null) sb.append("  \"build\": ").append(renderStamp(stamp)).append(",\n")
    sb.append("  \"composables\": [")
    if (sorted.isEmpty()) {
      sb.append("]")
    } else {
      sb.append('\n')
      sorted.forEachIndexed { i, (funKey, model) ->
        sb.append("    {\n")
        sb.append("      \"funKey\": ").append(funKey).append(",\n")
        sb.append("      \"valueParamCount\": ").append(model.valueParamCount).append(",\n")
        sb.append("      \"ops\": ").append(renderInts(model.ops)).append(",\n")
        sb.append("      \"consts\": ").append(renderConsts(model.consts)).append('\n')
        sb.append("    }")
        sb.append(if (i == sorted.lastIndex) "\n" else ",\n")
      }
      sb.append("  ]")
    }
    sb.append(",\n")
    sb.append("  \"reloadableDecls\": ").append(renderReloadableDecls(reloadableDecls)).append('\n')
    sb.append("}")
    return sb.toString()
  }

  /** Writes [render]'s output; the caller makes this best-effort, since a failed write must never break the compile. */
  fun write(
    outputFile: File,
    entries: Map<Int, OpStreamModel>,
    reloadableDecls: List<ReloadableDecl> = emptyList(),
    stamp: ManifestStamp? = null,
  ): File {
    outputFile.parentFile?.mkdirs()
    outputFile.writeText(render(entries, reloadableDecls, stamp))
    return outputFile
  }

  /**
   * The canonical op-stream JSON a covered composable's fingerprint is computed from (the same renderer as the wire),
   * so identical compiles agree and formatting-only edits change nothing.
   */
  fun canonicalModelJson(model: OpStreamModel): String =
    "{\"valueParamCount\": ${model.valueParamCount}, \"ops\": ${renderInts(model.ops)}, " +
      "\"consts\": ${renderConsts(model.consts)}}"

  /**
   * A covered composable's fingerprinted content: [canonicalModelJson] plus its [signatureSpan], because default
   * expressions are evaluated at the call site and never appear in the op-stream. Literal keys are stripped
   * ([OpStreamProducer.withoutLiteralKeys]): they are file offsets, so a line added above would move them.
   */
  fun coveredDeclFingerprintSource(model: OpStreamModel, signatureSpan: String): String =
    canonicalModelJson(OpStreamProducer.withoutLiteralKeys(model)) + "\n@signature:" + signatureSpan

  /** Keeps a signature digest distinct from any other digest of the same characters. */
  private const val SIGNATURE_FP_DOMAIN: String = "hotswan-op-stream-signature/v1\n"

  /**
   * [ReloadableDecl.sigFp]. `fp` answers "did anything change"; this answers "did the part the op-stream cannot carry
   * change", so the gate can choose the full reload instead of a push that changes nothing on screen.
   */
  fun signatureFingerprint(signatureSpan: String): String = sha256Hex(SIGNATURE_FP_DOMAIN + signatureSpan)

  /** SHA-256 hex, matching `EmittedClassFingerprint.hash` in `:interpreter-compiler-gradle` (not on this classpath). */
  fun sha256Hex(bytes: ByteArray): String {
    val md = MessageDigest.getInstance("SHA-256")
    md.update(bytes)
    return md.digest().joinToString("") { "%02x".format(it) }
  }

  /** SHA-256 (lowercase hex) of [text]'s UTF-8 bytes. */
  fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

  /** The `build` provenance object: `token`/`module`/`status` plus one `{"path","fp"}` row per source file. */
  private fun renderStamp(stamp: ManifestStamp): String {
    val sb = StringBuilder()
    sb.append("{\n")
    sb.append("    \"token\": ").append(jsonString(stamp.token)).append(",\n")
    sb.append("    \"module\": ").append(jsonString(stamp.module)).append(",\n")
    sb.append("    \"status\": ").append(jsonString(stamp.status)).append(",\n")
    sb.append("    \"sources\": ")
    if (stamp.sources.isEmpty()) {
      sb.append("[]\n")
    } else {
      sb.append("[\n")
      // Path-sorted, like the token digest, so identical compiles render identical bytes.
      val sorted = stamp.sources.sortedBy { it.path }
      sorted.forEachIndexed { i, source ->
        sb.append("      {\"path\": ").append(jsonString(source.path))
          .append(", \"fp\": ").append(jsonString(source.fp)).append('}')
        sb.append(if (i == sorted.lastIndex) "\n" else ",\n")
      }
      sb.append("    ]\n")
    }
    sb.append("  }")
    return sb.toString()
  }

  private fun renderReloadableDecls(decls: List<ReloadableDecl>): String {
    if (decls.isEmpty()) return "[]"
    val sb = StringBuilder()
    sb.append("[\n")
    decls.forEachIndexed { i, d ->
      sb.append("    {\"key\": ").append(jsonString(d.key))
        .append(", \"fp\": ").append(jsonString(d.fp))
        .append(", \"covered\": ").append(d.covered)
      // Omitted rather than `null`: readers treat both alike, and uncovered rows stay unchanged.
      d.sigFp?.let { sb.append(", \"sigFp\": ").append(jsonString(it)) }
      d.source?.let { sb.append(", \"source\": ").append(jsonString(it)) }
      d.callers?.let { keys -> sb.append(", \"callers\": ").append(keys.joinToString(", ", "[", "]") { jsonString(it) }) }
      d.blindLiterals?.let { keys ->
        sb.append(", \"blindLiterals\": ").append(keys.joinToString(", ", "[", "]") { jsonString(it) })
      }
      d.literalReads?.let { keys ->
        sb.append(", \"literalReads\": ").append(keys.joinToString(", ", "[", "]") { jsonString(it) })
      }
      d.literalOwn?.let { keys ->
        sb.append(", \"literalOwn\": ").append(keys.joinToString(", ", "[", "]") { jsonString(it) })
      }
      d.literalForeign?.let { paths ->
        sb.append(", \"literalForeign\": ").append(paths.joinToString(", ", "[", "]") { jsonString(it) })
      }
      sb.append('}')
      sb.append(if (i == decls.lastIndex) "\n" else ",\n")
    }
    sb.append("  ]")
    return sb.toString()
  }

  private fun renderInts(ops: IntArray): String =
    ops.joinToString(prefix = "[", postfix = "]", separator = ", ")

  private fun renderConsts(consts: List<Const>): String {
    if (consts.isEmpty()) return "[]"
    return consts.joinToString(prefix = "[", postfix = "]", separator = ", ") { renderConst(it) }
  }

  private fun renderConst(const: Const): String = when (const) {
    is Const.I -> "{\"type\": \"I\", \"value\": ${const.value}}"
    is Const.B -> "{\"type\": \"B\", \"value\": ${const.value}}"
    is Const.S -> "{\"type\": \"S\", \"value\": ${jsonString(const.value)}}"
    // A plain decimal Long, which the Gradle MiniJson reader parses with `toLong()`, so full-range ARGB values survive.
    is Const.ValueClass -> "{\"type\": \"VC\", \"kind\": ${const.kindTag}, \"bits\": ${const.payloadBits}}"
    // Floats and doubles travel as raw bits: lossless, and `NaN`/`Infinity` are not valid JSON.
    is Const.F -> "{\"type\": \"FL\", \"bits\": ${const.value.toRawBits()}}"
    is Const.L -> "{\"type\": \"LN\", \"value\": ${const.value}}"
    is Const.D -> "{\"type\": \"DB\", \"bits\": ${const.value.toRawBits()}}"
    is Const.Nested -> {
      val s = const.stream
      "{\"type\": \"NESTED\", \"stream\": {\"ops\": ${renderInts(s.ops)}, " +
        "\"consts\": ${renderConsts(s.consts)}, \"valueParamCount\": ${s.valueParamCount}}}"
    }
  }

  private fun jsonString(s: String): String {
    val out = StringBuilder(s.length + 2)
    out.append('"')
    for (c in s) {
      when (c) {
        '"' -> out.append("\\\"")
        '\\' -> out.append("\\\\")
        '\n' -> out.append("\\n")
        '\r' -> out.append("\\r")
        '\t' -> out.append("\\t")
        else -> if (c < ' ') out.append("\\u%04x".format(c.code)) else out.append(c)
      }
    }
    out.append('"')
    return out.toString()
  }
}
