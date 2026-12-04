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
import org.junit.Test

/**
 * Changed-only cross-module facade selection.
 *
 * Pins the selectivity that makes cross-module delivery safe: only classes whose bytes changed since the
 * last push are delivered; a first build or a missing / corrupt prior fails safe (deliver everything,
 * never silently drop an edit); serialization is deterministic.
 */
class EmittedClassFingerprintTest {

  private fun b(vararg ints: Int) = ints.map { it.toByte() }.toByteArray()

  @Test fun `hash is stable for identical bytes and differs for different bytes`() {
    val x = b(1, 2, 3, 4)
    assertEquals(EmittedClassFingerprint.hash(x), EmittedClassFingerprint.hash(b(1, 2, 3, 4)))
    assertFalse(EmittedClassFingerprint.hash(x) == EmittedClassFingerprint.hash(b(1, 2, 3, 5)))
  }

  @Test fun `empty prior - first push - reports ALL current changed (fail-safe)`() {
    val current = linkedMapOf("com/x/AKt" to "h1", "com/x/BKt" to "h2")
    assertEquals(setOf("com/x/AKt", "com/x/BKt"), EmittedClassFingerprint.changedSince(emptyMap(), current))
  }

  @Test fun `only changed and brand-new classes are selected`() {
    val prior = mapOf(
      "com/x/AKt" to "ha",
      "com/x/BKt" to "hb",
      "com/x/CKt" to "hc",
    )
    // A unchanged, B changed, C unchanged, D brand-new.
    val current = linkedMapOf(
      "com/x/AKt" to "ha",
      "com/x/BKt" to "hb-NEW",
      "com/x/CKt" to "hc",
      "com/x/DKt" to "hd",
    )
    assertEquals(
      setOf("com/x/BKt", "com/x/DKt"),
      EmittedClassFingerprint.changedSince(prior, current),
    )
  }

  @Test fun `no change - identical maps - selects nothing`() {
    val m = mapOf("com/x/AKt" to "ha", "com/x/BKt" to "hb")
    assertTrue(EmittedClassFingerprint.changedSince(m, LinkedHashMap(m)).isEmpty())
  }

  @Test fun `deleted class - present in prior absent in current - is not in output`() {
    val prior = mapOf("com/x/AKt" to "ha", "com/x/GoneKt" to "hg")
    val current = linkedMapOf("com/x/AKt" to "ha")
    // A unchanged ⇒ nothing changed; GoneKt simply not delivered (no stale bytes).
    assertTrue(EmittedClassFingerprint.changedSince(prior, current).isEmpty())
  }

  @Test fun `serialize then parse round-trips and is deterministic`() {
    val fp = linkedMapOf("com/z/ZKt" to "h3", "com/a/AKt" to "h1", "com/a/BKt" to "h2")
    val text = EmittedClassFingerprint.serialize(fp)
    // Deterministic: sorted by class name regardless of insertion order.
    assertEquals(EmittedClassFingerprint.serialize(LinkedHashMap(fp.entries.reversed().associate { it.toPair() })), text)
    assertEquals(
      mapOf("com/a/AKt" to "h1", "com/a/BKt" to "h2", "com/z/ZKt" to "h3"),
      EmittedClassFingerprint.parse(text),
    )
  }

  @Test fun `corrupt or blank prior parses to empty - changedSince then reports all (fail-safe)`() {
    assertTrue(EmittedClassFingerprint.parse(null).isEmpty())
    assertTrue(EmittedClassFingerprint.parse("").isEmpty())
    assertTrue(EmittedClassFingerprint.parse("   \n  ").isEmpty())
    // Garbage / partial lines are skipped; a corrupt store ⇒ "no prior" ⇒ deliver all.
    val corrupt = EmittedClassFingerprint.parse("not a real line\n# header only\nincomplete\t")
    assertTrue(corrupt.isEmpty())
    val current = linkedMapOf("com/x/AKt" to "h")
    assertEquals(setOf("com/x/AKt"), EmittedClassFingerprint.changedSince(corrupt, current))
  }

  @Test fun `parse tolerates a well-formed line among garbage`() {
    val text = "# HotSwan v2 #59 emitted-class fingerprint v1\n" +
      "garbage-no-tab\n" +
      "com/x/GoodKt\tabc123\n" +
      "\ttrailing-empty-name\n"
    assertEquals(mapOf("com/x/GoodKt" to "abc123"), EmittedClassFingerprint.parse(text))
  }

  @Test fun `pending sidecar carries the committed target path and a promotable body`() {
    val fps = mapOf("com/x/AKt" to "deadbeef", "com/x/BKt" to "cafef00d")
    val sidecar = EmittedClassFingerprint.serializePending("/abs/emitted-fingerprint/debug.txt", fps)
    assertEquals("/abs/emitted-fingerprint/debug.txt", EmittedClassFingerprint.promoteTargetOf(sidecar))
    val body = EmittedClassFingerprint.committedBodyOf(sidecar)!!
    // The promoted body is a plain serialize() payload the next build parses.
    assertEquals(fps, EmittedClassFingerprint.parse(body))
    // A non-pending blob (no header) ⇒ no target / no body (degrade safe).
    assertNull(EmittedClassFingerprint.promoteTargetOf(EmittedClassFingerprint.serialize(fps)))
    assertNull(EmittedClassFingerprint.committedBodyOf("garbage"))
    assertNull(EmittedClassFingerprint.promoteTargetOf(null))
  }

  /**
   * Push-confirmed advance: a failed push must not advance the committed fingerprint, so the next (even
   * up-to-date) rebuild re-delivers the undelivered change. This models the
   * BytecodeExtractorTask/HotReloadTask contract: extract diffs against committed, stages a pending sidecar
   * and never writes committed; HotReloadTask promotes pending to committed only after server ok/partial.
   */
  @Test fun `failed push does not advance committed - next rebuild re-delivers (no silent drop)`() {
    // State: the last confirmed push carried AKt's first fingerprint.
    var committed = EmittedClassFingerprint.serialize(mapOf("com/x/AKt" to "v1"))

    // ---- Build 1: user edits AKt (new fingerprint). extract() diffs vs committed.
    val current1 = linkedMapOf("com/x/AKt" to "v2")
    val changed1 = EmittedClassFingerprint.changedSince(
      EmittedClassFingerprint.parse(committed),
      current1,
    )
    assertEquals(setOf("com/x/AKt"), changed1) // AKt is mirrored + staged pending
    val pending1 = EmittedClassFingerprint.serializePending("/c/debug.txt", current1)
    // Push fails (device down / EOF). HotReloadTask does not promote, so `committed` is untouched (still
    // the first fingerprint). pending1 is discarded next build.

    // ---- Build 2: no new edit, up-to-date rebuild. extract() re-diffs against the same (un-advanced)
    // committed, so it still reports AKt changed and re-delivers it.
    val current2 = linkedMapOf("com/x/AKt" to "v2")
    val changed2 = EmittedClassFingerprint.changedSince(
      EmittedClassFingerprint.parse(committed),
      current2,
    )
    assertEquals(
      "a failed push must leave the change pending — next build re-delivers it",
      setOf("com/x/AKt"),
      changed2,
    )

    // ---- Build 2 push succeeds. HotReloadTask promotes the pending sidecar.
    val pending2 = EmittedClassFingerprint.serializePending("/c/debug.txt", current2)
    committed = EmittedClassFingerprint.committedBodyOf(pending2)!! // promote

    // ---- Build 3: no edit. extract() diffs against the now-advanced committed: nothing changed, so a no-op
    // push (an already-delivered edit is not re-shipped).
    val changed3 = EmittedClassFingerprint.changedSince(
      EmittedClassFingerprint.parse(committed),
      linkedMapOf("com/x/AKt" to "v2"),
    )
    assertTrue("after a confirmed push the change must not re-deliver", changed3.isEmpty())
    // sanity: the pending header round-trips its target path
    assertEquals("/c/debug.txt", EmittedClassFingerprint.promoteTargetOf(pending1))
  }

  /**
   * Partial push: skipped classes must not advance, so they re-deliver next build. A partial push applied
   * the R-clean class but skipped an R-referencing one; promoting the full body would freeze the skipped
   * class's fingerprint at the new value and it would never re-deliver.
   */
  @Test fun `partial push - skipped classes are not promoted - they re-deliver next build`() {
    // last confirmed: AKt and RKt at their first fingerprints (RKt references R$drawable)
    var committed = EmittedClassFingerprint.serialize(
      mapOf("com/x/AKt" to "v1", "com/x/RKt" to "r1"),
    )
    // user edits both; pending carries both new fingerprints
    val current = linkedMapOf("com/x/AKt" to "v2", "com/x/RKt" to "r2")
    val pending = EmittedClassFingerprint.serializePending("/c/debug.txt", current)

    // server partial: AKt applied, RKt skipped (R-referencing). Promote only the non-skipped subset.
    val promoted = EmittedClassFingerprint.bodyWithoutSkipped(
      EmittedClassFingerprint.committedBodyOf(pending)!!,
      listOf("com/x/RKt"),
    )
    committed = promoted
    val parsed = EmittedClassFingerprint.parse(committed)
    assertEquals("AKt advanced (it was applied)", "v2", parsed["com/x/AKt"])
    assertFalse("RKt was skipped — it must NOT be in the committed body", parsed.containsKey("com/x/RKt"))

    // next build: AKt unchanged (no re-deliver), RKt still flagged changed (re-delivers, which is what the
    // user needs after the reinstall).
    val changed = EmittedClassFingerprint.changedSince(parsed, current)
    assertEquals(setOf("com/x/RKt"), changed)

    // `.`/`.class`-tolerant matching + empty-skipped no-op (full-success path
    // stays byte-identical).
    val body = EmittedClassFingerprint.serialize(mapOf("com/x/RKt" to "r2", "com/x/AKt" to "v2"))
    assertFalse(
      EmittedClassFingerprint.bodyWithoutSkipped(body, listOf("com.x.RKt.class"))
        .contains("com/x/RKt"),
    )
    assertEquals(body, EmittedClassFingerprint.bodyWithoutSkipped(body, emptyList()))
  }

  // ─── the app-session stamp on the committed record ─────────────────────────────────────────

  @Test fun `session stamp round-trips and is invisible to every existing reader`() {
    val fps = mapOf("com/x/AKt" to "v1", "com/x/BKt" to "v2")
    val stamped = EmittedClassFingerprint.serialize(fps, "session-abc")
    assertEquals("session-abc", EmittedClassFingerprint.sessionOf(stamped))
    // The stamp is a `#` comment line, so the class map a reader without session support sees is identical.
    assertEquals(
      "the stamp must not change what parse() reports",
      EmittedClassFingerprint.parse(EmittedClassFingerprint.serialize(fps)),
      EmittedClassFingerprint.parse(stamped),
    )
    assertEquals(fps, EmittedClassFingerprint.parse(stamped))
    // ...and it must not perturb the changed-set either.
    assertTrue(
      EmittedClassFingerprint.changedSince(EmittedClassFingerprint.parse(stamped), fps).isEmpty(),
    )
  }

  @Test fun `an unstamped or blank-stamped body reports no session - never a spurious match`() {
    val fps = mapOf("com/x/AKt" to "v1")
    // A record written without session support: no stamp line at all.
    assertNull(EmittedClassFingerprint.sessionOf(EmittedClassFingerprint.serialize(fps)))
    // Explicitly "no id learned" ⇒ byte-identical to the unstamped form (no empty claim written).
    assertEquals(
      EmittedClassFingerprint.serialize(fps),
      EmittedClassFingerprint.serialize(fps, null),
    )
    assertEquals(EmittedClassFingerprint.serialize(fps), EmittedClassFingerprint.serialize(fps, "  "))
    assertNull(EmittedClassFingerprint.sessionOf(EmittedClassFingerprint.serialize(fps, "")))
    assertNull(EmittedClassFingerprint.sessionOf(null))
    assertNull(EmittedClassFingerprint.sessionOf(""))
    // A malformed stamp line is "no session", not an empty-string session that could match.
    assertNull(EmittedClassFingerprint.sessionOf("# HotSwan v2 #59 emitted-class fingerprint v1\n# app-session=\n"))
  }

  @Test fun `withSession re-stamps a promoted body and preserves every class line`() {
    val fps = linkedMapOf("com/x/AKt" to "v1", "com/x/BKt" to "v2")
    val old = EmittedClassFingerprint.serialize(fps, "session-OLD")
    val new = EmittedClassFingerprint.withSession(old, "session-NEW")
    assertEquals("session-NEW", EmittedClassFingerprint.sessionOf(new))
    assertEquals(fps, EmittedClassFingerprint.parse(new))
    // Promoting under an unprovable id must erase the old claim, never keep it alive.
    val cleared = EmittedClassFingerprint.withSession(old, null)
    assertNull("a stale stamp must not survive an unprovable promote", EmittedClassFingerprint.sessionOf(cleared))
    assertEquals(fps, EmittedClassFingerprint.parse(cleared))
  }

  @Test fun `subtracting skipped classes keeps the session stamp`() {
    val body = EmittedClassFingerprint.serialize(
      linkedMapOf("com/x/AKt" to "v2", "com/x/RKt" to "r2"),
      "session-keep",
    )
    val pruned = EmittedClassFingerprint.bodyWithoutSkipped(body, listOf("com/x/RKt"))
    assertEquals(
      "removing a class does not change WHICH process confirmed the rest",
      "session-keep",
      EmittedClassFingerprint.sessionOf(pruned),
    )
    assertFalse(EmittedClassFingerprint.parse(pruned).containsKey("com/x/RKt"))
  }
}
