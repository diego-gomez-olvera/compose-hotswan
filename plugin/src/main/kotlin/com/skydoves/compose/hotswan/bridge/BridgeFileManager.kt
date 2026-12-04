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

import com.intellij.openapi.diagnostic.Logger
import java.io.File
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Publishes the bridge's port and token in `<project>/.hotswan/bridge.json` for the MCP server.
 *
 * The token is the bridge's only credential, so the file is owner-only from the moment it exists: it is
 * written to a temp file created 0600 inside a 0700 directory, then moved into place atomically.
 *
 * A cloned repository controls what already sits at `.hotswan`, so nothing here follows a link: a symlinked
 * or foreign-owned `.hotswan` is refused, and files inside it are replaced by rename, never written through.
 */
object BridgeFileManager {

  internal const val DIR_NAME = ".hotswan"
  internal const val BRIDGE_FILE_NAME = "bridge.json"
  private const val GITIGNORE_NAME = ".gitignore"
  private const val TEMP_PREFIX = "bridge"
  private const val TEMP_SUFFIX = ".json.tmp"

  private val ownerOnlyDir = PosixFilePermissions.fromString("rwx------")
  private val ownerOnlyFile = PosixFilePermissions.fromString("rw-------")
  private val nonPosixLogged = AtomicBoolean(false)
  private val chmodFailureLogged = AtomicBoolean(false)

  /** @throws IOException when `.hotswan` is a link, not a directory, or (on POSIX) owned by another account. */
  fun writeBridgeFile(projectDir: String, port: Int, token: String, projectName: String) {
    val dir = File(projectDir, DIR_NAME).toPath()
    val posix = isPosix(dir)
    ensureRealDirectory(dir, posix)
    if (posix) restrictToOwner(dir)

    val json = """{"port":$port,"token":${bridgeJsonQuote(token)},"projectName":${bridgeJsonQuote(projectName)},""" +
      """"pid":${ProcessHandle.current().pid()}}"""
    replaceAtomically(dir, BRIDGE_FILE_NAME, json, posix)
    if (!isGitignoreCurrent(dir)) replaceAtomically(dir, GITIGNORE_NAME, "*\n", posix)
  }

  fun deleteBridgeFile(projectDir: String) {
    val dir = File(projectDir, DIR_NAME)
    // Never through a link: listing and deleting would act on wherever it points.
    if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return
    File(dir, BRIDGE_FILE_NAME).delete()
    // A write interrupted between create and move leaves its temp file behind, token included.
    dir.listFiles { file -> file.name.startsWith(TEMP_PREFIX) && file.name.endsWith(TEMP_SUFFIX) }
      ?.forEach { it.delete() }
    // Our own .gitignore must not keep an otherwise empty directory alive.
    val remaining = dir.list()?.toSet() ?: return
    if (remaining.isEmpty() || remaining == setOf(GITIGNORE_NAME)) {
      File(dir, GITIGNORE_NAME).delete()
      dir.delete()
    }
  }

  private fun isPosix(dir: Path): Boolean {
    val existing = generateSequence(dir) { it.parent }.firstOrNull { Files.exists(it) }
    val fileSystem = existing?.fileSystem ?: FileSystems.getDefault()
    val posix = "posix" in fileSystem.supportedFileAttributeViews()
    if (!posix && nonPosixLogged.compareAndSet(false, true)) {
      log.info(
        "[hotswan] $dir is on a file system without POSIX permissions; bridge.json is protected only by " +
          "the directory's inherited access rules.",
      )
    }
    return posix
  }

  private fun ensureRealDirectory(dir: Path, posix: Boolean) {
    if (Files.isSymbolicLink(dir) || (Files.exists(dir, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS))) {
      throw IOException(
        "$dir is a symbolic link or not a directory, so HotSwan will not write its bridge token through it. " +
          "Remove it and reopen the project.",
      )
    }
    if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return
    if (posix) {
      Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(ownerOnlyDir))
    } else {
      Files.createDirectory(dir)
    }
  }

  /**
   * Refuses a `.hotswan` another account owns, then makes it 0700 (older versions created it 0755). The owner is
   * compared with a file this process just created there, so a mount that maps owners consistently still passes.
   * POSIX only: Windows ACLs often name a group (Administrators) as the owner of the user's own files.
   */
  private fun restrictToOwner(dir: Path) {
    val probe = Files.createTempFile(dir, TEMP_PREFIX, TEMP_SUFFIX, PosixFilePermissions.asFileAttribute(ownerOnlyFile))
    try {
      val self = Files.getOwner(probe)
      val owner = Files.getOwner(dir, LinkOption.NOFOLLOW_LINKS)
      if (owner != self) {
        throw IOException(
          "$dir belongs to '${owner.name}', not to '${self.name}', so another account could read or replace " +
            "the bridge token there. Remove it and reopen the project.",
        )
      }
    } finally {
      Files.deleteIfExists(probe)
    }
    try {
      Files.setPosixFilePermissions(dir, ownerOnlyDir)
    } catch (e: IOException) {
      // A mount that ignores modes (vfat, some network shares) cannot be tightened; the file is still 0600.
      if (chmodFailureLogged.compareAndSet(false, true)) {
        log.warn("[hotswan] could not restrict $dir to its owner; bridge.json itself is still owner-only", e)
      }
    }
  }

  // The nested `*` keeps the whole directory out of git, so the user's own .gitignore is never edited.
  private fun isGitignoreCurrent(dir: Path): Boolean {
    val gitignore = dir.resolve(GITIGNORE_NAME)
    return Files.isRegularFile(gitignore, LinkOption.NOFOLLOW_LINKS) && Files.readString(gitignore).trim() == "*"
  }

  /** Writes a temp file (0600 on POSIX) and renames it over [name]; a link there is replaced, not followed. */
  private fun replaceAtomically(dir: Path, name: String, content: String, posix: Boolean) {
    val temp = if (posix) {
      Files.createTempFile(dir, TEMP_PREFIX, TEMP_SUFFIX, PosixFilePermissions.asFileAttribute(ownerOnlyFile))
    } else {
      Files.createTempFile(dir, TEMP_PREFIX, TEMP_SUFFIX)
    }
    try {
      Files.writeString(temp, content)
      Files.move(temp, dir.resolve(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
      Files.deleteIfExists(temp)
    }
  }

  private val log: Logger get() = Logger.getInstance(BridgeFileManager::class.java)
}
