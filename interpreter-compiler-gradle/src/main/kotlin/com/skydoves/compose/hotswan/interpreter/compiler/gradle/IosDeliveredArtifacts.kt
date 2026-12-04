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
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Decides whether a product Gradle does not track is still exactly the one HotSwan delivered, and when it
 * is not, names why the work is being done again.
 *
 * Two iOS tasks produce something that cannot be declared as an `@OutputDirectory`:
 * [HotSwanIosDynamicFrameworkTask] writes over KGP's own `linkDebugFramework…` output directory (so the
 * topology needs no Xcode project change), and [HotSwanIosDynamicCachePackageTask] modifies the developer's
 * `.app` bundle in place. Two tasks declaring the same output directory are both permanently out of date in
 * Gradle, so declaring the framework directory would also cost KGP's link task its up-to-dateness. Without
 * an output, though, neither task can ever be `UP-TO-DATE`, and a relink plus a repackage would run on every
 * build.
 *
 * A marker file alone is not enough: a task whose only tracked output is a stamp stays `UP-TO-DATE` after the
 * real artifact is deleted, and so does `outputs.upToDateWhen { true }`. A developer who deletes the
 * framework, replaces the `.app` or cleans in Xcode would get a green build over a missing or foreign product.
 *
 * So a stamp records what was delivered: every file's path, length and modification time as it was left on
 * disk, and skipping requires every one of them to still match. The two failure directions are asymmetric (a
 * needless re-run costs seconds, a wrong skip ships a stale framework), so every uncertainty means "do the
 * work": no stamp, an unreadable stamp, an empty delivery, a missing file, any difference, or changed inputs.
 */
internal object IosDeliveredArtifacts {

  /** What one delivered file was: where it was written, how big it was, and when (in nanoseconds). */
  data class Identity(val path: String, val length: Long, val lastModifiedNanos: Long) {
    fun render(): String = "$path\t$length\t$lastModifiedNanos"
  }

  /** A recorded delivery: the inputs it was made from, and every file it left on disk. */
  data class Stamp(val inputs: String, val delivered: List<Identity>)

  /**
   * Guards the format, not the content. A stamp written by an older HotSwan is not parsed and not trusted;
   * it reads as "no delivery has been recorded", which does the work again.
   */
  const val STAMP_VERSION: String = "hotswan-ios-delivery-1"

  /**
   * `null` when [file] is not there: an absent file has no identity and can never match one.
   *
   * The modification time is read in nanoseconds rather than through [File.lastModified] (milliseconds):
   * rewriting a file with same-length content within one millisecond is indistinguishable at millisecond
   * resolution. On a filesystem with coarser timestamps this degrades to that resolution; APFS stores
   * nanoseconds, verified by [IosNoOpBuildSkipTest].
   */
  fun identityOf(file: File): Identity? {
    if (!file.isFile) return null
    val nanos = runCatching {
      Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        .lastModifiedTime().to(TimeUnit.NANOSECONDS)
    }.getOrElse { TimeUnit.MILLISECONDS.toNanos(file.lastModified()) }
    return Identity(file.path, file.length(), nanos)
  }

  /** Identities of [files], in a stable order, skipping any that is not a regular file. */
  fun identitiesOf(files: Iterable<File>): List<Identity> =
    files.mapNotNull(::identityOf).sortedBy { it.path }

  /**
   * A short, stable digest of everything that decides what the work would produce.
   *
   * Covers the untracked inputs only. Gradle already fingerprints the task's declared `@InputFiles`/`@Input`
   * properties, and the task is out of date on those before this is consulted; what Gradle cannot see is the
   * `@Internal` half (the cache closure, the generated stubs, the output path), and that belongs here.
   */
  fun fingerprint(parts: List<String>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    parts.forEach {
      digest.update(it.toByteArray())
      digest.update(0)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }

  fun render(stamp: Stamp): String = buildString {
    appendLine(STAMP_VERSION)
    appendLine(stamp.inputs)
    stamp.delivered.forEach { appendLine(it.render()) }
  }

  /** `null` for anything this version did not write, or cannot read back exactly. */
  fun parse(text: String): Stamp? {
    val lines = text.lineSequence().filter { it.isNotBlank() }.toList()
    if (lines.size < 2 || lines[0] != STAMP_VERSION) return null
    val delivered = lines.drop(2).map { line ->
      val parts = line.split('\t')
      if (parts.size != 3) return null
      val length = parts[1].toLongOrNull() ?: return null
      val modified = parts[2].toLongOrNull() ?: return null
      Identity(parts[0], length, modified)
    }
    return Stamp(inputs = lines[1], delivered = delivered)
  }

  /** Reads a stamp off disk; any absence or damage reads as "nothing was recorded". */
  fun read(file: File): Stamp? = runCatching { parse(file.readText()) }.getOrNull()

  fun write(file: File, stamp: Stamp) {
    file.parentFile?.mkdirs()
    file.writeText(render(stamp))
  }

  /**
   * Whether [file] is, right now and unchanged, the artifact [stamp] recorded delivering.
   *
   * This is [driftReason]'s question asked of one file with the inputs left out, which two callers need:
   *  - [HotSwanIosDynamicFrameworkTask] has to know, when a link refuses, whether the framework in KGP's
   *    output directory is HotSwan's own from an earlier build. If it is, falling back is not safe: the app
   *    would be built against a dynamic framework whose cache closure this build failed to produce, and `dyld`
   *    kills it at launch with `Library not loaded: @rpath/…`. [driftReason] cannot answer this because the
   *    inputs have always changed by then (that is why the link ran).
   *  - [HotSwanIosDynamicCachePackageTask] needs the same answer to agree with the task ahead of it: a
   *    framework HotSwan did not record delivering is one whose closure it must not ship.
   *
   * Every uncertainty answers `false` (no stamp, an unreadable one, a missing file, any difference): a needless
   * refusal costs the tier for one build, a wrong `true` ships an app that cannot launch.
   */
  fun records(stamp: Stamp?, file: File): Boolean {
    val now = identityOf(file) ?: return false
    return stamp != null && stamp.delivered.contains(now)
  }

  /**
   * Why the work has to be done again, or `null` when every delivered file is still where HotSwan left it,
   * unchanged, and nothing it was built from has changed. The reason is logged so a re-run is explained.
   */
  fun driftReason(stamp: Stamp?, inputs: String): String? {
    if (stamp == null) return "no delivery has been recorded for it yet"
    if (stamp.inputs != inputs) return "what it is built from changed"
    if (stamp.delivered.isEmpty()) return "the recorded delivery is empty, so it proves nothing"
    for (entry in stamp.delivered) {
      val now = identityOf(File(entry.path))
        ?: return "${entry.path} is no longer there"
      if (now.length != entry.length || now.lastModifiedNanos != entry.lastModifiedNanos) {
        return "${entry.path} has been replaced since HotSwan wrote it"
      }
    }
    return null
  }
}
