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
@file:OptIn(org.jetbrains.kotlin.K1Deprecation::class)

package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.config.addKotlinSourceRoot
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.cli.jvm.config.addJvmClasspathRoots
import org.jetbrains.kotlin.cli.jvm.config.configureJdkClasspathRoots
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.ApiVersion
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.JVMConfigurationKeys
import org.jetbrains.kotlin.config.JvmTarget
import org.jetbrains.kotlin.config.LanguageVersion
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **Generic-callee erasure, producer goldens.**
 *
 * An op-stream carries no type arguments, but a generic `@Composable` callee is still dispatchable: the
 * registrar's stored invoker is a statically-typed IR call baked in at build time, so it picks the type
 * arguments itself, once, from each parameter's declared bound. The stream never has to name a type.
 *
 * Each test is a discriminator paired with its own control, so neither direction of drift passes:
 *  - `admittedGenericCalleesConvert` goes red if a blanket generic refusal comes back (over-rejecting);
 *  - `unsoundGenericShapesStillBail` goes red if the gate is dropped outright (over-accepting), and each of
 *    its shapes is a distinct unsoundness, so it also localizes which rule was lost;
 *  - `admissionMatchesTheSharedGolden` pins this module's verdicts to the literal table
 *    `GenericErasureAdmissionOracle` asserts verbatim in `:interpreter-compiler`, which is the only thing
 *    that can catch the two halves drifting apart (each self-consistent, both suites green, production
 *    false-covered). A bound such as `UIKitView<T : UIView>` admitted by one half and not the other makes
 *    the caller's whole op-stream a device refusal on every reload.
 *
 * Same in-process K2 harness as the other producer goldens.
 */
class OpStreamProducerGenericErasureGoldenTest {

  private val OP_INVOKE_COMPOSABLE = 4
  private val OP_LOAD_CONST = 7
  private val OP_INVOKE_COMPOSABLE_STACK = 9

  private val fixtures = mapOf(
    "GenericFixtures.kt" to """
      package com.skydoves.compose.hotswan.reload

      import androidx.compose.runtime.Composable
      import androidx.compose.ui.Modifier

      interface Bound { val tag: String }
      interface Other
      class BoundImpl : Bound, Other { override val tag: String = "b" }

      // ── ADMIT — every type parameter has one sound erasure, and no value param is a bare `T`.
      @Composable fun <T> GenUnbounded(label: String) { }
      @Composable fun <T : Bound> GenBoundedPlain(label: String) { }
      @Composable fun <T : Bound> GenBoundedNested(factory: () -> T, label: String) { }

      // ── REFUSE — each shape has a concrete unsoundness, not merely a missing implementation.
      // (`reified` cannot appear here: the language requires `inline`, which the leaf admission already
      //  refuses for an unrelated reason. It is pinned by the shared verdict table + the explicit
      //  `tp.isReified` clause both halves carry.)
      @Composable fun <T : Bound> GenBareParam(value: T) { }
      @Composable fun <T> GenSelfReferentialBound(label: String) where T : Comparable<T> { }
      @Composable fun <T> GenIntersectionBound(label: String) where T : Bound, T : Other { }

      // ── HOSTS — one enclosing @Composable per callee; the host converts iff its callee is admitted.
      @Composable fun HostUnbounded() { GenUnbounded<String>("u") }
      @Composable fun HostBoundedPlain() { GenBoundedPlain<BoundImpl>("p") }
      @Composable fun HostBoundedNested() { GenBoundedNested({ BoundImpl() }, "n") }
      @Composable fun HostBareParam(v: BoundImpl) { GenBareParam(v) }
      @Composable fun HostSelfReferentialBound() { GenSelfReferentialBound<String>("s") }
      @Composable fun HostIntersectionBound() { GenIntersectionBound<BoundImpl>("i") }

      // ── CONTROL — a NON-generic callee of the same arity, unaffected by any of this.
      @Composable fun Plain(label: String) { }
      @Composable fun HostPlain() { Plain("c") }
    """.trimIndent(),
  )

  /**
   * `reified` needs `inline`, which the leaf admission already refuses for an unrelated reason, so a source
   * fixture cannot isolate it; it is pinned by the shared verdict table instead (`GenReified=REFUSE`) and
   * by the explicit `tp.isReified` clause both halves carry.
   */
  @Test
  fun admittedGenericCalleesConvert() {
    val (ok, messages, out) = compileAndProduce(freshWorkDir("generic"))
    assertTrue("compile failed: $messages", ok)

    // The control first: if this fails, the fixture/harness is broken, not the admission.
    assertNotNull(
      "the non-generic control must convert; messages=$messages produced=${out.produced.keys}",
      out.produced["HostPlain"],
    )

    // `<T>` erases to `Any?`, `<T : Bound>` to `Bound`: both dispatchable, so the host converts. The exit id
    // is the ordinary funKey: erasure never touches it (a param renders by `classFqName` either way).
    val unboundedId = "com.skydoves.compose.hotswan.reload.GenUnbounded(kotlin.String)".hashCode()
    assertEquals(
      OpStreamModel(intArrayOf(OP_INVOKE_COMPOSABLE, unboundedId, 1, 0), listOf(Const.S("u")), 0),
      out.produced.getValue("HostUnbounded"),
    )
    val boundedId = "com.skydoves.compose.hotswan.reload.GenBoundedPlain(kotlin.String)".hashCode()
    assertEquals(
      OpStreamModel(intArrayOf(OP_INVOKE_COMPOSABLE, boundedId, 1, 0), listOf(Const.S("p")), 0),
      out.produced.getValue("HostBoundedPlain"),
    )

    // The callees themselves are manifest subjects too (a generic @Composable is not a dead end).
    assertEquals(
      GenericErasureAdmissionMirror.GOLDEN_FUN_KEY_STRING,
      out.stableKeys["GenBoundedNested"],
    )
    assertEquals(GenericErasureAdmissionMirror.GOLDEN_FUN_KEY, out.funKeys["GenBoundedNested"])
  }

  /** Each shape has a distinct unsoundness, so a single lost clause fails exactly one assertion. */
  @Test
  fun unsoundGenericShapesStillBail() {
    val (ok, messages, out) = compileAndProduce(freshWorkDir("genericbail"))
    assertTrue("compile failed: $messages", ok)

    // Bare `T` converts: the funKey token carries the type parameter's identity (`?<idx>`/`?c<idx>`), so
    // `<A,B> F(a:A,b:B)` renders `(?0,?1)` and `<A> F(a:A,b:A)` `(?0,?0)`, which makes a cross-wire between
    // them unrepresentable.
    assertTrue(
      "a bare-`T` value param converts under the identity token; saw ${out.produced["HostBareParam"]}",
      out.produced["HostBareParam"] != null,
    )
    // A self-referential bound would leave the callee's own type-parameter symbol dangling in the registrar.
    assertNull(
      "`T : Comparable<T>` has no dangling-free erasure → must BAIL, saw ${out.produced["HostSelfReferentialBound"]}",
      out.produced["HostSelfReferentialBound"],
    )
    // An intersection bound has no single IrType; either half violates the other.
    assertNull(
      "`where T : A, T : B` has no single-type erasure → must BAIL, saw ${out.produced["HostIntersectionBound"]}",
      out.produced["HostIntersectionBound"],
    )
    // Control: the admitted neighbours in the same compile still convert, so a blanket over-rejection
    // (everything generic bails again) fails here rather than passing this test.
    assertNotNull("HostUnbounded must still convert", out.produced["HostUnbounded"])
    assertNotNull("HostBoundedNested must still convert", out.produced["HostBoundedNested"])
  }

  /**
   * The cross-module pin. `GenericErasureAdmissionOracle` in `:interpreter-compiler` asserts this same list
   * against its production predicate, so the two halves cannot drift apart while both suites stay green.
   */
  @Test
  fun admissionMatchesTheSharedGolden() {
    val (ok, messages, out) = compileAndProduce(freshWorkDir("genericgolden"))
    assertTrue("compile failed: $messages", ok)

    // Derive this module's verdicts from the production predicate, via the observable it drives: a host
    // converts iff its callee was admitted. `GenReified` has no host (see the note above) and is carried by
    // the table alone.
    val hostOf = mapOf(
      "GenBareParam" to "HostBareParam",
      "GenBoundedNested" to "HostBoundedNested",
      "GenBoundedPlain" to "HostBoundedPlain",
      "GenIntersectionBound" to "HostIntersectionBound",
      "GenSelfReferentialBound" to "HostSelfReferentialBound",
      "GenUnbounded" to "HostUnbounded",
    )
    val verdicts = GenericErasureAdmissionMirror.GOLDEN_VERDICTS.map { row ->
      val name = row.substringBefore('=')
      val host = hostOf[name] ?: return@map row // GenReified: table-only
      "$name=" + if (out.produced[host] != null) "ADMIT" else "REFUSE"
    }
    assertEquals(
      "the producer's admission must match the shared golden byte-for-byte",
      GenericErasureAdmissionMirror.GOLDEN_VERDICTS,
      verdicts,
    )
    assertEquals(
      "the golden funKey string must hash to the golden id",
      GenericErasureAdmissionMirror.GOLDEN_FUN_KEY,
      GenericErasureAdmissionMirror.GOLDEN_FUN_KEY_STRING.hashCode(),
    )
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // In-process K2 (FIR) JVM compiler, mirroring OpStreamProducerScopedContentGoldenTest.
  // ─────────────────────────────────────────────────────────────────────────────
  private class Captured {
    val produced = LinkedHashMap<String, OpStreamModel?>()
    val stableKeys = LinkedHashMap<String, String?>()
    val funKeys = LinkedHashMap<String, Int?>()
  }

  private fun compileAndProduce(workDir: File): Triple<Boolean, List<String>, Captured> {
    val srcDir = File(workDir, "src").apply { mkdirs() }
    val outDir = File(workDir, "classes").apply { mkdirs() }
    fixtures.forEach { (name, text) -> File(srcDir, name).writeText(text) }

    val messages = mutableListOf<String>()
    val collector = object : MessageCollector {
      override fun clear() {}
      override fun hasErrors(): Boolean = messages.any { it.startsWith("ERROR:") }
      override fun report(
        severity: CompilerMessageSeverity,
        message: String,
        location: CompilerMessageSourceLocation?,
      ) {
        messages += "${severity.name}: $message"
      }
    }

    val captured = Captured()
    val disposable = Disposer.newDisposable("OpStreamProducerGenericErasureGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-producer-generic-test-module")
        put(JVMConfigurationKeys.OUTPUT_DIRECTORY, outDir)
        put(JVMConfigurationKeys.JVM_TARGET, JvmTarget.JVM_17)
        put(
          CommonConfigurationKeys.LANGUAGE_VERSION_SETTINGS,
          LanguageVersionSettingsImpl(LanguageVersion.LATEST_STABLE, ApiVersion.LATEST_STABLE),
        )
        addJvmClasspathRoots(hostClasspath())
        addKotlinSourceRoot(srcDir.absolutePath)
        put(JVMConfigurationKeys.JDK_HOME, File(System.getProperty("java.home")))
        configureJdkClasspathRoots()
      }
      configuration.registerIrExtensionsForTest(GenericProducerCaptureExtension(captured))
      val ok = compileForTest(configuration, disposable)
      return Triple(ok, messages.toList(), captured)
    } finally {
      Disposer.dispose(disposable)
    }
  }

  private fun hostClasspath(): List<File> =
    System.getProperty("java.class.path").orEmpty()
      .split(File.pathSeparator)
      .filter { it.isNotBlank() }
      .map { File(it) }
      .filter { it.exists() }

  private fun freshWorkDir(name: String): File =
    File("build/op-stream-producer-generic-test/$name-${System.nanoTime()}").apply {
      deleteRecursively()
      mkdirs()
    }

  /** Read-only extension: records model + stableKey + funKey for every top-level function. */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private class GenericProducerCaptureExtension(
    private val sink: Captured,
  ) : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
      for (file in moduleFragment.files) {
        for (decl in file.declarations) {
          if (decl is IrSimpleFunction) {
            val name = decl.name.asString()
            sink.produced[name] = OpStreamProducer.bodyToOpStream(decl)
            sink.stableKeys[name] = OpStreamProducer.stableKey(decl)
            sink.funKeys[name] = OpStreamProducer.funKeyFor(decl)
          }
        }
      }
    }
  }
}
