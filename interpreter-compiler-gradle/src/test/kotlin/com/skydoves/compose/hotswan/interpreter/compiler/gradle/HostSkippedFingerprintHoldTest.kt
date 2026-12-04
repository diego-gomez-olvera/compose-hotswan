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
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File

/**
 * A fingerprint may only advance for a class that was delivered.
 *
 * The committed emitted fingerprint is the record of "what the running app actually has"; the
 * next build's `changedSince(committed, current)` (and the app-own and stale-mirror push filters
 * keyed off the same file) will not re-deliver a class whose committed hash already equals its
 * current bytes. Advancing it for bytecode that never left the machine would make that class
 * silently stale until the file changes again.
 *
 * Two host-side paths in [HotReloadTask.push] withhold classes after the changed-set diff:
 *  1. `-Dhotswan.only=<substr>`, the large-app payload filter;
 *  2. an ASM-unparseable `.class`, which is `continue`d in the encode loop and cannot even be
 *     named (so a `skippedRClasses`-style skip list could not express it; hence the delivered-set
 *     formulation under test here).
 *
 * These tests drive the real promote ([promotePendingFingerprintIn]) across two reloads and
 * assert the withheld class is re-sent on the second one.
 */
class HostSkippedFingerprintHoldTest {

  @get:Rule val tmp = TemporaryFolder()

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

  private fun writeClass(dir: File, internalName: String, bytes: ByteArray): File =
    File(dir, "$internalName.class").apply {
      parentFile.mkdirs()
      writeBytes(bytes)
    }

  /** Stage the mirror's pending sidecar (what `extract<V>InterpClasses` writes each build). */
  private fun writePendingSidecar(mirrorDir: File, committedFile: File, current: Map<String, String>) {
    File(mirrorDir, EmittedClassFingerprint.PENDING_SIDECAR_NAME).writeText(
      EmittedClassFingerprint.serializePending(committedFile.absolutePath, current),
    )
  }

  private fun committedOf(f: File): Map<String, String> =
    EmittedClassFingerprint.parse(f.takeIf { it.isFile }?.readText())

  // ── (1) `-Dhotswan.only`: the withheld class must re-deliver ──────────────────────────────

  /**
   * The end-to-end property, across two reloads: edit A and B, push reload #1 with
   * `-Dhotswan.only=A` (so only A is delivered), then run reload #2's push filter. B must still
   * be in the gather; promoting B's new hash on reload #1 would make the push filter report it
   * "already delivered" on reload #2.
   */
  @Test fun `a class the -Dhotswan-only filter withheld is re-sent on the next reload`() {
    val mirror = tmp.newFolder("interp-crossmodule", "debug")
    val interp = tmp.newFolder("interp", "debug")
    val committed = File(tmp.newFolder("emitted-fingerprint"), "debug.txt")

    // Both classes were edited this build (their committed entries are the pre-edit hashes).
    val aBytes = classBytes("com/app/MainActivity", variant = 1)
    val bBytes = classBytes("com/app/DetailScreenKt", variant = 2)
    val a = writeClass(interp, "com/app/MainActivity", aBytes)
    val b = writeClass(interp, "com/app/DetailScreenKt", bBytes)
    committed.writeText(
      EmittedClassFingerprint.serialize(
        linkedMapOf(
          "com/app/MainActivity" to "pre-edit-hash-a",
          "com/app/DetailScreenKt" to "pre-edit-hash-b",
        ),
      ),
    )
    writePendingSidecar(
      mirror,
      committed,
      linkedMapOf(
        "com/app/MainActivity" to EmittedClassFingerprint.hash(aBytes),
        "com/app/DetailScreenKt" to EmittedClassFingerprint.hash(bBytes),
      ),
    )

    // Reload #1, `-Dhotswan.only=MainActivity`: only A reaches the app.
    val target = promotePendingFingerprintIn(
      dir = mirror,
      skippedClasses = emptyList(),
      deliveredInternalNames = listOf("com/app/MainActivity"),
    )
    assertEquals(committed.absolutePath, target?.absolutePath)

    val afterPush = committedOf(committed)
    assertEquals(
      "the DELIVERED class advances to its pushed hash",
      EmittedClassFingerprint.hash(aBytes),
      afterPush["com/app/MainActivity"],
    )
    assertEquals(
      "the WITHHELD class must keep its last CONFIRMED hash — advancing it makes the edit " +
        "silently stale forever",
      "pre-edit-hash-b",
      afterPush["com/app/DetailScreenKt"],
    )

    // Reload #2: the same build outputs (extract is UP-TO-DATE, so the sidecar is unchanged).
    val filter = staleDeliveredAppOwnWithSurvivorBytes(mirror, listOf(a, b))
    assertTrue("A was delivered ⇒ the push diff drops it", a.absolutePath in filter.stalePaths)
    assertFalse(
      "B never reached the app ⇒ it MUST still be gathered and pushed",
      b.absolutePath in filter.stalePaths,
    )
    assertEquals("com/app/DetailScreenKt", filter.survivorBytes[b]?.second)

    // ...and `changedSince` (the cross-module mirror producer) agrees B is still outstanding.
    val changed = EmittedClassFingerprint.changedSince(
      prior = committedOf(committed),
      current = linkedMapOf(
        "com/app/MainActivity" to EmittedClassFingerprint.hash(aBytes),
        "com/app/DetailScreenKt" to EmittedClassFingerprint.hash(bBytes),
      ),
    )
    assertEquals(setOf("com/app/DetailScreenKt"), changed)
  }

  // ── (2) the ASM-unreadable skip: same hold, expressed without a name ──────────────────────

  /**
   * The encode loop `continue`s on an unparseable `.class`, so the class is absent from the push
   * payload, and its internal name is precisely what could not be computed. The delivered-set
   * gate needs no name for it: absent from `interpClasses.keys` means its fingerprint is held.
   */
  @Test fun `an unreadable class that never made the payload keeps its committed hash`() {
    val mirror = tmp.newFolder("mirror")
    val committed = File(tmp.newFolder("fp"), "debug.txt")
    committed.writeText(
      EmittedClassFingerprint.serialize(
        linkedMapOf(
          "com/app/Good" to "old-good",
          "com/app/Corrupt" to "old-corrupt",
        ),
      ),
    )
    writePendingSidecar(
      mirror,
      committed,
      linkedMapOf("com/app/Good" to "new-good", "com/app/Corrupt" to "new-corrupt"),
    )

    promotePendingFingerprintIn(mirror, emptyList(), listOf("com/app/Good"))

    val after = committedOf(committed)
    assertEquals("new-good", after["com/app/Good"])
    assertEquals(
      "the unparseable class never reached the app — its fingerprint must not advance",
      "old-corrupt",
      after["com/app/Corrupt"],
    )
  }

  /** A brand-new class that was withheld has no prior hash to hold, so it must stay absent. */
  @Test fun `a brand-new withheld class is not recorded at all so it re-delivers`() {
    val mirror = tmp.newFolder("mirror")
    val committed = File(tmp.newFolder("fp"), "debug.txt")
    committed.writeText(EmittedClassFingerprint.serialize(linkedMapOf("com/app/Old" to "h-old")))
    writePendingSidecar(
      mirror,
      committed,
      linkedMapOf("com/app/Old" to "h-old", "com/app/BrandNew" to "h-new"),
    )

    promotePendingFingerprintIn(mirror, emptyList(), emptyList())

    val after = committedOf(committed)
    assertEquals("unchanged classes still advance (no-op)", "h-old", after["com/app/Old"])
    assertNull(
      "a never-delivered brand-new class must not appear in the confirmed record",
      after["com/app/BrandNew"],
    )
  }

  // ── (3) no regression on the ordinary full push ───────────────────────────────────────────

  /**
   * The app-own push diff (a trivial edit pushes tens of classes, not thousands) depends on the
   * committed fingerprint advancing for every delivered class. The delivered-set gate must
   * therefore be a no-op on a normal, unfiltered push, byte-identical to a plain promote,
   * including for the classes the push filter itself thinned out of the gather (whose committed
   * hash already equals the pending one).
   */
  @Test fun `an unfiltered push promotes exactly the full pending body`() {
    val mirror = tmp.newFolder("mirror")
    val committed = File(tmp.newFolder("fp"), "debug.txt")
    // `Thinned` was delivered and promoted by an earlier reload and is byte-stable, so this build's
    // push filter drops it from the gather: it is not in the delivered set of this push.
    committed.writeText(
      EmittedClassFingerprint.serialize(
        linkedMapOf("com/app/Thinned" to "stable", "com/app/Edited" to "pre-edit"),
      ),
    )
    val pending = linkedMapOf("com/app/Thinned" to "stable", "com/app/Edited" to "post-edit")
    writePendingSidecar(mirror, committed, pending)

    promotePendingFingerprintIn(mirror, emptyList(), listOf("com/app/Edited"))

    assertEquals(
      "an already-delivered (byte-stable) class thinned from the push must still advance — holding it " +
        "would re-push the whole module on every reload",
      pending,
      committedOf(committed),
    )
    assertEquals(
      "the promoted body must be exactly the serialized pending payload",
      EmittedClassFingerprint.serialize(pending),
      committed.readText(),
    )
  }

  /** The server-side R-skip hold still applies, and composes with the delivered-set gate. */
  @Test fun `an R-skipped class is still dropped even when it was delivered over the wire`() {
    val mirror = tmp.newFolder("mirror")
    val committed = File(tmp.newFolder("fp"), "debug.txt")
    committed.writeText(EmittedClassFingerprint.serialize(linkedMapOf("com/app/RUser" to "old")))
    writePendingSidecar(
      mirror,
      committed,
      linkedMapOf("com/app/RUser" to "new", "com/app/Clean" to "new-clean"),
    )

    // Both crossed the wire; the server registered `Clean` and skipped `RUser` (missing R$* id).
    promotePendingFingerprintIn(
      dir = mirror,
      skippedClasses = listOf("com/app/RUser"),
      deliveredInternalNames = listOf("com/app/RUser", "com/app/Clean"),
    )

    val after = committedOf(committed)
    assertNull("an R-skipped class must not be recorded as delivered", after["com/app/RUser"])
    assertEquals("new-clean", after["com/app/Clean"])
  }

  // ── (3b) a promote must never carry a claim across a process boundary ────────────────────

  /**
   * The committed record says "app process `<app-session>` holds these bytes". When the app
   * restarts, the record survives and the new process holds none of it, which is why the push
   * filters are gated on [recordDescribesRunningApp]. The promote must not read its "the app
   * already holds these bytes" proof out of that stale record
   * ([EmittedClassFingerprint.bodyHoldingUndelivered]'s `prior[key] == sha` branch) and re-stamp
   * it with the live session: that would turn unproven claims about a dead process into stamped
   * claims about the running one, and the bodies would be withheld from then on.
   */
  @Test fun `a push into a NEW app session records only what it actually delivered`() {
    val mirror = tmp.newFolder("mirror-session")
    val committed = File(tmp.newFolder("fp-session"), "debug.txt")
    // The record left by a dead process: it holds both classes.
    committed.writeText(
      EmittedClassFingerprint.withSession(
        EmittedClassFingerprint.serialize(
          linkedMapOf("com/app/HomeKt" to "h1", "com/app/DetailKt" to "d1"),
        ),
        "session-DEAD",
      ),
    )
    // This build's emitted set is byte-identical to that record (nothing was edited).
    writePendingSidecar(mirror, committed, linkedMapOf("com/app/HomeKt" to "h1", "com/app/DetailKt" to "d1"))

    // The push reached a different process and carried only DetailKt.
    promotePendingFingerprintIn(
      dir = mirror,
      skippedClasses = emptyList(),
      deliveredInternalNames = listOf("com/app/DetailKt"),
      appSessionId = "session-LIVE",
    )

    val after = committedOf(committed)
    assertEquals("the delivered class is recorded against the live session", "d1", after["com/app/DetailKt"])
    assertNull(
      "a class the LIVE process never received must not be claimed — the dead process's record " +
        "may not be laundered into the live one, or `changedSince` never re-delivers it",
      after["com/app/HomeKt"],
    )
    assertEquals(
      "session-LIVE",
      EmittedClassFingerprint.sessionOf(committed.readText()),
    )
  }

  /** The same-session case is untouched: an already-held class still advances (no re-delivery churn). */
  @Test fun `a push into the SAME app session still carries its undelivered but already-held claims`() {
    val mirror = tmp.newFolder("mirror-same-session")
    val committed = File(tmp.newFolder("fp-same-session"), "debug.txt")
    committed.writeText(
      EmittedClassFingerprint.withSession(
        EmittedClassFingerprint.serialize(
          linkedMapOf("com/app/HomeKt" to "h1", "com/app/DetailKt" to "d1"),
        ),
        "session-LIVE",
      ),
    )
    writePendingSidecar(mirror, committed, linkedMapOf("com/app/HomeKt" to "h1", "com/app/DetailKt" to "d2"))

    promotePendingFingerprintIn(
      dir = mirror,
      skippedClasses = emptyList(),
      deliveredInternalNames = listOf("com/app/DetailKt"),
      appSessionId = "session-LIVE",
    )

    val after = committedOf(committed)
    assertEquals("d2", after["com/app/DetailKt"])
    assertEquals(
      "the SAME process demonstrably still holds HomeKt — it must not be re-sent every push",
      "h1",
      after["com/app/HomeKt"],
    )
  }

  /**
   * An unstamped record and a push that could not learn the app's id keep the legacy behaviour
   * byte-for-byte: the same "unprovable, so degrade to the legacy path" case
   * [recordDescribesRunningApp] already encodes, so an older runtime does not start re-pushing its
   * whole module on every reload.
   */
  @Test fun `an unstamped record with an unstamped push keeps the legacy carry-forward`() {
    val mirror = tmp.newFolder("mirror-legacy")
    val committed = File(tmp.newFolder("fp-legacy"), "debug.txt")
    committed.writeText(EmittedClassFingerprint.serialize(linkedMapOf("com/app/HomeKt" to "h1")))
    writePendingSidecar(mirror, committed, linkedMapOf("com/app/HomeKt" to "h1", "com/app/DetailKt" to "d1"))

    promotePendingFingerprintIn(
      dir = mirror,
      skippedClasses = emptyList(),
      deliveredInternalNames = listOf("com/app/DetailKt"),
      appSessionId = null,
    )

    assertEquals("h1", committedOf(committed)["com/app/HomeKt"])
  }

  /** Degrades safely: no sidecar or a malformed header promotes nothing, never a crash. */
  @Test fun `a missing or malformed sidecar promotes nothing`() {
    val empty = tmp.newFolder("no-sidecar")
    assertNull(promotePendingFingerprintIn(empty, emptyList(), listOf("com/app/A")))

    val bad = tmp.newFolder("bad-sidecar")
    File(bad, EmittedClassFingerprint.PENDING_SIDECAR_NAME).writeText("not a pending sidecar\n")
    assertNull(promotePendingFingerprintIn(bad, emptyList(), listOf("com/app/A")))
  }

  // ── (4) the wiring, pinned at the source ─────────────────────────────────────────────────

  /**
   * The gate is only real if `push()` hands it the actual payload keys. That single call site
   * cannot be exercised in a unit-test JVM (a live [HotReloadTask] needs a build service, real
   * task inputs and a socket), so pin it structurally: the promote must be called with
   * `interpClasses.keys`, the map that is the wire payload.
   */
  @Test fun `push passes the wire payload keys as the delivered set`() {
    val code = HotReloadTaskSourceScan.code()
    val at = code.indexOf("promotePendingFingerprints(")
    assertTrue("the promote call site was not found — was it renamed?", at > 0)
    val call = code.substring(at, minOf(code.length, at + 160))
    assertTrue(
      "the promote must be gated by the classes actually delivered (`interpClasses.keys`), " +
        "otherwise a host-withheld class's fingerprint advances and its edit is lost forever. " +
        "Found:\n$call",
      call.contains("interpClasses.keys"),
    )
  }

  /**
   * The IDE runs Gradle with `-q`, so `lifecycle` (like `warn`) never reaches it. The
   * `-Dhotswan.only` notice states that part of the edit was withheld; it changes the meaning of
   * the green that follows it and must survive `-q`.
   */
  @Test fun `the -Dhotswan-only notice is emitted at quiet`() {
    val code = HotReloadTaskSourceScan.code()
    val at = code.indexOf("hotReload: -Dhotswan.only=")
    assertTrue("the -Dhotswan.only notice was not found", at > 0)
    val lead = code.substring(maxOf(0, at - 200), at)
    assertTrue(
      "`logger.lifecycle` sits BELOW quiet and is dropped by the IDE's `-q`. Offending lead:\n$lead",
      lead.contains("logger.quiet("),
    )
    assertFalse(
      "nothing about the withheld push may be announced at `lifecycle`",
      lead.contains("logger.lifecycle("),
    )
  }

  /** The host-skip aggregate must be a single-line member of the `hotReload:` marker family. */
  @Test fun `the host-skipped marker names both causes and the fingerprint consequence`() {
    val both = HotReloadMarkers.hostSkipped(
      onlyFiltered = 450,
      onlyPatterns = listOf("MainActivity"),
      unreadable = 2,
      delivered = 1,
    )
    assertTrue(both.startsWith("hotReload: host-skipped — "))
    assertFalse("markers are line-scoped: $both", both.contains('\n'))
    assertTrue(both.contains("452 class(es) were NOT pushed"))
    assertTrue(both.contains("-Dhotswan.only=MainActivity"))
    assertTrue(both.contains("2 unreadable/unparseable"))
    assertTrue(both.contains("re-deliver"))

    // Only one cause present, so no dangling separator for the other.
    val onlyUnreadable = HotReloadMarkers.hostSkipped(0, null, 3, 10)
    assertFalse(onlyUnreadable.contains("-Dhotswan.only"))
    assertTrue(onlyUnreadable.contains("3 unreadable/unparseable"))
  }

  /**
   * The server answers `reloadedCount == 0` with an empty `skippedRClasses` when every class was
   * refused (DEX-resident, not shadow-eligible). The task must route that to `nothing-applied`,
   * not to a green `applied` with `reloadedCount=0`.
   */
  @Test fun `nothing-applied reads correctly when no class is named`() {
    val line = HotReloadMarkers.nothingApplied(
      emptyList(),
      "2 class(es) could not be swapped (already resident in the install-time DEX and not " +
        "shadow-eligible) — rebuild + reinstall to apply: com/app/State\$Idle",
    )
    assertTrue(line.startsWith("hotReload: nothing-applied — no class was reloaded."))
    assertFalse("no dangling 'pick up: .' when nothing is named: $line", line.contains("pick up: ."))
    assertTrue(line.contains("com/app/State\$Idle"))
    // Still captured by the IDE's line-scoped regex.
    assertTrue(Regex("hotReload: nothing-applied — ([^\\n]+)").containsMatchIn(line))
  }

  /** The `allSkipped` decision must consider the server's message, not only `skippedRClasses`. */
  @Test fun `an all-refused reply is classified as nothing-applied`() {
    val code = HotReloadTaskSourceScan.code()
    val at = code.indexOf("val allSkipped =")
    assertTrue("the allSkipped decision was not found", at > 0)
    val decision = code.substring(at, minOf(code.length, at + 140))
    assertTrue(
      "a batch where every class was REFUSED returns reloadedCount=0 with an empty " +
        "skippedRClasses and the reason in `message` — keying only on skippedRClasses reports " +
        "it as a green `applied — reloadedCount=0`. Found:\n$decision",
      decision.contains("skippedMsg"),
    )
  }
}

/** Reads `HotReloadTask.kt`'s code (comments stripped) for the structural pins above. */
internal object HotReloadTaskSourceScan {
  private const val REL =
    "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadTask.kt"

  fun code(): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var found: File? = null
    while (dir != null && found == null) {
      found = File(dir, REL).takeIf { it.isFile }
        ?: File(dir, "interpreter-compiler-gradle/$REL").takeIf { it.isFile }
      dir = dir.parentFile
    }
    val file = requireNotNull(found) {
      "HotReloadTask.kt not found from user.dir=${System.getProperty("user.dir")}"
    }
    return buildString {
      for (raw in file.readLines()) {
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
        append(raw.substringBefore("// ")).append('\n')
      }
    }
  }
}
