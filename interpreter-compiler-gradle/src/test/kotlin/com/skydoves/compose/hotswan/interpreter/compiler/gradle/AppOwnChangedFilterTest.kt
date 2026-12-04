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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File

/**
 * Pins [staleDeliveredAppOwnClassFilesIn], the app-own changed-class filter.
 *
 * It resolves this module's committed emitted fingerprint from its mirror's pending sidecar, then
 * reports which push-gather candidate `.class` files (under `interp/`, not the mirror dir) are already
 * delivered and promoted so the caller drops them. Dropping a changed class leaves the device running
 * stale bytecode with no crash, so every guard is inclusion-biased: a class is dropped only on an exact
 * committed-hash match; brand-new, changed, unconfirmed and unreadable classes all ship, and an
 * empty, absent or malformed committed record ships everything.
 *
 * A hash match proves the class equals what was pushed, not what the app currently holds, so a drop
 * also requires the record's app-session stamp to equal the session the live app reports. The hash
 * cases run with a matching stamp; the restarted, unstamped and no-session cases pin the stamp guard.
 */
class AppOwnChangedFilterTest {

  @get:Rule val tmp = TemporaryFolder()

  /** The app process the committed record was confirmed against (`Messages.Ok.processSessionId`). */
  private val session = "app-session-1111"

  /** Minimal valid `.class` with [name] (internal). [variant] perturbs the bytes. */
  private fun classBytes(name: String, variant: Int = 0): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    if (variant != 0) {
      cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, "v$variant", "I", null, null).visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** Write a candidate `.class` under the push-gather dir (the `interp/` analogue). */
  private fun writeClass(dir: File, internalName: String, bytes: ByteArray): File {
    val f = File(dir, "$internalName.class")
    f.parentFile.mkdirs()
    f.writeBytes(bytes)
    return f
  }

  /** Stage the mirror's pending sidecar naming [committedFile]. */
  private fun writePendingSidecar(mirrorDir: File, committedFile: File, current: Map<String, String>) {
    File(mirrorDir, EmittedClassFingerprint.PENDING_SIDECAR_NAME).writeText(
      EmittedClassFingerprint.serializePending(committedFile.absolutePath, current),
    )
  }

  /** Commit a record stamped with [stamp], the app process that confirmed it. */
  private fun commit(committedFile: File, fps: Map<String, String>, stamp: String? = session) =
    committedFile.writeText(EmittedClassFingerprint.serialize(LinkedHashMap(fps), stamp))

  @Test fun `unchanged class is dropped - changed class is kept`() {
    val mirror = tmp.newFolder("interp-crossmodule", "debug")
    val interp = tmp.newFolder("interp", "debug")
    val committed = tmp.newFile("debug.txt")

    val unchangedBytes = classBytes("com/app/HomeKt")
    val unchanged = writeClass(interp, "com/app/HomeKt", unchangedBytes)
    val changedBytes = classBytes("com/app/DetailKt", variant = 7)
    val changed = writeClass(interp, "com/app/DetailKt", changedBytes)

    // Committed (= last confirmed push): Home@currentHash, Detail@old hash.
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

    val stale = staleDeliveredAppOwnClassFilesIn(mirror, listOf(unchanged, changed), session)
    assertTrue("unchanged (committed hash matches) ⇒ dropped", unchanged.absolutePath in stale)
    assertFalse("changed (hash differs) ⇒ kept ⇒ pushes", changed.absolutePath in stale)
    assertEquals(setOf(unchanged.absolutePath), stale)
  }

  @Test fun `brand-new class - no committed entry - is shipped`() {
    val mirror = tmp.newFolder("xm", "debug")
    val interp = tmp.newFolder("ip", "debug")
    val committed = tmp.newFile("g.txt")
    val newBytes = classBytes("com/app/NewObjectKt", variant = 3) // a brand-new object
    val f = writeClass(interp, "com/app/NewObjectKt", newBytes)
    commit(committed, mapOf("com/app/OtherKt" to "h")) // no entry for NewObjectKt
    writePendingSidecar(mirror, committed, mapOf("com/app/NewObjectKt" to EmittedClassFingerprint.hash(newBytes)))

    assertTrue("a brand-new class must ship", staleDeliveredAppOwnClassFilesIn(mirror, listOf(f), session).isEmpty())
  }

  @Test fun `empty-prior committed - degrade SAFE - nothing dropped (ship all)`() {
    val mirror = tmp.newFolder("xm2", "debug")
    val interp = tmp.newFolder("ip2", "debug")
    val committed = tmp.newFile("empty.txt") // blank ⇒ parse ⇒ empty map
    val a = writeClass(interp, "com/app/AKt", classBytes("com/app/AKt"))
    val b = writeClass(interp, "com/app/BKt", classBytes("com/app/BKt", variant = 1))
    writePendingSidecar(mirror, committed, mapOf("com/app/AKt" to "x", "com/app/BKt" to "y"))

    assertTrue("empty committed ⇒ everything ships", staleDeliveredAppOwnClassFilesIn(mirror, listOf(a, b), session).isEmpty())
  }

  @Test fun `failed push - committed un-advanced - changed class re-delivers`() {
    val mirror = tmp.newFolder("xm3", "debug")
    val interp = tmp.newFolder("ip3", "debug")
    val committed = tmp.newFile("f.txt")
    val bytes = classBytes("com/app/PendingKt", variant = 4)
    val f = writeClass(interp, "com/app/PendingKt", bytes)
    // Last push failed, so it was never promoted and committed has no entry for PendingKt.
    commit(committed, mapOf("com/app/OtherKt" to "h"))
    writePendingSidecar(mirror, committed, mapOf("com/app/PendingKt" to EmittedClassFingerprint.hash(bytes)))

    assertTrue("un-confirmed class must re-deliver", staleDeliveredAppOwnClassFilesIn(mirror, listOf(f), session).isEmpty())
  }

  @Test fun `missing sidecar or committed or null dir - degrade SAFE - nothing dropped`() {
    val interp = tmp.newFolder("ip4", "debug")
    val f = writeClass(interp, "com/app/NoFpKt", classBytes("com/app/NoFpKt"))
    // (a) mirror dir with no sidecar.
    val mirrorNoSidecar = tmp.newFolder("xm4", "debug")
    assertTrue("missing sidecar ⇒ ship", staleDeliveredAppOwnClassFilesIn(mirrorNoSidecar, listOf(f), session).isEmpty())
    // (b) sidecar names a committed file that doesn't exist.
    val mirrorBadTarget = tmp.newFolder("xm5", "debug")
    writePendingSidecar(
      mirrorBadTarget,
      File(tmp.root, "absent.txt"),
      mapOf("com/app/NoFpKt" to EmittedClassFingerprint.hash(classBytes("com/app/NoFpKt"))),
    )
    assertTrue("missing committed file ⇒ ship", staleDeliveredAppOwnClassFilesIn(mirrorBadTarget, listOf(f), session).isEmpty())
    // (c) null mirror dir.
    assertTrue("null mirror ⇒ ship", staleDeliveredAppOwnClassFilesIn(null, listOf(f), session).isEmpty())
  }

  @Test fun `unreadable candidate is kept - never dropped`() {
    val mirror = tmp.newFolder("xm6", "debug")
    val interp = tmp.newFolder("ip6", "debug")
    val committed = tmp.newFile("u.txt")
    // A "class file" that isn't valid bytecode makes ClassReader throw, so it must be kept.
    val garbage = File(interp, "com/app/GarbageKt.class")
    garbage.parentFile.mkdirs()
    garbage.writeBytes(byteArrayOf(1, 2, 3, 4))
    commit(committed, mapOf("com/app/GarbageKt" to "anything"))
    writePendingSidecar(mirror, committed, mapOf("com/app/GarbageKt" to "anything"))

    assertTrue(
      "unreadable candidate ⇒ kept (never silently dropped)",
      staleDeliveredAppOwnClassFilesIn(mirror, listOf(garbage), session).isEmpty(),
    )
  }

  // ─── the record must describe the app we are talking to now ──────────────────────────────

  /**
   * An edited file was pushed and confirmed, then the APK was reinstalled, so the live process holds
   * the pre-edit bytes from the install-time DEX. Re-applying the same edit emits the very same bytes,
   * so the committed hash matches, but it matches a process that no longer exists. The session stamp
   * is what makes that checkable.
   */
  @Test fun `app restarted since the record was written - the matching-hash class still ships`() {
    val mirror = tmp.newFolder("xm7", "debug")
    val interp = tmp.newFolder("ip7", "debug")
    val committed = tmp.newFile("restart.txt")

    val editedBytes = classBytes("com/app/NiaAppKt", variant = 9)
    val edited = writeClass(interp, "com/app/NiaAppKt", editedBytes)
    // The previous process (session-1111) was pushed exactly these bytes and confirmed them.
    commit(committed, mapOf("com/app/NiaAppKt" to EmittedClassFingerprint.hash(editedBytes)))
    writePendingSidecar(mirror, committed, mapOf("com/app/NiaAppKt" to EmittedClassFingerprint.hash(editedBytes)))

    // Same record, same bytes, but the app was reinstalled, so we are talking to a new process.
    assertTrue(
      "a hash match against a DEAD process must never drop a class",
      staleDeliveredAppOwnClassFilesIn(mirror, listOf(edited), "app-session-2222-after-reinstall").isEmpty(),
    )
    // Control: with the same record and the same process, the filter still thins as before.
    assertEquals(
      "the thinning is intact whenever the record provably describes the live app",
      setOf(edited.absolutePath),
      staleDeliveredAppOwnClassFilesIn(mirror, listOf(edited), session),
    )
  }

  @Test fun `a record with no app-session stamp is never believed`() {
    val mirror = tmp.newFolder("xm8", "debug")
    val interp = tmp.newFolder("ip8", "debug")
    val committed = tmp.newFile("unstamped.txt")
    val bytes = classBytes("com/app/LegacyKt", variant = 2)
    val f = writeClass(interp, "com/app/LegacyKt", bytes)
    // A record written by an older plugin (or promoted while the app reported no id): the hash
    // matches, but nothing says which process it matches, so it cannot license a drop.
    commit(committed, mapOf("com/app/LegacyKt" to EmittedClassFingerprint.hash(bytes)), stamp = null)
    writePendingSidecar(mirror, committed, mapOf("com/app/LegacyKt" to EmittedClassFingerprint.hash(bytes)))

    assertTrue(
      "unstamped ⇒ unprovable ⇒ ship",
      staleDeliveredAppOwnClassFilesIn(mirror, listOf(f), session).isEmpty(),
    )
  }

  @Test fun `no device session - old runtime or unreachable app - drops nothing`() {
    val mirror = tmp.newFolder("xm9", "debug")
    val interp = tmp.newFolder("ip9", "debug")
    val committed = tmp.newFile("noprobe.txt")
    val bytes = classBytes("com/app/ProbeFailKt", variant = 5)
    val f = writeClass(interp, "com/app/ProbeFailKt", bytes)
    commit(committed, mapOf("com/app/ProbeFailKt" to EmittedClassFingerprint.hash(bytes)))
    writePendingSidecar(mirror, committed, mapOf("com/app/ProbeFailKt" to EmittedClassFingerprint.hash(bytes)))

    // The probe returned null (runtime older than this plugin, app unreachable, garbled reply)…
    assertTrue("null ⇒ ship", staleDeliveredAppOwnClassFilesIn(mirror, listOf(f), null).isEmpty())
    // …and a blank id is the same non-answer, not a wildcard that matches everything.
    assertTrue("blank ⇒ ship", staleDeliveredAppOwnClassFilesIn(mirror, listOf(f), "").isEmpty())
    assertTrue("blank stamp never matches a blank probe", staleDeliveredAppOwnClassFilesIn(mirror, listOf(f), "   ").isEmpty())
  }
}
