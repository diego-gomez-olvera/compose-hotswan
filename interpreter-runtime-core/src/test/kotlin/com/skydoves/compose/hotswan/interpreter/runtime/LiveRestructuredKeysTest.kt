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
package com.skydoves.compose.hotswan.interpreter.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

/**
 * A re-shape counts only where a live group was built with the old layout.
 *
 * When the push compiles incrementally while the APK was built in full, a file's `@Preview` lambda can pass
 * `SettingsViewModel.$stable << 6` where the APK passed `0`; [ClassTable.shiftsCalleeSlotCursor] reads that as a
 * moved mask and the reload takes the structural path. That path replaces the preview lambda's group (in no live
 * composition, so nothing) and skips every other invalidation, so a one-literal edit elsewhere in the file is
 * installed and reported applied but never re-runs.
 *
 * The server still asks Compose to replace every re-shaped key, and also re-runs the reload's changed bodies when
 * the replace provably reached nothing ([HotSwanV2Server.nothingLiveReplaced]): every re-shaped body opens a
 * restart group of its own on every running version ([ClassTable.previewRestructureProof]; a groupless
 * composable's key is matched through its callers' groups, which a snapshot cannot see), the proof covers every
 * key the replace was given, and a complete snapshot ([SlotPreservation.Snapshot.complete]: every recomposer read,
 * none holding parked compositions, every composition walked to its leaves with every key read) shows none of
 * those groups live.
 */
class LiveRestructuredKeysTest {

  private fun group(key: Any?) = SlotPreservation.GroupSlots(
    key = key,
    sourceInfo = null,
    node = null,
    keyPath = listOf(key),
    data = emptyList(),
    nonEmptySlotCount = 0,
    compositionGroup = null,
  )

  private fun snapshot(complete: Boolean, vararg compositions: List<Any?>) = SlotPreservation.Snapshot(
    compositions.map { keys -> SlotPreservation.CompositionSnapshot(composition = Any(), groups = keys.map(::group)) },
    complete = complete,
  )

  @Test fun `a re-shaped key no live group carries is dropped`() {
    val live = snapshot(complete = true, listOf(-354637567, 574657897, 1576524929))
    assertEquals(emptySet<Int>(), SlotPreservation.liveGroupKeys(live, setOf(-903967987)))
  }

  @Test fun `a key a live group carries is kept, in any composition`() {
    val live = snapshot(complete = true, listOf(1, 2), listOf(3, -903967987))
    assertEquals(setOf(-903967987, 2), SlotPreservation.liveGroupKeys(live, setOf(-903967987, 2, 99)))
  }

  @Test fun `an incomplete snapshot cannot prove an absence, so every key stays`() {
    val partial = snapshot(complete = false, listOf(1, 2))
    assertEquals(setOf(-903967987), SlotPreservation.liveGroupKeys(partial, setOf(-903967987)))
  }

  @Test fun `no snapshot keeps every key`() {
    assertEquals(setOf(7, 8), SlotPreservation.liveGroupKeys(null, setOf(7, 8)))
  }

  @Test fun `a snapshot built without saying it is complete is treated as incomplete`() {
    val unsaid = SlotPreservation.Snapshot(listOf(SlotPreservation.CompositionSnapshot(Any(), listOf(group(1)))))
    assertEquals(setOf(5), SlotPreservation.liveGroupKeys(unsaid, setOf(5)))
  }

  @Test fun `an object key of another type is not the Int key`() {
    val live = snapshot(complete = true, listOf("42", 42L))
    assertEquals(emptySet<Int>(), SlotPreservation.liveGroupKeys(live, setOf(42)))
  }

  @Test fun `a boxed Integer object key reads as present, the safe direction`() {
    // `key(id)` with an Int id, or HotSwan's own call groups (`startMovableGroup(int, Integer)`), report an Integer
    // object key. It can only make a re-shaped key look live, which keeps the structural path.
    val live = snapshot(complete = true, listOf(Integer.valueOf(42)))
    assertEquals(setOf(42), SlotPreservation.liveGroupKeys(live, setOf(42)))
  }

  // ── The snapshot's own completeness ────────────────────────────────────────────────────────

  @Test fun `a walk of every composition to its leaves is complete`() {
    val s = SlotPreservation.snapshotOf(listOf(Any() to FakeData(FakeGroup(1, FakeGroup(2)))), enumeratedAll = true, empty = null)
    assertTrue(s.complete)
    assertEquals(setOf(1, 2), s.compositions.single().groups.map { it.key }.toSet())
  }

  @Test fun `a recomposer that could not be read leaves the snapshot incomplete`() {
    val s = SlotPreservation.snapshotOf(listOf(Any() to FakeData(FakeGroup(1))), enumeratedAll = false, empty = null)
    assertFalse(s.complete)
  }

  @Test fun `a composition whose data could not be read leaves it incomplete`() {
    val s = SlotPreservation.snapshotOf(
      listOf(Any() to FakeData(FakeGroup(1)), Any() to null),
      enumeratedAll = true,
      empty = null,
    )
    assertFalse(s.complete)
  }

  @Test fun `a walk stopped by its depth budget leaves it incomplete`() {
    val deep = FakeData(FakeGroup(1, FakeGroup(2, FakeGroup(3))))
    assertFalse(SlotPreservation.snapshotOf(listOf(Any() to deep), enumeratedAll = true, empty = null, depthBudget = 2).complete)
    assertTrue(SlotPreservation.snapshotOf(listOf(Any() to deep), enumeratedAll = true, empty = null, depthBudget = 8).complete)
  }

  @Test fun `a group whose key could not be read leaves it incomplete`() {
    val s = SlotPreservation.snapshotOf(listOf(Any() to FakeData(FakeGroup(1), FakeGroup(KEY_THROWS))), enumeratedAll = true, empty = null)
    assertFalse(s.complete)
  }

  // ── The routing decision ───────────────────────────────────────────────────────────────────

  private fun proof(provable: Boolean = true, vararg keys: Int) = ClassTable.RestructureProof(keys.toSet(), provable)

  private fun decide(
    enabled: Boolean = true,
    needs: Boolean = true,
    keys: Set<Int> = setOf(-903967987),
    proof: ClassTable.RestructureProof? = proof(true, -903967987),
    snapshot: SlotPreservation.Snapshot? = snapshot(complete = true, listOf(-354637567, 574657897)),
  ) = HotSwanV2Server.nothingLiveReplaced(enabled, needs, keys, proof, snapshot)

  @Test fun `proven restart groups absent from a complete snapshot were not replaced`() {
    assertTrue(decide())
  }

  @Test fun `anything short of that keeps the structural path`() {
    assertFalse("switch off", decide(enabled = false))
    assertFalse("not a structural reload", decide(needs = false))
    assertFalse("a keyless whole-composition rebuild", decide(keys = emptySet()))
    assertFalse("no proof", decide(proof = null))
    assertFalse("a re-shaped body without a restart group of its own", decide(proof = proof(false, -903967987)))
    assertFalse("a key the proof does not cover (the swap added it)", decide(keys = setOf(-903967987, 5)))
    assertFalse("no snapshot", decide(snapshot = null))
    assertFalse("an incomplete snapshot", decide(snapshot = snapshot(complete = false, listOf(1))))
    assertFalse("a re-shaped key some live group carries", decide(snapshot = snapshot(complete = true, listOf(1), listOf(-903967987))))
    assertFalse(
      "a running-side key the replace was not given, live",
      decide(proof = proof(true, -903967987, 77), snapshot = snapshot(complete = true, listOf(77))),
    )
  }

  // ── Which re-shaped bodies are provable ────────────────────────────────────────────────────

  /**
   * One class with one composable body that calls a composable callee, the shape the proof reads: [restartKey]
   * opens the body's own restart group, [metaKey] is its `@FunctionKeyMeta`, [factoryKey] is handed to
   * `rememberComposableLambda` by a sibling method, and [changed] is the callee's `$changed` (moving it from 48 to
   * 805306416 is the mask shift that makes the body re-shape).
   */
  private fun classWith(restartKey: Int?, metaKey: Int?, factoryKey: Int?, changed: Int): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    cw.visitSource("Settings.kt", null)
    val mv = cw.visitMethod(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, "body", "(L$COMPOSER;I)V", null, null)
    if (metaKey != null) {
      mv.visitAnnotation("Landroidx/compose/runtime/internal/FunctionKeyMeta;", false).apply {
        visit("key", metaKey)
        visitEnd()
      }
    }
    mv.visitCode()
    if (restartKey != null) {
      mv.visitVarInsn(Opcodes.ALOAD, 0)
      mv.visitLdcInsn(restartKey)
      mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startRestartGroup", "(I)L$COMPOSER;", true)
      mv.visitInsn(Opcodes.POP)
    }
    mv.visitInsn(Opcodes.ACONST_NULL)
    mv.visitVarInsn(Opcodes.ALOAD, 0)
    mv.visitLdcInsn(changed)
    mv.visitLdcInsn(0)
    mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/example/CalleeKt", "Callee", "(Ljava/lang/Object;L$COMPOSER;II)V", false)
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    if (factoryKey != null) {
      val f = cw.visitMethod(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, "factory", "(L$COMPOSER;)Ljava/lang/Object;", null, null)
      f.visitCode()
      f.visitLdcInsn(factoryKey)
      f.visitInsn(Opcodes.ICONST_1)
      f.visitInsn(Opcodes.ACONST_NULL)
      f.visitVarInsn(Opcodes.ALOAD, 0)
      f.visitIntInsn(Opcodes.BIPUSH, 54)
      f.visitMethodInsn(
        Opcodes.INVOKESTATIC,
        "androidx/compose/runtime/internal/ComposableLambdaKt",
        "rememberComposableLambda",
        "(IZLjava/lang/Object;L$COMPOSER;I)Landroidx/compose/runtime/internal/ComposableLambda;",
        false,
      )
      f.visitInsn(Opcodes.ARETURN)
      f.visitMaxs(0, 0)
      f.visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun proofOf(apk: ByteArray, push: ByteArray): ClassTable.RestructureProof =
    ClassTable().apply { setBaselineBytesProbe { n -> if (n == OWNER) apk else null } }.previewRestructureProof(OWNER, push)

  @Test fun `a body that opens its own restart group is provable, by that key`() {
    val p = proofOf(classWith(12345, 12345, null, 48), classWith(12345, 12345, null, 805306416))
    assertTrue(p.provable)
    assertTrue(p.keys.toString(), 12345 in p.keys)
  }

  @Test fun `a lambda body whose class hands its key to a factory is provable`() {
    val p = proofOf(classWith(null, 555, 555, 48), classWith(null, 555, 555, 805306416))
    assertTrue(p.provable)
    assertTrue(p.keys.toString(), 555 in p.keys)
  }

  @Test fun `a groupless body is not, its slots sit in a caller's group`() {
    assertFalse(proofOf(classWith(null, 777, null, 48), classWith(null, 777, null, 805306416)).provable)
  }

  @Test fun `a lambda body whose factory is elsewhere is not`() {
    assertFalse(proofOf(classWith(null, 555, null, 48), classWith(null, 555, null, 805306416)).provable)
  }

  @Test fun `a body that names no group is not`() {
    assertFalse(proofOf(classWith(null, null, null, 48), classWith(null, null, null, 805306416)).provable)
  }

  @Test fun `the proof is read on the running side, the one that built the live slots`() {
    // Groupless in the installed build, restartable in the push: the live slots are in the callers' groups.
    assertFalse(proofOf(classWith(null, 777, null, 48), classWith(777, 777, null, 805306416)).provable)
  }

  @Test fun `a push that re-shapes nothing is vacuously provable and names nothing`() {
    val same = classWith(12345, 12345, null, 48)
    val p = proofOf(same, same)
    assertTrue(p.provable)
    assertTrue(p.keys.toString(), p.keys.isEmpty())
  }

  // ── A recomposer's parked compositions ─────────────────────────────────────────────────────

  @Test fun `parked compositions are counted, and an unreadable count is unknown`() {
    assertEquals(0, RecomposerInvalidator.parkedCompositionCount(Parked(null)))
    assertEquals(2, RecomposerInvalidator.parkedCompositionCount(Parked(mutableListOf(Any(), Any()))))
    assertEquals(null, RecomposerInvalidator.parkedCompositionCount(Parked("not a collection")))
    assertEquals(null, RecomposerInvalidator.parkedCompositionCount(Any()))
  }

  private companion object {
    const val OWNER = "com/example/SettingsKt"
    const val COMPOSER = "androidx/compose/runtime/Composer"
  }
}

/** A recomposer's `failedCompositions` field, as `RecomposerInvalidator` reads it by name. */
@Suppress("unused")
class Parked(private val failedCompositions: Any?)

private const val KEY_THROWS = "throws"

/** The shape `SlotPreservation` reads off a `CompositionData` by reflection. */
class FakeData(private vararg val groups: Any) {
  fun getCompositionGroups(): Iterable<Any> = groups.toList()
}

/** The shape it reads off a `CompositionGroup`; a key of [KEY_THROWS] makes `getKey` throw. */
class FakeGroup(private val groupKey: Any?, private vararg val children: Any) {
  fun getCompositionGroups(): Iterable<Any> = children.toList()
  fun getKey(): Any? = if (groupKey == KEY_THROWS) throw IllegalStateException("unreadable key") else groupKey
  fun getSourceInfo(): String? = null
  fun getNode(): Any? = null
  fun getData(): Iterable<Any?> = emptyList()
}
