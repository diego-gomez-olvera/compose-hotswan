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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Producer half of receiver keys: the receiver is in the key and in the block's parameter frame.
 *
 * The funKey formula lives in three builds that cannot share a constant: `FunKey.composableFunKeyString`
 * (`:interpreter-compiler`), [OpStreamProducer.stableKey] (here) and `hotswanFunKey` (the Kotlin/Native
 * runtime). A change in one and not the others gives a build that reports a reload it silently never
 * performs. This is the producer's share of the contract, asserted on the manifest the device consumes:
 *
 *  - the key carries `^ext:`/`^ctx:` tokens, in receivers-then-params order, so an extension composable
 *    does not share a key with a same-named top-level one. The expected strings are spelled out verbatim
 *    rather than recomputed, because this module and `:interpreter-compiler` must agree on a literal; the
 *    registrar side pins the identical strings in `RealComposeReceiverKeyAdmissionTest`.
 *  - the frame leads with the receivers, so `OP_LOAD_PARAM 0` on an extension composable is its receiver
 *    and `valueParamCount` counts it. The adapter numbers its baseline's `a1..aM` slots over the same list,
 *    and the runtime casts the installed block to `FunctionM+2`, so a frame one slot narrower than the
 *    block is a `ClassCastException` at render, not a coverage loss.
 *
 * Non-vacuity is structural: `Leaf(this, tag)` cannot convert at all unless the receiver is a live frame
 * slot (otherwise the receiver read resolves to no param index and the whole body bails), so
 * `covered = true` on that fixture is only reachable with receivers in the frame.
 *
 * Context parameters are absent from this file. The `^ctx:` half is covered by
 * `RealComposeReceiverKeyAdmissionTest` in `:interpreter-compiler`, and the two modules are held to the
 * same marker literals by `ReceiverTokenCrossBuildParityTest`.
 */
class OpStreamProducerReceiverFrameTest {

  private val fixture = mapOf(
    "Receivers.kt" to """
      package demo

      import androidx.compose.runtime.Composable

      // Forwards its RECEIVER and its parameter to a leaf. The receiver read is the load-bearing part:
      // without a frame slot for it, `argSource` resolves nothing and the body bails.
      @Composable fun String.Row(tag: String) { Leaf(this, tag) }

      // The same fq-name with NO receiver — its key must not move, and it must stay distinct from the one
      // above (the two must never share ONE key string).
      @Composable fun Row(tag: String) { Leaf(tag, tag) }

      @Composable fun Leaf(a: String, b: String) { }
    """.trimIndent(),
  )

  // ── The key ───────────────────────────────────────────────────────────────────────────────────────────

  @Test
  fun extensionAndTopLevel_getDistinctKeys_andTheReceiverFreeOneDoesNotMove() {
    val decls = reloadableDecls(manifestFor("ext-keys", fixture))

    assertTrue(
      "the EXTENSION composable's key must carry its receiver under the `^ext:` marker — decls were " +
        "${decls.keys}",
      "demo.Row(^ext:kotlin.String,kotlin.String)" in decls,
    )
    assertTrue(
      "…and the receiver-free one must keep the key it has always had, or every already-registered id in " +
        "the system moves — decls were ${decls.keys}",
      "demo.Row(kotlin.String)" in decls,
    )
    assertNotEquals(
      "the two must be different strings — equal strings would cross-wire the two callees",
      "demo.Row(kotlin.String)",
      "demo.Row(^ext:kotlin.String,kotlin.String)",
    )
  }

  // ── The frame ─────────────────────────────────────────────────────────────────────────────────────────

  /**
   * The receiver is frame slot 0 and `valueParamCount` counts it.
   *
   * `Leaf(this, tag)` compiles to two `OP_LOAD_PARAM` pushes; if the frame led with the source param
   * instead, the receiver push would resolve nothing and the body would bail, so `covered` is itself part
   * of the assertion, and the `[8, 0, 8, 1]` prefix pins the order (receiver first), which is the property
   * the adapter's `a1..aM` numbering has to match.
   */
  @Test
  fun extensionFrame_leadsWithTheReceiver_andValueParamCountCountsIt() {
    val manifest = manifestFor("ext-frame", fixture)
    val decls = reloadableDecls(manifest)

    assertEquals(
      "the extension body must CONVERT — it forwards its receiver, which is only expressible when the " +
        "receiver has a frame slot. Manifest was:\n$manifest",
      true,
      decls["demo.Row(^ext:kotlin.String,kotlin.String)"]?.second,
    )
    val entry = composableEntry(manifest, "demo.Row(^ext:kotlin.String,kotlin.String)".hashCode())
      ?: error("no composables[] entry for the extension composable. Manifest was:\n$manifest")
    assertEquals(
      "`valueParamCount` must count the receiver: it is what selects the runtime's `interpretBlock<N>` " +
        "arity and what the block is cast to. Entry was:\n$entry",
      2,
      entry.valueParamCount,
    )
    assertEquals(
      "the two pushes must be `OP_LOAD_PARAM 0` (the RECEIVER) then `OP_LOAD_PARAM 1` (the parameter). " +
        "The reverse order renders the tag where the receiver belongs and is invisible to every other " +
        "check. Ops were: ${entry.ops}",
      listOf(8, 0, 8, 1),
      entry.ops.take(4),
    )
  }

  /** The receiver-free twin: same fq-name, unchanged frame, so the change cannot have moved it. */
  @Test
  fun receiverFreeFrame_isUnchanged() {
    val manifest = manifestFor("plain-frame", fixture)
    val entry = composableEntry(manifest, "demo.Row(kotlin.String)".hashCode())
      ?: error("no composables[] entry for the top-level composable. Manifest was:\n$manifest")

    assertEquals("a receiver-free composable's frame must be its source params alone", 1, entry.valueParamCount)
    assertEquals(
      "…and both pushes must read that one param. Ops were: ${entry.ops}",
      listOf(8, 0, 8, 0),
      entry.ops.take(4),
    )
  }

  // ── harness ───────────────────────────────────────────────────────────────────────────────────────────

  private class ComposableEntry(val valueParamCount: Int, val ops: List<Int>) {
    override fun toString(): String = "valueParamCount=$valueParamCount ops=$ops"
  }

  /** The `composables[]` row for [funKey], parsed off the manifest text, or null when absent. */
  private fun composableEntry(manifestText: String, funKey: Int): ComposableEntry? {
    val block = manifestText.substringAfter("\"funKey\": $funKey,", "").takeIf { it.isNotEmpty() } ?: return null
    val count = Regex(""""valueParamCount": (\d+)""").find(block)?.groupValues?.get(1)?.toInt() ?: return null
    val ops = Regex(""""ops": \[([^]]*)]""").find(block)?.groupValues?.get(1) ?: return null
    return ComposableEntry(
      count,
      ops.split(",").mapNotNull { it.trim().toIntOrNull() },
    )
  }

  private val declRowRegex =
    // Tolerant of fields after `covered`/`sigFp` on purpose: these tests pin what a decl means (its key,
    // fingerprint and coverage), not the row's trailing shape, so an additive schema field must not empty
    // every parse.
    Regex("""\{"key": "([^"]*)", "fp": "([0-9a-f]+)", "covered": (true|false)(?:, "sigFp": "([0-9a-f]+)")?[^}]*}""")

  private fun reloadableDecls(manifestText: String): Map<String, Pair<String, Boolean>> =
    declRowRegex.findAll(manifestText)
      .associate { m -> m.groupValues[1] to (m.groupValues[2] to (m.groupValues[3] == "true")) }

  private fun manifestFor(name: String, sources: Map<String, String>): String {
    val workDir = freshWorkDir(name)
    val outDir = File(workDir, "build/classes").apply { mkdirs() }
    val (ok, messages) = compile(workDir, outDir, sources)
    assertTrue("compile failed: $messages", ok)
    val manifest = OpStreamManifestWriter.outputFileFor(null, outDir)!!
    assertTrue("manifest file must be written at $manifest; messages were $messages", manifest.isFile)
    return manifest.readText()
  }

  private fun compile(
    workDir: File,
    outDir: File,
    sources: Map<String, String>,
  ): Pair<Boolean, List<String>> {
    val srcDir = File(workDir, "src").apply { mkdirs() }
    sources.forEach { (name, text) -> File(srcDir, name).writeText(text) }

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

    val disposable = Disposer.newDisposable("OpStreamProducerReceiverFrameTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-receiver-frame-test-module")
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
      configuration.registerIrExtensionsForTest(OpStreamManifestExtension(outDir, messageCollector = collector))
      val ok = compileForTest(configuration, disposable)
      return ok to messages.toList()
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
    File("build/op-stream-receiver-frame-test/$name-${System.nanoTime()}").apply {
      deleteRecursively()
      mkdirs()
    }
}
