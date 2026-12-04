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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class IosMachOUuidTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun le(vararg ints: Int): ByteArray =
    ByteBuffer.allocate(4 * ints.size).order(ByteOrder.LITTLE_ENDIAN).apply { ints.forEach { putInt(it) } }.array()

  private fun be(vararg ints: Int): ByteArray =
    ByteBuffer.allocate(4 * ints.size).order(ByteOrder.BIG_ENDIAN).apply { ints.forEach { putInt(it) } }.array()

  private fun uuid(seed: Int): ByteArray = ByteArray(16) { (seed * 16 + it).toByte() }

  private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02X".format(it) }

  /** A 64-bit thin image: [segments] 72-byte `LC_SEGMENT_64` commands, then `LC_UUID` (or none). */
  private fun thin(cpu: Int, id: ByteArray?, segments: Int = 2): ByteArray {
    val commands = ByteArrayOutputStream()
    repeat(segments) {
      commands.write(le(0x19, 72))
      commands.write(ByteArray(64))
    }
    if (id != null) {
      commands.write(le(0x1B, 24))
      commands.write(id)
    }
    val count = segments + if (id != null) 1 else 0
    return le(0xFEEDFACF.toInt(), cpu, 0, 6, count, commands.size(), 0, 0) + commands.toByteArray()
  }

  private fun file(bytes: ByteArray): File = tmp.newFile().apply { writeBytes(bytes) }

  @Test fun `a thin image's LC_UUID is read past the load commands before it`() {
    assertEquals(hex(uuid(1)), IosMachOUuid.of(file(thin(0x0100000C, uuid(1)))))
  }

  @Test fun `a fat image answers for its arm64 slice, wherever it sits`() {
    val x86 = thin(0x01000007, uuid(2))
    val arm = thin(0x0100000C, uuid(3))
    val headerSize = 8 + 2 * 20
    val armAt = headerSize + x86.size
    val fat = be(0xCAFEBABE.toInt(), 2) +
      be(0x01000007, 3, headerSize, x86.size, 0) +
      be(0x0100000C, 0, armAt, arm.size, 0) +
      x86 + arm
    assertEquals(hex(uuid(3)), IosMachOUuid.of(file(fat)))
  }

  @Test fun `a resident unit reaches only the app whose cache is this machine's, by LC_UUID`() {
    val host = File(tmp.newFolder("app", "ExampleApp-cache", "bin"), "libapp-cache.dylib").apply { writeBytes(thin(0x0100000C, uuid(5))) }
    val bundle = tmp.newFolder("Example.app")
    val copy = File(bundle, "Frameworks/${IosCacheRelocation.DEFAULT_SUBDIR}/${host.name}").apply { parentFile.mkdirs() }
    copy.writeBytes(thin(0x0100000C, uuid(5)) + ByteArray(64)) // relocated and signed: other bytes, the same UUID
    assertNull(iosResidentImageRefusalFor(listOf(host), bundle, "SIM"))
    copy.writeBytes(thin(0x0100000C, uuid(6)))
    val other = iosResidentImageRefusalFor(listOf(host), bundle, "SIM")!!
    assertTrue(other, other.contains("is not the one the installed app loaded"))
    copy.delete()
    assertTrue(iosResidentImageRefusalFor(listOf(host), bundle, "SIM")!!.contains("not built with the dynamic cache"))
    assertTrue(iosResidentImageRefusalFor(emptyList(), bundle, "SIM")!!.contains("no single app cache"))
    assertTrue(iosResidentImageRefusalFor(listOf(host, host), bundle, "SIM")!!.contains("no single app cache"))
    assertTrue(iosResidentImageRefusalFor(listOf(host), null, "SIM")!!.contains("could not be found on SIM"))
  }

  @Test fun `a hostile header is refused within its own bounds, not walked`() {
    // A slice count or a load-command count the file cannot hold, a command shorter than its own header,
    // and a UUID past `sizeofcmds` are each null, without reading past the image.
    val start = System.nanoTime()
    assertNull("2^31 fat slices", IosMachOUuid.of(file(be(0xCAFEBABE.toInt(), Int.MAX_VALUE) + ByteArray(64))))
    assertNull("2^31 load commands", IosMachOUuid.of(file(le(0xFEEDFACF.toInt(), 0x0100000C, 0, 6, Int.MAX_VALUE, 24, 0, 0) + ByteArray(64))))
    val shortCommand = le(0xFEEDFACF.toInt(), 0x0100000C, 0, 6, 1, 24, 0, 0) + le(0x19, 4) + ByteArray(16)
    assertNull("a command shorter than its own 8-byte header", IosMachOUuid.of(file(shortCommand)))
    val uuidPastCommands = thin(0x0100000C, uuid(7)).also { image ->
      // sizeofcmds (offset 20) covers the two segments only, so the LC_UUID after them is outside the load commands.
      val bounded = java.nio.ByteBuffer.wrap(image).order(java.nio.ByteOrder.LITTLE_ENDIAN)
      bounded.putInt(20, 2 * 72)
    }
    assertNull("an LC_UUID past sizeofcmds", IosMachOUuid.of(file(uuidPastCommands)))
    assertTrue("bounded, not walked", System.nanoTime() - start < 2_000_000_000L)
  }

  @Test fun `past the slice and load-command caps a readable image is still refused`() {
    // Discriminating on purpose: each of these holds a readable LC_UUID, so only the cap makes it null.
    val arm = thin(0x0100000C, uuid(8))
    val slices = 17
    val headerSize = 8 + slices * 20
    val entries = (0 until slices).fold(ByteArray(0)) { acc, _ -> acc + be(0x0100000C, 0, headerSize, arm.size, 0) }
    assertNull("17 slices", IosMachOUuid.of(file(be(0xCAFEBABE.toInt(), slices) + entries + arm)))
    assertNull("4,097 load commands", IosMachOUuid.of(file(thin(0x0100000C, uuid(9), segments = 4096))))
    assertEquals("4,096 is still read", hex(uuid(10)), IosMachOUuid.of(file(thin(0x0100000C, uuid(10), segments = 4095))))
  }

  @Test fun `a resident delta refuses an app installed after the process it would load into`() {
    assertTrue(iosResidentLaunchRefusal(launchStamp = 100L, installedAtMillis = 200L)!!.contains("relaunch it"))
    assertNull("launched after the install", iosResidentLaunchRefusal(launchStamp = 300L, installedAtMillis = 200L))
    assertNull("an unknown launch clock abstains", iosResidentLaunchRefusal(launchStamp = 0L, installedAtMillis = 200L))
  }

  @Test fun `a resident save asks simctl for the installed app once`() {
    // Every resident save runs this check, and each `get_app_container` spawn costs ~100 ms, so it asks once.
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var source: File? = null
    val rel = "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadIosTask.kt"
    while (dir != null && source == null) {
      source = listOf(File(dir, rel), File(dir, "interpreter-compiler-gradle/$rel")).firstOrNull { it.isFile }
      dir = dir.parentFile
    }
    val code = requireNotNull(source).readLines().filterNot { it.trimStart().startsWith("//") }.joinToString("\n")
    val body = code.substringAfter("private fun iosResidentImageRefusal(", "").substringBefore("\n  }\n")
    assertTrue("the check is where it was", body.isNotEmpty())
    assertEquals("one spawn", 1, Regex("""installedAppImage\(""").findAll(body).count())
    assertFalse("and not a second one through the stamp helper", "installedAppBundleStampMillis(" in body)
  }

  @Test fun `anything it cannot read is null, never a guess`() {
    assertNull("no LC_UUID", IosMachOUuid.of(file(thin(0x0100000C, null))))
    assertNull("not a Mach-O", IosMachOUuid.of(file("#!/bin/sh\necho not an image\n".toByteArray())))
    assertNull("truncated", IosMachOUuid.of(file(thin(0x0100000C, uuid(4)).copyOf(40))))
    assertNull("empty", IosMachOUuid.of(file(ByteArray(0))))
    assertNull("missing", IosMachOUuid.of(File(tmp.root, "absent.dylib")))
  }
}
