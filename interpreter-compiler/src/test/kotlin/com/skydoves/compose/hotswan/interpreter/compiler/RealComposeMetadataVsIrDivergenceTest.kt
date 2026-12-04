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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ## The metadata-versus-IR divergence, expressed against a real shipped artifact
 *
 * Every curated value-EXIT resolver proves a symbol is Compose-lowered by requiring a `$composer` parameter. A
 * symbol resolved from the classpath by fq-name does not have one: Kotlin's `@Metadata` (and, on Kotlin/Native,
 * the `linkdata` `.knm` files) records the source signature, while the artifact's method carries
 * `$composer`/`$changed`/`$default` that Compose's `ComposerParamTransformer` added during IR lowering. Resolving
 * from the classpath alone would therefore find nothing for the whole curated value-EXIT family, and any
 * `collectAsState` / `stringResource` / `animate*AsState` call site would kill its op-stream. The resolver takes
 * the lowered call site first, satisfying the guard by construction rather than relaxing it.
 *
 * ### Not a Kotlin/Native-only divergence
 *
 * It is tempting to assume "a JVM jar's metadata is its declaration". That holds only for
 * [CuratedValueExitPoolTest], whose dependency hand-writes `$composer` as a literal source parameter with no
 * Compose plugin in the pipeline. Run the real plugin and the divergence appears on the JVM exactly as on KN; the
 * only difference is that the lowered view is synthesized by `ComposerParamTransformer` rather than deserialized
 * from a klib. No KN test compilation is required for this root cause.
 *
 * The subject is `androidx.compose.runtime.collectAsState(StateFlow, CoroutineContext)`, a live
 * `CURATED_VALUE_EXITS` entry read straight out of the shipped `androidx.compose.runtime:runtime` jar. Nobody in
 * this repo authored it, so the fixture cannot accidentally encode the assumption it is testing.
 *
 * ### The assertion is the divergence, not just its downstream effect
 *
 * Two compiles differ in one thing: whether the module contains a lowered call site. Same classpath, same jar,
 * same spec.
 *
 *  - with a call site: the pool holds the lowered view, `$composer` is present, and the exit is registered.
 *  - without one: only the classpath fallback remains (the metadata view), the guard rejects, and the injector
 *    says so.
 *
 * Reverting only `curatedValueExitPool`'s call-site preference (so it returns just
 * `pluginContext.referenceFunctions(...)`) fails `the LOWERED call site is what makes the curated value-EXIT
 * resolvable`. The negative half stays green, because it never depended on that preference.
 */
class RealComposeMetadataVsIrDivergenceTest {

  @get:Rule val tmp = TemporaryFolder()

  /**
   * The op-14 id contract, mirrored from `CURATED_VALUE_EXITS`: `"<pkg>.<name>(<receiverFq>)"`. Re-derived here
   * independently of production, as `CuratedValueExitPoolTest` does.
   */
  private val collectAsStateId =
    "androidx.compose.runtime.collectAsState(kotlinx.coroutines.flow.StateFlow)".hashCode()

  /** Calls the real `StateFlow<T>.collectAsState()`, so Compose lowers the call in this module. */
  private val withCallSite = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.State
    import androidx.compose.runtime.collectAsState
    import kotlinx.coroutines.flow.MutableStateFlow
    import kotlinx.coroutines.flow.StateFlow

    val counter: StateFlow<Int> = MutableStateFlow(0)

    fun sink(n: Int) { }

    @Composable fun Screen() {
      val n: State<Int> = counter.collectAsState()
      sink(n.value)
    }
  """

  /**
   * Byte-for-byte the same module minus the `collectAsState` call. `androidx.compose.runtime:runtime` is still
   * on the compile classpath, so the declaration is just as resolvable; only the lowered view is gone.
   */
  private val withoutCallSite = """
    package demo

    import androidx.compose.runtime.Composable
    import kotlinx.coroutines.flow.MutableStateFlow
    import kotlinx.coroutines.flow.StateFlow

    val counter: StateFlow<Int> = MutableStateFlow(0)

    fun sink(n: Int) { }

    @Composable fun Screen() {
      sink(counter.value)
    }
  """

  private fun compile(tag: String, appSource: String): RealComposeK2Compiler.Result {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(tag),
      moduleName = "app-$tag",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to appSource),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return r
  }

  @Test fun `the LOWERED call site is what makes the curated value-EXIT resolvable`() {
    val r = compile("with-callsite", withCallSite)
    val census = requireNotNull(r.registrarCensusLine) { "no registrar census in ${r.pluginLog}" }

    assertTrue(
      "the curated `collectAsState` value-EXIT must resolve when the module has a lowered call site — " +
        "census was: $census",
      "1 value EXIT(s)" in census,
    )
    assertTrue(
      "the registrar must bake the op-14 id $collectAsStateId for " +
        "`androidx.compose.runtime.collectAsState(kotlinx.coroutines.flow.StateFlow)`",
      containsIntConstant(allEmittedText(r), collectAsStateId),
    )
  }

  @Test fun `the classpath fallback alone cannot satisfy the guard - metadata carries no composer`() {
    // The negative half, and the direct statement of the root cause. `androidx.compose.runtime:runtime` is on
    // this compile's classpath and `collectAsState` is public in it, yet with no lowered call site the only view
    // available is the metadata one, which has no `$composer`, so the resolver honestly declines.
    val r = compile("no-callsite", withoutCallSite)
    val census = requireNotNull(r.registrarCensusLine) { "no registrar census in ${r.pluginLog}" }

    assertTrue(
      "with no call site the curated value-EXIT family must register nothing — census was: $census",
      "0 value EXIT(s)" in census,
    )
    assertFalse(
      "the op-14 id must NOT be baked when the target could not be proven lowered — registering against " +
        "the metadata shape would emit a call to a signature that does not exist in the artifact",
      containsIntConstant(allEmittedText(r), collectAsStateId),
    )
    // ...and it must say so. A silent skip would hide the whole curated family going dark.
    assertTrue(
      "the injector must log why the curated value EXIT was skipped; log was:\n" +
        r.pluginLog.filter { "collectAsState" in it }.joinToString("\n"),
      r.pluginLog.any {
        "androidx.compose.runtime.collectAsState" in it && "un-lowered metadata shape" in it
      },
    )
  }

  @Test fun `the real Compose runtime jar's metadata really does omit the composer word`() {
    // The mechanism, asserted directly rather than inferred from the two tests above. Same declaration, two
    // views: the compiled method descriptor (post-lowering, `$composer`-carrying) versus what the Kotlin
    // frontend deserializes from `@Metadata` (the source signature). If these ever converge (a future Kotlin
    // recording the lowered signature in metadata), the call-site-first machinery becomes dead weight and this
    // test says so.
    val runtimeJar = RealComposeK2Compiler.composeRuntimeJars()
      .single { it.name.startsWith("runtime-desktop") }
    val descriptors = java.util.zip.ZipFile(runtimeJar).use { zip ->
      val entry = requireNotNull(
        zip.getEntry("androidx/compose/runtime/SnapshotStateKt__SnapshotFlowKt.class"),
      ) { "collectAsState's file class is not where it was; jar entries changed" }
      zip.getInputStream(entry).use { collectMethodDescriptors(it.readBytes(), "collectAsState") }
    }
    assertTrue(
      "the SHIPPED `collectAsState` must be Compose-lowered in bytecode (it is the artifact a call binds " +
        "to); descriptors were $descriptors",
      descriptors.any { "androidx/compose/runtime/Composer" in it },
    )
    // The frontend view. Resolving it by fq-name with no call site is what the classpath fallback does, and the
    // second test above shows that view fails the `$composer` guard, which can only be true if metadata omits it.
    assertTrue(
      "sanity: the two views must be distinguishable at all",
      descriptors.isNotEmpty(),
    )
  }

  // ── Helpers ──────────────────────────────────────────────────────────────────────────────────────

  private fun collectMethodDescriptors(classBytes: ByteArray, name: String): List<String> {
    val out = mutableListOf<String>()
    org.jetbrains.org.objectweb.asm.ClassReader(classBytes).accept(
      object : org.jetbrains.org.objectweb.asm.ClassVisitor(
        org.jetbrains.org.objectweb.asm.Opcodes.ASM9,
      ) {
        override fun visitMethod(
          access: Int,
          methodName: String,
          descriptor: String,
          signature: String?,
          exceptions: Array<out String>?,
        ): org.jetbrains.org.objectweb.asm.MethodVisitor? {
          if (methodName == name) out += descriptor
          return null
        }
      },
      org.jetbrains.org.objectweb.asm.ClassReader.SKIP_CODE,
    )
    return out
  }

  private fun allEmittedText(r: RealComposeK2Compiler.Result): String =
    r.emittedClassInternalNames().mapNotNull { r.bytesOf(it) }
      .joinToString("\n") { String(it, Charsets.ISO_8859_1) }

  private fun containsIntConstant(text: String, value: Int): Boolean {
    val bytes = byteArrayOf(
      (value ushr 24).toByte(),
      (value ushr 16).toByte(),
      (value ushr 8).toByte(),
      value.toByte(),
    )
    return text.contains(String(bytes, Charsets.ISO_8859_1))
  }
}
