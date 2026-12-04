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

import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File
import java.util.Base64

/**
 * The refusal is remembered, so it stops being re-sent, re-warned, and re-coloured.
 *
 * Some classes can never be swapped (`$$serializer`s, a `BroadcastReceiver`, DI contributions already
 * resident in the install-time DEX), and a refused class's fingerprint is deliberately never promoted
 * (that would record bytes the app does not hold and silently drop the next edit). Without a memo those
 * classes ride every push and are re-warned on every save; on a save where everything else was already
 * delivered they are the only content, the app applies 0, and the IDE paints an error over a reload in
 * which nothing went wrong.
 *
 * The pusher remembers what the app refused, per app process and per bytes, and stops offering
 * identical bytes to a process that has already said no. That keeps three states apart:
 *  1. nothing changed, everything accounted for: the gather empties, giving the benign `no-classes`
 *     "nothing to do" outcome, never `nothing-applied`;
 *  2. an unrelated permanent refusal: reported by the push that first met it, silent thereafter;
 *  3. the user's own edit refused: its bytes changed, so the memo misses and it is delivered, refused
 *     and reported every time it happens.
 *
 * This file pins the pure rules and the marker text; [RefusalMemoPushTest] drives the real
 * `@TaskAction` through that sequence against a device that refuses.
 */
class RefusalMemoTest {

  @get:Rule val tmp = TemporaryFolder()

  // ── fixtures ────────────────────────────────────────────────────────────────────────────────────

  /** Minimal valid `.class`; [marker] changes the bytes without changing the name (an "edit"). */
  private fun classBytes(name: String, marker: String? = null): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    if (marker != null) cw.visitSource(marker, null)
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** A class declared inside [owner]`.`[method], i.e. one carrying an `EnclosingMethod` attribute. */
  private fun lambdaBytes(name: String, owner: String, method: String = "invoke"): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    cw.visitOuterClass(owner, method, "()V")
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

  private fun write(dir: File, internalName: String, bytes: ByteArray): File =
    File(dir, "$internalName.class").also {
      it.parentFile.mkdirs()
      it.writeBytes(bytes)
    }

  /** A cold cache: [DaemonState] is daemon-static, so "new" must mean "reset". */
  private fun newCache(): HotReloadSessionCache = ProjectBuilder.builder()
    .withProjectDir(tmp.newFolder())
    .build()
    .gradle
    .sharedServices
    .registerIfAbsent("refusalMemoTest", HotReloadSessionCache::class.java)
    .get()
    .also { resetHotReloadDaemonStateForTesting() }

  /**
   * Run [body] with `-Dhotswan.refusalOwnerGuardAtSend=false`, i.e. with the guard placed at record time.
   * Restores the prior value (or its absence), so the knob cannot leak into the next test in this JVM.
   */
  private fun <T> withOwnerGuardAtRecord(body: () -> T): T {
    val prior = System.getProperty(OWNER_GUARD_PROPERTY)
    System.setProperty(OWNER_GUARD_PROPERTY, "false")
    return try {
      body()
    } finally {
      if (prior == null) System.clearProperty(OWNER_GUARD_PROPERTY) else System.setProperty(OWNER_GUARD_PROPERTY, prior)
    }
  }

  // ── enclosingOwnerOf: the attribute that tells the two refusal families apart ──────────────────

  @Test fun `a plain class declares no EnclosingMethod owner`() {
    assertNull(enclosingOwnerOf(classBytes("a/b/NotificationSettings\$\$serializer")))
  }

  @Test fun `a class declared inside a method names its owner`() {
    assertEquals("a/b/AppKt", enclosingOwnerOf(lambdaBytes("a/b/AppKt\$Route\$1", "a/b/AppKt")))
  }

  @Test fun `unreadable bytes have no owner rather than throwing`() {
    assertNull(enclosingOwnerOf("this is not a class file".toByteArray()))
  }

  // ── permanentRefusalFingerprints: which refusals may be remembered ─────────────────────────────

  @Test fun `a refused DEX-resident class is remembered against the exact bytes that were refused`() {
    val serializer = classBytes("a/Flags\$\$serializer")
    val edited = classBytes("a/ScheduleScreenKt", "v1")
    val memo = permanentRefusalFingerprints(
      refusedClasses = listOf("a/Flags\$\$serializer"),
      pushedBase64 = mapOf("a/ScheduleScreenKt" to b64(edited), "a/Flags\$\$serializer" to b64(serializer)),
    )
    assertEquals(
      "the digest must be of the bytes the app actually saw",
      mapOf("a/Flags\$\$serializer" to EmittedClassFingerprint.hash(serializer)),
      memo,
    )
  }

  // ── the knob, and the key that stops a mid-session flip being believed ─────────────────────────

  @Test fun `the guard sits at send time unless the knob says otherwise`() {
    assertTrue("an absent property must mean the DEFAULT, which is send time", refusalOwnerGuardAtSend())
    for (off in listOf("false", "FALSE", "0", "off", "OFF", "no")) {
      System.setProperty(OWNER_GUARD_PROPERTY, off)
      try {
        assertFalse("`$off` must turn the send-time guard off", refusalOwnerGuardAtSend())
      } finally {
        System.clearProperty(OWNER_GUARD_PROPERTY)
      }
    }
    System.setProperty(OWNER_GUARD_PROPERTY, "yes")
    try {
      assertTrue("anything else must leave the default alone", refusalOwnerGuardAtSend())
    } finally {
      System.clearProperty(OWNER_GUARD_PROPERTY)
    }
  }

  /**
   * The memo is a claim about one app process and one guard placement. The two placements keep
   * different invariants and the memo is daemon-static, so a record written under one must be
   * unreadable under the other. Otherwise a `true → false` flip leaves possible owner-guard withholds
   * in the memo with the guard in neither place, and the next push that applies such an owner thins
   * its children and tears the process.
   */
  @Test fun `the memo key changes with the guard placement, so a flip reads an empty memo`() {
    val atSend = refusalMemoSessionKey("sess-1")
    val atRecord = withOwnerGuardAtRecord { refusalMemoSessionKey("sess-1") }
    assertTrue("the key must name the process: $atSend", atSend!!.startsWith("sess-1"))
    assertFalse("a flip must not be able to read the other placement's memo", atSend == atRecord)
  }

  @Test fun `an unprovable session stays unprovable, however the guard is placed`() {
    assertNull(refusalMemoSessionKey(null))
    assertNull("blank in, blank out - a claim nothing can attribute is never made", refusalMemoSessionKey(" "))
  }

  /**
   * The whole point of the key is that the same process under the same placement still hits, or the
   * memo would never thin anything and the knob would have quietly disabled the feature.
   */
  @Test fun `a refusal written and read under one placement still hits`() {
    val cache = newCache()
    cache.recordPushOutcome("app", "S1", refusalMemoSessionKey("sess-1"), mapOf("a/X" to "h1"), listOf("a/X"))
    assertEquals(mapOf("a/X" to "h1"), cache.refusedFingerprints("app", "S1", refusalMemoSessionKey("sess-1")))
    assertEquals(
      "…and the OTHER placement must see nothing, so it re-offers rather than trusting a record " +
        "whose invariant it does not keep",
      emptyMap<String, String>(),
      withOwnerGuardAtRecord { cache.refusedFingerprints("app", "S1", refusalMemoSessionKey("sess-1")) },
    )
  }

  // ── ownedByAClassInThisPush: the ownership test, asked in one place by both callers ─────────

  @Test fun `an empty push owns nothing, so the guard can never fire on it`() {
    assertFalse(ownedByAClassInThisPush(lambdaBytes("a/AppKt\$Route\$1", "a/AppKt"), emptySet()))
  }

  @Test fun `a class with no EnclosingMethod is owned by nothing, whatever the push carries`() {
    assertFalse(ownedByAClassInThisPush(classBytes("a/AppKt"), setOf("a/AppKt")))
  }

  @Test fun `a lambda whose owner rides this push is owned by it`() {
    assertTrue(
      ownedByAClassInThisPush(lambdaBytes("a/AppKt\$Route\$1", "a/AppKt"), setOf("a/AppKt", "a/Other")),
    )
  }

  @Test fun `a lambda whose owner is absent from this push is not owned by it`() {
    assertFalse(ownedByAClassInThisPush(lambdaBytes("a/AppKt\$Route\$1", "a/AppKt"), setOf("a/Other")))
  }

  @Test fun `unreadable bytes are owned by nothing rather than throwing`() {
    assertFalse(ownedByAClassInThisPush("this is not a class file".toByteArray(), setOf("a/AppKt")))
  }

  /**
   * The owner guard: the refusal family that must keep re-delivering, and when that is decided.
   *
   * `Ok.refusedClasses` carries two different things: the permanent DEX-resident refusal, and the
   * lambda classes the runtime withheld because the declined method that owns them was rolled back to
   * the installed build's body. The second must travel the moment its owner applies, or the parent
   * and its children come from two compilations and the process dies.
   *
   * The guard is asked in [thinAlreadyRefusedClassFiles], of the push about to be sent, not here of the
   * push that just came back: a seed carries every facade beside its own nested lambdas, so asking here
   * would bar every lambda-shaped refusal from the memo and make it ride the next delta.
   */
  @Test fun `a refused class whose owner rode the same push is remembered - the guard moved to send time`() {
    val owner = classBytes("a/AppKt", "v1")
    val lambda = lambdaBytes("a/AppKt\$Route\$1", "a/AppKt")
    val memo = permanentRefusalFingerprints(
      refusedClasses = listOf("a/AppKt\$Route\$1"),
      pushedBase64 = mapOf("a/AppKt" to b64(owner), "a/AppKt\$Route\$1" to b64(lambda)),
    )
    assertEquals(
      "the refusal is recorded here; whether it may be THINNED is a question about the NEXT push",
      setOf("a/AppKt\$Route\$1"),
      memo.keys,
    )
  }

  @Test fun `the kill switch puts the owner guard back at record time, exactly as it was`() {
    val owner = classBytes("a/AppKt", "v1")
    val lambda = lambdaBytes("a/AppKt\$Route\$1", "a/AppKt")
    val memo = withOwnerGuardAtRecord {
      permanentRefusalFingerprints(
        refusedClasses = listOf("a/AppKt\$Route\$1"),
        pushedBase64 = mapOf("a/AppKt" to b64(owner), "a/AppKt\$Route\$1" to b64(lambda)),
      )
    }
    assertTrue("-Dhotswan.refusalOwnerGuardAtSend=false must restore the old placement: $memo", memo.isEmpty())
  }

  @Test fun `a refused class whose owner is NOT in this push cannot be a withhold, so it is remembered`() {
    // `DeclinedClosurePartition` skips any class whose owner is absent from the batch (`enc.ownerClass
    // !in decodedClasses`), so this one can only have been refused on its own merits.
    val lambda = lambdaBytes("a/AppKt\$Route\$1", "a/AppKt")
    val memo = permanentRefusalFingerprints(
      refusedClasses = listOf("a/AppKt\$Route\$1"),
      pushedBase64 = mapOf("a/AppKt\$Route\$1" to b64(lambda)),
    )
    assertEquals(setOf("a/AppKt\$Route\$1"), memo.keys)
  }

  @Test fun `a refusal naming a class this push did not carry is not remembered`() {
    assertTrue(
      permanentRefusalFingerprints(listOf("a/Ghost"), mapOf("a/Real" to b64(classBytes("a/Real")))).isEmpty(),
    )
  }

  @Test fun `no refusals means no work and no memo`() {
    assertTrue(permanentRefusalFingerprints(emptyList(), mapOf("a/Real" to b64(classBytes("a/Real")))).isEmpty())
  }

  // ── thinAlreadyRefusedClassFiles: state 2 quiet, state 3 loud ──────────────────────────────────

  @Test fun `an unchanged refused class is not offered again`() {
    val dir = tmp.newFolder("interp")
    val serializer = classBytes("a/Flags\$\$serializer")
    val file = write(dir, "a/Flags\$\$serializer", serializer)
    val out = thinAlreadyRefusedClassFiles(
      candidates = listOf(file),
      refused = mapOf("a/Flags\$\$serializer" to EmittedClassFingerprint.hash(serializer)),
      pushRoots = listOf(dir),
      survivorBytes = emptyMap(),
    )
    assertEquals(emptyList<File>(), out.kept)
    assertEquals(setOf(file.absolutePath), out.thinnedPaths)
  }

  @Test fun `a refused class the user has since EDITED is offered again - loud, every time`() {
    val dir = tmp.newFolder("interp")
    val refusedBytes = classBytes("a/Flags\$\$serializer", "v1")
    val editedFile = write(dir, "a/Flags\$\$serializer", classBytes("a/Flags\$\$serializer", "v2"))
    val out = thinAlreadyRefusedClassFiles(
      candidates = listOf(editedFile),
      refused = mapOf("a/Flags\$\$serializer" to EmittedClassFingerprint.hash(refusedBytes)),
      pushRoots = listOf(dir),
      survivorBytes = emptyMap(),
    )
    assertEquals(
      "the memo is keyed by BYTES: a changed class must reach the device and be refused out loud",
      listOf(editedFile),
      out.kept,
    )
    assertTrue(out.thinnedPaths.isEmpty())
  }

  @Test fun `an empty memo keeps every candidate and reads nothing from disk`() {
    val dir = tmp.newFolder("interp")
    val a = write(dir, "a/AKt", classBytes("a/AKt"))
    val b = write(dir, "a/BKt", classBytes("a/BKt"))
    val out = thinAlreadyRefusedClassFiles(listOf(a, b), emptyMap(), listOf(dir), emptyMap())
    assertEquals(listOf(a, b), out.kept)
    assertTrue(out.thinnedPaths.isEmpty())
  }

  @Test fun `a candidate not in the memo is kept without being read`() {
    val dir = tmp.newFolder("interp")
    val untouched = write(dir, "a/AKt", classBytes("a/AKt"))
    val out = thinAlreadyRefusedClassFiles(
      candidates = listOf(untouched),
      refused = mapOf("a/Other" to "deadbeef"),
      pushRoots = listOf(dir),
      survivorBytes = emptyMap(),
    )
    assertEquals(listOf(untouched), out.kept)
  }

  @Test fun `the survivor read-cache is reused instead of re-reading the file`() {
    val dir = tmp.newFolder("interp")
    val bytes = classBytes("a/Flags\$\$serializer")
    // The file on disk is deleted: the only way to reach the right verdict is the cache.
    val file = write(dir, "a/Flags\$\$serializer", bytes).also { it.delete() }
    val out = thinAlreadyRefusedClassFiles(
      candidates = listOf(file),
      refused = mapOf("a/Flags\$\$serializer" to EmittedClassFingerprint.hash(bytes)),
      pushRoots = listOf(dir),
      survivorBytes = mapOf(file to (bytes to "a/Flags\$\$serializer")),
    )
    assertEquals(setOf(file.absolutePath), out.thinnedPaths)
  }

  @Test fun `an unreadable candidate is kept, never thinned on a guess`() {
    val dir = tmp.newFolder("interp")
    val missing = File(dir, "a/Flags\$\$serializer.class")
    val out = thinAlreadyRefusedClassFiles(
      candidates = listOf(missing),
      refused = mapOf("a/Flags\$\$serializer" to "whatever"),
      pushRoots = listOf(dir),
      survivorBytes = emptyMap(),
    )
    assertEquals(listOf(missing), out.kept)
  }

  // ── the send-time owner guard, asked when the hazard is real ────────────────────────────────────

  /**
   * The guard must not over-fire: the negative half of the pair.
   *
   * This is not "the ride-along as a unit": the memo entry is handed in as a fixture, and the
   * ride-along is a two-push interaction only [RefusalMemoPushTest] can pin. What this pins is the
   * other direction: an implementation that refused to thin anything carrying an `EnclosingMethod`,
   * rather than anything whose owner is actually travelling, would silence nothing and fails here.
   *
   * The shape: `SearchKt$performSearch$1$allMatches$1$1` is refused on the seed as DEX-resident (never
   * a withhold), its owner is the facade `SearchKt` (the intermediate lambdas are inlined away), and the
   * delta that follows no longer carries `SearchKt`, because the seed delivered it.
   */
  @Test fun `a memo hit whose owner is NOT travelling is thinned - the guard must not over-fire`() {
    val dir = tmp.newFolder("interp")
    val lambdaName = "com/example/app/utils/SearchKt\$performSearch\$1\$allMatches\$1\$1"
    val lambda = lambdaBytes(lambdaName, "com/example/app/utils/SearchKt", "performSearch")
    val rideAlong = write(dir, lambdaName, lambda)
    // The delta the user actually asked for. `SearchKt` is not here: the seed delivered it.
    val edited = write(dir, "com/example/app/screens/AboutEventKt", classBytes("x", "v2"))

    val out = thinAlreadyRefusedClassFiles(
      candidates = listOf(edited, rideAlong),
      refused = mapOf(lambdaName to EmittedClassFingerprint.hash(lambda)),
      pushRoots = listOf(dir),
      survivorBytes = emptyMap(),
    )
    assertEquals(
      "only the edited file may travel — the owner is not in this push, so nothing can tear",
      listOf(edited),
      out.kept,
    )
    assertEquals(setOf(rideAlong.absolutePath), out.thinnedPaths)
  }

  /**
   * ...and the half that must not change. When the owning class travels, its refused children
   * travel with it, or the retained parent and its children come from two compilations. This is the
   * same guarantee the record-time placement gives; only the push it is asked about differs.
   */
  @Test fun `a memo hit whose owner IS travelling is kept, however unchanged its own bytes are`() {
    val dir = tmp.newFolder("interp")
    val lambda = lambdaBytes("a/AppKt\$Route\$1", "a/AppKt")
    val child = write(dir, "a/AppKt\$Route\$1", lambda)
    val owner = write(dir, "a/AppKt", classBytes("a/AppKt", "v2"))

    val out = thinAlreadyRefusedClassFiles(
      candidates = listOf(owner, child),
      refused = mapOf("a/AppKt\$Route\$1" to EmittedClassFingerprint.hash(lambda)),
      pushRoots = listOf(dir),
      survivorBytes = emptyMap(),
    )
    assertEquals(
      "a possible withhold must travel with the owner that is applying",
      listOf(owner, child),
      out.kept,
    )
    assertTrue(out.thinnedPaths.isEmpty())
  }

  /**
   * "In this push" has to mean what this pass will send, not what it was handed.
   *
   * A lambda and its enclosing class both permanently DEX-resident is an ordinary shape, and both are
   * then memo hits on every save (a refusal's fingerprint is never promoted, so it returns to every
   * gather). Reading the guard against the pre-thinning candidate list would see the owning class
   * "in this push", keep the child, and re-send and re-warn it on every save. The owning class is not
   * travelling either, so nothing can tear.
   */
  @Test fun `a memo hit whose owner is ALSO a memo hit is thinned with it - neither is travelling`() {
    val dir = tmp.newFolder("interp")
    val ownerBytes = classBytes("a/AppKt")
    val lambda = lambdaBytes("a/AppKt\$Route\$1", "a/AppKt")
    val ownerFile = write(dir, "a/AppKt", ownerBytes)
    val child = write(dir, "a/AppKt\$Route\$1", lambda)
    val edited = write(dir, "a/OtherKt", classBytes("a/OtherKt", "v2"))

    val out = thinAlreadyRefusedClassFiles(
      candidates = listOf(edited, ownerFile, child),
      refused = mapOf(
        "a/AppKt" to EmittedClassFingerprint.hash(ownerBytes),
        "a/AppKt\$Route\$1" to EmittedClassFingerprint.hash(lambda),
      ),
      pushRoots = listOf(dir),
      survivorBytes = emptyMap(),
    )
    assertEquals("a refused owner is not an applying owner", listOf(edited), out.kept)
    assertEquals(setOf(ownerFile.absolutePath, child.absolutePath), out.thinnedPaths)
  }

  /**
   * ...and the transitive half: once a hit is promoted back into the push because its owner travels,
   * it is travelling, so its own nested classes must follow. `DeclinedClosurePartition` walks the
   * same chain on the device for the same reason.
   */
  @Test fun `a hit promoted back into the push takes its own nested classes with it`() {
    val dir = tmp.newFolder("interp")
    val mid = lambdaBytes("a/AppKt\$Route\$1", "a/AppKt")
    val leaf = lambdaBytes("a/AppKt\$Route\$1\$1", "a/AppKt\$Route\$1")
    val owner = write(dir, "a/AppKt", classBytes("a/AppKt", "v2"))
    val midFile = write(dir, "a/AppKt\$Route\$1", mid)
    val leafFile = write(dir, "a/AppKt\$Route\$1\$1", leaf)

    val out = thinAlreadyRefusedClassFiles(
      candidates = listOf(owner, midFile, leafFile),
      refused = mapOf(
        "a/AppKt\$Route\$1" to EmittedClassFingerprint.hash(mid),
        "a/AppKt\$Route\$1\$1" to EmittedClassFingerprint.hash(leaf),
      ),
      pushRoots = listOf(dir),
      survivorBytes = emptyMap(),
    )
    assertEquals(
      "the leaf follows the middle, which follows the owner — one compilation, all the way down",
      listOf(owner, midFile, leafFile),
      out.kept,
    )
    assertTrue(out.thinnedPaths.isEmpty())
  }

  @Test fun `the kill switch removes the send-time guard, restoring the ride-along`() {
    val dir = tmp.newFolder("interp")
    val lambda = lambdaBytes("a/AppKt\$Route\$1", "a/AppKt")
    val child = write(dir, "a/AppKt\$Route\$1", lambda)
    val owner = write(dir, "a/AppKt", classBytes("a/AppKt", "v2"))

    val out = withOwnerGuardAtRecord {
      thinAlreadyRefusedClassFiles(
        candidates = listOf(owner, child),
        refused = mapOf("a/AppKt\$Route\$1" to EmittedClassFingerprint.hash(lambda)),
        pushRoots = listOf(dir),
        survivorBytes = emptyMap(),
      )
    }
    assertEquals(
      "with the guard back at record time the thinning must be blind to the owner again",
      setOf(child.absolutePath),
      out.thinnedPaths,
    )
  }

  // ── HotReloadSessionCache: the record is a claim about one app process ─────────────────────────

  @Test fun `a refusal is readable back for the same app process`() {
    val cache = newCache()
    cache.recordPushOutcome("app", "S1", "sess-1", mapOf("a/X" to "h1"), listOf("a/X", "a/Y"))
    assertEquals(mapOf("a/X" to "h1"), cache.refusedFingerprints("app", "S1", "sess-1"))
  }

  /**
   * The rebuild + reinstall case. A reinstall kills the app; the new process reports a new
   * `Messages.Heartbeat.sessionId`, so the record cannot be read against it and every class (the
   * once-refused ones included) is offered to the new DEX, which is exactly where they now belong.
   */
  @Test fun `a record from a DIFFERENT app process is never read - the reinstall case`() {
    val cache = newCache()
    cache.recordPushOutcome("app", "S1", "sess-1", mapOf("a/X" to "h1"), listOf("a/X"))
    assertEquals(emptyMap<String, String>(), cache.refusedFingerprints("app", "S1", "sess-2"))
  }

  @Test fun `an unprovable session neither reads nor writes`() {
    val cache = newCache()
    cache.recordPushOutcome("app", "S1", null, mapOf("a/X" to "h1"), listOf("a/X"))
    cache.recordPushOutcome("app", "S1", "  ", mapOf("a/X" to "h1"), listOf("a/X"))
    assertEquals(emptyMap<String, String>(), cache.refusedFingerprints("app", "S1", "sess-1"))
    cache.recordPushOutcome("app", "S1", "sess-1", mapOf("a/X" to "h1"), listOf("a/X"))
    assertEquals(emptyMap<String, String>(), cache.refusedFingerprints("app", "S1", null))
  }

  /**
   * The revert case: why the record must be reconciled and not merely appended to.
   *
   * X is refused at bytes `b1`; the user edits it to `b2` and the app takes it. If the memo still
   * said "X was refused at `b1`", a user who then reverted their edit would have the revert silently
   * withheld: the app holds `b2`, the pusher would ship nothing, and the screen would never go back.
   */
  @Test fun `a class that was delivered and NOT refused this time clears its old refusal`() {
    val cache = newCache()
    cache.recordPushOutcome("app", "S1", "sess-1", mapOf("a/X" to "h-b1"), listOf("a/X"))
    cache.recordPushOutcome("app", "S1", "sess-1", emptyMap(), listOf("a/X"))
    assertEquals(emptyMap<String, String>(), cache.refusedFingerprints("app", "S1", "sess-1"))
  }

  @Test fun `refusals accumulate across pushes within one app process`() {
    val cache = newCache()
    cache.recordPushOutcome("app", "S1", "sess-1", mapOf("a/X" to "hx"), listOf("a/X"))
    cache.recordPushOutcome("app", "S1", "sess-1", mapOf("a/Y" to "hy"), listOf("a/Y"))
    assertEquals(mapOf("a/X" to "hx", "a/Y" to "hy"), cache.refusedFingerprints("app", "S1", "sess-1"))
  }

  @Test fun `a new app process replaces the record rather than merging into it`() {
    val cache = newCache()
    cache.recordPushOutcome("app", "S1", "sess-1", mapOf("a/X" to "hx"), listOf("a/X"))
    cache.recordPushOutcome("app", "S1", "sess-2", mapOf("a/Y" to "hy"), listOf("a/Y"))
    assertEquals(mapOf("a/Y" to "hy"), cache.refusedFingerprints("app", "S1", "sess-2"))
    assertEquals(emptyMap<String, String>(), cache.refusedFingerprints("app", "S1", "sess-1"))
  }

  @Test fun `two devices keep separate records`() {
    val cache = newCache()
    cache.recordPushOutcome("app", "S1", "sess-1", mapOf("a/X" to "hx"), listOf("a/X"))
    assertEquals(emptyMap<String, String>(), cache.refusedFingerprints("app", "S2", "sess-1"))
  }

  @Test fun `invalidate drops the refusal record with the port and the forward`() {
    val cache = newCache()
    cache.recordPushOutcome("app", "S1", "sess-1", mapOf("a/X" to "hx"), listOf("a/X"))
    cache.invalidate("app", "S1", 8601)
    assertEquals(emptyMap<String, String>(), cache.refusedFingerprints("app", "S1", "sess-1"))
  }

  // ── the re-arm: which refusals may never go quiet again ────────────────────────────────────────

  /**
   * A refusal at bytes the app has not been offered before is indistinguishable from structural noise
   * and is memoised (quiet from the next save). A refusal at bytes different from the ones this same
   * process already refused can only come from a recompilation (an edit made while this app was
   * running), and from then on it must never be memoised again, including on the saves where its bytes
   * stop changing because the user has moved on to another file. Otherwise the class goes quiet the
   * moment the user edits something else, and the app stays stale with nothing saying so.
   */
  @Test fun `a refusal whose bytes changed under a live app is re-armed and never memoised again`() {
    val cache = newCache()
    val ser = "a/Flags\$\$serializer"
    fun refuse(digest: String) =
      cache.recordPushOutcome("app", "S1", "sess-1", mapOf(ser to digest), listOf(ser))

    // Push 1: first offer inside this process. Nothing distinguishes it yet, so it is memoised.
    refuse("gen1")
    assertEquals(mapOf(ser to "gen1"), cache.refusedFingerprints("app", "S1", "sess-1"))
    // Push 2: the user edited `Flags.kt`; same class, different bytes, refused again.
    refuse("gen2")
    assertEquals(
      "a refusal the user's own edit produced must leave the thinning memo",
      emptyMap<String, String>(),
      cache.refusedFingerprints("app", "S1", "sess-1"),
    )
    // Push 3+: the user edits other files, so these bytes never change again. It must stay out.
    repeat(3) { refuse("gen2") }
    assertEquals(
      "it must NOT be silenced merely because its bytes stopped changing",
      emptyMap<String, String>(),
      cache.refusedFingerprints("app", "S1", "sess-1"),
    )
  }

  /**
   * ...and a class that rides every push with an identical digest (`$$serializer`, `BroadcastReceiver`,
   * DI classes) is still reported once and then not re-sent. Re-arming those would restore the
   * every-save warning the memo exists to remove.
   */
  @Test fun `an unchanged structural refusal is never re-armed, however many pushes it rides`() {
    val cache = newCache()
    val noise = "a/Noise\$\$serializer"
    repeat(5) { cache.recordPushOutcome("app", "S1", "sess-1", mapOf(noise to "gen"), listOf(noise)) }
    assertEquals(mapOf(noise to "gen"), cache.refusedFingerprints("app", "S1", "sess-1"))
  }

  /** The two families in one reply: only the one whose bytes moved is re-armed. */
  @Test fun `a mixed reply re-arms only the refusal whose bytes moved`() {
    val cache = newCache()
    cache.recordPushOutcome(
      "app",
      "S1",
      "sess-1",
      mapOf("a/Edited" to "b1", "a/Noise" to "n1"),
      listOf("a/Edited", "a/Noise"),
    )
    cache.recordPushOutcome(
      "app",
      "S1",
      "sess-1",
      mapOf("a/Edited" to "b2", "a/Noise" to "n1"),
      listOf("a/Edited", "a/Noise"),
    )
    assertEquals(mapOf("a/Noise" to "n1"), cache.refusedFingerprints("app", "S1", "sess-1"))
  }

  /** "…until it is actually applied": the app finally taking the class is the exit from the re-arm. */
  @Test fun `applying a re-armed class clears the re-arm`() {
    val cache = newCache()
    cache.recordPushOutcome("app", "S1", "sess-1", mapOf("a/X" to "b1"), listOf("a/X"))
    cache.recordPushOutcome("app", "S1", "sess-1", mapOf("a/X" to "b2"), listOf("a/X"))
    // Delivered and not refused: the app took it. A later refusal starts over.
    cache.recordPushOutcome("app", "S1", "sess-1", emptyMap(), listOf("a/X"))
    cache.recordPushOutcome("app", "S1", "sess-1", mapOf("a/X" to "b3"), listOf("a/X"))
    assertEquals(
      "once applied, the class is an ordinary first-offer refusal again",
      mapOf("a/X" to "b3"),
      cache.refusedFingerprints("app", "S1", "sess-1"),
    )
  }

  /** "…or the app is reinstalled": a new process reports a new session id, so the re-arm dies with it. */
  @Test fun `a reinstall clears the re-arm along with the rest of the record`() {
    val cache = newCache()
    cache.recordPushOutcome("app", "S1", "sess-1", mapOf("a/X" to "b1"), listOf("a/X"))
    cache.recordPushOutcome("app", "S1", "sess-1", mapOf("a/X" to "b2"), listOf("a/X"))
    cache.recordPushOutcome("app", "S1", "sess-2", mapOf("a/X" to "b2"), listOf("a/X"))
    assertEquals(
      "the new process refused it on its own merits — that is a first offer, not a re-arm",
      mapOf("a/X" to "b2"),
      cache.refusedFingerprints("app", "S1", "sess-2"),
    )
  }

  // ── the words the user reads ────────────────────────────────────────────────────────────────────

  /**
   * The no-op outcome keeps the `no-classes` head, which the IDE renders as a benign green with count
   * 0 (`HotReloadService`: "exit 0, only no-classes ⇒ green with count 0 … Must never become a red").
   * This line is what the push emits instead of `nothing-applied`.
   */
  @Test fun `an all-refused no-op reads as nothing-to-do under the benign no-classes head`() {
    val line = HotReloadMarkers.noClassesAlreadyDelivered(alreadyOnDevice = 0, alreadyRefused = 66)
    assertTrue(
      "a new head would be unparseable to every shipped IDE and read as a false RED",
      line.startsWith("hotReload: no-classes — "),
    )
    assertTrue(line.contains("nothing to do"))
    assertTrue("it must name how many are held back", line.contains("66 class(es)"))
    assertTrue("…and why", line.contains("refused"))
    assertTrue("…and the remedy that works", line.contains("rebuild + reinstall"))
    for (word in listOf("failed", "nothing-applied", "ERROR")) {
      assertFalse("a no-op must not read as a failure: $line", line.contains(word))
    }
  }

  /**
   * ...and it must not claim the app holds what it refused. Trading the false red for a false green
   * would be the same defect wearing the other colour.
   */
  @Test fun `the no-op line never claims the app already holds a refused class`() {
    val refusedOnly = HotReloadMarkers.noClassesAlreadyDelivered(alreadyOnDevice = 0, alreadyRefused = 66)
    assertFalse(refusedOnly, refusedOnly.contains("already holds"))
    // Mixed: both facts are stated, each about its own classes.
    val mixed = HotReloadMarkers.noClassesAlreadyDelivered(alreadyOnDevice = 894, alreadyRefused = 66)
    assertTrue(mixed, mixed.contains("already holds all 894 class(es)"))
    assertTrue(mixed, mixed.contains("66 class(es)"))
  }

  @Test fun `with nothing refused the no-op line is byte-identical to the one that shipped`() {
    assertEquals(
      "hotReload: no-classes — nothing to do: the running app already holds all 42 class(es) this " +
        "push would have carried (byte-identical, and confirmed delivered to THIS app process), so " +
        "there was no edit left to send",
      HotReloadMarkers.noClassesAlreadyDelivered(42),
    )
    assertEquals(
      HotReloadMarkers.noClassesAlreadyDelivered(42),
      HotReloadMarkers.noClassesAlreadyDelivered(42, 0),
    )
  }

  @Test fun `the delivering line accounts for the held-back refusals separately from already-live`() {
    val ledger = buildDeliveryLedger(
      delivered = listOf(ClassOrigin("a/ScheduleScreenKt", "ScheduleScreen.kt")),
      withheld = emptyList(),
      alreadyLiveClassCount = 893,
      alreadyRefusedClassCount = 66,
    )
    val line = HotReloadMarkers.delivering(ledger)
    assertTrue(line, line.contains("893 class(es) already live in this app, not re-sent"))
    assertTrue(line, line.contains("66 class(es) this app already refused (unchanged since), not re-sent"))
  }

  @Test fun `with nothing refused the delivering line is byte-identical to the one that shipped`() {
    val before = buildDeliveryLedger(
      delivered = listOf(ClassOrigin("a/AKt", "A.kt")),
      withheld = emptyList(),
      alreadyLiveClassCount = 57,
    )
    assertEquals(
      "hotReload: delivering — 1 class(es) from 1 source file(s): A.kt " +
        "[57 class(es) already live in this app, not re-sent]",
      HotReloadMarkers.delivering(before),
    )
    assertEquals(0, before.alreadyRefusedClassCount)
  }

  // ── source policy: the wiring no unit test can drive ────────────────────────────────────────────

  /**
   * The record/consult pair lives inside the `@TaskAction`, and [RefusalMemoPushTest] proves the
   * behaviour over a real socket. This reads the source for the invariant that behaviour cannot
   * distinguish from luck: the memo is consulted with the probed session id and recorded with the
   * stamped one (the reply's, only when it matches the probe), so an app that restarted mid-push
   * records nothing instead of a claim it cannot back. Observing that needs two sessions to diverge at
   * exactly the wrong instant.
   *
   * A source guard is the last resort: the empty-gather accounting is pinned behaviourally (below, and
   * in `RefusalMemoPushTest`'s captured-output test) because a text window cannot catch a swap.
   */
  @Test fun `the memo is consulted with the probed session and recorded with the stamped one`() {
    val code = hotReloadTaskSource()
    val consult = code.indexOf("cache.refusedFingerprints(")
    assertTrue("the memo has no consult site — it could never thin anything", consult > 0)
    assertTrue(
      "the consult must be gated on the session the pusher PROBED, exactly like the already-delivered filters",
      code.substring(consult, consult + 120).contains("deviceSessionId"),
    )
    val record = code.indexOf("cache.recordPushOutcome(")
    assertTrue("the memo has no record site — it could never fill", record > 0)
    assertTrue(
      "the record must carry `stampSession` (the reply's session, only when it matched the probe), " +
        "or an app that restarted mid-push would leave a claim nothing can back",
      code.substring(record, record + 200).contains("stampSession"),
    )
    assertTrue(
      "the recorded refusals must be digested against the bytes that earned them, not the raw " +
        "reply list — `permanentRefusalFingerprints` is also where the RECORD-time placement of the " +
        "owner guard lives when the kill switch selects it",
      code.substring(record, record + 300).contains("permanentRefusalFingerprints(refusedClasses"),
    )
    assertTrue(
      "both memo sites must go through `refusalMemoSessionKey`, or a mid-session flip of " +
        "`hotswan.refusalOwnerGuardAtSend` would let one placement read a memo the other wrote — " +
        "and the guard would then be in NEITHER place for those entries",
      code.substring(consult, consult + 160).contains("refusalMemoSessionKey(") &&
        code.substring(record, record + 200).contains("refusalMemoSessionKey("),
    )
  }

  // ── the empty-gather accounting, pinned behaviourally ───────────────────────────────────────────

  /**
   * [pushAccountingOf] is the one place the three thinning results become two numbers, and its three
   * parameters have three different types, so at the call site there is no argument order to get wrong.
   * What remains is the assignment inside it, and this drives it with three distinguishable sizes so
   * any transposition of the two counts fails.
   */
  @Test fun `the accounting sums the two already-live filters and keeps the refusals apart`() {
    val accounting = pushAccountingOf(
      staleCrossModulePaths = setOf("/f1/A.class", "/f1/B.class"),
      appOwn = AppOwnFilterResult(
        stalePaths = setOf("/h1/C.class", "/h1/D.class", "/h1/E.class"),
        survivorBytes = emptyMap(),
      ),
      refusal = RefusalThinning(
        kept = emptyList(),
        thinnedPaths = (1..7).mapTo(LinkedHashSet()) { "/interp/R$it.class" },
      ),
    )
    assertEquals("both already-delivered filters mean 'the app HOLDS it' and are summed", 5, accounting.alreadyLive)
    assertEquals("…and the refusals are their own count, never folded in", 7, accounting.alreadyRefused)
    assertEquals("everything this push does not have to send", 12, accounting.accountedFor)
  }

  @Test fun `nothing thinned is accounted for as nothing`() {
    val accounting = pushAccountingOf(
      emptySet(),
      AppOwnFilterResult(emptySet(), emptyMap()),
      RefusalThinning(emptyList(), emptySet()),
    )
    assertEquals(0, accounting.accountedFor)
    assertEquals(0, PushAccounting.NONE.accountedFor)
  }

  /**
   * Each number must land in its own clause: transposing them anywhere between [pushAccountingOf] and
   * the rendered sentence fails here.
   */
  @Test fun `each accounted-for number is rendered in its own clause, never the other's`() {
    val line = HotReloadMarkers.noClassesAlreadyDelivered(
      PushAccounting(alreadyLive = 893, alreadyRefused = 66),
    )
    assertTrue(
      "the already-LIVE count belongs to the 'already holds' clause: $line",
      line.contains("already holds all 893 class(es)"),
    )
    assertTrue(
      "the REFUSED count belongs to the refusal clause: $line",
      line.contains("66 class(es) are unchanged since this app process refused them"),
    )
    assertFalse("…and never the other way round: $line", line.contains("already holds all 66"))
    assertFalse(
      "…and never the other way round: $line",
      line.contains("893 class(es) are unchanged since this app process refused"),
    )
  }

  /** The `PushAccounting` overload must render exactly what the two-`Int` builder renders. */
  @Test fun `the accounting overload and the two-number builder agree`() {
    assertEquals(
      HotReloadMarkers.noClassesAlreadyDelivered(893, 66),
      HotReloadMarkers.noClassesAlreadyDelivered(PushAccounting(893, 66)),
    )
    assertEquals(
      HotReloadMarkers.noClassesAlreadyDelivered(42),
      HotReloadMarkers.noClassesAlreadyDelivered(PushAccounting(42, 0)),
    )
  }

  /**
   * The ledger takes the same [PushAccounting] the `no-classes` line takes, so the two lines cannot
   * account for one push differently; the mapping into the ledger is pinned here.
   */
  @Test fun `the ledger takes the same accounting, each number still in its own clause`() {
    val line = HotReloadMarkers.delivering(
      buildDeliveryLedger(
        delivered = listOf(ClassOrigin("a/ScheduleScreenKt", "ScheduleScreen.kt")),
        withheld = emptyList(),
        accounting = PushAccounting(alreadyLive = 893, alreadyRefused = 66),
      ),
    )
    assertTrue(line, line.contains("893 class(es) already live in this app, not re-sent"))
    assertTrue(line, line.contains("66 class(es) this app already refused (unchanged since), not re-sent"))
    assertFalse(line, line.contains("66 class(es) already live"))
    assertFalse(line, line.contains("893 class(es) this app already refused"))
  }

  private companion object {
    /** The one knob that moves owner-guard placement between record time and send time. */
    private const val OWNER_GUARD_PROPERTY = "hotswan.refusalOwnerGuardAtSend"

    private const val TASK_SOURCE_REL =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadTask.kt"

    /** Fails hard when not found: a skipped policy check is indistinguishable from a passing one. */
    fun hotReloadTaskSource(): String {
      var dir: File? = File(System.getProperty("user.dir")).absoluteFile
      while (dir != null) {
        File(dir, TASK_SOURCE_REL).takeIf { it.isFile }?.let { return it.readText() }
        File(dir, "interpreter-compiler-gradle/$TASK_SOURCE_REL").takeIf { it.isFile }?.let { return it.readText() }
        dir = dir.parentFile
      }
      fail("HotReloadTask.kt not found from user.dir=${System.getProperty("user.dir")}")
      error("unreachable")
    }
  }
}
