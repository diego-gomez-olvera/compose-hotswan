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
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A Mach-O image's `LC_UUID`, or `null` when the file is not a 64-bit Mach-O this can read.
 *
 * The identity of a dylib that survives what the delivery does to it: `install_name_tool` rewrites load commands and
 * `codesign` appends a signature, so the bundle's copy of the app cache never has the host copy's bytes, but both keep
 * the UUID the linker stamped. A resident delta binds into the app cache the running app loaded; this is how the host
 * tells whether its own `app/` cache is that image. Thin arm64/x86_64 and fat images are read; nothing is spawned.
 */
internal object IosMachOUuid {

  private const val MH_MAGIC_64 = 0xFEEDFACF.toInt()
  private const val FAT_MAGIC = 0xCAFEBABE.toInt()
  private const val LC_UUID = 0x1B
  private const val CPU_TYPE_ARM64 = 0x0100000C
  private const val MAX_FAT_SLICES = 16
  private const val MAX_LOAD_COMMANDS = 4096

  fun of(file: File): String? = runCatching {
    RandomAccessFile(file, "r").use { raf ->
      val magic = ByteBuffer.wrap(ByteArray(4).also { raf.readFully(it) }).order(ByteOrder.BIG_ENDIAN).int
      if (magic == FAT_MAGIC) {
        val count = raf.readInt()
        // A universal binary holds a handful of slices; anything else is not an image this reads.
        if (count !in 1..MAX_FAT_SLICES) return null
        val slices = (0 until count).map {
          val cpu = raf.readInt()
          raf.readInt() // cpusubtype
          val offset = raf.readInt().toLong() and 0xFFFFFFFFL
          raf.readInt() // size
          raf.readInt() // align
          cpu to offset
        }
        val offset = (slices.firstOrNull { it.first == CPU_TYPE_ARM64 } ?: slices.firstOrNull())?.second ?: return null
        thinAt(raf, offset)
      } else {
        thinAt(raf, 0L)
      }
    }
  }.getOrNull()

  private fun thinAt(raf: RandomAccessFile, offset: Long): String? {
    raf.seek(offset)
    val header = ByteArray(32).also { raf.readFully(it) }
    val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
    if (buf.getInt(0) != MH_MAGIC_64) return null
    val ncmds = buf.getInt(16)
    val end = offset + 32 + (buf.getInt(20).toLong() and 0xFFFFFFFFL) // sizeofcmds bounds the walk
    if (ncmds !in 0..MAX_LOAD_COMMANDS || end > raf.length()) return null
    var at = offset + 32
    repeat(ncmds) {
      if (at + 8 > end) return null
      raf.seek(at)
      val cmd = ByteArray(8).also { raf.readFully(it) }
      val c = ByteBuffer.wrap(cmd).order(ByteOrder.LITTLE_ENDIAN)
      val kind = c.getInt(0)
      val size = c.getInt(4)
      if (kind == LC_UUID) {
        val uuid = ByteArray(16).also { raf.readFully(it) }
        return uuid.joinToString("") { "%02X".format(it) }
      }
      if (size < 8) return null
      at += size
    }
    return null
  }
}
