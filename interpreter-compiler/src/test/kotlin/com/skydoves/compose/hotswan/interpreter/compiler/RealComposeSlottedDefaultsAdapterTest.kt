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
package com.skydoves.compose.hotswan.interpreter.compiler

import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.tree.AbstractInsnNode
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.FieldInsnNode
import org.jetbrains.org.objectweb.asm.tree.FrameNode
import org.jetbrains.org.objectweb.asm.tree.IincInsnNode
import org.jetbrains.org.objectweb.asm.tree.InsnNode
import org.jetbrains.org.objectweb.asm.tree.IntInsnNode
import org.jetbrains.org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.jetbrains.org.objectweb.asm.tree.JumpInsnNode
import org.jetbrains.org.objectweb.asm.tree.LabelNode
import org.jetbrains.org.objectweb.asm.tree.LdcInsnNode
import org.jetbrains.org.objectweb.asm.tree.LineNumberNode
import org.jetbrains.org.objectweb.asm.tree.LookupSwitchInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.jetbrains.org.objectweb.asm.tree.MultiANewArrayInsnNode
import org.jetbrains.org.objectweb.asm.tree.TableSwitchInsnNode
import org.jetbrains.org.objectweb.asm.tree.TypeInsnNode
import org.jetbrains.org.objectweb.asm.tree.VarInsnNode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Slotted-defaults composables under the real Compose lowering ([RealComposeK2Compiler]).
 *
 * A `@Composable`-valued defaulted param (`vm: VM = viewModel()`, the common DI idiom) makes Compose wrap all
 * default-inits in a slotted `startDefaults()...endDefaults()` group at the top of the `shouldExecute` execute
 * branch. `ReloadableAdapterInjector` adapts the leading-run shape by keeping the prefix through
 * `endDefaults()` byte-intact and splicing the shell strictly after it
 * (`ReloadableAdapterInjector.SLOTTED_DEFAULTS_ADMISSION_ENABLED`); with the admission forced off, every
 * slotted shape declines and stays native.
 *
 * The gates here, all on the JVM:
 *  - forced-off decline: whole-method byte-identity with the hotswan-free lowering, under the honest
 *    `COMPOSABLE_DEFAULT_GROUP` reason code, in both lowering modes;
 *  - shell parity (source-order args, `recordComposition` keyed like `blockFor`);
 *  - key parity: the baked `blockFor` const equals `hashCode()` of the hand-written source contract;
 *  - real-composition consult: a real Compose composition re-enters the shell and renders the installed block
 *    off nothing but the per-key generation bump.
 *
 * Whether `genFor(key).value++` invalidates the scope that read it is also a Kotlin/Native runtime question,
 * which a JVM test cannot answer; the consult gate is the JVM half of that contract.
 *
 * All four real-lowering shapes are covered: skippable trailing-defaulted, unstable-param defaulted, mixed
 * static+slotted (the static init moves inside the group), and leading-defaulted.
 */
class RealComposeSlottedDefaultsAdapterTest {

  @get:Rule val tmp = TemporaryFolder()

  /**
   * The decline arm is still shipped behaviour for every slotted shape that does not isolate as the leading run,
   * so the tests that pin its byte-identity and reason-code contracts drive it explicitly through the test-only
   * override rather than relying on the shipped constant (which is on). Cleared after every test so the override
   * never leaks into a case that means to read the constant.
   */
  @After fun clearAdmissionOverride() {
    System.clearProperty(SLOTTED_ADMISSION_PROPERTY)
  }

  private fun forceSlottedAdmission(enabled: Boolean) {
    System.setProperty(SLOTTED_ADMISSION_PROPERTY, if (enabled) "true" else "false")
  }

  private val fileName = "Screen.kt"

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.remember

    class Holder(val tag: String)
    class MutableHolder(var tag: String)

    @Composable fun rememberHolder(): Holder = remember { Holder("d") }
    @Composable fun rememberMutableHolder(): MutableHolder = remember { MutableHolder("d") }

    object Sink { @JvmField var last: String = "" }

    @Composable fun Btn(onClick: () -> Unit) { }

    @Composable fun SlottedScreen(text: String, vm: Holder = rememberHolder()) {
      Btn(onClick = { Sink.last = "S" + vm.tag })
    }

    @Composable fun UnstableSlotted(vm: MutableHolder = rememberMutableHolder()) {
      Sink.last = "U" + vm.tag
    }

    @Composable fun MixedDefaults(count: Int = 7, vm: Holder = rememberHolder()) {
      Sink.last = "M" + count + vm.tag
    }

    @Composable fun LeadingSlotted(vm: Holder = rememberHolder(), text: String) {
      Sink.last = "L" + text + vm.tag
    }
  """

  /** name to the INVOKESTATIC/PUTSTATIC that identifies its user body (must leave the adapted method). */
  private val subjects = mapOf(
    "SlottedScreen" to "Btn",
    "UnstableSlotted" to "demo/Sink.last",
    "MixedDefaults" to "demo/Sink.last",
    "LeadingSlotted" to "demo/Sink.last",
  )

  @Test fun `with the admission forced off slotted-defaults composables decline and stay byte-identical`() {
    assertSlottedDecline(tag = "plain", composeOptions = emptyList())
  }

  /**
   * The same contract under the source-information-enabled lowering, the shape real Android/KMP debug builds
   * emit: the group open becomes a wrapper `BLOCK { startDefaults(); sourceInformation(...) }`. Pinned in both
   * modes so the decline cannot silently become mode-dependent.
   */
  @Test fun `the forced-off slotted decline holds under the source-information lowering`() {
    assertSlottedDecline(tag = "srcinfo", composeOptions = listOf("sourceInformation=true"))
  }

  private fun assertSlottedDecline(tag: String, composeOptions: List<String>) {
    forceSlottedAdmission(false)
    val adapted = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("slotted-on-$tag"),
      moduleName = "slottedon$tag",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (fileName to fixture),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
      composePluginOptions = composeOptions,
    )
    assertTrue("adapted compile must succeed: ${adapted.errors}", adapted.exitOk)
    // The control: the same source through the same pipeline with every hotswan pass off, i.e. the pure Compose
    // lowering this decline promises to preserve.
    val plain = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("slotted-off-$tag"),
      moduleName = "slottedoff$tag",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (fileName to fixture),
      hotswanPluginOptions = emptyList(),
      jvmTarget = "11",
      composePluginOptions = composeOptions,
    )
    assertTrue("control compile must succeed: ${plain.errors}", plain.exitOk)

    // ── (0) Decline: every slotted shape bails, under the honest, routable reason code. ──────────────────
    val exclusions = File(adapted.moduleBuildDir, AdapterSubjectsManifestWriter.EXCLUSIONS_RELATIVE_PATH)
      .takeIf { it.exists() }?.readText() ?: ""
    val reasons = exclusionReasonsIn(exclusions)
    for (s in subjects.keys) {
      assertFalse(
        "`demo.$s` (a slotted-defaults composable) must NOT be adapted while the admission is gated off — " +
          "on Kotlin/Native the shell installs its op-stream and never renders it; log was:\n" +
          adapted.pluginLog.joinToString("\n"),
        adapted.pluginLog.any { "generated reloadable adapter for `demo.$s`" in it },
      )
      assertEquals(
        "`demo.$s` must be recorded in the exclusion census under the routable reason code, so the iOS " +
          "pre-gate sends it to the full warm-restart path (a decline the sidecar does not name is a silent " +
          "one):\n$exclusions",
        "COMPOSABLE_DEFAULT_GROUP",
        reasons["demo.$s"],
      )
    }

    val aClass = requireNotNull(adapted.bytesOf("demo/ScreenKt")) { "no demo/ScreenKt in adapted output" }
    val bClass = requireNotNull(plain.bytesOf("demo/ScreenKt")) { "no demo/ScreenKt in control output" }

    for ((subject, bodyMarker) in subjects) {
      val a = composableMethodOf(aClass, subject)
      val b = composableMethodOf(bClass, subject)

      // ── (1) Whole-method byte-identity: "left native" in its strongest form. With the decline there is
      //     nothing to replace, so the entire instruction stream must equal the hotswan-free lowering of the
      //     same source.
      val aAll = renderedMethod(a)
      val bAll = renderedMethod(b)
      // Anti-vacuity: the compared method really is a slotted-defaults lowering.
      assertTrue("`$subject` must contain startDefaults:\n$aAll", aAll.any { "startDefaults" in it })
      assertTrue(
        "`$subject` must contain the slotted default-provider call:\n$aAll",
        aAll.any { "rememberHolder" in it || "rememberMutableHolder" in it },
      )
      if (composeOptions.isNotEmpty()) {
        assertTrue(
          "`$subject` ($tag) must contain the sourceInformation marker the wrapper carries:\n$aAll",
          aAll.any { "sourceInformation" in it },
        )
      }
      assertEquals(
        "`$subject`: with the slotted admission gated off, the hotswan-compiled method must be IDENTICAL " +
          "to the hotswan-free Compose lowering (label-normalized) — not one instruction added, moved or " +
          "dropped.",
        bAll.joinToString("\n"),
        aAll.joinToString("\n"),
      )

      // ── (2) No shell, and the user body stays. A leftover shell would be the silent-stale shape; a missing
      //     body would mean the extraction ran and the decline only hid it.
      val calls = hotswanRelevantCalls(a)
      assertTrue(
        "`$subject` must carry NO adapter shell (no blockFor / recordComposition / ComposableLambda.invoke); " +
          "calls = $calls",
        calls.none { it.name == "blockFor" || it.name == "recordComposition" } &&
          calls.none { it.name == "invoke" && it.owner == COMPOSABLE_LAMBDA },
      )
      assertTrue("`$subject` must keep its native defaults group", calls.any { it.name == "endDefaults" })
      assertTrue(
        "`$subject`'s user body (marker `$bodyMarker`) must REMAIN in the native method",
        methodReferences(a, bodyMarker),
      )
      assertTrue(
        "control sanity: the hotswan-free `$subject` DOES reference `$bodyMarker`",
        methodReferences(b, bodyMarker),
      )
    }
  }

  @Test fun `a capture of a slotted-defaulted param signs its op-19 id as the producer does and rebinds`() {
    forceSlottedAdmission(false)
    val workDir = tmp.newFolder("slotted-op19")
    val r = RealComposeK2Compiler.compile(
      workDir = workDir,
      moduleName = "slottedop19",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (fileName to fixture),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    // Anti-vacuity for the decline: `SlottedScreen` really is left native, so the id below is signed off the
    // native lowering's capture, not off an adapter shell's erased slot.
    val slottedCalls = hotswanRelevantCalls(
      composableMethodOf(requireNotNull(r.bytesOf("demo/ScreenKt")), "SlottedScreen"),
    )
    assertTrue(
      "SlottedScreen must be left native (no shell) for this parity to be measuring the native capture; " +
        "calls = $slottedCalls",
      slottedCalls.none { it.name == "blockFor" },
    )

    val srcFile = File(File(workDir, "src"), fileName)
    val src = srcFile.readText()
    val loader = RealComposeK2Compiler.classLoaderFor(r)
    val lambdas = RealComposeK2Compiler.runRegistrarAndCollectLambdas(r, loader)

    val span = """{ Sink.last = "S" + vm.tag }"""
    val producerId = MakeLambdaFingerprintOracle.fingerprintOfSpan(srcFile.absolutePath, src, span, "vm:demo.Holder")
    val erasedId = MakeLambdaFingerprintOracle.fingerprintOfSpan(srcFile.absolutePath, src, span, "a2:kotlin.Any")
    assertNotNull(
      "the capture of a SLOTTED-defaulted param must sign as the source param `vm:demo.Holder` (the " +
        "pre-Compose producer's id). Wanted $producerId; registered = ${lambdas.keys}",
      lambdas[producerId],
    )
    assertNull(
      "nothing may register under an adapter shell's erased slot `a2:kotlin.Any` ($erasedId) — a dead id " +
        "no op-stream addresses (and with the slotted admission off there is no shell at all)",
      lambdas[erasedId],
    )

    // The factory must rebind the resolved defaulted value handed in at call time (the value the kept defaults
    // group produced), not a stale or wrapper value.
    val sink = loader.loadClass("demo.Sink")
    val lastField = sink.getField("last").apply { isAccessible = true }
    lastField.set(null, "")
    val holder = loader.loadClass("demo.Holder").getConstructor(String::class.java).newInstance("q")
    val produced = lambdas.getValue(producerId).invoke(arrayOf<Any?>(holder))
    assertTrue(
      "the registered factory must hand back the user's `() -> Unit`; got " +
        (produced?.javaClass?.name ?: "null"),
      produced is Function0<*>,
    )
    (produced as Function0<*>).invoke()
    assertEquals(
      "invoking the produced lambda must run the user's body against the resolved capture",
      "Sq",
      lastField.get(null),
    )
  }

  /**
   * Gate 4: every defaults-group shape declines under one reason code when the admission is off, including the
   * ones the shape probe accepts. Three hand-lowered fixtures ([AdapterComposerHolderContractTest]'s technique,
   * because the real plugin cannot emit a misplaced group): `Misplaced` (a defaults group that does not open its
   * execute branch, refused by [slottedDefaultsRegionOf] itself), `HandAdmitted` (the leading-run shape,
   * declared-local Kotlin/Native-style `$composer` holder) and `HandShadowAdmitted` (the KN shadow-local shape).
   * The last two are the shapes the admission adapts; with it off they must land in the same
   * `COMPOSABLE_DEFAULT_GROUP` bucket, so the exclusions sidecar reports one honest cause rather than splitting
   * the population by an internal switch.
   */
  @Test fun `every defaults-group shape declines under the one honest reason code`() {
    forceSlottedAdmission(false)
    val cmp = "`\$composer`"
    val r = K2PluginCompiler.compile(
      workDir = tmp.newFolder("slotted-residual"),
      moduleName = "slottedresidual",
      sources = handLoweredRuntime + (
        "Shapes.kt" to """
          package demo
          import androidx.compose.runtime.Composable
          import androidx.compose.runtime.Composer

          @Composable fun Misplaced(p: Int, $cmp: Composer, `${'$'}changed`: Int, `${'$'}default`: Int) {
            var $cmp: Composer = $cmp
            $cmp = $cmp.startRestartGroup(1)
            if (p > 0) {
              println("lead")
              $cmp.startDefaults()
              if ((`${'$'}default` and 1) != 0) { println("init") }
              $cmp.endDefaults()
              println(p)
            } else {
              $cmp.skipToGroupEnd()
            }
            $cmp.endRestartGroup()
          }

          @Composable fun HandAdmitted(p: Int, $cmp: Composer, `${'$'}changed`: Int, `${'$'}default`: Int) {
            var $cmp: Composer = $cmp
            $cmp = $cmp.startRestartGroup(2)
            if (p > 0) {
              $cmp.startDefaults()
              if ((`${'$'}default` and 1) != 0) { println("init") }
              $cmp.endDefaults()
              println(p)
            } else {
              $cmp.skipToGroupEnd()
            }
            $cmp.endRestartGroup()
          }

          @Composable fun HandShadowAdmitted(p: Int, $cmp: Composer, `${'$'}changed`: Int, `${'$'}default`: Int) {
            var p: Int = p
            var $cmp: Composer = $cmp
            $cmp = $cmp.startRestartGroup(3)
            if (p > 0) {
              $cmp.startDefaults()
              if ((`${'$'}default` and 1) != 0) { p = 7 }
              $cmp.endDefaults()
              println(p)
            } else {
              $cmp.skipToGroupEnd()
            }
            $cmp.endRestartGroup()
          }
        """
        ),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${r.messages}", r.exitOk)

    val json = File(r.moduleBuildDir, AdapterSubjectsManifestWriter.EXCLUSIONS_RELATIVE_PATH)
      .also { assertTrue("exclusion sidecar must exist at $it", it.exists()) }
      .readText()
    val reasons = exclusionReasonsIn(json)
    assertEquals(
      "a defaults group that does not OPEN its execute branch is not the supported shape and must keep the " +
        "honest COMPOSABLE_DEFAULT_GROUP decline (splicing blind could double-execute user statements); " +
        "sidecar:\n$json",
      "COMPOSABLE_DEFAULT_GROUP",
      reasons["demo.Misplaced"],
    )
    // The shapes the admission adapts (the leading-run one and the Kotlin/Native shadow-local one) must, with it
    // off, land in the same bucket as `Misplaced`.
    for (shape in listOf("HandAdmitted", "HandShadowAdmitted")) {
      assertEquals(
        "`demo.$shape` is a shape the slotted admission accepts; with the admission gated off it " +
          "must decline under the same honest COMPOSABLE_DEFAULT_GROUP code (one cause, not a population " +
          "split by an internal switch); sidecar:\n$json",
        "COMPOSABLE_DEFAULT_GROUP",
        reasons["demo.$shape"],
      )
    }
    // ...and carry no shell at all, on either holder shape.
    val bytes = File(r.classesDir, "demo/ShapesKt.class").readBytes()
    for (shape in listOf("Misplaced", "HandAdmitted", "HandShadowAdmitted")) {
      val calls = hotswanRelevantCalls(composableMethodOf(bytes, shape))
      assertTrue(
        "`demo.$shape` must keep its native defaults group and gain NO blockFor; calls = $calls",
        calls.any { it.name == "endDefaults" } && calls.none { it.name == "blockFor" },
      )
    }
  }

  // ───────────────────── gate 5: the shell must actually be consultable after an install ─────────────────────

  /**
   * The reload-semantics fixture: two arity-1 probes (one slotted-defaults, one plain) plus a headless real-Compose
   * harness that composes them and drives one deterministic recomposition pass.
   *
   * The harness lives in the fixture (not the test) because only the fixture compiles against the real
   * `androidx.compose.runtime`; the test drives it reflectively through the child class loader, which also gives
   * every run its own `Snapshot`/`HotSwanBlocks` statics.
   */
  private val reloadFixture = """
    package demo

    import androidx.compose.runtime.AbstractApplier
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    import androidx.compose.runtime.Composition
    import androidx.compose.runtime.ControlledComposition
    import androidx.compose.runtime.Recomposer
    import androidx.compose.runtime.snapshots.ObserverHandle
    import androidx.compose.runtime.snapshots.Snapshot
    import com.skydoves.compose.hotswan.reload.HotSwanBlocks
    import kotlin.coroutines.EmptyCoroutineContext

    // SLOTTED: the `@Composable`-valued default opens a startDefaults() group (the slotted-defaults admission).
    @Composable fun SlottedProbe(vm: Holder = rememberHolder()) { Sink.last = "baseline-" + vm.tag }

    // CONTROL: no defaults at all — the plain non-slotted splice (skip-WHEN removed).
    @Composable fun PlainProbe(text: String) { Sink.last = "baseline-" + text }

    private class UnitApplier : AbstractApplier<Unit>(Unit) {
      override fun insertBottomUp(index: Int, instance: Unit) {}
      override fun insertTopDown(index: Int, instance: Unit) {}
      override fun move(from: Int, to: Int, count: Int) {}
      override fun remove(index: Int, count: Int) {}
      override fun onClear() {}
    }

    object ReloadHarness {
      private var composition: ControlledComposition? = null
      private var handle: ObserverHandle? = null
      // Apply notifications are DEFERRED into this set rather than forwarded straight to
      // `recordModificationsOf`: `applyChanges` itself can trigger a notification, and recording a
      // modification while it runs is an "unsupported concurrent use" runtime error.
      private val pending = LinkedHashSet<Any>()

      fun startSlotted() { start { SlottedProbe() } }

      fun startPlain() { start { PlainProbe("p") } }

      private fun start(content: @Composable () -> Unit) {
        val c = Composition(UnitApplier(), Recomposer(EmptyCoroutineContext)) as ControlledComposition
        composition = c
        handle = Snapshot.registerApplyObserver { changed, _ -> pending.addAll(changed) }
        c.setContent(content)
      }

      // Publish an interpreted block for [key] exactly as an accepted socket install does (CAS into the
      // block map + per-key generation bump), then let the composition settle. NOTHING else changes: the
      // subject's own parameters are untouched, which is the whole point — a reload must not need a
      // parameter change to be seen.
      fun installAndPump(key: Int, tag: String) {
        val block: (Any?, Composer, Int) -> Any? = { _, _, _ -> Sink.last = tag; Unit }
        HotSwanBlocks.installBlock(key, block)
        // A couple of settle passes: the first delivers the generation bump, later ones drain anything the
        // recomposition itself wrote (SideEffect-style follow-ups). Bounded, so a livelock still fails fast.
        repeat(3) { pump() }
      }

      private fun pump() {
        Snapshot.sendApplyNotifications()
        val c = composition ?: return
        if (pending.isNotEmpty()) {
          val changed = LinkedHashSet(pending)
          pending.clear()
          c.recordModificationsOf(changed)
        }
        // `recompose()` returning false means it already drained the pending modifications itself; calling
        // `applyChanges` then is the unsupported-concurrent-use error, not a no-op.
        if (c.recompose()) c.applyChanges()
      }

      // How many times the shell's `recordComposition` ran — 1 after the initial composition, 2 once an
      // install has RE-ENTERED it. Distinguishes "the shell never re-ran" from "it re-ran but didn't swap".
      fun shellRuns(): Int = HotSwanBlocks.recorded.size

      fun dispose() {
        handle?.dispose()
        handle = null
        composition?.dispose()
        composition = null
      }
    }
  """

  /**
   * The silent-stale gate. A shell that is byte-perfectly spliced is worthless if the composable can never be
   * re-entered after an install: `blockFor` is only consulted while the shell code runs, so a subject that skips
   * renders its compiled baseline forever while the build reports a green instant reload.
   *
   * The assertion is end-to-end and parameter-free: compose for real, install a block under the subject's funKey,
   * pump one recomposition, and the installed block must be what renders. No parameter is changed and no extra
   * invalidation is injected: the per-key generation bump `HotSwanBlocks.install` performs is the only signal,
   * because on the iOS leg it is the only one that exists.
   */
  @Test fun `an installed block RUNS for both the non-slotted shell and the slotted keep-in-place splice`() {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("slotted-reload"),
      moduleName = "slottedreload",
      sources = RealComposeK2Compiler.hotswanRuntimeStub +
        (fileName to fixture) + ("Reload.kt" to reloadFixture),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
      composePluginOptions = listOf("sourceInformation=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    assertTrue(
      "`demo.PlainProbe` must be adapted or this gate is vacuous; log:\n${r.pluginLog.joinToString("\n")}",
      r.pluginLog.any { "generated reloadable adapter for `demo.PlainProbe`" in it },
    )
    val reloadClass = requireNotNull(r.bytesOf("demo/ReloadKt")) { "no demo/ReloadKt in output" }
    val plainCalls = hotswanRelevantCalls(composableMethodOf(reloadClass, "PlainProbe"))
    assertFalse(
      "control sanity: the non-slotted splice REMOVES the skip header; calls = $plainCalls",
      plainCalls.any { it.name == "shouldExecute" },
    )

    // Control: the non-slotted shell, driven end to end: install, one pump, and the installed block is what renders,
    // with no parameter change and no nudge beyond the per-key generation bump.
    val plain = reloadRun(r, "startPlain", funKeyOf("demo.PlainProbe(kotlin.String)"), "RELOADED-plain")
    assertEquals("control: the un-reloaded PlainProbe must render its baseline", "baseline-p", plain.beforeInstall)
    assertEquals(
      "a NON-slotted adapted composable must render the INSTALLED block after one pump " +
        "(shell runs: ${plain.shellRuns})",
      "RELOADED-plain",
      plain.afterInstall,
    )

    // Subject: the slotted keep-in-place splice, driven the same way. It must consult the installed block, as the
    // real slotted composables do on Kotlin/Native.
    val slottedCalls = hotswanRelevantCalls(composableMethodOf(reloadClass, "SlottedProbe"))
    assertTrue(
      "SlottedProbe must really be a slotted-defaults lowering (anti-vacuity); calls = $slottedCalls",
      slottedCalls.any { it.name == "startDefaults" },
    )
    assertTrue(
      "`demo.SlottedProbe` must carry the spliced shell (`blockFor`); calls = $slottedCalls",
      slottedCalls.any { it.name == "blockFor" },
    )
    // The splice must sit strictly after `endDefaults()`: keep-in-place leaves the native defaults prefix
    // untouched, so a shell call that drifted in front of the group would re-key the slots it exists to preserve.
    val names = slottedCalls.map { it.name }
    assertTrue(
      "the shell must be spliced strictly AFTER `endDefaults()`; calls = $slottedCalls",
      names.indexOf("endDefaults") >= 0 && names.indexOf("blockFor") > names.indexOf("endDefaults"),
    )
    val slotted = reloadRun(r, "startSlotted", funKeyOf("demo.SlottedProbe(demo.Holder)"), "RELOADED-slotted")
    assertEquals("the un-reloaded SlottedProbe must render its compiled body", "baseline-d", slotted.beforeInstall)
    assertEquals(
      "an adapted SLOTTED composable must render the INSTALLED block after one pump, off nothing but the " +
        "per-key generation bump (shell runs: ${slotted.shellRuns})",
      "RELOADED-slotted",
      slotted.afterInstall,
    )
    assertTrue(
      "the slotted shell must actually have run, or the assertion above is vacuous",
      slotted.shellRuns > 0,
    )
  }

  /**
   * Key parity: the shell must consult the key the producer emits. The producer computes the funKey from the source
   * contract (`"<fq>(<source param type fqns>)".hashCode()`, `OpStreamProducer.stableKey`) before Compose lowering;
   * the injector runs after it, where a defaulted composable's signature also carries
   * `$default`/`$changed`/`$composer`. Deriving the key from the lowered signature would bake a const nobody ever
   * installs into: an accepted install that is never consulted, indistinguishable at the byte level from a correct
   * one. So on every shape that gets a shell, the int const baked in front of `blockFor` must equal `hashCode()` of
   * the hand-written source contract string, and the same string is what the adapter-subjects sidecar publishes for
   * the iOS pre-gate to intersect with the producer's covered set.
   */
  @Test fun `the shell bakes the SOURCE-signature funKey the producer emits`() {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("slotted-key"),
      moduleName = "slottedkey",
      sources = RealComposeK2Compiler.hotswanRuntimeStub +
        (fileName to fixture) + ("Reload.kt" to reloadFixture),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
      composePluginOptions = listOf("sourceInformation=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    // Source contracts, written by hand from the fixture's declarations and deliberately not derived through any
    // production helper, so the test cannot agree with a wrong key just because both sides share a bug.
    val contracts = mapOf(
      ("demo/ScreenKt" to "Btn") to "demo.Btn(kotlin.Function0)",
      ("demo/ReloadKt" to "PlainProbe") to "demo.PlainProbe(kotlin.String)",
    )
    val subjects = File(r.moduleBuildDir, AdapterSubjectsManifestWriter.RELATIVE_PATH)
      .takeIf { it.exists() }?.readText().orEmpty()
    for ((where, contract) in contracts) {
      val (owner, fn) = where
      val cls = requireNotNull(r.bytesOf(owner)) { "no $owner" }
      val calls = hotswanRelevantCalls(composableMethodOf(cls, fn))
      val blockForKey = calls.first { it.name == "blockFor" }.precedingIntConst
      assertEquals(
        "`demo.$fn`'s `blockFor` must consult the funKey the producer derives from the SOURCE signature " +
          "`$contract`. A mismatch means the shell reads a registry slot no install ever writes — an " +
          "accepted install that renders the baseline forever (silent stale).",
        contract.hashCode(),
        blockForKey,
      )
      assertTrue(
        "the adapter-subjects sidecar must publish the SAME contract string `$contract` (the iOS pre-gate " +
          "intersects it with the producer's covered set by string); got:\n$subjects",
        "\"$contract\"" in subjects,
      )
    }
  }

  /** Outcome of one headless compose, install, recompose cycle in a fresh child class loader. */
  private data class ReloadRun(val beforeInstall: String, val afterInstall: String, val shellRuns: Int)

  private fun reloadRun(
    r: RealComposeK2Compiler.Result,
    starter: String,
    funKey: Int,
    tag: String,
  ): ReloadRun {
    val loader = RealComposeK2Compiler.classLoaderFor(r)
    val harnessClass = loader.loadClass("demo.ReloadHarness")
    val harness = harnessClass.getField("INSTANCE").get(null)
    val sinkClass = loader.loadClass("demo.Sink")
    fun sink(): String = sinkClass.getField("last").get(null) as String
    try {
      harnessClass.getMethod(starter).invoke(harness)
      val before = sink()
      harnessClass
        .getMethod("installAndPump", Int::class.javaPrimitiveType, String::class.java)
        .invoke(harness, funKey, tag)
      val runs = harnessClass.getMethod("shellRuns").invoke(harness) as Int
      return ReloadRun(before, sink(), runs)
    } finally {
      runCatching { harnessClass.getMethod("dispose").invoke(harness) }
    }
  }

  /** `"<fq>(<source param type fqns>)".hashCode()`: the producer's `stableKey` formula, spelled out. */
  private fun funKeyOf(sourceContract: String): Int = sourceContract.hashCode()

  // ────────────────────────────────────────── Helpers ──────────────────────────────────────────

  /** The hand-lowered runtime for gate 4: [AdapterComposerHolderContractTest]'s stub set + the defaults API. */
  private val handLoweredRuntime = mapOf(
    "Composer.kt" to """
      package androidx.compose.runtime
      interface Composer {
        fun startRestartGroup(key: Int): Composer
        fun endRestartGroup(): ScopeUpdateScope?
        fun skipToGroupEnd()
        fun startDefaults()
        fun endDefaults()
      }
      interface ScopeUpdateScope
      annotation class Composable
      abstract class CompositionLocal<T>
      class ProvidableCompositionLocal<T> : CompositionLocal<T>()
    """,
    "Markers.kt" to """
      package com.skydoves.compose.hotswan.reload
      annotation class Reloadable
      annotation class ComposableThunk
      annotation class HotSwanExitRegistrarFn
    """,
    "Registry.kt" to """
      package com.skydoves.compose.hotswan.reload
      import androidx.compose.runtime.Composer
      import androidx.compose.runtime.CompositionLocal
      object HotSwanExitRegistry {
        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Unit) {}
        fun registerContent(id: Int, invoker: (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit) {}
      }
      object HotSwanCompositionLocalRegistry { fun register(id: Int, local: CompositionLocal<*>) {} }
      object HotSwanGetterRegistry { fun register(id: Int, getter: (Any?) -> Any?) {} }
    """,
    "HotSwanBlocks.kt" to """
      package com.skydoves.compose.hotswan.reload
      object HotSwanBlocks {
        fun blockFor(key: Int, baseline: Any): Any = baseline
      }
    """,
    "ComposableLambda.kt" to """
      package androidx.compose.runtime.internal
      import androidx.compose.runtime.Composer
      class ComposableLambda(val key: Int) {
        fun invoke(c: Composer, changed: Int): Any? = null
        fun invoke(p1: Any?, c: Composer, changed: Int): Any? = null
      }
      fun composableLambda(composer: Composer, key: Int, tracked: Boolean, block: Any): ComposableLambda =
        ComposableLambda(key)
    """,
  )

  private companion object {
    /** [ReloadableAdapterInjector]'s test-only slotted-admission override (see its KDoc). */
    const val SLOTTED_ADMISSION_PROPERTY = "hotswan.test.slottedDefaultsAdmission"

    const val COMPOSABLE_LAMBDA = "androidx/compose/runtime/internal/ComposableLambda"
  }

  /** `fqName` to `reason` for every record in an `op-stream-adapter-exclusions.json` payload. */
  private fun exclusionReasonsIn(json: String): Map<String, String> =
    Regex("\"fqName\": \"([^\"]+)\",\\s*\\n\\s*\"reason\": \"([^\"]+)\"")
      .findAll(json).associate { it.groupValues[1] to it.groupValues[2] }

  /** The one non-synthetic Compose-lowered method named [name] (its descriptor carries a `Composer`). */
  private fun composableMethodOf(classBytes: ByteArray, name: String): MethodNode {
    val node = ClassNode()
    ClassReader(classBytes).accept(node, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    return node.methods.single { it.name == name && "Landroidx/compose/runtime/Composer;" in it.desc }
  }

  /**
   * The method's whole instruction stream, one instruction per line, with labels alpha-renamed in order of first
   * appearance (the only sound equality when absolute label numbering differs between two compiles). Debug info
   * (line numbers / frames / local tables) is skipped at read time ([composableMethodOf]), so the compared text is
   * exactly the executable instructions.
   */
  private fun renderedMethod(m: MethodNode): List<String> {
    val labels = HashMap<LabelNode, String>()
    fun labelId(l: LabelNode): String = labels.getOrPut(l) { "L${labels.size}" }
    return m.instructions.mapNotNull { renderInsn(it, ::labelId) }
  }

  /** One-line rendering of [insn]; null for non-instructions. Fails loudly on an unmodeled label-carrier. */
  private fun renderInsn(insn: AbstractInsnNode, labelId: (LabelNode) -> String): String? = when (insn) {
    is LabelNode -> "label ${labelId(insn)}"
    is LineNumberNode, is FrameNode -> null
    is JumpInsnNode -> "jump ${insn.opcode} ${labelId(insn.label)}"
    is MethodInsnNode -> "call ${insn.opcode} ${insn.owner}.${insn.name}${insn.desc}"
    is InvokeDynamicInsnNode -> "indy ${insn.name}${insn.desc} bsm=${insn.bsm}"
    is FieldInsnNode -> "field ${insn.opcode} ${insn.owner}.${insn.name}:${insn.desc}"
    is VarInsnNode -> "var ${insn.opcode} ${insn.`var`}"
    is IntInsnNode -> "int ${insn.opcode} ${insn.operand}"
    is IincInsnNode -> "iinc ${insn.`var`} ${insn.incr}"
    is LdcInsnNode -> "ldc ${insn.cst}"
    is TypeInsnNode -> "type ${insn.opcode} ${insn.desc}"
    is MultiANewArrayInsnNode -> "manew ${insn.desc} ${insn.dims}"
    is TableSwitchInsnNode ->
      "tswitch ${insn.min}..${insn.max} d=${labelId(insn.dflt)} " + insn.labels.joinToString { labelId(it) }
    is LookupSwitchInsnNode ->
      "lswitch ${insn.keys} d=${labelId(insn.dflt)} " + insn.labels.joinToString { labelId(it) }
    is InsnNode -> "insn ${insn.opcode}"
    else -> throw AssertionError("unmodeled instruction node ${insn.javaClass} in the compared window")
  }

  private data class RelevantCall(val owner: String, val name: String, val precedingIntConst: Int?) {
    override fun toString(): String = "$name(#$precedingIntConst)"
  }

  /**
   * Every composer/HotSwan/shell call of [m] in instruction order, each tagged with the int constant pushed nearest
   * before it (for `recordComposition`/`blockFor` that is the funKey), the [RealComposeAdapterArmsSlotGateTest]
   * technique on the tree API.
   */
  private fun hotswanRelevantCalls(m: MethodNode): List<RelevantCall> {
    val names = setOf(
      "startRestartGroup", "endRestartGroup", "shouldExecute", "skipToGroupEnd", "startDefaults",
      "endDefaults", "recordComposition", "blockFor", "composableLambda", "invoke",
    )
    var lastInt: Int? = null
    val out = ArrayList<RelevantCall>()
    for (insn in m.instructions) {
      when (insn) {
        is LdcInsnNode -> (insn.cst as? Int)?.let { lastInt = it }
        is IntInsnNode -> if (insn.opcode == Opcodes.BIPUSH || insn.opcode == Opcodes.SIPUSH) lastInt = insn.operand
        is InsnNode -> if (insn.opcode in Opcodes.ICONST_M1..Opcodes.ICONST_5) lastInt = insn.opcode - Opcodes.ICONST_0
        is MethodInsnNode -> if (insn.name in names) out.add(RelevantCall(insn.owner, insn.name, lastInt))
        else -> {}
      }
    }
    return out
  }

  /** True iff [m] references [marker]: `owner.name` for a field write, a bare callee name otherwise. */
  private fun methodReferences(m: MethodNode, marker: String): Boolean =
    m.instructions.any { insn ->
      (insn is MethodInsnNode && insn.name == marker) ||
        (insn is FieldInsnNode && "${insn.owner}.${insn.name}" == marker)
    }
}
