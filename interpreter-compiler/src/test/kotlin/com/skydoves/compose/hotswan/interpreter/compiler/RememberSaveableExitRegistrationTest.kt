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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The registrar half of the `rememberSaveable` arg-forwarding value EXIT.
 *
 * `var x by rememberSaveable { mutableStateOf(...) }` is one of the most common `DELEGATED_LOCAL` blockers in
 * real apps. The invoker calls the real `rememberSaveable` (inputs vararg empty, `saver`/`key` `$default`-masked,
 * `init` = args[0]), so the full saveable semantics (registry registration, `performSave`, the state-file flows)
 * are native.
 *
 * ### The bytecode-parity oracle
 * The dangerous part of the invoker is the `$default` word: `saver`/`key` mask at source indices 1 and 2 because
 * the `vararg inputs` occupies index 0 without taking a bit. Getting that offset wrong makes the callee read a
 * dead placeholder as its saver, a runtime crash or silent garbage invisible to any registration-count assertion.
 * The oracle: the fixture itself contains `var x by rememberSaveable { mutableStateOf(0) }`, so the Kotlin+Compose
 * compiler emits its own lowered call of the same shape in the same compile. The test asserts the generated
 * registrar's constant pool references `rememberSaveable` with the identical method descriptor the fixture's
 * compiled call site uses: the compiler's own lowering as ground truth for the slot layout. (The mask value itself
 * is exercised on a live composer only on a device.)
 */
class RememberSaveableExitRegistrationTest {

  @get:Rule val tmp = TemporaryFolder()

  /** The rememberSaveable exit id contract, re-derived verbatim from the producer's `rememberSaveableExitId`. */
  private val rememberSaveableExitId =
    "androidx.compose.runtime.saveable.rememberSaveable(kotlin.Function0)".hashCode()
  private val rememberSaveable2ExitId =
    "androidx.compose.runtime.saveable.rememberSaveable(kotlin.Function0,#2)".hashCode()
  private val rememberSaveableHsaverExitId =
    "androidx.compose.runtime.saveable.rememberSaveable(kotlin.Function0,#hsaver)".hashCode()
  private val moodSaverBundleId =
    "com.skydoves.compose.hotswan.ios.hotswanEnumStateSaver(demo.Mood)".hashCode()

  private val recordingRuntimeStub: Map<String, String> =
    RealComposeK2Compiler.hotswanRuntimeStub.mapValues { (_, text) ->
      text.replace(
        "fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Any?) {}",
        "@JvmField val registered: LinkedHashMap<Int, Any> = LinkedHashMap()\n" +
          "        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Any?) { registered[id] = invoker }",
      )
    }.also { patched ->
      assertNotEquals(
        "the recording swap must actually patch `HotSwanValueExitRegistry.register`",
        RealComposeK2Compiler.hotswanRuntimeStub,
        patched,
      )
    }

  /**
   * The saveable package is declared as fixture source mirroring the real declarations (fq names + the exact
   * param structure `[vararg inputs, saver = default, key = default, init]`), so the pinned ids are the real-world
   * contract ints. It has to be source rather than the runtime-saveable jar because a JVM-jar dependency
   * `@Composable` resolves in its unlowered metadata shape (no `$composer`), so the registrar's pool would never
   * see a lowered candidate in this harness; on the real KN leg the klib call-site symbol is lowered, which the
   * structural resolver then verifies.
   */
  private val saveableStub = """
    package androidx.compose.runtime.saveable

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.remember

    interface Saver<Original, Saveable : Any>
    private object AutoSaver : Saver<Any?, Any>
    @Suppress("UNCHECKED_CAST")
    fun <T> autoSaver(): Saver<T, Any> = AutoSaver as Saver<T, Any>

    @Composable
    fun <T : Any> rememberSaveable(
      vararg inputs: Any?,
      saver: Saver<T, out Any> = autoSaver(),
      key: String? = null,
      init: () -> T,
    ): T = remember { init() }
  """

  private val source = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.getValue
    import androidx.compose.runtime.setValue
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.saveable.rememberSaveable

    @Composable fun Label(text: String) { }

    // The idiom AND the oracle: the compiler's own lowering of this call site is the ground truth the
    // generated invoker's descriptor is compared against.
    @Composable fun ToggleHost() {
      var expanded by rememberSaveable { mutableStateOf(false) }
      Label(expanded.toString())
    }
  """

  private fun compile(tag: String): RealComposeK2Compiler.Result {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(tag),
      moduleName = "app-$tag",
      sources = recordingRuntimeStub + ("Saveable.kt" to saveableStub) + ("Screen.kt" to source),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return r
  }

  @Suppress("UNCHECKED_CAST")
  private fun registeredValueExitIds(r: RealComposeK2Compiler.Result): Set<Int> {
    val loader = RealComposeK2Compiler.classLoaderFor(r)
    val registrarInternal = r.emittedClassInternalNames()
      .singleOrNull { it.substringAfterLast('/').startsWith("HotSwanGeneratedExitRegistrar_") }
      ?: error("no generated EXIT registrar in ${r.emittedClassInternalNames()}")
    val registrarClass = loader.loadClass(registrarInternal.replace('/', '.'))
    val entryPoint = registrarClass.declaredMethods.single {
      it.name.startsWith("hotSwanGeneratedExitRegistrar_") && it.parameterCount == 0 && '$' !in it.name
    }
    entryPoint.isAccessible = true
    entryPoint.invoke(null)
    val registryClass = loader.loadClass("com.skydoves.compose.hotswan.reload.HotSwanValueExitRegistry")
    val instance = registryClass.getField("INSTANCE").get(null)
    return (registryClass.getField("registered").get(instance) as Map<Int, Any>).keys.toSet()
  }

  /** Every `(name, descriptor)` a class's constant pool references for methods named [method]. */
  private fun methodRefDescriptors(classBytes: ByteArray, method: String): Set<String> {
    val strings = utf8Constants(classBytes)
    // A Methodref's NameAndType points at two Utf8s; scanning descriptors adjacent to the method name in
    // the pool is enough here because the fixture references `rememberSaveable` exactly once per class.
    return strings.filter { it.startsWith("(") && it.contains(";") }.toSet()
      .takeIf { strings.contains(method) } ?: emptySet()
  }

  private fun utf8Constants(bytes: ByteArray): Set<String> {
    fun u2(at: Int) = ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
    val out = HashSet<String>()
    val count = u2(8)
    var i = 10
    var idx = 1
    while (idx < count) {
      when (bytes[i].toInt() and 0xFF) {
        1 -> {
          val len = u2(i + 1)
          out.add(String(bytes, i + 3, len, Charsets.UTF_8))
          i += 3 + len
        }
        7, 8, 16, 19, 20 -> i += 3
        15 -> i += 4
        3, 4, 9, 10, 11, 12, 17, 18 -> i += 5
        5, 6 -> {
          i += 9
          idx++
        }
        else -> error("unexpected constant-pool tag ${bytes[i].toInt() and 0xFF} at $i")
      }
      idx++
    }
    return out
  }

  @Test fun `the rememberSaveable EXIT registers under the producer's id`() {
    val ids = registeredValueExitIds(compile("rs-register"))
    assertTrue(
      "`rememberSaveable` must be registered under $rememberSaveableExitId — the producer emits exactly " +
        "this id for `var x by rememberSaveable { … }`; registered ids were $ids",
      rememberSaveableExitId in ids,
    )
  }

  @Test fun `the invoker calls rememberSaveable with the SAME descriptor as the compiler's own lowering`() {
    val r = compile("rs-oracle")
    val registrarInternal = r.emittedClassInternalNames()
      .single { it.substringAfterLast('/').startsWith("HotSwanGeneratedExitRegistrar_") }
    val screenInternal = r.emittedClassInternalNames().single { it.endsWith("ScreenKt") }

    val registrarStrings = utf8Constants(requireNotNull(r.bytesOf(registrarInternal)))
    val screenStrings = utf8Constants(requireNotNull(r.bytesOf(screenInternal)))

    assertTrue("the registrar must reference rememberSaveable", "rememberSaveable" in registrarStrings)
    assertTrue("the fixture must reference rememberSaveable", "rememberSaveable" in screenStrings)

    // The oracle: the descriptor the compiler lowered the fixture's own call site against. The generated invoker
    // must target the identical one: same slot layout, same $default word position.
    val loweredDescriptors = screenStrings.filter {
      it.startsWith("([Ljava/lang/Object;") && it.contains("Landroidx/compose/runtime/Composer;")
    }.toSet()
    assertTrue(
      "the fixture's compiled call site must expose the lowered rememberSaveable descriptor " +
        "(vararg Object[] first, Composer threaded); found none among: $screenStrings",
      loweredDescriptors.isNotEmpty(),
    )
    val invokerHasIt = loweredDescriptors.any { it in registrarStrings }
    assertTrue(
      "the generated invoker must call rememberSaveable with EXACTLY the descriptor the compiler's own " +
        "lowering uses — a differing one means the slot layout (and so the \$default mask position) " +
        "diverged from ground truth. Compiler's: $loweredDescriptors; registrar pool: " +
        registrarStrings.filter { it.startsWith("(") }.toSet(),
      invokerHasIt,
    )
  }

  @Test fun `the descriptor oracle is a real discriminator`() {
    // Guard on the oracle itself: the two classes genuinely share the reference. If the filter above ever matched
    // nothing on both sides, `invokerHasIt` could pass vacuously; this pins the sets non-empty and intersecting
    // rather than merely both empty.
    val r = compile("rs-guard")
    val registrarInternal = r.emittedClassInternalNames()
      .single { it.substringAfterLast('/').startsWith("HotSwanGeneratedExitRegistrar_") }
    val screenInternal = r.emittedClassInternalNames().single { it.endsWith("ScreenKt") }
    val shared = utf8Constants(requireNotNull(r.bytesOf(registrarInternal)))
      .intersect(utf8Constants(requireNotNull(r.bytesOf(screenInternal))))
    assertTrue(
      "registrar and fixture must share the rememberSaveable name AND a lowered descriptor",
      "rememberSaveable" in shared && shared.any { it.startsWith("([Ljava/lang/Object;") },
    )
    assertEquals(
      "exactly one lowered rememberSaveable descriptor may be shared — two would mean overload ambiguity " +
        "and the oracle no longer pins a unique slot layout",
      1,
      shared.count { it.startsWith("([Ljava/lang/Object;") && it.contains("Landroidx/compose/runtime/Composer;") },
    )
  }

  /**
   * Compose 1.11 split the historical overload into five; an only-init call site resolves to the new 2-param
   * `(vararg inputs, init)` one. Both admissible overloads must register, each under its own id: one shared id
   * would mean whichever invoker registered last serves both call shapes (a silently diverging saveable). A
   * resolver pinned to the 4-param overload would register nothing on 1.11 (`singleOrNull` nulls on the two
   * 4-param overloads).
   */
  @Test fun `the 1_11 overload set registers BOTH overloads under DISTINCT ids`() {
    val elevenStub = """
      package androidx.compose.runtime.saveable

      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.remember

      interface Saver<Original, Saveable : Any>
      private object AutoSaver : Saver<Any?, Any>
      @Suppress("UNCHECKED_CAST")
      fun <T> autoSaver(): Saver<T, Any> = AutoSaver as Saver<T, Any>

      @Composable
      fun <T : Any> rememberSaveable(
        vararg inputs: Any?,
        saver: Saver<T, out Any> = autoSaver(),
        key: String? = null,
        init: () -> T,
      ): T = remember { init() }

      // 1.11's new 2-param overload — only-init call sites resolve here (no defaults used wins).
      @Composable
      fun <T : Any> rememberSaveable(
        vararg inputs: Any?,
        init: () -> T,
      ): T = remember { init() }
    """
    val elevenSource = """
      package demo

      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.getValue
      import androidx.compose.runtime.setValue
      import androidx.compose.runtime.mutableStateOf
      import androidx.compose.runtime.saveable.rememberSaveable
      import androidx.compose.runtime.saveable.autoSaver

      @Composable fun Label(text: String) { }

      // Resolves to the 2-param overload (a typical expandable-block shape).
      @Composable fun ToggleHost() {
        var expanded by rememberSaveable { mutableStateOf(false) }
        Label(expanded.toString())
      }

      // Resolves to the 4-param overload (named saver) — pulls it into the lowered-callee pool. The
      // producer bails on the SUPPLIED saver, but the SYMBOL must still register under the legacy id.
      @Composable fun SaverHost() {
        val v by rememberSaveable(saver = autoSaver()) { mutableStateOf(1) }
        Label(v.toString())
      }
    """
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("rs-eleven"),
      moduleName = "app-rs-eleven",
      sources = recordingRuntimeStub + ("Saveable.kt" to elevenStub) + ("Screen.kt" to elevenSource),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val ids = registeredValueExitIds(r)
    assertNotEquals("the two overload ids must be DISTINCT ints", rememberSaveableExitId, rememberSaveable2ExitId)
    assertTrue(
      "the 2-param overload must register under the #2 id $rememberSaveable2ExitId — this is the overload " +
        "init-only call sites actually resolve to; got $ids",
      rememberSaveable2ExitId in ids,
    )
    assertTrue(
      "the 4-param overload must KEEP the deployed legacy id $rememberSaveableExitId; got $ids",
      rememberSaveableExitId in ids,
    )
  }

  /**
   * The [RememberSaveablePromoter] interplay: a promoted call (`saver = hotswanEnumStateSaver(E.values())`) must
   * register (1) the saver-carrying op-14 twin (`#hsaver`, `args[1] = saver` threaded, key masked) and (2) the
   * per-enum saver bundle in the function registry, and the bundle must execute: invoking it returns the hotswan
   * saver built over the enum's own `values()`. Masking the saver instead would downgrade the reloaded body's enum
   * state to autoSaver, which the codec drops across a warm restart.
   */
  @Suppress("UNCHECKED_CAST")
  @Test
  fun `a promoted enum-saver call registers the hsaver twin AND an executable per-enum bundle`() {
    val hotswanIosStub = "HotswanIos.kt" to """
      package com.skydoves.compose.hotswan.ios

      import androidx.compose.runtime.MutableState
      import androidx.compose.runtime.saveable.Saver

      // The recording sentinel: the REAL fn builds a Saver; here the test needs identity — the bundle's
      // product IS this object — plus the values array recorded for the execution assert.
      object SentinelSaver : Saver<Any?, Any>
      @JvmField var lastValues: Array<*>? = null

      @Suppress("UNCHECKED_CAST", "UNUSED_PARAMETER")
      fun <E : Enum<E>> hotswanEnumStateSaver(values: Array<E>): Saver<MutableState<E>, Any> {
        lastValues = values
        return SentinelSaver as Saver<MutableState<E>, Any>
      }
    """
    val recordingFnRegistryStub: Map<String, String> = recordingRuntimeStub.mapValues { (_, text) ->
      text.replace(
        "object HotSwanFunctionRegistry { fun register(id: Int, fn: (Array<Any?>) -> Any?) {} }",
        "object HotSwanFunctionRegistry {\n" +
          "        @JvmField val registered: LinkedHashMap<Int, (Array<Any?>) -> Any?> = LinkedHashMap()\n" +
          "        fun register(id: Int, fn: (Array<Any?>) -> Any?) { registered[id] = fn }\n" +
          "      }",
      )
    }.also { patched ->
      assertNotEquals("the fn-registry recording swap must patch the stub", recordingRuntimeStub, patched)
    }
    val promotedSource = "Screen.kt" to """
      package demo

      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.getValue
      import androidx.compose.runtime.setValue
      import androidx.compose.runtime.mutableStateOf
      import androidx.compose.runtime.saveable.rememberSaveable
      import com.skydoves.compose.hotswan.ios.hotswanEnumStateSaver

      enum class Mood { A, B }
      @Composable fun Label(text: String) { }

      @Composable fun PromotedHost() {
        var mood by rememberSaveable(saver = hotswanEnumStateSaver(Mood.values())) { mutableStateOf(Mood.A) }
        Label(mood.toString())
      }
    """
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("rs-hsaver"),
      moduleName = "app-rs-hsaver",
      sources = recordingFnRegistryStub + ("Saveable.kt" to saveableStub) + hotswanIosStub + promotedSource,
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    // One loader for the entrypoint run and both registry reads; a second `classLoaderFor` would be a separate
    // world whose registries are empty.
    val loader = RealComposeK2Compiler.classLoaderFor(r)
    val registrarInternal = r.emittedClassInternalNames()
      .single { it.substringAfterLast('/').startsWith("HotSwanGeneratedExitRegistrar_") }
    val registrarClass = loader.loadClass(registrarInternal.replace('/', '.'))
    val entryPoint = registrarClass.declaredMethods.single {
      it.name.startsWith("hotSwanGeneratedExitRegistrar_") && it.parameterCount == 0 && '$' !in it.name
    }
    entryPoint.isAccessible = true
    entryPoint.invoke(null)
    val valueRegistryClass = loader.loadClass("com.skydoves.compose.hotswan.reload.HotSwanValueExitRegistry")
    val valueInstance = valueRegistryClass.getField("INSTANCE").get(null)
    val valueExitIds = (valueRegistryClass.getField("registered").get(valueInstance) as Map<Int, Any>).keys
    assertTrue(
      "the saver-carrying twin must register under the #hsaver id $rememberSaveableHsaverExitId; got $valueExitIds",
      rememberSaveableHsaverExitId in valueExitIds,
    )
    val fnRegistryClass = loader.loadClass("com.skydoves.compose.hotswan.reload.HotSwanFunctionRegistry")
    val fnInstance = fnRegistryClass.getField("INSTANCE").get(null)
    val fnRegistered = fnRegistryClass.getField("registered").get(fnInstance) as Map<Int, Any>
    assertTrue(
      "the per-enum saver bundle must register under $moodSaverBundleId; got ${fnRegistered.keys}",
      moodSaverBundleId in fnRegistered.keys,
    )
    // Execute the bundle: it must call hotswanEnumStateSaver(Mood.values()), identity-asserted via the sentinel
    // product and the recorded values array.
    val function1 = loader.loadClass("kotlin.jvm.functions.Function1")
    val product = function1.getMethod("invoke", Any::class.java)
      .invoke(fnRegistered[moodSaverBundleId], java.lang.reflect.Array.newInstance(Any::class.java, 0))
    val sentinel = loader.loadClass("com.skydoves.compose.hotswan.ios.SentinelSaver").getField("INSTANCE").get(null)
    assertSame("the bundle's product must BE the hotswan saver", sentinel, product)
    val lastValues = loader.loadClass("com.skydoves.compose.hotswan.ios.HotswanIosKt")
      .getField("lastValues").get(null) as Array<*>
    assertEquals("the bundle must pass the enum's OWN values() — Mood has two entries", 2, lastValues.size)
  }

  /**
   * The promoter's typed shapes (the state's type fingerprint as its last input and in its key,
   * `hotswanStateKey(<ordinal>, <fp>)`) ride the arg-carrying value call, so the registrar must register them from the
   * compiled calls alone: the call with `saver` omitted (`@1`, a no-key or keyed autoSaver state), the call with every
   * parameter supplied (an enum state, whose saver bundle registers too, the saver being the call's own argument
   * again), and the key as a composable value call. The ids are the producer's contract strings, written out here and
   * in `OpStreamProducerRememberDelegateGoldenTest`. Executed in a live composition: the key's invoker returns what the
   * compiled call returns at the same place, which is what lets a state the interpreted body saved restore in the
   * compiled one.
   */
  @Suppress("UNCHECKED_CAST")
  @Test
  fun `the typed shapes register as arg-carrying calls, and the key's invoker returns the compiled key`() {
    val keyId = "com.skydoves.compose.hotswan.ios.hotswanStateKey(kotlin.Int,kotlin.Int)".hashCode()
    val contract = "androidx.compose.runtime.saveable.rememberSaveable(kotlin.Array," +
      "androidx.compose.runtime.saveable.Saver,kotlin.String,kotlin.Function0)"
    val hotswanIosStub = "HotswanIos.kt" to """
      package com.skydoves.compose.hotswan.ios

      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.InternalComposeApi
      import androidx.compose.runtime.MutableState
      import androidx.compose.runtime.ReadOnlyComposable
      import androidx.compose.runtime.currentComposer
      import androidx.compose.runtime.saveable.Saver

      object SentinelSaver : Saver<Any?, Any>

      @Suppress("UNCHECKED_CAST", "UNUSED_PARAMETER")
      fun <E : Enum<E>> hotswanEnumStateSaver(values: Array<E>): Saver<MutableState<E>, Any> =
        SentinelSaver as Saver<MutableState<E>, Any>

      // The real body (hotswan-ios `HotSwanStateKey.kt`), so an invoker's result can be compared with a direct call.
      @Composable
      @ReadOnlyComposable
      @OptIn(InternalComposeApi::class)
      fun hotswanStateKey(ordinal: Int, fp: Int): String =
        currentComposer.compositeKeyHashCode.toString(36) + ":" + ordinal + ":" + fp.toString(36)
    """
    val recordingFnRegistryStub: Map<String, String> = recordingRuntimeStub.mapValues { (_, text) ->
      text.replace(
        "object HotSwanFunctionRegistry { fun register(id: Int, fn: (Array<Any?>) -> Any?) {} }",
        "object HotSwanFunctionRegistry {\n" +
          "        @JvmField val registered: LinkedHashMap<Int, (Array<Any?>) -> Any?> = LinkedHashMap()\n" +
          "        fun register(id: Int, fn: (Array<Any?>) -> Any?) { registered[id] = fn }\n" +
          "      }",
      )
    }.also { patched ->
      assertNotEquals("the fn-registry recording swap must patch the stub", recordingRuntimeStub, patched)
    }
    val typedSource = "Screen.kt" to """
      package demo

      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.Composer
      import androidx.compose.runtime.currentComposer
      import androidx.compose.runtime.getValue
      import androidx.compose.runtime.setValue
      import androidx.compose.runtime.mutableStateOf
      import androidx.compose.runtime.saveable.rememberSaveable
      import com.skydoves.compose.hotswan.ios.hotswanEnumStateSaver
      import com.skydoves.compose.hotswan.ios.hotswanStateKey
      import com.skydoves.compose.hotswan.reload.HotSwanValueExitRegistry
      import com.skydoves.compose.hotswan.testbench.Harness as ComposeHarness

      enum class Mood { A, B }
      @Composable fun Label(text: String) { }
      @Composable fun Choices(items: List<String>) { }

      // The promoter's typed shapes, as its IR rewrite resolves them.
      @Composable fun TypedHost() {
        var n by rememberSaveable(1234567, key = hotswanStateKey(0, 1234567)) { mutableStateOf(0) }
        Label(n.toString())
      }
      @Composable fun KeyedHost(k: Int) {
        Choices(rememberSaveable(k, 2345678, key = hotswanStateKey(0, 2345678)) { listOf("a", k.toString()) })
      }
      @Composable fun TypedEnumHost() {
        var mood by rememberSaveable(7654321, saver = hotswanEnumStateSaver(Mood.values()), key = hotswanStateKey(0, 7654321)) {
          mutableStateOf(Mood.A)
        }
        Label(mood.toString())
      }

      object Probe { @JvmField var out: String = "" }

      @Suppress("UNCHECKED_CAST")
      @Composable fun ProbeRoot() {
        val composer = currentComposer
        val direct = hotswanStateKey(3, 42)
        val invoker = HotSwanValueExitRegistry.registered.getValue($keyId) as (Array<Any?>, Composer, Int) -> Any?
        Probe.out = direct + "|" + invoker(arrayOf(3, 42), composer, 0)
      }

      object Harness {
        private val harness = ComposeHarness(render = { Probe.out }) { ProbeRoot() }

        @JvmField val rendered: List<String> = harness.rendered

        fun start() {
          harness.start()
        }

        fun dispose() {
          harness.dispose()
        }
      }
    """
    val testbench = RealComposeK2Compiler.testbenchJars()
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("rs-typed-key"),
      moduleName = "app-rs-typed-key",
      sources = recordingFnRegistryStub + ("Saveable.kt" to saveableStub) + hotswanIosStub + typedSource,
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
      extraClasspath = testbench,
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val loader = RealComposeK2Compiler.classLoaderFor(r, extraClasspath = testbench)
    val registrarInternal = r.emittedClassInternalNames()
      .single { it.substringAfterLast('/').startsWith("HotSwanGeneratedExitRegistrar_") }
    val entryPoint = loader.loadClass(registrarInternal.replace('/', '.')).declaredMethods.single {
      it.name.startsWith("hotSwanGeneratedExitRegistrar_") && it.parameterCount == 0 && '$' !in it.name
    }
    entryPoint.isAccessible = true
    entryPoint.invoke(null)
    val valueRegistryClass = loader.loadClass("com.skydoves.compose.hotswan.reload.HotSwanValueExitRegistry")
    val valueExitIds =
      (valueRegistryClass.getField("registered").get(valueRegistryClass.getField("INSTANCE").get(null)) as Map<Int, Any>).keys
    val fnRegistryClass = loader.loadClass("com.skydoves.compose.hotswan.reload.HotSwanFunctionRegistry")
    val fnIds = (fnRegistryClass.getField("registered").get(fnRegistryClass.getField("INSTANCE").get(null)) as Map<Int, Any>).keys
    assertTrue("the key must register as a composable value call under $keyId; got $valueExitIds", keyId in valueExitIds)
    val saverOmitted = "$contract@1".hashCode()
    assertTrue("the autoSaver shapes must register under $saverOmitted; got $valueExitIds", saverOmitted in valueExitIds)
    assertTrue("the enum shape must register under ${contract.hashCode()}; got $valueExitIds", contract.hashCode() in valueExitIds)
    assertTrue("the enum's saver bundle must register under $moodSaverBundleId; got $fnIds", moodSaverBundleId in fnIds)

    val harness = loader.loadClass("demo.Harness")
    val instance = harness.getField("INSTANCE").get(null)
    harness.getMethod("start").invoke(instance)
    try {
      val (direct, viaInvoker) = (harness.getField("rendered").get(instance) as List<String>).last().split("|")
      assertTrue("the key is the hash, the ordinal and the fp: $direct", direct.endsWith(":3:" + 42.toString(36)))
      assertEquals("the invoker reads the caller's hash, as the compiled call does", direct, viaInvoker)
    } finally {
      harness.getMethod("dispose").invoke(instance)
    }
  }
}
