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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import java.io.File

/**
 * IR-level unit tests for [ComposeEntryRootWrapper] (iOS auto-integration). Compiles a snippet against tiny
 * `androidx.compose.ui.window.ComposeUIViewController` + `com.skydoves.compose.hotswan.ios.
 * hotSwanComposeUIViewController` stubs (test classpath) with the entry-root wrap pass on/off and asserts
 * which `ComposeUIViewController` call sites were swapped to `hotSwanComposeUIViewController` in the
 * emitted IR. Uses the same harness as [RememberSaveablePromoterTest] (the shared [PreInProcessCompiler] +
 * post-transform callee capture).
 */
class ComposeEntryRootWrapperTest {

  // `MainViewController` is the single-content `ComposeUIViewController { }` form; `ConfiguredViewController`
  // also passes a `configure` argument (the common `onFocusBehavior` shape). The pass rewrites both via an
  // arity-matched positional swap. Both are plain (not `@Composable`): the wrapper matches by
  // package+name+arg-shape, so composition context is irrelevant, like the promoter.
  private val snippet = mapOf(
    "Entry.kt" to """
      import androidx.compose.runtime.Composable
      import androidx.compose.ui.window.ComposeUIViewController

      fun MainViewController(): Any = ComposeUIViewController { }
      fun ConfiguredViewController(): Any = ComposeUIViewController(configure = {}) { }
    """.trimIndent(),
  )

  @Test
  fun wrapOn_bothSingleContentAndConfigureForm_swapToHotSwan() {
    val result = PreInProcessCompiler.compile(freshWorkDir("wrap-on"), snippet, promote = false, wrapEntryRoot = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    // Both the single-content `ComposeUIViewController { }` and the configure-carrying
    // `ComposeUIViewController(configure = {}) { }` are swapped to hotSwanComposeUIViewController (which wraps
    // the content in HotSwanReloadableRoot) and no longer call ComposeUIViewController. The configure form
    // resolves the 2-arg hotSwan overload and copies [configure, content] positionally.
    for (fn in listOf("MainViewController", "ConfiguredViewController")) {
      val callees = result.calleesIn(fn)
      assertTrue(
        "$fn should swap → hotSwanComposeUIViewController, saw $callees",
        "hotSwanComposeUIViewController" in callees,
      )
      assertFalse(
        "$fn should NOT still call ComposeUIViewController, saw $callees",
        "ComposeUIViewController" in callees,
      )
    }
  }

  @Test
  fun wrapOff_everythingStaysComposeUIViewController() {
    val result = PreInProcessCompiler.compile(freshWorkDir("wrap-off"), snippet, promote = false, wrapEntryRoot = false)
    assertTrue("compile failed: ${result.messages}", result.success)

    for (fn in listOf("MainViewController", "ConfiguredViewController")) {
      val callees = result.calleesIn(fn)
      assertTrue(
        "$fn should stay ComposeUIViewController when wrap=off, saw $callees",
        "ComposeUIViewController" in callees,
      )
      assertFalse(
        "$fn must NOT be swapped when wrap=off, saw $callees",
        "hotSwanComposeUIViewController" in callees,
      )
    }
  }

  @Test
  fun wrapOn_autoInjectsExitRegistrarCallAtTheEntry() {
    // A module with a `@HotSwanExitRegistrarFn` registrar: the wrap pass must both swap the entry to
    // hotSwanComposeUIViewController and inject a call to the registrar, so the app auto-registers its EXIT
    // targets with no source wiring (the registrar runs first, before the composition and the reload socket).
    val withRegistrar = mapOf(
      "Registrar.kt" to """
        package com.skydoves.compose.hotswan.reload
        annotation class HotSwanExitRegistrarFn
      """.trimIndent(),
      "Entry.kt" to """
        import androidx.compose.ui.window.ComposeUIViewController
        import com.skydoves.compose.hotswan.reload.HotSwanExitRegistrarFn

        @HotSwanExitRegistrarFn fun registerExits() {}

        fun MainViewController(): Any = ComposeUIViewController { }
      """.trimIndent(),
    )
    val result = PreInProcessCompiler.compile(freshWorkDir("wrap-registrar"), withRegistrar, promote = false, wrapEntryRoot = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    val callees = result.calleesIn("MainViewController")
    assertTrue("entry must auto-call the @HotSwanExitRegistrarFn registrar, saw $callees", "registerExits" in callees)
    assertTrue("entry must still be root-wrapped, saw $callees", "hotSwanComposeUIViewController" in callees)
    assertFalse("entry must no longer call ComposeUIViewController, saw $callees", "ComposeUIViewController" in callees)
  }

  @Test
  fun wrapOn_injectsCrossModuleDependencyRegistrarSuppliedByFqName() {
    // Cross-module EXIT-registry aggregation: the entry module has its own `@HotSwanExitRegistrarFn`
    // registrar and is given a dependency module's registrar fqName via `crossModuleExitRegistrars` (the CLI
    // option the Gradle plugin fills from the dep's exit-registrars.json). `registerDepExits` stands in for a
    // dependency-module registrar: it carries no annotation, so the module-local scan can't see it, and it is
    // reachable only through the fqName→`referenceFunctions(CallableId)` resolution. The swapped entry must
    // call both registrars (own + cross-module) so `HotSwanExitRegistry` is populated for the dep's EXIT
    // targets before the first op-stream.
    val sources = mapOf(
      "Registrar.kt" to """
        package com.skydoves.compose.hotswan.reload
        annotation class HotSwanExitRegistrarFn
      """.trimIndent(),
      "Dep.kt" to """
        package com.example.dep
        fun registerDepExits() {}
      """.trimIndent(),
      "Entry.kt" to """
        import androidx.compose.ui.window.ComposeUIViewController
        import com.skydoves.compose.hotswan.reload.HotSwanExitRegistrarFn

        @HotSwanExitRegistrarFn fun registerOwnExits() {}

        fun MainViewController(): Any = ComposeUIViewController { }
      """.trimIndent(),
    )
    val result = PreInProcessCompiler.compile(
      freshWorkDir("wrap-crossmodule"),
      sources,
      promote = false,
      wrapEntryRoot = true,
      crossModuleExitRegistrars = listOf("com.example.dep.registerDepExits"),
    )
    assertTrue("compile failed: ${result.messages}", result.success)

    val callees = result.calleesIn("MainViewController")
    assertTrue("entry must call its OWN @HotSwanExitRegistrarFn registrar, saw $callees", "registerOwnExits" in callees)
    assertTrue("entry must call the CROSS-MODULE dep registrar (via fqName), saw $callees", "registerDepExits" in callees)
    assertTrue("entry must still be root-wrapped, saw $callees", "hotSwanComposeUIViewController" in callees)
    assertFalse("entry must no longer call ComposeUIViewController, saw $callees", "ComposeUIViewController" in callees)
  }

  @Test
  fun wrapOn_unresolvableCrossModuleFqNameIsSkippedGracefully() {
    // A cross-module fqName that isn't on this compile's classpath must be dropped without failing the
    // compile, so an aggregated fqName that does not resolve (e.g. a dep whose registrar the entry doesn't
    // actually link) is a no-op rather than a hard error.
    val result = PreInProcessCompiler.compile(
      freshWorkDir("wrap-crossmodule-missing"),
      snippet,
      promote = false,
      wrapEntryRoot = true,
      crossModuleExitRegistrars = listOf("com.nowhere.doesNotExist"),
    )
    assertTrue("compile must still succeed with an unresolvable fqName: ${result.messages}", result.success)
    val callees = result.calleesIn("MainViewController")
    assertTrue("entry must still be root-wrapped, saw $callees", "hotSwanComposeUIViewController" in callees)
    assertFalse("no phantom callee for the unresolvable fqName, saw $callees", "doesNotExist" in callees)
  }

  // ── The warm-restart container, auto-injected (no manual Swift line needed) ──

  @Test
  fun wrapOn_hostsTheEntryInTheReloadContainer_withTheFileDerivedEntryFacade() {
    // A plugin-only app must get the container that `dlopen`s a delivered framework without writing
    // `hotSwanReloadContainerViewController(entryFacade: "…")` in Swift. So the entry must be wrapped in
    // `hotSwanHostInReloadContainer`, and that call must carry the entry facade the user would otherwise have
    // typed. The string is asserted because a host call injected with a wrong or empty facade compiles and
    // runs, then silently fails to resolve the entry inside the reload image.
    val sources = mapOf(
      "main.ios.kt" to """
        import androidx.compose.runtime.Composable
        import androidx.compose.ui.window.ComposeUIViewController

        fun MainViewController(): Any = ComposeUIViewController { }
      """.trimIndent(),
    )
    val result = PreInProcessCompiler.compile(freshWorkDir("host-container"), sources, promote = false, wrapEntryRoot = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    val callees = result.calleesIn("MainViewController")
    assertTrue("entry must be hosted in the reload container, saw $callees", "hotSwanHostInReloadContainer" in callees)
    assertTrue("entry must still be root-wrapped, saw $callees", "hotSwanComposeUIViewController" in callees)
    assertEquals(
      "the container must be given the file's KN facade (main.ios.kt -> Main_iosKt) AND the entry function's " +
        "own name — together they are what resolves the entry inside a dlopen'd reload image",
      listOf("Main_iosKt", "MainViewController"),
      result.stringArgsOf("MainViewController", "hotSwanHostInReloadContainer"),
    )
    // Exactly one. `visitCall` transforms children before deciding, so a careless wrap can re-enter and nest
    // a second host, which at runtime means two poll timers and two swaps per reload.
    assertEquals(
      "exactly one container host per entry, saw $callees",
      1,
      callees.count { it == "hotSwanHostInReloadContainer" },
    )
  }

  @Test
  fun wrapOn_configureCarryingEntryIsAlsoHosted() {
    // Real entries often use the `configure`-carrying form (`onFocusBehavior = DoNothing`); covering only the
    // single-content shape would leave them without a container.
    val sources = mapOf(
      "Entry.kt" to """
        import androidx.compose.runtime.Composable
        import androidx.compose.ui.window.ComposeUIViewController

        fun ConfiguredViewController(): Any = ComposeUIViewController(configure = {}) { }
      """.trimIndent(),
    )
    val result = PreInProcessCompiler.compile(freshWorkDir("host-configure"), sources, promote = false, wrapEntryRoot = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    val callees = result.calleesIn("ConfiguredViewController")
    assertTrue("configure-form entry must also be hosted, saw $callees", "hotSwanHostInReloadContainer" in callees)
    assertEquals(
      "Entry.kt -> EntryKt, entry function ConfiguredViewController",
      listOf("EntryKt", "ConfiguredViewController"),
      result.stringArgsOf("ConfiguredViewController", "hotSwanHostInReloadContainer"),
    )
  }

  // ── The container is told the entry function's name, not left to guess the reload selector ──

  @Test
  fun wrapOn_passesTheEnclosingEntryFunctionName_soTheReloadSelectorIsExactNotGuessed() {
    // A warm restart resolves the new root by invoking a zero-argument ObjC class method on the entry facade,
    // and Kotlin/Native derives that selector from the function name. Given only the facade, the container
    // has to guess: `mainViewController`, the facade stem (`main_ios`), then any discovered zero-argument
    // `*ViewController`-suffixed selector. JetBrains' Compose Multiplatform interop samples name their entry
    // `ComposeEntryPoint`, which is none of those, so the reload framework would be delivered and dlopen'd
    // while nothing swapped.
    //
    // Nothing about the swap, the facade, or the callee set changes here; only the presence of the third
    // string argument distinguishes a container that can find this app's entry from one that cannot, and the
    // facade `Main_iosKt` deliberately gives the heuristic every chance.
    val sources = mapOf(
      "main.ios.kt" to """
        import androidx.compose.ui.window.ComposeUIViewController

        fun ComposeEntryPoint(): Any = ComposeUIViewController { }
      """.trimIndent(),
    )
    val result = PreInProcessCompiler.compile(freshWorkDir("entry-fn-name"), sources, promote = false, wrapEntryRoot = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    assertEquals(
      "the container must be handed the entry FUNCTION name (`ComposeEntryPoint` -> +composeEntryPoint); " +
        "the facade alone cannot name which class method is the entry",
      listOf("Main_iosKt", "ComposeEntryPoint"),
      result.stringArgsOf("ComposeEntryPoint", "hotSwanHostInReloadContainer"),
    )
  }

  @Test
  fun wrapOn_neverNamesADeclarationThatIsNotExportedOnTheFileFacade() {
    // The name is only useful because it is the facade's class-method name, and only top-level declarations
    // are exported on the file facade. A member function's name would be a selector no reload image can
    // declare. The pass must therefore attribute an entry built inside a class to nothing and degrade to the
    // two-argument container, the same behaviour a consumer on an older `hotswan-ios` gets.
    val sources = mapOf(
      "main.ios.kt" to """
        import androidx.compose.ui.window.ComposeUIViewController

        class Host {
          fun memberEntry(): Any = ComposeUIViewController { }
        }
      """.trimIndent(),
    )
    val result = PreInProcessCompiler.compile(freshWorkDir("entry-fn-member"), sources, promote = false, wrapEntryRoot = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    val callees = result.calleesIn("memberEntry")
    assertTrue("a member entry must still be hosted, saw $callees", "hotSwanHostInReloadContainer" in callees)
    assertEquals(
      "a member function is not on the file facade — only the facade may be passed",
      listOf("Main_iosKt"),
      result.stringArgsOf("memberEntry", "hotSwanHostInReloadContainer"),
    )
  }

  @Test
  fun wrapOn_attributesANestedEntryExpressionToTheTopLevelFunction() {
    // `visitSimpleFunction` fires for local functions and for the IrSimpleFunction behind every lambda too.
    // Overwriting on each would attribute a `ComposeUIViewController` built inside a `run { }` (or any other
    // inline shape) to an anonymous inner declaration (a selector that does not exist) instead of to the
    // exported top-level entry. Save/restore plus a top-level-only rule keeps the outer name.
    val sources = mapOf(
      "main.ios.kt" to """
        import androidx.compose.ui.window.ComposeUIViewController

        fun ComposeEntryPoint(): Any {
          fun build(): Any = ComposeUIViewController { }
          return build()
        }
      """.trimIndent(),
    )
    val result = PreInProcessCompiler.compile(freshWorkDir("entry-fn-nested"), sources, promote = false, wrapEntryRoot = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    assertEquals(
      "a nested local function must still attribute to the exported top-level entry",
      listOf("Main_iosKt", "ComposeEntryPoint"),
      result.stringArgsOf("build", "hotSwanHostInReloadContainer"),
    )
  }

  @Test
  fun enclosingEntryFunctionName_isNullForAnythingNotOnTheFileFacade() {
    // Pinned as a unit, because the IR-level tests above can only observe the two outcomes (name / no name)
    // and not the rule that produces them. A top-level property getter is exported on the facade (as `+prop`),
    // so it qualifies and must report the property's name, never the accessor's `<get-prop>`, which is not a
    // selector at all.
    val sources = mapOf(
      "main.ios.kt" to """
        import androidx.compose.ui.window.ComposeUIViewController

        val entryProperty: Any get() = ComposeUIViewController { }
      """.trimIndent(),
    )
    val result = PreInProcessCompiler.compile(freshWorkDir("entry-fn-property"), sources, promote = false, wrapEntryRoot = true)
    assertTrue("compile failed: ${result.messages}", result.success)
    assertEquals(
      "a top-level property getter is exported as +entryProperty, so that is the name to pass",
      listOf("Main_iosKt", "entryProperty"),
      result.stringArgsOf("<get-entryProperty>", "hotSwanHostInReloadContainer"),
    )
  }

  @Test
  fun wrapOn_containerHostWrapsTheEntryAndExitRegistrarsStillRunFirst() {
    // Ordering guard. The registrars are injected as statements of a block whose value is the entry
    // expression; hosting adds a call around that expression. If the wrap were applied to the block instead
    // of to the entry call, the registrars would move inside the container's argument and the "registered
    // before the composition" guarantee would quietly change shape.
    val withRegistrar = mapOf(
      "Registrar.kt" to """
        package com.skydoves.compose.hotswan.reload
        annotation class HotSwanExitRegistrarFn
      """.trimIndent(),
      "main.ios.kt" to """
        import androidx.compose.ui.window.ComposeUIViewController
        import com.skydoves.compose.hotswan.reload.HotSwanExitRegistrarFn

        @HotSwanExitRegistrarFn fun registerExits() {}

        fun MainViewController(): Any = ComposeUIViewController { }
      """.trimIndent(),
    )
    val result = PreInProcessCompiler.compile(freshWorkDir("host-registrar"), withRegistrar, promote = false, wrapEntryRoot = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    val callees = result.calleesIn("MainViewController")
    assertTrue("registrar must still be injected, saw $callees", "registerExits" in callees)
    assertTrue("entry must be hosted, saw $callees", "hotSwanHostInReloadContainer" in callees)
    assertTrue(
      "the registrar must still run BEFORE the entry is built, saw $callees",
      callees.indexOf("registerExits") < callees.indexOf("hotSwanHostInReloadContainer"),
    )
  }

  // ── The facade derivation itself (pure) ──────────────────────────────────────────────────────────

  @Test
  fun entryFacadeClassName_mirrorsKotlinsFileFacadeNaming() {
    // `main.ios.kt -> Main_iosKt` is the common case: what the Compose Multiplatform template uses and what the
    // manual Swift line spells by hand. The rest pin the rule (last extension only, non-alphanumerics
    // sanitized, first char upper-cased, digit-leading names prefixed).
    assertEquals("Main_iosKt", ComposeEntryRootWrapper.entryFacadeClassName("/a/b/main.ios.kt"))
    assertEquals("MainKt", ComposeEntryRootWrapper.entryFacadeClassName("Main.kt"))
    assertEquals("ExampleAppViewControllerKt", ComposeEntryRootWrapper.entryFacadeClassName("/x/ExampleAppViewController.kt"))
    assertEquals("My_appKt", ComposeEntryRootWrapper.entryFacadeClassName("my-app.kt"))
    assertEquals("_2ndKt", ComposeEntryRootWrapper.entryFacadeClassName("2nd.kt"))
    assertEquals("Main_iosKt", ComposeEntryRootWrapper.entryFacadeClassName("main.ios.kt"))
  }

  // ── Entry-body throw containment on the warm-restart entry ─────

  /**
   * The entry a real app writes: DI/init statements first, the Compose entry expression last. Without
   * containment, a throw out of `buildDiGraph()` escapes the entry and `abort()`s the process at the reload
   * image's non-`@Throws` ObjC-export bridge (the DI-framework crash family). `Any` return + top-level +
   * zero parameters is exactly the shape a warm restart re-invokes.
   */
  private val diEntry = mapOf(
    "main.ios.kt" to """
      import androidx.compose.ui.window.ComposeUIViewController

      fun buildDiGraph() {}

      fun MainViewController(): Any {
        buildDiGraph()
        return ComposeUIViewController { }
      }
    """.trimIndent(),
  )

  @Test
  fun wrapOn_containsAThrowFromTheEntrysOwnFramesBeforeTheComposeEntry() {
    // A containment that caught only inside the expression hotswan owns would leave a throw in the app's own
    // `buildDiGraph()` statement outside any catch: it would leave the entry, hit the export bridge and abort
    // the process inside the reload image, where no container-side `try` can reach it.
    //
    // Asserting the callee alone would not discriminate: wrapping only the entry expression injects exactly
    // the same call and still leaves `buildDiGraph()` unguarded. So the assertion is read off the emitted
    // bytecode: the `java/lang/Throwable` handler's protected range must cover the app-own call, and the
    // handler itself must be the containment.
    val workDir = freshWorkDir("entry-body-containment")
    val result = PreInProcessCompiler.compile(workDir, diEntry, promote = false, wrapEntryRoot = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    val callees = result.calleesIn("MainViewController")
    assertTrue("entry must still be hosted + root-wrapped, saw $callees", "hotSwanHostInReloadContainer" in callees)
    assertTrue(
      "the entry body must be guarded by the throw containment, saw $callees",
      "hotSwanContainEntryBodyThrow" in callees,
    )

    val entry = methodOf(classNodeOf(workDir, "Main_iosKt"), "MainViewController")
    assertTrue(
      "the app's OWN `buildDiGraph()` statement must sit INSIDE a java/lang/Throwable handler whose " +
        "handler calls hotSwanContainEntryBodyThrow — otherwise the DI throw still escapes to the " +
        "ObjC-export bridge and aborts. Handlers found: ${describeHandlers(entry)}",
      guardsCallWithHandlerCalling(entry, guarded = "buildDiGraph", handler = "hotSwanContainEntryBodyThrow"),
    )
  }

  @Test
  fun wrapOff_theEntryBodyIsLeftCompletelyUnguarded() {
    // The control arm: with the pass off there is no containment call and no handler at all, so the
    // test above is measuring the pass rather than something the Kotlin compiler does on its own.
    val workDir = freshWorkDir("entry-body-containment-off")
    val result = PreInProcessCompiler.compile(workDir, diEntry, promote = false, wrapEntryRoot = false)
    assertTrue("compile failed: ${result.messages}", result.success)

    val callees = result.calleesIn("MainViewController")
    assertFalse("no containment may be injected when the pass is off, saw $callees", "hotSwanContainEntryBodyThrow" in callees)
    val entry = methodOf(classNodeOf(workDir, "Main_iosKt"), "MainViewController")
    assertEquals(
      "an unwrapped entry has no exception handler at all, saw ${describeHandlers(entry)}",
      0,
      entry.tryCatchBlocks.orEmpty().size,
    )
  }

  @Test
  fun wrapOn_theEntrysOwnSignatureAndTheFacadesMethodSetAreByteIdentical() {
    // A Compose Multiplatform app calls its entry from Swift (`Main_iosKt.MainViewController()`), and
    // Kotlin/Native derives that selector from the Kotlin signature: annotating the entry `@Throws` exports it
    // only as `+mainViewControllerAndReturnError:` (the plain selector ceases to exist), and a generated twin
    // would add a method to the same facade. Either is a source-breaking change to the user's app made by a
    // debug-only tool.
    //
    // The strongest statement this JVM harness can make about the facade's ObjC surface is its method set:
    // name + descriptor + access + declared exceptions, for every method, with the pass off and on. The
    // containment must move none of it.
    val off = freshWorkDir("entry-body-abi-off")
    val on = freshWorkDir("entry-body-abi-on")
    assertTrue(PreInProcessCompiler.compile(off, diEntry, promote = false, wrapEntryRoot = false).success)
    assertTrue(PreInProcessCompiler.compile(on, diEntry, promote = false, wrapEntryRoot = true).success)

    val before = methodSignatures(classNodeOf(off, "Main_iosKt"))
    val after = methodSignatures(classNodeOf(on, "Main_iosKt"))
    assertTrue("the harness must actually see the entry, saw $before", "public static MainViewController()Ljava/lang/Object;" in before)
    assertEquals(
      "the entry-body containment must not add, remove, rename or re-sign ANY method on the entry " +
        "facade — that is the whole reason it is a plain try/catch and not a `@Throws` twin",
      before,
      after,
    )
  }

  @Test
  fun wrapOn_aMemberEntryIsNotBodyWrapped() {
    // Only top-level declarations are exported on the file facade, so a member entry can never be re-invoked
    // by a warm restart: there is no bridge for a throw to escape through, and injecting a catch there would
    // be pure weight in the user's binary.
    val sources = mapOf(
      "main.ios.kt" to """
        import androidx.compose.ui.window.ComposeUIViewController

        class Host {
          fun memberEntry(): Any = ComposeUIViewController { }
        }
      """.trimIndent(),
    )
    val result = PreInProcessCompiler.compile(freshWorkDir("entry-body-member"), sources, promote = false, wrapEntryRoot = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    val callees = result.calleesIn("memberEntry")
    assertTrue("a member entry must still be hosted, saw $callees", "hotSwanHostInReloadContainer" in callees)
    assertFalse(
      "a member entry is not on the file facade, so it must NOT be body-wrapped, saw $callees",
      "hotSwanContainEntryBodyThrow" in callees,
    )
  }

  @Test
  fun wrapOn_aParameterCarryingEntryIsNotBodyWrapped() {
    // The other half of "not a valid entry": a parameter becomes a selector argument a reload has no
    // way to supply, so this entry is never re-invoked either (`reportEntryShape` says so out loud).
    val sources = mapOf(
      "main.ios.kt" to """
        import androidx.compose.ui.window.ComposeUIViewController

        fun MainViewController(tag: String): Any = ComposeUIViewController { }
      """.trimIndent(),
    )
    val result = PreInProcessCompiler.compile(freshWorkDir("entry-body-params"), sources, promote = false, wrapEntryRoot = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    val callees = result.calleesIn("MainViewController")
    assertTrue("it is still hosted (the baseline works), saw $callees", "hotSwanHostInReloadContainer" in callees)
    assertFalse(
      "a parameter-carrying entry cannot be reload-invoked, so no containment, saw $callees",
      "hotSwanContainEntryBodyThrow" in callees,
    )
  }

  @Test
  fun wrapOn_anEntryTheUserAlreadyAnnotatedThrowsKeepsItsOwnThrowsClauseAndGainsNoTwin() {
    // An entry the user already annotated `@Throws`. With a plain try/catch there is nothing to collide with:
    // the user's `@Throws` is untouched, the entry is body-wrapped like any other, and no second method
    // appears beside it. On Kotlin/Native such an entry is exported as `+…AndReturnError:` and the
    // container's existing error-variant probe already resolves it; this pins that HotSwan adds nothing to
    // that shape.
    val sources = mapOf(
      "main.ios.kt" to """
        import androidx.compose.ui.window.ComposeUIViewController

        fun buildDiGraph() {}

        @Throws(java.io.IOException::class)
        fun MainViewController(): Any {
          buildDiGraph()
          return ComposeUIViewController { }
        }
      """.trimIndent(),
    )
    val workDir = freshWorkDir("entry-body-throws")
    val result = PreInProcessCompiler.compile(workDir, sources, promote = false, wrapEntryRoot = true)
    assertTrue("compile failed: ${result.messages}", result.success)

    val callees = result.calleesIn("MainViewController")
    assertTrue("an already-@Throws entry is body-wrapped like any other, saw $callees", "hotSwanContainEntryBodyThrow" in callees)

    val node = classNodeOf(workDir, "Main_iosKt")
    val entry = methodOf(node, "MainViewController")
    assertEquals(
      "the user's own throws clause must survive verbatim — HotSwan neither adds nor removes one",
      listOf("java/io/IOException"),
      entry.exceptions.orEmpty().toList(),
    )
    assertEquals(
      "exactly ONE method named MainViewController — no `…HotSwanThrowing` twin beside it, saw " +
        "${methodSignatures(node)}",
      1,
      node.methods.count { it.name == "MainViewController" },
    )
  }

  // ── Bytecode helpers (the only way to see what a handler actually protects) ───────────────────────

  private fun classNodeOf(workDir: File, className: String): ClassNode {
    val file = File(workDir, "classes/$className.class")
    assertTrue(
      "expected $file; the compile produced ${File(workDir, "classes").list()?.sorted()}",
      file.exists(),
    )
    return ClassNode().also { ClassReader(file.readBytes()).accept(it, 0) }
  }

  private fun methodOf(node: ClassNode, name: String): MethodNode {
    val method = node.methods.firstOrNull { it.name == name }
    assertNotNull("no method $name in ${node.name}, saw ${methodSignatures(node)}", method)
    return method!!
  }

  /** `access name descriptor throws …` per method, sorted: the closest thing to an ABI this harness has. */
  private fun methodSignatures(node: ClassNode): List<String> = node.methods.map { m ->
    val access = buildString {
      if (m.access and org.objectweb.asm.Opcodes.ACC_PUBLIC != 0) append("public ")
      if (m.access and org.objectweb.asm.Opcodes.ACC_PRIVATE != 0) append("private ")
      if (m.access and org.objectweb.asm.Opcodes.ACC_STATIC != 0) append("static ")
      if (m.access and org.objectweb.asm.Opcodes.ACC_SYNTHETIC != 0) append("synthetic ")
    }
    val throws = m.exceptions.orEmpty().takeIf { it.isNotEmpty() }?.joinToString(",", " throws ").orEmpty()
    "$access${m.name}${m.desc}$throws"
  }.sorted()

  /** Every `type[start..end)->handler` triple, for a failure message that says what was protected. */
  private fun describeHandlers(m: MethodNode): String =
    m.tryCatchBlocks.orEmpty().joinToString("; ") { tcb ->
      val insns = m.instructions
      "${tcb.type}[${insns.indexOf(tcb.start)}..${insns.indexOf(tcb.end)})->${insns.indexOf(tcb.handler)}"
    }.ifEmpty { "<none>" }

  /**
   * Is there a `java/lang/Throwable` handler whose protected range contains a call to [guarded] and whose
   * handler code calls [handler]? This separates "the app's own frames are contained" from "only the
   * hotswan-owned expression is", which the callee list cannot.
   */
  private fun guardsCallWithHandlerCalling(m: MethodNode, guarded: String, handler: String): Boolean {
    val insns = m.instructions
    return m.tryCatchBlocks.orEmpty().any { tcb ->
      if (tcb.type != "java/lang/Throwable") return@any false
      val from = insns.indexOf(tcb.start)
      val to = insns.indexOf(tcb.end)
      val handlerAt = insns.indexOf(tcb.handler)
      val protectedCall = (from until to).any { i ->
        (insns.get(i) as? MethodInsnNode)?.name == guarded
      }
      val handlerCall = (handlerAt until insns.size()).any { i ->
        (insns.get(i) as? MethodInsnNode)?.name == handler
      }
      protectedCall && handlerCall
    }
  }

  private fun freshWorkDir(name: String): File =
    File("build/entry-wrap-test/$name-${System.nanoTime()}").apply {
      deleteRecursively()
      mkdirs()
    }
}
