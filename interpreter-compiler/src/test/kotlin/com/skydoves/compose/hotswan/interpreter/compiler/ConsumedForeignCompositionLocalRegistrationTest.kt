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

import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A consumed foreign CompositionLocal must register, not just a declared one.
 *
 * The producer emits `OP_CONSUME_COMPOSITION_LOCAL` for any `.current` read (for example
 * `LocalClipboardManager.current`). A registrar that collected locals only from this module's declarations
 * (`isTopLevelCompositionLocalVal` inside the property visitor) would never see a library local, so the
 * stream would ship false-covered and install-reject on the device. The registrar therefore also collects
 * the consumed local at the call site; the foreign property's parent is an `IrExternalPackageFragment`
 * (not an `IrFile`), which is exactly the gate this test guards.
 *
 * A fixture consuming the real `androidx.compose.runtime.tooling.LocalInspectionTables` (a genuine
 * classpath-resolved foreign local: the harness compiles against the shipped compose-runtime jars) must
 * produce a registrar that registers the library singleton itself, asserted by identity against
 * `InspectionTablesKt.getLocalInspectionTables()` from the same classloader. Registration by id alone could
 * pass with a wrong-instance bug; `assertSame` cannot.
 *
 * The module-declared local registers through the declaration walk and is pinned here too, so a failure
 * separates "call-site collection broke" from "local registration broke entirely".
 */
class ConsumedForeignCompositionLocalRegistrationTest {

  @get:Rule val tmp = TemporaryFolder()

  private val foreignLocalId = "androidx.compose.runtime.tooling.LocalInspectionTables".hashCode()
  private val declaredLocalId = "demo.LocalMood".hashCode()

  /** The recording CL registry: the shared stub omits it, as in the other registrar tests. */
  private val recordingRegistry = "CLRegistry.kt" to """
    package com.skydoves.compose.hotswan.reload

    import androidx.compose.runtime.CompositionLocal

    object HotSwanCompositionLocalRegistry {
      @JvmField val registered: LinkedHashMap<Int, Any> = LinkedHashMap()
      fun register(id: Int, local: CompositionLocal<*>) { registered[id] = local }
    }
  """

  private val source = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.compositionLocalOf
    import androidx.compose.runtime.tooling.LocalInspectionTables

    @Composable fun Label(text: String) { }

    // The control: a module-DECLARED local, registered by the declaration walk.
    val LocalMood = compositionLocalOf { 0 }

    @Composable fun Screen() {
      // THE shape: `.current` on a local THIS MODULE NEVER DECLARED (LocalClipboardManager verbatim,
      // minus compose-ui which the harness classpath does not carry — the runtime's own tooling local
      // is the same foreign-ness with the jars already present).
      val tables = LocalInspectionTables.current
      Label((tables?.size ?: LocalMood.current).toString())
    }
  """

  @Suppress("UNCHECKED_CAST")
  @Test
  fun `a consumed library CompositionLocal registers the LIBRARY SINGLETON under the fqName id`() {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("d9"),
      moduleName = "app-d9",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + recordingRegistry + ("Screen.kt" to source),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      // `.current` is inline JVM-11 bytecode, the same constraint as every getter-consuming fixture.
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)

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

    val registryClass = loader.loadClass("com.skydoves.compose.hotswan.reload.HotSwanCompositionLocalRegistry")
    val instance = registryClass.getField("INSTANCE").get(null)
    val registered = registryClass.getField("registered").get(instance) as Map<Int, Any>

    assertTrue(
      "the module-DECLARED local must register (the declaration walk) — if THIS is missing the " +
        "whole compositionLocal fill is broken, not the consumed-local path; got ${registered.keys}",
      declaredLocalId in registered.keys,
    )
    assertTrue(
      "the CONSUMED FOREIGN local (library-declared, IrExternalPackageFragment parent) must register " +
        "under \"androidx.compose.runtime.tooling.LocalInspectionTables\".hashCode() = $foreignLocalId — " +
        "the producer emits op-10 for it, so an unregistered id is a false-covered stream that " +
        "install-rejects on device; got ${registered.keys}",
      foreignLocalId in registered.keys,
    )
    // Identity, not equality: the registrar must have called the library getter and stored the singleton.
    val libraryInstance = loader.loadClass("androidx.compose.runtime.tooling.InspectionTablesKt")
      .getMethod("getLocalInspectionTables").invoke(null)
    assertSame(
      "the registered value must BE the library's CompositionLocal instance — a lookalike instance would " +
        "resolve to the wrong slot at interpretation time",
      libraryInstance,
      registered[foreignLocalId],
    )
  }
}
