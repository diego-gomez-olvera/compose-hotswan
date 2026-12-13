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
package com.skydoves.compose.hotswan.interpreter.runtime

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.MethodNode
import kotlin.reflect.KClass

/**
 * Static dispatch facade called by instrumented method bodies (`Interpreter.dispatch(...)`).
 *
 * Instrumented call sites need a stable, public symbol reachable from any module without a receiver
 * lookup. [InterpreterDispatcher] is internal and created by the platform bootstrap (`HotSwanRoot` on
 * Android), so call sites target this object, which forwards to the dispatcher published in [active].
 * One application per process is assumed.
 *
 * If [dispatch] runs before any dispatcher is published, [bootstrapDispatcher] tries to self-bootstrap
 * one and otherwise throws [IllegalStateException] with a remedy instead of returning a wrong value.
 */
@HotSwanV2PoCApi
public object Interpreter {
  /**
   * Process-active dispatcher, published by the platform bootstrap and read by [dispatch] on every
   * call. `@Volatile` makes the publish visible to dispatching threads without a lock.
   */
  @Volatile
  @InternalHotSwanApi
  public var active: InterpreterDispatcher? = null

  /**
   * Entry point for instrumented method bodies. Forwards to the process-active [InterpreterDispatcher].
   *
   * @param internalName JVM internal name of the owning class (for example `"com/example/Foo"`),
   *   baked into the stub as a constant.
   * @param nameAndDesc method name followed by its JVM descriptor (for example `"bar(I)V"`).
   * @param args boxed arguments in declaration order, with `this` at `args[0]` for instance methods.
   * @return the boxed return value, or `null` for `void`; the stub unboxes or casts it.
   * @throws IllegalStateException if no dispatcher is published and self-bootstrap fails.
   */
  @JvmStatic
  public fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? {
    val dispatcher = active ?: bootstrapDispatcher(internalName)
    DispatchStats.increment(internalName)
    return dispatcher.dispatch(internalName, nameAndDesc, args)
  }

  /**
   * [value], the underlying value [dispatch] returned for a function whose return type is [valueClass], boxed through
   * the class's public `box-impl` (nested value classes included). The stub casts the result to [valueClass], which
   * unboxes it with the public `unbox-impl`. Called only where the stub cannot construct the class itself: its
   * constructor is private, as for Compose's `KeyboardType` and `ImeAction` (#35). `null` stays `null`, and
   * a value that already is a [valueClass] is returned as is.
   */
  @JvmStatic
  public fun boxValueClass(value: Any?, valueClass: KClass<*>): Any? {
    val cls = valueClass.java
    // `null` is itself a value of a class over a nullable reference (`value class Opt private constructor(val v:
    // String?)` returns `Opt(null)` as `null`); over a primitive it is only the missing value it always was.
    val boxed = if (value == null) ValueClassCoercion.boxNull(cls) else ValueClassCoercion.boxReturnFor(value, cls)
    check(boxed == null || cls.isInstance(boxed)) {
      "${cls.name} has no `box-impl` to wrap a ${boxed?.javaClass?.name} in (was the build minified?)"
    }
    return boxed
  }

  /**
   * Whether [dispatch] can run a method of [internalName], bootstrapping a dispatcher if none is published yet. A
   * rewritten method asks this first and calls its compiled body (a private twin the compiler plugin keeps) when
   * the answer is false.
   *
   * False where nothing can publish a dispatcher: Android Studio's Compose Preview renders through layoutlib with
   * no app and no baseline on its classpath (#30), and a plain JVM without the packaged baseline is
   * the same case. The code then runs as compiled, which is what it would do without HotSwan. The failed bootstrap
   * is remembered, so later calls cost one volatile read; a dispatcher published afterwards
   * (`installInterpreterBaselineDesktop()`) still wins.
   *
   * Also false for a class the published dispatcher cannot serve ([InterpreterDispatcher.serves]), whose dispatch
   * could only return a type default: a module's baseline that this process does not carry (#64).
   *
   * Also false on a device before Android publishes the Application, while its constructor and `attachBaseContext`
   * run ([applicationPublished]): nothing can start a dispatcher there yet, so no bootstrap is tried and nothing is
   * remembered (#75). A coroutine shim does not ask this, so a coroutine written in the Application still fails there.
   *
   * Where the process was built to hot reload, the bootstrap's error propagates as it always has, because
   * running compiled there would hide a broken setup behind an app that simply never reloads: on a device
   * (ART) once the Application is published, and on a desktop JVM that can see a packaged baseline index.
   */
  @JvmStatic
  public fun dispatchReady(internalName: String): Boolean = dispatchReadyOn(internalName, ArtBridgePlatform.runsOnArt)

  /** [dispatchReady] with the runtime fixed by the caller, so a test on a desktop JVM can take the ART branch. */
  internal fun dispatchReadyOn(internalName: String, onArt: Boolean): Boolean {
    val dispatcher = active ?: run {
      if (compiledBodiesOnly) return false
      if (onArt && !applicationPublished()) return false
      try {
        bootstrapDispatcher(internalName)
      } catch (e: IllegalStateException) {
        if (onArt || desktopBaselineVisible()) throw e
        compiledBodiesOnly = true
        HotLog.w(
          TAG_LITERAL,
          "no HotSwan dispatcher could start in this process (as in Compose Preview, which has no app and no " +
            "baseline): instrumented code runs as compiled and does not hot-reload here. First seen at " +
            "'$internalName'.",
          e,
        )
        return false
      }
    }
    return dispatcher.serves(internalName, onArt)
  }

  /**
   * A desktop JVM (`sdkInt == 0`) whose instrumented classes see the packaged baseline index: built to hot
   * reload, so a failed bootstrap there is a broken setup, not Compose Preview. The check is the desktop
   * bootstrap's own, and is never reached on Android, where that AWT-referencing file must not load.
   */
  private fun desktopBaselineVisible(): Boolean =
    ArtBridgePlatform.sdkInt == 0 && runCatching { desktopBaselineIndexVisible(callerClassLoaderOrNull()) }.getOrDefault(false)

  /** Set once [dispatchReady]'s bootstrap failed off a device. */
  @Volatile private var compiledBodiesOnly: Boolean = false

  /**
   * Whether `ActivityThread.currentApplication()` returns the app yet. It does not while the Application's
   * constructor and `attachBaseContext` run, so no dispatcher can start there. True off Android.
   */
  internal var applicationPublished: () -> Boolean = {
    currentApplicationMethod?.let { method -> runCatching { method.invoke(null) != null }.getOrDefault(true) } ?: true
  }

  private val currentApplicationMethod: java.lang.reflect.Method? by lazy {
    runCatching { Class.forName("android.app.ActivityThread").getMethod("currentApplication") }.getOrNull()
  }

  /** Clears [compiledBodiesOnly] for tests that bootstrap in sequence. */
  internal fun resetCompiledBodiesOnlyForTest() {
    compiledBodiesOnly = false
  }

  /** Declaring classloader of the first frame outside this runtime package: the instrumented caller's. */
  private fun callerClassLoaderOrNull(): ClassLoader? = runCatching {
    StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk { frames ->
      frames
        .map(StackWalker.StackFrame::getDeclaringClass)
        .filter { cls ->
          cls.classLoader != null &&
            !cls.name.startsWith("com.skydoves.compose.hotswan.interpreter.runtime.")
        }
        .findFirst()
        .orElse(null)
    }?.classLoader
  }.getOrNull()

  /**
   * Recovers a dispatcher when an instrumented class runs before any bootstrap published one, so
   * pre-bootstrap code works with only the plugin applied:
   *  - Android: an `androidx.startup.Initializer` that the framework runs before
   *    [HotSwanV2Initializer] (ordering is not guaranteed) can contain instrumented code. Self-bootstraps
   *    from the live `android.app.Application`.
   *  - Desktop JVM: a top-level property in `main.kt` whose `<clinit>` runs before
   *    `installInterpreterBaselineDesktop()` can touch instrumented code. Installs the classpath
   *    baseline lazily; the reload server starts when the explicit call runs and reuses the same
   *    dispatcher.
   *
   * Both tiers are idempotent.
   */
  private fun bootstrapDispatcher(internalName: String): InterpreterDispatcher {
    // (1) Android: ask the platform shell to self-bootstrap from the live process. Reflective so this
    // core carries no `android.app.Application` reference and compiles for the desktop JVM, where the
    // class is absent and the lookup is a no-op. HotSwanRootSelfBootstrapTest guards the target name.
    runCatching {
      Class.forName("com.skydoves.compose.hotswan.interpreter.runtime.HotSwanSelfBootstrap")
        .getMethod("selfBootstrapFromProcess")
        .invoke(null)
    }
    // (2) Desktop JVM only (`sdkInt == 0`). The gate lives here, not in the callee, so the
    // AWT-referencing desktop facade is never loaded on Android. Failures fall through to the error.
    if (active == null && ArtBridgePlatform.sdkInt == 0) {
      // Use the instrumented caller's classloader: it hosts the user classes and the `hotswan-v2/`
      // baseline resources. The context classloader may see neither (for example in a Gradle test
      // worker), and a bridge bound to it resolves no class and answers every `instanceof` wrongly.
      runCatching { tryDesktopSelfBootstrap(callerClassLoaderOrNull()) }
    }
    return active ?: throw IllegalStateException(
      "Interpreter.dispatch called before the runtime was initialized for user class '$internalName' " +
        "(no dispatcher published; neither the Android live-process self-bootstrap nor the host-JVM " +
        "classpath-baseline self-bootstrap resolved one). On Compose Desktop, call " +
        "installInterpreterBaselineDesktop() early in main(), before any instrumented code runs. " +
        "In a LOCAL UNIT TEST (test<Variant>UnitTest) this means the packaged baseline " +
        "(hotswan-v2/classes.index) is not on the test classpath — the HotSwan Gradle plugin wires it " +
        "automatically from 2.0.0-beta05; on older versions upgrade the plugin.",
    )
  }

  // ── Literal-patch fast path ────────────────────────────────────────────────
  //
  // The compiler wraps literal constants in user code (in both the installed bytecode and the
  // `_INTERP` sibling) as `Interpreter.literalXxx("file:offset:idx", <constant>)`, so a literal-only
  // edit applies without recompiling: the IDE pushes a `LITERAL_PATCH` (`0x0F`) frame of
  // `{key -> newValue}`, `HotSwanV2Server` updates [literalMap] and bumps [literalSignal], and Compose
  // invalidates exactly the scopes that read a changed literal. With no patches each call costs one
  // snapshot read, one empty-map lookup and a `?: default`. A bytecode reload of a class drops the
  // entries that class re-bakes ([invalidateLiteralOverlayFor]).

  /** `"file:offset:idx" -> patched value` (Int/Long/Float/Double/Boolean/Char/String). Copy-on-write so
   *  reads are lock-free; written by [applyLiteralPatch] and [invalidateLiteralOverlayFor]. */
  @Volatile private var literalMap: Map<String, Any?> = emptyMap()

  /**
   * The invalidation seam (see [LiteralInvalidationSignal]). Every wrapper observes it before its map
   * lookup, so the scope that read a literal subscribes and [bumpLiteralVersion] invalidates exactly
   * those scopes.
   *
   * Built at class init and never rebuilt: it must exist before the first read that has to subscribe,
   * since a lazily created state subscribes nobody for the patch that created it
   * ([primeLiteralInvalidation] makes that ordering explicit). Nullable because this module has no
   * runtime Compose dependency and must load where `androidx.compose.runtime` is absent; `null` means
   * the process cannot be snapshot-observed and the server falls back to the whole-tree pass.
   */
  private val literalSignal: LiteralInvalidationSignal? =
    runCatching { SnapshotLiteralInvalidationSignal() }
      // Logged, not swallowed: this costs every later patch a whole-tree recomposition, and a missing
      // Compose is only the likeliest cause (a deep-dispatch `StackOverflowError` or a Compose version
      // skew land here too).
      .onFailure { HotLog.w(TAG_LITERAL, "snapshot invalidation seam unavailable: $it") }
      .getOrNull()

  /** [HotLog] tag for the literal seam; the server's own `TAG` is private to it. */
  private const val TAG_LITERAL: String = "HotSwanV2"

  /**
   * True if the literal overlay's `mutableStateOf` could be constructed in this process. Only the
   * startup half of the answer: `Snapshot.sendApplyNotifications` is linked at the first patch, so a
   * Compose skew can still surface later through [bumpLiteralVersion]'s return value.
   */
  internal val literalSnapshotInvalidationActive: Boolean get() = literalSignal != null

  /**
   * Touches the seam from `HotSwanV2Server.start()`, which runs before the first composition, so the
   * `MutableState` is created outside any composition. A state created inside the observed read that
   * first uses it notifies nobody, which would swallow the first patch of a session. Returns
   * [literalSnapshotInvalidationActive] so the caller can log which mechanism is in use.
   */
  internal fun primeLiteralInvalidation(): Boolean = literalSnapshotInvalidationActive

  /**
   * Invalidates every composable that read one of [keys]. Returns false when the seam is unavailable
   * or the bump failed, the only case in which the caller may fall back to walking the tree.
   *
   * Main thread only. The socket thread merges the map ([applyLiteralPatch]) but must not bump: a
   * snapshot write from a background thread is published only when something later advances the
   * global snapshot, so the invalidation could land on an unrelated frame or race a composition
   * reading these states. `handleLiteralPatch` calls this inside its existing main-thread hop
   * (pinned by `LiteralPatchInvalidationSeamTest`).
   */
  internal fun bumpLiteralVersion(keys: Set<String>): Boolean {
    val signal = literalSignal ?: return false
    // Catches Throwable on purpose: `Snapshot.sendApplyNotifications` is first linked here, so a
    // Compose skew can throw `NoSuchMethodError`, which the caller's `catch (e: Exception)` would let
    // reach the main looper and crash the app. Returning false routes the patch to the whole-tree pass.
    return runCatching { signal.bump(keys) }
      .onFailure {
        HotLog.e(TAG_LITERAL, "literal snapshot bump failed; falling back to the whole-tree pass", it)
      }
      .isSuccess
  }

  // ── Class-bytes reload invalidation: the same seam, applied to code ─────────────────────────

  /**
   * See [CodeInvalidationSignal]. Built at class-init and primed at server start for the reason
   * [literalSignal] is: a lazily created state would subscribe nobody for the reload that created it.
   */
  private val codeSignal: CodeInvalidationSignal? =
    runCatching { SnapshotCodeInvalidationSignal() }
      .onFailure { HotLog.w(TAG_LITERAL, "code invalidation seam unavailable: $it") }
      .getOrNull()

  /**
   * [codeSignal] while code tokens are on. On from class init so no method execution precedes it;
   * [primeCodeInvalidation] can only turn it off, never back on, since a scope that ran while it was
   * off subscribed to nothing.
   */
  @Volatile private var liveCodeSignal: CodeInvalidationSignal? = codeSignal

  internal val codeSnapshotInvalidationAvailable: Boolean get() = codeSignal != null

  internal val codeSnapshotInvalidationActive: Boolean get() = liveCodeSignal != null

  /**
   * Called once from the server's `start()`, before the first composition. [enabled] `false` (see
   * [HotSwanV2Server.codeTokensEnabled]) turns the seam off for the process: every class-bytes reload
   * then takes the whole-tree pass.
   */
  internal fun primeCodeInvalidation(enabled: Boolean): Boolean {
    if (!enabled) liveCodeSignal = null
    return codeSnapshotInvalidationActive
  }

  /**
   * Tests only: [signal], or a fresh seam, switched on. [primeCodeInvalidation]'s latch is
   * process-wide, so a test that starts a server on a JVM (where the switch defaults off) would
   * otherwise decide every later test's route.
   */
  internal fun resetCodeInvalidationForTesting(
    signal: CodeInvalidationSignal? = runCatching { SnapshotCodeInvalidationSignal() }.getOrNull(),
  ) {
    liveCodeSignal = signal
  }

  /**
   * The hot path: [StackInterpreter.interpret] calls this at every interpreted method entry. Only a
   * composable reads; see [CodeInvalidationSignal]'s "Only composables".
   */
  internal fun observeCode(owner: InterpretedClass, method: MethodNode) {
    val signal = liveCodeSignal ?: return
    if (takesComposer(method.desc)) signal.observe(owner.internalName, method.name, method.desc)
  }

  /** After a restartable composable's `startRestartGroup`, so its own scope subscribes too. */
  internal fun observeCodeInOwnScope(owner: InterpretedClass, method: MethodNode) {
    liveCodeSignal?.observe(owner.internalName, method.name, method.desc)
  }

  /**
   * Whether [desc] belongs to a composable: the Compose compiler appends the `Composer` and then only
   * `Int`s (`$changed`, `$default`). Read from the end because this runs on every interpreted call,
   * where a substring search of the whole descriptor was measurably slower.
   */
  internal fun takesComposer(desc: String): Boolean {
    val close = desc.lastIndexOf(')')
    var i = close - 1
    while (i > 0 && desc[i] == 'I') i--
    // At least one Int after it, and the Composer's descriptor ending right before them.
    val start = i + 1 - COMPOSER_DESCRIPTOR.length
    return i < close - 1 && start >= 1 && desc.regionMatches(start, COMPOSER_DESCRIPTOR, 0, COMPOSER_DESCRIPTOR.length)
  }

  private const val COMPOSER_DESCRIPTOR: String = "Landroidx/compose/runtime/Composer;"

  /**
   * Main thread only. `null` when the seam is off or the bump threw, and then the caller must take the
   * whole-tree pass; the width of `runCatching` is the same deliberate choice as in [bumpLiteralVersion].
   */
  internal fun bumpCode(changed: Collection<CodeKey>): CodeBump? {
    val signal = liveCodeSignal ?: return null
    return runCatching { signal.bump(changed) }
      .onFailure { HotLog.e(TAG_LITERAL, "code token bump failed; falling back to the whole-tree pass", it) }
      .getOrNull()
  }

  /**
   * Read probe: the only way to tell a patched key from one that bytecode actually reads.
   *
   * [applyLiteralPatch] reports how many entries it wrote, but a literal the compiler never wrapped
   * (inside a `remember {}` lambda, or a `res:*` call site no transformer reached) would still count
   * as applied over an unchanged screen. The wrappers are the only code that knows a key was consumed.
   *
   * `null` except while a literal patch settles, so the disarmed path costs a field read and a null
   * check next to the map lookup, with no counter, lock or allocation. Armed by
   * [armLiteralReadProbe], read and disarmed by [takeLiteralReadProbe]. A set, so a key re-read by
   * several recompositions counts once.
   */
  @Volatile private var literalReadProbe: MutableSet<String>? = null

  /**
   * Arms [literalReadProbe] for one literal patch; read it back with [takeLiteralReadProbe]. Re-arming
   * replaces the older probe: the newer patch is the one a pusher waits on, and the older settle then
   * finds `null` and reports "not measured".
   */
  internal fun armLiteralReadProbe() {
    literalReadProbe = java.util.concurrent.ConcurrentHashMap.newKeySet()
  }

  /**
   * Disarms the probe and returns the keys a wrapper read while it was armed, or `null` when nothing
   * was armed, meaning "not measured", never "nothing was read".
   */
  internal fun takeLiteralReadProbe(): Set<String>? {
    val probe = literalReadProbe ?: return null
    literalReadProbe = null
    return probe.toSet()
  }

  /** Test seam: the probe's current contents without disarming it. `null` when not armed. */
  internal fun peekLiteralReadProbe(): Set<String>? = literalReadProbe?.toSet()

  @JvmStatic public fun literalString(key: String, default: String): String {
    literalSignal?.observe(key) // before the lookup: a miss must subscribe too
    val patched = literalMap[key] as? String ?: return default
    // Recorded only on a typed hit: after a failed `as?` the wrapper returned `default`, so the key
    // was not actually read.
    literalReadProbe?.add(key)
    return patched
  }

  @JvmStatic public fun literalInt(key: String, default: Int): Int {
    literalSignal?.observe(key) // before the lookup: a miss must subscribe too
    val patched = literalMap[key] as? Int ?: return default
    // Recorded only on a typed hit: after a failed `as?` the wrapper returned `default`, so the key
    // was not actually read.
    literalReadProbe?.add(key)
    return patched
  }

  @JvmStatic public fun literalLong(key: String, default: Long): Long {
    literalSignal?.observe(key) // before the lookup: a miss must subscribe too
    val patched = literalMap[key] as? Long ?: return default
    // Recorded only on a typed hit: after a failed `as?` the wrapper returned `default`, so the key
    // was not actually read.
    literalReadProbe?.add(key)
    return patched
  }

  @JvmStatic public fun literalFloat(key: String, default: Float): Float {
    literalSignal?.observe(key) // before the lookup: a miss must subscribe too
    val patched = literalMap[key] as? Float ?: return default
    // Recorded only on a typed hit: after a failed `as?` the wrapper returned `default`, so the key
    // was not actually read.
    literalReadProbe?.add(key)
    return patched
  }

  @JvmStatic public fun literalDouble(key: String, default: Double): Double {
    literalSignal?.observe(key) // before the lookup: a miss must subscribe too
    val patched = literalMap[key] as? Double ?: return default
    // Recorded only on a typed hit: after a failed `as?` the wrapper returned `default`, so the key
    // was not actually read.
    literalReadProbe?.add(key)
    return patched
  }

  @JvmStatic public fun literalBoolean(key: String, default: Boolean): Boolean {
    literalSignal?.observe(key) // before the lookup: a miss must subscribe too
    val patched = literalMap[key] as? Boolean ?: return default
    // Recorded only on a typed hit: after a failed `as?` the wrapper returned `default`, so the key
    // was not actually read.
    literalReadProbe?.add(key)
    return patched
  }

  @JvmStatic public fun literalChar(key: String, default: Char): Char {
    literalSignal?.observe(key) // before the lookup: a miss must subscribe too
    val patched = literalMap[key] as? Char ?: return default
    // Recorded only on a typed hit: after a failed `as?` the wrapper returned `default`, so the key
    // was not actually read.
    literalReadProbe?.add(key)
    return patched
  }

  // ── Resource-patch fast path ───────────────────────────────────────────────
  //
  // An extension of the literal fast path to Android resources. `ResourceWrapTransformer` wraps
  // `stringResource(R.string.X)`, `integerResource(R.integer.Y)` and the color and dimension variants
  // in `@Composable` bodies as `Interpreter.resourceXxx("res:{type}:{name}", default = <original>)`.
  // For a value edit in resource XML the IDE pushes a regular `LITERAL_PATCH` with `res:{type}:{name}`
  // keys, so one map serves both; the key prefix tells a source literal from a resource.
  //
  // Wrapping calls instead of swapping `Resources` avoids a resource compile and fragile
  // `AssetManager` reflection, and costs one map lookup per call site. `Resources.getString()` calls
  // outside a composable are not covered; those edits take the full reload path.

  /** `androidx.compose.ui.res.stringResource(R.string.X)` overlay. Returns the patched value if `res:string:X`
   *  is in [literalMap], else the original `default` (which is the unwrapped `stringResource(...)` call). */
  @JvmStatic public fun resourceString(key: String, default: String): String {
    literalSignal?.observe(key) // before the lookup: a miss must subscribe too
    val patched = literalMap[key] as? String ?: return default
    // Recorded only on a typed hit: after a failed `as?` the wrapper returned `default`, so the key
    // was not actually read.
    literalReadProbe?.add(key)
    return patched
  }

  /** `androidx.compose.ui.res.integerResource(R.integer.X)` overlay. The XML stores integers as strings, so the
   *  IDE-side analyzer typed these as `"int"` and `parseLiteralPatchValues` parsed them via [parseIntFlexible]. */
  @JvmStatic public fun resourceInt(key: String, default: Int): Int {
    literalSignal?.observe(key) // before the lookup: a miss must subscribe too
    val patched = literalMap[key] as? Int ?: return default
    // Recorded only on a typed hit: after a failed `as?` the wrapper returned `default`, so the key
    // was not actually read.
    literalReadProbe?.add(key)
    return patched
  }

  /** `androidx.compose.ui.res.colorResource(R.color.X)` overlay, as a 32-bit ARGB `Long`.
   *
   *  `Color` is a value class from `compose-ui-graphics`, which this runtime does not depend on, so the
   *  call site does the crossing: `Color(Interpreter.resourceColor("res:color:X",
   *  default = <orig>.toArgb().toLong()).toInt())`. The ARGB value matches XML `#AARRGGBB` exactly
   *  (alpha 0xFF for `#RRGGBB`), so the round trip is bit-exact. */
  @JvmStatic public fun resourceColor(key: String, default: Long): Long {
    literalSignal?.observe(key) // before the lookup: a miss must subscribe too
    val patched = literalMap[key] as? Long ?: return default
    // Recorded only on a typed hit: after a failed `as?` the wrapper returned `default`, so the key
    // was not actually read.
    literalReadProbe?.add(key)
    return patched
  }

  /** `androidx.compose.ui.res.dimensionResource(R.dimen.X)` overlay, as the `Float` inside `Dp`.
   *
   *  The call site wraps as `Dp(Interpreter.resourceDp("res:dimen:X", default = <orig>.value))`, like
   *  [resourceColor]. The IDE strips the unit suffix and sends a float, so an `sp` or `px` dimen is
   *  read as `dp`; keep hot-reloadable dimens in `dp`. */
  @JvmStatic public fun resourceDp(key: String, default: Float): Float {
    literalSignal?.observe(key) // before the lookup: a miss must subscribe too
    val patched = literalMap[key] as? Float ?: return default
    // Recorded only on a typed hit: after a failed `as?` the wrapper returned `default`, so the key
    // was not actually read.
    literalReadProbe?.add(key)
    return patched
  }

  /** True iff any literal patch has been applied (so [HotSwanV2Server] can skip the recompose otherwise). */
  internal val hasLiteralPatches: Boolean get() = literalMap.isNotEmpty()

  /** Merges `{key -> typed value}` into [literalMap] (copy-on-write) and returns the count merged.
   *
   * `@Synchronized` with [invalidateLiteralOverlayFor]: both publish a whole new map, so without a
   * shared monitor a concurrent patch and reload could each build from the same snapshot and lose one
   * write. Reads stay lock-free. */
  @Synchronized
  internal fun applyLiteralPatch(typedValues: Map<String, Any?>): Int {
    if (typedValues.isEmpty()) return 0
    literalMap = HashMap(literalMap).apply { putAll(typedValues) }
    return typedValues.size
  }

  /**
   * After a bytecode reload installs [pushedClasses], drops every [literalMap] entry those classes
   * re-bake (the key of every `Interpreter.literalXxx(key, default)` site they carry) and returns the
   * dropped keys. Called from [HotSwanV2Server.handleReload] after the class-table swap and before
   * the recompose is posted.
   *
   * An overlay entry is live only while the running bytecode's baked `default` disagrees with the
   * source. A reload replaces the baked default, and a leftover entry would shadow it: the IDE pushes
   * a literal patch only for literal-only saves, so after patching `16` to `24` and then saving `16`
   * together with a structural edit, the full reload carries `16` but the overlay would keep showing
   * `24`. Keys also embed a character offset, so an edit above a patched literal can make a stale key
   * name a different literal.
   *
   * Per key rather than clearing the whole overlay:
   *  - `res:*` entries must survive: their `default` comes from the installed APK's resources, which
   *    a class push does not replace, so the overlay is the only carrier of a resource edit. They are
   *    excluded by callee (only `literalXxx` sites are collected), not by prefix.
   *  - An entry for a class this push does not carry is still the live carrier.
   *
   * A literal inlined into several classes shares one key, so pushing only some of them drops the
   * key for all; the others fall back to their compiled default until they are pushed too. Costs
   * nothing when no patch is outstanding; otherwise one `SKIP_DEBUG or SKIP_FRAMES` visitor pass per
   * class.
   */
  @Synchronized
  internal fun invalidateLiteralOverlayFor(pushedClasses: Collection<ByteArray>): Set<String> {
    val live = literalMap
    if (live.isEmpty() || pushedClasses.isEmpty()) return emptySet()
    val rebaked = HashSet<String>()
    for (bytes in pushedClasses) {
      try {
        ClassReader(bytes).accept(
          LiteralKeyCollector(live.keys, rebaked),
          ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
        )
      } catch (_: Throwable) {
        // The reload handler already checked every class, and a scanner failure must never fail a
        // good push; at worst this class keeps its stale overlay entries.
      }
    }
    if (rebaked.isEmpty()) return emptySet()
    literalMap = HashMap(live).apply { for (key in rebaked) remove(key) }
    return rebaked
  }

  /** Test-only overlay reset: the overlay is process-global, so a leaked entry from a sibling test
   *  would make an assertion pass for the wrong reason. */
  @Synchronized
  internal fun invalidateLiteralOverlayForTesting() {
    literalMap = emptyMap()
    // Per-key tokens outlive the overlay in production (they are subscriptions), so clear them too,
    // or the previous test's narrowing carries into the next one.
    (literalSignal as? SnapshotLiteralInvalidationSignal)?.forgetKeysForTesting()
  }

  /** JVM internal name of this object, which every literal and resource wrapper call targets. */
  private const val INTERPRETER_INTERNAL_NAME: String =
    "com/skydoves/compose/hotswan/interpreter/runtime/Interpreter"

  /**
   * Name prefix of the source-literal wrappers ([literalString] … [literalChar]) whose `default` a
   * bytecode push re-bakes. Does not match `resourceXxx`; see [invalidateLiteralOverlayFor].
   */
  private const val LITERAL_WRAPPER_PREFIX: String = "literal"

  /** Hands every method body to [LiteralKeyMethodVisitor]; collects nothing itself. */
  private class LiteralKeyCollector(
    private val live: Set<String>,
    private val sink: MutableSet<String>,
  ) : ClassVisitor(Opcodes.ASM9) {
    override fun visitMethod(
      access: Int,
      name: String,
      descriptor: String,
      signature: String?,
      exceptions: Array<out String>?,
    ): MethodVisitor = LiteralKeyMethodVisitor(live, sink)
  }

  /**
   * Collects the key of every `Interpreter.literalXxx(key, default)` site that is in the live overlay
   * ([live]).
   *
   * The emitted shape is `LDC <key>; <constant>; INVOKESTATIC Interpreter.literalXxx`, so the key is
   * the most recent String constant, except for `literalString`, whose String `default` pushes the
   * key one slot back. The opcode is not filtered, so a change to an `INSTANCE`-receiver call form
   * cannot blind this. The `key in live` test makes a mis-pick harmless: only an existing overlay key
   * (`"Home.kt:412:0"`, `"res:string:app_name"`) can be dropped.
   */
  private class LiteralKeyMethodVisitor(
    private val live: Set<String>,
    private val sink: MutableSet<String>,
  ) : MethodVisitor(Opcodes.ASM9) {
    private var previousString: String? = null
    private var lastString: String? = null

    override fun visitLdcInsn(value: Any?) {
      if (value is String) {
        previousString = lastString
        lastString = value
      }
    }

    override fun visitMethodInsn(
      opcode: Int,
      owner: String,
      name: String,
      descriptor: String,
      isInterface: Boolean,
    ) {
      if (owner == INTERPRETER_INTERNAL_NAME && name.startsWith(LITERAL_WRAPPER_PREFIX)) {
        val key = if (name == "literalString") previousString else lastString
        if (key != null && key in live) sink += key
      }
    }
  }

  /** Parses `{key -> stringified value}` plus `{key -> type name}` into `{key -> typed value}`.
   *
   * `int`/`long` accept hex (`0x…`) and binary (`0b…`) besides decimal, because the IDE forwards the
   * literal's source form (`"0xFF19DC34"` for `Color(0xFF19DC34)`), which `toLongOrNull()` rejects.
   * A value that fails to parse is skipped. */
  internal fun parseLiteralPatchValues(patches: Map<String, String>, types: Map<String, String>): Map<String, Any?> {
    if (patches.isEmpty()) return emptyMap()
    val out = LinkedHashMap<String, Any?>(patches.size)
    for ((k, v) in patches) {
      out[k] = when (types[k]?.lowercase()) {
        "int" -> parseIntFlexible(v) ?: continue
        "long" -> parseLongFlexible(v) ?: continue
        "float" -> v.toFloatOrNull() ?: continue
        "double" -> v.toDoubleOrNull() ?: continue
        "boolean" -> v.toBooleanStrictOrNull() ?: continue
        "char" -> v.singleOrNull() ?: continue
        "string", null -> v
        else -> v // unknown type tag: treat as string
      }
    }
    return out
  }

  /** Parses an Int from decimal, hex (`0x`), binary (`0b`) or octal (`0`), with an optional leading
   *  `-` and a tolerated trailing `L`. Returns null on failure. */
  private fun parseIntFlexible(raw: String): Int? {
    val s = raw.trim().removeSuffix("L").removeSuffix("l")
    if (s.isEmpty()) return null
    // Binary needs an explicit radix: `Integer.decode` does not accept `0b…`.
    val bin = s.removePrefix("0b").removePrefix("0B")
    if (bin !== s) return runCatching { Integer.parseInt(bin, 2) }.getOrNull()
    return runCatching { Integer.decode(s) }.getOrNull()
  }

  /** Long counterpart of [parseIntFlexible]. */
  private fun parseLongFlexible(raw: String): Long? {
    val s = raw.trim().removeSuffix("L").removeSuffix("l")
    if (s.isEmpty()) return null
    val bin = s.removePrefix("0b").removePrefix("0B")
    if (bin !== s) return runCatching { java.lang.Long.parseLong(bin, 2) }.getOrNull()
    return runCatching { java.lang.Long.decode(s) }.getOrNull()
  }
}
