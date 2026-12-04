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

import com.skydoves.compose.hotswan.interpreter.runtime.testutil.StubArtBridge
import com.skydoves.compose.hotswan.protocol.Messages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.util.Base64

/**
 * `reloadedCount` must not count classes the app refused.
 *
 * `ClassTable.swapAndCollectComposableKeyDelta` has one refusal path: a class that is already
 * loadable on ART (DEX-resident) and matches none of the shadow carve-outs (FACADE / OBJECT /
 * INSTANCE) is deliberately not registered, because registering it would create a parallel
 * identity that `instanceof` on the ART side rejects. The delta comes back empty and the app keeps
 * its install-time copy, so the edit does not take effect. Counting such a class would make
 * `Ok(reloadedCount = …)`, the Gradle log and the IDE report a reload over a screen that did not
 * change.
 */
class RefusedClassNotCountedTest {

  /**
   * Drops the recompose posts. `handleReload`'s main-thread block reflects into
   * androidx.compose, which is absent from this module's test classpath; the register loop and
   * the reply (the whole subject here) run inline on the calling thread.
   */
  private object DroppingMainThread : MainThreadExecutor {
    override fun post(action: () -> Unit) = Unit
    override fun postDelayed(delayMs: Long, action: () -> Unit) = Unit
  }

  @Before fun resetGlobalLatches() {
    ReloadCrashBackstop.resetForTest()
  }

  /**
   * No `hostJvm` override: this takes the live value, which on a host JVM is `true` (desktop).
   *
   * The reply's shape must not depend on the platform, only its wording may, so these tests assert
   * the shape under the real value and pin each platform's exact sentence separately against the
   * pure builder.
   */
  private fun server(table: ClassTable) = HotSwanV2Server(
    InterpreterDispatcher(table, StubArtBridge()),
    javaClass.classLoader!!,
    basePort = 0,
    portScanRange = 1,
    mainThread = DroppingMainThread,
  )

  private fun request(vararg classes: Pair<String, ByteArray>) =
    Messages.InterpreterReloadRequest(
      buildId = "hotswan-gradle-test",
      compilerPluginVersion = "test",
      interpClasses = classes.associate { (n, b) -> n to Base64.getEncoder().encodeToString(b) },
    )

  /**
   * A sealed-subclass shape: `super` is the sealed parent (not `java/lang/Object`) plus an
   * instance field, so it matches no shadow carve-out and the ART guard refuses it. This is the
   * typical sealed UI-state ride-along the guard exists for.
   */
  private fun sealedSubclassBytes(name: String, parent: String, field: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, null, parent, null)
    cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL, field, "I", null, null).visitEnd()
    val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
    mv.visitCode()
    mv.visitVarInsn(Opcodes.ALOAD, 0)
    mv.visitMethodInsn(Opcodes.INVOKESPECIAL, parent, "<init>", "()V", false)
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** A `FooKt` facade: DEX-resident but shadow-eligible, so it is registered. */
  private fun facadeBytes(name: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "X", "I", null, 7).visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  // ── the delta's own signal ────────────────────────────────────────────────────────────────

  @Test fun `a DEX-resident non-shadow-eligible class reports registered=false`() {
    val table = ClassTable().apply { setArtClassProbe { _ -> true } }
    val delta = table.swapAndCollectComposableKeyDelta(
      sealedSubclassBytes("com/app/UiState\$Idle", "com/app/UiState", "seq"),
    )
    assertFalse("the ART guard refused this class — nothing was swapped", delta.installed)
    assertNull(
      "…and nothing may be in the table for it",
      table.findInterpretedClass("com/app/UiState\$Idle"),
    )
  }

  /**
   * A genuine no-op swap (a re-pushed byte-identical class) also yields an all-empty delta, but it
   * is registered. Only an explicit flag can tell the two apart, so "empty delta" cannot serve as
   * the refusal test.
   */
  @Test fun `a byte-identical re-push is an empty delta but still registered`() {
    val table = ClassTable()
    val bytes = facadeBytes("com/app/ColorKt")
    assertTrue(table.swapAndCollectComposableKeyDelta(bytes).installed)
    val second = table.swapAndCollectComposableKeyDelta(bytes)
    assertTrue("a byte-identical re-push registers (it just changes nothing)", second.installed)
    assertTrue(second.structuralKeys.isEmpty())
    assertTrue(second.bodyChangedKeys.isEmpty())
    assertTrue(second.staticInitChangedClasses.isEmpty())
  }

  @Test fun `a shadow-eligible DEX-resident facade is still registered`() {
    val table = ClassTable().apply { setArtClassProbe { _ -> true } }
    val delta = table.swapAndCollectComposableKeyDelta(facadeBytes("com/app/ColorKt"))
    assertTrue("the FACADE carve-out registers — it must NOT read as a refusal", delta.installed)
  }

  // ── what the wire reports ────────────────────────────────────────────────────────────────

  @Test fun `reloadedCount counts only the classes actually registered`() {
    val table = ClassTable().apply { setArtClassProbe { _ -> true } }
    val response = server(table).handleReload(
      request(
        "com/app/ColorKt" to facadeBytes("com/app/ColorKt"),
        "com/app/UiState\$Idle" to
          sealedSubclassBytes("com/app/UiState\$Idle", "com/app/UiState", "seq"),
      ),
    )
    val ok = response as Messages.InterpreterReloadResponse.Ok
    assertEquals(
      "1 registered + 1 refused must report 1, not 2 — the count is what the IDE prints",
      1,
      ok.reloadedCount,
    )
  }

  /**
   * A batch in which nothing registered must not answer with a positive count, which the Gradle
   * task would print as `applied` and the IDE would render as a green reload.
   */
  @Test fun `an all-refused batch reports zero and names the refusals`() {
    val table = ClassTable().apply { setArtClassProbe { _ -> true } }
    val response = server(table).handleReload(
      request(
        "com/app/UiState\$Idle" to
          sealedSubclassBytes("com/app/UiState\$Idle", "com/app/UiState", "seq"),
        "com/app/UiState\$Busy" to
          sealedSubclassBytes("com/app/UiState\$Busy", "com/app/UiState", "pct"),
      ),
    )
    val ok = response as Messages.InterpreterReloadResponse.Ok
    assertEquals("nothing was registered", 0, ok.reloadedCount)
    assertTrue(
      "a zero-register reply must SAY why, or the task prints a bare `applied — reloadedCount=0` " +
        "which the IDE renders green. Got: '${ok.message}'",
      ok.message.contains("could not be swapped"),
    )
    assertTrue(ok.message.contains("com/app/UiState\$Idle"))
    // These tests run on a host JVM, so the reply is the desktop one, and a desktop app is never
    // installed: "restart the app" is the actionable remedy here. The device sentence, "reinstall"
    // included, is pinned by `the device note is byte-identical to the pre-branch expression at
    // every size`.
    assertTrue(
      "the remedy must be actionable ON THE PLATFORM THAT REPLIED. Got: '${ok.message}'",
      ok.message.contains("restart the app"),
    )
    assertTrue(
      "refusals must NOT enter skippedRClasses — that is the Gradle side's hold-the-fingerprint " +
        "channel, and a refusal is deterministic (re-pushing it forever would never apply)",
      ok.skippedRClasses.isEmpty(),
    )
  }

  /** A fully-clean reload keeps the pre-existing wire shape (`message` empty). */
  @Test fun `a clean reload leaves the message empty`() {
    val table = ClassTable()
    val ok = server(table).handleReload(
      request("com/app/ColorKt" to facadeBytes("com/app/ColorKt")),
    ) as Messages.InterpreterReloadResponse.Ok
    assertEquals(1, ok.reloadedCount)
    assertEquals("", ok.message)
    assertTrue(ok.skippedRClasses.isEmpty())
    assertTrue("no refusals ⇒ nothing to report; the common path stays quiet", ok.refusedClasses.isEmpty())
  }

  /**
   * A refusal inside a mixed batch is reported, not hidden behind a clean reload.
   *
   * Edit a @Composable and a `private sealed class` in one file and the sealed subclass is refused
   * (a non-`java/lang/Object` super fails `isInstanceShadowEligibleClass`) while the composable
   * registers. An empty message would render as a clean reload over an edit that half vanished. A
   * refusal means "these pushed bytes had no effect" whether or not something else landed, so the
   * outcome stays SUCCESS and `message` carries the informational `partial` line (bounded to five
   * names plus a count), not `nothing-applied`.
   *
   * `skippedRClasses` deliberately stays empty; see below.
   */
  @Test fun `a partial batch NAMES the classes it refused`() {
    val table = ClassTable().apply { setArtClassProbe { _ -> true } }
    val ok = server(table).handleReload(
      request(
        "com/app/ColorKt" to facadeBytes("com/app/ColorKt"),
        "com/app/UiState\$Idle" to
          sealedSubclassBytes("com/app/UiState\$Idle", "com/app/UiState", "seq"),
      ),
    ) as Messages.InterpreterReloadResponse.Ok
    assertEquals("the composable DID land", 1, ok.reloadedCount)
    assertTrue(
      "a mixed batch must not answer with an empty message — that is the green lie. Got: " +
        "'${ok.message}'",
      ok.message.contains("could not be swapped"),
    )
    assertTrue(ok.message.contains("com/app/UiState\$Idle"))
    assertEquals(
      "…and the structured channel carries the full set",
      listOf("com/app/UiState\$Idle"),
      ok.refusedClasses,
    )
    assertTrue(
      "refusals must NEVER enter skippedRClasses: that channel HOLDS the class's fingerprint so it " +
        "re-delivers, and a refusal is DETERMINISTIC — it would re-push on every build forever " +
        "without ever applying",
      ok.skippedRClasses.isEmpty(),
    )
  }

  /** The refusal list is bounded in `message` but complete in `refusedClasses`. */
  @Test fun `refusedClasses reports every refusal while the message stays bounded`() {
    val table = ClassTable().apply { setArtClassProbe { _ -> true } }
    val names = (1..8).map { "com/app/UiState\$S$it" }
    val ok = server(table).handleReload(
      request(
        *names.map { it to sealedSubclassBytes(it, "com/app/UiState", "f") }.toTypedArray(),
      ),
    ) as Messages.InterpreterReloadResponse.Ok
    assertEquals(names, ok.refusedClasses)
    assertTrue("the human line must summarise, not dump", ok.message.contains("(+3 more)"))
  }

  /** Every reply must name the process that answered (see `RestartIdentityTest`). */
  @Test fun `every Ok carries the answering process identity`() {
    val table = ClassTable()
    val ok = server(table).handleReload(
      request("com/app/ColorKt" to facadeBytes("com/app/ColorKt")),
    ) as Messages.InterpreterReloadResponse.Ok
    assertTrue("a reply with no identity cannot be attributed", !ok.imageId.isNullOrBlank())
  }

  // ------------------------------------------------------------------------------------------
  // The JVM-desktop leg. Same refusal, same reply field, same firing condition, but a different
  // runtime and so a different sentence: the Android text names a DEX the process does not have and
  // a reinstall for an app that was never installed. Whether it is reported at all must not depend
  // on the platform.
  // ------------------------------------------------------------------------------------------

  /** The pure builder, both platforms, one call each: the tightest pin on the branch itself. */
  @Test fun `the refusal note is DEX-and-reinstall on a device and classloader-and-restart on desktop`() {
    val refused = listOf("com/app/UiState\$Idle")
    val android = HotSwanV2Server.refusalNote(refused, hostJvm = false)!!
    assertEquals(
      "the device wording is frozen — a byte of drift here is a behaviour change on every " +
        "Android user's reload",
      "1 class(es) could not be swapped (already resident in the install-time DEX and not " +
        "shadow-eligible) — rebuild + reinstall to apply: com/app/UiState\$Idle",
      android,
    )
    val desktop = HotSwanV2Server.refusalNote(refused, hostJvm = true)!!
    assertEquals(
      "1 class(es) could not be swapped (already loaded by the app's own JVM classloader and not " +
        "shadow-eligible, so an interpreted copy would be a second identity that `is`/`as` would " +
        "reject) — restart the app to apply: com/app/UiState\$Idle",
      desktop,
    )
    for (banned in listOf("DEX", "APK", "reinstall", "adb")) {
      assertFalse(
        "a desktop app has no $banned — advice it cannot act on is worse than silence: $desktop",
        desktop.contains(banned),
      )
    }
    assertTrue("both platforms keep the phrase every consumer greps for", desktop.contains("could not be swapped"))
    assertNull("no refusals ⇒ no note", HotSwanV2Server.refusalNote(emptyList(), hostJvm = true))
    assertNull("…on either platform", HotSwanV2Server.refusalNote(emptyList(), hostJvm = false))
  }

  /**
   * The device path end to end through `handleReload`, the only test that runs it.
   *
   * Every other end-to-end case here takes the live `hostJvm` (`true` on a host JVM), and the
   * pure-builder pins are handed the flag, so neither notices the server failing to forward it; every
   * Android user would then receive desktop prose. This asserts the device sentence arriving on
   * `Ok.message` from a server constructed as a device, so the flag has to survive the whole path
   * from constructor to reply.
   */
  @Test fun `a device server replies with the APK wording, end to end`() {
    val table = ClassTable().apply { setArtClassProbe { _ -> true } }
    val ok = HotSwanV2Server(
      InterpreterDispatcher(table, StubArtBridge()),
      javaClass.classLoader!!,
      basePort = 0,
      portScanRange = 1,
      mainThread = DroppingMainThread,
      hostJvm = false,
    ).handleReload(
      request(
        "com/app/ColorKt" to facadeBytes("com/app/ColorKt"),
        "com/app/UiState\$Idle" to sealedSubclassBytes("com/app/UiState\$Idle", "com/app/UiState", "seq"),
      ),
    ) as Messages.InterpreterReloadResponse.Ok
    assertEquals("the facade DID land — this is the mixed batch, not the all-refused one", 1, ok.reloadedCount)
    assertTrue(
      "a server told it is a device must put the DEVICE remedy on the wire. If this fails while the " +
        "pure-builder pins pass, the server stopped forwarding `hostJvm`. Got: '${ok.message}'",
      ok.message.contains("rebuild + reinstall"),
    )
    assertTrue("…naming the DEX, not a classloader: '${ok.message}'", ok.message.contains("install-time DEX"))
    assertFalse("…and never the desktop remedy: '${ok.message}'", ok.message.contains("restart the app"))
    assertEquals(listOf("com/app/UiState\$Idle"), ok.refusedClasses)
  }

  /**
   * When the note fires must not depend on the platform, only how it reads.
   *
   * `Ok.message` is the only refusal surface the IDE reads on desktop (`refusedClasses` has no
   * consumer in `plugin/`, and the app's own stdout belongs to a process the IDE never attaches to),
   * so a desktop `null` whenever something else in the batch installed would be no report at all.
   */
  @Test fun `both platforms fire on exactly the same condition — presence of a refusal, nothing else`() {
    for (size in intArrayOf(1, 2, 5, 6, 56)) {
      val refused = (1..size).map { "com/app/UiState\$S$it" }
      for (host in booleanArrayOf(false, true)) {
        assertNotNull(
          "size=$size hostJvm=$host: a refusal is 'these pushed bytes had no effect', which is true " +
            "whether or not something else in the batch landed",
          HotSwanV2Server.refusalNote(refused, hostJvm = host),
        )
      }
    }
  }

  /**
   * Pins the Android wording against a frozen copy of the expression.
   *
   * [preBranchAndroidNote] is `HotSwanV2Server.handleReload`'s refusal note as it read before the
   * platform branch, transcribed verbatim. Asserting the device output against it across every shape
   * of the five-name cap fails the moment anyone edits the device wording without deciding to.
   */
  private fun preBranchAndroidNote(refusedClasses: Collection<String>): String =
    "${refusedClasses.size} class(es) could not be swapped (already resident in the " +
      "install-time DEX and not shadow-eligible) — rebuild + reinstall to apply: " +
      refusedClasses.take(5).joinToString() +
      (if (refusedClasses.size > 5) " (+${refusedClasses.size - 5} more)" else "")

  @Test fun `the device note is byte-identical to the pre-branch expression at every size`() {
    for (size in intArrayOf(1, 4, 5, 6, 8, 56)) {
      val refused = (1..size).map { "com/app/UiState\$S$it" }
      assertEquals(
        "size=$size: the Android wording and the five-name cap must stay unchanged",
        preBranchAndroidNote(refused),
        HotSwanV2Server.refusalNote(refused, hostJvm = false),
      )
    }
  }

  /**
   * `appendDeclinedMethods` rides the same reply. Its slot-walk skew is pure ASM analysis, so desktop
   * hits it too; only the noun for "what the running process was built from" is Android's.
   */
  @Test fun `the declined-methods note keeps the device text byte-identical and re-nouns it on desktop`() {
    val declined = mapOf("com/x/AKt.TopicSelection" to ClassTable.DeclineRemedy.COMPILE_MODE_SKEW)
    assertEquals(
      "hotswan: 1 method(s) NOT applied — com/x/AKt.TopicSelection. Their \$changed prologue walks " +
        "the composition's slot table differently from the installed APK's, because this reload " +
        "compiled incrementally and the APK did not. Applying them would desync the slot cursor and " +
        "take the whole composition down, so the APK bodies were kept. Rebuild the module " +
        "non-incrementally (delete <module>/build/kotlin) and save again.",
      HotSwanV2Server.appendDeclinedMethods("", declined, hostJvm = false),
    )
    val desktop = HotSwanV2Server.appendDeclinedMethods("", declined, hostJvm = true)
    assertFalse("no APK is running on a desktop: $desktop", desktop.contains("APK"))
    assertTrue("the remedy is platform-neutral and must survive: $desktop", desktop.contains("build/kotlin"))
    assertTrue("…as must the verdict: $desktop", desktop.contains("NOT applied"))
    assertSame(
      "empty stays byte-identical on BOTH platforms — the no-regression proof for every ordinary push",
      "",
      HotSwanV2Server.appendDeclinedMethods("", emptyMap(), hostJvm = true),
    )
  }

  /**
   * The byte-exact pin above is the COMPILE_MODE_SKEW text, and it must stay attached to that cause
   * only: the same call with the other remedy must not produce the same sentence. Without this half,
   * the remedy could be carried through and then ignored while the byte-exact pin stays green.
   */
  @Test fun `the same method declined for the other cause does NOT get the compile-mode-skew text`() {
    val skew = HotSwanV2Server.appendDeclinedMethods(
      "",
      mapOf("com/x/AKt.TopicSelection" to ClassTable.DeclineRemedy.COMPILE_MODE_SKEW),
      hostJvm = false,
    )
    val shape = HotSwanV2Server.appendDeclinedMethods(
      "",
      mapOf("com/x/AKt.TopicSelection" to ClassTable.DeclineRemedy.SLOT_SHAPE_CHANGE),
      hostJvm = false,
    )
    assertNotEquals("one hardcoded sentence for both causes would give one of them the wrong remedy", skew, shape)
    assertTrue("both still name the method", shape.contains("com/x/AKt.TopicSelection"))
    assertFalse("…and the non-terminating instruction is gone from this one: $shape", shape.contains("build/kotlin"))
  }

  // ── The edited `val` inside a Kotlin `object` ───────────────────────────────────────────────────
  //
  // An edited top-level `val` hot-reloads; the same edit inside `object Neon { val Cyan = … }` reads
  // back stale, because the object's INSTANCE is pinned to ART's singleton (correctly: a second
  // singleton breaks `===`, CompositionLocal and DI) and that singleton's fields came from the
  // pre-edit initializer. iOS replaces the whole framework, so it never shows the gap.
  //
  // Refreshing ART's singleton in place is not built yet; until it is, the user is told, because a
  // green reload over an unchanged screen is the worst failure this project recognises.

  @Test fun `an edited object initializer is reported, and names the remedy`() {
    val note = HotSwanV2Server.pinnedObjectNote(listOf("com/x/details/Neon"))!!
    assertTrue("names the object", note.contains("com/x/details/Neon"))
    assertTrue("says the value did NOT apply", note.contains("pre-edit value"))
    assertTrue("says what DID apply, so the note is not read as a total failure", note.contains("Everything else"))
    assertTrue("gives a remedy that works", note.contains("restart"))
    assertTrue("…and the one that avoids the problem entirely", note.contains("top-level"))
  }

  @Test fun `no edited objects means no note at all`() {
    assertNull("an ordinary reload must carry no extra sentence", HotSwanV2Server.pinnedObjectNote(emptyList()))
  }

  @Test fun `the predicate fires only on a REAL edit of an ART-resident object`() {
    // The stale case, which must be reported.
    assertTrue(
      "an ART-resident object whose initializer changed is pinned and stale",
      HotSwanV2Server.isPinnedObjectWithEditedInitializer(
        hasSelfInstanceField = true,
        staticInitReloaded = true,
        absentFromArt = false,
      ),
    )
    // Unprobed ART-residency counts as resident: an object whose initializer was just edited existed
    // before the edit, and under-reporting here is the very bug this note ends.
    assertTrue(
      "not yet probed ⇒ treated as resident",
      HotSwanV2Server.isPinnedObjectWithEditedInitializer(
        hasSelfInstanceField = true,
        staticInitReloaded = true,
        absentFromArt = null,
      ),
    )
  }

  @Test fun `a ComposableSingletons holder is not reported as pinned`() {
    // A `ComposableSingletons` holder is not pinned: reporting it would fire on edits that are on screen.
    assertTrue(HotSwanV2Server.isComposeLambdaHolder("com/example/app/ComposableSingletons\$AppKt"))
    assertFalse(HotSwanV2Server.isComposeLambdaHolder("com/x/details/Neon"))
    assertFalse(
      "its lambdas are static fields served from the overlay, and existing ones run their swapped bodies",
      HotSwanV2Server.isPinnedObjectWithEditedInitializer(
        hasSelfInstanceField = true,
        staticInitReloaded = true,
        absentFromArt = false,
        composeLambdaHolder = true,
      ),
    )
  }

  @Test fun `the predicate does NOT fire on the three cases that are fine`() {
    // A top-level val: no self INSTANCE, so nothing is pinned and the theme-token contract applies.
    assertFalse(
      "a file facade's static is not pinned",
      HotSwanV2Server.isPinnedObjectWithEditedInitializer(
        hasSelfInstanceField = false,
        staticInitReloaded = true,
        absentFromArt = false,
      ),
    )
    // A first push, not an edit. `staticInitChangedClasses` lumps both together, so warning here
    // would fire on every newly-pushed object and train the user to ignore the note.
    assertFalse(
      "a first-push shadow-register is not an edit",
      HotSwanV2Server.isPinnedObjectWithEditedInitializer(
        hasSelfInstanceField = true,
        staticInitReloaded = false,
        absentFromArt = false,
      ),
    )
    // A brand-new object has no ART singleton to be pinned to; it serves its fresh overlay instance.
    assertFalse(
      "a DEX-absent object reloads fine",
      HotSwanV2Server.isPinnedObjectWithEditedInitializer(
        hasSelfInstanceField = true,
        staticInitReloaded = true,
        absentFromArt = true,
      ),
    )
  }

  // ── A re-nesting edit applies; the note covers only the held-back case ─────────────────────────
  //
  // Declining the method leaves the file half-updated, declining the whole file leaves it stale,
  // and disposing every root composition loses the navigation back stack, so what ships replaces
  // only the re-nested groups. The note is an honest refusal where the runtime cannot replace a
  // group at all; an applied re-shape's cost is reported by the device verdict instead.

  @Test fun `applied - no note rides the partial channel`() {
    // `Ok.message` is printed as `hotReload: partial` and painted amber, so an applied edit must not
    // ride it. The cost of an applied re-shape is in the device verdict ("the app rebuilt the
    // groups …"), which changes no outcome.
    assertNull(HotSwanV2Server.restructuredFileNote(listOf("ForYouScreen.kt"), applied = true))
  }

  /**
   * A class regenerated from an inline lambda (such as `ForYouScreenKt$TopicSelection$lambda$0$1$0$$inlined$items$default$4`)
   * carries the inline function's `SourceFile` (`LazyGridDsl.kt`); the note must name the call site's file instead.
   */
  @Test fun `a class regenerated from an inline lambda is named by its call site's file`() {
    val owner = "com/example/app/feature/foryou/ForYouScreenKt\$TopicSelection\$lambda\$0\$1\$0\$\$inlined\$items\$default\$4"
    val outer = "com/example/app/feature/foryou/ForYouScreenKt"
    assertEquals("ForYouScreen.kt", HotSwanV2Server.shownSourceFile(owner, "LazyGridDsl.kt") { if (it == outer) "ForYouScreen.kt" else null })
    assertEquals("the outer class is not in this push: its own file is all there is", "LazyGridDsl.kt", HotSwanV2Server.shownSourceFile(owner, "LazyGridDsl.kt") { null })
    assertEquals("an ordinary class keeps its own file", "Screen.kt", HotSwanV2Server.shownSourceFile("a/ScreenKt\$lambda\$1", "Screen.kt") { "Other.kt" })
  }

  @Test fun `held back - the note says so plainly, and says what still works`() {
    val note = HotSwanV2Server.restructuredFileNote(listOf("A.kt"), applied = false)!!
    assertTrue("must not claim an edit the user cannot see", note.contains("NOT applied"))
    assertTrue("says the rest of the push landed", note.contains("every other file"))
    assertTrue("gives the one remedy that works", note.contains("Restart the app"))
  }

  @Test fun `an ordinary reload carries no such note, either way`() {
    assertNull(HotSwanV2Server.restructuredFileNote(emptyList(), applied = true))
    assertNull(HotSwanV2Server.restructuredFileNote(emptyList(), applied = false))
  }

  @Test fun `several files are named, sorted, so the line is stable`() {
    val note = HotSwanV2Server.restructuredFileNote(listOf("B.kt", "A.kt"), applied = false)!!
    assertTrue("sorted for a deterministic line", note.indexOf("A.kt") < note.indexOf("B.kt"))
  }
}
