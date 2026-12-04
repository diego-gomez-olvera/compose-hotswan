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

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.currentComposer
import java.util.concurrent.ConcurrentHashMap

/**
 * Public entry surface of the Android interpreter runtime.
 *
 * Responsibilities:
 *  - Fail-fast check that the Compose runtime API the interpreter calls is present ([assertBoundaryApiPresent]).
 *  - One [InterpreterDispatcher] per Application (a single one per process in practice).
 *  - [setContentInterpreted], which loads a fixture `.class` from `assets/hotswan-v2-fixtures/` and
 *    dispatches the named composable inside `setContent { ... }`.
 *  - One process-lifetime [HotSwanV2Server], started lazily with the dispatcher, so IDE-driven hot
 *    reloads land without an explicit init step.
 */
@HotSwanV2PoCApi
public object HotSwanRoot {
  private const val TAG = "HotSwanV2"

  /** One dispatcher per Application; `computeIfAbsent` guarantees a single instance under concurrency. */
  private val dispatchers = ConcurrentHashMap<Application, InterpreterDispatcher>()

  @Volatile
  private var boundaryApiAsserted: Boolean = false

  /**
   * Idempotency guard for [Application.installInterpreterBaseline], which runs from `HotSwanV2Initializer`
   * and may also be called by the app.
   */
  @Volatile
  internal var baselineInstalled: Boolean = false

  // Background baseline fill. Registering every baseline class on the main thread at startup can cause an
  // ANR, so the fill runs on a daemon thread and a class needed earlier is registered on demand
  // ([lazyRegisterBaseline]).
  @Volatile
  private var lazyBaselineSource: ClassBytesSource? = null

  @Volatile
  private var lazyBaselineDispatcher: InterpreterDispatcher? = null

  /** Internal names of the baseline classes, so [lazyRegisterBaseline] can skip native classes. */
  @Volatile
  private var lazyBaselineNames: Set<String>? = null

  /** True once the background fill has registered every baseline class. */
  @Volatile
  internal var baselineFillComplete: Boolean = false

  /** Publishes the on-demand source so [lazyRegisterBaseline] can run before the fill ends. */
  internal fun installLazyBaselineSource(
    source: ClassBytesSource,
    dispatcher: InterpreterDispatcher,
    baselineNames: Set<String>,
  ) {
    lazyBaselineSource = source
    lazyBaselineDispatcher = dispatcher
    lazyBaselineNames = baselineNames
  }

  internal fun markBaselineFillComplete() {
    baselineFillComplete = true
  }

  /**
   * Registers one baseline class on demand when the background fill has not reached it yet; otherwise it
   * would fall through to the ART bridge and fail with ClassNotFoundException (the class is not in the DEX).
   * Returns null once the fill is complete, for a native class, or when the asset is absent. The race with
   * the fill is idempotent (`installOrSwapFromBytecode` uses CHM `compute`) and not re-entrant.
   */
  internal fun lazyRegisterBaseline(internalName: String): InterpretedClass? {
    if (baselineFillComplete) return null
    val names = lazyBaselineNames ?: return null
    // Native (non-baseline) class: the caller takes its ART bridge path.
    if (internalName !in names) return null
    val source = lazyBaselineSource ?: return null
    val dispatcher = lazyBaselineDispatcher ?: return null
    val bytes = source.loadOne(internalName) ?: return null
    // install-if-absent: a hot push that raced us here wins over the baseline.
    return dispatcher.registerBaseline(bytes)
  }

  /** Process-singleton socket server, started lazily on first dispatcher creation. */
  @Volatile
  private var server: HotSwanV2Server? = null

  internal fun dispatcherFor(activity: ComponentActivity): InterpreterDispatcher =
    dispatcherForApplication(activity.application)

  /**
   * The one-per-[Application] [InterpreterDispatcher], used by [Application.installInterpreterBaseline] and
   * by every `ComponentActivity` via [dispatcherFor].
   */
  internal fun dispatcherForApplication(app: Application): InterpreterDispatcher =
    dispatchers.computeIfAbsent(app) { _ ->
      val classTable = ClassTable()
      val artBridge = ReflectionArtBridge(app.classLoader)
      // A pushed class that already exists in the install-time DEX is not registered as an
      // InterpretedClass, preserving DEX-side object identity for `instanceof` checks across the bridge.
      classTable.setArtClassProbe { internalName ->
        try {
          artBridge.loadArtClass(internalName)
          true
        } catch (_: ClassNotFoundException) {
          false
        } catch (_: NoClassDefFoundError) {
          false
        }
      }
      // On-demand baseline resolution; a callback, so the core ClassTable does not reference this shell.
      classTable.setLazyBaselineProbe { internalName -> lazyRegisterBaseline(internalName) }
      // The APK's own bytes for a class, used as the comparison baseline for a pushed method. Read from the
      // source directly, because the registered `InterpretedClass` is overwritten by the first reload.
      classTable.setBaselineBytesProbe { internalName ->
        lazyBaselineSource?.let { source -> runCatching { source.loadOne(internalName) }.getOrNull() }
      }
      val dispatcher = InterpreterDispatcher(
        classTable = classTable,
        artBridge = artBridge,
      )
      // Process-singleton server with no `stop()` in production, so it must never arm process-global
      // Compose state it cannot release. A start failure is logged, never thrown.
      try {
        server = HotSwanV2Server(
          dispatcher,
          app.classLoader,
          portFile = AndroidPortFilePersistence(app),
          mainThread = AndroidMainThreadExecutor(),
          inspectorSnapshot = { InspectorService.buildSnapshot(it) },
          // Published on the heartbeat so a pusher that resolved the wrong port is refused instead of loading
          // another app's bytecode. `packageName` is the installed applicationId, which Gradle compares against.
          appIdentity = app.packageName.orEmpty(),
        ).also { it.start() }
      } catch (e: Exception) {
        // Terminal for the process (`start()` already retries busy ports), so hot reload is gone while the
        // app looks healthy. [ServerStartFailureAdvisory] explains the cause (often a missing `INTERNET`
        // permission) and the fix; logged at ERROR with the stack trace.
        HotLog.e(TAG, ServerStartFailureAdvisory.describe(e), e)
      }
      // Release recorded `remember{}` values when an Activity is destroyed: they can capture the Activity
      // and are held by the process-lifetime dispatcher (see ActivityDestroyedCacheClear.kt). A failure is
      // caught as `Throwable` (stubbed Applications raise `Error`s) so dispatcher creation still succeeds;
      // the recorder's LRU bound then limits retention.
      try {
        installActivityDestroyedCacheClearOnce(app) { dispatcher.clearRecordedCacheValues() }
      } catch (t: Throwable) {
        HotLog.w(
          TAG,
          "Activity-destroyed cache-clear hook not installed; recorded `remember{}` values will " +
            "only be released by the recorder's per-identity LRU bound",
          t,
        )
      }
      // Publish for compiler-emitted `Interpreter.dispatch(...)` stub bodies (last writer wins).
      Interpreter.active = dispatcher
      dispatcher
    }

  /**
   * Fail-fast check that the Compose runtime API the interpreter calls is on the classpath, naming the first
   * missing member instead of failing later with `NoSuchMethodError`. Idempotent.
   *
   * [fixtureTarget] adds Material3's `TextKt`, which only the bundled PoC fixture calls
   * ([setContentInterpreted]). The app's own baseline never needs it: required there, every app without Material3
   * (Material 2 only, or foundation only) crashed at launch from the startup provider.
   */
  internal fun assertBoundaryApiPresent(classLoader: ClassLoader, fixtureTarget: Boolean = false) {
    if (fixtureTarget) loadOrThrow(classLoader, "androidx.compose.material3.TextKt")
    if (boundaryApiAsserted) return
    // Composer methods the InterpreterEntry restart scope and the fixture body invoke.
    val composer = loadOrThrow(classLoader, "androidx.compose.runtime.Composer")
    requireMethod(composer, "startReplaceGroup", Int::class.javaPrimitiveType!!)
    requireMethod(composer, "endReplaceGroup")
    requireMethod(composer, "shouldExecute", Boolean::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
    requireMethod(composer, "skipToGroupEnd")
    // ComposerKt static helpers used by compiled composable bodies.
    val composerKt = loadOrThrow(classLoader, "androidx.compose.runtime.ComposerKt")
    requireMethod(composerKt, "isTraceInProgress")
    requireMethod(composerKt, "traceEventEnd")
    require(composerKt.declaredMethods.any { it.name == "sourceInformationMarkerStart" }) {
      "ComposerKt.sourceInformationMarkerStart not found — Compose runtime version mismatch"
    }
    require(composerKt.declaredMethods.any { it.name == "sourceInformationMarkerEnd" }) {
      "ComposerKt.sourceInformationMarkerEnd not found — Compose runtime version mismatch"
    }
    require(composerKt.declaredMethods.any { it.name == "traceEventStart" }) {
      "ComposerKt.traceEventStart not found — Compose runtime version mismatch"
    }
    // ComposablesKt carries the currentComposer intrinsic; presence-only check.
    val composables = loadOrThrow(classLoader, "androidx.compose.runtime.ComposablesKt")
    require(composables.declaredMethods.isNotEmpty()) {
      "ComposablesKt has no methods — Compose runtime classpath is broken"
    }
    // Kotlin stdlib parameter-null check helper (every method's prologue).
    val intrinsics = loadOrThrow(classLoader, "kotlin.jvm.internal.Intrinsics")
    requireMethod(intrinsics, "checkNotNullParameter", Any::class.java, String::class.java)
    // TODO: also check composableLambda / rememberComposableLambda / changedInstance /
    // currentCompositionLocalMap / Recomposer.invalidateGroupsWithKey / setHotReloadEnabled /
    // BaseContinuationImpl / SuspendLambda.
    boundaryApiAsserted = true
  }

  private fun loadOrThrow(classLoader: ClassLoader, binaryName: String): Class<*> = try {
    Class.forName(binaryName, false, classLoader)
  } catch (e: ClassNotFoundException) {
    throw IllegalStateException(
      "Boundary API check failed: $binaryName not on classpath, which the HotSwan runtime calls. Align the app's " +
        "Compose dependencies (`androidx.compose.runtime`) with the HotSwan version's.",
      e,
    )
  }

  private fun requireMethod(klass: Class<*>, name: String, vararg paramTypes: Class<*>) {
    try {
      klass.getDeclaredMethod(name, *paramTypes)
    } catch (e: NoSuchMethodException) {
      throw IllegalStateException(
        "Boundary API check failed: ${klass.name}.$name(${paramTypes.joinToString { it.name }}) " +
          "not found. The Compose runtime version is incompatible with this HotSwan runtime.",
        e,
      )
    }
  }

  internal fun log(message: String) {
    // TODO: expose a log-level toggle ({Debug, Info, Warn, Error}).
    HotLog.i(TAG, message)
  }
}

/**
 * Loads the fixture `.class` [fixtureAssetName] from `assets/hotswan-v2-fixtures/` and renders the
 * composable [nameAndDesc] through the interpreter inside `setContent { }`. [userArgs] must match the
 * composable's declared (Java-level) parameters; Compose's `(composer, $changed)` pair is appended.
 */
@HotSwanV2PoCApi
public fun ComponentActivity.setContentInterpreted(
  fixtureAssetName: String,
  internalName: String,
  nameAndDesc: String,
  vararg userArgs: Any?,
) {
  HotSwanRoot.assertBoundaryApiPresent(classLoader, fixtureTarget = true)
  val dispatcher = HotSwanRoot.dispatcherFor(this)
  val bytes = FixtureLoader.readFixtureBytes(assets, fixtureAssetName)
  dispatcher.register(bytes)
  HotSwanRoot.log("registered fixture $internalName from assets/$fixtureAssetName (${bytes.size} bytes)")

  setContent {
    InterpreterEntry(dispatcher, internalName, nameAndDesc, userArgs)
  }
}

/**
 * Registers the compiler-emitted baseline classes bundled at `assets/hotswan-v2/classes/`, so every
 * `Interpreter.dispatch(...)` stub and dispatch-shimmed coroutine class in an instrumented app resolves.
 *
 * Runs from `HotSwanV2Initializer` (androidx.startup) and can also be called from `Application.onCreate()`.
 * It only registers classes and never runs rewritten code. Idempotent ([HotSwanRoot.baselineInstalled]).
 * Throws if the Compose runtime API is missing ([HotSwanRoot.assertBoundaryApiPresent]), so the app fails at
 * launch rather than mid-recomposition.
 */
@HotSwanV2PoCApi
public fun Application.installInterpreterBaseline() {
  // Do nothing in a non-debuggable process. A Kotlin Multiplatform library can leak the runtime and its
  // startup provider into a consumer's release build, where R8-renamed Compose classes would make
  // [assertBoundaryApiPresent] crash the app on launch.
  if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0) return
  // Idempotency guard; initializers run before `Application.onCreate`, and a redundant pass is harmless.
  if (HotSwanRoot.baselineInstalled) return
  HotSwanRoot.assertBoundaryApiPresent(classLoader)
  val dispatcher = HotSwanRoot.dispatcherForApplication(this)
  // Digest lookups for classes the APK ships no baseline bytes for; read on first use.
  dispatcher.classTable.setInstallDigestProbe(InstalledDigestIndex.probe(assets))
  dispatcher.classTable.setInstalledCodeDigestProbe(InstalledDigestIndex.codeProbe(assets))
  // Publish the on-demand source before the background fill starts. The name set is a directory listing.
  val baselineSource = AssetManagerBytesSource(assets)
  val baselineNames = baselineSource.listNames()
  HotSwanRoot.installLazyBaselineSource(baselineSource, dispatcher, baselineNames)
  // Flip the guard now so a racing manual call is a no-op.
  HotSwanRoot.baselineInstalled = true
  // Load and register off the main thread (eagerly registering a large app's classes can exceed the ANR
  // threshold); classes needed earlier are registered by [HotSwanRoot.lazyRegisterBaseline].
  Thread(
    {
      val baselineClasses = baselineSource.loadAll()
      // install-if-absent: never swap a hot push back to the install-time baseline.
      baselineClasses.forEach { dispatcher.registerBaseline(it) }
      HotSwanRoot.markBaselineFillComplete()
      HotSwanRoot.log(
        "registered ${baselineClasses.size} interpreter baseline class(es) (background fill) from " +
          "assets/${InterpreterAssetLoader.CLASSES_DIR}",
      )
    },
    "hotswan-baseline-fill",
  ).apply { isDaemon = true }.start()
}

/** Composable trampoline that forwards `userArgs + composer + 0 ($changed)` into the interpreter. */
@Composable
private fun InterpreterEntry(
  dispatcher: InterpreterDispatcher,
  internalName: String,
  nameAndDesc: String,
  userArgs: Array<out Any?>,
) {
  // Compose lowers `currentComposer` to the synthetic `$composer` parameter.
  val composer = currentComposer
  val args = arrayOfNulls<Any>(userArgs.size + 2)
  System.arraycopy(userArgs, 0, args, 0, userArgs.size)
  args[userArgs.size] = composer
  args[userArgs.size + 1] = 0 // initial composition: $changed mask = 0
  HotSwanRoot.log("dispatched $internalName.$nameAndDesc with ${userArgs.size} user args")
  dispatcher.dispatch(internalName, nameAndDesc, args)
}
