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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The refusal memo, driven through the real `@TaskAction`.
 *
 * [RefusalMemoTest] pins the rules; this runs `HotReloadTask.push()` against a loopback server that
 * refuses the way a real device refuses a DEX-resident class (`reloadedCount` counts only what was
 * installed, the rest comes back on `refusedClasses` with the reason on `message`).
 *
 * The assertions are on payloads and on the promoted fingerprint file, because what left the machine
 * is the thing no fake server can flatter. An idle save must not re-send a permanently refused set
 * (which would come back `nothing-applied` and be painted as a failed reload). The last tests assert
 * the emitted log lines directly through [QuietLogCapture].
 */
class RefusalMemoPushTest {

  /** The daemon-static memo outlives a test class; start every push test from a cold daemon. */
  @org.junit.Before fun coldDaemon() {
    resetHotReloadDaemonStateForTesting()
  }

  @get:Rule val tmp = TemporaryFolder()

  private var server: FakeRefusingServer? = null

  @After fun tearDown() {
    server?.close()
  }

  // ── a device that refuses ───────────────────────────────────────────────────────────────────────

  /**
   * Speaks the two frames the task uses: heartbeat (`0x03`, answering [sessionId]) and
   * `InterpreterReloadRequest` (`0x11`). Every class in [refuses] that a push carries is answered as
   * refused (not counted in `reloadedCount`, named on `refusedClasses`, explained on `message`), which
   * is the shape `HotSwanV2Server` produces for a DEX-resident class it cannot swap.
   */
  private class FakeRefusingServer(@Volatile var sessionId: String) : AutoCloseable {
    val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val payloads = CopyOnWriteArrayList<String>()

    /** Internal names this device cannot swap (already resident in its install-time DEX). */
    val refuses: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet<String>())

    private val thread = Thread {
      runCatching {
        while (!socket.isClosed) {
          val client = socket.accept()
          client.use {
            val input = DataInputStream(it.getInputStream())
            val type = input.readByte()
            val size = input.readInt()
            val body = ByteArray(size).also { b -> input.readFully(b) }
            when (type) {
              FRAME_TYPE_HEARTBEAT -> it.getOutputStream().write(
                frame(FRAME_TYPE_HEARTBEAT, """{"kind":"heartbeat","sessionId":"$sessionId"}"""),
              )
              0x11.toByte() -> {
                val payload = String(body, Charsets.UTF_8)
                payloads += payload
                val carried = namesIn(payload)
                val refused = carried.filter { n -> n in refuses }
                val applied = carried.size - refused.size
                val message = if (refused.isEmpty()) {
                  ""
                } else {
                  "${refused.size} class(es) could not be swapped (already resident in the " +
                    "install-time DEX and not shadow-eligible) — rebuild + reinstall to apply: " +
                    refused.joinToString()
                }
                it.getOutputStream().write(
                  frame(
                    0x12,
                    """{"kind":"ok","reloadedCount":$applied,"skippedRClasses":[],""" +
                      """"message":"$message","appliedCount":$applied,"structuralKeyCount":0,""" +
                      """"bodyChangedKeyCount":1,"rememberReinitCount":0,""" +
                      """"processSessionId":"$sessionId",""" +
                      """"refusedClasses":[${refused.joinToString(",") { n -> "\"$n\"" }}]}""",
                  ),
                )
              }
            }
            it.getOutputStream().flush()
          }
        }
      }
    }.apply {
      isDaemon = true
      start()
    }

    val port: Int get() = socket.localPort

    override fun close() {
      runCatching { socket.close() }
      thread.interrupt()
    }

    private fun frame(type: Byte, json: String): ByteArray {
      val p = json.toByteArray(Charsets.UTF_8)
      return byteArrayOf(
        type,
        (p.size ushr 24).toByte(), (p.size ushr 16).toByte(), (p.size ushr 8).toByte(), p.size.toByte(),
      ) + p
    }
  }

  // ── fixtures ────────────────────────────────────────────────────────────────────────────────────

  private val screen = "a/ScheduleScreenKt"
  private val serializer = "a/Flags\$\$serializer"
  private val receiver = "a/AlarmBroadcastReceiver"

  private fun classBytes(name: String, marker: String): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    cw.visitSource(marker, null)
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun lambdaBytes(name: String, owner: String, marker: String): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    cw.visitOuterClass(owner, "invoke", "()V")
    cw.visitSource(marker, null)
    cw.visitEnd()
    return cw.toByteArray()
  }

  private lateinit var classDir: File
  private lateinit var mirror: File
  private lateinit var committedFile: File

  /** What a build leaves on disk: the `.class` files plus the extractor's pending sidecar. */
  private fun stageBuild(classes: Map<String, ByteArray>) {
    classDir.walkBottomUp().filter { it.isFile && it.name.endsWith(".class") }.forEach { it.delete() }
    for ((name, bytes) in classes) {
      File(classDir, "$name.class").also {
        it.parentFile.mkdirs()
        it.writeBytes(bytes)
      }
    }
    File(mirror, EmittedClassFingerprint.PENDING_SIDECAR_NAME).writeText(
      EmittedClassFingerprint.serializePending(
        committedFile.absolutePath,
        classes.mapValues { EmittedClassFingerprint.hash(it.value) },
      ),
    )
  }

  private fun newTask(port: Int): HotReloadTask {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks.register("hotReloadUnderTest", HotReloadTask::class.java).get()
    task.classDirs.from(classDir)
    task.appOwnFingerprintDir.set(mirror)
    task.host.set("127.0.0.1")
    task.port.set(port)
    task.useAdbForwarding.set(false)
    task.buildId.set("test-build")
    task.compilerPluginVersion.set("test")
    task.readTimeoutMs.set(5_000)
    return task
  }

  private fun setUpDirs() {
    classDir = tmp.newFolder("interp", "debug")
    mirror = tmp.newFolder("interp-crossmodule", "debug")
    committedFile = File(tmp.newFolder("emitted-fingerprint"), "debug.txt")
  }

  private fun deliveredNames(payload: String): Set<String> = namesIn(payload).toSet()

  // ── the save sequence ───────────────────────────────────────────────────────────────────────────

  @Test fun `an unchanged permanent refusal is delivered once, then never again - and the no-op is not an error`() {
    setUpDirs()
    val v1 = classBytes(screen, "v1")
    val ser = classBytes(serializer, "gen")
    val rec = classBytes(receiver, "gen")
    stageBuild(mapOf(screen to v1, serializer to ser, receiver to rec))

    server = FakeRefusingServer("sess-1").apply { refuses += setOf(serializer, receiver) }
    val task = newTask(server!!.port)

    // ── cycle 1: the first push after an install. Everything goes; the device refuses two.
    task.push()
    assertEquals(
      "the first push must offer everything — the refusal is not yet known",
      setOf(screen, serializer, receiver),
      deliveredNames(server!!.payloads[0]),
    )
    val promoted = EmittedClassFingerprint.parse(committedFile.readText())
    assertTrue("the applied class is recorded as delivered", promoted.containsKey(screen))
    assertFalse(
      "a REFUSED class must never enter the delivered record (it would silently drop the next edit)",
      promoted.containsKey(serializer),
    )

    // ── cycle 2: the same file edited again. Only the edit may travel.
    stageBuild(mapOf(screen to classBytes(screen, "v2"), serializer to ser, receiver to rec))
    task.push()
    assertEquals(
      "the permanently-refused classes must NOT ride along a second time, or every " +
        "save re-warns about them",
      setOf(screen),
      deliveredNames(server!!.payloads[1]),
    )

    // ── cycle 3: the editor's autosave. Nothing changed at all.
    task.push()
    assertEquals(
      "a save with nothing new to say must not reach the device at all — such a push is " +
        "reported `nothing-applied` and painted as a hard ERROR",
      2,
      server!!.payloads.size,
    )
  }

  /**
   * The user's own edit is refused: reported on every save, and it does not fade.
   *
   * Two mechanisms keep it loud, and both are needed.
   *  1. The memo is keyed by bytes, so editing a class the app already refused is a miss: the edit
   *     is delivered, is refused, and is reported for this edit.
   *  2. The memo is written only where the delivered-fingerprint promotion is written, inside the
   *     applied branch. A push in which nothing applied records nothing, so it does not go quiet on
   *     the next save either: nothing the pusher had to say reached the app, so it must say it again
   *     until the user rebuilds.
   */
  @Test fun `an edit the app refuses is reported on every save until it is fixed`() {
    setUpDirs()
    val v1 = classBytes(screen, "v1")
    stageBuild(mapOf(screen to v1, serializer to classBytes(serializer, "gen1")))
    server = FakeRefusingServer("sess-1").apply { refuses += serializer }
    val task = newTask(server!!.port)

    task.push()
    // A save that touches nothing: the unrelated refusal that rode a successful push stays home.
    task.push()
    assertEquals(1, server!!.payloads.size)

    // Now the user edits the refused class itself. Nothing else changed, so nothing else applies.
    stageBuild(mapOf(screen to v1, serializer to classBytes(serializer, "gen2")))
    task.push()
    assertEquals(2, server!!.payloads.size)
    assertTrue(
      "a changed refused class must reach the device so the refusal is reported for THIS edit",
      serializer in deliveredNames(server!!.payloads[1]),
    )
    assertFalse(
      "…and being refused again, it must still stay OUT of the delivered record",
      EmittedClassFingerprint.parse(committedFile.readText()).containsKey(serializer),
    )

    // ...and the next save must say it again: the edit is still not live, and going quiet here would
    // be a false green.
    task.push()
    assertEquals(3, server!!.payloads.size)
    assertEquals(
      "an all-refused push must keep being made — its refusal is the user's own edit",
      setOf(serializer),
      deliveredNames(server!!.payloads[2]),
    )
  }

  /**
   * A mixed push must not silence the user's own refusal.
   *
   * One save edits `Flags.kt` (adding a `@Serializable` field, so `Flags$$serializer` is DEX-resident
   * and refused) and `ScheduleScreen.kt`. The screen applies, so the memo advances and records the
   * serializer. If the next save touched only `ScheduleScreen.kt`, a plain memo hit would thin the
   * serializer and the app would stay stale with respect to `Flags.kt` with nothing saying so.
   *
   * What must hold, and what this asserts on the wire:
   *  - the refusal the user's own edit produced keeps travelling (so it keeps being refused and
   *    reported) on the saves after the one that changed it;
   *  - the structural refusal the user never touched (`AlarmBroadcastReceiver`) stays home from the
   *    save after it was first reported.
   */
  @Test fun `a mixed push keeps reporting the refusal the user's own edit produced`() {
    setUpDirs()
    val rec = classBytes(receiver, "gen")
    stageBuild(
      mapOf(screen to classBytes(screen, "v1"), serializer to classBytes(serializer, "gen1"), receiver to rec),
    )
    server = FakeRefusingServer("sess-1").apply { refuses += setOf(serializer, receiver) }
    val task = newTask(server!!.port)

    // ── cycle 1: the first push. Everything is offered; the device refuses the two structural ones.
    task.push()
    assertEquals(setOf(screen, serializer, receiver), deliveredNames(server!!.payloads[0]))

    // ── cycle 2: one save edits Flags.kt and ScheduleScreen.kt. Both travel; the untouched
    //    BroadcastReceiver does not (it is byte-identical to what this process already refused).
    stageBuild(
      mapOf(screen to classBytes(screen, "v2"), serializer to classBytes(serializer, "gen2"), receiver to rec),
    )
    task.push()
    assertEquals(
      "the edited refusal must travel; the structural one must not",
      setOf(screen, serializer),
      deliveredNames(server!!.payloads[1]),
    )

    // ── cycle 3: the next save touches only ScheduleScreen.kt. `Flags$$serializer` is byte-identical
    //    to cycle 2, which is exactly where it must not fall silent.
    stageBuild(
      mapOf(screen to classBytes(screen, "v3"), serializer to classBytes(serializer, "gen2"), receiver to rec),
    )
    task.push()
    val cycle3 = deliveredNames(server!!.payloads[2])
    assertTrue(
      "the refusal the user's own edit produced must be re-offered so it is refused and REPORTED " +
        "again — silencing it because its bytes stopped changing leaves the app stale w.r.t. " +
        "Flags.kt with nothing saying so: $cycle3",
      serializer in cycle3,
    )
    assertFalse(
      "…and the structural noise the user never touched must still stay home (criterion 2): $cycle3",
      receiver in cycle3,
    )

    // ── cycle 4: an idle autosave, nothing changed at all. The re-armed refusal does not fade.
    task.push()
    assertEquals(
      "an unfixed refusal of the user's own edit is still the honest thing to say",
      setOf(serializer),
      deliveredNames(server!!.payloads[3]),
    )
    assertFalse(
      "a refused class must never enter the delivered record, re-armed or not",
      EmittedClassFingerprint.parse(committedFile.readText()).containsKey(serializer),
    )
  }

  /**
   * The re-arm's exit, end to end. Once the app can finally take the class (a rebuild made it
   * shadow-eligible), the re-arm is cleared and a later refusal of it starts over as an ordinary
   * first offer, quiet from the save after it. Without this the class would be re-sent forever.
   */
  @Test fun `a re-armed refusal that the app finally applies goes quiet again`() {
    setUpDirs()
    // Every cycle also edits the screen: the memo (like the delivered record) only advances on a push
    // that applied something, so a sequence of all-refused pushes would never reach the record site.
    fun build(screenMarker: String, serMarker: String) = stageBuild(
      mapOf(screen to classBytes(screen, screenMarker), serializer to classBytes(serializer, serMarker)),
    )
    build("v1", "gen1")
    server = FakeRefusingServer("sess-1").apply { refuses += serializer }
    val task = newTask(server!!.port)

    task.push()
    // The user edits the serializer's source: new bytes, refused again, so it is re-armed.
    build("v2", "gen2")
    task.push()
    // The app can take it now (a rebuild made it shadow-eligible), and does, so the re-arm is cleared.
    server!!.refuses.clear()
    build("v3", "gen2")
    task.push()
    assertEquals("the re-armed class must have kept travelling", 3, server!!.payloads.size)
    assertTrue(serializer in deliveredNames(server!!.payloads[2]))

    // It is refused again much later, on a fresh edit, but as a first offer for this process, so
    // the save after it is quiet. Without clearing the re-arm this would re-send forever.
    server!!.refuses += serializer
    build("v4", "gen3")
    task.push()
    build("v5", "gen3")
    task.push()
    assertEquals(
      "after the app applied it the re-arm is gone, so an unchanged later refusal stays home",
      setOf(screen),
      deliveredNames(server!!.payloads[4]),
    )
  }

  /**
   * A rebuild and reinstall restarts the app, and the new process reports a new session id.
   * Everything the old process refused is therefore offered again, to the freshly installed DEX,
   * which is where those classes now belong.
   */
  @Test fun `a restarted app is offered every once-refused class again`() {
    setUpDirs()
    val v1 = classBytes(screen, "v1")
    val ser = classBytes(serializer, "gen")
    stageBuild(mapOf(screen to v1, serializer to ser))
    server = FakeRefusingServer("sess-1").apply { refuses += serializer }
    val task = newTask(server!!.port)

    task.push()
    task.push()
    assertEquals("steady state: nothing left to send", 1, server!!.payloads.size)

    // ...the user rebuilds and reinstalls. Same bytes on disk, a new app process.
    server!!.sessionId = "sess-2"
    server!!.refuses.clear()
    task.push()
    assertEquals(2, server!!.payloads.size)
    assertEquals(
      "a new app process must be offered everything again, refusals included",
      setOf(screen, serializer),
      deliveredNames(server!!.payloads[1]),
    )
  }

  /**
   * The revert case. X is refused at `gen1`; the user edits it to `gen2` and the app takes it; the
   * user then reverts to `gen1`. The revert must travel: the app is holding `gen2`, and a memo that
   * still claimed "refused at gen1" would leave the screen showing the edit the user just undid.
   */
  @Test fun `a refusal that a later push made stale does not withhold the revert`() {
    setUpDirs()
    val screenV1 = classBytes(screen, "v1")
    val gen1 = classBytes(serializer, "gen1")
    stageBuild(mapOf(screen to screenV1, serializer to gen1))
    server = FakeRefusingServer("sess-1").apply { refuses += serializer }
    val task = newTask(server!!.port)

    // The screen applies, the serializer is refused at `gen1`, and that refusal is remembered.
    task.push()
    // The app can take it now (it became shadow-eligible), and the user edits it.
    server!!.refuses.clear()
    stageBuild(mapOf(screen to screenV1, serializer to classBytes(serializer, "gen2")))
    task.push()
    // ...and then reverts, back to the exact bytes that were once refused.
    stageBuild(mapOf(screen to screenV1, serializer to gen1))
    task.push()

    assertEquals(3, server!!.payloads.size)
    assertEquals(
      "the revert must reach the device — the app is holding gen2, and a memo entry that outlived " +
        "the refusal it described would leave the undone edit on screen",
      setOf(serializer),
      deliveredNames(server!!.payloads[2]),
    )
  }

  /**
   * Owner/lambda atomicity at the call site. A refused class whose `EnclosingMethod` owner rides the
   * same push may be a lambda the runtime withheld with its declined owner, not a permanent refusal.
   * Those must keep re-delivering, or once the enclosing class applies its children stay a
   * compilation behind and the app dies dereferencing state only the new parent would have created.
   *
   * The lambda is in the memo and its digest hits; the send-time guard rescues it because push 2
   * carries its owner. Its negative twin, `a refusal whose owner does NOT ride the next push stops
   * riding it too`, is what makes the pair discriminating.
   */
  @Test fun `a refused class owned by a method in the same push keeps re-delivering`() {
    setUpDirs()
    val owner = classBytes("a/AppKt", "v1")
    val lambda = lambdaBytes("a/AppKt\$Route\$1", "a/AppKt", "v1")
    stageBuild(mapOf("a/AppKt" to owner, "a/AppKt\$Route\$1" to lambda))
    server = FakeRefusingServer("sess-1").apply { refuses += "a/AppKt\$Route\$1" }
    val task = newTask(server!!.port)

    task.push()
    // Only the enclosing class's bytes change, exactly what "rebuild the module non-incrementally" produces.
    stageBuild(mapOf("a/AppKt" to classBytes("a/AppKt", "v2"), "a/AppKt\$Route\$1" to lambda))
    task.push()

    assertEquals(2, server!!.payloads.size)
    assertTrue(
      "the withheld lambda must travel with its owner, or the two come from different compilations",
      "a/AppKt\$Route\$1" in deliveredNames(server!!.payloads[1]),
    )
  }

  /**
   * A refused lambda must not ride along with an unrelated push.
   *
   * Push 1 is a seed: it carries the whole module, so the facade `SearchKt` necessarily rides beside
   * its own nested lambda, and the lambda is refused as DEX-resident. Push 2 edits an unrelated
   * screen. `SearchKt` does not travel (the seed delivered it), so nothing can tear, and the lambda
   * has no business being in that push. If it rode along, the user would see a reinstall instruction
   * for a file they never opened.
   *
   * The owner guard must therefore apply at send time, not when the refusal is recorded: a refusal is
   * never promoted as delivered, so a lambda kept out of the memo too would be classified changed on
   * every build.
   */
  @Test fun `a refusal whose owner does NOT ride the next push stops riding it too`() {
    setUpDirs()
    val facade = "com/example/app/utils/SearchKt"
    val nested = "com/example/app/utils/SearchKt\$performSearch\$1\$allMatches\$1\$1"
    val about = "com/example/app/screens/AboutEventKt"
    val nestedBytes = lambdaBytes(nested, facade, "seed")

    // ── the seed: the whole module, facade and nested lambda together. The lambda is DEX-resident.
    stageBuild(
      mapOf(facade to classBytes(facade, "seed"), nested to nestedBytes, about to classBytes(about, "v1")),
    )
    server = FakeRefusingServer("sess-1").apply { refuses += nested }
    val task = newTask(server!!.port)
    task.push()

    // ── the first delta: one screen edited. Nothing about Search.kt changed.
    stageBuild(
      mapOf(facade to classBytes(facade, "seed"), nested to nestedBytes, about to classBytes(about, "v2")),
    )
    task.push()

    assertEquals(2, server!!.payloads.size)
    assertEquals(
      "the seed has to have carried the facade beside its lambda, or this proves nothing",
      setOf(facade, nested, about),
      deliveredNames(server!!.payloads[0]),
    )
    assertEquals(
      "the delta must carry the edited screen and nothing else — the facade is not travelling, so " +
        "its refused lambda cannot tear anything by staying home",
      setOf(about),
      deliveredNames(server!!.payloads[1]),
    )
  }

  /**
   * ...and the same sequence read as the user reads it: the `partial` "rebuild + reinstall to apply"
   * instruction is true on the seed, where that lambda really cannot be swapped, and must not appear on
   * the delta, where it would name a file the developer never opened.
   */
  @Test fun `the reinstall instruction fires on the seed that earned it and not on the delta`() {
    setUpDirs()
    val facade = "com/example/app/utils/SearchKt"
    val nested = "com/example/app/utils/SearchKt\$performSearch\$1\$allMatches\$1\$1"
    val about = "com/example/app/screens/AboutEventKt"
    val nestedBytes = lambdaBytes(nested, facade, "seed")

    stageBuild(
      mapOf(facade to classBytes(facade, "seed"), nested to nestedBytes, about to classBytes(about, "v1")),
    )
    server = FakeRefusingServer("sess-1").apply { refuses += nested }
    val task = newTask(server!!.port)
    val seed = QuietLogCapture.captureText { task.push() }
    assertTrue("the seed must say it once, because it is true: $seed", seed.contains("hotReload: partial — "))
    assertTrue("…and name the class: $seed", seed.contains(nested))

    stageBuild(
      mapOf(facade to classBytes(facade, "seed"), nested to nestedBytes, about to classBytes(about, "v2")),
    )
    val delta = QuietLogCapture.captureText { task.push() }
    assertFalse(
      "the delta must not instruct a reinstall for a file the developer never opened: $delta",
      delta.contains("hotReload: partial — "),
    )
    assertFalse("…nor name it at all: $delta", delta.contains("Search"))
  }

  // ── the accounting, as the user actually reads it ───────────────────────────────────────────────

  /**
   * The two counts, from the real `@TaskAction`, in words.
   *
   * Transposing the two arguments `push()` passes to [HotReloadMarkers.noClassesAlreadyDelivered]
   * would put each number in the other's clause. The counts are chosen distinguishable (4 live vs 2
   * refused, then 3 vs 2) so a transposition, a blank accounting, or the wrong set fed to
   * [pushAccountingOf] cannot render the same sentence. See [QuietLogCapture] for how the quiet log
   * is captured.
   */
  @Test fun `the empty-gather and delivering lines account for live and refused separately`() {
    setUpDirs()
    val applied = (1..4).associate { "a/A$it" to classBytes("a/A$it", "v1") }
    val refusedBytes = mapOf(serializer to classBytes(serializer, "gen"), receiver to classBytes(receiver, "gen"))
    stageBuild(applied + refusedBytes)
    server = FakeRefusingServer("sess-1").apply { refuses += setOf(serializer, receiver) }
    val task = newTask(server!!.port)

    task.push()

    // ── the empty gather: 4 classes the app holds, 2 it refused. Opposite claims, own clauses.
    val noClasses = QuietLogCapture.captureText { task.push() }
    assertEquals("nothing may reach the device", 1, server!!.payloads.size)
    assertTrue("the benign head must survive: $noClasses", noClasses.contains("hotReload: no-classes — "))
    assertTrue(
      "the ALREADY-LIVE count belongs to the 'already holds' clause: $noClasses",
      noClasses.contains("already holds all 4 class(es)"),
    )
    assertTrue(
      "the REFUSED count belongs to the refusal clause: $noClasses",
      noClasses.contains("2 class(es) are unchanged since this app process refused them"),
    )
    assertFalse("…and never transposed: $noClasses", noClasses.contains("already holds all 2 class(es)"))
    assertFalse(
      "…and never transposed: $noClasses",
      noClasses.contains("4 class(es) are unchanged since this app process refused"),
    )

    // ── the delivering line: one edit travels, 3 are live, 2 stay refused.
    stageBuild(applied + mapOf("a/A1" to classBytes("a/A1", "v2")) + refusedBytes)
    val delivering = QuietLogCapture.captureText { task.push() }
    assertEquals(setOf("a/A1"), deliveredNames(server!!.payloads[1]))
    assertTrue(
      "the ledger's already-live count: $delivering",
      delivering.contains("3 class(es) already live in this app, not re-sent"),
    )
    assertTrue(
      "…stated apart from the refusals, because the app does NOT hold those: $delivering",
      delivering.contains("2 class(es) this app already refused (unchanged since), not re-sent"),
    )
    assertFalse("…and never transposed: $delivering", delivering.contains("2 class(es) already live"))
    assertFalse(
      "…and never transposed: $delivering",
      delivering.contains("3 class(es) this app already refused"),
    )
  }

  private companion object {
    /** The `interpClasses` keys a payload carries. */
    fun namesIn(payload: String): List<String> =
      Regex("\"interpClasses\":\\{(.*)\\},\"removedClasses\"").find(payload)?.groupValues?.get(1)
        ?.let { body -> Regex("\"([A-Za-z0-9/\$_]+)\":\"").findAll(body).map { it.groupValues[1] }.toList() }
        ?: emptyList()
  }
}
