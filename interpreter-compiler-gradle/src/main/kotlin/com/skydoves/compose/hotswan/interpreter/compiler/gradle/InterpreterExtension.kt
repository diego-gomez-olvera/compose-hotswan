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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import org.gradle.api.Action
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import javax.inject.Inject

/**
 * The `hotSwanCompiler { }` Gradle DSL of the HotSwan compiler plugin.
 *
 * Consumer build script:
 * ```kotlin
 * hotSwanCompiler {
 *   exclude("com.user.hotpath.**")
 *   exclude("io.example.legacy.*")
 *   exclude("io.example.LegacyScreen")
 * }
 * ```
 *
 * Classes whose FQN matches any [excludePatterns] entry, or that carry the `@HotPathArt` annotation (declared in
 * `:interpreter-runtime`), bypass the dispatch-stub / `_INTERP` sibling split and run as ordinary compiled code.
 *
 * Pattern grammar:
 *  - a trailing `.**` matches any FQN that starts with the prefix, e.g. `com.foo.**` matches `com.foo.Bar` and
 *    `com.foo.bar.Baz`;
 *  - a trailing `.*` matches a single segment, e.g. `com.foo.*` matches `com.foo.Bar` but not `com.foo.bar.Baz`;
 *  - anything else is an exact FQN match, so a wildcard not preceded by `.` (`com.foo.Bar*`) is literal and matches
 *    nothing.
 * The patterns are applied by `ClassSplitter` in the compiler plugin, whose matcher is the single source of truth.
 *
 * [strictManifestLint] is deprecated and has no effect: [ManifestLintTask] is not registered by any build.
 */
public abstract class InterpreterExtension @Inject constructor(objects: ObjectFactory) {

  /**
   * Preview runner and screenshot capture settings.
   *
   * The `:preview` library ships a `HotSwanPreviewActivity` that renders a single `@Preview` composable inside the
   * running app's process (so DI, network, database and Hilt all work). The IDE plugin's gutter "Run Preview" action
   * launches it via `adb shell am start`; the `captureAllPreviews` Gradle task launches every `@Preview` in turn and
   * screenshots each, producing a browsable HTML catalog in [PreviewExtension.outputDir]. Annotate a preview with
   * `@PreviewScreenshot(renderDelay = N)` to override [PreviewExtension.renderDelayMs] for that composable (e.g. one
   * that loads a network image).
   *
   * ```kotlin
   * hotSwanCompiler {
   *   preview {
   *     outputDir.set(".hotswan/captures")     // default ".hotswan/preview-captures"
   *     renderDelayMs.set(2500L)               // default 2500
   *     sdkModeEnabled.set(false)              // default false; true for a KDoc-rich HTML catalog
   *     demoMode.set(true)                     // default true; System UI Demo Mode for a deterministic status bar
   *   }
   * }
   * ```
   *
   * The `:preview` dependency is not added automatically; add it to the debug configuration to use these features:
   * `debugImplementation("com.github.skydoves.compose.hotswan:preview:<version>")`.
   */
  public val preview: PreviewExtension = objects.newInstance(PreviewExtension::class.java)

  /** Configures preview settings: `hotSwanCompiler { preview { … } }`. */
  public fun preview(action: Action<PreviewExtension>) {
    action.execute(preview)
  }

  /**
   * The `hotSwanCompiler { preview { … } }` sub-DSL. Defaults are set in [InterpreterCompilerGradlePlugin.apply],
   * next to the parent extension's other conventions.
   */
  public abstract class PreviewExtension {
    /** Output directory for `captureAllPreviews`, relative to the project root. Default `.hotswan/preview-captures`. */
    public abstract val outputDir: Property<String>

    /**
     * Milliseconds to wait after launching each `@Preview` activity before taking its screenshot. Override per preview
     * with `@PreviewScreenshot(renderDelay = N)`. Default: `2500`.
     */
    public abstract val renderDelayMs: Property<Long>

    /**
     * If `true`, `captureAllPreviews` also generates a richer HTML catalog with KDoc, parameter listings and grouped
     * sections, useful for design-system documentation. Default: `false`.
     */
    public abstract val sdkModeEnabled: Property<Boolean>

    /**
     * If `true`, `captureAllPreviews` enables the device's System UI Demo Mode during capture (clock at 12:00, full
     * battery, full signal) for deterministic status bars. Default: `true`.
     */
    public abstract val demoMode: Property<Boolean>
  }

  /**
   * FQN patterns whose matching classes are left out of the dispatch rewrite. See the class KDoc for the pattern
   * grammar.
   */
  public abstract val excludePatterns: ListProperty<String>

  /**
   * Was meant for [ManifestLintTask.strict], which would fail the build on any finding. No build registers that task,
   * so this has no effect. Default `false`.
   */
  @Deprecated("Has no effect: no build runs the manifest check it configures. It will be removed in a future major version.")
  public abstract val strictManifestLint: Property<Boolean>

  /**
   * Kill switch for the in-place dispatch rewrite: when `true`, instrumented method bodies are replaced with
   * `Interpreter.dispatch(...)` stubs and the originals are emitted as `_INTERP` siblings, which is what makes code
   * edits hot-reloadable. Default `true`; seeded from the Gradle property `-Photswan.dispatchRewriteEnabled`.
   *
   * Setting it to `false` leaves method bodies unchanged.
   */
  public abstract val dispatchRewriteEnabled: Property<Boolean>

  /**
   * Literal-patch fast path. When `true`, the compiler plugin wraps literal constants (String / Int / Long / Float /
   * Double) in `@Composable` bodies with `Interpreter.literalXxx("file:offset", <theConstant>)` lookups, in both the
   * compiled code and the `_INTERP` siblings. A literal-only edit (a color, padding, text or font size) is then applied
   * by pushing a `LITERAL_PATCH` frame to the running app, with no Gradle recompile.
   *
   * Default `true`: this is the most common kind of edit and the fastest reload path, and the wrappers are a cheap
   * empty-map lookup when no patch is active. Opt out per module with `hotSwanCompiler { literalPatching.set(false) }`.
   * When on, `:interpreter-runtime` is added to the module (the `Interpreter` facade lives there) even if
   * [dispatchRewriteEnabled] is off; literal patching works without the interpreter.
   *
   * This flag only emits the wrappers; the patches come from the IDE. The Gradle reload tasks have no literal channel,
   * by design: the literal path's value is that no Gradle runs (the IDE diffs the source text in memory and pushes the
   * frame directly). A Gradle reload task depends on the module's Kotlin compile, which has already baked the new
   * constant into the emitted `Interpreter.literalXxx(key, <newDefault>)` call that the task's own push carries, and
   * `Interpreter` drops overlay entries for classes a reload installs because a stale overlay would shadow a freshly
   * compiled default. A literal diff also needs the previous source text, which Gradle's incremental model does not
   * provide. So a command-line-only user pays the compile for a literal edit.
   */
  public abstract val literalPatching: Property<Boolean>

  /**
   * `object` instrumentation. When `true`, top-level Kotlin `object` declarations are instrumented like classes: their
   * methods are dispatch-stubbed and a sibling is emitted, so editing an `object`'s method bodies (including
   * `@Composable` members) hot-reloads. The object's native `<clinit>` / `INSTANCE` / private `<init>` are untouched
   * (the runtime pins the self-`INSTANCE` read to the one real singleton), so `init {}` body edits do not hot-reload.
   * Objects implementing `java.io.Serializable` / `android.os.Parcelable` are skipped.
   *
   * Default `true`. Disable per module with `hotSwanCompiler { instrumentObjects.set(false) }`, or globally via the
   * Gradle property `-Photswan.instrumentObjects=false`.
   */
  public abstract val instrumentObjects: Property<Boolean>

  /**
   * Applies HotSwan's instrumentation only to debug build variants. Default: `true`.
   *
   * When `true`, the plugin:
   *  - rewrites method bodies and emits `_INTERP` siblings only for the `debug` build type (`isApplicable` returns
   *    `false` for `release` and for a custom build type such as `staging`, which has no runtime of its own);
   *  - registers the per-variant `transform<V>HotswanClasses` / `package<V>InterpAssets` tasks only for the same
   *    variants;
   *  - adds `:interpreter-runtime` via `debugImplementation` (an Android KMP library, which has one main Android
   *    compilation for every variant, via `androidMainImplementation` in a build that asked for debug work only), so
   *    the runtime and its `HotSwanV2Initializer` `androidx.startup` provider never link into release.
   *
   * A `release` build therefore carries no HotSwan code: no instrumented bytecode, no `Interpreter.dispatch(...)` call
   * sites, no `assets/hotswan-v2/`, and no startup initializer. This matters because the initializer's
   * `installInterpreterBaseline()` calls `Class.forName("androidx.compose.runtime.Composer")`, which R8 renames in a
   * minified build, so a release build carrying the initializer would crash on launch.
   *
   * Set to `false` to instrument all variants. A release build is then only safe if
   * `androidx.compose.runtime.Composer` (and the other boundary classes) are kept un-renamed.
   *
   * ```kotlin
   * hotSwanCompiler {
   *   debugOnly.set(false)
   * }
   * ```
   *
   * Can also be set globally via the Gradle property `-Photswan.debugOnly=false`.
   *
   * A `com.android.kotlin.multiplatform.library` module compiles a single, build-type-agnostic `main` compilation whose
   * output feeds both the app's debug and release builds, so it cannot be excluded from release in isolation; the
   * consuming app module's own `release` variant is still fully clean.
   */
  public abstract val debugOnly: Property<Boolean>

  /**
   * Whether HotSwan instruments JVM desktop (Compose Desktop) compilations. Default `true`.
   *
   * When a Compose Multiplatform project declares a `jvm()` target, its production `main` JVM compilation gets the same
   * dispatch-stub and `_INTERP` sibling rewrite as an Android debug variant, so desktop windows hot-reload. A JVM
   * target has no debug/release split, so [debugOnly] does not gate it. Instead, the JVM target is instrumented only
   * in a build that runs the app from Gradle (`run`, `jvmRun`) or the IDE, or runs a HotSwan task. Packaging
   * (`createDistributable`, `package*`), publishing, `build`, `jar` and tests compile it without HotSwan, so a
   * distributed app runs plain classes and opens no reload port; `--info` names the requested tasks when that
   * happens, and a build that also runs the app (`build run`) warns that saves will not reach it. The runtime library
   * stays on the classpath either way, inert in a plain build.
   * A build whose development task depends on a packaging or publishing task is refused instead.
   *
   * This flag is the opt-out: `false` never instruments the JVM target. Can be set via
   * `-Photswan.desktopEnabled=false`.
   *
   * Only governs the `KotlinPlatformType.jvm` path; `native` / `js` / `wasm` / `common` are never instrumented this
   * way.
   */
  public abstract val desktopEnabled: Property<Boolean>

  /**
   * Opt-out for the iOS simulator pass that promotes serializable `remember` to `rememberSaveable`. Default: `true`.
   *
   * When `true`, `:interpreter-compiler-pre` is attached to every iOS simulator `main` compile in promote-only mode, so
   * a plain serializable `remember { … }` (primitives, `String`, enums, `@Serializable`, snapshot collections) survives
   * a warm-restart reload with no app changes (see [InterpreterCompilerGradlePlugin.registerIosRememberPromotePass]).
   *
   * Set to `false` to leave every iOS simulator `remember` as written: no promote-pass classpath entry or compiler args
   * are emitted, so the compile is byte-identical to one without the pass (plain `remember` then resets on reload).
   * Only the Kotlin/Native iOS simulator path is affected.
   *
   * ```kotlin
   * hotSwanCompiler {
   *   iosPromoteRemember.set(false)
   * }
   * ```
   *
   * Can also be set globally via the Gradle property `-Photswan.iosPromoteRemember=false`.
   */
  public abstract val iosPromoteRemember: Property<Boolean>

  /**
   * iOS simulator hot reload: the app bundle id (fallback). The `hotswanReload<Target>` task copies the freshly linked
   * dynamic framework into the booted simulator app's Documents container, located via
   * `xcrun simctl get_app_container <udid> <bundleId> data`.
   *
   * The IDE plugin passes the bundle id per reload as `-PhotswanIosBundleId=...` (which wins); this property (or the
   * `hotswan.iosBundleId` Gradle property) is the fallback for running `./gradlew
   * :shared:hotswanReloadIosSimulatorArm64` by hand:
   *
   * ```kotlin
   * hotSwanCompiler {
   *   iosBundleId.set("com.example.MyApp")
   * }
   * ```
   *
   * Unset by default; the task fails with a clear message if no bundle id resolves. Ignored outside the iOS simulator.
   */
  public abstract val iosBundleId: Property<String>

  /**
   * Kotlin/Native `funKey` prologue injection. When `true`, the compiler plugin prepends a
   * `HotSwanRegistry.consult(<funKey>, arrayOf(<params>))` prologue to every opted-in `@Composable` body, so an
   * override installed at that funKey diverts the composable to a reloaded body on recomposition, preserving its
   * `remember` state.
   *
   * Default `false`; when off the injector never runs and the output is unchanged. Enable per module with
   * `hotSwanCompiler { injectM0Prologue.set(true) }`. This pass is wired onto Kotlin/Native `main` compilations (macOS
   * / iOS simulator) by a dedicated Gradle hook, references only the in-module `HotSwanRegistry`, and does not add
   * `:interpreter-runtime`.
   */
  public abstract val injectM0Prologue: Property<Boolean>

  /**
   * Kotlin/Native reloadable-`@Composable` adapter. When `true`, the compiler plugin generates the adapter shape
   * (`HotSwanBlocks.blockFor(...)` + `rememberComposableLambda(...)` around the extracted original body) for every
   * opted-in (`@Reloadable`) `@Composable`, so an installed op-stream reloads the body with `remember` state preserved.
   *
   * Default on for iOS simulator targets and off elsewhere; set it explicitly to `true` or `false` to override on every
   * target (also via `-Photswan.injectReloadAdapter=true|false`). Like [injectM0Prologue], this pass is wired onto
   * Kotlin/Native `main` compilations by a dedicated Gradle hook, references only the in-module `HotSwanBlocks`
   * runtime, and does not add `:interpreter-runtime`. For an `@Reloadable` function the adapter runs instead of the
   * [injectM0Prologue] prologue.
   */
  public abstract val injectReloadAdapter: Property<Boolean>

  /**
   * Kotlin/Native blanket targeting for the reloadable adapter. When `true`, the [injectReloadAdapter] pass runs and
   * its `@Reloadable` marker requirement is dropped: every eligible `@Composable` is rewritten into the reloadable
   * shape, so nothing needs to be annotated. Composables that already carry a hand-written adapter
   * (`HotSwanBlocks.blockFor` / `rememberComposableLambda` / `composableLambda`) or are `@ComposableThunk` exit targets
   * are left native, and ineligible shapes (receiver, default parameters, arity above 9, foreign capture) are skipped.
   *
   * Default on for iOS simulator targets and off elsewhere; enabling it alone is enough to run the adapter pass in
   * blanket mode. Can be set via `-Photswan.reloadAdapterBlanket=true|false`.
   */
  public abstract val reloadAdapterBlanket: Property<Boolean>

  /**
   * Op-stream manifest emission. When `true`, the pre-Compose pass (`:interpreter-compiler-pre`'s
   * `OpStreamManifestExtension`) walks the module's eligible `@Composable`s, runs the op-stream producer, and writes a
   * `funKey → op-stream` manifest to the module's `build/generated/hotswan-v2/` output.
   *
   * Default on for iOS simulator `main` compilations and off elsewhere. The pass only adds a build output; emitted
   * bytecode is identical either way. Can be set via `-Photswan.emitOpStreamManifest=true|false`.
   */
  public abstract val emitOpStreamManifest: Property<Boolean>

  /** Appends a single pattern; equivalent to `excludePatterns.add(pattern)`. */
  public fun exclude(pattern: String) {
    excludePatterns.add(pattern)
  }

  /** Appends multiple patterns; equivalent to `excludePatterns.addAll(patterns.toList())`. */
  public fun exclude(vararg patterns: String) {
    excludePatterns.addAll(patterns.toList())
  }

  internal companion object {
    /** The DSL block name: `hotSwanCompiler { … }`. */
    public const val EXTENSION_NAME: String = "hotSwanCompiler"

    // The pattern matcher lives in `ClassSplitter.matchesAnyPattern` (interpreter-compiler), the single source of
    // truth; this DSL only collects the patterns into [excludePatterns].
  }
}
