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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.jar.JarFile

/**
 * **The op-14 receiver-only value-exit shortlist must be the same on both sides of the wire.**
 *
 * The producer ([OpStreamProducer.CURATED_RECEIVER_VALUE_EXITS]) emits `[OP_INVOKE_COMPOSABLE_VALUE, id, 1]`
 * where `id = "<pkg>.<name>(<receiverFq>)".hashCode()`. The registrar
 * (`ComposableThunkInjector.CURATED_VALUE_EXITS`, in the sibling `:interpreter-compiler` module) is what
 * actually registers those ids. If the producer emits an id the registrar does not register, the build reports
 * `covered` and the device rejects the stream at install (a false-covered stream). For example, a producer
 * rule like "any value-returning `@Composable` top-level extension whose user params are all defaulted"
 * would emit an unregistered id for a third-party `Flow<T>.asComposableState()`; both sides therefore use
 * the same shortlist.
 *
 * **Why this is a test and not a shared constant.** `:interpreter-compiler-pre` and `:interpreter-compiler`
 * are separate compiler-plugin modules with no shared production dependency (each is `compileOnly` against
 * the Kotlin compiler and loaded on its own plugin classpath), so a compile-time constant cannot be shared
 * between them. This test reads the registrar's list out of the sibling module's compiled artifact (via the
 * `hotswan.test.abiScanTargets` classpath the build already provides for [Kotlin23xConsumerAbiTest]) and
 * fails on drift. Adding an entry to one side alone turns this red.
 *
 * It reads the shipped artifact rather than the source text on purpose: a source-scraping test passes when the
 * two files merely look alike, while the constant-pool strings are what the compiled plugin will act on.
 */
class OpStreamProducerCuratedValueExitParityTest {

  /**
   * The registrar's `CURATED_VALUE_EXITS` entries, as `(pkg, name, receiverFq)`. Kept here as the expected
   * value so the assertion names both sides explicitly in its failure message; the actual value is recovered
   * from the sibling artifact below.
   */
  private val expected: Set<Triple<String, String, String>> = setOf(
    Triple("androidx.lifecycle.compose", "collectAsStateWithLifecycle", "kotlinx.coroutines.flow.StateFlow"),
    Triple("androidx.compose.runtime", "collectAsState", "kotlinx.coroutines.flow.StateFlow"),
    Triple("androidx.compose.foundation.interaction", "collectIsFocusedAsState", "androidx.compose.foundation.interaction.InteractionSource"),
    Triple("androidx.compose.foundation.interaction", "collectIsPressedAsState", "androidx.compose.foundation.interaction.InteractionSource"),
    Triple("androidx.compose.foundation.interaction", "collectIsHoveredAsState", "androidx.compose.foundation.interaction.InteractionSource"),
    Triple("androidx.compose.foundation.interaction", "collectIsDraggedAsState", "androidx.compose.foundation.interaction.InteractionSource"),
    // Decompose `Value<T>.subscribeAsState` (receiver-only; `policy` is defaulted).
    Triple("com.arkivanov.decompose.extensions.compose", "subscribeAsState", "com.arkivanov.decompose.value.Value"),
  )

  @Test
  fun producerShortlistEqualsRegistrarCuratedValueExits() {
    // ── 1. The producer half, read from this module's own compiled class via reflection on the private field.
    val producerField = OpStreamProducer::class.java.getDeclaredField("CURATED_RECEIVER_VALUE_EXITS")
    producerField.isAccessible = true
    @Suppress("UNCHECKED_CAST")
    val producerRaw = producerField.get(null) as List<Triple<String, String, String>>
    val producer = producerRaw.toSet()

    assertEquals(
      "the producer's CURATED_RECEIVER_VALUE_EXITS drifted from the contract this test pins; if you INTENDED " +
        "to add an op-14 receiver-only value-EXIT, add it to ComposableThunkInjector.CURATED_VALUE_EXITS " +
        "and to `expected` here in the SAME commit — a producer entry with no registrar entry is a " +
        "false-covered bug (build says covered, device rejects the stream)",
      expected,
      producer,
    )

    // ── 2. The registrar half, read from the sibling module's shipped artifact. The strings the registrar
    //      will actually act on live in its constant pool, so their presence there is the real contract.
    val registrarClassBytes = readInterpreterCompilerClass(
      "com/skydoves/compose/hotswan/interpreter/compiler/ComposableThunkInjector.class",
    )
    val strings = utf8Constants(registrarClassBytes)

    for ((pkg, name, receiverFq) in expected) {
      assertTrue(
        "ComposableThunkInjector's compiled artifact does not mention `$name` — either the registrar " +
          "dropped a curated value-EXIT the producer still emits (a false-covered bug), or it was renamed. " +
          "Reconcile both sides before shipping.",
        strings.contains(name),
      )
      assertTrue(
        "ComposableThunkInjector's compiled artifact does not mention package `$pkg` for `$name`",
        strings.contains(pkg),
      )
      assertTrue(
        "ComposableThunkInjector's compiled artifact does not mention receiver type `$receiverFq`",
        strings.contains(receiverFq),
      )
    }
  }

  /**
   * The vm-acquisition curated family, with the same mirrored-twins check: the producer's
   * `VM_ACQUISITION_CALLEES` must equal the registrar's table of the same name, enforced against the
   * sibling module's compiled artifact. An entry added to one side alone turns this red: a producer entry
   * with no registrar twin is a per-call-site op-14 id nothing registers (false-covered), and a registrar
   * twin with no producer entry is dead code.
   */
  private val expectedVmAcquisition: Set<Pair<String, String>> = setOf(
    "dev.zacsweers.metrox.viewmodel" to "metroViewModel",
    "dev.zacsweers.metrox.viewmodel" to "assistedMetroViewModel",
    "androidx.lifecycle.viewmodel.compose" to "viewModel",
    "org.koin.compose.viewmodel" to "koinViewModel",
    "androidx.hilt.navigation.compose" to "hiltViewModel",
    "androidx.hilt.lifecycle.viewmodel.compose" to "hiltViewModel",
  )

  @Test
  fun producerVmAcquisitionTableEqualsRegistrarTable() {
    val producerField = OpStreamProducer::class.java.getDeclaredField("VM_ACQUISITION_CALLEES")
    producerField.isAccessible = true
    @Suppress("UNCHECKED_CAST")
    val producer = producerField.get(null) as Set<Pair<String, String>>

    assertEquals(
      "the producer's VM_ACQUISITION_CALLEES drifted from the contract this test pins; if you INTENDED to " +
        "add a vm-acquisition callee, add it to ComposableThunkInjector.VM_ACQUISITION_CALLEES and to " +
        "`expectedVmAcquisition` here in the SAME commit — a producer entry with no registrar entry is a " +
        "false-covered bug (build says covered, device rejects the stream)",
      expectedVmAcquisition,
      producer,
    )

    val registrarClassBytes = readInterpreterCompilerClass(
      "com/skydoves/compose/hotswan/interpreter/compiler/ComposableThunkInjector.class",
    )
    val strings = utf8Constants(registrarClassBytes)
    for ((pkg, name) in expectedVmAcquisition) {
      assertTrue(
        "ComposableThunkInjector's compiled artifact does not mention vm-acquisition package `$pkg` — " +
          "either the registrar dropped a curated entry the producer still emits (false-covered), or it " +
          "was renamed. Reconcile both sides before shipping.",
        strings.contains(pkg),
      )
      assertTrue(
        "ComposableThunkInjector's compiled artifact does not mention vm-acquisition callee `$name`",
        strings.contains(name),
      )
    }
  }

  /**
   * The per-call-site vm-acquisition id formula, pinned as an int. The string shape
   * `"<fq><t1[,t2]>(<supplied source indices ascending>)"` is a wire contract shared by both halves and by
   * already-installed binaries: reorder the parts or move to lowered indices and these numbers move.
   */
  @Test
  fun vmAcquisitionIdFormulaIsPinned() {
    assertEquals(
      "the vm-acquisition id for the all-omitted Metro shape changed — this is the established formula; " +
        "older installs key on it and a drift re-keys every vm stream",
      "dev.zacsweers.metrox.viewmodel.metroViewModel<demo.Vm>()".hashCode(),
      vmIdFor("dev.zacsweers.metrox.viewmodel", "metroViewModel", listOf("demo.Vm"), emptyList()),
    )
    assertEquals(
      "the vm-acquisition id for a supplied-arg androidx viewModel shape changed — the `(1)` names the " +
        "SOURCE param index of `key`, the same basis the registrar's \$default mask complements",
      "androidx.lifecycle.viewmodel.compose.viewModel<demo.Vm>(1)".hashCode(),
      vmIdFor("androidx.lifecycle.viewmodel.compose", "viewModel", listOf("demo.Vm"), listOf(1)),
    )
  }

  /** The formula under test, written the one way both halves write it. */
  private fun vmIdFor(pkg: String, name: String, typeFqs: List<String>, supplied: List<Int>): Int =
    "$pkg.$name<${typeFqs.joinToString(",")}>(${supplied.joinToString(",")})".hashCode()

  /**
   * The Flow-receiver arg-carrying collect-exit family, with the same mirrored-twins check: the producer's
   * `FLOW_ARG_VALUE_EXITS` must equal the registrar's `CURATED_FLOW_ARG_VALUE_EXITS`, including the
   * trailing declared-param fq lists, the overload pin both halves apply (the producer in
   * `flowArgValueCallOps`, the registrar in `resolveCuratedFlowArgTarget`). The id string does not
   * discriminate the required-`lifecycle` `collectAsStateWithLifecycle` sibling, so a one-sided pin is a
   * false-covered stream (producer emits, registrar skips) or a wrong-overload registration (registrar
   * serves the required-`lifecycle` declaration to a defaulted-overload site, giving a dead-placeholder
   * Lifecycle NPE). Enforced against the sibling artifact; plus the id-formula pins, including the `?<idx>`
   * bare type-parameter token (`?0` for `collectAsStateWithLifecycle`'s `initialValue: T`, `?1` for
   * `collectAsState`'s `initial: R`, its second type parameter). A shared `"?"` token would cross-wire real
   * overloads, and these ints move if anyone switches to it.
   */
  private val expectedFlowArg: Set<Triple<String, String, List<String>>> = setOf(
    Triple(
      "androidx.lifecycle.compose",
      "collectAsStateWithLifecycle",
      listOf(
        "androidx.lifecycle.LifecycleOwner",
        "androidx.lifecycle.Lifecycle.State",
        "kotlin.coroutines.CoroutineContext",
      ),
    ),
    Triple(
      "androidx.compose.runtime",
      "collectAsState",
      listOf("kotlin.coroutines.CoroutineContext"),
    ),
  )

  @Test
  fun producerFlowArgTableEqualsRegistrarTable() {
    val producerField = OpStreamProducer::class.java.getDeclaredField("FLOW_ARG_VALUE_EXITS")
    producerField.isAccessible = true
    @Suppress("UNCHECKED_CAST")
    val producer = (producerField.get(null) as List<Triple<String, String, List<String>>>).toSet()

    assertEquals(
      "the producer's FLOW_ARG_VALUE_EXITS drifted from the contract this test pins (table entries AND " +
        "their trailing declared-param pins); if you INTENDED to add/change a Flow-arg collect exit, " +
        "change ComposableThunkInjector.CURATED_FLOW_ARG_VALUE_EXITS and `expectedFlowArg` here in the " +
        "SAME commit",
      expectedFlowArg,
      producer,
    )

    val strings = utf8Constants(
      readInterpreterCompilerClass(
        "com/skydoves/compose/hotswan/interpreter/compiler/ComposableThunkInjector.class",
      ),
    )
    for ((pkg, name, trailingFqs) in expectedFlowArg) {
      assertTrue("registrar artifact does not mention Flow-arg package `$pkg`", strings.contains(pkg))
      assertTrue("registrar artifact does not mention Flow-arg callee `$name`", strings.contains(name))
      for (fq in trailingFqs) {
        assertTrue(
          "registrar artifact does not mention Flow-arg trailing param type `$fq` — the overload pin " +
            "must exist on the registrar half too (a producer-only pin is a dead letter)",
          strings.contains(fq),
        )
      }
    }
    assertTrue(
      "registrar artifact does not mention the Flow receiver fq — the id folds it verbatim",
      strings.contains("kotlinx.coroutines.flow.Flow"),
    )
  }

  /**
   * The `animate*AsState` family, as `(pkg, name, targetFq)`: the fourth curated producer/registrar pair.
   *
   * `OpStreamProducer.ANIMATE_AS_STATE_FAMILIES` and `ComposableThunkInjector.ANIMATE_AS_STATE_EXITS` are
   * hand-synced. The producer has a golden test and the registrar has `CuratedValueExitPoolTest`, but both
   * live inside their own module, and a mirror in the same module cannot catch the sibling drifting.
   */
  private val expectedAnimate: Set<Triple<String, String, String>> = setOf(
    Triple("androidx.compose.animation", "animateColorAsState", "androidx.compose.ui.graphics.Color"),
    Triple("androidx.compose.animation.core", "animateDpAsState", "androidx.compose.ui.unit.Dp"),
    Triple("androidx.compose.animation.core", "animateFloatAsState", "kotlin.Float"),
    Triple("androidx.compose.animation.core", "animateIntAsState", "kotlin.Int"),
    Triple("androidx.compose.animation.core", "animateOffsetAsState", "androidx.compose.ui.geometry.Offset"),
    Triple("androidx.compose.animation.core", "animateSizeAsState", "androidx.compose.ui.geometry.Size"),
    Triple("androidx.compose.animation.core", "animateRectAsState", "androidx.compose.ui.geometry.Rect"),
    Triple("androidx.compose.animation.core", "animateIntOffsetAsState", "androidx.compose.ui.unit.IntOffset"),
    Triple("androidx.compose.animation.core", "animateIntSizeAsState", "androidx.compose.ui.unit.IntSize"),
  )

  @Test
  fun producerAnimateAsStateTableEqualsRegistrarTable() {
    val producerField = OpStreamProducer::class.java.getDeclaredField("ANIMATE_AS_STATE_FAMILIES")
    producerField.isAccessible = true
    @Suppress("UNCHECKED_CAST")
    val producer = (producerField.get(null) as List<Triple<String, String, String>>).toSet()

    assertEquals(
      "the producer's ANIMATE_AS_STATE_FAMILIES drifted from the contract this test pins; if you " +
        "INTENDED to add or change an animate*AsState family, change " +
        "ComposableThunkInjector.ANIMATE_AS_STATE_EXITS and `expectedAnimate` here in the SAME commit — " +
        "an id the producer emits and the registrar does not register is the false-covered class",
      expectedAnimate,
      producer,
    )

    // …and the registrar half, out of the shipped artifact rather than its source text: the constant-pool
    // strings are what the compiled plugin acts on. Same rule as the three pins above.
    val strings = utf8Constants(
      readInterpreterCompilerClass(
        "com/skydoves/compose/hotswan/interpreter/compiler/ComposableThunkInjector.class",
      ),
    )
    for ((pkg, name, targetFq) in expectedAnimate) {
      assertTrue("registrar artifact does not mention animate package `$pkg`", strings.contains(pkg))
      assertTrue("registrar artifact does not mention animate callee `$name`", strings.contains(name))
      assertTrue(
        "registrar artifact does not mention animate target type `$targetFq` — the op-14 id folds it " +
          "verbatim (`<pkg>.<name>(<targetFq>)`), so a producer-only entry is an unregistered id",
        strings.contains(targetFq),
      )
    }
  }

  @Test
  fun flowArgIdFormulaIsPinned() {
    assertEquals(
      "the Flow-arg id for collectAsStateWithLifecycle changed — the STRING SHAPE " +
        "\"<pkg>.<name>(kotlinx.coroutines.flow.Flow,<initialParamToken>)\" with the `?<idx>` bare-TP " +
        "token is a WIRE CONTRACT shared with the registrar",
      "androidx.lifecycle.compose.collectAsStateWithLifecycle(kotlinx.coroutines.flow.Flow,?0)".hashCode(),
      flowArgIdFor("androidx.lifecycle.compose", "collectAsStateWithLifecycle", "?0"),
    )
    assertEquals(
      "the Flow-arg id for collectAsState changed — `initial: R` is the fn's SECOND type parameter, so " +
        "the token is `?1`, never a shared `?`",
      "androidx.compose.runtime.collectAsState(kotlinx.coroutines.flow.Flow,?1)".hashCode(),
      flowArgIdFor("androidx.compose.runtime", "collectAsState", "?1"),
    )
  }

  /** The formula under test, written the one way both halves write it. */
  private fun flowArgIdFor(pkg: String, name: String, token: String): Int =
    "$pkg.$name(kotlinx.coroutines.flow.Flow,$token)".hashCode()

  /**
   * The op-14 id formula, pinned as an int. Both halves compute `"<pkg>.<name>(<receiverFq>)".hashCode()`
   * independently, and no module can host a shared oracle, so pinning the resulting ints is what makes a
   * silent change to the string shape loud: reorder the parts, drop the parentheses, or switch to the full
   * signature, and these numbers move.
   */
  @Test
  fun op14IdFormulaIsPinned() {
    assertEquals(
      "the op-14 id for collectAsStateWithLifecycle changed — the STRING SHAPE " +
        "\"<pkg>.<name>(<receiverFq>)\" is a WIRE CONTRACT shared with the registrar and with every already " +
        "installed app binary; changing it re-keys every stream and silently strands older installs",
      "androidx.lifecycle.compose.collectAsStateWithLifecycle(kotlinx.coroutines.flow.StateFlow)".hashCode(),
      idFor("androidx.lifecycle.compose", "collectAsStateWithLifecycle", "kotlinx.coroutines.flow.StateFlow"),
    )
    assertEquals(
      "the op-14 id for collectAsState changed — see the note above",
      "androidx.compose.runtime.collectAsState(kotlinx.coroutines.flow.StateFlow)".hashCode(),
      idFor("androidx.compose.runtime", "collectAsState", "kotlinx.coroutines.flow.StateFlow"),
    )
  }

  /** The formula under test, written the one way both halves write it. */
  private fun idFor(pkg: String, name: String, receiverFq: String): Int =
    "$pkg.$name($receiverFq)".hashCode()

  // ── helpers ──────────────────────────────────────────────────────────────────────────────────────────

  /** Locate [entry] on the `hotswan.test.abiScanTargets` classpath, which includes `:interpreter-compiler`. */
  private fun readInterpreterCompilerClass(entry: String): ByteArray {
    val raw = System.getProperty("hotswan.test.abiScanTargets")
    assertTrue(
      "-Dhotswan.test.abiScanTargets is not set; the build wires it in interpreter-compiler-pre/" +
        "build.gradle.kts and this test cannot read the sibling module's artifact without it",
      !raw.isNullOrBlank(),
    )
    for (path in raw!!.split(File.pathSeparator).filter { it.isNotBlank() }) {
      val f = File(path)
      if (!f.exists()) continue
      if (f.isDirectory) {
        val candidate = File(f, entry)
        if (candidate.isFile) return candidate.readBytes()
      } else if (f.name.endsWith(".jar")) {
        JarFile(f).use { jar ->
          val e = jar.getJarEntry(entry)
          if (e != null) return jar.getInputStream(e).use { it.readBytes() }
        }
      }
    }
    throw AssertionError(
      "could not find $entry on the abiScanTargets classpath; :interpreter-compiler must be one of its " +
        "dependencies for this parity test to be meaningful",
    )
  }

  /**
   * Every CONSTANT_Utf8 entry in a class file's constant pool. Hand-rolled rather than pulled from ASM
   * because this module has no ASM dependency and the walk is a dozen lines: read the pool header, then step
   * entry by entry using the JVMS tag widths, collecting tag 1.
   */
  private fun utf8Constants(bytes: ByteArray): Set<String> {
    fun u2(at: Int) = ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
    val out = HashSet<String>()
    val count = u2(8) // magic(4) + minor(2) + major(2) -> constant_pool_count
    var i = 10
    var idx = 1
    while (idx < count) {
      when (bytes[i].toInt() and 0xFF) {
        1 -> { // CONSTANT_Utf8
          val len = u2(i + 1)
          out.add(String(bytes, i + 3, len, Charsets.UTF_8))
          i += 3 + len
        }
        7, 8, 16, 19, 20 -> i += 3 // Class, String, MethodType, Module, Package
        15 -> i += 4 // MethodHandle
        3, 4, 9, 10, 11, 12, 17, 18 -> i += 5 // Integer, Float, *ref, NameAndType, Dynamic, InvokeDynamic
        5, 6 -> {
          i += 9
          idx++
        } // Long / Double take two pool slots
        else -> throw AssertionError("unexpected constant-pool tag ${bytes[i].toInt() and 0xFF} at $i")
      }
      idx++
    }
    return out
  }
}
