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
package com.skydoves.compose.hotswan.testbench.android

import android.content.res.AssetManager
import com.skydoves.compose.hotswan.testbench.parity.CycleFacts
import com.skydoves.compose.hotswan.testbench.parity.ProductPhaseProbe
import com.skydoves.compose.hotswan.testbench.parity.ProductPhases
import dalvik.system.InMemoryDexClassLoader
import java.nio.ByteBuffer
import java.util.Properties

/**
 * The Android leg's on-device half.
 *
 * A faithful port of `ReloadSession` with one substitution: `URLClassLoader` becomes
 * [InMemoryDexClassLoader]. Everything else (the three-loader arrangement, the generated composition
 * host, the two-phase cycle, the oracles) is the same code, because `:testbench` is on this APK's
 * classpath. That is what makes a difference between the desktop and Android columns a difference in the
 * leg rather than in the instrument.
 *
 * ```
 * app loader          androidx.compose.runtime · Harness · Node · FixtureSink   (the test APK, dexed by AGP)
 *   └ runtime loader  com.skydoves.compose.hotswan.reload.*                     (runtime.dex)
 *       ├ base loader the fixture as it was, plus the generated host            (base.dex)
 *       └ delta loader the fixture as it is now                                 (delta.dex)
 * ```
 *
 * Base and delta are siblings. As parent and child, ART's parent-first delegation would resolve the
 * recompiled `ComposableSingletons$…` holder to the base class, so every hoisted `@Composable` lambda in
 * a reloaded body would run the old content while every oracle reports a clean install. ART delegates
 * parent-first exactly as the JVM does, so the trap is the same here.
 *
 * ### Why [InMemoryDexClassLoader] and not `DexClassLoader`
 *
 * They are the same `BaseDexClassLoader` machinery (real ART dex opening, real verification, real
 * `<clinit>` ordering), and the in-memory one is what the shipped client uses
 * (`HotSwanClient.injectNewClass` / `reinitStaticFields`, both `InMemoryDexClassLoader(ByteBuffer, …)`).
 * It also avoids the writable-dex file permission rules that would otherwise put a `chmod` between the
 * test and the thing it is measuring.
 *
 * ### No Activity, no window, no Choreographer
 *
 * Nothing in this file or in `Harness` touches one. The composition is hand-driven (`settle()` pumps to
 * an observed fixed point), so there is no frame clock and no main-thread hand-off; the instrumentation
 * thread does all of it.
 */
internal class DexReloadSession(
  private val assets: AssetManager,
  private val shapeId: String,
) {

  private val meta: Properties = Properties().apply {
    assets.open("parity/$shapeId/meta.properties").use { load(it) }
  }

  private val hostClass: String = meta.getProperty("hostClass")
  private val entryClass: String = meta.getProperty("entryClass").orEmpty()
  private val requested: Int = meta.getProperty("requested")?.toIntOrNull() ?: 0
  private val refusals: List<String> =
    meta.getProperty("refusals").orEmpty().split(" | ").filter { it.isNotBlank() }

  /**
   * What the shipped server said this edit needs, computed on the host at bake time.
   *
   * A device cannot stand up a `HotSwanV2Server` over a compiled fixture (there is no compiler on it),
   * so the numbers are baked into `meta.properties` by `AndroidFixtureBaker`. They are a property of the
   * edit and of `ClassTable`, not of the leg, so computing them on the host is faithful. A missing key
   * reads as unprobed, which forbids a `WRONG`: stale assets must not be able to resurrect the false
   * verdict this mechanism exists to prevent.
   */
  val productPhases: ProductPhases
    get() {
      val probed = meta.getProperty(ProductPhaseProbe.KEY_PROBED)
      if (probed == null) {
        return ProductPhases.unprobed("meta.properties carries no product-phase probe (stale assets?)")
      }
      if (probed != "true") {
        return ProductPhases.unprobed(meta.getProperty(ProductPhaseProbe.KEY_PROBE_FAILURE).orEmpty())
      }
      return ProductPhases(
        rememberReinit = meta.getProperty(ProductPhaseProbe.KEY_REMEMBER_REINIT)?.toIntOrNull() ?: 0,
        structuralKeys = meta.getProperty(ProductPhaseProbe.KEY_STRUCTURAL_KEYS)?.toIntOrNull() ?: 0,
        bodyChangedKeys = meta.getProperty(ProductPhaseProbe.KEY_BODY_CHANGED_KEYS)?.toIntOrNull() ?: 0,
      )
    }

  /** The tree a composition that never saw a reload produces from the edited source. */
  fun groundTruth(): String {
    // A fresh runtime loader, so this image gets its own empty `HotSwanBlocks`. Sharing one with the
    // reload cycle would leave the cycle's installed blocks published under the very keys this
    // composition's shells consult: a "ground truth" that had already been reloaded.
    val host = bootHost("truth.dex", InMemoryDexClassLoader(dex("runtime.dex"), appLoader))
    return try {
      call(host, "treeDump") as String
    } finally {
      runCatching { call(host, "dispose") }
    }
  }

  /** One reload cycle: boot the base, install the delta, run both phases, read the oracles. */
  fun cycle(): CycleFacts {
    val runtimeLoader = InMemoryDexClassLoader(dex("runtime.dex"), appLoader)
    val host = bootHost("base.dex", runtimeLoader)
    try {
      call(host, "mark")
      if (entryClass.isEmpty()) {
        return CycleFacts(
          ok = true,
          installed = 0,
          requested = requested,
          booted = false,
          treeAfter = call(host, "treeDump") as String,
          refusals = refusals.ifEmpty {
            listOf("the delta compile emitted no `hotswanInstallDeltaV1` entry")
          },
        )
      }
      // Sibling of the base loader, sharing only the runtime and the app's own classes.
      val deltaLoader = InMemoryDexClassLoader(dex("delta.dex"), runtimeLoader)
      val entry = deltaLoader.loadClass(entryClass)
        .getDeclaredMethod("hotswanInstallDeltaV1").apply { isAccessible = true }
      val installed = unwrapped { entry.invoke(null) } as Int
      if (installed == 0) {
        return CycleFacts(
          ok = true,
          installed = 0,
          requested = requested,
          booted = false,
          treeAfter = call(host, "treeDump") as String,
          refusals = refusals.ifEmpty { listOf("the delta entry installed 0/$requested blocks") },
        )
      }
      // Phase one: the block swap alone. Phase two: the product's own forced recomposition; without it
      // a static argument makes the callee skip and keep old props, and a correct product reads as
      // broken.
      call(host, "measureSwap")
      call(host, "forceAndMeasure")
      @Suppress("UNCHECKED_CAST")
      val replacedTypes = call(host, "stateReplacedTypes") as List<String>
      return CycleFacts(
        ok = true,
        installed = installed,
        requested = requested,
        booted = false,
        treeAfter = call(host, "treeDump") as String,
        replacedStates = replacedTypes.filter { "State" in it },
        refusals = refusals,
      )
    } finally {
      runCatching { call(host, "dispose") }
    }
  }

  private fun bootHost(dexName: String, runtimeLoader: ClassLoader): Pair<Class<*>, Any> {
    val loader = InMemoryDexClassLoader(dex(dexName), runtimeLoader)
    val klass = loader.loadClass(hostClass)
    val instance = klass.getField("INSTANCE").get(null)!!
    unwrapped { klass.getMethod("start").invoke(instance) }
    return klass to instance
  }

  private fun call(host: Pair<Class<*>, Any>, name: String): Any? =
    unwrapped { host.first.getMethod(name).invoke(host.second) }

  /**
   * `runtime.dex` is baked once and shared by every shape: it is the same reload runtime, and giving
   * each shape its own copy would only make identical images that must be kept identical.
   */
  private fun dex(name: String): ByteBuffer {
    val path = if (name == RUNTIME_DEX) "parity/$name" else "parity/$shapeId/$name"
    return ByteBuffer.wrap(assets.open(path).use { it.readBytes() })
  }

  private val appLoader: ClassLoader get() = DexReloadSession::class.java.classLoader!!

  private companion object {
    const val RUNTIME_DEX = "runtime.dex"

    /**
     * Reflection's wrapper stripped, exactly as `ReloadSession` does it: everything the composition does
     * happens behind a reflective call, so without this a `Harness.settle()` that reports a composition
     * recomposing forever reaches the caller as a message-less `InvocationTargetException`.
     */
    inline fun unwrapped(block: () -> Any?): Any? = try {
      block()
    } catch (e: java.lang.reflect.InvocationTargetException) {
      throw e.cause ?: e
    }
  }
}
