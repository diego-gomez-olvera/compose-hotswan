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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File

/**
 * **[staleDeliveredAppOwnWithSurvivorBytes] single-read cache.**
 *
 * The app-own filter pass already reads each candidate's bytes and `ClassReader.className`, so the
 * Base64 encode loop need not re-read and re-parse the same survivors. This single-pass twin returns the
 * same stale set as [staleDeliveredAppOwnClassFilesIn] and a `File → (bytes, internalName)` cache for
 * the survivors, so the encode loop touches each `.class` once. The cache holds only successfully read
 * and parsed survivors; stale, unreadable, and degrade-safe (empty committed) candidates are absent, so
 * the encode loop's own read and skip-on-unreadable path still handles them.
 */
class AppOwnSurvivorBytesTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun classBytes(name: String, variant: Int = 0): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    if (variant != 0) {
      cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, "v$variant", "I", null, null).visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun writeClass(dir: File, internalName: String, bytes: ByteArray): File {
    val f = File(dir, "$internalName.class")
    f.parentFile.mkdirs()
    f.writeBytes(bytes)
    return f
  }

  private fun writePendingSidecar(mirrorDir: File, committedFile: File, current: Map<String, String>) {
    File(mirrorDir, EmittedClassFingerprint.PENDING_SIDECAR_NAME).writeText(
      EmittedClassFingerprint.serializePending(committedFile.absolutePath, current),
    )
  }

  /** The app process the record was confirmed against; a drop needs it to still be live. */
  private val session = "app-session-survivor"

  private fun commit(committedFile: File, fps: Map<String, String>) =
    committedFile.writeText(EmittedClassFingerprint.serialize(LinkedHashMap(fps), session))

  @Test fun `stale set matches the legacy function and survivors carry correct bytes+name`() {
    val mirror = tmp.newFolder("interp-crossmodule", "debug")
    val interp = tmp.newFolder("interp", "debug")
    val committed = tmp.newFile("debug.txt")

    val unchangedBytes = classBytes("com/app/HomeKt")
    val unchanged = writeClass(interp, "com/app/HomeKt", unchangedBytes)
    val changedBytes = classBytes("com/app/DetailKt", variant = 7)
    val changed = writeClass(interp, "com/app/DetailKt", changedBytes)

    commit(
      committed,
      linkedMapOf(
        "com/app/HomeKt" to EmittedClassFingerprint.hash(unchangedBytes),
        "com/app/DetailKt" to "old-hash-from-a-prior-push",
      ),
    )
    writePendingSidecar(
      mirror,
      committed,
      linkedMapOf(
        "com/app/HomeKt" to EmittedClassFingerprint.hash(unchangedBytes),
        "com/app/DetailKt" to EmittedClassFingerprint.hash(changedBytes),
      ),
    )

    val candidates = listOf(unchanged, changed)
    val result = staleDeliveredAppOwnWithSurvivorBytes(mirror, candidates, session)

    // 1) The stale set is exactly the one [staleDeliveredAppOwnClassFilesIn] returns.
    assertEquals(
      staleDeliveredAppOwnClassFilesIn(mirror, candidates, session),
      result.stalePaths,
    )
    assertEquals(setOf(unchanged.absolutePath), result.stalePaths)

    // 2) The survivor (changed) is cached with exactly the bytes and internal name the encode
    //    loop would otherwise re-read and re-parse.
    val survivor = result.survivorBytes[changed]
    assertTrue("changed survivor must be cached", survivor != null)
    assertArrayEquals("cached bytes == on-disk bytes", changedBytes, survivor!!.first)
    assertEquals("com/app/DetailKt", survivor.second)
    assertEquals("cached name == ASM-parsed name", ClassReader(changedBytes).className, survivor.second)

    // 3) The stale (unchanged) candidate is not in the survivor cache (it's dropped anyway).
    assertNull(result.survivorBytes[unchanged])
  }

  @Test fun `degrade-SAFE empty committed - no survivor cache - encode loop reads as before`() {
    val mirror = tmp.newFolder("xm", "debug")
    val interp = tmp.newFolder("ip", "debug")
    val committed = tmp.newFile("empty.txt") // blank ⇒ empty committed map
    val a = writeClass(interp, "com/app/AKt", classBytes("com/app/AKt"))
    writePendingSidecar(mirror, committed, mapOf("com/app/AKt" to "x"))

    val result = staleDeliveredAppOwnWithSurvivorBytes(mirror, listOf(a), session)
    assertTrue("empty committed ⇒ nothing stale", result.stalePaths.isEmpty())
    assertTrue(
      "empty committed ⇒ no survivor cache ⇒ encode loop reads (unchanged behaviour)",
      result.survivorBytes.isEmpty(),
    )
  }

  @Test fun `unreadable candidate is absent from the survivor cache - never kept as a survivor`() {
    val mirror = tmp.newFolder("xm2", "debug")
    val interp = tmp.newFolder("ip2", "debug")
    val committed = tmp.newFile("u.txt")
    val garbage = File(interp, "com/app/GarbageKt.class")
    garbage.parentFile.mkdirs()
    garbage.writeBytes(byteArrayOf(1, 2, 3, 4))
    // A real changed class alongside the garbage, so committed is non-empty (cache active).
    val realBytes = classBytes("com/app/RealKt", variant = 2)
    val real = writeClass(interp, "com/app/RealKt", realBytes)
    commit(committed, mapOf("com/app/RealKt" to "old"))
    writePendingSidecar(
      mirror,
      committed,
      mapOf("com/app/RealKt" to EmittedClassFingerprint.hash(realBytes), "com/app/GarbageKt" to "x"),
    )

    val result = staleDeliveredAppOwnWithSurvivorBytes(mirror, listOf(garbage, real), session)
    assertNull("unreadable ⇒ not a survivor ⇒ encode loop re-reads + skips", result.survivorBytes[garbage])
    assertFalse("unreadable is never reported stale", garbage.absolutePath in result.stalePaths)
    assertTrue("the real changed class IS a cached survivor", result.survivorBytes.containsKey(real))
  }

  /**
   * The single-pass twin must decline for the same reason the plain filter does, and it must not
   * leave a half-built survivor cache behind when it declines.
   */
  @Test fun `app restarted - nothing stale and no survivor cache - the encode loop reads everything`() {
    val mirror = tmp.newFolder("xm3", "debug")
    val interp = tmp.newFolder("ip4", "debug")
    val committed = tmp.newFile("restart.txt")
    val bytes = classBytes("com/app/DeliveredKt", variant = 4)
    val f = writeClass(interp, "com/app/DeliveredKt", bytes)
    commit(committed, mapOf("com/app/DeliveredKt" to EmittedClassFingerprint.hash(bytes)))
    writePendingSidecar(mirror, committed, mapOf("com/app/DeliveredKt" to EmittedClassFingerprint.hash(bytes)))

    val restarted = staleDeliveredAppOwnWithSurvivorBytes(mirror, listOf(f), "app-session-NEW")
    assertTrue("a dead process's record drops nothing", restarted.stalePaths.isEmpty())
    assertTrue("and leaves no partial survivor cache", restarted.survivorBytes.isEmpty())
    // Control: same record, same process, so the thinning still happens.
    assertEquals(
      setOf(f.absolutePath),
      staleDeliveredAppOwnWithSurvivorBytes(mirror, listOf(f), session).stalePaths,
    )
  }

  @Test fun `null mirror dir - empty result - encode loop unchanged`() {
    val interp = tmp.newFolder("ip3", "debug")
    val f = writeClass(interp, "com/app/NoFpKt", classBytes("com/app/NoFpKt"))
    val result = staleDeliveredAppOwnWithSurvivorBytes(null, listOf(f), session)
    assertTrue(result.stalePaths.isEmpty())
    assertTrue(result.survivorBytes.isEmpty())
  }
}
