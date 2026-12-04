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
package com.skydoves.compose.hotswan.bridge

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Which files a bridge caller may make the IDE read or write, even with a valid token. Pure, so the rules are
 * tested without a project.
 */
internal object BridgePathGuard {

  /** The bytes the screenshot endpoint sends, with the content type those bytes say they have. */
  class ServedImage(val bytes: ByteArray, val contentType: String)

  /** One screenshot of the current palette session: its timeline snapshot id (-1 for none) and its file. */
  data class SessionShot(val snapshotId: Int, val path: String)

  /**
   * True when [candidate] lies below [root] once `..` and symlinks are resolved. Compared as [Path] segments,
   * never as strings, so `/a/proj-evil` is not inside `/a/proj`.
   */
  fun isInside(root: File, candidate: File): Boolean {
    val rootPath = realPathOrNull(root) ?: return false
    val path = realPathOrNull(candidate) ?: return false
    return path != rootPath && path.startsWith(rootPath)
  }

  /** The registered file [requested] names, by exact resolved-path match, or null when it is none of them. */
  fun registeredFile(requested: String, registered: Collection<String>): File? {
    if (requested.isEmpty()) return null
    val target = realPathOrNull(File(requested)) ?: return null
    return registered.asSequence()
      .filter { it.isNotEmpty() }
      .firstOrNull { realPathOrNull(File(it)) == target }
      ?.let { target.toFile() }
  }

  /**
   * The palette screenshot endpoint's decision, confined to the current palette session ([sessionShots]): `id`
   * names a timeline snapshot the session recorded, `path` a file it registered, and in both cases only a real
   * PNG, JPEG or WebP is served. The narrower palette token can call this route, so any other timeline
   * snapshot is a 404 like any other file. Null means 404.
   */
  fun paletteScreenshot(
    params: Map<String, String>,
    snapshotFile: (Int) -> File?,
    sessionShots: () -> List<SessionShot>,
  ): ServedImage? {
    val file = when {
      // Matched against the file the session recorded for that id, since the timeline reuses ids after a clear.
      params.containsKey("id") -> params["id"]?.toIntOrNull()?.let { id ->
        val recorded = sessionShots().filter { it.snapshotId == id }.map { it.path }
        snapshotFile(id)?.let { registeredFile(it.path, recorded) }
      }
      params.containsKey("path") -> registeredFile(params.getValue("path"), sessionShots().map { it.path })
      else -> null
    } ?: return null
    return readImage(file)
  }

  /**
   * [file]'s bytes and the content type they say, or null when it is not a PNG, JPEG or WebP image. One open
   * and one read, so the bytes judged are the bytes served even if the file is replaced in between.
   */
  fun readImage(file: File): ServedImage? {
    if (!file.isFile) return null
    return file.inputStream().use { input ->
      val head = input.readNBytes(IMAGE_SNIFF_BYTES)
      val contentType = imageContentType(head) ?: return null
      ServedImage(head + input.readAllBytes(), contentType)
    }
  }

  /** The content type a file's first bytes ([head]) say, or null when they are not a PNG, JPEG or WebP image. */
  fun imageContentType(head: ByteArray): String? = when {
    head.startsWith(PNG_MAGIC) -> "image/png"
    head.startsWith(JPEG_MAGIC) -> "image/jpeg"
    head.startsWith(RIFF_MAGIC) && head.size >= IMAGE_SNIFF_BYTES &&
      head.copyOfRange(8, 12).contentEquals(WEBP_MAGIC) -> "image/webp"
    else -> null
  }

  /**
   * [file] with every symlink and junction resolved through the OS ([Path.toRealPath] on the deepest existing
   * ancestor), and the not-yet-existing rest appended. Null when the path cannot be resolved, which refuses it.
   */
  internal fun realPathOrNull(file: File): Path? = try {
    val absolute = file.toPath().toAbsolutePath()
    // NOFOLLOW_LINKS: a dangling link counts as existing, so toRealPath() fails on it and the path is refused.
    var existing: Path? = absolute
    while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.parent
    if (existing == null) {
      null
    } else {
      // The rest does not exist, so it holds no links; normalizing it only folds its own `..`.
      existing.toRealPath().resolve(existing.relativize(absolute)).normalize()
    }
  } catch (_: IOException) {
    null
  } catch (_: InvalidPathException) {
    null
  }

  private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
    size >= prefix.size && copyOfRange(0, prefix.size).contentEquals(prefix)

  private const val IMAGE_SNIFF_BYTES = 12
  private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
  private val JPEG_MAGIC = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
  private val RIFF_MAGIC = "RIFF".toByteArray(Charsets.US_ASCII)
  private val WEBP_MAGIC = "WEBP".toByteArray(Charsets.US_ASCII)
}
