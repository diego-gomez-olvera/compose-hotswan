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
 * Pins [staleDeliveredClassFilesIn] for the cross-module mirror.
 *
 * A mirror dir's already-confirmed `.class` files (current bytes recorded in the committed
 * fingerprint) are reported stale and dropped from the push gather, while:
 *  - a genuine edit (new hash, not yet committed) is kept and pushes, and
 *  - a failed push (no promote, so committed is not advanced) keeps the changed class in the next
 *    gather so it re-delivers,
 * matching the [HotReloadTask.push] / [BytecodeExtractorTask] confirm-on-push contract. A missing or
 * malformed sidecar reports nothing stale.
 */
class StaleCrossModuleMirrorFilterTest {

  @get:Rule val tmp = TemporaryFolder()

  /**
   * The app process the committed record was confirmed against. The hash cases run with a matching
   * stamp; the `restarted` case at the end pins the stamp guard.
   */
  private val session = "app-session-xmod"

  /** Minimal valid `.class` with [name] (internal). [variant] perturbs the bytes. */
  private fun classBytes(name: String, variant: Int = 0): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    if (variant != 0) {
      // A field whose name varies the emitted bytes (≈ a `<clinit>` value tweak).
      cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, "v$variant", "I", null, null).visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** Write `<dir>/<internalName>.class` with [bytes], creating parents. */
  private fun writeClass(dir: File, internalName: String, bytes: ByteArray): File {
    val f = File(dir, "$internalName.class")
    f.parentFile.mkdirs()
    f.writeBytes(bytes)
    return f
  }

  /** Stage the `.emitted-fingerprint.pending` sidecar naming [committedFile]. */
  private fun writePendingSidecar(mirrorDir: File, committedFile: File, current: Map<String, String>) {
    File(mirrorDir, EmittedClassFingerprint.PENDING_SIDECAR_NAME).writeText(
      EmittedClassFingerprint.serializePending(committedFile.absolutePath, current),
    )
  }

  @Test fun `delivered+promoted class is stale - genuine-edit class is kept`() {
    val mirror = tmp.newFolder("interp-crossmodule", "debug")
    val committed = tmp.newFile("debug.txt")

    // X = delivered and promoted (committed lists its current hash).
    val xBytes = classBytes("com/x/RouteXKt")
    val xFile = writeClass(mirror, "com/x/RouteXKt", xBytes)
    // Y = genuine edit: new bytes whose hash is not in the committed fingerprint.
    val yBytes = classBytes("com/x/RouteYKt", variant = 2)
    val yFile = writeClass(mirror, "com/x/RouteYKt", yBytes)

    // Committed fingerprint (= last confirmed push): X@currentHash, Y@old-hash.
    committed.writeText(
      EmittedClassFingerprint.serialize(
        linkedMapOf(
          "com/x/RouteXKt" to EmittedClassFingerprint.hash(xBytes),
          "com/x/RouteYKt" to "old-hash-from-a-prior-push",
        ),
        session,
      ),
    )
    // The pending sidecar (staged by the last extract) names the committed file.
    writePendingSidecar(
      mirror,
      committed,
      linkedMapOf(
        "com/x/RouteXKt" to EmittedClassFingerprint.hash(xBytes),
        "com/x/RouteYKt" to EmittedClassFingerprint.hash(yBytes),
      ),
    )

    val stale = staleDeliveredClassFilesIn(mirror, session)
    assertTrue("X is already-delivered ⇒ stale ⇒ dropped", xFile.absolutePath in stale)
    assertFalse("Y is a genuine (un-committed) edit ⇒ kept ⇒ pushes", yFile.absolutePath in stale)
    assertEquals(setOf(xFile.absolutePath), stale)
  }

  @Test fun `genuine edit - hash differs from committed - is kept (pushes)`() {
    val mirror = tmp.newFolder("xm", "debug")
    val committed = tmp.newFile("g.txt")
    val newBytes = classBytes("com/x/EditedKt", variant = 5)
    val f = writeClass(mirror, "com/x/EditedKt", newBytes)
    // Committed still holds the pre-edit hash, so current differs and the class is not stale.
    committed.writeText(
      EmittedClassFingerprint.serialize(mapOf("com/x/EditedKt" to "pre-edit-hash"), session),
    )
    writePendingSidecar(mirror, committed, mapOf("com/x/EditedKt" to EmittedClassFingerprint.hash(newBytes)))

    assertTrue("a class whose bytes differ from committed must push", staleDeliveredClassFilesIn(mirror, session).isEmpty())
  }

  @Test fun `failed push - no promote - class still un-confirmed - kept next gather`() {
    val mirror = tmp.newFolder("xm2", "debug")
    val committed = tmp.newFile("f.txt")
    val bytes = classBytes("com/x/PendingKt", variant = 3)
    val f = writeClass(mirror, "com/x/PendingKt", bytes)
    // A failed prior push never promoted, so committed is empty or at its old value;
    // here it has no entry for PendingKt (first-ever cross-module class).
    committed.writeText(EmittedClassFingerprint.serialize(mapOf("com/x/OtherKt" to "h"), session))
    writePendingSidecar(mirror, committed, mapOf("com/x/PendingKt" to EmittedClassFingerprint.hash(bytes)))

    val stale = staleDeliveredClassFilesIn(mirror, session)
    assertFalse("un-confirmed class must re-deliver, not be dropped", f.absolutePath in stale)
    assertTrue(stale.isEmpty())
  }

  @Test fun `missing sidecar - degrade SAFE - nothing reported stale (push everything)`() {
    val mirror = tmp.newFolder("xm3", "debug")
    val bytes = classBytes("com/x/NoSidecarKt")
    writeClass(mirror, "com/x/NoSidecarKt", bytes)
    // No `.emitted-fingerprint.pending` written, so the committed map can't be resolved:
    // deliver everything, never silently drop.
    assertTrue(staleDeliveredClassFilesIn(mirror, session).isEmpty())
  }

  @Test fun `malformed sidecar or missing committed file - degrade SAFE - nothing stale`() {
    val mirror = tmp.newFolder("xm4", "debug")
    val bytes = classBytes("com/x/MalformedKt")
    val f = writeClass(mirror, "com/x/MalformedKt", bytes)
    // (a) sidecar with no valid pending header ⇒ promoteTargetOf == null.
    File(mirror, EmittedClassFingerprint.PENDING_SIDECAR_NAME).writeText("garbage not a header")
    assertTrue("malformed sidecar ⇒ deliver", staleDeliveredClassFilesIn(mirror, session).isEmpty())
    // (b) valid header but the committed file does not exist on disk.
    writePendingSidecar(
      mirror,
      File(tmp.root, "does-not-exist.txt"),
      mapOf("com/x/MalformedKt" to EmittedClassFingerprint.hash(bytes)),
    )
    assertTrue("missing committed file ⇒ deliver", staleDeliveredClassFilesIn(mirror, session).isEmpty())
    // sanity: the class file is genuinely there.
    assertTrue(f.isFile)
  }

  @Test fun `non-directory or empty mirror returns empty`() {
    assertTrue(staleDeliveredClassFilesIn(File(tmp.root, "absent"), session).isEmpty())
    assertTrue(staleDeliveredClassFilesIn(tmp.newFolder("empty"), session).isEmpty())
  }

  /**
   * The app-session guard applies to the cross-module filter as well: an already-delivered claim
   * describes the process that was pushed to, and an `adb install`, force-stop or crash replaces that
   * process with one holding only install-time bytes.
   */
  @Test fun `app restarted since the record was written - the delivered class ships again`() {
    val mirror = tmp.newFolder("xm5", "debug")
    val committed = tmp.newFile("restart.txt")
    val bytes = classBytes("com/x/DeliveredKt", variant = 8)
    val f = writeClass(mirror, "com/x/DeliveredKt", bytes)
    committed.writeText(
      EmittedClassFingerprint.serialize(mapOf("com/x/DeliveredKt" to EmittedClassFingerprint.hash(bytes)), session),
    )
    writePendingSidecar(mirror, committed, mapOf("com/x/DeliveredKt" to EmittedClassFingerprint.hash(bytes)))

    assertTrue(
      "a new app process holds none of it ⇒ must re-deliver",
      staleDeliveredClassFilesIn(mirror, "app-session-after-reinstall").isEmpty(),
    )
    assertTrue("an unstamped record cannot license a drop either", staleDeliveredClassFilesIn(mirror, null).isEmpty())
    // Control: the thinning is intact for the process the record names.
    assertEquals(setOf(f.absolutePath), staleDeliveredClassFilesIn(mirror, session))
  }

  /**
   * The guard above only works if the withheld class is in the mirror.
   *
   * The push-side gate can only subtract from the gather. If the extractor published only the
   * classes whose bytes differ from the committed record, an app restart would leave the new process
   * without bodies that nothing puts back, because only the push knows which process the record
   * describes.
   *
   * The extractor cannot be instantiated in a unit-test JVM (its `extract()` needs real task inputs
   * and a Gradle project), so the rule is pinned at the source: the mirror writer must publish the
   * whole union and must not consult the committed record at all.
   */
  @Test fun `the extractor publishes every emitted class and never diffs the mirror itself`() {
    val code = extractorSource()
    val fn = code.indexOf("private fun emitCrossModuleMirror(")
    assertTrue("emitCrossModuleMirror not found — was the mirror writer renamed?", fn > 0)
    val body = code.substring(fn, code.indexOf("\n  private fun ", fn + 1).takeIf { it > fn } ?: code.length)
    assertFalse(
      "the mirror writer must NOT diff against the committed fingerprint: only the push knows " +
        "which app process that record describes, and a class filtered out here can never be put " +
        "back by the push-side gate (it is not in the gather at all).",
      body.contains("changedSince("),
    )
    assertFalse(
      "the mirror writer must not read the committed store either — it only stamps its path into " +
        "the pending sidecar.",
      body.contains("fpFile.takeIf") || body.contains("fpFile.readText"),
    )
    assertTrue(
      "the mirror must be written from the full emitted union",
      body.contains("for ((name, bytes) in union)"),
    )
    assertTrue(
      "the pending sidecar (committed-target path + this build's full fingerprint) must still be " +
        "staged — it is how the push finds the store to thin against AND to promote",
      body.contains("serializePending(fpFile.absolutePath, current)"),
    )
  }

  /** [StaleCrossModuleMirrorFilterTest]'s source reader for `BytecodeExtractorTask.kt`. */
  private fun extractorSource(): String {
    val rel = "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/BytecodeExtractorTask.kt"
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var found: File? = null
    while (dir != null && found == null) {
      found = File(dir, rel).takeIf { it.isFile }
        ?: File(dir, "interpreter-compiler-gradle/$rel").takeIf { it.isFile }
      dir = dir.parentFile
    }
    val file = requireNotNull(found) { "BytecodeExtractorTask.kt not found from ${System.getProperty("user.dir")}" }
    // Strip comments so a KDoc that mentions `changedSince(` cannot satisfy or break the pin.
    return buildString {
      for (raw in file.readLines()) {
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
        append(raw.substringBefore("// ")).append('\n')
      }
    }
  }
}
