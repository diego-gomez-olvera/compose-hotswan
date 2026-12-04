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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Diagnostics tests for [ComposableThunkInjector] and the sidecar writers. Both failure modes covered here
 * are invisible rather than wrong:
 *
 *  1. Lost diagnostics. kotlinc runs inside the Kotlin daemon, whose stdout is never plumbed into the Gradle
 *     log, so a `System.out.println` diagnostic such as *"`HotSwanExitRegistry` object absent, registrar(s)
 *     left a no-op"* (the one condition under which hot reload silently does nothing) would never be seen.
 *     These tests assert the messages arrive on the compiler's
 *     [org.jetbrains.kotlin.cli.common.messages.MessageCollector], the channel Gradle actually renders, and
 *     at a severity that matches the consequence.
 *  2. Stale sidecars. `build/` is not cleaned between builds, so a failed manifest write whose error is
 *     dropped leaves *"the previous build's manifest, read as current"*, which downstream gates cannot
 *     distinguish from a fresh one. A failed write must leave the file absent and say so.
 *
 * Severity is asserted, not just presence: `STRONG_WARNING` is the only warning severity that survives
 * `-nowarn`, which is the property "your hot reloads do nothing" needs. Conversely a healthy build must emit
 * none of them, because under `allWarningsAsErrors` a false positive fails a user's compile.
 */
class DiagnosticSurfaceTest {

  @get:Rule val tmp = TemporaryFolder()

  /** The markers + `Composer`, but deliberately without `HotSwanExitRegistry`; see [registrySource]. */
  private val runtimeSources = mapOf(
    "Runtime.kt" to """
      package com.skydoves.compose.hotswan.reload
      annotation class ComposableThunk
      annotation class HotSwanExitRegistrarFn
    """,
    "Composer.kt" to """
      package androidx.compose.runtime
      interface Composer
    """,
  )

  /** The registry the injector fills. Present ⇒ healthy module; absent ⇒ the EXIT registrars are no-ops. */
  private val registrySource = "Registry.kt" to """
    package com.skydoves.compose.hotswan.reload
    import androidx.compose.runtime.Composer
    object HotSwanExitRegistry {
      fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Unit) {}
      fun registerContent(id: Int, invoker: (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit) {}
    }
  """

  /** A hand-declared registrar plus one `@ComposableThunk` EXIT target for it to fill. */
  private val appSources = mapOf(
    "Exits.kt" to """
      package demo
      import androidx.compose.runtime.Composer
      import com.skydoves.compose.hotswan.reload.ComposableThunk
      import com.skydoves.compose.hotswan.reload.HotSwanExitRegistrarFn
      @ComposableThunk
      fun Label(text: String, composer: Composer) {}
      @HotSwanExitRegistrarFn
      fun registerDemoExits() {}
    """,
  )

  private fun compile(dir: String, sources: Map<String, String>): K2PluginCompiler.Result =
    K2PluginCompiler.compile(
      workDir = tmp.newFolder(dir),
      moduleName = "diag",
      sources = sources,
      pluginOptions = listOf("injectReloadAdapter=true"),
    )

  private fun strongWarnings(r: K2PluginCompiler.Result): List<String> =
    r.messages.filter { it.startsWith("STRONG_WARNING") && "HotSwan" in it }

  // ── A missing EXIT registry is reported ────────────────────────────────────────────────────────────

  @Test
  fun `a missing HotSwanExitRegistry is a STRONG_WARNING on the MessageCollector, not a lost println`() {
    // The runtime marker annotations resolve (so the registrar is discovered and filled) but the registry
    // object does not: the skew that leaves every registrar an empty function.
    val r = compile("exit-blackout", runtimeSources + appSources)
    assertTrue("compile must still succeed — a diagnostic may never fail a build: ${r.messages}", r.exitOk)

    val strong = strongWarnings(r)
    assertEquals(
      "exactly ONE strong warning must name the blackout (not one per registrar); got $strong",
      1,
      strong.size,
    )
    val msg = strong.single()
    // Behaviour, not exact wording: it must name the missing symbol, say reload does nothing, and point at
    // the runtime dependency rather than leaving the user to audit their own composables.
    assertTrue("must name the missing runtime symbol: $msg", "HotSwanExitRegistry" in msg)
    assertTrue("must say the registrars were left a no-op: $msg", "NO-OP" in msg)
    assertTrue("must state the user-visible consequence: $msg", "HOT RELOAD WILL DO NOTHING" in msg)
    assertTrue("must point at the remedy (the runtime dependency): $msg", "runtime" in msg)
    // It must be on the collector, at a severity `-nowarn` cannot suppress.
    assertTrue("must be STRONG_WARNING so `-nowarn` cannot hide it: $msg", msg.startsWith("STRONG_WARNING"))
  }

  @Test
  fun `a healthy module emits no strong warning`() {
    // Same module, registry present. An absence-only assertion would be vacuous on its own, which is why
    // the test above proves the positive first; together they show the signal tracks the condition.
    val r = compile("exit-healthy", runtimeSources + mapOf(registrySource) + appSources)
    assertTrue("compile must succeed: ${r.messages}", r.exitOk)
    assertTrue(
      "a healthy build must stay silent — under `allWarningsAsErrors` a false positive FAILS the user's " +
        "compile; got ${strongWarnings(r)}",
      strongWarnings(r).isEmpty(),
    )
  }

  @Test
  fun `the registrar census reaches the MessageCollector at INFO`() {
    // The registrar summary must be a real compiler message, at INFO, so it is discoverable with `--info`
    // without adding a line to every healthy build's output.
    val r = compile("census", runtimeSources + mapOf(registrySource) + appSources)
    assertTrue("compile must succeed: ${r.messages}", r.exitOk)

    val census = r.messages.filter { "generated EXIT registrar" in it }
    assertEquals("exactly one registrar census line expected; got $census", 1, census.size)
    assertTrue(
      "the census must be INFO — WARNING would make every healthy build noisy: ${census.single()}",
      census.single().startsWith("INFO"),
    )
    assertTrue(
      "the census must carry the HotSwan tag so it is greppable: ${census.single()}",
      "[HotSwan v2]" in census.single(),
    )
  }

  // ── A failed sidecar write must leave the file absent, never stale ────────────────────────────────────────

  @Test
  fun `a failed exit-registrar manifest write deletes the sidecar and warns`() {
    // Force the write to fail the one way that is portable and needs no permission games: occupy the exact
    // output path with a directory, so `writeText` throws. This stands in for the real cases (unwritable
    // dir, full disk), which could otherwise leave a previous build's json on disk and silently in use.
    val workDir = tmp.newFolder("manifest-write-fails")
    val manifestPath = File(File(workDir, "build"), ExitRegistrarManifestWriter.RELATIVE_PATH)
    assertTrue("could not stage the blocking directory at $manifestPath", manifestPath.mkdirs())

    val r = K2PluginCompiler.compile(
      workDir = workDir,
      moduleName = "diag",
      sources = runtimeSources + mapOf(registrySource) + appSources,
      pluginOptions = listOf("injectReloadAdapter=true"),
    )
    assertTrue("a sidecar failure must NEVER fail the compile: ${r.messages}", r.exitOk)

    val warned = r.messages.filter {
      it.startsWith("WARNING") && "HotSwan" in it && "exit-registrars.json" in it
    }
    assertEquals("the failed write must be reported exactly once; got $warned", 1, warned.size)
    assertTrue("must say the write failed: ${warned.single()}", "failed to write" in warned.single())
    assertTrue(
      "must state that the stale file was removed — 'absent' is detectable downstream, 'stale' is not: " +
        warned.single(),
      "deleted" in warned.single(),
    )
    assertFalse(
      "the blocking/stale sidecar must be GONE, so no downstream gate can read it as this build's",
      manifestPath.exists(),
    )
  }

  @Test
  fun `a failed adapter-subjects manifest write deletes the sidecar and strongly warns`() {
    // Same forced failure on the sibling sidecar. This one is a STRONG_WARNING because a stale
    // `op-stream-adapter-subjects.json` makes the iOS fast-path and IDE pre-gates run the link-free fast
    // phase against a binary with zero reload sites: a push that reports "Applied" over an unchanged screen.
    val workDir = tmp.newFolder("subjects-write-fails")
    val subjectsPath = File(File(workDir, "build"), AdapterSubjectsManifestWriter.RELATIVE_PATH)
    assertTrue("could not stage the blocking directory at $subjectsPath", subjectsPath.mkdirs())

    val r = K2PluginCompiler.compile(
      workDir = workDir,
      moduleName = "diag",
      sources = runtimeSources + mapOf(registrySource) + appSources,
      pluginOptions = listOf("injectReloadAdapter=true"),
    )
    assertTrue("a sidecar failure must NEVER fail the compile: ${r.messages}", r.exitOk)

    val warned = r.messages.filter {
      it.startsWith("STRONG_WARNING") && "HotSwan" in it && "SUBJECT manifest" in it
    }
    assertEquals("the failed subjects write must be reported exactly once; got $warned", 1, warned.size)
    assertTrue("must say the write failed: ${warned.single()}", "failed to write" in warned.single())
    assertTrue("must state that the stale file was removed: ${warned.single()}", "deleted" in warned.single())
    assertFalse(
      "the blocking/stale subjects sidecar must be GONE — the gates trust whatever is at this path",
      subjectsPath.exists(),
    )
  }

  @Test
  fun `a healthy build writes both sidecars and reports no sidecar warning`() {
    // The control for the two tests above: with nothing blocking the path, both sidecars are produced and
    // the failure diagnostics stay quiet. Without this, a plugin that stopped writing sidecars entirely
    // would still satisfy the "warns on failure" assertions.
    val r = compile("sidecars-healthy", runtimeSources + mapOf(registrySource) + appSources)
    assertTrue("compile must succeed: ${r.messages}", r.exitOk)

    assertTrue("exit-registrars.json must exist on a healthy build", r.exitRegistrarsJson.exists())
    assertTrue(
      "no sidecar failure may be reported on a healthy build; got " +
        "${r.messages.filter { "failed to write" in it }}",
      r.messages.none { "failed to write" in it },
    )
  }
}
