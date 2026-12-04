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

import java.io.File

/**
 * Renders the manifest's `build` provenance stamp exactly as `OpStreamManifestWriter` (in
 * `:interpreter-compiler-pre`, not on this classpath) does, so the gate tests can hand
 * [pushOpStreamReloadOverSocket] a manifest that is genuinely fresh (its recorded digests match the
 * files on disk), genuinely stale (they do not), or degraded.
 *
 * A test that does not stamp its manifest is exercising the [ManifestProvenance.Unstamped] path on
 * purpose: that is still a supported shape (a manifest written without the stamp), it just may not back
 * a zero-update instant success.
 */
internal object ManifestStampTestSupport {

  /**
   * A `build` stamp object over [sources], hashing each file's current bytes (i.e. a fresh stamp) unless
   * [fpOf] overrides the digest; pass a constant to forge a stale one without touching the files.
   */
  fun stampJson(
    sources: List<File>,
    module: String = "test-module",
    status: String = MANIFEST_STAMP_STATUS_OK,
    fpOf: (File) -> String = { EmittedClassFingerprint.hash(it.readBytes()) },
  ): String {
    val rows = sources.map { ManifestStampSource(it.absolutePath, fpOf(it)) }
    val token = manifestStampToken(module, status, rows)
    val body = rows.joinToString(", ") { """{"path": ${quote(it.path)}, "fp": ${quote(it.fp)}}""" }
    return "{\"token\": ${quote(token)}, \"module\": ${quote(module)}, " +
      "\"status\": ${quote(status)}, \"sources\": [$body]}"
  }

  /** A source file with [text] under [dir], created on demand: the thing a stamp is evidence about. */
  fun sourceFile(dir: File, name: String = "Fixture.kt", text: String = "package demo\n"): File =
    File(dir.apply { mkdirs() }, name).apply { writeText(text) }

  private fun quote(s: String): String = buildString {
    append('"')
    for (c in s) when (c) {
      '"' -> append("\\\"")
      '\\' -> append("\\\\")
      else -> append(c)
    }
    append('"')
  }
}
