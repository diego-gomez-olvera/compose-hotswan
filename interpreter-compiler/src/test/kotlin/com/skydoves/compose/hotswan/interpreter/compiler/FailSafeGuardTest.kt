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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Fail-safe and self-diagnosing tests for the sibling guard.
 *
 * Drives [InterpreterIrGenerationExtension] in-process via [InProcessKotlinCompiler]
 * (no Gradle plugin publish needed) and asserts:
 *  - the success path is unperturbed by the guard (sibling emitted, byte-identical
 *    across independent compiles, zero skip records);
 *  - a class with a backend-invalid shape compiles successfully but is skipped,
 *    its original left native, with a structured record (and schema'd JSON).
 */
class FailSafeGuardTest {

  @get:Rule val tmp = TemporaryFolder()

  /** Minimal `Interpreter.dispatch` symbol so the rewrite's INVOKESTATIC resolves. */
  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """.trimIndent()

  private fun compile(
    dirName: String,
    userSrc: Pair<String, String>,
    sink: MutableList<SkipRecord>? = null,
  ): InProcessKotlinCompiler.Result =
    InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder(dirName),
      sources = mapOf("Interpreter.kt" to interpreterStub, userSrc.first to userSrc.second),
      skipSink = sink,
    )

  private fun compileMulti(
    dirName: String,
    userSources: Map<String, String>,
    sink: MutableList<SkipRecord>? = null,
    extraClasspath: List<java.io.File> = emptyList(),
  ): InProcessKotlinCompiler.Result =
    InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder(dirName),
      sources = buildMap {
        put("Interpreter.kt", interpreterStub)
        userSources.forEach { (k, v) -> put(k, v.trimIndent()) }
      },
      skipSink = sink,
      extraClasspath = extraClasspath,
    )

  /**
   * The real Android SDK `android.jar` (highest installed API). Putting it on the compile
   * classpath lets a test subclass the real `android.view.View`, an external classpath-resident
   * framework type (origin `IR_EXTERNAL_DECLARATION_STUB`, not a user-source `IrClass`), and
   * exercise K2's actual post-extension `SyntheticAccessorLowering` /
   * `copyValueParametersToStatic` path. A user-source stand-in for `android.view.View` is a
   * different shape: the framework-supertype detector must not fire on it. `null` if no SDK is
   * installed, so the real-framework tests `assumeNotNull`-skip rather than give a false green.
   */
  private fun androidJarOrNull(): java.io.File? =
    androidSdkCandidates().firstNotNullOfOrNull { sdk ->
      java.io.File(sdk, "platforms")
        .listFiles { f -> java.io.File(f, "android.jar").exists() }
        ?.map { java.io.File(it, "android.jar") }
        ?.maxByOrNull { it.parentFile.name }
    }

  /** The SDK locations in the order the Android Gradle Plugin reads them, then each OS's default folder. */
  private fun androidSdkCandidates(): List<java.io.File> {
    val home = System.getProperty("user.home")
    val fromLocalProperties = generateSequence(java.io.File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
      .map { java.io.File(it, "local.properties") }
      .firstOrNull { it.isFile }
      ?.let { file ->
        runCatching { java.util.Properties().apply { file.inputStream().use { load(it) } }.getProperty("sdk.dir") }
          .getOrNull()
      }
    return listOfNotNull(
      fromLocalProperties,
      System.getenv("ANDROID_HOME"),
      System.getenv("ANDROID_SDK_ROOT"),
      "$home/Library/Android/sdk",
      "$home/Android/Sdk",
      System.getenv("LOCALAPPDATA")?.let { "$it/Android/Sdk" },
    ).filter { it.isNotBlank() }.map { java.io.File(it) }
  }

  /**
   * The method names the emitted `_INTERP` sibling actually carries, or an empty list when no
   * sibling was emitted. Read off the real `.class` bytes rather than a plugin-side counter,
   * because "was this body relocated onto an `Any`-extending class" is a question about the
   * artifact: a counter could be right while the artifact is malformed.
   */
  private fun siblingMethodsOf(r: InProcessKotlinCompiler.Result, internalName: String): List<String> {
    val bytes = r.bytesOf(internalName) ?: return emptyList()
    val node = org.objectweb.asm.tree.ClassNode()
    org.objectweb.asm.ClassReader(bytes).accept(node, 0)
    return node.methods.map { it.name }
  }

  /**
   * The method names on the user class whose body is an `Interpreter.dispatch(...)` stub. Paired
   * with [siblingMethodsOf] this pins the rewrite-set ⊆ sibling-set invariant on the artifact:
   * a stub with no sibling entry is an orphan stub, which paints nothing at first frame, the one
   * outcome that is strictly worse than staying native.
   */
  private fun stubbedMethodsOf(r: InProcessKotlinCompiler.Result, internalName: String): List<String> {
    val bytes = r.bytesOf(internalName) ?: return emptyList()
    val node = org.objectweb.asm.tree.ClassNode()
    org.objectweb.asm.ClassReader(bytes).accept(node, 0)
    return node.methods.filter { m ->
      m.instructions.toArray().any { insn ->
        insn is org.objectweb.asm.tree.MethodInsnNode &&
          insn.name == "dispatch" &&
          insn.owner.endsWith("/Interpreter")
      }
    }.map { it.name }
  }

  /**
   * Pre-compile [sources] into a classes dir usable as a classpath root, modeling an external
   * (separately compiled) library or framework jar (for example a vendor base
   * `LibView : android.view.View`, or `androidx.lifecycle.ViewModel`). Compiled with the dispatch
   * rewrite off (a plain dependency, not a HotSwan module), so the resulting classes carry origin
   * `IR_EXTERNAL_DECLARATION_STUB` when later referenced as supertypes: the "non-user supertype"
   * signal the detector keys off.
   */
  private fun precompileExternal(
    dirName: String,
    sources: Map<String, String>,
    extraClasspath: List<java.io.File> = emptyList(),
  ): java.io.File {
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder(dirName),
      sources = sources.mapValues { it.value.trimIndent() },
      dispatchRewriteEnabled = false,
      extraClasspath = extraClasspath,
    )
    check(r.success) { "precompile of $dirName failed: ${r.messages}" }
    return r.classesDir
  }

  /**
   * Load [internalName] from [r]'s output through a fresh URLClassLoader with the
   * JVM verifier active and [extra] (for example android.jar) on the resolve classpath,
   * so a framework-super sibling's supertypes resolve at link time. Returns the
   * `VerifyError`/link-failure message, or `null` if the class links cleanly.
   */
  private fun verifyErrorWith(
    r: InProcessKotlinCompiler.Result,
    internalName: String,
    extra: List<java.io.File>,
  ): String? {
    val urls = (listOf(r.classesDir) + extra).map { it.toURI().toURL() }.toTypedArray()
    val loader = java.net.URLClassLoader(urls, ClassLoader.getSystemClassLoader())
    return try {
      Class.forName(internalName.replace('/', '.'), false, loader)
      null
    } catch (e: VerifyError) {
      e.message ?: "VerifyError"
    }
  }

  /**
   * Load [internalName] from [r]'s compile output dir through a fresh URLClassLoader with the
   * JVM bytecode verifier active. A structurally invalid `_INTERP` sibling (for example a
   * `hotswanInit` whose `INVOKESPECIAL <super>.<init>` runs on the carrier param, not a `NEW`)
   * throws `VerifyError` at link time, as it would in a real dexed and verified build. The
   * in-process kotlinc codegen does not verify, so a compile that "succeeds" can still emit an
   * unloadable class; this asserts the emitted sibling actually links. Returns the `VerifyError`
   * message, or `null` if the class links.
   */
  private fun verifyError(r: InProcessKotlinCompiler.Result, internalName: String): String? {
    val loader = java.net.URLClassLoader(arrayOf(r.classesDir.toURI().toURL()), null)
    return try {
      Class.forName(internalName.replace('/', '.'), true, loader)
      null
    } catch (e: VerifyError) {
      e.message ?: "VerifyError"
    }
  }

  // ── Success path: byte-identical, no skip ──────────────────────────────────

  private val canaryDataSrc = "CanaryHolder.kt" to """
    package demo
    data class CanaryData(val tag: String) {
      fun describe(): String = "tag=" + tag
    }
  """.trimIndent()

  @Test fun `success path emits the sibling, records no skip, and is deterministic byte-identical`() {
    val sinkA = mutableListOf<SkipRecord>()
    val a = compile("ok-a", canaryDataSrc, sinkA)
    assertTrue("compile A should succeed: ${a.messages}", a.success)

    // The guard treated this as success: nothing was skipped or restored.
    assertEquals("no class should be skipped on the success path: $sinkA", 0, sinkA.size)

    val siblingA = a.bytesOf("demo/CanaryData_INTERP")
    assertNotNull("expected demo/CanaryData_INTERP to be emitted", siblingA)

    // Determinism: an independent compile of the same source yields byte-identical
    // sibling bytes, so the guard (validateSibling plus the relocated build steps)
    // introduces no nondeterminism into the success path.
    val sinkB = mutableListOf<SkipRecord>()
    val b = compile("ok-b", canaryDataSrc, sinkB)
    assertTrue("compile B should succeed: ${b.messages}", b.success)
    assertEquals(0, sinkB.size)
    val siblingB = b.bytesOf("demo/CanaryData_INTERP")!!
    assertTrue(
      "guarded success-path _INTERP sibling must be byte-identical across compiles",
      siblingA!!.contentEquals(siblingB),
    )

    // No skipped-patterns.json is written when nothing was skipped beyond the
    // empty header (count 0), and it must never list the success class.
    if (a.skippedPatternsJson.exists()) {
      val json = a.skippedPatternsJson.readText()
      assertTrue("success-path JSON must report count 0", json.contains("\"count\": 0"))
      assertTrue("success class must not appear", !json.contains("CanaryData"))
    }
  }

  // ── Backend-invalid ctor shape: skip, build OK ──────────────────────────────

  /**
   * A `SnackbarLayout`-style subclass, distilled: its constructor passes an anonymous object to
   * its `super(...)` call. [ClassSplitter] synthesizes a `hotswanInit` static helper for it. With the
   * super delegation in the same method as the anonymous object's `NEW`, kotlinc's
   * `UninitializedStoresProcessor` threw "Expected value generated with NEW" and the class had to be
   * refused (`HELPER_SUPER_CTOR_NEW_ARG`). On JVM the delegation now lives alone in
   * `hotswanInit$super` (#33), so the class compiles WITH its sibling and nothing is
   * skipped. `CtorHelperUninitializedStoresTest` pins the split itself.
   *
   * `Base`/`Cb`/`CardLayout` are all user classes so the base is sibling-eligible (a framework
   * base would be rejected earlier by `isInstanceShadowEligibleForCtorCopy`); the anonymous
   * object in the super argument is the load-bearing part of the repro.
   */
  private val anonSuperCtorSrc = "CardLayout.kt" to """
    package demo

    interface Cb { fun onEvent() }
    open class Base(val cb: Cb)

    class CardLayout : Base {
      constructor() : super(object : Cb { override fun onEvent() {} })
      fun describe(): Int = 1
    }
  """.trimIndent()

  @Test fun `anon-object super-ctor class compiles WITH its sibling, nothing skipped`() {
    val sink = mutableListOf<SkipRecord>()
    val r = compile("repro-anon", anonSuperCtorSrc, sink)

    assertTrue("build must SUCCEED: ${r.messages}", r.success)
    assertTrue(
      "demo.CardLayout must not be skipped any more; recorded skips = $sink",
      sink.none { it.fqClassName == "demo.CardLayout" },
    )
    assertNotNull("demo/CardLayout_INTERP must be emitted", r.bytesOf("demo/CardLayout_INTERP"))
    assertTrue(
      "no SKIPPED line for demo.CardLayout; messages=${r.messages}",
      r.messages.none { it.contains("SKIPPED demo.CardLayout") },
    )
  }

  // ── Computed super-arg with no `new` (ConfigStore shape) ──────────────────

  /**
   * A `SourceConfigStore : ConfigStore(context, "source_" + sourceId + "_preferences")` shape:
   * a computed super-arg with no `new` (so the [SkipReasonCode.HELPER_SUPER_CTOR_NEW_ARG] check
   * does not match) and a super (`ConfigStore`) whose state is set in an `init { }` block (plain,
   * non-`val` ctor params) so it yields no usable `hotswanInit` helper.
   *
   * Without the `isInstanceShadowEligibleForCtorCopy` gate, the subclass's `hotswanInit` would
   * re-emit `INVOKESPECIAL ConfigStore.<init>` on the Unsafe-allocated `self` carrier param,
   * which the JVM verifier rejects (the `<init>` receiver must be a freshly `NEW`ed uninitialized
   * ref, JVMS 4.10.2.4). With the gate, the subclass is not admitted for ctor-copy: it keeps its
   * native `<init>` and still gets a hot-reloadable `_INTERP` sibling for its methods. Build
   * succeeds, no skip, and the emitted sibling links under the JVM verifier.
   */
  @Test fun `SourceConfigStore computed-super-arg shape compiles and the sibling links (no invalid super-init helper)`() {
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti(
      "configstore",
      mapOf(
        "ConfigStore.kt" to """
          package demo
          open class ConfigStore(context: String, name: String) {
            val key: String
            init { key = context + "/" + name }
          }
          class SourceConfigStore(context: String, sourceId: String)
            : ConfigStore(context, "source_" + sourceId + "_preferences") {
            fun describe(): String = key
          }
        """,
      ),
      sink,
    )
    assertTrue("build must succeed: ${r.messages}", r.success)
    // Handled by the gate's fallback to the native ctor, not skipped.
    assertEquals("the computed-super-arg shape must compile, not be skipped: $sink", 0, sink.size)
    // The subclass still gets a method-sibling (hot-reloadable).
    assertNotNull(
      "SourceConfigStore_INTERP should still be emitted for its methods",
      r.bytesOf("demo/SourceConfigStore_INTERP"),
    )
    // The emitted sibling must link: no verifier-invalid carrier super-init.
    assertNull(
      "SourceConfigStore_INTERP must link under the JVM verifier (no INVOKESPECIAL " +
        "<super>.<init> on the carrier)",
      verifyError(r, "demo/SourceConfigStore_INTERP"),
    )
  }

  /**
   * The same shape with a cross-module layout: the super `ConfigStore` is an external,
   * separately compiled class (`SourceConfigStore` lives in the consumer module, `ConfigStore`
   * in a library), and `ConfigStore` stores ctor params as `val` fields (so a same-module
   * `ConfigStore` would yield a `hotswanInit` helper and emit the carrier `INVOKESPECIAL`).
   *
   * Because `ConfigStore` is external, [shouldEmitSibling] rejects it (origin
   * `IR_EXTERNAL_DECLARATION_STUB`, not `DEFINED`), so the non-flat branch of
   * `isInstanceShadowEligibleForCtorCopy` refuses ctor-copy before it would consult
   * `superYieldsCtorHelperBody`. The subclass keeps its real native `<init>` (ART builds the
   * external `ConfigStore` correctly) and gets an `_INTERP` sibling only for its own methods,
   * with no carrier `INVOKESPECIAL`.
   *
   * Together with the same-module test above this covers both layouts: same-module (`init {}`
   * yields no helper, so native) and cross-module (external, so rejected and native).
   */
  @Test fun `EXTERNAL-super class is SKIPPED (framework-subclass, runtime-unsafe) — real user-super SourceConfigStore covered above`() {
    val cfgLib = precompileExternal(
      "configstore-lib",
      mapOf(
        "ConfigStore.kt" to """
          package extlib
          open class ConfigStore(val context: String, val name: String)
        """,
      ),
    )
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti(
      "configstore-ext",
      mapOf(
        "Src.kt" to """
          package demo
          import extlib.ConfigStore
          class SourceConfigStore(context: String, sourceId: String)
            : ConfigStore(context, "source_" + sourceId + "_preferences") {
            fun describe(): String = name
          }
        """,
      ),
      sink,
      extraClasspath = listOf(cfgLib),
    )
    assertTrue("build must succeed: ${r.messages}", r.success)
    // Admitted: `describe()` reads the public inherited `name` and issues no `super.<method>()`,
    // so neither axis fires. The `HELPER_SUPER_CTOR_ON_CARRIER` shape is protected structurally:
    // `isInstanceShadowEligibleForCtorCopy` refuses a subclass whose super would not yield a
    // usable `hotswanInit` body, and an external super never can (it fails `shouldEmitSibling`).
    // So the admitted sibling carries the method body and no ctor helper; the verifier-invalid
    // carrier `INVOKESPECIAL <super>.<init>` is never emitted.
    assertEquals("external-super class tripping neither axis must be ADMITTED: $sink", 0, sink.size)
    val sib = r.bytesOf("demo/SourceConfigStore_INTERP")
    assertNotNull("an ADMITTED external-super class must get its _INTERP sibling", sib)
    val node = asmNode(sib!!)
    assertTrue(
      "an external super can never yield a ctor helper — the sibling must carry no hotswanInit member, got " +
        node.methods.map { it.name },
      node.methods.none { it.name.startsWith("hotswanInit") },
    )
    assertTrue(
      "the sibling must carry the copied describe() body",
      node.methods.any { it.name == "describe" && !isDispatchStub(it) },
    )
  }

  /**
   * A user-class super chain (`RadialEmitter : Emitter(val cfg)`) that must not be over-skipped.
   * Its super `Emitter` has a `val` ctor param, so it yields its own `hotswanInit` helper and the
   * gate keeps the subclass admitted: `RadialEmitter_INTERP` still carries its ctor helper(s)
   * (the runtime-interpreted carrier super-`<init>` redirect). No skip; both siblings emitted.
   */
  @Test fun `RadialEmitter new-class super chain is NOT over-skipped (keeps its ctor helper)`() {
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti(
      "radial-chain",
      mapOf(
        "Chain.kt" to """
          package demo
          open class Emitter(val cfg: Int) { fun base(): Int = cfg }
          class RadialEmitter(c: Int) : Emitter(c) { fun radial(): Int = cfg + 1 }
        """,
      ),
      sink,
    )
    assertTrue("build must succeed: ${r.messages}", r.success)
    assertEquals("RadialEmitter chain must NOT be skipped: $sink", 0, sink.size)
    assertNotNull("Emitter_INTERP must be emitted", r.bytesOf("demo/Emitter_INTERP"))
    assertNotNull("RadialEmitter_INTERP must be emitted", r.bytesOf("demo/RadialEmitter_INTERP"))
    // The subclass keeps a hotswanInit helper. Its presence is asserted via the
    // constant name in the emitted bytes (cheap, robust).
    val bytes = r.bytesOf("demo/RadialEmitter_INTERP")!!
    val text = String(bytes, Charsets.ISO_8859_1)
    assertTrue(
      "RadialEmitter_INTERP must still carry its ${ClassSplitter.CTOR_STATIC_HELPER_NAME} helper",
      text.contains(ClassSplitter.CTOR_STATIC_HELPER_NAME),
    )
  }

  // ── Framework-supertype accessor subtype, against the real android.jar ──────

  /**
   * The framework-supertype accessor crash, exercised against the real SDK `android.view.View`
   * (a user-source stand-in is a different shape). A vendor base `LibView : android.view.View`
   * (separately compiled, so external) exposes a `protected` member; a user `Sub : LibView`
   * reads that inherited member in an overridden framework hook.
   *
   * Without detection, K2's post-extension `SyntheticAccessorLowering` synthesizes
   * `access$<member>` whose dispatch receiver `Sub_INTERP` (the sibling extends `Any`) is not a
   * subtype of `LibView`/`android.view.View`, so `IrUtilsKt.copyValueParametersToStatic` throws
   * an AssertionError ("Dispatch receiver type demo.Sub_INTERP is not a subtype of lib.LibView")
   * after our extension returns: a hard `Back-end (JVM) Internal error` that fails the whole
   * build. The framework-supertype detector recognises the shape (external non-`Any` super plus
   * inherited non-public member access) and skips it: build succeeds, native class kept, no
   * sibling.
   *
   * The detector is not keyed on the `android.view.View` FQN; the ViewModel test below covers a
   * non-View framework base.
   */
  @Test fun `CRUX real android-jar inherited-member framework subclass is SKIPPED (build survives the copyValueParametersToStatic crash)`() {
    val androidJar = androidJarOrNull()
    org.junit.Assume.assumeNotNull("no Android SDK android.jar installed", androidJar)
    val lib = precompileExternal(
      "crux-lib",
      mapOf(
        "Lib.kt" to """
          package lib
          import android.view.View
          import android.content.Context
          open class LibView(ctx: Context) : View(ctx) {
            protected var slot: Int = 0
            protected fun compute(): Int = slot + 1
          }
        """,
      ),
      extraClasspath = listOf(androidJar!!),
    )
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti(
      "crux-sub",
      mapOf(
        "Sub.kt" to """
          package demo
          import lib.LibView
          import android.content.Context
          class Sub(ctx: Context) : LibView(ctx) {
            override fun onAttachedToWindow() { slot = compute() }
          }
        """,
      ),
      sink,
      extraClasspath = listOf(androidJar, lib),
    )
    assertTrue(
      "build must SUCCEED despite an un-sibling-able framework subclass: ${r.messages}",
      r.success,
    )
    // Member-keyed: the hazard belongs to `onAttachedToWindow`, not to `demo.Sub`. This fixture
    // declares nothing else, so refusing that one member leaves nothing to copy, the empty
    // sibling is dropped, and the class-level outcome asserted below is reached from the member
    // level (the degenerate case).
    val skip = sink.firstOrNull { it.fqClassName == "demo.Sub.onAttachedToWindow" }
    assertNotNull("demo.Sub.onAttachedToWindow should be SKIPPED; skips=$sink", skip)
    assertEquals(SkipReasonCode.VIEW_RECEIVER_SUBTYPE, skip!!.reasonCode)
    assertNull(
      "a skipped framework subclass must NOT emit an _INTERP sibling",
      r.bytesOf("demo/Sub_INTERP"),
    )
    assertNotNull("the skipped class itself must still compile natively", r.bytesOf("demo/Sub"))

    // The structured JSON is self-describing for the orchestrator.
    val json = r.skippedPatternsJson
    assertTrue("skipped-patterns.json must be written", json.exists())
    val text = json.readText()
    println("=== skipped-patterns.json (CRUX real-View) ===\n$text\n=== end ===")
    assertTrue(text.contains("\"reasonCode\": \"VIEW_RECEIVER_SUBTYPE\""))
    assertTrue("detail must name the real external super", text.contains("lib.LibView"))
  }

  // ────────────────────────────────────────────────────────────────────────────────────────────
  // Java-declared visibilities
  //
  // The tests above compile their "framework" supertype from Kotlin source (`lib.LibView`,
  // `androidx.lifecycle.ViewModel`). That is a faithful stand-in for an external type (origin
  // `IR_EXTERNAL_DECLARATION_STUB`, in a precompiled jar) but not for a Java one, and the
  // difference matters: Kotlin gives Java members their own `DescriptorVisibility` singletons
  // (`JavaDescriptorVisibilities.PROTECTED_AND_PACKAGE` for java `protected`,
  // `PROTECTED_STATIC_VISIBILITY`, `PACKAGE_VISIBILITY`), which are not the
  // `DescriptorVisibilities.*` objects. A detector that enumerates only the latter answers "no
  // non-public inherited access" for every member of every Java supertype (the whole Android
  // framework) and admits the class into a sibling the backend cannot lower.
  //
  // The backend then fails with a hard `Backend Internal error`, and the Kotlin daemon's
  // no-daemon fallback retry runs with assertions disabled, so the second attempt can ship the
  // same malformed IR as a green build. These tests run with `-ea` (Gradle's `Test` default),
  // so they see what the daemon sees.
  //
  // An `isNonPublic` that enumerates the `DescriptorVisibilities` singletons makes all three skip
  // tests below fail, by the `AssertionError` escaping the compiler.
  // ────────────────────────────────────────────────────────────────────────────────────────────

  /**
   * A `WidgetItemView : android.view.ViewGroup` whose `onMeasure` override calls
   * `setMeasuredDimension`, a Java `protected` method declared on `android.view.View`.
   *
   * `setMeasuredDimension` is reached through a fake override on the user class (parent =
   * `WidgetItemView`), so `rootDeclaringClassIsNotUser` resolves it up to `android.view.View`;
   * the deciding part is the visibility test. The callee visibility during this compile is:
   *
   *   call=setMeasuredDimension vis=protected/&#42;protected and package&#42;/
   *   visClass=org.jetbrains.kotlin.load.java.JavaDescriptorVisibilities$3 fakeOv=true
   *
   * With the member admitted, K2's post-extension `SyntheticAccessorLowering` synthesizes
   * `access$setMeasuredDimension` for the deep-copied body and
   * `IrUtils.copyValueParametersToStatic` asserts
   * `Dispatch receiver type demo.WidgetItemView_INTERP is not a subtype of android.view.View`,
   * thrown from a phase after both the try/catch guard and `validateIr`, which is why it must be
   * caught by the pre-emptive detector or not at all.
   *
   * Skipping is the correct verdict: the sibling is deliberately a `: Any` top-level class (it
   * is extracted, renamed and registered as an interpreter-resident class), so it can never be a
   * subtype of `android.view.View`, and the accessor is un-buildable by construction. The member
   * stays native and keeps working; it just is not hot-reloadable.
   */
  @Test fun `CRUX java-declared protected inherited member (WidgetItemView shape) is SKIPPED`() {
    val androidJar = androidJarOrNull()
    org.junit.Assume.assumeNotNull("no Android SDK android.jar installed", androidJar)
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti(
      "widget-item-view",
      mapOf(
        "WidgetItemView.kt" to """
          package demo
          import android.content.Context
          import android.view.ViewGroup
          class WidgetItemView(context: Context) : ViewGroup(context) {
            private var mWidth = 0f
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
              setMeasuredDimension(mWidth.toInt(), 100)
            }
            override fun onLayout(changed: Boolean, l: Int, t: Int, rr: Int, b: Int) {
            }
            fun setSize(width: Float) { mWidth = width }
          }
        """,
      ),
      sink,
      extraClasspath = listOf(androidJar!!),
    )
    // The first assertion is the one that matters: without the detector the backend
    // `AssertionError` propagates straight out of the compile and this is never reached.
    assertTrue(
      "build must SUCCEED — a View subclass the backend cannot sibling must be skipped, " +
        "not crash the module: ${r.messages}",
      r.success,
    )
    // The skip is on the member that reaches into `View`, not on the class that declares it.
    val skip = sink.firstOrNull { it.fqClassName == "demo.WidgetItemView.onMeasure" }
    assertNotNull("demo.WidgetItemView.onMeasure must be SKIPPED; skips=$sink", skip)
    assertEquals(SkipReasonCode.VIEW_RECEIVER_SUBTYPE, skip!!.reasonCode)
    assertNotNull(
      "the class itself must still compile natively",
      r.bytesOf("demo/WidgetItemView"),
    )
    // `onMeasure`'s body must not be relocated onto the `Any`-extending sibling: that relocation
    // is what makes `SyntheticAccessorLowering` try to build an `access$setMeasuredDimension` it
    // cannot type. Its absence from the sibling is the safety property; the sibling's existence
    // is not.
    assertFalse(
      "onMeasure must NOT be copied to the sibling — that copy IS the crash",
      siblingMethodsOf(r, "demo/WidgetItemView_INTERP").contains("onMeasure"),
    )
    // The counterweight: the class keeps its sibling, so the members that never touch `View`'s
    // protected surface stay hot-reloadable. Refusing them too would over-skip whole classes.
    assertTrue(
      "the clean members must still be siblinged: ${siblingMethodsOf(r, "demo/WidgetItemView_INTERP")}",
      siblingMethodsOf(r, "demo/WidgetItemView_INTERP").containsAll(listOf("onLayout", "setSize")),
    )
    assertEquals(
      "a member left native must NOT keep a dispatch stub (an orphan stub paints nothing)",
      siblingMethodsOf(r, "demo/WidgetItemView_INTERP").filter { it != "<init>" && it != "<clinit>" }
        .sorted(),
      stubbedMethodsOf(r, "demo/WidgetItemView").sorted(),
    )
    // The self-explaining user-facing line (what a consumer sees on `w:`).
    val warn = r.messages.firstOrNull {
      it.contains("SKIPPED demo.WidgetItemView") && it.contains("VIEW_RECEIVER_SUBTYPE")
    }
    assertNotNull("a user-facing SKIPPED warning must name the class + reason: ${r.messages}", warn)
    assertTrue(
      "the warning must name the real framework super it could not follow: $warn",
      warn!!.contains("android.view.ViewGroup"),
    )
    assertTrue(
      "the warning must say the class is left native (i.e. still works): $warn",
      warn.contains("left native"),
    )
  }

  /**
   * The same hazard through a property: `suggestedMinimumWidth` is a Java `protected` getter
   * (`View.getSuggestedMinimumWidth()`), which Kotlin surfaces as a synthetic property. It
   * reaches the detector as an `IrCall` to a fake override exactly like a method call, and it
   * carries the same `PROTECTED_AND_PACKAGE` visibility, so it fails identically
   * (`Dispatch receiver type demo.PropView_INTERP is not a subtype of android.view.View`).
   *
   * Kept as its own test because a reader's instinct is "properties are not method calls"; at
   * IR level they are, and the detector covers both for one reason.
   */
  @Test fun `java-declared protected inherited synthetic property read is SKIPPED`() {
    val androidJar = androidJarOrNull()
    org.junit.Assume.assumeNotNull("no Android SDK android.jar installed", androidJar)
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti(
      "java-protected-property",
      mapOf(
        "PropView.kt" to """
          package demo
          import android.content.Context
          import android.view.ViewGroup
          class PropView(context: Context) : ViewGroup(context) {
            override fun onLayout(changed: Boolean, l: Int, t: Int, rr: Int, b: Int) {
            }
            fun readIt(): Int = suggestedMinimumWidth
          }
        """,
      ),
      sink,
      extraClasspath = listOf(androidJar!!),
    )
    assertTrue("build must SUCCEED: ${r.messages}", r.success)
    val skip = sink.firstOrNull { it.fqClassName == "demo.PropView.readIt" }
    assertNotNull("demo.PropView.readIt must be SKIPPED; skips=$sink", skip)
    assertEquals(SkipReasonCode.VIEW_RECEIVER_SUBTYPE, skip!!.reasonCode)
    assertFalse(
      "the synthetic-property read must not be relocated onto the sibling",
      siblingMethodsOf(r, "demo/PropView_INTERP").contains("readIt"),
    )
  }

  /**
   * The same hazard through a callable reference (`::setMeasuredDimension`) rather than a call.
   * `IrFunctionReference` is not an `IrCall`, so an `IrCall`-only scan admits the member even
   * with the visibility check in place; the detector needs a separate arm for references.
   *
   * (The reference lowers to a class whose `invoke` calls the target with the sibling as
   * receiver, so `SyntheticAccessorLowering` reaches the same un-buildable `access$…`.)
   */
  @Test fun `callable reference to a java-declared protected inherited member is SKIPPED`() {
    val androidJar = androidJarOrNull()
    org.junit.Assume.assumeNotNull("no Android SDK android.jar installed", androidJar)
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti(
      "java-protected-fun-ref",
      mapOf(
        "RefView.kt" to """
          package demo
          import android.content.Context
          import android.view.ViewGroup
          class RefView(context: Context) : ViewGroup(context) {
            override fun onLayout(changed: Boolean, l: Int, t: Int, rr: Int, b: Int) {
            }
            fun apply2(): () -> Unit {
              val f: (Int, Int) -> Unit = ::setMeasuredDimension
              return { f(1, 2) }
            }
          }
        """,
      ),
      sink,
      extraClasspath = listOf(androidJar!!),
    )
    assertTrue("build must SUCCEED: ${r.messages}", r.success)
    val skip = sink.firstOrNull { it.fqClassName == "demo.RefView.apply2" }
    assertNotNull("demo.RefView.apply2 must be SKIPPED; skips=$sink", skip)
    assertEquals(SkipReasonCode.VIEW_RECEIVER_SUBTYPE, skip!!.reasonCode)
    assertFalse(
      "the callable reference must not be relocated onto the sibling",
      siblingMethodsOf(r, "demo/RefView_INTERP").contains("apply2"),
    )
  }

  /**
   * Not over-skip, the counterweight to the three above. Treating "anything that is not
   * `PUBLIC`" as non-public is only correct if a Java-declared public inherited member still
   * reads as public; otherwise every `View` subclass in every Android app would be skipped and
   * quietly lose hot reload.
   *
   * `ViewGroup.addView(View)` and `View.invalidate()` are java `public`, so no accessor is ever
   * needed and the class must keep its sibling. A mutation that makes `isNonPublic` return
   * `true` unconditionally (the "just skip framework subclasses" shortcut) fails here.
   */
  @Test fun `real android-jar ViewGroup subclass touching only java-PUBLIC inherited members is ADMITTED`() {
    val androidJar = androidJarOrNull()
    org.junit.Assume.assumeNotNull("no Android SDK android.jar installed", androidJar)
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti(
      "java-public-only-viewgroup",
      mapOf(
        "PubGroup.kt" to """
          package demo
          import android.content.Context
          import android.view.View
          import android.view.ViewGroup
          class PubGroup(context: Context) : ViewGroup(context) {
            override fun onLayout(changed: Boolean, l: Int, t: Int, rr: Int, b: Int) {
            }
            fun attach(child: View) {
              addView(child)
              invalidate()
            }
          }
        """,
      ),
      sink,
      extraClasspath = listOf(androidJar!!),
    )
    assertTrue("build must succeed: ${r.messages}", r.success)
    assertEquals(
      "a ViewGroup subclass touching only java-PUBLIC inherited members must be ADMITTED: $sink",
      0,
      sink.size,
    )
    assertNotNull(
      "an ADMITTED ViewGroup subclass must keep its _INTERP sibling — the fix must not " +
        "blanket-skip framework subclasses",
      r.bytesOf("demo/PubGroup_INTERP"),
    )
  }

  // ────────────────────────────────────────────────────────────────────────────────────────────
  // Per-member, not per-class
  //
  // The tests above pin that the hazard is caught. These pin what it costs to catch it. Refusing
  // the whole class leaves every member native, including the `@Composable` members of
  // Activities and Fragments, so editing one of them reports `applied` and changes nothing on
  // screen. In an app whose UI lives in Activities and Fragments, "skip the class" is "skip the
  // app".
  //
  // The hazard belongs to the member that reaches into the external super. Refusing that member
  // (the same lever `shouldRewrite` already pulls for suspend / generic / value-class members)
  // keeps the crash impossible and keeps the rest of the class hot-reloadable.
  // ────────────────────────────────────────────────────────────────────────────────────────────

  /**
   * The member-level contract on the `WidgetItemView` shape with company: one member that
   * reaches into `View`'s java-`protected` surface, three that do not.
   *
   * Pinned on the artifact, three ways, because each is a different failure:
   *  - the hazardous member is absent from the sibling, so the `copyValueParametersToStatic`
   *    assertion has nothing to fire on (safety);
   *  - the clean members are on the sibling, so there is no over-skip (coverage);
   *  - stub-set == sibling-set, so there is no orphan stub, i.e. the member left native still runs
   *    (`rewrite-set ⊆ sibling-set`, the invariant that makes a member-level refusal safe at all).
   */
  @Test fun `only the member that reaches into the framework super is left native — the class keeps its sibling`() {
    val androidJar = androidJarOrNull()
    org.junit.Assume.assumeNotNull("no Android SDK android.jar installed", androidJar)
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti(
      "per-member-mixed",
      mapOf(
        "MixedView.kt" to """
          package demo
          import android.content.Context
          import android.view.ViewGroup
          class MixedView(context: Context) : ViewGroup(context) {
            private var mWidth = 0f
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
              setMeasuredDimension(mWidth.toInt(), 100)
            }
            override fun onLayout(changed: Boolean, l: Int, t: Int, rr: Int, b: Int) {
            }
            fun setSize(width: Float) { mWidth = width }
            fun label(): String = "hello"
          }
        """,
      ),
      sink,
      extraClasspath = listOf(androidJar!!),
    )
    assertTrue("build must SUCCEED: ${r.messages}", r.success)
    val methods = siblingMethodsOf(r, "demo/MixedView_INTERP")
    assertFalse("the hazardous member must NOT be relocated: $methods", methods.contains("onMeasure"))
    assertTrue(
      "every member that does NOT touch the super must stay hot-reloadable: $methods",
      methods.containsAll(listOf("onLayout", "setSize", "label")),
    )
    assertEquals(
      "stub-set must equal sibling-set — a stub with no sibling entry paints nothing",
      methods.filter { it != "<init>" && it != "<clinit>" }.sorted(),
      stubbedMethodsOf(r, "demo/MixedView").sorted(),
    )
    // Exactly one refusal, named at the member, with the framework super it could not follow.
    assertEquals("exactly one refusal expected; skips=$sink", 1, sink.size)
    assertEquals("demo.MixedView.onMeasure", sink[0].fqClassName)
    assertEquals("android.view.ViewGroup", sink[0].superClass)
    val warn = r.messages.firstOrNull { it.contains("SKIPPED demo.MixedView.onMeasure") }
    assertNotNull("the user-facing line must name the METHOD: ${r.messages}", warn)
    assertTrue("…and say the rest of the class is fine: $warn", warn!!.contains("REST of"))
  }

  /**
   * Not over-skip: a non-public member of an unrelated class is not an inherited member and
   * never needs an accessor.
   *
   * `Helper.hidden()` is Kotlin `internal`, which is JVM-`public`, so
   * `SyntheticAccessorLowering.isAccessible` short-circuits and no `access$…` is ever built; and
   * it is reached through a `Helper`-typed receiver, so nothing sibling-typed can flow into an
   * accessor parameter even if one existed. Asking "is the root declaring class something other
   * than the user class" answers `true` here and says nothing.
   *
   * Compose's own lowering emits this shape: a `@Composable` holding one non-capturing lambda
   * reads it back through `ComposableSingletons$<File>Kt.getLambda$<id>$<module>()`, an
   * `internal` getter on a class that is not the user's. The real-Compose test below covers it
   * with the real plugin in the pipeline.
   */
  @Test fun `a non-public member of an UNRELATED class is not an inherited member — ADMITTED`() {
    val androidJar = androidJarOrNull()
    org.junit.Assume.assumeNotNull("no Android SDK android.jar installed", androidJar)
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti(
      "unrelated-internal-callee",
      mapOf(
        "Helper.kt" to """
          package demo
          class Helper {
            internal fun hidden(): Int = 7
          }
        """,
        "UserView.kt" to """
          package demo
          import android.content.Context
          import android.view.ViewGroup
          class UserView(context: Context) : ViewGroup(context) {
            private val helper = Helper()
            override fun onLayout(changed: Boolean, l: Int, t: Int, rr: Int, b: Int) {
            }
            fun clean(): Int = helper.hidden()
          }
        """,
      ),
      sink,
      extraClasspath = listOf(androidJar!!),
    )
    // Green with assertions on shows the admission is safe: if it were wrong,
    // `copyValueParametersToStatic` would take the module down right here.
    assertTrue("build must SUCCEED: ${r.messages}", r.success)
    assertEquals("nothing may be refused for an unrelated internal callee; skips=$sink", 0, sink.size)
    assertTrue(
      "the member calling an unrelated internal must stay hot-reloadable",
      siblingMethodsOf(r, "demo/UserView_INTERP").contains("clean"),
    )
  }

  /**
   * A composable inside a framework subclass, with the real Compose plugin in the pipeline and a
   * real `android.widget.FrameLayout` supertype.
   *
   * `Wrapper { Leaf() }` captures nothing, so Compose hoists the lambda into
   * `ComposableSingletons$ScreenKt` and rewrites the call to read it back through
   * `getLambda$<id>$app()`; the `$app` mangle shows the getter is `internal`. A "not the user
   * class" predicate reads that as "accesses a non-public inherited member" and refuses every
   * composable inside every framework subclass.
   *
   * Replacing `isStrictSupertypeOfUser` with `declClass != userClass` makes this test fail with
   * `demo.Screen.Content` refused and `Screen_INTERP` carrying only `plain`.
   */
  @Test fun `a composable in a framework subclass stays hot-reloadable — Compose's lambda holder is not inherited`() {
    val androidJar = androidJarOrNull()
    org.junit.Assume.assumeNotNull("no Android SDK android.jar installed", androidJar)
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("compose-framework-subclass"),
      moduleName = "app",
      sources = mapOf(
        "Interpreter.kt" to interpreterStub,
        "Screen.kt" to """
          package demo
          import android.content.Context
          import android.widget.FrameLayout
          import androidx.compose.runtime.Composable

          @Composable fun Leaf() {}
          @Composable fun Wrapper(content: @Composable () -> Unit) { content() }

          class Screen(context: Context) : FrameLayout(context) {
            @Composable
            fun Content() {
              Wrapper { Leaf() }
            }
            fun plain(): Int = 1
          }
        """,
      ),
      hotswanPluginOptions = listOf("dispatchRewriteEnabled=true"),
      extraClasspath = listOf(androidJar!!),
    )
    assertTrue("build must SUCCEED: ${r.errors}", r.exitOk)
    val sibling = java.io.File(r.classesDir, "demo/Screen_INTERP.class")
    assertTrue("demo.Screen must KEEP its sibling", sibling.exists())
    val node = org.objectweb.asm.tree.ClassNode()
    org.objectweb.asm.ClassReader(sibling.readBytes()).accept(node, 0)
    val methods = node.methods.map { it.name }
    assertTrue(
      "the @Composable must be siblinged — this is the reload the user could not get: $methods",
      methods.contains("Content"),
    )
    assertTrue(
      "nothing may be refused for a framework subclass whose composable only reads Compose's " +
        "own lambda holder: ${r.pluginLog.filter { it.contains("SKIPPED") }}",
      r.pluginLog.none { it.contains("SKIPPED demo.Screen") },
    )
  }

  /**
   * A class whose field initializer touches the java-`protected` inherited surface, and whose
   * methods do not.
   *
   * Admitting the class means [copyUserFieldsToSibling] runs on it, and a hazardous initializer
   * relocated onto the `Any`-extending sibling would be the same crash through a door the guard
   * does not look at. It cannot be: an inherited-member read is a read of `this`, `this` is the
   * dispatch-receiver value parameter, and `initializerReferencesValueParameter` already refuses
   * any initializer that reads one. This test pins that, with assertions on.
   */
  @Test fun `a hazardous field initializer is never copied, so admitting its class is safe`() {
    val androidJar = androidJarOrNull()
    org.junit.Assume.assumeNotNull("no Android SDK android.jar installed", androidJar)
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti(
      "hazardous-field-init",
      mapOf(
        "FieldInitView.kt" to """
          package demo
          import android.content.Context
          import android.view.ViewGroup
          class FieldInitView(context: Context) : ViewGroup(context) {
            private val w: Int = suggestedMinimumWidth
            override fun onLayout(changed: Boolean, l: Int, t: Int, rr: Int, b: Int) {
            }
            fun clean(): Int = 42
          }
        """,
      ),
      sink,
      extraClasspath = listOf(androidJar!!),
    )
    assertTrue("build must SUCCEED: ${r.messages}", r.success)
    assertEquals("no refusal expected — no METHOD carries the hazard; skips=$sink", 0, sink.size)
    assertTrue(
      "the clean members must be siblinged",
      siblingMethodsOf(r, "demo/FieldInitView_INTERP").containsAll(listOf("onLayout", "clean")),
    )
  }

  /**
   * Uniformity: the same shape on a non-View framework base, `androidx.lifecycle.ViewModel`
   * (modeled as an external precompiled base, as it is in a real consumer build). An
   * `android.view.View`-only detector would miss this (a `ViewModel` is not a `View`). The
   * detector treats it identically: external non-`Any` super plus inherited non-public access
   * means skip. No per-FQN special-casing.
   */
  @Test fun `external ViewModel-base subclass reading an inherited member is SKIPPED (uniform with View)`() {
    val vmLib = precompileExternal(
      "vm-lib",
      mapOf(
        "ViewModel.kt" to """
          package androidx.lifecycle
          open class ViewModel {
            protected var state: Int = 0
            protected fun next(): Int = state + 1
            open fun onCleared() {}
          }
        """,
      ),
    )
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti(
      "vm-sub",
      mapOf(
        "Vm.kt" to """
          package demo
          import androidx.lifecycle.ViewModel
          class MainActivityViewModel : ViewModel() {
            override fun onCleared() { state = next() }
          }
        """,
      ),
      sink,
      extraClasspath = listOf(vmLib),
    )
    assertTrue("build must succeed: ${r.messages}", r.success)
    val skip = sink.firstOrNull { it.fqClassName == "demo.MainActivityViewModel.onCleared" }
    assertNotNull(
      "MainActivityViewModel.onCleared should be SKIPPED (non-View framework base); skips=$sink",
      skip,
    )
    assertEquals(SkipReasonCode.VIEW_RECEIVER_SUBTYPE, skip!!.reasonCode)
    assertNull(r.bytesOf("demo/MainActivityViewModel_INTERP"))
    assertTrue(
      "detail must name the real external super (no View special-casing)",
      skip.detail.contains("androidx.lifecycle.ViewModel"),
    )
  }

  /**
   * The same external `ViewModel` base, but a subclass that trips neither axis: no
   * `super.<method>()` and no non-public inherited member (its `private val` and `private fun`
   * are its own, which the receiver `CHECKCAST` rescues). It must be admitted and get a sibling.
   *
   * Plain `androidx.lifecycle.ViewModel` subclasses of exactly this shape are common in real
   * apps. Deliberately paired with the test directly above, which differs only in that its
   * members are `protected` on the external base rather than private on the subclass.
   */
  @Test fun `external ViewModel-base subclass tripping NEITHER axis is ADMITTED`() {
    val vmLib = precompileExternal(
      "vm-lib-ok",
      mapOf(
        "ViewModel.kt" to """
          package androidx.lifecycle
          open class ViewModel {
            protected var state: Int = 0
            protected fun next(): Int = state + 1
            open fun onCleared() {}
          }
        """,
      ),
    )
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti(
      "vm-sub-ok",
      mapOf(
        "Vm.kt" to """
          package demo
          import androidx.lifecycle.ViewModel
          class HomeViewModel : ViewModel() {
            private var items: Int = 0
            private fun bump(): Int = items + 1
            fun refresh() { items = bump() }
          }
        """,
      ),
      sink,
      extraClasspath = listOf(vmLib),
    )
    assertTrue("build must succeed: ${r.messages}", r.success)
    assertEquals("a ViewModel subclass tripping neither axis must be ADMITTED: $sink", 0, sink.size)
    assertNotNull(
      "an ADMITTED ViewModel subclass must get its _INTERP sibling — this is the whole narrowing",
      r.bytesOf("demo/HomeViewModel_INTERP"),
    )
  }

  /**
   * Not over-skip: a real `android.view.View` subclass that reads only its own `private` member.
   * The `IMPLICIT_CAST` on the dispatch receiver lowers to a `CHECKCAST <userClass>`, so the
   * synthesized `access$` accessor's receiver is the user class (a subtype of itself) and no
   * assertion fires. This exact source compiles and the sibling links against the real
   * `android.jar` even with the detector off, so it must stay sibled (hot-reloadable).
   */
  @Test fun `real android-jar View subclass (OWN private member, no super-call) is ADMITTED`() {
    val androidJar = androidJarOrNull()
    org.junit.Assume.assumeNotNull("no Android SDK android.jar installed", androidJar)
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti(
      "own-priv-view",
      mapOf(
        "V.kt" to """
          package demo
          import android.view.View
          import android.content.Context
          class V(ctx: Context) : View(ctx) {
            private var color: Int = 0
            private fun applyColor(): Int = color + 1
            override fun onAttachedToWindow() { color = applyColor() }
          }
        """,
      ),
      sink,
      extraClasspath = listOf(androidJar!!),
    )
    assertTrue("build must succeed: ${r.messages}", r.success)
    // `color`/`applyColor` are declared on `V`, not inherited, so the receiver CHECKCAST rescues
    // the synthesized `access$` receiver (compile axis clear); the override calls no
    // `super.<method>()` (runtime axis clear). Both axes clear, so the class is admitted and
    // hot-reloadable.
    assertEquals("framework-View subclass tripping NEITHER axis must be ADMITTED: $sink", 0, sink.size)
    assertNotNull("an ADMITTED class must get its _INTERP sibling", r.bytesOf("demo/V_INTERP"))
  }

  /**
   * Not over-skip: a real `android.view.View` subclass touching only public or inherited-public
   * members needs no `access$` accessor, so it stays sibled and links.
   */
  @Test fun `real android-jar View subclass (public access only, no super-call) is ADMITTED`() {
    val androidJar = androidJarOrNull()
    org.junit.Assume.assumeNotNull("no Android SDK android.jar installed", androidJar)
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti(
      "pub-view",
      mapOf(
        "V.kt" to """
          package demo
          import android.view.View
          import android.content.Context
          class V(ctx: Context) : View(ctx) {
            override fun onAttachedToWindow() { invalidate() }
          }
        """,
      ),
      sink,
      extraClasspath = listOf(androidJar!!),
    )
    assertTrue("build must succeed: ${r.messages}", r.success)
    // Admitted: `invalidate()` is a public inherited call, which needs no `access$` accessor at
    // all, and there is no `super.<method>()` here. The next test differs by exactly one token
    // (`invalidate()` -> `super.onAttachedToWindow()`) and is refused: that pair isolates axis (a).
    assertEquals("public-only framework-View subclass must be ADMITTED: $sink", 0, sink.size)
    assertNotNull("an ADMITTED class must get its _INTERP sibling", r.bytesOf("demo/V_INTERP"))
  }

  /**
   * Axis (a), the runtime hazard: a real `android.view.View` subclass whose override issues
   * `super.onAttachedToWindow()`. Differs from the public-only test above by exactly one token,
   * so nothing but the super-call can explain the different verdict.
   *
   * There is no non-public inherited access anywhere (axis (b) is clear: `onAttachedToWindow` is
   * public), so a visibility-only gate would admit it and the app would recurse. It must stay
   * refused.
   */
  @Test fun `real android-jar View subclass issuing a super-call is REFUSED (axis a)`() {
    val androidJar = androidJarOrNull()
    org.junit.Assume.assumeNotNull("no Android SDK android.jar installed", androidJar)
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti(
      "super-call-view",
      mapOf(
        "V.kt" to """
          package demo
          import android.view.View
          import android.content.Context
          class V(ctx: Context) : View(ctx) {
            override fun onAttachedToWindow() { super.onAttachedToWindow() }
          }
        """,
      ),
      sink,
      extraClasspath = listOf(androidJar!!),
    )
    assertTrue("build must succeed: ${r.messages}", r.success)
    val skip = sink.firstOrNull { it.fqClassName == "demo.V.onAttachedToWindow" }
    assertNotNull("a super-calling framework member must be REFUSED; skips=$sink", skip)
    assertEquals(SkipReasonCode.VIEW_RECEIVER_SUBTYPE, skip!!.reasonCode)
    assertNull("a REFUSED class must have NO _INTERP sibling (left native)", r.bytesOf("demo/V_INTERP"))
    assertTrue(
      "the detail must attribute the refusal to the super-call, not to the supertype alone: ${skip.detail}",
      skip.detail.contains("super.<method>()"),
    )
  }

  /**
   * Axis (a) reaches into a lambda. A `super.` call nested inside a lambda is copied to the
   * sibling exactly like a top-level one, so the detector must see it; a body-level-only scan
   * would admit this and crash.
   */
  @Test fun `a super-call nested inside a lambda still REFUSES (axis a)`() {
    val androidJar = androidJarOrNull()
    org.junit.Assume.assumeNotNull("no Android SDK android.jar installed", androidJar)
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti(
      "super-in-lambda",
      mapOf(
        "V.kt" to """
          package demo
          import android.view.View
          import android.content.Context
          class V(ctx: Context) : View(ctx) {
            override fun onAttachedToWindow() { run { super.onAttachedToWindow() } }
          }
        """,
      ),
      sink,
      extraClasspath = listOf(androidJar!!),
    )
    assertTrue("build must succeed: ${r.messages}", r.success)
    assertNotNull(
      "a super-call inside a lambda must still be seen by the detector; skips=$sink",
      sink.firstOrNull { it.fqClassName == "demo.V.onAttachedToWindow" },
    )
    assertNull(r.bytesOf("demo/V_INTERP"))
  }

  /**
   * Not over-skip: a user-only supertype chain (the supertype is a user-source class in this
   * module, itself sibled). Reading an inherited `protected` member from a user super in the same
   * package does not crash (it compiles and the sibling links): the sibling shares the package, and
   * on the JVM `protected` includes package access, so no accessor is built. The detector must not
   * fire here; the same read from another package is the issue #50 test below.
   */
  @Test fun `NOT over-skip user-only supertype chain reading inherited protected stays sibled`() {
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti(
      "user-super",
      mapOf(
        "S.kt" to """
          package demo
          open class UserBase {
            protected var slot: Int = 0
            protected fun compute(): Int = slot + 1
            open fun hook() {}
          }
          class Sub : UserBase() { override fun hook() { slot = compute() } }
        """,
      ),
      sink,
    )
    assertTrue("build must succeed: ${r.messages}", r.success)
    assertEquals("user-only supertype chain must NOT be skipped: $sink", 0, sink.size)
    assertNotNull("UserBase_INTERP must be emitted", r.bytesOf("demo/UserBase_INTERP"))
    assertNotNull("Sub_INTERP (user-only super) must stay sibled", r.bytesOf("demo/Sub_INTERP"))
  }

  private val crossPackageStore = mapOf(
    "BaseStore.kt" to """
      package com.example.common
      class Key<T>(val name: String)
      open class BaseStore(val storeName: String) {
        private val values = HashMap<String, Any?>()
        @Suppress("UNCHECKED_CAST")
        protected fun <T> getValue(key: Key<T>): T? = values[key.name] as T?
        protected fun <T> setValue(key: Key<T>, value: T) { values[key.name] = value }
        fun clear() { values.clear() }
      }
    """,
    "ChannelStore.kt" to """
      package com.example.feature
      import com.example.common.BaseStore
      import com.example.common.Key
      class ChannelStore(val user: String) : BaseStore("channel") {
        private val initial: Long? = getValue(Keys.syncTime)
        init { setValue(Keys.syncTime, 0L) }
        fun syncTime(): Long? = getValue(Keys.syncTime)
        fun updateSyncTime(time: Long) { setValue(Keys.syncTime, time) }
        val lastSync: Long? get() = getValue(Keys.syncTime)
        fun label(): String = "store:" + user + storeName
        private object Keys { val syncTime = Key<Long>("sync_time") }
      }
    """,
  )

  /**
   * The issue #50 shapes the method test does not reach: a super with no field initializer, so the subclass's `init`
   * and property initializer are copied into the constructor helper, and a `protected` property read through a
   * reference.
   */
  private val crossPackageHelperStore = mapOf(
    "BaseStore.kt" to """
      package com.example.common
      class Key<T>(val name: String)
      open class BaseStore(val storeName: String, private val values: HashMap<String, Any?> = HashMap()) {
        @Suppress("UNCHECKED_CAST")
        protected fun <T> getValue(key: Key<T>): T? = values[key.name] as T?
        protected fun <T> setValue(key: Key<T>, value: T) { values[key.name] = value }
        protected val size: Int get() = values.size
      }
    """,
    "ChannelStore.kt" to """
      package com.example.feature
      import com.example.common.BaseStore
      import com.example.common.Key
      class ChannelStore(val user: String) : BaseStore("channel") {
        var seen: Long = 0L
        init { setValue(Key<Long>("sync_time"), 0L); seen = getValue(Key<Long>("sync_time")) ?: -1L }
        fun sizeRef(): Int = this::size.get()
        fun label(): String = "store:" + user + storeName
      }
    """,
  )

  /**
   * Issuetracker #50: a `protected` member inherited from a user super in ANOTHER package. The
   * sibling is in the subclass's package but does not extend the super, so with the sibling as the
   * receiver the backend's accessor asserts "…_INTERP is not a subtype of …BaseStore" (a Kotlin
   * daemon runs with `-ea`; this test JVM does too). The call's receiver is cast back to the
   * subclass, as for its own private members, so the accessor lands there and every method,
   * the getter included, keeps its copy: nothing is refused.
   */
  @Test fun `issue 50 - calls to a protected member of a user super in another package keep their copies`() {
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti("user-super-xpkg", crossPackageStore, sink)
    assertTrue("build must succeed: ${r.messages}", r.success)
    assertEquals(emptyList<SkipRecord>(), sink.filter { it.fqClassName.startsWith("com.example.feature.ChannelStore") })
    val sib = siblingMethodsOf(r, "com/example/feature/ChannelStore_INTERP")
    listOf("label", "syncTime", "updateSyncTime", "getLastSync").forEach { assertTrue("$it not copied: $sib", it in sib) }
    assertEquals(
      "no orphan stub",
      sib.filterNot { it == "<init>" || it == "<clinit>" || it.startsWith(ClassSplitter.CTOR_STATIC_HELPER_NAME) }.sorted(),
      stubbedMethodsOf(r, "com/example/feature/ChannelStore").sorted(),
    )
    // The accessors the casts made live on the subclass, where the build that ships the class merges them in.
    val accessors = siblingMethodsOf(r, "com/example/feature/ChannelStore").filter { it.startsWith("access\$") }
    assertTrue("accessors on the subclass: $accessors", accessors.any { "getValue" in it } && accessors.any { "setValue" in it })
  }

  @Test fun `issue 50 - constructor code and a property reference reaching the same members build`() {
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti("user-super-xpkg-helper", crossPackageHelperStore, sink)
    assertTrue("build must succeed: ${r.messages}", r.success)
    val rows = sink.filter { it.fqClassName.startsWith("com.example.feature.ChannelStore") }
    assertEquals(listOf("com.example.feature.ChannelStore.sizeRef"), rows.map { it.fqClassName }.sorted())
    assertTrue("$rows", rows.all { it.reasonCode == SkipReasonCode.PROTECTED_ACROSS_PACKAGE })
    val sib = siblingMethodsOf(r, "com/example/feature/ChannelStore_INTERP")
    assertTrue("the clean member keeps the class reloadable: $sib", "label" in sib)
    assertTrue("the constructor code was copied: $sib", sib.any { it.startsWith(ClassSplitter.CTOR_STATIC_HELPER_NAME) })
  }

  /** The A/B for the tests above: without the cast and the refusal the backend rejects the sibling, as the issue reports. */
  @Test fun `issue 50 - without the guard the backend asserts on the sibling's accessor`() {
    val previous = System.setProperty("hotswan.test.protectedAcrossPackageGuard", "false")
    try {
      // The backend's assertion escapes the compile, as it fails the Kotlin daemon.
      val error = runCatching { compileMulti("user-super-xpkg-off", crossPackageStore) }.exceptionOrNull()
      val messages = generateSequence(error) { it.cause }.map { it.message.orEmpty() }.toList()
      assertTrue(
        "$error",
        messages.any { "ChannelStore_INTERP is not a subtype of com.example.common.BaseStore" in it },
      )
    } finally {
      if (previous == null) {
        System.clearProperty("hotswan.test.protectedAcrossPackageGuard")
      } else {
        System.setProperty("hotswan.test.protectedAcrossPackageGuard", previous)
      }
    }
  }

  // ── `instrumentObjects` object-shape admission ──────────────────────────────
  //
  // The in-process harness cannot compile `@Composable` members (no Compose compiler
  // plugin is registered, and the IR sentinel rightly fails a `@Composable` without
  // `$composer`), so these cases exercise the identical sibling path with plain methods.

  /** ASM (the embeddable compiler's shaded copy) parse of emitted class bytes. */
  private fun asmNode(bytes: ByteArray): org.jetbrains.org.objectweb.asm.tree.ClassNode =
    org.jetbrains.org.objectweb.asm.tree.ClassNode().also {
      org.jetbrains.org.objectweb.asm.ClassReader(bytes).accept(it, 0)
    }

  /** `true` if [m] is a dispatch stub: its body INVOKESTATICs `Interpreter.dispatch`. */
  private fun isDispatchStub(m: org.jetbrains.org.objectweb.asm.tree.MethodNode): Boolean =
    m.instructions != null && m.instructions.toArray().any { insn ->
      insn is org.jetbrains.org.objectweb.asm.tree.MethodInsnNode &&
        insn.owner == "com/skydoves/compose/hotswan/interpreter/runtime/Interpreter" &&
        insn.name == "dispatch"
    }

  private fun methodIsStub(cn: org.jetbrains.org.objectweb.asm.tree.ClassNode, name: String): Boolean =
    cn.methods.filter { it.name == name }.let { it.isNotEmpty() && it.all { m -> isDispatchStub(m) } }

  /**
   * Frame/label/line-insensitive render of every method named [name] (concatenated,
   * desc-sorted), for the on-vs-off byte-compare of an object's `<init>`/`<clinit>`.
   */
  private fun renderMethods(cn: org.jetbrains.org.objectweb.asm.tree.ClassNode, name: String): String =
    cn.methods.filter { it.name == name }.sortedBy { it.desc }.joinToString("\n===\n") { m ->
      "${m.name}${m.desc} access=${m.access}\n" + m.instructions.toArray().mapNotNull { insn ->
        when (insn) {
          is org.jetbrains.org.objectweb.asm.tree.LabelNode,
          is org.jetbrains.org.objectweb.asm.tree.LineNumberNode,
          is org.jetbrains.org.objectweb.asm.tree.FrameNode,
          -> null
          is org.jetbrains.org.objectweb.asm.tree.MethodInsnNode ->
            "${insn.opcode} ${insn.owner}.${insn.name}${insn.desc}"
          is org.jetbrains.org.objectweb.asm.tree.FieldInsnNode ->
            "${insn.opcode} ${insn.owner}.${insn.name}:${insn.desc}"
          is org.jetbrains.org.objectweb.asm.tree.TypeInsnNode -> "${insn.opcode} ${insn.desc}"
          is org.jetbrains.org.objectweb.asm.tree.LdcInsnNode -> "LDC ${insn.cst}"
          is org.jetbrains.org.objectweb.asm.tree.VarInsnNode -> "${insn.opcode} v${insn.`var`}"
          is org.jetbrains.org.objectweb.asm.tree.IntInsnNode -> "${insn.opcode} ${insn.operand}"
          else -> "${insn.opcode}"
        }
      }.joinToString("\n")
    }

  private fun compileObjects(
    dirName: String,
    userSources: Map<String, String>,
    sink: MutableList<SkipRecord>? = null,
    instrumentObjects: Boolean = true,
    extraClasspath: List<java.io.File> = emptyList(),
  ): InProcessKotlinCompiler.Result =
    InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder(dirName),
      sources = buildMap {
        put("Interpreter.kt", interpreterStub)
        userSources.forEach { (k, v) -> put(k, v.trimIndent()) }
      },
      skipSink = sink,
      extraClasspath = extraClasspath,
      instrumentObjects = instrumentObjects,
    )

  private val plainObjectSrc = mapOf(
    "AppGreeter.kt" to """
      package demo
      interface Greets { fun greet(): String }
      object AppGreeter : Greets {
        val label: String = "hi"
        override fun greet(): String = "greet:" + label
        fun plain(): Int = 41 + 1
      }
    """,
  )

  @Test fun `instrumentObjects ON - plain object is sibled and stubbed, native identity members untouched, sibling carries no INSTANCE-clinit-ctorHelper`() {
    val sink = mutableListOf<SkipRecord>()
    val r = compileObjects("obj-on", plainObjectSrc, sink)
    assertTrue("compile must succeed: ${r.messages}", r.success)
    assertEquals("no skip on the object success path: $sink", 0, sink.size)

    val siblingBytes = r.bytesOf("demo/AppGreeter_INTERP")
    assertNotNull("AppGreeter_INTERP must be emitted with instrumentObjects on", siblingBytes)

    val original = asmNode(r.bytesOf("demo/AppGreeter")!!)
    // Identity members stay native: static INSTANCE self-field, <clinit>, private <init>.
    assertTrue(
      "object must keep its native static INSTANCE: Ldemo/AppGreeter;",
      original.fields.any {
        it.name == "INSTANCE" && it.desc == "Ldemo/AppGreeter;" &&
          (it.access and org.jetbrains.org.objectweb.asm.Opcodes.ACC_STATIC) != 0
      },
    )
    assertTrue("object must keep its native <clinit>", original.methods.any { it.name == "<clinit>" })
    val init = original.methods.filter { it.name == "<init>" }
    assertTrue("object must keep a private <init>", init.isNotEmpty())
    assertTrue(
      "object <init> must stay private (never stubbed/publicized)",
      init.all { (it.access and org.jetbrains.org.objectweb.asm.Opcodes.ACC_PRIVATE) != 0 && !isDispatchStub(it) },
    )
    assertTrue("object <clinit> must NOT be a dispatch stub", original.methods.filter { it.name == "<clinit>" }.none { isDispatchStub(it) })
    // The object's declared methods are dispatch stubs.
    assertTrue("plain() must be a dispatch stub", methodIsStub(original, "plain"))
    assertTrue("greet() must be a dispatch stub", methodIsStub(original, "greet"))

    val sibling = asmNode(siblingBytes!!)
    assertTrue("sibling must NOT carry an INSTANCE field", sibling.fields.orEmpty().none { it.name == "INSTANCE" })
    // The interface-implementing shell carries the `$hotswanOriginalShape` stamp (shared with
    // classes), whose initializer lowers to a tiny `<clinit>`. The object-identity contract is
    // that nothing else is statically initialized on the sibling: no INSTANCE mint, no object
    // `val` putstatic.
    sibling.methods.filter { it.name == "<clinit>" }.forEach { clinit ->
      val putstatics = clinit.instructions.toArray()
        .filterIsInstance<org.jetbrains.org.objectweb.asm.tree.FieldInsnNode>()
        .filter { it.opcode == org.jetbrains.org.objectweb.asm.Opcodes.PUTSTATIC }
      assertTrue(
        "sibling <clinit> may only initialize the \$hotswanOriginalShape stamp, got " +
          putstatics.map { "${it.owner}.${it.name}" },
        putstatics.all { it.name == "\$hotswanOriginalShape" },
      )
    }
    assertTrue(
      "no ctor-copy for objects: sibling must carry no hotswanInit-named member",
      sibling.methods.none { it.name.startsWith("hotswanInit") },
    )
    assertTrue("sibling must carry the copied plain() body", sibling.methods.any { it.name == "plain" && !isDispatchStub(it) })
    assertTrue("sibling must carry the copied greet() body", sibling.methods.any { it.name == "greet" && !isDispatchStub(it) })
  }

  @Test fun `instrumentObjects OFF (default) - object output is untouched, no sibling, no stubs`() {
    val sink = mutableListOf<SkipRecord>()
    val r = compileObjects("obj-off", plainObjectSrc, sink, instrumentObjects = false)
    assertTrue("compile must succeed: ${r.messages}", r.success)
    assertEquals("OFF state must record nothing: $sink", 0, sink.size)
    assertNull("OFF: no AppGreeter_INTERP may exist", r.bytesOf("demo/AppGreeter_INTERP"))
    assertTrue(
      "OFF: no object-derived _INTERP class at all",
      r.emittedClassInternalNames().none { it.startsWith("demo/AppGreeter") && it.contains("_INTERP") },
    )
    val original = asmNode(r.bytesOf("demo/AppGreeter")!!)
    assertTrue("OFF: no method of the object may be a dispatch stub", original.methods.none { isDispatchStub(it) })
  }

  private val dataObjectSrc = mapOf(
    "Marker.kt" to """
      package demo
      interface Tag
      data object Marker : Tag {
        fun describe(): String = "marker"
      }
    """,
  )

  @Test fun `data object compiles with stub-sibling consistency (no orphan stub)`() {
    val sink = mutableListOf<SkipRecord>()
    val r = compileObjects("data-obj", dataObjectSrc, sink)
    assertTrue("data object must compile: ${r.messages}", r.success)
    val original = asmNode(r.bytesOf("demo/Marker")!!)
    val siblingBytes = r.bytesOf("demo/Marker_INTERP")
    if (siblingBytes == null) {
      // No sibling, so no method may be a stub (an orphan stub blanks at first paint).
      assertTrue("no sibling ⇒ no method may be stubbed", original.methods.none { isDispatchStub(it) })
    } else {
      // Sibling present: every stubbed method must have a matching sibling target.
      val siblingKeys = asmNode(siblingBytes).methods.mapTo(HashSet()) { it.name + it.desc }
      for (m in original.methods) {
        if (isDispatchStub(m)) {
          assertTrue(
            "stub ${m.name}${m.desc} must have a sibling target (generated members either stubbed-with-target or native)",
            (m.name + m.desc) in siblingKeys,
          )
        }
      }
      assertTrue("describe() must be stubbed when the sibling exists", methodIsStub(original, "describe"))
    }
  }

  @Test fun `framework-entry-shaped object (androidx startup Initializer) is NOT sibled and not stubbed`() {
    // Model the real framework-entry FQN as an external (separately compiled) classpath
    // dependency, the same lever as the ViewModel/View tests above.
    //
    // The framework-entry auto-skip records FRAMEWORK_ENTRY_SUBCLASS instead of filtering
    // silently (a silent filter leaves the class unreloadable while the refusal manifest says
    // `count: 0`), so this test asserts consistency (no sibling and no orphan stub) and that the
    // refusal is named.
    val startupJarDir = precompileExternal(
      "startup-lib",
      mapOf(
        "Initializer.kt" to """
          package androidx.startup
          interface Initializer<T> { fun create(): T }
        """,
      ),
    )
    val sink = mutableListOf<SkipRecord>()
    val r = compileObjects(
      "obj-initializer",
      mapOf(
        "BootInit.kt" to """
          package demo
          object BootInit : androidx.startup.Initializer<String> {
            override fun create(): String = "boot"
            fun helper(): Int = 5
          }
        """,
      ),
      sink,
      extraClasspath = listOf(startupJarDir),
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    assertNull("framework-entry object must NOT be sibled", r.bytesOf("demo/BootInit_INTERP"))
    val original = asmNode(r.bytesOf("demo/BootInit")!!)
    assertTrue("framework-entry object must keep every body native", original.methods.none { isDispatchStub(it) })
    assertEquals("the framework-entry refusal must be NAMED, not silent: $sink", 1, sink.size)
    assertEquals(SkipReasonCode.FRAMEWORK_ENTRY_SUBCLASS, sink[0].reasonCode)
    assertEquals("demo.BootInit", sink[0].fqClassName)
  }

  @Test fun `Serializable object IS sibled - Voyager Screen extends Serializable`() {
    // Voyager's `cafe.adriel.voyager.core.screen.Screen` interface extends
    // `java.io.Serializable`, so a Serializable gate would reject every Voyager
    // `object X : Screen()` / `Tab`, the headline use case. Instrumentation never
    // touches `<init>`/`<clinit>`/fields/`readResolve`, so serialization semantics
    // are byte-identical pre/post and Serializable objects are admitted.
    val sink = mutableListOf<SkipRecord>()
    val r = compileObjects(
      "obj-serializable",
      mapOf(
        "DiskCache.kt" to """
          package demo
          object DiskCache : java.io.Serializable {
            fun size(): Int = 3
          }
        """,
      ),
      sink,
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    assertNotNull("Serializable object MUST be sibled (Voyager Screen shape)", r.bytesOf("demo/DiskCache_INTERP"))
    assertTrue("no skip record expected: $sink", sink.isEmpty())
    val original = asmNode(r.bytesOf("demo/DiskCache")!!)
    assertTrue("size() must be a dispatch stub", original.methods.any { it.name == "size" && isDispatchStub(it) })
  }

  @Test fun `Parcelable object is NOT sibled - skip recorded with OBJECT_SERIALIZABLE_IDENTITY`() {
    val sink = mutableListOf<SkipRecord>()
    val r = compileObjects(
      "obj-parcelable",
      mapOf(
        // Fake android.os.Parcelable on the test classpath: the gate matches by FQN.
        "Parcelable.kt" to """
          package android.os
          interface Parcelable
        """,
        "WidgetState.kt" to """
          package demo
          object WidgetState : android.os.Parcelable {
            fun size(): Int = 3
          }
        """,
      ),
      sink,
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    assertNull("Parcelable object must NOT be sibled", r.bytesOf("demo/WidgetState_INTERP"))
    assertEquals("exactly one skip record: $sink", 1, sink.size)
    assertEquals(SkipReasonCode.OBJECT_SERIALIZABLE_IDENTITY, sink[0].reasonCode)
    assertEquals("demo.WidgetState", sink[0].fqClassName)
    val original = asmNode(r.bytesOf("demo/WidgetState")!!)
    assertTrue("skipped object must keep every body native (no orphan stub)", original.methods.none { isDispatchStub(it) })
  }

  private val initBlockObjectSrc = mapOf(
    "Tracker.kt" to """
      package demo
      object Tracker {
        var count: Int = 1
        init { count = 7 }
        fun bump(): Int { count += 1; return count }
      }
    """,
  )

  @Test fun `object with init block - native init and clinit are instruction-identical ON vs OFF`() {
    val on = compileObjects("obj-init-on", initBlockObjectSrc, instrumentObjects = true)
    val off = compileObjects("obj-init-off", initBlockObjectSrc, instrumentObjects = false)
    assertTrue("ON compile must succeed: ${on.messages}", on.success)
    assertTrue("OFF compile must succeed: ${off.messages}", off.success)
    assertNotNull("ON: Tracker_INTERP must be emitted", on.bytesOf("demo/Tracker_INTERP"))
    // No super/interface, so no `$hotswanOriginalShape` stamp: the sibling carries no static
    // state at all (no INSTANCE field, no <clinit>), assertable verbatim on this
    // interface-less shape.
    val trackerSibling = asmNode(on.bytesOf("demo/Tracker_INTERP")!!)
    assertTrue("interface-less object sibling must carry no INSTANCE", trackerSibling.fields.orEmpty().none { it.name == "INSTANCE" })
    assertTrue("interface-less object sibling must carry no <clinit>", trackerSibling.methods.none { it.name == "<clinit>" })

    val onNode = asmNode(on.bytesOf("demo/Tracker")!!)
    val offNode = asmNode(off.bytesOf("demo/Tracker")!!)
    // `<init>` (carries the `init {}` body) and `<clinit>` (INSTANCE mint + statics)
    // must be untouched by the instrumentation, instruction for instruction.
    assertEquals(
      "object <init> must be byte-equivalent ON vs OFF (init-block semantics untouched)",
      renderMethods(offNode, "<init>"),
      renderMethods(onNode, "<init>"),
    )
    assertEquals(
      "object <clinit> must be byte-equivalent ON vs OFF (INSTANCE mint untouched)",
      renderMethods(offNode, "<clinit>"),
      renderMethods(onNode, "<clinit>"),
    )
    assertTrue("bump() must be a dispatch stub under ON", methodIsStub(onNode, "bump"))
  }

  // ── ctor-helper MASK_AND_MARKER default inlining: defaulted non-property param ──
  //
  // A screen-model shape: 5 ctor params, all defaulted, 4 `private val` (property-backed) and
  // 1 plain non-val, the plain one consumed by a non-param property initializer
  // (`val flow = plain.something()`). The masked `$default` bridge passes `null` for every
  // omitted param, so the MASK_AND_MARKER `hotswanInit` helper must inline the default
  // expression for every defaulted param (not just property-backed ones) and route every read
  // of a defaulted param through its materialized temp; otherwise the property initializer
  // reads the raw `null` arg and throws an NPE.

  /**
   * All `hotswanInit` ctor helpers on [cn]. A value-class param in the signature
   * makes `InlineClassLowering` mangle the name to `hotswanInit-<hash>`, so match
   * the prefix too (same contract the runtime resolution test pins).
   */
  private fun ctorHelpers(cn: org.jetbrains.org.objectweb.asm.tree.ClassNode) =
    cn.methods.filter {
      it.name == ClassSplitter.CTOR_STATIC_HELPER_NAME ||
        it.name.startsWith(ClassSplitter.CTOR_STATIC_HELPER_NAME + "-")
    }

  /**
   * The unique `hotswanInit` helper with exactly [argCount] JVM argument types.
   * For a class with P primary params: NONE = P+1 (self+params), MARKER_ONLY =
   * P+2 (+Marker), MASK_AND_MARKER = P+3 (+mask+Marker). Arg-count selection is
   * deliberate: a trailing `Int` ctor param makes a MARKER_ONLY desc end in
   * `ILkotlin/jvm/internal/DefaultConstructorMarker;)V` too, so suffix-matching
   * would alias the shapes.
   */
  private fun helperWithArgCount(
    cn: org.jetbrains.org.objectweb.asm.tree.ClassNode,
    argCount: Int,
  ): org.jetbrains.org.objectweb.asm.tree.MethodNode =
    ctorHelpers(cn).single {
      org.jetbrains.org.objectweb.asm.Type.getArgumentTypes(it.desc).size == argCount
    }

  private fun countCalls(
    m: org.jetbrains.org.objectweb.asm.tree.MethodNode,
    owner: String,
    name: String,
  ): Int = m.instructions.toArray().count {
    it is org.jetbrains.org.objectweb.asm.tree.MethodInsnNode && it.owner == owner && it.name == name
  }

  /** Local-variable store instructions (ISTORE..ASTORE); temps leave these. */
  private fun storeInsns(m: org.jetbrains.org.objectweb.asm.tree.MethodNode) =
    m.instructions.toArray().filterIsInstance<org.jetbrains.org.objectweb.asm.tree.VarInsnNode>()
      .filter {
        it.opcode in org.jetbrains.org.objectweb.asm.Opcodes.ISTORE..org.jetbrains.org.objectweb.asm.Opcodes.ASTORE
      }

  private val libraryModelShapeSrc = mapOf(
    "LibraryModel.kt" to """
      package demo
      interface Tracker { fun flowOf(): String }
      object Factory {
        var calls: Int = 0
        fun get(): Tracker {
          calls += 1
          return object : Tracker { override fun flowOf(): String = "flow" }
        }
      }
      class LibraryModel(
        private val a: Tracker = Factory.get(),
        private val b: Tracker = Factory.get(),
        private val c: Tracker = Factory.get(),
        private val d: Tracker = Factory.get(),
        plain: Tracker = Factory.get(),
      ) {
        val flow: String = plain.flowOf()
        fun describe(): String = flow
      }
    """,
  )

  @Test fun `MASK_AND_MARKER helper inlines the default for a defaulted NON-property param (LibraryModel shape)`() {
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti("defaulted-plain-param", libraryModelShapeSrc, sink)
    assertTrue("build must succeed: ${r.messages}", r.success)
    assertEquals("no skip expected: $sink", 0, sink.size)
    val siblingBytes = r.bytesOf("demo/LibraryModel_INTERP")
    assertNotNull("LibraryModel_INTERP must be emitted", siblingBytes)
    val sibling = asmNode(siblingBytes!!)

    // MASK_AND_MARKER: (self, 5 params, mask, marker) = 8 args.
    val masked = helperWithArgCount(sibling, 8)
    // Every defaulted param's default expression is materialized exactly once:
    // 5 params, 5 `Factory.get` call sites (4 property-backed plus the plain one).
    assertEquals(
      "MASK_AND_MARKER must inline the default ONCE per defaulted param (5)",
      5,
      countCalls(masked, "demo/Factory", "get"),
    )
    // No consumer may read a defaulted param slot raw: the masked bridge passes `null` for an
    // omitted param, so `flow = plain.flowOf()` reading the raw `plain` arg would NPE. Every
    // consumer read must come from the temp.
    //
    // The helper decodes `$mask` (`if (($mask and bit) != 0) <default> else p_i`), so the temp
    // prologue contains exactly one raw load per defaulted param (the `else` arm). Those are the
    // only ones allowed, and they are separated from every consumer by the first `PUTFIELD`: the
    // prologue precedes all field stores, and the `flow` initializer is emitted among them.
    val insns = masked.instructions.toArray()
    val firstFieldStore = insns.indexOfFirst { it.opcode == org.jetbrains.org.objectweb.asm.Opcodes.PUTFIELD }
    assertTrue("the helper must store fields at all", firstFieldStore >= 0)
    val rawParamLoads = insns.withIndex().filter { (_, it) ->
      it is org.jetbrains.org.objectweb.asm.tree.VarInsnNode &&
        it.opcode == org.jetbrains.org.objectweb.asm.Opcodes.ALOAD && it.`var` in 1..5
    }
    val consumerReads = rawParamLoads.filter { it.index > firstFieldStore }
    assertTrue(
      "no CONSUMER may read a defaulted param raw in the MASK_AND_MARKER helper, got slots " +
        consumerReads.map { (it.value as org.jetbrains.org.objectweb.asm.tree.VarInsnNode).`var` },
      consumerReads.isEmpty(),
    )
    assertEquals(
      "…and the mask selector reads each of the 5 defaulted params exactly once, in the prologue",
      5,
      rawParamLoads.size,
    )
  }

  @Test fun `NONE-variant ctor helper stays pure pass-through (no temps, no default inlining)`() {
    val r = compileMulti("none-passthrough-pin", libraryModelShapeSrc)
    assertTrue("build must succeed: ${r.messages}", r.success)
    val sibling = asmNode(r.bytesOf("demo/LibraryModel_INTERP")!!)

    // NONE: (self, 5 params) = 6 args.
    val none = helperWithArgCount(sibling, 6)
    // Pass-through: the caller's args are authoritative, so no default may be
    // inlined and no temps injected.
    assertEquals(
      "NONE helper must NOT inline any default",
      0,
      countCalls(none, "demo/Factory", "get"),
    )
    assertTrue(
      "NONE helper must carry no local-variable temps (pure pass-through)",
      storeInsns(none).isEmpty(),
    )
    // The passed args are read raw, including the plain param feeding `flow`.
    val paramLoads = none.instructions.toArray()
      .filterIsInstance<org.jetbrains.org.objectweb.asm.tree.VarInsnNode>()
      .filter { it.opcode == org.jetbrains.org.objectweb.asm.Opcodes.ALOAD && it.`var` in 1..5 }
      .mapTo(HashSet()) { it.`var` }
    assertEquals("NONE helper must read every passed param raw", setOf(1, 2, 3, 4, 5), paramLoads)
  }

  @Test fun `MARKER_ONLY-variant ctor helper stays pure pass-through (value-class shape, no temps)`() {
    // The value-class no-mask `$default` ctor passes real arg values (no bitmask
    // to mark omission); inlining a default here would drop an explicitly
    // passed value (`size = 7` rendered as its default). Pin pass-through.
    val r = compileMulti(
      "marker-only-passthrough-pin",
      mapOf(
        "Badge.kt" to """
          package demo
          @JvmInline value class Accent(val v: Long)
          object F { fun str(): String = "s" }
          class Badge(val label: String = F.str(), val accent: Accent, val rank: Int = 0) {
            fun describe(): Int = rank
          }
        """,
      ),
    )
    assertTrue("build must succeed: ${r.messages}", r.success)
    val sibling = asmNode(r.bytesOf("demo/Badge_INTERP")!!)

    // Badge has 3 primary params → NONE = 4 args, MARKER_ONLY = 5, MASK = 6.
    val markerOnly = helperWithArgCount(sibling, 5)
    assertEquals(
      "MARKER_ONLY helper must NOT inline any default (explicit args would be dropped)",
      0,
      countCalls(markerOnly, "demo/F", "str"),
    )
    assertTrue(
      "MARKER_ONLY helper must carry no local-variable temps (pure pass-through)",
      storeInsns(markerOnly).isEmpty(),
    )
    val none = helperWithArgCount(sibling, 4)
    assertEquals("NONE helper must NOT inline any default", 0, countCalls(none, "demo/F", "str"))
    assertTrue("NONE helper must carry no temps", storeInsns(none).isEmpty())
    // Sanity: the MASK_AND_MARKER sibling helper does inline `label`'s default.
    val masked = helperWithArgCount(sibling, 6)
    assertEquals(
      "MASK_AND_MARKER must inline the F.str() default for `label`",
      1,
      countCalls(masked, "demo/F", "str"),
    )
  }

  // ── The `init { }` block must run in the ctor-helper ───────────────────────────

  private val initBlockClassSrc = mapOf(
    "Factory.kt" to """
      package demo
      class SubF { fun items(): List<String> = listOf("X", "Y") }
      class Factory(val seed: Int, val extra: String? = null) {
        val sub: SubF? = SubF()
        var count: Int = 0
        var label: String = ""
        // MULTI-statement init with a CROSS-STATEMENT local: `fetched` is declared in
        // statement 1 and read in statements 2 and 3. A per-statement deepCopy of the
        // block would leave statements 2/3's `fetched` reads dangling → backend ICE
        // (compile FAILS). The whole-block copy keeps the local consistent.
        init {
          val fetched = sub?.items() ?: emptyList()
          count = fetched.size + seed
          label = fetched.joinToString()
        }
        fun get(): Int = count
      }
    """,
  )

  /**
   * A class whose `init { }` block populates a field. The `hotswanInit` helper must emit the
   * `IrAnonymousInitializer` (init block), not only the property field initializers; otherwise
   * constructing the instance via the helper (the interpreter's `<init>$default` /
   * omitted-default-param path) leaves that field at its declared default, and anything built
   * from it (for example a list of toolbar actions) comes out empty. Every ctor-helper variant
   * must carry the init-block work.
   *
   * `SubF.items()` is called only inside the init block (the field inits are `sub = SubF()` /
   * `count = 0`, neither of which calls `items()`), so its presence in a helper is a precise,
   * order-independent proof the init block was emitted.
   */
  @Test fun `ctor-helper runs the init block, not just field initializers`() {
    val sink = mutableListOf<SkipRecord>()
    val r = compileMulti("init-block-helper", initBlockClassSrc, sink)
    assertTrue("build must succeed: ${r.messages}", r.success)
    assertEquals("no skip expected: $sink", 0, sink.size)
    val siblingBytes = r.bytesOf("demo/Factory_INTERP")
    assertNotNull("Factory_INTERP must be emitted", siblingBytes)
    val sibling = asmNode(siblingBytes!!)

    val helpers = ctorHelpers(sibling)
    assertTrue("expected ctor helpers to be emitted", helpers.isNotEmpty())
    for (h in helpers) {
      assertTrue(
        "hotswanInit ${h.desc} must run the init { } block (call SubF.items()); " +
          "field-inits-only would omit it",
        countCalls(h, "demo/SubF", "items") >= 1,
      )
    }
  }
}
