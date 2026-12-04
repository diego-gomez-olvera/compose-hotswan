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
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.InsnNode
import org.jetbrains.org.objectweb.asm.tree.IntInsnNode
import org.jetbrains.org.objectweb.asm.tree.LdcInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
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
 * The reload delta's install entry, checked in the emitted artifact.
 *
 * The runtime needs one `installNative(<funKey>, <lowered body>, <valueParamCount>)` per edited
 * declaration, inside a top-level entry function whose Kotlin/Native mangling is
 * `kfun:com.skydoves.compose.hotswan.reload.delta#hotswanInstallDeltaV1(){}kotlin.Int`, returning the
 * number of blocks installed. This pins that shape under the real Compose lowering, the only lowering whose
 * `$composer`/`$changed`/`$dirty` envelope the baseline extraction has to survive.
 *
 * Nothing here reads the build log for its verdict: every assertion is either ASM over the emitted `.class`
 * or the emitted code executed. The plugin log is used once, as an anti-vacuity check that the adapter ran.
 *
 * The five properties, each a distinct way this could be present and useless:
 *  1. the entry exists with the exact zero-arg `Int` shape the mangled symbol encodes;
 *  2. it calls `installNative` once per named declaration, with that declaration's funKey and arity, and
 *     not for a declaration the driver did not name (an unnamed install is a forced recomposition, an armed
 *     slot gate and a permanently shadowed baseline bought for nothing);
 *  3. it returns the count, which `HotSwanNativeDelta.load` turns into a refusal when it is zero;
 *  4. it refuses to carry a declaration the adapter declined (never emit a superset of what the runtime can
 *     execute; see `ReloadableAdapterInjector.SLOTTED_DEFAULTS_ADMISSION_ENABLED`);
 *  5. with the option absent, nothing is generated: the switch is genuinely off, not merely defaulted.
 */
class RealComposeDeltaInstallEntryTest {

  @get:Rule val tmp = TemporaryFolder()

  /**
   * The refusal case below needs a declaration the adapter declines. Value composables ship adapted, so that
   * case drives the decline explicitly through [ReloadableAdapterInjector]'s test-only value-admission
   * override instead of depending on the shipped constant; cleared after every test so it cannot leak into a
   * case that means to read the constant.
   */
  @After fun clearValueAdmissionOverride() {
    System.clearProperty(VALUE_ADMISSION_PROPERTY)
  }

  /**
   * Three adaptable Unit composables at three arities (0 / 1 / 2), each with a real `remember` slot so the
   * lowering produces the full restart-group + skip envelope the extraction must strip, plus one
   * value-returning composable, which the delta must refuse to carry whenever the adapter declines it (the
   * refusal case forces the value admission off through the test-only override to produce that decline).
   */
  private val fixture = """
    package app

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.remember
    import androidx.compose.runtime.mutableStateOf

    @Composable fun Alpha() {
      val n = remember { mutableStateOf(0) }
      n.value = 1
    }

    @Composable fun Beta(name: String) {
      val n = remember { mutableStateOf(0) }
      n.value = name.length
    }

    @Composable fun Gamma(a: String, b: Int) {
      val n = remember { mutableStateOf(0) }
      n.value = a.length + b
    }

    @Composable fun Priced(label: String): String {
      val n = remember { mutableStateOf(0) }
      return label + n.value
    }
  """

  private val alphaKey = "app.Alpha()"
  private val betaKey = "app.Beta(kotlin.String)"
  private val gammaKey = "app.Gamma(kotlin.String,kotlin.Int)"
  private val pricedKey = "app.Priced(kotlin.String)"

  @Test fun `the delta entry exists with the zero-arg Int shape the mangled kfun symbol encodes`() {
    val r = compileDelta("shape", listOf(betaKey))
    val entry = entryMethodOf(r)
    assertEquals(
      "the entry must be `(): Int` — `HotSwanNativeDelta` reinterprets the dlsym'd address as " +
        "`CFunction<() -> Int>`, and the mangled `…#hotswanInstallDeltaV1(){}kotlin.Int` encodes exactly " +
        "that signature. Any other shape resolves and then corrupts the stack",
      "()I",
      entry.desc,
    )
    assertTrue(
      "the entry must be a STATIC top-level function: a `kfun:<pkg>#name` mangling is a top-level " +
        "callable, and a member would mangle with its class and never be found by dlsym",
      entry.access and Opcodes.ACC_STATIC != 0,
    )
    assertTrue(
      "the entry must be PUBLIC — a `-p dynamic_cache` image exports it as a global (T) symbol, which is " +
        "the whole reason that shape resolves where `-produce framework` keeps every kfun local",
      entry.access and Opcodes.ACC_PUBLIC != 0,
    )
  }

  @Test fun `it calls installNative once per NAMED declaration with that declaration's funKey and arity`() {
    val r = compileDelta("carried", listOf(betaKey, gammaKey))

    // Anti-vacuity: if the adapter had adapted nothing there would be no baseline to carry and every
    // assertion below would hold trivially.
    assertEquals(
      "the REAL Compose lowering must adapt all three Unit composables",
      3,
      r.pluginLog.count { "generated reloadable adapter for" in it },
    )

    val installs = installNativeCallsOf(entryMethodOf(r))
    assertEquals(
      "exactly one `installNative` per NAMED declaration — no more (an unnamed install forces a " +
        "recomposition, arms a slot gate and permanently shadows a compiled baseline for a composable the " +
        "user never edited) and no fewer",
      listOf(funKeyOf(betaKey), funKeyOf(gammaKey)),
      installs.map { it.funKey },
    )
    assertEquals(
      "the arity handed to `installNative` selects the `containedNativeBlock` wrapper shape; a wrong one " +
        "is a ClassCastException at first invoke, and the cast at invoke is the ONLY pre-render check a " +
        "native body gets",
      listOf(1, 2),
      installs.map { it.valueParamCount },
    )
    assertTrue(
      "`gated` must be passed TRUE: the post-settle slot-shape gate is the one check that still applies " +
        "to a compiled body, and a delta must never be the thing that turns it off",
      installs.all { it.gated },
    )
    assertFalse(
      "`Alpha` was NOT named by the driver, so its funKey must not appear anywhere in the entry",
      installs.any { it.funKey == funKeyOf(alphaKey) },
    )
  }

  @Test fun `it returns the number of blocks installed, and running it installs exactly those keys`() {
    val r = compileDelta("returns", listOf(betaKey, gammaKey))
    val loader = RealComposeK2Compiler.classLoaderFor(r)
    val blocks = loader.loadClass("com.skydoves.compose.hotswan.reload.HotSwanBlocks")
      .getField("INSTANCE").get(null)

    val installed = invokeEntry(r, loader)

    assertEquals(
      "the entry must return the COUNT: `HotSwanNativeDelta.load` treats a delta that ran and installed " +
        "nothing as a REFUSAL, never as a green zero, so a hard-coded or dropped count destroys the one " +
        "signal the runtime has",
      2,
      installed,
    )
    @Suppress("UNCHECKED_CAST")
    val keys = blocks.javaClass.getField("nativeInstalls").get(blocks) as ArrayList<Int>
    assertEquals(
      "the running entry must install exactly the named keys, in the order the driver named them",
      listOf(funKeyOf(betaKey), funKeyOf(gammaKey)),
      keys.toList(),
    )
    // The installed value must be the raw extracted lowered lambda (an ordinary `FunctionN` of the arity
    // `ComposableLambdaImpl.invoke` casts to), not a `@Composable` lambda literal, which the Compose plugin
    // would wrap in a `composableLambdaInstance` keyed by source position. A moving key re-keys the reloaded
    // body's slots and destroys its in-body `remember` state.
    @Suppress("UNCHECKED_CAST")
    val map = blocks.javaClass.getField("installed").get(blocks) as LinkedHashMap<Int, Any>
    val betaBlock = requireNotNull(map[funKeyOf(betaKey)]) { "Beta's block must be installed" }
    assertTrue(
      "`Beta(name: String)`'s block must be a Function3 — `(a1: Any?, Composer, Int) -> Any?`, the exact " +
        "shape `ComposableLambda.invoke(p1, c, changed)` casts to. Found ${betaBlock.javaClass.name}",
      kotlin.jvm.functions.Function3::class.java.isAssignableFrom(betaBlock.javaClass),
    )
    assertFalse(
      "the block must NOT be a Compose `ComposableLambda`: that is the source-level-lambda shape whose " +
        "group key moves with source position",
      betaBlock.javaClass.name.contains("ComposableLambda"),
    )
    val gammaBlock = requireNotNull(map[funKeyOf(gammaKey)]) { "Gamma's block must be installed" }
    assertTrue(
      "`Gamma(a, b)`'s block must be a Function4 — `(a1, a2, Composer, Int) -> Any?`. " +
        "Found ${gammaBlock.javaClass.name}",
      kotlin.jvm.functions.Function4::class.java.isAssignableFrom(gammaBlock.javaClass),
    )
  }

  @Test fun `a declaration the adapter declined refuses the WHOLE delta, and the build says so`() {
    // Force the decline: what is under test is the delta's refusal plumbing, not which shape declines.
    System.setProperty(VALUE_ADMISSION_PROPERTY, "false")
    val r = compileDelta("refused", listOf(betaKey, pricedKey))

    val installs = installNativeCallsOf(entryMethodOf(r))
    assertEquals(
      "`Priced` returns a value, so the adapter leaves it native and the running image has NO " +
        "`blockFor` site to install into — and dropping just IT and shipping `Beta` is the trade this " +
        "policy refuses. The host's record of what a delta carries (`IosDeltaStageRecord.installedDecls`) " +
        "is the REQUEST, taken before `konanc` starts, and this pass's count reaches no file and no task, " +
        "so an image honouring one of two requested keys is indistinguishable from one honouring both: " +
        "the routing gate's coverage check passes and the user is told `1 update(s)` over a screen still " +
        "running `Priced`'s old body",
      emptyList<Int>(),
      installs.map { it.funKey },
    )
    assertEquals(
      "…and the entry must say so: `HotSwanNativeDelta.load` turns a zero into a refusal, and an entry " +
        "that installs nothing emits no `installNative` reference at all, so the host refuses the image " +
        "by name before a byte is pushed",
      0,
      invokeEntry(r),
    )
    assertTrue(
      "a refusal must be a build-visible WARNING naming the declaration AND quoting the adapter's own " +
        "decline reason — a delta that silently drops what the user edited is the silent-stale defect, " +
        "and a refusal that makes the user go read a JSON sidecar is a knob they should not need to " +
        "know. Log was: ${r.pluginLog}",
      r.pluginLog.any {
        "reload delta cannot carry" in it && pricedKey in it &&
          "DECLINED" in it && "not Unit" in it
      },
    )
    assertTrue(
      "…and it must say the sound key went with it, so nobody reads `1 update(s)` off a build log that " +
        "named two. Log was: ${r.pluginLog}",
      r.pluginLog.any {
        "reload delta cannot carry" in it && pricedKey in it &&
          "installing NOTHING" in it && "1 other" in it
      },
    )
    assertTrue(
      "the summary must count what SHIPPED, not what survived the per-key walk: ${r.pluginLog}",
      r.pluginLog.any { "reload delta install entry: 0/2 declaration(s) carried" in it },
    )
  }

  // ── The entry owner: which fragment declares the entry, and what decides it ──────────────────────────
  //
  // A `@Composable val`'s subject key is `pkg.<get-Name>()`. FIR gives its accessor the synthetic
  // `special.accessor` CallableId and a `FirPropertyAccessorSymbol` type, so an `is FirNamedFunctionSymbol
  // && callableId == owner` test does not qualify the module for it. If the entry owner were taken from the first
  // requested key, a delta whose first key had that shape would generate no entry and silently carry
  // nothing.

  private val getterFixture = """
    package app

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.remember
    import androidx.compose.runtime.mutableStateOf

    private val Accent: Int
      @Composable get() = remember { 7 }

    @Composable fun Beta(name: String) {
      val n = remember { mutableStateOf(0) }
      n.value = name.length
    }
  """

  private val accentGetterKey = "app.<get-Accent>()"

  @Test fun `a delta whose first key is a COMPOSABLE PROPERTY GETTER still declares its entry`() {
    val r = compileGetter("getterfirst", listOf(accentGetterKey, betaKey))
    assertTrue("the compile must succeed: ${r.errors}", r.errors.isEmpty())
    assertNotNull(
      "the entry must be DECLARED: the requested set names a declaration this module has, and a property " +
        "accessor is one. Generating nothing makes the whole delta carry nothing for a reason the build " +
        "log then misreports as `this module declares none of them`. Emitted: " +
        r.emittedClassInternalNames(),
      r.emittedClassInternalNames().firstOrNull { it.startsWith(DELTA_PKG_INTERNAL) },
    )
    assertFalse(
      "…and the module-not-here diagnostic must NOT be emitted, because it is false: ${r.pluginLog}",
      r.pluginLog.any { "declares none of them" in it },
    )
  }

  @Test fun `a composable property getter is CARRIED alongside a Unit composable, at arity 0`() {
    // This is the point of `ReloadableAdapterInjector.valueBaselineOf`: a `@Composable val` gets an extracted
    // baseline, so the all-or-nothing policy does not drop `Beta` (a carryable Unit composable named in the
    // same save) along with it. What must not happen is a half-shipped image: if a value declaration ever
    // loses its baseline, the entry has to be empty and say why, never carry `Beta` alone. Both halves are
    // asserted below.
    val r = compileGetter("getterreason", listOf(accentGetterKey, betaKey))
    assertEquals(
      "a `@Composable val` is adapted through the `consultValue` prologue, and `consultValue` invokes the " +
        "same `(…, Composer, Int) -> Any?` block `installNative` publishes — so the getter's body IS " +
        "carryable and must be carried WITH `Beta`, not instead of it",
      listOf(accentGetterKey.hashCode(), betaKey.hashCode()).sorted(),
      installNativeCallsOf(entryMethodOf(r)).map { it.funKey }.sorted(),
    )
    assertEquals(
      "a property getter takes no value parameter, so the block the runtime casts is `(Composer, Int) -> " +
        "Any?`; a wrong arity here is a ClassCastException at the first consult and nothing catches it " +
        "earlier",
      0,
      installNativeCallsOf(entryMethodOf(r)).single { it.funKey == accentGetterKey.hashCode() }.valueParamCount,
    )
    assertFalse(
      "no refusal may be emitted for either key now that both are carryable: ${r.pluginLog}",
      r.pluginLog.any { "reload delta cannot carry" in it },
    )
    assertFalse(
      "…and nothing may claim the adapter skipped the getter — it adapted it: ${r.pluginLog}",
      r.pluginLog.any { accentGetterKey in it && "did not adapt it in this compile" in it },
    )
  }

  @Test fun `the entry owner is elected from the whole SET, so reordering the keys changes nothing`() {
    // With the entry owner taken from the first key, the same two keys in the other order would produce two
    // different deltas, one that declared an entry and one that declared nothing.
    val first = compileGetter("orderA", listOf(accentGetterKey, betaKey))
    val second = compileGetter("orderB", listOf(betaKey, accentGetterKey))
    for (r in listOf(first, second)) {
      assertNotNull(
        "both orderings must declare the entry. Emitted: ${r.emittedClassInternalNames()}",
        r.emittedClassInternalNames().firstOrNull { it.startsWith(DELTA_PKG_INTERNAL) },
      )
    }
    assertEquals(
      "…and install the same SET of keys. The install SEQUENCE follows the requested order by design (the " +
        "driver names the declarations in the order they are to be installed), so the comparison is on " +
        "the set — what may not depend on the order is WHICH declarations the image carries",
      installNativeCallsOf(entryMethodOf(first)).map { it.funKey }.sorted(),
      installNativeCallsOf(entryMethodOf(second)).map { it.funKey }.sorted(),
    )
    assertEquals(
      "anti-vacuity: both orderings must carry BOTH declarations, or `the same set` is `the same empty " +
        "set` and this test survives its own subject being broken",
      listOf(accentGetterKey.hashCode(), betaKey.hashCode()).sorted(),
      installNativeCallsOf(entryMethodOf(first)).map { it.funKey }.sorted(),
    )
    // The election itself, as a pure function: same set => same owner, whatever the order.
    val keys = listOf(betaKey, accentGetterKey, gammaKey)
    assertEquals(
      "the election must be a pure function of the SET — every fragment and every module of the build " +
        "reaches it without seeing each other, so it cannot depend on an order one of them was handed",
      FirDeltaEntryGenerationExtension.entryOwnerOf(keys),
      FirDeltaEntryGenerationExtension.entryOwnerOf(keys.reversed()),
    )
    assertEquals(
      "exactly ONE name may be elected: two fragments of one KMP compile, or two modules of one build, " +
        "each generating this fixed CallableId is a redeclaration error at best and the silent " +
        "one-of-two-klib-files-wins failure on Kotlin/Native",
      "app.<get-Accent>",
      FirDeltaEntryGenerationExtension.entryOwnerOf(keys),
    )
    assertNull(
      "no keys ⇒ no owner ⇒ nothing is declared and the compile is byte-identical",
      FirDeltaEntryGenerationExtension.entryOwnerOf(emptyList()),
    )
    assertEquals(
      "a stray separator must not elect an owner nothing can declare, which would take the whole delta " +
        "down with it",
      betaKey.substringBefore('('),
      FirDeltaEntryGenerationExtension.entryOwnerOf(listOf("", betaKey)),
    )
  }

  @Test fun `naming ONLY a getter this module declares carries it, and never reads as a missing module`() {
    val r = compileGetter("getteronly", listOf(accentGetterKey))
    assertTrue("the compile must succeed: ${r.errors}", r.errors.isEmpty())
    assertEquals(
      "a delta whose ONLY named declaration is a `@Composable val` must install it — this is the shape " +
        "that would otherwise produce an entry returning 0, which `HotSwanNativeDelta.load` refuses and the device " +
        "then reports as a delta that loaded and did nothing",
      1,
      invokeEntry(r),
    )
    assertFalse(
      "no refusal may be emitted for a declaration this module both declares and can carry. Log was: " +
        "${r.pluginLog}",
      r.pluginLog.any { "reload delta cannot carry" in it },
    )
    assertFalse(
      "…and the module-not-here diagnostic must stay silent, because it is false: ${r.pluginLog}",
      r.pluginLog.any { "declares none of them" in it },
    )
    assertTrue(
      "…and the summary must report the full count rather than a partial one: ${r.pluginLog}",
      r.pluginLog.any { "reload delta install entry: 1/1" in it },
    )
  }

  private fun compileGetter(name: String, decls: List<String>): RealComposeK2Compiler.Result =
    RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(name),
      moduleName = "deltaget$name",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Getter.kt" to getterFixture),
      hotswanPluginOptions = listOf(
        "reloadAdapterBlanket=true",
        "deltaInstallDecls=${decls.joinToString(";")}",
      ),
      jvmTarget = "11",
    )

  @Test fun `naming only declarations this module does not declare generates no entry and says so`() {
    // The delta build pointed at the wrong Gradle module. The failure must be visible at build time: an
    // image with no entry is refused by `HotSwanNativeDelta.load` ("carries no kfun:... export"), which
    // reads on the device as a mystery.
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("elsewhere"),
      moduleName = "deltaelsewhere",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to fixture),
      hotswanPluginOptions = listOf(
        "reloadAdapterBlanket=true",
        "deltaInstallDecls=other.module.Screen(kotlin.String)",
      ),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${r.messages}", r.exitOk)
    assertNull(
      "nothing may be emitted into the delta package for declarations this module does not declare. " +
        "Emitted: ${r.emittedClassInternalNames()}",
      r.emittedClassInternalNames().firstOrNull { it.startsWith(DELTA_PKG_INTERNAL) },
    )
    assertTrue(
      "the build must say the named declaration is not here, naming it. Log was: ${r.pluginLog}",
      r.pluginLog.any { "declares none of them" in it && "other.module.Screen(kotlin.String)" in it },
    )
  }

  @Test fun `with no deltaInstallDecls option NOTHING is generated`() {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("off"),
      moduleName = "deltaoff",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to fixture),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    assertEquals(
      "the adapter must still run — this test is about the DELTA switch, not about turning the adapter off",
      3,
      r.pluginLog.count { "generated reloadable adapter for" in it },
    )
    assertNull(
      "with the option absent no class may be emitted into `com.skydoves.compose.hotswan.reload.delta`: " +
        "the OFF state has to be the absence of the feature, not a generated entry that happens to " +
        "install nothing. Emitted: ${r.emittedClassInternalNames()}",
      r.emittedClassInternalNames().firstOrNull { it.startsWith(DELTA_PKG_INTERNAL) },
    )
    assertFalse(
      "no delta diagnostics may be emitted either",
      r.pluginLog.any { "reload delta" in it },
    )
  }

  // ── The producer ceiling: a file-local reference the copy cannot take with it ───────────────────────
  //
  // Against a real `konanc`, `private` val / var / fun / class / object, a getter-only `private val` and a
  // `private class` named only as an `is` type each fail the delta build (`No file for [ File
  // '.../hotswanInstallDeltaV1.kt' <- ...]`); a body calling a same-file `private @Composable` builds but
  // has the call replaced by `kotlin.internal.throwIrLinkageError`. Every `internal`/`public` equivalent,
  // a `private const val`, a local `val`, a local anonymous `object` and a public function that itself
  // reads a private val build clean, which is the no-narrowing baseline the tests below hold this gate to.

  private val visibilityFixture = """
    package app

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.remember
    import androidx.compose.runtime.mutableStateOf

    private val PrivateSeed: Int = 7
    internal val InternalSeed: Int = 8
    val PublicSeed: Int = 9
    private const val PRIVATE_CONST: Int = 10
    private fun privateSeed(): Int = 11
    private class PrivateHolder { val seed: Int = 12 }
    private object PrivateObj { val seed: Int = 14 }
    fun publicIndirect(): Int = PrivateSeed

    @Composable fun ReadsPrivateVal() {
      val n = remember { mutableStateOf(0) }
      n.value = PrivateSeed
    }

    @Composable fun CallsPrivateFun() {
      val n = remember { mutableStateOf(0) }
      n.value = privateSeed()
    }

    @Composable fun UsesPrivateClass() {
      val n = remember { mutableStateOf(0) }
      n.value = PrivateHolder().seed
    }

    @Composable fun ReadsPrivateObjectMember() {
      val n = remember { mutableStateOf(0) }
      n.value = PrivateObj.seed
    }

    @Composable fun MentionsPrivateTypeOnly() {
      val n = remember { mutableStateOf(0) }
      val any: Any = PublicSeed
      n.value = if (any is PrivateHolder) 1 else 2
    }

    @Composable fun ReadsInternalVal() {
      val n = remember { mutableStateOf(0) }
      n.value = InternalSeed
    }

    @Composable fun ReadsPublicVal() {
      val n = remember { mutableStateOf(0) }
      n.value = PublicSeed
    }

    @Composable fun ReadsPrivateConst() {
      val n = remember { mutableStateOf(0) }
      n.value = PRIVATE_CONST
    }

    @Composable fun ReadsPrivateIndirectly() {
      val n = remember { mutableStateOf(0) }
      n.value = publicIndirect()
    }

    @Composable fun DeclaresLocalObject() {
      val n = remember { mutableStateOf(0) }
      val holder = object { val seed: Int = 13 }
      n.value = holder.seed
    }
  """

  private val readsPrivateValKey = "app.ReadsPrivateVal()"
  private val callsPrivateFunKey = "app.CallsPrivateFun()"
  private val usesPrivateClassKey = "app.UsesPrivateClass()"

  @Test fun `a body that reads a same-file private val is refused, and the compile still SUCCEEDS`() {
    val r = compileVisibility("privval", listOf(readsPrivateValKey))
    assertTrue(
      "the refusal may NOT be a compiler ERROR. This pass runs inside the APP MODULE's own " +
        "`compileKotlin<Target>`, not inside the delta's `konanc`, so an error here fails the compile the " +
        "reload itself depends on — it surfaces as " +
        "`:app:compileKotlinIosSimulatorArm64 FAILED`, i.e. a working save turns RED. " +
        "Errors were: ${r.errors}",
      r.exitOk,
    )
    assertEquals(
      "nothing may be installed for a body whose reference the delta image cannot resolve",
      emptyList<Int>(),
      installNativeCallsOf(entryMethodOf(r)).map { it.funKey },
    )
    assertEquals("…and the entry must say so honestly, so the runtime refuses the image", 0, invokeEntry(r))
    assertTrue(
      "the refusal must NAME the declaration, the symbol and the remedy — a developer cannot act on " +
        "`No file for [ File '…' <- … ]`, which is all `konanc` would have said. Log was: ${r.pluginLog}",
      r.pluginLog.any {
        "reload delta cannot carry" in it && readsPrivateValKey in it &&
          "PrivateSeed" in it && "private" in it && "internal" in it
      },
    )
  }

  @Test fun `a private fun, a private class and a private TYPE are refused for the same reason as a private val`() {
    // The type arm matters: `MentionsPrivateTypeOnly` names `PrivateHolder` only as an `is` operand (no
    // constructor, no member), and Kotlin/Native unlinks a classifier used purely as a type just like a
    // `private val` read. That is why `ComposableThunkInjector.rebuiltBodyIsLinkable` walks types and so
    // does this.
    for (key in listOf(callsPrivateFunKey, usesPrivateClassKey, "app.MentionsPrivateTypeOnly()")) {
      val r = compileVisibility("kind${key.hashCode().toUInt()}", listOf(key))
      assertTrue("the compile must still succeed for $key: ${r.errors}", r.exitOk)
      assertEquals(
        "`$key` — the predicate is VISIBILITY, not `val`: a `private fun` and a `private class` end the " +
          "delta build exactly as a `private val` does",
        emptyList<Int>(),
        installNativeCallsOf(entryMethodOf(r)).map { it.funKey },
      )
      assertTrue("…and it must be named: ${r.pluginLog}", r.pluginLog.any { "reload delta cannot carry" in it && key in it })
    }
  }

  @Test fun `a PUBLIC member of a private container is file-local too, and the message names the container`() {
    // The predicate walks the whole parent chain rather than inspecting the referenced declaration:
    // `PrivateObj.seed`'s getter is public, but it is unreachable from another image because everything
    // that owns it is `private`. Same rule as `ComposableThunkInjector.rebuiltBodyIsLinkable`: "a
    // public/internal/protected member of a private class is itself file-local, hence the walk".
    //
    // The message is what pins the walk, because a leaf-only check would still refuse this body (the object
    // instance is read too) and would only differ in what it blames. Blaming `PrivateObj` when the body
    // names `seed` sends the developer to the wrong declaration.
    val key = "app.ReadsPrivateObjectMember()"
    val r = compileVisibility("container", listOf(key))
    assertTrue("the compile must still succeed: ${r.errors}", r.exitOk)
    assertEquals(
      emptyList<Int>(),
      installNativeCallsOf(entryMethodOf(r)).map { it.funKey },
    )
    assertTrue(
      "the refusal must name the MEMBER it found and the CONTAINER that makes it file-local, not just " +
        "whichever private thing the walk happened to see first. Log was: ${r.pluginLog}",
      r.pluginLog.any {
        "reload delta cannot carry" in it && key in it &&
          "seed" in it && "reachable only through `PrivateObj`" in it
      },
    )
  }

  @Test fun `ONE blocked declaration refuses the WHOLE delta, including the sound ones named with it`() {
    val r = compileVisibility("allornothing", listOf("app.ReadsInternalVal()", readsPrivateValKey))
    assertTrue("the compile must still succeed: ${r.errors}", r.exitOk)
    assertEquals(
      "a delta carrying only SOME of what it was asked to is indistinguishable from one carrying all of " +
        "it once it is on the device: `IosDeltaStageRecord.installedDecls` is the REQUEST, read before " +
        "`konanc` starts, so the routing gate's coverage check would compare the edit against a set the " +
        "image does not honour and pass. Dropping just the blocked key trades a fail-closed outcome for " +
        "the silent-stale screen",
      emptyList<Int>(),
      installNativeCallsOf(entryMethodOf(r)).map { it.funKey },
    )
    assertEquals(0, invokeEntry(r))
    assertTrue(
      "…and the message must say the others went with it, and how many. Log was: ${r.pluginLog}",
      r.pluginLog.any { "reload delta cannot carry" in it && "installing NOTHING" in it && "1 other" in it },
    )
    assertTrue(
      "…and the COUNT must be reported here too. The two refusal paths differ only in which ceiling they " +
        "hit, and an operator reading the log to find out what shipped should not have to know that. " +
        "Log was: ${r.pluginLog}",
      r.pluginLog.any { "reload delta install entry: 0/2 declaration(s) carried (1 refused" in it },
    )
  }

  @Test fun `NO NARROWING — internal, public, const, indirect and a local object are all still carried`() {
    val sound = listOf(
      "app.ReadsInternalVal()",
      "app.ReadsPublicVal()",
      "app.ReadsPrivateConst()",
      "app.ReadsPrivateIndirectly()",
      "app.DeclaresLocalObject()",
    )
    val r = compileVisibility("sound", sound)
    assertTrue("the compile must succeed: ${r.errors}", r.exitOk)
    assertEquals(
      "every one of these built a real delta against a real `konanc` before this gate existed, so every " +
        "one of them has to keep doing it. `internal` is module-wide and the delta entry is in the same " +
        "module; a `const` is folded into an `IrConst` and leaves no reference to walk; a public function " +
        "that itself reads a private val is a public reference; and a local `object` TRAVELS with the deep " +
        "copy — which is why `ComposableThunkInjector`'s local-class bail is deliberately NOT imported here",
      sound.map { it.hashCode() },
      installNativeCallsOf(entryMethodOf(r)).map { it.funKey },
    )
    assertEquals(sound.size, invokeEntry(r))
    assertFalse(
      "and nothing may be refused: ${r.pluginLog}",
      r.pluginLog.any { "reload delta cannot carry" in it },
    )
  }

  @Test fun `EVERY blocked declaration is named, not just the first one the walk reached`() {
    // A developer who saved three screens wants all three reasons from one build, and stopping at the first
    // would make the ceiling unmeasurable from a single compile.
    val blocked = listOf(readsPrivateValKey, callsPrivateFunKey, usesPrivateClassKey)
    val r = compileVisibility("allblocked", blocked)
    assertTrue("the compile must still succeed: ${r.errors}", r.exitOk)
    for (key in blocked) {
      assertTrue(
        "`$key` must be named in its own refusal, not swallowed by the first one. Log was: ${r.pluginLog}",
        r.pluginLog.any { "reload delta cannot carry" in it && key in it },
      )
    }
    assertEquals(
      "…and it is still ALL-OR-NOTHING: reporting three does not mean carrying two",
      emptyList<Int>(),
      installNativeCallsOf(entryMethodOf(r)).map { it.funKey },
    )
  }

  // ── Promotion: the same ceiling, raised rather than reported ────────────────────────────────────────
  //
  // Every assertion below is on the observable output of a real Compose+HotSwan compile (what the entry
  // installs, what the emitted class declares), never on the pass's own log line, because the log is the
  // one thing a broken promotion would still print correctly.

  @Test fun `with promotion ON the same bodies the ceiling blocked are CARRIED, and the compile succeeds`() {
    val blocked = listOf(
      readsPrivateValKey,
      callsPrivateFunKey,
      usesPrivateClassKey,
      "app.MentionsPrivateTypeOnly()",
      "app.ReadsPrivateObjectMember()",
    )
    val r = compileVisibility("promoted", blocked, promote = true)
    assertTrue("the compile must succeed: ${r.errors}", r.exitOk)
    assertEquals(
      "these five are the WHOLE ceiling — a private val, a private fun, a private class, a " +
        "private type named only as an `is` operand, and a public member of a private object. Promotion " +
        "exists to carry exactly them; carrying four is not a smaller win, it is the partial-image hazard",
      blocked.map { it.hashCode() },
      installNativeCallsOf(entryMethodOf(r)).map { it.funKey },
    )
    assertEquals(blocked.size, invokeEntry(r))
    assertFalse(
      "and nothing may still be refused for being file-local: ${r.pluginLog}",
      r.pluginLog.any { "reload delta cannot carry" in it },
    )
  }

  @Test fun `promotion is what carries them — with the flag OFF the identical compile refuses every one`() {
    // The A/B in one test, because "it works with the flag on" is only evidence if the same input fails
    // with it off. The OFF compile is also the flag-off pin: it must behave exactly as without the pass.
    val blocked = listOf(readsPrivateValKey, callsPrivateFunKey)
    val off = compileVisibility("promoteoff", blocked, promote = false)
    assertTrue("the OFF compile must still succeed: ${off.errors}", off.exitOk)
    assertEquals(
      "flag off ⇒ the ceiling is exactly where it is without the promotion pass",
      emptyList<Int>(),
      installNativeCallsOf(entryMethodOf(off)).map { it.funKey },
    )
    assertFalse(
      "…and the promotion pass may not even announce itself when it is off: ${off.pluginLog}",
      off.pluginLog.any { "file-local promotion" in it },
    )
  }

  @Test fun `a promoted declaration is renamed to something no source can type, and only in the IR`() {
    val r = compileVisibility("promotedname", listOf(readsPrivateValKey), promote = true)
    assertTrue("the compile must succeed: ${r.errors}", r.exitOk)
    val promoted = r.emittedClassInternalNames()
      .flatMap { name -> methodNamesOf(r, name) }
      .filter { DeltaFileLocalPromotion.MANGLE_INFIX in it }
    assertTrue(
      "the promoted accessor has to be present under the mangled name — that name is what the delta " +
        "image imports and what the app image must export, and if the two ever differ the delta " +
        "`dlopen`s against a symbol nobody defines. Methods seen: " +
        r.emittedClassInternalNames().flatMap { n -> methodNamesOf(r, n) },
      promoted.any { it.startsWith("getPrivateSeed") || "PrivateSeed" in it },
    )
    assertTrue(
      "and it must stay untypeable: a `\$` cannot appear in a Kotlin identifier, which is what stops " +
        "any source in the module from binding to a name the user never wrote. Promoted: $promoted",
      promoted.all { "\$" in it },
    )
  }

  @Test fun `two files declaring the same private name are promoted APART, not onto one symbol`() {
    // A real app can declare `private val Charcoal` twice in one package with different values in two
    // files. Promote both under their own name and they collapse onto one `CommonSignature`; the compiler
    // then fails the app module's own compile with `Platform declaration clash`, which this tier may not
    // cause. An unmangled promotion does exactly that.
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("twofiles"),
      moduleName = "deltatwofiles",
      sources = RealComposeK2Compiler.hotswanRuntimeStub +
        ("A.kt" to collidingFixture("A", 1)) + ("B.kt" to collidingFixture("B", 2)),
      hotswanPluginOptions = listOf(
        "reloadAdapterBlanket=true",
        "promoteFileLocalRefs=true",
        "deltaInstallDecls=app.ReadsCharcoalA();app.ReadsCharcoalB()",
      ),
      jvmTarget = "11",
    )
    assertTrue(
      "the compile may NOT fail — `Platform declaration clash: The following properties have the same " +
        "IR signature` on the app module's own compileKotlin is a working save turned RED: ${r.errors}",
      r.exitOk,
    )
    assertEquals(
      "and BOTH bodies must be carried: refusing one would be the collision detected rather than made " +
        "impossible, which is what mangling is for",
      listOf("app.ReadsCharcoalA()".hashCode(), "app.ReadsCharcoalB()".hashCode()),
      installNativeCallsOf(entryMethodOf(r)).map { it.funKey },
    )
    val charcoals = r.emittedClassInternalNames()
      .flatMap { name -> methodNamesOf(r, name) }
      .filter { "Charcoal" in it && DeltaFileLocalPromotion.MANGLE_INFIX in it }
      .toSet()
    assertEquals(
      "the two `Charcoal`s must end up as TWO symbols. One is the wrong-colour-screen bug this whole " +
        "mangling exists to make impossible. Saw: $charcoals",
      2,
      charcoals.size,
    )
  }

  /**
   * The same two `Charcoal`s in the promotion sidecar: the bare list says `Charcoal` twice and cannot say
   * which file owns which, so a resident save that recompiles `A.kt` alone could not drop exactly `A.kt`'s
   * entry. The per-file attribution can, and it holds the same names the list does.
   */
  @Test fun `the promotion sidecar attributes each promoted name to the file that declares it`() {
    val work = tmp.newFolder("promotion-by-source")
    val r = RealComposeK2Compiler.compile(
      workDir = work,
      moduleName = "promotionbysource",
      sources = RealComposeK2Compiler.hotswanRuntimeStub +
        ("A.kt" to collidingFixture("A", 1)) + ("B.kt" to collidingFixture("B", 2)),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true", "promoteFileLocalRefs=true"),
      jvmTarget = "11",
    )
    assertTrue("compile failed: ${r.errors}", r.exitOk)
    val text = File(r.moduleBuildDir, AdapterSubjectsManifestWriter.PROMOTION_RELATIVE_PATH).readText()
    val a = File(work, "src/A.kt").path
    val b = File(work, "src/B.kt").path
    assertTrue(text, text.contains("\"promoted\": [\n    \"Charcoal\",\n    \"Charcoal\"\n  ]"))
    assertTrue(text, text.contains("\"bySource\": {\n    \"$a\": [\"Charcoal\"],\n    \"$b\": [\"Charcoal\"]\n  }"))
  }

  /** Two files, same package, same `private val` name, different values. */
  private fun collidingFixture(suffix: String, seed: Int) = """
    package app

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.remember
    import androidx.compose.runtime.mutableStateOf

    private val Charcoal: Int = $seed

    @Composable fun ReadsCharcoal$suffix() {
      val n = remember { mutableStateOf(0) }
      n.value = Charcoal
    }
  """

  @Test fun `a promoted property renames its ACCESSORS too — the half no JVM test can see`() {
    // Deleting the accessor renames leaves this whole JVM suite green, and it is not a harmless
    // equivalence. On the JVM backend a getter's method name is derived from the property name
    // (`getCharcoal$hs$...`), so renaming the property alone is enough. On Kotlin/Native (the only backend a
    // delta is built for) the exported symbol comes from `IdSignatureComputers`' `classFqnSegments`, which
    // appends the accessor's own `name`: leave it as `<get-Charcoal>` and both files' getters export one
    // `_kfun:pkg#<get-Charcoal>(){}...`, two definitions of one symbol, and the delta binds to whichever the
    // linker kept. This suite cannot compile Kotlin/Native, so the rule is pinned on the source.
    val body = compilerSource("DeltaFileLocalPromotion.kt")
      .substringAfter("fun promote(set: Set<IrDeclaration>): List<String>?")
      .substringBefore("\n  }")
    for (accessor in listOf("getter", "setter")) {
      assertTrue(
        "`promote` must rename the $accessor with the property. Body was:\n$body",
        Regex("""decl\.$accessor\?\.let \{ it\.name = Name\.special\(""").containsMatchIn(body),
      )
    }
    assertTrue(
      "…and the accessor's new name must be built from the MANGLED property name, not the original",
      body.contains("\"<get-\$mangled>\"") && body.contains("\"<set-\$mangled>\""),
    )
  }

  @Test fun `the two file-local visibility sets agree, and neither may drift`() {
    // The delta gate and the klib-hoist gate answer the same question (which visibilities do not survive a
    // move into another file of the same module) in two passes that cannot see each other. Adding INTERNAL
    // to one and not the other, or dropping PRIVATE_TO_THIS from either, is a silent divergence no
    // behavioural test in either module would notice.
    val expected = setOf("PRIVATE", "PRIVATE_TO_THIS", "LOCAL")
    for (source in listOf("DeltaInstallEntryInjector.kt", "ComposableThunkInjector.kt")) {
      val text = compilerSource(source)
      val body = text.substringAfter("private fun isFileLocalVisibility(").substringBefore("\n\n")
      val named = Regex("""DescriptorVisibilities\.([A-Z_]+)""").findAll(body).map { it.groupValues[1] }.toSet()
      assertEquals("$source's file-local visibility set", expected, named)
    }
  }

  // ── Harness ────────────────────────────────────────────────────────────────────────────────────────

  private fun compileVisibility(
    name: String,
    decls: List<String>,
    promote: Boolean = false,
  ): RealComposeK2Compiler.Result =
    RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(name),
      moduleName = "deltavis$name",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Vis.kt" to visibilityFixture),
      hotswanPluginOptions = listOfNotNull(
        "reloadAdapterBlanket=true",
        "promoteFileLocalRefs=true".takeIf { promote },
        "deltaInstallDecls=${decls.joinToString(";")}",
      ),
      jvmTarget = "11",
    )

  /** This module's own `src/main/kotlin` source, located by walking up from the test's working dir. */
  private fun compilerSource(fileName: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      val candidate = File(
        dir,
        "interpreter-compiler/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/$fileName",
      )
      if (candidate.isFile) return candidate.readText()
      dir = dir.parentFile
    }
    throw AssertionError("could not locate $fileName from ${System.getProperty("user.dir")}")
  }

  private fun compileDelta(name: String, decls: List<String>): RealComposeK2Compiler.Result {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(name),
      moduleName = "delta$name",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to fixture),
      // Semicolon-separated: a subject key contains commas for any multi-parameter composable, and the
      // Kotlin CLI comma-splits a raw `-P` value before the plugin's `processOption` sees it.
      hotswanPluginOptions = listOf(
        "reloadAdapterBlanket=true",
        "deltaInstallDecls=${decls.joinToString(";")}",
      ),
      // The fixture inlines `remember` from the shipped Compose runtime, a JVM-11 artifact.
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${r.messages}", r.exitOk)
    return r
  }

  /** `"<fqName>(<paramTypeFqNames>)".hashCode()`, re-derived here, never read off the compiler. */
  private fun funKeyOf(subjectKey: String): Int = subjectKey.hashCode()

  /**
   * Every method name an emitted class declares, read off the class file. A promoted declaration's evidence
   * has to come from the artifact, because the pass's log is what a broken promotion would still print
   * correctly.
   */
  private fun methodNamesOf(r: RealComposeK2Compiler.Result, internalName: String): List<String> {
    val bytes = r.bytesOf(internalName) ?: return emptyList()
    val node = ClassNode().also { ClassReader(bytes).accept(it, ClassReader.SKIP_CODE) }
    return node.methods.map { it.name }
  }

  /** The emitted delta entry method, located by its containing class rather than by a guessed name. */
  private fun entryMethodOf(r: RealComposeK2Compiler.Result): MethodNode {
    val internalName = r.emittedClassInternalNames().firstOrNull { it.startsWith(DELTA_PKG_INTERNAL) }
    assertNotNull(
      "no class was emitted into `com.skydoves.compose.hotswan.reload.delta` — the FIR-declared entry " +
        "never reached codegen. Emitted: ${r.emittedClassInternalNames()}",
      internalName,
    )
    val node = ClassNode().also {
      ClassReader(requireNotNull(r.bytesOf(internalName!!))).accept(it, ClassReader.SKIP_FRAMES)
    }
    return requireNotNull(node.methods.firstOrNull { it.name == ENTRY_FN_NAME }) {
      "`$internalName` carries no `$ENTRY_FN_NAME` method; it has ${node.methods.map { m -> m.name }}"
    }
  }

  private data class InstallCall(val funKey: Int, val valueParamCount: Int, val gated: Boolean)

  /**
   * Every `HotSwanBlocks.installNative` invocation in [m], in emission order, with the constants the
   * generated code actually pushes.
   *
   * Read off the instruction stream rather than IR or the build log, because "the pass ran" and "these bytes
   * shipped" are different claims. The argument order is receiver, `key`, `block`, `valueParamCount`,
   * `gated`, so the two ints and the boolean preceding the call (skipping the block construction in
   * between) are read by walking backwards over the pushed constants.
   */
  private fun installNativeCallsOf(m: MethodNode): List<InstallCall> {
    val out = mutableListOf<InstallCall>()
    val insns = m.instructions.toArray()
    for ((i, insn) in insns.withIndex()) {
      if (insn !is MethodInsnNode) continue
      if (insn.owner != HOTSWAN_BLOCKS_INTERNAL || insn.name != "installNative") continue
      // Walk backwards collecting the constants pushed for this call: `gated` (a boolean, i.e. ICONST_0/1)
      // then `valueParamCount` then `key`, with the block's construction (a GETSTATIC/NEW of the lambda)
      // in between. Take the last three constants before the call, in push order.
      val consts = mutableListOf<Int>()
      var j = i - 1
      while (j >= 0 && consts.size < 3) {
        constantOf(insns[j])?.let { consts += it }
        j--
      }
      require(consts.size == 3) { "could not read installNative's constants at instruction $i" }
      // `consts` is in reverse push order: gated, valueParamCount, key.
      out += InstallCall(funKey = consts[2], valueParamCount = consts[1], gated = consts[0] != 0)
    }
    return out
  }

  /** The int a constant-pushing instruction pushes, or null when the instruction pushes no constant. */
  private fun constantOf(insn: org.jetbrains.org.objectweb.asm.tree.AbstractInsnNode): Int? = when {
    insn is LdcInsnNode && insn.cst is Int -> insn.cst as Int
    insn is IntInsnNode && (insn.opcode == Opcodes.BIPUSH || insn.opcode == Opcodes.SIPUSH) -> insn.operand
    insn is InsnNode && insn.opcode in Opcodes.ICONST_M1..Opcodes.ICONST_5 -> insn.opcode - Opcodes.ICONST_0
    else -> null
  }

  /** Load the emitted classes and call the generated entry, returning what it returns. */
  private fun invokeEntry(
    r: RealComposeK2Compiler.Result,
    loader: ClassLoader = RealComposeK2Compiler.classLoaderFor(r),
  ): Int {
    val internalName = requireNotNull(
      r.emittedClassInternalNames().firstOrNull { it.startsWith(DELTA_PKG_INTERNAL) },
    ) { "no delta entry class emitted" }
    val entryClass = loader.loadClass(internalName.replace('/', '.'))
    val method = entryClass.getDeclaredMethod(ENTRY_FN_NAME)
    method.isAccessible = true
    return method.invoke(null) as Int
  }

  private companion object {
    /** [ReloadableAdapterInjector]'s test-only value-admission override (see its KDoc). */
    const val VALUE_ADMISSION_PROPERTY = "hotswan.test.valueGroupAdmission"

    const val ENTRY_FN_NAME = "hotswanInstallDeltaV1"
    const val DELTA_PKG_INTERNAL = "com/skydoves/compose/hotswan/reload/delta/"
    const val HOTSWAN_BLOCKS_INTERNAL = "com/skydoves/compose/hotswan/reload/HotSwanBlocks"
  }
}
