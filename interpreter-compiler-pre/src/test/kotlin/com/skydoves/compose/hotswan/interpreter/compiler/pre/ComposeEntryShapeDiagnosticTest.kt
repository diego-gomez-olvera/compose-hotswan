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

/**
 * The entry-shape gate: a delivery-time failure reported at compile time.
 *
 * `HotSwanReloadContainer` can only re-invoke a Compose entry inside a freshly `dlopen`ed reload image if
 * that entry is a top-level, zero-value-parameter declaration returning a `platform.UIKit.UIViewController`:
 * it resolves the entry as a zero-argument ObjC class method on the file-facade class and then screens the
 * result with `-isKindOfClass:`. Anything else and the framework is delivered, `dlopen`ed, and nothing swaps,
 * while the host reports a successful delivery; the only evidence is a single `NSLog` line after a full link.
 *
 * Every input to that decision is present at the injection site, so [ComposeEntryRootWrapper] answers it at
 * compile time, with the offending declaration's file and line. These tests pin both directions: the shapes
 * that must be diagnosed and the shapes that must not be, because a false positive here is a
 * `STRONG_WARNING` on a perfectly good app.
 *
 * `STRONG_WARNING` rather than `ERROR` on purpose: HotSwan is debug-only tooling and must never fail a build
 * the Kotlin compiler would otherwise accept, but the report must also survive `-nowarn`.
 */
class ComposeEntryShapeDiagnosticTest {

  private fun compile(dir: String, entry: String): PreInProcessCompiler.Result =
    PreInProcessCompiler.compile(
      workDir = freshWorkDir(dir),
      sources = mapOf(
        "main.ios.kt" to (
          """
          import androidx.compose.ui.window.ComposeUIViewController
          import platform.UIKit.UIViewController

          """.trimIndent() + "\n" + entry.trimIndent()
          ),
      ),
      promote = false,
      wrapEntryRoot = true,
    )

  /** The entry-shape reports only; other strong warnings from this pass would be a different defect. */
  private fun shapeWarnings(r: PreInProcessCompiler.Result): List<String> =
    r.messages.filter { it.startsWith("STRONG_WARNING") && "HotSwan" in it }

  // ── The shapes that must be diagnosed ────────────────────────────────────────────────────────────────

  @Test
  fun anEntryWithParameters_isDiagnosedWithTheExactRequiredShape() {
    // A parameter becomes a selector argument (`+mainViewControllerTheme:`) that a reload has no way to
    // supply across the image boundary, so the container's zero-argument lookup finds nothing.
    val r = compile(
      "shape-params",
      "fun MainViewController(theme: String): UIViewController = ComposeUIViewController { } as UIViewController",
    )
    assertTrue("a diagnostic must never fail the build: ${r.messages}", r.success)

    val warnings = shapeWarnings(r)
    assertEquals("exactly one entry-shape warning expected; got $warnings", 1, warnings.size)
    val msg = warnings.single()
    assertTrue("must name the offending entry: $msg", "MainViewController" in msg)
    assertTrue("must state the required shape verbatim: $msg", "NO value parameters" in msg)
    assertTrue("must say the return type must be a UIViewController: $msg", "UIViewController" in msg)
    assertTrue("must report what it actually FOUND, not just the rule: $msg", "1 parameter(s)" in msg)
    assertTrue(
      "must name the user-visible symptom, or the warning reads as pedantry: $msg",
      "NOTHING swaps" in msg,
    )
    assertTrue("must offer the concrete remedy shape: $msg", "fun MainViewController(): UIViewController" in msg)
  }

  @Test
  fun anEntryReturningANonViewController_isDiagnosed() {
    // The container screens the returned object with `-isKindOfClass:` and ignores anything that is not a
    // UIViewController: a reload that resolves the selector and still swaps nothing.
    val r = compile("shape-return", "fun MainViewController(): Any = ComposeUIViewController { }")
    assertTrue("a diagnostic must never fail the build: ${r.messages}", r.success)

    val warnings = shapeWarnings(r)
    assertEquals("exactly one entry-shape warning expected; got $warnings", 1, warnings.size)
    val msg = warnings.single()
    assertTrue("must report the actual return type it found: $msg", "returning `kotlin.Any`" in msg)
    assertTrue("must report that the parameter count was fine: $msg", "no parameters" in msg)
  }

  @Test
  fun aNonTopLevelEntry_isDiagnosedAsUnexportable() {
    // Only top-level declarations land on the file facade, so no selector can ever name a member entry.
    val r = compile(
      "shape-member",
      """
      class Host {
        fun entry(): UIViewController = ComposeUIViewController { } as UIViewController
      }
      """,
    )
    assertTrue("a diagnostic must never fail the build: ${r.messages}", r.success)

    val warnings = shapeWarnings(r)
    assertEquals("exactly one entry-shape warning expected; got $warnings", 1, warnings.size)
    val msg = warnings.single()
    assertTrue("must say the entry is not top-level: $msg", "not declared at the TOP LEVEL" in msg)
    assertTrue("must name the facade class the selector would have to live on: $msg", "Main_iosKt" in msg)
  }

  // ── The shapes that must not be diagnosed ────────────────────────────────────────────────────────────

  @Test
  fun theCanonicalEntry_isAcceptedSilently() {
    // The control that keeps the three tests above honest: if the check fired on everything they would all
    // still pass, and every correct app would get a warning.
    val r = compile(
      "shape-ok",
      "fun MainViewController(): UIViewController = ComposeUIViewController { } as UIViewController",
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    assertTrue(
      "the canonical entry shape must be accepted in silence — a false positive here warns every correct " +
        "iOS app, and fails their build under `allWarningsAsErrors`; got ${shapeWarnings(r)}",
      shapeWarnings(r).isEmpty(),
    )
    // And it must still actually be wrapped, otherwise "silent" would be satisfied by a pass that did nothing.
    val callees = r.calleesIn("MainViewController")
    assertTrue("the accepted entry must still be root-wrapped, saw $callees", "hotSwanComposeUIViewController" in callees)
  }

  @Test
  fun aSubclassOfUIViewController_isAccepted() {
    // The runtime test is `-isKindOfClass:`, which accepts subclasses; an FQN-equality check would reject
    // this and warn a correct app. Pins the subtype walk rather than the shape of the type reference.
    val r = compile(
      "shape-subclass",
      """
      class RootViewController : UIViewController()

      fun MainViewController(): RootViewController =
        ComposeUIViewController { } as RootViewController
      """,
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    assertTrue(
      "a UIViewController SUBCLASS return type is legal — the container accepts anything -isKindOfClass: " +
        "accepts; got ${shapeWarnings(r)}",
      shapeWarnings(r).isEmpty(),
    )
  }

  @Test
  fun wrapOff_emitsNoEntryShapeDiagnostic() {
    // The pass is installed only on the iOS leg (`injectIosReloadableRoot`). With the wrap off, an Android
    // or JVM compile of the very same shared source must stay silent.
    val r = PreInProcessCompiler.compile(
      workDir = freshWorkDir("shape-wrap-off"),
      sources = mapOf(
        "main.ios.kt" to """
          import androidx.compose.ui.window.ComposeUIViewController
          fun MainViewController(theme: String): Any = ComposeUIViewController { }
        """.trimIndent(),
      ),
      promote = false,
      wrapEntryRoot = false,
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    assertTrue("no entry-shape diagnostic when the pass is not installed; got ${shapeWarnings(r)}", shapeWarnings(r).isEmpty())
  }

  // ── The cross-module registrar drop (the other silent bail-out) ──────────────────────────────────────

  @Test
  fun anUnresolvableCrossModuleRegistrar_isReportedNotSilentlyDropped() {
    // The Gradle plugin derives these fqNames from each dependency's `exit-registrars.json`, so one that
    // does not resolve is a real wiring fault: the dependency's exit targets are never registered, so
    // reloads into that module quietly no-op. It must be reported, not silently dropped.
    val r = PreInProcessCompiler.compile(
      workDir = freshWorkDir("cross-unresolvable"),
      sources = mapOf(
        "main.ios.kt" to """
          import androidx.compose.ui.window.ComposeUIViewController
          import platform.UIKit.UIViewController
          fun MainViewController(): UIViewController = ComposeUIViewController { } as UIViewController
        """.trimIndent(),
      ),
      promote = false,
      wrapEntryRoot = true,
      crossModuleExitRegistrars = listOf("com.nowhere.doesNotExist"),
    )
    // Still a graceful degrade: reported, never fatal.
    assertTrue("an unresolvable fqName must not fail the compile: ${r.messages}", r.success)

    val warned = r.messages.filter { it.startsWith("WARNING") && "cross-module EXIT registrar" in it }
    assertEquals("the dropped registrar must be reported exactly once; got $warned", 1, warned.size)
    assertTrue("must name the fqName that was dropped: ${warned.single()}", "com.nowhere.doesNotExist" in warned.single())
    assertTrue(
      "must state the consequence, not just the fact: ${warned.single()}",
      "silently" in warned.single(),
    )
  }

  @Test
  fun aResolvableCrossModuleRegistrar_isNotReported() {
    // The control: a registrar that does resolve must produce no warning, or the message above would be
    // noise on every correctly wired multi-module app.
    val r = PreInProcessCompiler.compile(
      workDir = freshWorkDir("cross-resolvable"),
      sources = mapOf(
        "Dep.kt" to """
          package com.example.dep
          fun registerDepExits() {}
        """.trimIndent(),
        "main.ios.kt" to """
          import androidx.compose.ui.window.ComposeUIViewController
          import platform.UIKit.UIViewController
          fun MainViewController(): UIViewController = ComposeUIViewController { } as UIViewController
        """.trimIndent(),
      ),
      promote = false,
      wrapEntryRoot = true,
      crossModuleExitRegistrars = listOf("com.example.dep.registerDepExits"),
    )
    assertTrue("compile must succeed: ${r.messages}", r.success)
    assertTrue(
      "a resolvable registrar must not be reported; got ${r.messages.filter { "cross-module EXIT registrar" in it }}",
      r.messages.none { "cross-module EXIT registrar" in it },
    )
    assertTrue(
      "and it must actually be injected, or 'no warning' would be vacuous",
      "registerDepExits" in r.calleesIn("MainViewController"),
    )
  }

  private fun freshWorkDir(name: String): File =
    File("build/entry-shape-test/$name-${System.nanoTime()}").apply {
      deleteRecursively()
      mkdirs()
    }
}
