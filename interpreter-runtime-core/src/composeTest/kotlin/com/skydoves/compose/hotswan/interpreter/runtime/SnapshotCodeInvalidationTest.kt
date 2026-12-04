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

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * The code-token seam ([CodeInvalidationSignal]), against Compose's own read tracking.
 *
 * `SnapshotStateObserver` is the mechanism a composition attaches reads with (see
 * [SnapshotLiteralInvalidationTest] for why that makes it the right harness). Each test names the property that
 * lets a class-bytes reload skip the whole-tree pass: an edited composable reaches every instance that ran it and
 * nothing that did not.
 */
class SnapshotCodeInvalidationTest {

  private lateinit var observer: SnapshotStateObserver
  private lateinit var signal: SnapshotCodeInvalidationSignal
  private val notified = mutableListOf<Any>()

  /** One instance in a field: `SnapshotStateObserver` keys its scope map by this callback's identity. */
  private val onChanged: (Any) -> Unit = { scope -> notified += scope }

  private val card = CodeKey("a/CardKt", "Card", "(Landroidx/compose/runtime/Composer;I)V")
  private val header = CodeKey("a/HeaderKt", "Header", "(Landroidx/compose/runtime/Composer;I)V")

  /** [scope] runs [methods], each entry read the way [Interpreter.observeCode] makes it. */
  private fun executes(scope: Any, vararg methods: CodeKey) =
    observer.observeReads(scope, onChanged) { methods.forEach { signal.observe(it.owner, it.name, it.desc) } }

  @Before fun setUp() {
    signal = SnapshotCodeInvalidationSignal()
    observer = SnapshotStateObserver { it() }
    observer.start()
  }

  @After fun tearDown() {
    observer.stop()
    observer.clear()
  }

  @Test
  fun `a composable's first edit reaches the scopes that ran it, through the shared token`() {
    executes("reader", card)
    executes("bystander")
    val bump = signal.bump(setOf(card))
    assertEquals(listOf<Any>("reader"), notified)
    assertEquals(0, bump.precise)
    assertEquals(1, bump.firstTime)
  }

  @Test
  fun `THE POINT - after its first edit, an edit reaches every instance that ran the composable and nothing else`() {
    signal.bump(setOf(card, header))
    // The recomposition that bump schedules re-executes them, now on their own tokens.
    executes("card-1", card)
    executes("card-2", card)
    executes("card-3", card)
    executes("header", header)
    notified.clear()
    val bump = signal.bump(setOf(card))
    assertEquals(
      "every instance, the per-INSTANCE property the deleted key walk lacked, and not the header",
      listOf<Any>("card-1", "card-2", "card-3"),
      notified.sortedBy { it.toString() },
    )
    assertEquals(1, bump.precise)
    assertEquals(0, bump.firstTime)
  }

  @Test
  fun `the declaring class and the descriptor tell two composables of one name apart`() {
    val otherClass = CodeKey("a/OtherKt", "Card", card.desc)
    val overload = CodeKey("a/CardKt", "Card", "(Ljava/lang/String;Landroidx/compose/runtime/Composer;I)V")
    signal.bump(setOf(card, otherClass, overload))
    executes("card", card)
    executes("other-class", otherClass)
    executes("overload", overload)
    notified.clear()
    signal.bump(setOf(card))
    assertEquals(listOf<Any>("card"), notified)
  }

  @Test
  fun `one bump with a first-time and a known composable reaches both sets of readers, and stays loud`() {
    signal.bump(setOf(card))
    executes("card", card)
    executes("header", header)
    notified.clear()
    val bump = signal.bump(setOf(card, header))
    assertEquals(listOf<Any>("card", "header"), notified.sortedBy { it.toString() })
    assertEquals(1, bump.precise)
    assertEquals(1, bump.firstTime)
    // The header's token was born in that bump; its next edit must still notify.
    executes("header", header)
    notified.clear()
    signal.bump(setOf(header))
    assertEquals(listOf<Any>("header"), notified)
  }

  @Test
  fun `THE SILENT ONE - the second and third edit of a composable still reach its reader`() {
    signal.bump(setOf(card))
    repeat(2) { round ->
      executes("card", card)
      notified.clear()
      signal.bump(setOf(card))
      assertEquals("edit #${round + 2} reached nobody", listOf<Any>("card"), notified)
    }
  }

  @Test
  fun `a token is readable from a snapshot taken before it was created`() {
    // A composition or snapshotFlow already running on another thread when the bump creates a token. Created in the
    // global snapshot instead, the read throws "Reading a state that was created after the snapshot was taken"; the
    // observer records the read first, so only the fallback's warning shows it, and that is what this asserts.
    val warnings = mutableListOf<String>()
    val sink = HotLog.sink
    HotLog.sink = HotLog.Sink { level, _, msg, _ -> if (level == 'W') warnings += msg }
    val older = Snapshot.takeSnapshot()
    try {
      signal.bump(setOf(card))
      older.enter { executes("older-reader", card) }
    } finally {
      older.dispose()
      HotLog.sink = sink
    }
    assertEquals("the token read must not fail: $warnings", emptyList<String>(), warnings)
    notified.clear()
    signal.bump(setOf(card)) // precise: only the readers of card's own token
    assertEquals(listOf<Any>("older-reader"), notified)
  }

  @Test
  fun `the bump names the states it wrote, for the reach count`() {
    val first = signal.bump(setOf(card))
    assertEquals(1, first.written.size)
    val second = signal.bump(setOf(card))
    assertEquals(1, second.written.size)
  }

  @Test
  fun `an execution outside any observed read subscribes nothing and does not throw`() {
    signal.observe(card.owner, card.name, card.desc)
    signal.bump(setOf(card))
    signal.observe(card.owner, card.name, card.desc)
    signal.bump(setOf(card))
    assertEquals(emptyList<Any>(), notified)
  }
}
