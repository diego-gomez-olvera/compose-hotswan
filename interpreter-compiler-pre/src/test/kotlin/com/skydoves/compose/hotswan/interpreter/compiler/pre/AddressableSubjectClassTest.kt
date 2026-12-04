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
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * The producer's addressability gate, asserted against real anonymous and local classes.
 *
 * [isAddressableSubjectClass] is the producer's re-derivation of
 * `ReloadableAdapterInjector.addressableReceiverClassOf`, and the two builds share no code. It decides
 * whether a class's `@Composable` members may become manifest subjects at all, and it must refuse exactly
 * what the adapter refuses: a member of an anonymous or local class has an fq-name that does not identify
 * it within its file, so two of them mint the same key string and a stream installed under it can address
 * the wrong body.
 *
 * The predicate is tested directly, on IR the real frontend produced, because the manifest walk descends
 * only through `IrClass.declarations` and an anonymous/local class is never in one (it lives inside an
 * expression). The end-to-end absence of such subjects is pinned by
 * [OpStreamManifestMemberSubjectTest]'s `a member of an anonymous or local class is never a subject`; this
 * file pins that the guard behind that structural fact is itself correct, so a future widening of the walk
 * lands on a refusal rather than on a shared key.
 */
class AddressableSubjectClassTest {

  private val fixture = """
    package demo

    interface Provider { fun item(): String }

    // Named, top level — addressable.
    class Card { class Inner ; companion object { fun make(): String = "x" } }
    object Panel

    // Anonymous — `<no name provided>`; two of them in one file share every name they have.
    val first: Provider = object : Provider { override fun item(): String = "1" }
    val second: Provider = object : Provider { override fun item(): String = "2" }

    // Local — its name repeats once per enclosing function.
    fun host(): String {
      class Local { fun item(): String = "L" }
      return Local().item()
    }
  """.trimIndent()

  @Test fun `named top-level, nested, companion and object classes are addressable`() {
    val verdicts = verdicts()

    assertEquals(
      "a named top-level class must be addressable — this is the whole member-subject admission. " +
        "Verdicts were $verdicts",
      mapOf(
        "Card" to true,
        "Inner" to true,
        "Companion" to true,
        "Panel" to true,
        "Provider" to true,
      ),
      verdicts.filterKeys { it in setOf("Card", "Inner", "Companion", "Panel", "Provider") },
    )
  }

  @Test fun `an anonymous object and a local class are refused`() {
    val verdicts = verdicts()

    assertEquals(
      "an ANONYMOUS object must be refused: its name is special (`<no name provided>`), so the two " +
        "`object : Provider` literals in this fixture are indistinguishable by fq-name and a subject key " +
        "minted for one could address the other. Verdicts were $verdicts",
      false,
      verdicts[ANONYMOUS],
    )
    assertEquals(
      "a LOCAL class must be refused: an `IrFunction` in its parent chain means its name is not unique " +
        "within the file either. Verdicts were $verdicts",
      false,
      verdicts["Local"],
    )
    assertEquals(
      "the fixture must actually contain both refused shapes, or the assertions above are vacuous. " +
        "Verdicts were $verdicts",
      setOf(ANONYMOUS, "Local"),
      verdicts.keys.filter { it == ANONYMOUS || it == "Local" }.toSet(),
    )
  }

  // ── harness ──────────────────────────────────────────────────────────────────────────────────────────

  /** How a special (anonymous) class name is rendered, collapsed so two of them collide into one entry. */
  private val ANONYMOUS = "<special>"

  /**
   * `<class name> → isAddressableSubjectClass(it)` for every `IrClass` in the module, walked with a full IR
   * visitor, not through `declarations`, so the anonymous and local ones are reached.
   */
  private fun verdicts(): Map<String, Boolean> {
    val out = LinkedHashMap<String, Boolean>()
    compile(
      object : IrGenerationExtension {
        override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
          moduleFragment.acceptChildrenVoid(
            object : IrVisitorVoid() {
              override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)
              override fun visitClass(declaration: IrClass) {
                val name = if (declaration.name.isSpecial) ANONYMOUS else declaration.name.asString()
                out[name] = isAddressableSubjectClass(declaration)
                declaration.acceptChildrenVoid(this)
              }
            },
          )
        }
      },
    )
    return out
  }

  private fun compile(capture: IrGenerationExtension) {
    val workDir = File("build/addressable-subject-class/${System.nanoTime()}").apply {
      deleteRecursively()
      mkdirs()
    }
    val outDir = File(workDir, "build/classes").apply { mkdirs() }
    val srcDir = File(workDir, "src").apply { mkdirs() }
    File(srcDir, "Fixture.kt").writeText(fixture)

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

    val disposable = Disposer.newDisposable("AddressableSubjectClassTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "addressable-subject-class-test-module")
        put(JVMConfigurationKeys.OUTPUT_DIRECTORY, outDir)
        put(JVMConfigurationKeys.JVM_TARGET, JvmTarget.JVM_17)
        put(
          CommonConfigurationKeys.LANGUAGE_VERSION_SETTINGS,
          LanguageVersionSettingsImpl(LanguageVersion.LATEST_STABLE, ApiVersion.LATEST_STABLE),
        )
        addJvmClasspathRoots(
          System.getProperty("java.class.path").orEmpty()
            .split(File.pathSeparator)
            .filter { it.isNotBlank() }
            .map { File(it) }
            .filter { it.exists() },
        )
        addKotlinSourceRoot(srcDir.absolutePath)
        put(JVMConfigurationKeys.JDK_HOME, File(System.getProperty("java.home")))
        configureJdkClasspathRoots()
      }
      configuration.registerIrExtensionsForTest(capture)
      val ok = compileForTest(configuration, disposable)
      check(ok) { "fixture must compile: $messages" }
    } finally {
      Disposer.dispose(disposable)
    }
  }
}
