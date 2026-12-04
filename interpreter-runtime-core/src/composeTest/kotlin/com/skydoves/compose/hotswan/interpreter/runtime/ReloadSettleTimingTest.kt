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

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Applier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composer
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableIntStateOf
import com.skydoves.compose.hotswan.interpreter.runtime.testutil.StubArtBridge
import com.skydoves.compose.hotswan.protocol.Messages
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.net.ServerSocket
import java.util.Base64

/**
 * When a reload's settle may be published, against a real `Recomposer`.
 *
 * The drain polls every 24 ms and ends at the first poll that finds the recomposer drained. The worry with a short
 * poll is that it would see the reload as drained before its recompose was scheduled. For the whole-tree and
 * code-token routes it cannot: the invalidation runs in the main-thread post queued ahead of every poll, so from
 * the first poll on the reload's work is pending until a frame recomposes it. Pinned by running the drain as many
 * times as it likes with no frame.
 *
 * The full structural rebuild hands the recomposer nothing (it composes synchronously and leaves `SubcomposeLayout`
 * content to the next measure), and its exposure is a poll delivered ahead of the traversal. This queue ignores
 * delays and has no measure phase, so it pins order, not timing: the last two tests pin that the settle applies
 * pending layout itself before it publishes, and never after a drain that did not prove quiescence.
 *
 * This source set has no Compose compiler, so the content is a hand-written restart group.
 */
class ReloadSettleTimingTest {

  private companion object {
    const val OWNER = "com/example/TimingKt"
    const val ROW_DESC = "(Landroidx/compose/runtime/Composer;I)Ljava/lang/String;"
  }

  private class NoopApplier : AbstractApplier<Unit>(Unit) {
    override fun insertTopDown(index: Int, instance: Unit) = Unit
    override fun insertBottomUp(index: Int, instance: Unit) = Unit
    override fun remove(index: Int, count: Int) = Unit
    override fun move(from: Int, to: Int, count: Int) = Unit
    override fun onClear() = Unit
  }

  /** A node that names its Owner the way `LayoutNode.getOwner$ui()` does. */
  class StandInNode(private val owner: StandInOwner) {
    fun getOwner(): StandInOwner = owner
  }

  /** An Owner whose `measureAndLayout(sendPointerUpdate)` (the frame's own entry point) records each call. */
  class StandInOwner {
    var onLayout: () -> Unit = {}
    fun measureAndLayout(sendPointerUpdate: Boolean) {
      onLayout()
    }
  }

  private class StandInApplier(root: StandInNode) : AbstractApplier<StandInNode>(root) {
    override fun insertTopDown(index: Int, instance: StandInNode) = Unit
    override fun insertBottomUp(index: Int, instance: StandInNode) = Unit
    override fun remove(index: Int, count: Int) = Unit
    override fun move(from: Int, to: Int, count: Int) = Unit
    override fun onClear() = Unit
  }

  private class DeferringMainThread : MainThreadExecutor {
    val queue = ArrayDeque<() -> Unit>()
    override fun post(action: () -> Unit) {
      queue.addLast(action)
    }
    override fun postDelayed(delayMs: Long, action: () -> Unit) {
      queue.addLast(action)
    }

    /** Each round runs what was queued when it started (a poll re-posts itself into the next one). */
    fun runRounds(rounds: Int) {
      repeat(rounds) {
        val batch = queue.toList()
        queue.clear()
        batch.forEach { it() }
      }
    }
  }

  private val logLines = mutableListOf<String>()
  private val originalSink = HotLog.sink

  /**
   * Read by a body that has nothing else to read. A restart scope that read no state is not
   * recomposable (`endRestartGroup()` hands back no scope to give a block to), so the whole-tree pass
   * would invalidate nothing and the drain would rightly settle at once.
   */
  private val someState = mutableIntStateOf(0)

  @Before fun setUp() {
    Interpreter.resetCodeInvalidationForTesting()
    logLines.clear()
    HotLog.sink = HotLog.Sink { _, _, msg, _ -> synchronized(logLines) { logLines += msg } }
  }

  @After fun tearDown() {
    HotLog.sink = originalSink
    Interpreter.resetCodeInvalidationForTesting()
  }

  /** A facade with one composable, `Row`, returning [rowText]. */
  private fun route(rowText: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "Row", ROW_DESC, null, null).apply {
      visitCode()
      visitLdcInsn(rowText)
      visitInsn(Opcodes.ARETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun installed(): ClassTable {
    val apk = route("row")
    return ClassTable().apply {
      setArtClassProbe { _ -> false }
      setBaselineBytesProbe { n -> if (n == OWNER) apk else null }
      installNewFromBytecode(apk)
    }
  }

  private fun server(table: ClassTable, main: DeferringMainThread) = HotSwanV2Server(
    InterpreterDispatcher(table, StubArtBridge()),
    javaClass.classLoader!!,
    basePort = ServerSocket(0).use { it.localPort },
    mainThread = main,
  )

  private fun push(s: HotSwanV2Server, classes: Map<String, ByteArray>): Long {
    val reply = s.handleReload(
      Messages.InterpreterReloadRequest(
        buildId = "b1",
        compilerPluginVersion = "test",
        interpClasses = classes.mapValues { Base64.getEncoder().encodeToString(it.value) },
      ),
    )
    return (reply as Messages.InterpreterReloadResponse.Ok).reloadGeneration
  }

  /** One frame, once the recomposer's runner is waiting for it (a frame sent earlier is lost). */
  private suspend fun frame(clock: BroadcastFrameClock, time: Long) {
    var spins = 0
    while (!clock.hasAwaiters && spins++ < 100) yield()
    clock.sendFrame(time)
    repeat(10) { yield() }
  }

  /** A composition on a running `Recomposer` whose content runs [body] in one restart group. */
  private fun withComposition(
    body: () -> Unit,
    applier: Applier<*> = NoopApplier(),
    test: suspend (BroadcastFrameClock, () -> Int) -> Unit,
  ) = runBlocking {
    val clock = BroadcastFrameClock()
    val recomposer = Recomposer(coroutineContext + clock)
    val runner = launch(clock) { recomposer.runRecomposeAndApplyChanges() }
    var compositions = 0
    lateinit var content: (Composer, Int) -> Unit
    content = { composer, _ ->
      composer.startRestartGroup(1)
      body()
      compositions += 1
      composer.endRestartGroup()?.updateScope { c, changed -> content(c, changed) }
    }
    val composition = Composition(applier, recomposer)
    try {
      Composition::class.java.getMethod("setContent", Function2::class.java).invoke(composition, content)
      frame(clock, 0L)
      assertTrue("the composition ran", compositions >= 1)
      test(clock) { compositions }
    } finally {
      composition.dispose()
      recomposer.cancel()
      runner.cancelAndJoin()
    }
  }

  /** The drain polls 11 times with no frame; nothing may be published until the frame recomposes. */
  private suspend fun assertSettlesOnlyAfterTheFrame(
    s: HotSwanV2Server,
    gen: Long,
    main: DeferringMainThread,
    clock: BroadcastFrameClock,
    compositions: () -> Int,
  ) {
    val before = compositions()
    main.runRounds(12)
    assertNull(
      "no frame has run, so neither has the reload's recompose: the settle must not be published yet; $logLines",
      s.awaitSettle(gen, 0),
    )
    frame(clock, 1L)
    assertEquals("the frame recomposed", before + 1, compositions())
    main.runRounds(1)
    val settled = s.awaitSettle(gen, 0)
    assertNotNull("the poll after the frame publishes the settle", settled)
    assertTrue("…as proven quiescent, not as capped", settled!!.recomposerIdle)
  }

  @Test
  fun `a whole-tree reload is not settled before the frame that recomposes it`() = withComposition({ someState.intValue }) { clock, compositions ->
    val main = DeferringMainThread()
    val s = server(ClassTable(), main)
    val gen = push(s, emptyMap())
    assertSettlesOnlyAfterTheFrame(s, gen, main, clock, compositions)
    assertTrue("$logLines", logLines.any { it.startsWith("whole-tree force+invalidateAll") })
  }

  @Test
  fun `a code-token reload is not settled before the frame that recomposes it`() {
    val table = installed()
    val ic = table.findInterpretedClass(OWNER)!!
    val row = ic.findDeclaredMethod("Row$ROW_DESC")!!
    // What an interpreted `Row` does at entry: read its code token in the scope that runs it.
    withComposition({ Interpreter.observeCode(ic, row) }) { clock, compositions ->
      val main = DeferringMainThread()
      val s = server(table, main)
      val gen = push(s, mapOf(OWNER to route("edited")))
      assertSettlesOnlyAfterTheFrame(s, gen, main, clock, compositions)
      assertTrue("$logLines", logLines.any { it.startsWith("code tokens: 1 changed method(s)") })
    }
  }

  @Test
  fun `the settle is published before the post-recompose slot walk`() = withComposition({ someState.intValue }) { clock, _ ->
    val main = DeferringMainThread()
    val s = server(ClassTable(), main)
    var gen = -1L
    // One entry per walk: was the settle already published when it ran?
    val publishedAtWalk = mutableListOf<Boolean>()
    HotLog.sink = HotLog.Sink { _, _, msg, _ ->
      if (msg.startsWith("SlotPreservation: post-recompose")) publishedAtWalk += s.awaitSettle(gen, 0) != null
    }
    gen = push(s, emptyMap())
    main.runRounds(2)
    frame(clock, 1L)
    main.runRounds(2)
    assertEquals("one walk, after the settle was published", listOf(true), publishedAtWalk)
  }

  @Test
  fun `a settle applies the pending layout before it publishes`() {
    val owner = StandInOwner()
    withComposition({ someState.intValue }, StandInApplier(StandInNode(owner))) { clock, _ ->
      val main = DeferringMainThread()
      val s = server(ClassTable(), main)
      var gen = -1L
      // One entry per layout pass: was the settle already published when it ran?
      val publishedAtLayout = mutableListOf<Boolean>()
      owner.onLayout = { publishedAtLayout += s.awaitSettle(gen, 0) != null }
      gen = push(s, emptyMap())
      main.runRounds(2)
      frame(clock, 1L)
      main.runRounds(2)
      assertNotNull("the drain settled", s.awaitSettle(gen, 0))
      assertEquals("one layout pass, before the settle was published", listOf(false), publishedAtLayout)
    }
  }

  @Test
  fun `a settle that never proved quiescence applies no layout`() {
    // The whole-tree pass force-arms every composition, and a measure pass over force-armed compositions can freeze
    // the app; an unproven drain may still be holding exactly that.
    val owner = StandInOwner()
    var layouts = 0
    owner.onLayout = { layouts += 1 }
    withComposition({ someState.intValue }, StandInApplier(StandInNode(owner))) { _, _ ->
      val main = DeferringMainThread()
      val s = server(ClassTable(), main)
      val gen = push(s, emptyMap())
      main.runRounds(200) // no frame: the recompose never runs and the drain reaches its cap
      val settled = s.awaitSettle(gen, 0)
      assertNotNull("the drain settled at its cap", settled)
      assertFalse("capped, not proven", settled!!.recomposerIdle)
      assertEquals(0, layouts)
    }
  }
}
