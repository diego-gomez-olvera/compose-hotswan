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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The loud failure for a broken group-composer contract.
 *
 * `ReloadableAdapterInjector.composerHolderOf` recognizes two real lowered shapes: a top-level `$composer` local
 * (Kotlin/Native) and an assignable `$composer` parameter reassigned by `startRestartGroup` (Kotlin/JVM). If the
 * Compose compiler ever emits a third, every composable declines and the socket fast reload leg goes dark.
 *
 * [AdapterSkipReasonCode.COMPOSER_HOLDER_UNRECOGNIZED] keeps that total blackout distinguishable from the benign
 * "this module has no adaptable composables". Both would otherwise render as the same
 * `0/N candidate @Composable(s); N left native [<code>=N]` summary line, differing only in a reason code in a
 * histogram or a JSON sidecar the user has no reason to open. A user must not have to know an internal artifact
 * exists to discover the product stopped working.
 *
 * This pins both halves of the discrimination:
 *  1. a body that is a lowered restartable composable (it has the `startRestartGroup` envelope) but whose
 *     composer holder is unrecognizable gives `COMPOSER_HOLDER_UNRECOGNIZED`, plus its own `STRONG_WARNING`
 *     separate from the summary line, saying that reload is disabled and that it is a version incompatibility
 *     rather than a fault in the user's code;
 *  2. a body with no envelope at all still gives the benign `NO_COMPOSER_LOCAL`, and no strong warning. This
 *     keeps (1) meaningful: if every unadaptable shape shouted, the shout would mean nothing.
 *
 * Hand-lowered fixtures, because this is the one shape the real Compose plugin can never emit, which is also
 * why the reassigned-parameter shape itself is pinned through the real plugin instead
 * ([RealComposeAdapterShellParityTest]): a Kotlin source parameter cannot be made assignable by hand.
 */
class AdapterComposerHolderContractTest {

  @get:Rule val tmp = TemporaryFolder()

  /** `$composer`: the parameter name Compose's IR phase uses (and the invariant sentinel looks for). */
  private val cmp = "`\$composer`"

  /**
   * The full adapter runtime the injector resolves, plus the EXIT registries the sibling thunk injector needs.
   * All of `HotSwanBlocks.blockFor` / `composableLambda` / `ComposableLambda` must be present or
   * `ReloadableAdapterInjector.available` is false and the pass no-ops before ever asking about a composer.
   */
  private val runtime = mapOf(
    "Composer.kt" to """
      package androidx.compose.runtime
      interface Composer {
        fun startRestartGroup(key: Int): Composer
        fun endRestartGroup(): ScopeUpdateScope?
        fun skipToGroupEnd()
      }
      interface ScopeUpdateScope
      annotation class Composable
      abstract class CompositionLocal<T>
      class ProvidableCompositionLocal<T> : CompositionLocal<T>()
    """,
    "Markers.kt" to """
      package com.skydoves.compose.hotswan.reload
      annotation class Reloadable
      annotation class ComposableThunk
      annotation class HotSwanExitRegistrarFn
    """,
    "Registry.kt" to """
      package com.skydoves.compose.hotswan.reload
      import androidx.compose.runtime.Composer
      import androidx.compose.runtime.CompositionLocal
      object HotSwanExitRegistry {
        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Unit) {}
        fun registerContent(id: Int, invoker: (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit) {}
      }
      object HotSwanCompositionLocalRegistry { fun register(id: Int, local: CompositionLocal<*>) {} }
      object HotSwanGetterRegistry { fun register(id: Int, getter: (Any?) -> Any?) {} }
    """,
    "HotSwanBlocks.kt" to """
      package com.skydoves.compose.hotswan.reload
      object HotSwanBlocks {
        fun blockFor(key: Int, baseline: Any): Any = baseline
      }
    """,
    "ComposableLambda.kt" to """
      package androidx.compose.runtime.internal
      import androidx.compose.runtime.Composer
      class ComposableLambda(val key: Int) {
        fun invoke(c: Composer, changed: Int): Any? = null
        fun invoke(p1: Any?, c: Composer, changed: Int): Any? = null
      }
      fun composableLambda(composer: Composer, key: Int, tracked: Boolean, block: Any): ComposableLambda =
        ComposableLambda(key)
    """,
  )

  /**
   * `HolderUnrecognized` is the contract violation: a real `startRestartGroup`/`endRestartGroup` envelope, but
   * the group composer is routed through a local named something else, so neither shape matches (no top-level
   * `$composer` local exists, and the `startRestartGroup` assignment's target is `other`, not the `$composer`
   * parameter). This is the structural stand-in for "Compose changed its codegen".
   *
   * `NoEnvelope` is the benign control: a composer parameter but no restart group at all, i.e. not a lowered
   * restartable composable in the first place.
   */
  private val fixture = """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer

    @Composable fun HolderUnrecognized($cmp: Composer) {
      var other: Composer = $cmp
      other = other.startRestartGroup(1)
      println("body")
      other.endRestartGroup()
    }

    @Composable fun NoEnvelope($cmp: Composer) { println("hi") }
  """

  @Test fun `an unrecognizable composer holder is a loud contract break, not a quiet exclusion`() {
    val workDir = tmp.newFolder("composer-holder")
    val r = K2PluginCompiler.compile(
      workDir = workDir,
      moduleName = "holder",
      sources = runtime + ("Shapes.kt" to fixture),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${r.messages}", r.exitOk)

    val reasons = reasonsByFqName(exclusionsJson(r))
    assertEquals(
      "a body WITH a startRestartGroup envelope whose composer holder is unrecognizable is a HotSwan/" +
        "Compose contract break, and must NOT be filed under the benign NO_COMPOSER_LOCAL bucket",
      "COMPOSER_HOLDER_UNRECOGNIZED",
      reasons["demo.HolderUnrecognized"],
    )
    assertEquals(
      "a body with NO restart-group envelope was never a lowered restartable composable, so it must stay " +
        "the BENIGN NO_COMPOSER_LOCAL — otherwise the loud signal fires on ordinary ineligible code and " +
        "stops meaning anything",
      "NO_COMPOSER_LOCAL",
      reasons["demo.NoEnvelope"],
    )

    // ── What the user sees: a dedicated STRONG_WARNING, separate from the summary line. ──────────────────
    val strong = r.messages.filter { it.startsWith("STRONG_WARNING") && "HotSwan" in it }
    assertEquals(
      "exactly ONE dedicated strong warning must be emitted for the contract break (not one per " +
        "composable — a module with 50 of them must not print 50 lines); got $strong",
      1,
      strong.size,
    )
    val msg = strong.single()
    // It must say reload is off, name the mechanism, and absolve the user's code. Asserted as behaviour, not
    // as an exact string, so wording can still be tuned.
    assertTrue("must state that hot reload is disabled: $msg", "HOT RELOAD IS DISABLED" in msg)
    assertTrue("must name the mechanism it could not find: $msg", "startRestartGroup" in msg)
    assertTrue(
      "must tell the user this is a version incompatibility, not their code, or they will hunt their own " +
        "composables for a fix that does not exist: $msg",
      "NOT something to fix in your" in msg,
    )
    // ── "reload is dead" and "every candidate broke this way" are different facts. ───────────────────────
    // Here 1 of 2 candidates broke and 0 adapted, so the message must say reload is dead (asserted above)
    // without claiming all candidates broke. Conflating the two renders a self-contradictory
    // "1 Compose-lowered @Composable(s) (ALL 2 candidate(s))", which discredits the whole warning.
    assertTrue(
      "must report the broken count against the candidate total, not claim ALL of them broke: $msg",
      "1 Compose-lowered @Composable(s) of 2 candidate(s)" in msg,
    )
    assertTrue("must NOT claim ALL candidates broke when only 1 of 2 did: $msg", "ALL " !in msg)
  }

  /**
   * The loud warning must not fire on a healthy build. That would make the mechanism net-harmful, and worse
   * than silence under `allWarningsAsErrors`, which promotes it to a build-breaking error.
   *
   * The trap: `startIdx`/`endIdx` are found with the deep `containsCall`, which descends into nested
   * declarations, while the holder probe `startRestartGroupAssignTarget` is own-level and (correctly) refuses
   * to. So a non-restartable composable that merely encloses a declaration carrying its own restart group could
   * satisfy `startIdx >= 0`, fail both holder shapes, and be reported as a compiler-codegen contract break.
   *
   * `EnclosesNestedEnvelope` below is exactly that shape: its own statements have no restart group, but a
   * local function inside it does. It must decline benignly, with no strong warning anywhere.
   */
  @Test fun `a body that merely ENCLOSES a nested restart group is not a contract break`() {
    val workDir = tmp.newFolder("composer-holder-nested")
    val r = K2PluginCompiler.compile(
      workDir = workDir,
      moduleName = "nested",
      sources = runtime + (
        "Nested.kt" to """
          package demo
          import androidx.compose.runtime.Composable
          import androidx.compose.runtime.Composer

          // NOT restartable itself — no restart group among its OWN statements. But the local function it
          // declares has a complete envelope, which the DEEP probe sees and attributes to the outer body.
          @Composable fun EnclosesNestedEnvelope($cmp: Composer) {
            fun nested(c: Composer) {
              var inner: Composer = c
              inner = inner.startRestartGroup(7)
              println("nested")
              inner.endRestartGroup()
            }
            nested($cmp)
          }
        """
        ),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${r.messages}", r.exitOk)

    val reasons = reasonsByFqName(exclusionsJson(r))
    assertEquals(
      "the outer composable has NO restart group at its own level, so it was never a lowered restartable " +
        "composable and must decline BENIGNLY. Reporting it as COMPOSER_HOLDER_UNRECOGNIZED attributes a " +
        "nested declaration's envelope to its parent and raises a top-severity alarm over a healthy build.",
      "NO_COMPOSER_LOCAL",
      reasons["demo.EnclosesNestedEnvelope"],
    )
    assertTrue(
      "no strong warning may be emitted for a healthy build — under `allWarningsAsErrors` this would FAIL " +
        "the user's compile; got ${r.messages.filter { it.startsWith("STRONG_WARNING") }}",
      r.messages.none { it.startsWith("STRONG_WARNING") && "HotSwan" in it },
    )
  }

  @Test fun `a module whose composables are merely ineligible gets NO strong warning`() {
    val workDir = tmp.newFolder("composer-holder-benign")
    val r = K2PluginCompiler.compile(
      workDir = workDir,
      moduleName = "benign",
      sources = runtime + (
        "Benign.kt" to """
          package demo
          import androidx.compose.runtime.Composable
          import androidx.compose.runtime.Composer
          @Composable fun NoEnvelope($cmp: Composer) { println("hi") }
          // A member of an ANONYMOUS object: still `RECEIVER_CAPTURE` although NAMED members and
          // extension/context receivers are admitted, because its refusal is about the fq-name not
          // being unique within the file — no signature widening can fix a NAME. An extension
          // composable would be adapted here, so this is the shape that stays refused.
          val anon = object { @Composable fun Member($cmp: Composer) {} }
        """
        ),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${r.messages}", r.exitOk)
    // Positive assertions first. An absence-only test is a vacuous green: if the plugin failed to load, or
    // `HotSwanBlocks` failed to resolve, no warning would be emitted either. Pin that the pass really ran and
    // really declined both composables benignly.
    val reasons = reasonsByFqName(exclusionsJson(r))
    assertEquals(
      "both composables must be recorded — proving the adapter pass actually ran and reached its " +
        "eligibility guards rather than no-opping",
      setOf("demo.NoEnvelope", ANON_MEMBER_FQNAME),
      reasons.keys,
    )
    assertEquals("NO_COMPOSER_LOCAL", reasons["demo.NoEnvelope"])
    assertEquals("RECEIVER_CAPTURE", reasons[ANON_MEMBER_FQNAME])
    // 0 adapted here too, so the only thing separating this from a catastrophic blackout is the strong
    // warning's absence. That is the discrimination this mechanism exists to provide.
    assertTrue(
      "no strong warning may be emitted when every exclusion is benign; got " +
        r.messages.filter { it.startsWith("STRONG_WARNING") },
      r.messages.none { it.startsWith("STRONG_WARNING") && "HotSwan" in it },
    )
  }

  /**
   * The fq-name an anonymous object's member renders: the `<no name provided>` segment that makes it
   * unaddressable, spelled out here because it is the reason the shape stays refused.
   */
  private val ANON_MEMBER_FQNAME = "demo.anon.<no name provided>.Member"

  private fun exclusionsJson(r: K2PluginCompiler.Result): String =
    File(r.moduleBuildDir, AdapterSubjectsManifestWriter.EXCLUSIONS_RELATIVE_PATH)
      .also { assertTrue("exclusion sidecar must exist at $it", it.exists()) }
      .readText()

  /** fqName to reason code, scraped from the sidecar (no JSON lib on this module's test classpath). */
  private fun reasonsByFqName(json: String): Map<String, String> =
    Regex("\"fqName\": \"([^\"]+)\",\\s*\\n\\s*\"reason\": \"([^\"]+)\"")
      .findAll(json).associate { it.groupValues[1] to it.groupValues[2] }
}
