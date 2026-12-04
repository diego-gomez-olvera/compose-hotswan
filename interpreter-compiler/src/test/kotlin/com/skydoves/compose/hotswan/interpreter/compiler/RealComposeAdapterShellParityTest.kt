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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Reaches `adapted > 0` through the real Compose lowering, and so can see an op-19 id derived from a real
 * adapter shell.
 *
 * Two preconditions make that possible:
 * 1. [RealComposeK2Compiler.hotswanRuntimeStub] declares `HotSwanBlocks.blockFor`, so
 *    `ReloadableAdapterInjector.available` is true and the adapter pass inspects bodies.
 * 2. The Kotlin/JVM Compose lowering emits no top-level `$composer` local: it marks the `$composer` value
 *    parameter `[assignable]` and reassigns it in place (`SET_VAR '$composer ... [assignable]'` from
 *    `startRestartGroup`), and only Kotlin/Native's lowering routes it through a declared local. The adapter pass
 *    accepts both shapes.
 *
 * The adapter's `a1..aN: Any?` shell re-signs every capturing lambda's op-19 id, so it has to be checked as the
 * real lowering produces it, not only as a hand-written imitation ([MakeLambdaAdapterShellCaptureSigTest]).
 *
 * ## What this asserts
 *
 * The subject is the hardest reachable shape: a defaulted-param `@Composable` (so Compose appends `$default` and
 * the adapter must lift the default-init out of the body) holding a capturing non-composable lambda (so
 * `ComposerLambdaMemoization` rewrites it into a `remember`/`cache`d lambda whose synthetic wrapper shares its
 * source span, and the capture must survive the shell's erasure).
 *
 * Then, end to end:
 *  - the real lowering adapts every candidate: `adapted == candidates`, zero contract-break exclusions;
 *  - the capturing lambda registers under the id the pre-Compose producer computes from source
 *    (`count:kotlin.Int`, the source param), not the shell's erased slot (`a1:kotlin.Any`);
 *  - the factory at that id really produces the user's lambda, shown by invoking it. A present id is not enough:
 *    a displaced memoization wrapper can register a perfectly addressed factory that returns
 *    `Function0<Function0<Unit>>` and silently does nothing.
 */
class RealComposeAdapterShellParityTest {

  @get:Rule val tmp = TemporaryFolder()

  private val fileName = "Screen.kt"

  /**
   * `Defaulted` is the subject: one defaulted source param, captured by a non-composable lambda argument. `Plain`
   * is the control (no default, same capture shape), so a regression that only breaks the `$default` lift is
   * distinguishable from one that breaks the shell signature generally.
   */
  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable

    object Sink {
      @JvmField var last: Int = -1
    }

    @Composable fun Btn(onClick: () -> Unit) { }

    @Composable fun Defaulted(count: Int = 7) {
      Btn(onClick = { Sink.last = count + 100 })
    }

    @Composable fun Plain(other: Int) {
      Btn(onClick = { Sink.last = other + 200 })
    }
  """

  @Test fun `a defaulted-param composable's capturing lambda signs its op-19 id as the producer does`() {
    val workDir = tmp.newFolder("shell-parity")
    val r = RealComposeK2Compiler.compile(
      workDir = workDir,
      moduleName = "shellparity",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (fileName to fixture),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)

    // ── (1) The real lowering must actually adapt. Everything below is vacuous otherwise. ────────────────
    val json = File(r.moduleBuildDir, AdapterSubjectsManifestWriter.EXCLUSIONS_RELATIVE_PATH)
      .takeIf { it.exists() }?.readText() ?: ""
    val adapted = r.pluginLog.count { "generated reloadable adapter for" in it }
    assertEquals(
      "the REAL Compose lowering must yield a real adapter shell for all 3 composables. 0 here means the " +
        "group-composer holder was not found in the Kotlin/JVM reassigned-parameter shape, which is the " +
        "exact latent defect this test exists to keep closed. Exclusion sidecar was:\n$json",
      3,
      adapted,
    )
    assertTrue(
      "no candidate may decline as a composer-holder CONTRACT BREAK on a stock Compose lowering:\n$json",
      "COMPOSER_HOLDER_UNRECOGNIZED" !in json,
    )
    assertTrue(
      "and none may decline at all — a silent decline here is a coverage hole:\n$json",
      json.isEmpty() || "\"adapted\": 3" in json,
    )
    // The shell must be what the thunk injector saw, otherwise the capture below would sign as a plain param and
    // this test would pass for the wrong reason.
    val census = requireNotNull(r.registrarCensusLine) { "no registrar census in ${r.pluginLog}" }
    assertTrue(
      "the census must report de-erased adapter-shell capture slots — that counter is non-zero ONLY if a " +
        "REAL shell was present when the lambda was signed; got: $census",
      Regex("([1-9]\\d*) adapter-shell capture slot\\(s\\) de-erased").containsMatchIn(census),
    )

    // ── (2) op-19 parity: the id the pre-Compose producer computes from source, and nothing else. ────────
    val srcFile = File(File(workDir, "src"), fileName)
    val src = srcFile.readText()
    // One loader for both the registrar run and the `demo.Sink` read below. Two `classLoaderFor` calls would mint
    // two independent `demo.Sink` classes, and the side effect would land on the other one.
    val loader = RealComposeK2Compiler.classLoaderFor(r)
    val lambdas = RealComposeK2Compiler.runRegistrarAndCollectLambdas(r, loader)

    val defaultedSpan = "{ Sink.last = count + 100 }"
    val defaultedStart = src.indexOf(defaultedSpan)
    require(defaultedStart >= 0) { "subject lambda literal not found in the written fixture" }

    val producerId = fp(srcFile.absolutePath, src, defaultedSpan, "count:kotlin.Int")
    val erasedId = fp(srcFile.absolutePath, src, defaultedSpan, "a1:kotlin.Any")

    assertNotNull(
      "the capture of a DEFAULTED param inside a REAL adapter shell must sign as the source param " +
        "`count:kotlin.Int` — the signature the PRE-Compose producer emits in its op-19. Wanted " +
        "$producerId; registered = ${lambdas.keys}. Any other id is one no op-stream addresses, so the " +
        "whole stream is refused at install and the edit silently stays stale.",
      lambdas[producerId],
    )
    assertNull(
      "nothing may remain registered under the shell's ERASED slot signature `a1:kotlin.Any` ($erasedId) " +
        "— that id is unreachable from any op-stream, so it would be a dead registration",
      lambdas[erasedId],
    )

    val plainSpan = "{ Sink.last = other + 200 }"
    val plainStart = src.indexOf(plainSpan)
    require(plainStart >= 0) { "control lambda literal not found in the written fixture" }
    assertNotNull(
      "the CONTROL (non-defaulted) capture must sign as `other:kotlin.Int` too — so a failure above is " +
        "attributable to the `\$default` lift specifically rather than to shell signing in general. " +
        "Registered = ${lambdas.keys}",
      lambdas[fp(srcFile.absolutePath, src, plainSpan, "other:kotlin.Int")],
    )

    // ── (3) The factory at that id must produce the user's lambda, not a memoization wrapper. ────────────
    val sink = loader.loadClass("demo.Sink")
    val lastField = sink.getField("last").apply { isAccessible = true }
    lastField.setInt(null, -1)
    val produced = lambdas.getValue(producerId).invoke(arrayOf<Any?>(5))
    assertTrue(
      "the registered factory must hand back the user's `() -> Unit`, not a wrapper around it (the " +
        "Compose-memoization defect returned Function0<Function0<Unit>> and erasure hid it); got " +
        (produced?.javaClass?.name ?: "null"),
      produced is Function0<*>,
    )
    (produced as Function0<*>).invoke()
    assertEquals(
      "invoking the produced lambda must run the USER's body with the capture handed in at call time " +
        "(5 + 100), proving the id maps to a live, correctly-rebound lambda rather than a plausible shell",
      105,
      lastField.getInt(null),
    )
  }

  /**
   * The op-19 formula via [MakeLambdaFingerprintOracle], this module's single independent re-derivation, so a drift
   * in either compiler half is caught here. [srcText] is needed because the key is only defined when the span text
   * occurs exactly once in its file; the oracle fails loudly otherwise rather than inventing an id.
   */
  private fun fp(path: String, srcText: String, span: String, captureSig: String): Int =
    MakeLambdaFingerprintOracle.fingerprintOfSpan(path, srcText, span, captureSig)
}
