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

import com.skydoves.compose.hotswan.protocol.Messages
import com.skydoves.compose.hotswan.protocol.Protocol
import com.skydoves.compose.hotswan.protocol.Version
import org.objectweb.asm.ClassReader
import java.io.DataInputStream
import java.io.EOFException
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException

/**
 * The interpreter's hot-reload socket server. Listens on a port from [basePort] and serves
 * [Messages.InterpreterReloadRequest] frames, plus literal patches, held-class queries, heartbeats
 * and inspector requests.
 *
 * Reload flow, in outline:
 *  1. Validate `buildId` against the last known fingerprint; a mismatch replies
 *     [Messages.InterpreterReloadResponse.RestartRequired] and wipes the ClassTable.
 *  2. Validate the request shape (each `interpClasses` key matches its bytecode's class name, and
 *     no class is both pushed and removed); a violation replies `Failed`.
 *  3. Swap each pushed class into the [ClassTable] (static fields and `clinitGuard` survive) and
 *     unregister removed classes.
 *  4. Recompose on the main thread (see [RecomposerInvalidator]) and record the settle.
 *  5. Reply [Messages.InterpreterReloadResponse.Ok].
 *
 * Lifecycle: a process-lifetime singleton started lazily by [HotSwanRoot.dispatcherFor]; the
 * listener thread is a daemon. [stop] exists for test harnesses.
 *
 * Threading: one accept thread owns the ServerSocket; each connection runs on its own daemon thread
 * with a [CONNECTION_READ_TIMEOUT_MS] read timeout (a sleeping laptop leaves half-open sockets).
 * [start], [stop] and [handleReload] are `@Synchronized`, so a reload's wipe and register steps are
 * atomic with respect to each other.
 */
@InternalHotSwanApi
public class HotSwanV2Server(
  private val dispatcher: InterpreterDispatcher,
  private val classLoader: ClassLoader,
  private val basePort: Int = Protocol.DEFAULT_INTERPRETER_PORT,
  /**
   * How many consecutive ports from [basePort] may be bound: the scan window
   * `[basePort, basePort + portScanRange)`. Android keeps the default ([PORT_SCAN_RANGE]) because
   * several hosts may be installed on one device and the IDE discovers the bound port through
   * [portFile]. The desktop shell passes 1: it publishes nothing and the IDE pushes to the fixed
   * `Protocol.DEFAULT_DESKTOP_PORT`, so a second desktop JVM holding [basePort] must surface as a
   * bind failure rather than silently absorbing every reload while this process listens elsewhere.
   */
  private val portScanRange: Int = PORT_SCAN_RANGE,
  /**
   * How the bound port is published for IDE discovery: Android supplies
   * [AndroidPortFilePersistence] (`<filesDir>/hotswan_v2_port`, read via `adb run-as ... cat`); the
   * desktop default [NoOpPortFilePersistence] publishes nothing, since the fixed loopback port is
   * discovery enough.
   */
  private val portFile: PortFilePersistence = NoOpPortFilePersistence,
  /**
   * Runs the reload recompose + drain-poll on the Compose main thread (the SlotTable is
   * main-thread-confined). Android supplies [AndroidMainThreadExecutor]; the desktop shell supplies
   * a Compose-Desktop dispatcher impl.
   */
  private val mainThread: MainThreadExecutor,
  /**
   * Builds the live-composition inspector snapshot JSON (`Messages.InspectorData`) for the IDE, or
   * null when no inspector is wired (the request then gets an empty envelope). Android supplies
   * `InspectorService::buildSnapshot`; a callback because its main-thread hop is Android-only.
   */
  private val inspectorSnapshot: ((ClassLoader) -> String)? = null,
  /**
   * The installed `applicationId` (Android: `Context.packageName`), reported on
   * [Messages.Heartbeat.packageName] so the pusher can refuse to deliver into the wrong app. `""`
   * means no package identity (desktop, tests), which the pusher treats as unprovable and delivers
   * to.
   */
  private val appIdentity: String = "",
  /**
   * Which runtime this server answers for (`true` = host or desktop JVM), used only to word the
   * sentences on [Messages.InterpreterReloadResponse.Ok.message]; it never decides whether
   * something is reported. Injectable so tests, which always run on a host JVM, can assert the
   * Android wording.
   */
  private val hostJvm: Boolean = ArtBridgePlatform.isHostJvm,
  /**
   * How much Java heap this process could still allocate, consulted by [frameAdmissionRefusal]
   * before a large frame is read: `maxMemory()` (ART's growth limit) minus what is live.
   * Pessimistic, since uncollected garbage counts as used, which is why only frames over
   * [FRAME_ADMISSION_FLOOR_BYTES] consult it. Injectable so a test can reach the "does not fit"
   * state.
   */
  private val heapHeadroomBytes: () -> Long = {
    Runtime.getRuntime().let { it.maxMemory() - (it.totalMemory() - it.freeMemory()) }
  },
) {

  internal companion object {
    private const val TAG: String = "HotSwanV2"

    /**
     * Compose's `HotReloader` sentinel key: passed to `HotReloaderKt.invalidateGroupsWithKey(key)`,
     * it treats every group in every running composition as changed and re-creates it on the next
     * recompose, as Android Studio's Live Edit does for an unknown change. Stable since Compose
     * 1.5.
     */
    private const val LIVE_EDIT_INVALID_KEY: Int = -1

    /**
     * Default number of consecutive ports tried from [basePort] (the Android multi-app window);
     * overridable per instance via [portScanRange]. `internal` for `PlatformSeamsTest`.
     */
    internal const val PORT_SCAN_RANGE: Int = 20

    /**
     * `null` to admit this frame, or the sentence to fail it with: the decision between a push too
     * big for this process and an `OutOfMemoryError` inside HotSwan's thread. A first push can
     * carry a whole module (tens of MB of JSON) into an app already near its heap ceiling; the
     * decoded classes alone may not fit, and that must produce an actionable sentence. Catching the
     * `OutOfMemoryError` instead is no substitute: the pressure makes some other thread's
     * allocation fail, wherever the app happens to be.
     *
     * @param payloadSize the frame's declared body size, already range-checked.
     * @param headroom [heapHeadroomBytes], read only above the floor, so an ordinary push neither
     *   pays for nor can fail on a heap probe.
     */
    internal fun frameAdmissionRefusal(frameType: Byte, payloadSize: Int, headroom: () -> Long): String? {
      if (payloadSize <= FRAME_ADMISSION_FLOOR_BYTES) return null
      val headroomBytes = headroom()
      val isReload = frameType == Protocol.FRAME_TYPE_INTERPRETER_RELOAD_REQUEST
      // A reload streams: what survives the decode is the class bytes, and Base64 is 4 bytes of text
      // per 3 bytes of class. Every other frame is held as its literal payload.
      val needed = if (isReload) payloadSize.toLong() * 3L / 4L else payloadSize.toLong()
      val demanded = needed + needed * FRAME_ADMISSION_MARGIN_PERCENT / 100L
      if (demanded <= headroomBytes) return null
      val what = if (isReload) {
        "reload push is ${mib(payloadSize.toLong())} and needs about ${mib(needed)} of Java heap to apply"
      } else {
        "frame 0x${frameType.toUByte().toString(16)} is ${mib(payloadSize.toLong())}"
      }
      val remedy = if (isReload) OUT_OF_HEAP_REMEDY else HEAP_REMEDY
      return "$what, but this app has only ${mib(headroomBytes)} of heap headroom left. " +
        "NOTHING was changed — the app is still running the code it had. $remedy"
    }

    /**
     * Why this reload may not take the code-token path ([CodeInvalidationSignal]) and must
     * recompose the whole tree, or `null` when it may. Only a reload whose whole effect is changed
     * composable bodies qualifies, because a token reaches exactly the scopes that ran a changed
     * composable. Otherwise:
     *  - a non-composable method changed or was added: its callers may be composables HotSwan does
     *    not interpret, or a `remember(key)` only an upstream re-run re-keys, and an added override
     *    changes which body an unchanged call runs;
     *  - a method was removed: a native or generated caller may still call it, and the forced pass
     *    surfaces that inside the reload's window, where the caught-error check and the crash
     *    backstop look;
     *  - new supertypes, re-nesting, a `<clinit>` change (it reaches readers of a static no token
     *    names), a decline or a revert to the installed build (a body outside the change set), a
     *    remember initializer edit (its slot must re-run), a removed class, a class
     *    shadow-registered for the first time (it ran natively, so no scope subscribed), and the
     *    native interpreter (it skips [StackInterpreter]'s own-scope read);
     *  - literal-patch overlays this push re-bakes, when the literal seam cannot re-run their
     *    readers.
     */
    internal fun codeTokenIneligibility(
      available: Boolean,
      switchedOn: Boolean,
      nativeInterpreter: Boolean,
      structural: Boolean,
      staticInitChanged: Boolean,
      declined: Boolean,
      revertedToInstalled: Boolean,
      cacheReinit: Boolean,
      removedClasses: Boolean,
      firstInterpreted: Boolean,
      nonComposableChanged: Boolean,
      removedMethods: Boolean,
      superTypesChanged: Boolean,
      overlaysWithoutLiteralSeam: Boolean,
      changedMethods: Int,
    ): String? = when {
      !available -> "no-snapshot-seam"
      !switchedOn -> "code-tokens-off"
      nativeInterpreter -> "native-interpreter"
      structural -> "structural"
      staticInitChanged -> "clinit-changed"
      declined -> "declined"
      revertedToInstalled -> "reverted-to-installed"
      cacheReinit -> "remember-init"
      removedClasses -> "removed-class"
      firstInterpreted -> "first-interpreted"
      nonComposableChanged -> "non-composable-changed"
      removedMethods -> "removed-method"
      superTypesChanged -> "supertype-changed"
      overlaysWithoutLiteralSeam -> "literal-overlay-dropped"
      changedMethods == 0 -> "no-changed-code"
      else -> null
    }

    /**
     * The code-token switch, read once at [start]. On by default;
     * `adb shell setprop debug.hotswan.codeTokens false` plus an app restart (or
     * `-Dhotswan.codeTokens=false` on a JVM) puts every class-bytes reload back on the whole-tree
     * pass with no token reads.
     */
    internal fun codeTokensEnabled(): Boolean = switchOn("codeTokens", jvmDefault = "true")

    /**
     * The reload drain's cadence switch, read once at [start]: [DRAIN_POLL_MS] when on (the
     * default), [COARSE_DRAIN_POLL_MS] with `adb shell setprop debug.hotswan.fineDrain false` plus
     * an app restart (or `-Dhotswan.fineDrain=false` on a JVM).
     */
    internal fun fineDrainEnabled(): Boolean = switchOn("fineDrain", jvmDefault = "true")

    /**
     * Whether a re-shape whose groups are in no live composition stays off the structural path,
     * read per reload. `adb shell setprop debug.hotswan.liveRestructureOnly false` (or
     * `-Dhotswan.liveRestructureOnly=false` on a JVM) instead replaces the absent groups and
     * re-runs nothing.
     */
    internal fun liveRestructureOnlyEnabled(): Boolean = switchOn("liveRestructureOnly", jvmDefault = "true")

    /**
     * Whether a scoped group replace carries the saved state of the groups it replaces, read per
     * reload. `adb shell setprop debug.hotswan.scopedSaveableCarry false` (or
     * `-Dhotswan.scopedSaveableCarry=false` on a JVM) replaces them with nothing carried. See
     * [carriesSavedStateAcrossScopedReplace].
     */
    internal fun scopedSaveableCarryEnabled(): Boolean = switchOn("scopedSaveableCarry", jvmDefault = "true")

    /**
     * Whether a reload that recomposes in place restarts its edited effects after that recompose
     * rather than before it, read per reload.
     * `adb shell setprop debug.hotswan.effectRestartAfterRecompose false` (or
     * `-Dhotswan.effectRestartAfterRecompose=false` on a JVM) restarts them before. See
     * `restartEditedEffectsAfterRecompose`.
     */
    internal fun effectRestartAfterRecomposeEnabled(): Boolean = switchOn("effectRestartAfterRecompose", jvmDefault = "true")

    /** Whether a push from another HotSwan version is refused (default on). Off exists to measure what it prevents. */
    internal fun versionGuardEnabled(): Boolean = switchOn("versionGuard", jvmDefault = "true")

    /**
     * Why a push compiled by HotSwan [pushed] cannot apply to this app, built with HotSwan [installed], or null when it
     * can: the same version, or a sender that states none (a tool, never the Gradle task).
     */
    internal fun hotswanVersionMismatch(pushed: String, installed: String): String? =
      if (pushed.isEmpty() || pushed == installed) {
        null
      } else {
        "HotSwan $pushed compiled this push, but this app was built with HotSwan $installed. Classes one HotSwan " +
          "compiled cannot be applied to an app another one built, so nothing was changed. Run the app once from " +
          "the IDE so it is built with HotSwan $pushed, then save again."
      }

    /**
     * Whether a scoped group replace captures and injects saved state before disposing the groups.
     * A replace re-creates every `rememberSaveable` in them (a typed field or a selected tab would
     * reset), and the general pre-reload capture is skipped for structural reloads. Only when a
     * live group is replaced; otherwise nothing is re-created.
     *
     * Only a registry holding a [TypedStateKey] is carried. A carried value goes to whatever
     * `rememberSaveable` asks for its key after the replace: a typed key names the state and its
     * type, so it lands on that state or nowhere, while an untyped registry (desktop, or the switch
     * off) is keyed by position and would hand each state its neighbour's value. Such a registry
     * starts over.
     */
    internal fun carriesSavedStateAcrossScopedReplace(liveGroupReplaced: Boolean, enabled: Boolean): Boolean =
      liveGroupReplaced && enabled

    /**
     * The re-shaped classes of a push that name no group to replace ([ClassTable.previewRestructuredGroupKeys] came back
     * empty for a class [reshapedOwners] holds). Non-empty sends the reload to the whole-composition rebuild.
     */
    internal fun keylessReshapedOwners(keysByOwner: List<Pair<String, Set<Int>>>, reshapedOwners: Set<String>): List<String> =
      keysByOwner.filter { (owner, keys) -> owner in reshapedOwners && keys.isEmpty() }.map { it.first }

    /**
     * Whether the structural path's group replace provably reached no live group, so the reload's other
     * invalidations must run as well: every re-shaped body of the push is [ClassTable.RestructureProof.provable]
     * (its re-shaped slots, wherever they are, sit in groups keyed by an `Int` in [proof]: its own restart group, or
     * the replace groups it opens around all of its re-shape), [proof] names every key the replace was given (a key
     * the swap added after the preview is not covered), and a complete [snapshot] shows none of those groups live.
     * Anything short of that keeps the structural path as it was.
     */
    internal fun nothingLiveReplaced(
      enabled: Boolean,
      needsStructuralRebuild: Boolean,
      restructuredKeys: Set<Int>,
      proof: ClassTable.RestructureProof?,
      snapshot: SlotPreservation.Snapshot?,
    ): Boolean = enabled && needsStructuralRebuild && restructuredKeys.isNotEmpty() &&
      proof != null && proof.provable && proof.keys.containsAll(restructuredKeys) &&
      snapshot != null && snapshot.complete &&
      SlotPreservation.liveGroupKeys(snapshot, proof.keys).isEmpty()

    /** `debug.hotswan.<name>` on Android (default on), `hotswan.<name>` on a JVM (default [jvmDefault]). */
    private fun switchOn(name: String, jvmDefault: String): Boolean {
      val android = runCatching {
        val systemProperties = Class.forName("android.os.SystemProperties")
        val get = systemProperties.getMethod("get", String::class.java, String::class.java)
        get.invoke(null, "debug.hotswan.$name", "true") as String
      }.getOrNull()
      val v = android ?: System.getProperty("hotswan.$name", jvmDefault)
      return v.lowercase() !in setOf("false", "0", "off", "no")
    }

    /**
     * Which of the classes the pusher offers this process already holds: the subset of [queried]
     * whose offered digest equals [digestOf] for that name, i.e. the classes the pusher may leave
     * out. Anything else (an unknown name, different bytes, an unreadable baseline) ships. The
     * answer is a skip list, so every uncertainty resolves toward shipping: a bigger push, never a
     * withheld edit. Preserves the order of [queried] so replies are deterministic.
     */
    internal fun heldClassNames(queried: Map<String, String>, digestOf: (String) -> String?): List<String> {
      if (queried.isEmpty()) return emptyList()
      val held = ArrayList<String>(queried.size)
      for ((name, offered) in queried) {
        if (offered.isEmpty()) continue
        val mine = runCatching { digestOf(name) }.getOrNull() ?: continue
        if (mine == offered) held += name
      }
      return held
    }

    /** What to do about an app whose Java heap cannot take the frame it is being sent. */
    private const val HEAP_REMEDY: String =
      "Give the app more heap (android:largeHeap=\"true\" on <application>)."

    /**
     * [HEAP_REMEDY] plus the remedy the user can apply without touching the manifest. A push only
     * leaves out classes the app already holds (via the held-class query), so a push that is still
     * this large carries classes genuinely not installed; reinstalling makes them part of the app.
     */
    private const val OUT_OF_HEAP_REMEDY: String =
      HEAP_REMEDY + " A reload can only leave out what this app already holds, so a push still this " +
        "large is one whose classes are genuinely not installed here yet: rebuild and reinstall to " +
        "make them part of the app instead of a reload payload."

    /** Formats bytes the way a heap ceiling is reported (52428800 is `"50.0 MB"`), so the two compare by eye. */
    private fun mib(bytes: Long): String {
      val tenths = (bytes * 10 + (512L * 1024L)) / (1024L * 1024L)
      return "${tenths / 10}.${tenths % 10} MB"
    }

    /** Shared zero-length body for frames whose handler never reads the payload. */
    private val EMPTY_PAYLOAD = ByteArray(0)

    /**
     * Frames at or under this size are admitted without consulting the heap. [heapHeadroomBytes] is
     * pessimistic, so probing for an ordinary kilobyte push could refuse a reload that would have
     * worked. 8 MiB is far above any incremental push and far below a whole-module first push.
     */
    internal const val FRAME_ADMISSION_FLOOR_BYTES: Int = 8 * 1024 * 1024

    /**
     * Fraction of the estimated cost demanded on top of it before a large frame is admitted (25%),
     * covering the per-class ASM parse and the reply, which the estimate does not model.
     */
    private const val FRAME_ADMISSION_MARGIN_PERCENT: Int = 25

    /**
     * Maximum frame payload accepted from the IDE: 256 MiB. A large app's first push carries the
     * whole module's classes (over 50 MB). A localhost development channel, so no DoS concern.
     */
    private const val MAX_PAYLOAD_BYTES: Int = 256 * 1024 * 1024

    /** Per-connection read timeout, so a sleeping or debugger-paused IDE unblocks. */
    private const val CONNECTION_READ_TIMEOUT_MS: Int = 30_000

    /**
     * Ceiling on the app-driving frames' main-thread hop ([onMainThread]). Under the IDE's 5 s read
     * timeout for `0x17`/`0x19`, so a wedged UI thread produces a named reason on the wire instead
     * of the caller's socket timing out with nothing to report.
     */
    private const val MAIN_HOP_TIMEOUT_MS: Long = 4_000L

    /**
     * One log line per caught live-edit error, for every entry, not just the reload-attributable
     * ones: a caught throwable outside that family can still remove the root composition and leave
     * the previous frame on screen, and logging only attributable errors would hide it. The
     * `reloadAttributable` filter belongs to the restart latch
     * ([ReloadCrashBackstop.latchCompositionSchemaChange]), not to what is observable. A healthy
     * edit produces no caught error, so this is silent then. Each line names the class, both flags,
     * the message and the head of the stack.
     */
    internal fun caughtLiveEditErrorLogLines(
      caught: List<RecomposerInvalidator.CaughtLiveEditError>,
    ): List<String> = caught.mapIndexed { i, err ->
      "settle: composition error [${i + 1}/${caught.size}] ${err.exceptionClass} " +
        "(recoverable=${err.recoverable}, reloadAttributable=${err.reloadAttributable}) " +
        "message=${err.message.ifBlank { "<none>" }} " +
        "at ${err.stackHead.ifBlank { "<no stack>" }}"
    }

    /** How many refused class names [refusalNote] prints before it collapses into `(+N more)`. */
    private const val REFUSAL_NOTE_NAME_CAP: Int = 5

    /**
     * The note for classes the swap skipped as already loaded, worded for the runtime that refused
     * them. Fires for any non-empty [refusedClasses] on both platforms: a refusal means those
     * pushed bytes had no effect, whether or not the rest of the batch landed, and on desktop
     * `Ok.message` is the only refusal surface the IDE reads. Only the wording differs: on Android
     * the class lives in the install-time DEX and the remedy is a rebuild and reinstall; on a host
     * JVM it was loaded by the app's own class loader and the remedy is a restart.
     *
     * Repeated refusals of identical bytes are suppressed on the pusher, which remembers refused
     * bytes per app process; an edit that changes a refused class is still delivered, refused and
     * reported.
     */
    internal fun refusalNote(
      refusedClasses: Collection<String>,
      hostJvm: Boolean,
    ): String? {
      if (refusedClasses.isEmpty()) return null
      val names = refusedClasses.take(REFUSAL_NOTE_NAME_CAP).joinToString() +
        (if (refusedClasses.size > REFUSAL_NOTE_NAME_CAP) " (+${refusedClasses.size - REFUSAL_NOTE_NAME_CAP} more)" else "")
      val cause = if (hostJvm) {
        "already loaded by the app's own JVM classloader and not shadow-eligible, so an interpreted " +
          "copy would be a second identity that `is`/`as` would reject) — restart the app to apply: "
      } else {
        "already resident in the install-time DEX and not shadow-eligible) — rebuild + reinstall to apply: "
      }
      return "${refusedClasses.size} class(es) could not be swapped ($cause$names"
    }

    /**
     * Whether an edited initializer's values cannot reach the screen because they belong to a
     * pinned Kotlin `object`:
     *  - [hasSelfInstanceField]: only an `object` has one, and only an `object` is pinned; a file
     *    facade's statics are not, which is why a top-level `val` does reload.
     *  - [staticInitReloaded]: set only when the `<clinit>` body actually changed, which separates
     *    a real edit from a first push (warning on a first push would be a false alarm).
     *  - [absentFromArt]: a DEX-absent object has no ART singleton and serves its fresh overlay
     *    instance. `null` (not probed yet) counts as resident: an object whose initializer was just
     *    edited existed before the edit, and under-reporting would hide a stale value.
     *  - [composeLambdaHolder]: see [isComposeLambdaHolder].
     */
    internal fun isPinnedObjectWithEditedInitializer(
      hasSelfInstanceField: Boolean,
      staticInitReloaded: Boolean,
      absentFromArt: Boolean?,
      composeLambdaHolder: Boolean = false,
    ): Boolean = hasSelfInstanceField && staticInitReloaded && absentFromArt != true && !composeLambdaHolder

    /**
     * Compose's own `ComposableSingletons$<File>Kt`: the `object` holding a file's non-capturing
     * composable lambdas, one static field each. Its initializer changes whenever a lambda's key
     * does, yet nothing in it goes stale under the pin: an existing lambda keeps its key and its
     * block class, whose body the reload swaps in place, and a new key's field is read through the
     * reloaded getter from the overlay. So the pinned-object note must not fire for it.
     */
    internal fun isComposeLambdaHolder(internalName: String): Boolean =
      internalName.substringAfterLast('/').startsWith("ComposableSingletons$")

    /**
     * The file a restructured class's edit lives in, as the user knows it. A class Kotlin
     * regenerates from an inline function's lambda (`...$$inlined$items$default$4`) carries the
     * inline function's source file (such as androidx's `LazyGridDsl.kt`), which the user never
     * opened; its edit lives in its outermost class's file, read via [sourceFileOf] when the push
     * carries that class.
     */
    internal fun shownSourceFile(owner: String, sourceFile: String, sourceFileOf: (String) -> String?): String =
      if ("\$\$inlined\$" !in owner) {
        sourceFile
      } else {
        sourceFileOf(owner.substringBefore('$'))?.takeIf { it.isNotBlank() } ?: sourceFile
      }

    /** The `SourceFile` a class's bytes name, or null when they name none or do not parse. */
    internal fun sourceFileOfClassBytes(bytes: ByteArray): String? = try {
      org.objectweb.asm.tree.ClassNode().also {
        org.objectweb.asm.ClassReader(bytes).accept(it, org.objectweb.asm.ClassReader.SKIP_CODE)
      }.sourceFile
    } catch (e: RuntimeException) {
      HotLog.w(TAG, "sourceFileOfClassBytes: unreadable class bytes (${e.javaClass.simpleName}); naming the class's own file")
      null
    }

    /**
     * The sentence for a re-nesting edit that could not be applied: this Compose runtime cannot
     * replace a group, and patching the new nesting into a tree shaped for the old one would crash
     * the applier, so the file was held back whole and only a restart shows the edit.
     *
     * An applied re-shape gets no sentence here on purpose: this text rides `Ok.message`, which the
     * IDE shows as a partial reload ("part of your edit is not live"), and an applied edit is not
     * partial. Its cost (re-created `remember {}` state) is reported in the device log instead.
     * Pure so the wording is unit-pinned.
     */
    internal fun restructuredFileNote(files: Collection<String>, applied: Boolean): String? {
      if (files.isEmpty() || applied) return null
      val named = files.sorted().joinToString()
      return "hotswan: NOT applied — $named. The edit changes the group/slot shape of composables that " +
        "are already on screen, and this Compose Runtime exposes no way to replace those " +
        "groups; patching the new shape into a tree laid out for the old one would take the UI " +
        "down. The file was held back whole, so what you see is its previous version, intact — " +
        "every other file in this reload did apply. Restart the app to see this edit."
    }

    /**
     * The note for an edited `val` inside a Kotlin `object` (such as
     * `internal object Neon { val Cyan: Color = Color(0xFF33E7FF) }`), which cannot reach the
     * screen: `StackInterpreter.selfInstancePinnedToArt` pins an `object`'s `INSTANCE` to ART's
     * singleton, because a second singleton would break native callers keyed on the first
     * (CompositionLocal lookups, `===`, DI graphs), and that singleton's fields were written by the
     * old initializer. Refreshing them reflectively would reset any mutable state the object holds,
     * so the user is told instead. A top-level `val` does reload. [objects] are the clinit-changed
     * classes matching the pinning condition. Pure.
     */
    internal fun pinnedObjectNote(objects: Collection<String>): String? {
      if (objects.isEmpty()) return null
      val names = objects.take(REFUSAL_NOTE_NAME_CAP).joinToString() +
        (if (objects.size > REFUSAL_NOTE_NAME_CAP) " (+${objects.size - REFUSAL_NOTE_NAME_CAP} more)" else "")
      return "${objects.size} Kotlin object(s) had an edited initializer that CANNOT be applied in " +
        "place — their single instance is pinned to the one the app already built (replacing it " +
        "would break every `===`/CompositionLocal/DI lookup that holds it), so any `val` you edited " +
        "inside them keeps its pre-edit value until you restart the app. Everything else in this " +
        "reload did apply. Move the value to a top-level `val` to make it hot-reloadable, or " +
        "restart: $names"
    }

    /**
     * Turns per-method refusals into the sentence the user receives. [existing] is the R-class skip
     * message, which may be non-empty at the same time; an empty [declined] returns [existing]
     * unchanged, so ordinary pushes are unaffected.
     *
     * The text names which methods were refused (the edit may be in one of them, so "it applied"
     * would be false), why, and the remedy that works. Declines arrive keyed by their
     * [ClassTable.DeclineRemedy] and are rendered per cause, grouped, in a `when` that is
     * exhaustive over the enum, because the two causes need opposite remedies.
     */
    // [hostJvm] has no default on purpose: every caller must state which platform's wording it
    // means, or a test could silently stop covering the device path.
    internal fun appendDeclinedMethods(
      existing: String,
      declined: Map<String, ClassTable.DeclineRemedy>,
      hostJvm: Boolean,
      withheldClassCount: Int = 0,
    ): String {
      if (declined.isEmpty()) return existing
      // The slot-walk analysis is pure ASM, so a desktop reload hits it too; only the noun for the
      // artifact the running process was built from differs.
      val artefactLong = if (hostJvm) "running app" else "installed APK"
      val artefactShort = if (hostJvm) "app" else "APK"
      // Grouped by cause in enum order, so a mixed batch states both causes; names sorted within
      // groups.
      val notes = ClassTable.DeclineRemedy.entries.mapNotNull { remedy ->
        val names = declined.filterValues { it == remedy }.keys.sorted()
        if (names.isEmpty()) return@mapNotNull null
        val causeAndRemedy = when (remedy) {
          ClassTable.DeclineRemedy.COMPILE_MODE_SKEW ->
            "Their \$changed prologue walks the composition's slot table differently from the " +
              "$artefactLong's, because this reload compiled incrementally and the $artefactShort " +
              "did not. Applying them would desync the slot cursor and take the whole composition " +
              "down, so the $artefactShort bodies were kept. " +
              "Rebuild the module non-incrementally (delete <module>/build/kotlin) and save again."
          ClassTable.DeclineRemedy.SLOT_SHAPE_CHANGE ->
            "The edit changed which of its own data slots the method uses, at a position the " +
              "$artefactLong already wrote. Those slots are purely positional — Compose cannot " +
              "re-key them — so applying it would make every later rememberedValue() in the body " +
              "read a slot written for a different call, and the $artefactShort bodies were kept. " +
              "No rebuild of the reload can fix this and neither can restarting: the comparison is " +
              "against the $artefactShort, which a restart re-runs unchanged. " +
              (
                if (hostJvm) {
                  "Rebuild and relaunch the app to apply this edit."
                } else {
                  "Rebuild and reinstall the app to apply this edit."
                }
                )
        }
        "hotswan: ${names.size} method(s) NOT applied — ${names.joinToString(", ")}. $causeAndRemedy"
      }
      // Lambda classes held back with their owner are named: the difference between a truthful
      // refusal and a torn body. They are not recorded as delivered, so the next push re-sends
      // them.
      val withheldNote = if (withheldClassCount > 0) {
        " $withheldClassCount nested lambda class(es) compiled from those bodies were withheld " +
          "with them, so each body and its lambdas stay on one compilation."
      } else {
        ""
      }
      val note = notes.joinToString(" ") + withheldNote
      // The refusal leads: it is the only part of this message that means "your edit is not on
      // screen", so it must come first and must not be what gets truncated behind a long list of
      // other notes.
      return if (existing.isBlank()) note else "$note $existing"
    }

    /**
     * Sentinel `lastBuildId` latched after a [Messages.InterpreterReloadResponse.RestartRequired]
     * reply until the next process start, so an IDE that retries on RestartRequired cannot silently
     * degrade cache coherence.
     */
    private const val RESTART_REQUIRED_SENTINEL: String = "__RESTART_REQUIRED__"

    /**
     * Poll cadence while waiting for the reload's recompose and apply to drain before the settle
     * pass and disarm. The drain ends at the first poll that finds the recomposer drained, so the
     * cadence is latency; it matches [LITERAL_DRAIN_POLL_MS]. Every route that hands the recomposer
     * work does so in the main-thread post queued before the first poll, so no poll sees that work
     * as already drained. The full structural rebuild composes synchronously and leaves
     * `SubcomposeLayout` content to the next measure, which the settle drains itself.
     */
    private const val DRAIN_POLL_MS: Long = 24L

    /** The coarse cadence, the other arm of [fineDrainEnabled]. */
    private const val COARSE_DRAIN_POLL_MS: Long = 120L

    /**
     * The drain's cap, in wall time since the reload's trigger. The poll that notices it may still
     * wait behind one main-thread turn; see [MAX_SETTLE_WAIT_MS].
     */
    private const val DRAIN_DELAY_BUDGET_MS: Long = 2_520L

    /** Delay summed at which a drain that has not proven quiescence logs what holds it (and at the cap). */
    private val DRAIN_REPORT_AT_MS: LongArray = longArrayOf(600L, 1_560L)

    /**
     * The runtime's own ceiling on how long a confirm pull may block, whatever the host asks for.
     *
     * The drain's cap is not a ceiling on the settle: each poll is posted to the main thread, so
     * the poll that reaches [DRAIN_DELAY_BUDGET_MS] can still wait behind whatever the main thread
     * runs (a recompose spending seconds in the interpreter, for example). Healthy settles take
     * well under a second; this leaves wide margin while staying far below
     * [CONNECTION_READ_TIMEOUT_MS], so a waiter never outlives its connection.
     */
    internal const val MAX_SETTLE_WAIT_MS: Long = 12_000L

    /** How often [awaitSettle] re-reads the `@Volatile` record. 20 ms ≈ 0.2 % of a 10 s reload. */
    private const val SETTLE_POLL_MS: Long = 20L

    /**
     * Separator between the class and the message in [ReloadSettleRecord.invalidationError]. `": "`
     * rather than `":"`, so the class name (which never contains a space) splits off unambiguously
     * even when the message itself contains colons.
     */
    internal const val OWN_FAILURE_SEPARATOR: String = ": "

    /** Cap on the message half of [ReloadSettleRecord.invalidationError]; it becomes one IDE line. */
    private const val OWN_FAILURE_MESSAGE_CAP: Int = 300

    /**
     * First generation a `0x0F` literal patch may claim. Reload generations start at 1 and
     * increment once per push, so the two ranges cannot collide in a real session, which lets a
     * literal settle be matched exactly without disturbing the reload path's `>=` contract.
     */
    internal const val LITERAL_GENERATION_BASE: Long = 1_000_000_000L

    /**
     * Drain cadence for a literal patch (and, via [DRAIN_POLL_MS], for reloads). The drain ends the
     * moment the predicate first holds, so the cadence is latency: 24 ms is about 1.5 frames at 60
     * Hz, so the answer is never more than about two frames stale, at roughly 20 predicate reads
     * per patch.
     */
    private const val LITERAL_DRAIN_POLL_MS: Long = 24L

    /**
     * Drain ceiling for a literal patch, as a deadline rather than a poll count: a count expresses
     * a floor whenever the predicate cannot be satisfied and silently rescales with the cadence.
     * The host's `LITERAL_CONFIRM_WAIT_MS` must outlive this (pinned on both sides). Reaching it
     * publishes `recomposerIdle = false`, which the IDE shows as unproven.
     */
    internal const val LITERAL_DRAIN_DEADLINE_MS: Long = 840L

    /**
     * Belt-and-braces bound on the recursion, not a latency knob: with a [MainThreadExecutor] that
     * runs `postDelayed` inline (the unit suite's, and any future stub) wall-clock time never
     * advances, so [LITERAL_DRAIN_DEADLINE_MS] alone would never end the drain. Sized well above
     * `deadline / cadence` = 35 so a real Handler always ends on the deadline instead.
     */
    internal const val MAX_LITERAL_DRAIN_POLLS: Int = 64

    // Literal reads subscribe their own scope through the snapshot seam
    // ([Interpreter.bumpLiteralVersion]), per instance, so no per-key scope walk is needed to prove
    // coverage; the whole-tree pass remains only as the fallback when Compose snapshots are
    // unavailable.
  }

  @Volatile private var serverSocket: ServerSocket? = null

  @Volatile private var acceptThread: Thread? = null

  /**
   * The port actually bound (in `[basePort, basePort + portScanRange)`), or [basePort] until bound;
   * pair it with [isBound] to tell the two apart. `internal` so the desktop bootstrap and tests can
   * assert the real outcome.
   */
  @Volatile
  internal var boundPort: Int = basePort
    private set

  /**
   * True once a `ServerSocket` is actually listening. [start] does not throw when every candidate
   * port is taken (it schedules a background retry), so latch "server started" on this, not on
   * `start()` returning.
   */
  internal val isBound: Boolean get() = serverSocket != null

  /** Last accepted [Messages.InterpreterReloadRequest.buildId]: the cache-coherence guard. */
  @Volatile private var lastBuildId: String? = null

  /**
   * The per-process random half of [imageId]. One server is constructed per app process, so a
   * restart yields a new value (2^-64 collision chance). Not `hashCode()`: identity hashes repeat
   * freely across processes, which is the one comparison this token exists to make. Lazy, so a
   * process that never reloads draws no entropy.
   *
   * TODO: unify with [sessionId]; both name this process for their respective readers.
   */
  private val imageNonce: String by lazy {
    "0x" + java.util.UUID.randomUUID().mostSignificantBits.toULong().toString(16).padStart(16, '0')
  }

  /**
   * Bumped whenever the delivered set is dropped without the process dying (the buildId-mismatch
   * wipe in [handleReload]); see [imageId].
   */
  @Volatile private var imageEpoch: Int = 0

  /**
   * Which app process and delivered-set epoch is answering, the counterpart of iOS's
   * `Messages.OpStreamReloadResponse.Ok.imageId`. The host keeps a delivered set (a class's
   * fingerprint is promoted after a confirmed push and identical bytes are not re-sent), which is
   * only meaningful while the process it was delivered into is alive: on restart every hot-swapped
   * class reverts to its install-time body. Stamping this on the reply lets the host detect that
   * and stop trusting the set.
   *
   * Opaque (compare for equality, never parse) and stable for one epoch. It tracks the
   * delivered-set epoch, not merely the process: [imageEpoch] also advances on an in-process wipe.
   */
  internal val imageId: String get() = "$imageNonce@$imageEpoch"

  /**
   * The identity of this process, so the pusher can tell whether its "already delivered" record
   * (`build/hotswan-v2/emitted-fingerprint/`) still describes the app it is talking to. That record
   * survives `adb install`, force-stops and crashes, while a new process starts from the
   * install-time DEX holding none of the pushed classes; trusting it then would drop a class the
   * running app lacks.
   *
   * One server exists per `Application`, so this is constant for the process and a new process
   * mints a new one. Reported on [Messages.Heartbeat.sessionId] (read before the pusher decides
   * what to drop) and on [Messages.InterpreterReloadResponse.Ok.processSessionId] (stamped into the
   * promoted record). Not [lastBuildId], which is the client's build fingerprint and constant
   * across processes.
   */
  internal val sessionId: String = java.util.UUID.randomUUID().toString()

  /**
   * Monotonic reload counter, bumped by every [handleReload]. Delayed disarm work captures the
   * generation it was scheduled under and only disarms if no newer reload has arrived, so an older
   * reload's timer cannot clear a newer one's state.
   */
  @Volatile private var reloadGeneration: Long = 0

  /**
   * The saved-state injection of the latest reload that made one, until its settle takes back what the recompose did
   * not consume ([SaveableRegistryInjector.withdrawUnconsumed]). A settle that does not end idle, or is overtaken,
   * leaves it for the next reload to take back before capturing. Main thread only.
   */
  private var pendingSavedStateInjection: SaveableRegistryInjector.Injection? = null

  /** The reload drain's poll cadence, set from [fineDrainEnabled] at [start]. */
  @Volatile private var reloadDrainPollMs: Long = DRAIN_POLL_MS

  /** See [StaticArgVoidWindows]. */
  private val staticArgVoidWindows = StaticArgVoidWindows { dispatcher.interpreter.composeStaticArgsAreVoid = it }

  private fun openStaticArgVoidWindow() = staticArgVoidWindows.open()

  private fun closeStaticArgVoidWindow() = staticArgVoidWindows.close()

  /**
   * One reload's post-recompose verdict, recorded at the end of its settle. [caught] is `null` when
   * the error list was not read (a newer reload re-armed first), distinct from an empty list ("read
   * it, found none"): unproven is not clean.
   */
  internal data class ReloadSettleRecord(
    val generation: Long,
    val superseded: Boolean,
    val recomposerIdle: Boolean,
    val settleMs: Long,
    val caught: List<RecomposerInvalidator.CaughtLiveEditError>?,
    /**
     * `<ThrowableClass>: <message>` when HotSwan's own invalidation threw, `""` otherwise. [caught]
     * is Compose's list and never contains our throwable; when our invalidation throws, the
     * composition may never be asked to re-run, and the settle would otherwise read "0 caught
     * errors" as success. Lets [buildReloadConfirm] tell "Compose caught nothing" from "we never
     * got to ask".
     */
    val invalidationError: String = "",
    /** Literal keys this patch merged into the overlay; `-1` when the settle is not a literal patch. */
    val literalKeysPatched: Int = -1,
    /**
     * Literal keys a compiler-emitted wrapper actually read during this settle (`Interpreter`'s
     * read probe); `-1` when not measured. Fewer than [literalKeysPatched] is not an error; see
     * [Messages.ReloadConfirm.literalKeysPatched].
     */
    val literalKeysObserved: Int = -1,
    /**
     * The pending `RestartRequired` reason when this settle ended, `""` when none. Read with
     * [ReloadCrashBackstop.peekLatchedRestartReason] (peek, not consume: the relaunch still arms
     * off the next `handleReload`), so the verdict reaches the confirm reply of the reload that
     * caused it rather than the user's next save.
     */
    val restartReason: String = "",
  )

  /**
   * The newest [ReloadSettleRecord], written once per reload on the main thread and read by
   * [awaitSettle] on a connection thread. `@Volatile` plus an immutable record is the whole
   * synchronization, so a confirm pull never contends with a reload.
   */
  @Volatile private var lastSettle: ReloadSettleRecord? = null

  /**
   * The `0x0F` literal patch's own generation counter and settle slot, separate from
   * [reloadGeneration]. `finishReloadSettle` guards several steps on
   * `reloadGeneration == thisReloadGen` (the interpreter disarm, the restore re-walk, the
   * keyless-body flush and the restart latch), so a shared counter would let a literal patch
   * landing mid-reload cancel them, and pushers matching `generation >= asked` would take the
   * patch's record as the reload's answer. Reload generations count up from 1 and never reach
   * [LITERAL_GENERATION_BASE], so [awaitSettle] can match a literal generation exactly.
   */
  @Volatile private var literalPatchGeneration: Long = LITERAL_GENERATION_BASE

  /** The newest literal-patch settle. See [literalPatchGeneration]; never overwrites [lastSettle]. */
  @Volatile private var lastLiteralSettle: ReloadSettleRecord? = null

  /** Connection counter for daemon thread names (diagnostics only). */
  private var connectionSeq: Int = 0

  /** True once a [BindException]-retry daemon is in flight, so repeated [start] calls don't pile up. */
  @Volatile private var bindRetryInFlight: Boolean = false

  /**
   * True while a background bind retry is still scheduled, so `!`[isBound] does not yet mean hot
   * reload is unavailable. [start] returns after the first failed attempt with retries running;
   * read this alongside [isBound] to tell "not bound yet" from "never will be", and take the final
   * outcome from [bindRetryListener].
   */
  internal val bindRetryPending: Boolean get() = bindRetryInFlight

  /**
   * Notified exactly once when a background bind retry settles: the bound port, or `null` when
   * every retry failed. Not invoked when [stop] cancels the retry. Lets a caller that latched an
   * early status (the desktop bootstrap) correct it once the outcome is known.
   *
   * Invoked off this instance's monitor on purpose: the desktop listener takes the bootstrap lock,
   * and `installInterpreterBaselineDesktop` takes that lock before entering the `@Synchronized`
   * [start], so calling back under the monitor could deadlock. Listener exceptions are swallowed.
   */
  @Volatile internal var bindRetryListener: ((boundPort: Int?) -> Unit)? = null

  /**
   * The in-flight retry daemon, so [stop] can cancel it; otherwise a stopped server could still
   * claim the port seconds later.
   */
  @Volatile private var bindRetryThread: Thread? = null

  /**
   * Backoff schedule (ms) for the all-ports-taken retry daemon: one of the other hosts usually
   * releases a port within seconds of being force-stopped. About 31 s in total.
   */
  private val bindRetryBackoffMs = longArrayOf(1_000, 2_000, 4_000, 8_000, 16_000)

  /**
   * Starts listening. Idempotent once bound. On a [BindException] (every port held by other hosts)
   * it does not throw: a background daemon retries on a backoff schedule (1, 2, 4, 8, 16 s), so a
   * launch-order race heals itself. Any other bind failure is rethrown for the caller to log.
   *
   * Returning normally does not mean "listening": read [isBound]. While [bindRetryPending] is true
   * the outcome is still open and is delivered to [bindRetryListener]. Compose's hot-reload mode is
   * armed in [tryBind], on success only.
   */
  @Synchronized
  public fun start() {
    if (serverSocket != null || bindRetryInFlight) return
    // Start the interpreter's `remember {}` recording, which feeds the snapshot a structural reload
    // restores into re-created groups.
    runCatching { dispatcher.interpreter.enableCacheRecording() }
    // Create the literal fast path's state before the first composition, so the session's first
    // literal read subscribes to a state that exists, and log which invalidation mechanism this
    // process uses.
    if (Interpreter.primeLiteralInvalidation()) {
      HotLog.i(TAG, "literal fast path: snapshot-observed invalidation ACTIVE (no whole-tree recompose)")
    } else {
      HotLog.w(
        TAG,
        "literal fast path: snapshot-observed invalidation UNAVAILABLE (androidx.compose.runtime not " +
          "loadable here) — literal patches will fall back to the whole-tree recompose",
      )
    }
    // The same for the class-bytes reload's code tokens ([CodeInvalidationSignal]).
    val codeTokensOn = Interpreter.primeCodeInvalidation(codeTokensEnabled())
    when {
      codeTokensOn -> HotLog.i(TAG, "reload: code-token invalidation ACTIVE")
      Interpreter.codeSnapshotInvalidationAvailable ->
        HotLog.i(TAG, "reload: code-token invalidation switched OFF; every class-bytes reload recomposes the whole tree")
      else -> HotLog.w(TAG, "reload: code-token invalidation UNAVAILABLE; every class-bytes reload recomposes the whole tree")
    }
    reloadDrainPollMs = if (fineDrainEnabled()) DRAIN_POLL_MS else COARSE_DRAIN_POLL_MS
    HotLog.i(TAG, "reload: settle drain polls every $reloadDrainPollMs ms")
    if (tryBind()) return
    // Every port in [basePort, basePort + portScanRange) was taken: schedule background retries
    // instead of degrading immediately (a launch-order race usually clears within seconds).
    bindRetryInFlight = true
    HotLog.w(
      TAG,
      "v2 server bind to ${bindTarget()} failed ($bindFailureReason); " +
        "retrying in background (${bindRetryBackoffMs.joinToString("/") { "${it}ms" }})",
    )
    Thread({
      // The outcome is carried out of the loop so [bindRetryListener] is notified with the instance
      // monitor released (see its KDoc).
      var reboundPort: Int? = null
      var settled = false
      for (delay in bindRetryBackoffMs) {
        try {
          Thread.sleep(delay)
        } catch (_: InterruptedException) {
          synchronized(this) { bindRetryInFlight = false }
          return@Thread // cancelled by stop(); a deliberate shutdown is not an outcome to report.
        }
        val bound = synchronized(this) {
          if (serverSocket != null || tryBind()) {
            bindRetryInFlight = false
            true
          } else {
            false
          }
        }
        if (bound) {
          reboundPort = boundPort
          settled = true
          break
        }
      }
      if (!settled) {
        synchronized(this) { bindRetryInFlight = false }
        HotLog.w(TAG, "v2 server bind to ${bindTarget()} still failing after retries; degrading to fixture-only mode")
      }
      runCatching { bindRetryListener?.invoke(reboundPort) }
    }, "HotSwanV2Server-bind-retry").apply { isDaemon = true }.also { bindRetryThread = it }.start()
  }

  /**
   * The bind target for diagnostics: the scan window (`127.0.0.1:8601..8620`) for a scanning
   * server, or the single port for the desktop exact bind ([portScanRange] = 1).
   */
  private fun bindTarget(): String = if (portScanRange <= 1) {
    "127.0.0.1:$basePort"
  } else {
    "127.0.0.1:$basePort..${basePort + portScanRange - 1}"
  }

  /** Why the bind failed, phrased for the configured window; see [bindTarget]. */
  private val bindFailureReason: String
    get() = if (portScanRange <= 1) "in use — another process already holds it" else "all in use — too many v2 hosts?"

  /**
   * Binds the first free port in `[basePort, basePort + portScanRange)`. On success publishes
   * [serverSocket] and [boundPort], arms Compose's hot-reload mode, starts the accept thread,
   * writes the port file and returns true; returns false when every port is in use. Any other
   * failure propagates. Must be called holding the instance monitor (both call sites do).
   */
  private fun tryBind(): Boolean {
    for (candidate in basePort until basePort + portScanRange) {
      // Close the socket on failure too: `ServerSocket.bind` allocates the file descriptor (and, on
      // Android, arms a CloseGuard) before attempting the bind, so dropping it leaks one fd per
      // busy port, and the finalizer later reports a StrictMode LeakedClosableViolation, which
      // kills apps with a fatal violation listener.
      val socket = ServerSocket()
      try {
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), candidate))
      } catch (e: Throwable) {
        runCatching { socket.close() }
        if (e is BindException) {
          continue // EADDRINUSE: another host holds this one; try the next.
        }
        throw e
      }
      serverSocket = socket
      boundPort = candidate
      // ── Compose's hot-reload mode is armed here, and only here ────────────────────────────────
      //
      // `setHotReloadEnabled` changes `Recomposer.processCompositionError`: with it on, a
      // composition exception is logged and latched as a recoverable live-edit error instead of
      // propagating. That is right while a reload server listens (the reload-health path reads the
      // error back and the next push fixes the code), but in a process without one a genuine crash
      // in user code would leave the app silently wedged. The flag is process-global, so arming
      // only on a successful bind keeps the invariant "armed iff this process owns a listening
      // reload server", which also makes [stop]'s early return correct. Both bind paths (first
      // attempt and retry) come through here. A failure is contained, since a Compose-less
      // classpath must not turn a bound server into a start failure.
      try {
        RecomposerInvalidator.setHotReloadEnabled(classLoader, true)
      } catch (e: Exception) {
        HotLog.w(TAG, "setHotReloadEnabled failed; reload may not survive recomposition errors", e)
      }
      acceptThread = Thread({ acceptLoop(socket) }, "HotSwanV2Server-accept").apply {
        isDaemon = true
        start()
      }
      val wrotePortFile = portFile.writePort(candidate)
      HotLog.i(
        TAG,
        "v2 server listening on 127.0.0.1:$candidate" +
          (if (wrotePortFile) " (port file written)" else " (no port file)"),
      )
      return true
    }
    return false
  }

  /**
   * Test hook: closes the ServerSocket (interrupting accept), takes Compose out of hot-reload mode,
   * and joins the accept thread for up to 1 s. Cancels a pending [bindRetryThread] first, even for
   * a server that never bound, so a stopped server cannot claim the port later and a test leaks no
   * retry daemon.
   *
   * The `serverSocket ?: return` guards teardown of state only a bind produces; running it for a
   * server that never bound would be wrong:
   *  1. `portFile.deletePort()` removes the port file unconditionally, so it would delete a file
   *     another process (or the previous run holding the port) wrote, leaving the pusher with no
   *     record.
   *  2. `setHotReloadEnabled(false)` clears a process-global flag, which would disarm a different,
   *     genuinely bound server in the same process. The flag is armed only in [tryBind], so a
   *     server that never bound has nothing to clear.
   */
  @Synchronized
  internal fun stop() {
    bindRetryThread?.interrupt()
    bindRetryThread = null
    bindRetryInFlight = false
    val socket = serverSocket ?: return
    try {
      RecomposerInvalidator.setHotReloadEnabled(classLoader, false)
    } catch (_: Exception) {
    }
    try {
      socket.close()
    } catch (_: Exception) {
    }
    serverSocket = null
    portFile.deletePort()
    acceptThread?.join(1_000)
    acceptThread = null
  }

  private fun acceptLoop(server: ServerSocket) {
    while (!server.isClosed) {
      val client = try {
        server.accept()
      } catch (_: SocketException) {
        return // ServerSocket.close() on shutdown.
      } catch (e: Exception) {
        HotLog.e(TAG, "accept() failed", e)
        continue
      }
      val seq = synchronized(this) { ++connectionSeq }
      // Per-connection daemon thread, so the accept loop stays free while an IDE is mid-write or a
      // half-open socket idles.
      Thread({
        try {
          client.soTimeout = CONNECTION_READ_TIMEOUT_MS
          // Disable Nagle: the reply is one small frame, and Nagle plus the IDE's delayed ACK can
          // stall it about 40 ms. The host sets `tcpNoDelay` on its end too. Best-effort.
          runCatching { client.tcpNoDelay = true }
          handleConnection(client)
        } catch (t: Throwable) {
          // Throwable, not Exception: this daemon thread runs inside the user's process, so
          // anything escaping it reaches the default uncaught handler and kills the app (an
          // `OutOfMemoryError` decoding a huge push, for example). A reload that cannot be applied
          // is a failed reload, never a reason to end the process. The socket is closed below, and
          // the throwing paths that matter have already sent a named reply (see
          // [readAndHandleReload]).
          HotLog.e(TAG, "connection #$seq handler crashed", t)
        } finally {
          try {
            client.close()
          } catch (_: Exception) {
          }
        }
      }, "HotSwanV2Server-conn-$seq").apply {
        isDaemon = true
        start()
      }
    }
  }

  private fun handleConnection(socket: Socket) {
    val input = DataInputStream(socket.getInputStream())
    val output = socket.getOutputStream()
    while (true) {
      val header = try {
        readFrameHeader(input)
      } catch (_: SocketTimeoutException) {
        HotLog.i(TAG, "connection idle past ${CONNECTION_READ_TIMEOUT_MS}ms; closing")
        return
      } catch (e: IllegalArgumentException) {
        // Frame size out of bounds (the stream is probably misaligned): tell the IDE before
        // closing.
        val msg = e.message ?: "frame validation failed"
        HotLog.w(TAG, "framing error: $msg")
        runCatching {
          output.write(Protocol.encodeInterpreterReloadResponse(Messages.InterpreterReloadResponse.Failed(msg)))
          output.flush()
        }
        return
      } ?: return
      val (frameType, payloadSize) = header
      // Admission before the first big allocation: a frame this process cannot hold is refused with
      // an actionable sentence. Our own allocation pressure is not survivable by catching it, since
      // it makes some other thread's allocation fail.
      frameAdmissionRefusal(frameType, payloadSize, heapHeadroomBytes)?.let { refusal ->
        HotLog.w(TAG, "refusing frame: $refusal")
        runCatching {
          output.write(
            Protocol.encodeInterpreterReloadResponse(Messages.InterpreterReloadResponse.Failed(refusal)),
          )
          output.flush()
        }
        return
      }
      // Every other frame's payload is small and read as bytes (which also keeps the stream aligned
      // for branches that ignore it). Only the reload frame can be tens of MB, and it streams.
      val payload =
        if (frameType == Protocol.FRAME_TYPE_INTERPRETER_RELOAD_REQUEST) {
          EMPTY_PAYLOAD
        } else {
          readPayload(input, payloadSize)
        }
      when (frameType) {
        Protocol.FRAME_TYPE_INTERPRETER_RELOAD_REQUEST -> {
          // Decoded straight off the socket ([Protocol.readInterpreterReloadRequest]): the frame is
          // never held as one `ByteArray` or `String`, and a class's Base64 never outlives its
          // decoded bytes.
          val response = readAndHandleReload(input, payloadSize)
          output.write(Protocol.encodeInterpreterReloadResponse(response))
          output.flush()
        }
        Protocol.FRAME_TYPE_LITERAL_PATCH -> {
          val response = handleLiteralPatch(payload)
          output.write(Protocol.encodeLiteralPatchResponse(response))
          output.flush()
        }
        Protocol.FRAME_TYPE_INSPECTOR_REQUEST -> {
          // Live composition inspector snapshot (`0x0D` request, no payload; `0x0E` response
          // matching `Messages.InspectorData`). InspectorService posts the read-only walk to the
          // main thread, so this socket thread blocks up to about 8 s; on internal failure it
          // returns a valid empty envelope.
          val snapshotJson = try {
            inspectorSnapshot?.invoke(classLoader)
              ?: """{"compositionCount":0,"totalGroups":0,"nodes":[],"timestamp":${System.currentTimeMillis()}}"""
          } catch (e: Exception) {
            HotLog.e(TAG, "Inspector snapshot failed", e)
            """{"compositionCount":0,"totalGroups":0,"nodes":[],"timestamp":${System.currentTimeMillis()}}"""
          }
          val payloadBytes = snapshotJson.toByteArray(Charsets.UTF_8)
          val frame = ByteArray(5 + payloadBytes.size).apply {
            this[0] = Protocol.FRAME_TYPE_INSPECTOR_DATA
            this[1] = (payloadBytes.size ushr 24).toByte()
            this[2] = (payloadBytes.size ushr 16).toByte()
            this[3] = (payloadBytes.size ushr 8).toByte()
            this[4] = payloadBytes.size.toByte()
            System.arraycopy(payloadBytes, 0, this, 5, payloadBytes.size)
          }
          output.write(frame)
          output.flush()
        }
        Protocol.FRAME_TYPE_STATS_REQUEST -> {
          // Dispatch and latency telemetry, replied in a STATS_RESPONSE (0x14) frame:
          //   {"dispatch": {"total":…,"tracked":…,"topN":[…]},
          //    "latency":  {"stages":{"detect":{…},"compile":{…},…}}}
          // The IDE's stats parser accepts both this wrapped form and the older flat DispatchStats
          // form.
          val dispatchJson = DispatchStats.snapshot()
          val latencyJson = LatencyStats.snapshotJson()
          val combined = "{\"dispatch\":$dispatchJson,\"latency\":$latencyJson}"
          val payloadJson = combined.toByteArray(Charsets.UTF_8)
          output.write(Protocol.encodeStatsResponseRaw(payloadJson))
          output.flush()
        }
        Protocol.FRAME_TYPE_RELOAD_HEALTH_REQUEST -> {
          // Reload health: the live-edit recompose errors Compose caught silently during the last
          // reload's settle (applied but stale). A separate pull because the failing recompose runs
          // after the reload's `Ok` is already on the wire. Never throws.
          val errs = RecomposerInvalidator.getCaughtLiveEditErrors(classLoader)
          val first = errs.firstOrNull()
          val firstClassJson = if (first == null) "null" else "\"${first.exceptionClass}\""
          val recoverable = first?.recoverable ?: false
          // Whether any caught error is reload-attributable (a signature change hot reload cannot
          // apply); the runtime already latches a RestartRequired for it, and the IDE can annotate
          // the outcome.
          val reloadAttributable = errs.any { it.reloadAttributable }
          val payloadJson =
            (
              "{\"caughtCount\":${errs.size},\"firstClass\":$firstClassJson," +
                "\"recoverable\":$recoverable,\"reloadAttributable\":$reloadAttributable}"
              )
              .toByteArray(Charsets.UTF_8)
          output.write(Protocol.encodeReloadHealthResponseRaw(payloadJson))
          output.flush()
        }
        Protocol.FRAME_TYPE_SEMANTICS_REQUEST -> {
          // App driving, dump half. The walk is main-thread-confined (Android view hierarchy and
          // Compose SemanticsOwner), so it is posted and awaited; a wedged UI thread degrades to a
          // named reason instead of hanging the socket. The payload is ignored, matching the iOS
          // implementation.
          val payloadJson = onMainThread(
            what = "semantics dump",
            compute = { ComposeSemanticsReader.collectTreeJson(classLoader) },
            onFailure = { ComposeSemanticsReader.unavailableTreeJson(it) },
          )
          output.write(Protocol.encodeSemanticsDataRaw(payloadJson.toByteArray(Charsets.UTF_8)))
          output.flush()
        }
        Protocol.FRAME_TYPE_INPUT_ACTION_REQUEST -> {
          // App driving, act half (the sibling of `0x17`). A malformed body answers `success:false`
          // with a reason instead of dropping the connection.
          val request = Protocol.decodeInputActionPayload(payload)
          val payloadJson = if (request == null) {
            ComposeSemanticsReader.actionJson(
              false,
              "malformed InputActionRequest payload (expected {\"nodeId\":N,\"action\":\"…\",\"args\":{…}})",
            )
          } else {
            onMainThread(
              what = "input action '${request.action}'",
              compute = {
                ComposeSemanticsReader.performActionJson(classLoader, request.nodeId, request.action, request.args)
              },
              onFailure = { ComposeSemanticsReader.actionJson(false, it) },
            )
          }
          output.write(Protocol.encodeInputActionResponseRaw(payloadJson.toByteArray(Charsets.UTF_8)))
        }
        Protocol.FRAME_TYPE_RELOAD_CONFIRM_REQUEST -> {
          // The post-recompose confirmation. The reload's `Ok` is written before the recompose is
          // posted (running it inline would block this socket past the pusher's read timeout), so
          // the pusher asks on a second connection what the settle found. Blocking here is safe:
          // this is a per-connection thread and [awaitSettle] takes no monitor, so a concurrent
          // reload proceeds untouched.
          val ask = Protocol.decodeReloadConfirmRequestFromPayload(payload)
          val confirm = buildReloadConfirm(awaitSettle(ask.generation, ask.waitMs))
          HotLog.i(
            TAG,
            "confirm: asked about gen=${ask.generation} (wait<=${ask.waitMs}ms) → settled=${confirm.settled} " +
              "idle=${confirm.recomposerIdle} settleMs=${confirm.settleMs} caught=${confirm.caughtCount}" +
              (if (confirm.firstErrorClass.isNotEmpty()) " first=${confirm.firstErrorClass}" else ""),
          )
          output.write(Protocol.encodeReloadConfirmResponse(confirm))
          output.flush()
        }
        Protocol.FRAME_TYPE_HELD_CLASS_QUERY -> {
          // The pusher asks which classes this process already holds before sending them. Without
          // it a session's first push carries the whole module (the host's delivered-set filters
          // need a record only a successful push writes), and an app whose heap cannot take that
          // push could never get past it. Costs one map lookup per class, plus one baseline read
          // and digest per class per process.
          //
          // Its own frame type rather than a heartbeat field: an older runtime answers an unknown
          // type with `Failed`, which the pusher reads as "cannot prove" and skips nothing, while a
          // large map on the heartbeat would burden every identity probe.
          val ask = Protocol.decodeHeldClassQueryFromPayload(payload)
          val held = heldClassNames(ask.digests) { dispatcher.classTable.heldOrInstalledDigest(it) }
          HotLog.i(
            TAG,
            "held-class query: asked about ${ask.digests.size} class(es) → already hold ${held.size}",
          )
          output.write(
            Protocol.encodeHeldClassReply(
              Messages.HeldClassReply(sessionId = sessionId, held = held),
            ),
          )
          output.flush()
        }
        Protocol.FRAME_TYPE_HEARTBEAT -> {
          // The pusher's pre-push identity probe: [sessionId] (which process, so it knows whether
          // its already-delivered record still applies), [appIdentity] (which app, so it refuses a
          // mismatched applicationId) and the HotSwan version (so a different version refuses
          // before sending). On the heartbeat rather than a new frame because an older runtime
          // still answers a heartbeat, just without the fields, which the pusher treats as "cannot
          // prove".
          output.write(
            Protocol.encodeHeartbeat(
              Messages.Heartbeat(
                sessionId = sessionId,
                packageName = appIdentity,
                hotswanVersion = Version.LIBRARY_VERSION,
              ),
            ),
          )
          output.flush()
        }
        Protocol.FRAME_TYPE_SHUTDOWN -> {
          HotLog.i(TAG, "shutdown frame received; closing connection")
          return
        }
        else -> {
          // The stream is still aligned (type, size and payload were consumed), but an unknown
          // frame suggests a protocol mismatch, so close the connection and let the IDE surface it.
          HotLog.w(TAG, "unknown frame type 0x${frameType.toUByte().toString(16)} — closing connection")
          runCatching {
            output.write(
              Protocol.encodeInterpreterReloadResponse(
                Messages.InterpreterReloadResponse.Failed(
                  "unknown frame type 0x${frameType.toUByte().toString(16)} — protocol version mismatch?",
                ),
              ),
            )
            output.flush()
          }
          return
        }
      }
    }
  }

  /**
   * Runs [compute] on the Compose main thread and returns its result, or `onFailure(reason)` with a
   * named reason when the hop cannot deliver one. Used by the app-driving frames (`0x17`/`0x19`),
   * whose reads are main-thread-confined. Bounded by [MAIN_HOP_TIMEOUT_MS], which expires before
   * the IDE's 5 s read timeout, so a blocked UI thread yields a readable reason, never a hung
   * socket or a silent empty result.
   */
  private fun onMainThread(
    what: String,
    compute: () -> String,
    onFailure: (reason: String) -> String,
  ): String {
    val latch = java.util.concurrent.CountDownLatch(1)
    val holder = java.util.concurrent.atomic.AtomicReference<String?>(null)
    val thrown = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
    try {
      mainThread.post {
        try {
          holder.set(compute())
        } catch (t: Throwable) {
          thrown.set(t)
        } finally {
          latch.countDown()
        }
      }
    } catch (t: Throwable) {
      return onFailure("could not reach the main thread for the $what: ${t.javaClass.simpleName}")
    }
    val delivered = try {
      latch.await(MAIN_HOP_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
      false
    }
    if (!delivered) {
      HotLog.w(TAG, "$what timed out waiting for the main thread")
      return onFailure(
        "the $what timed out after ${MAIN_HOP_TIMEOUT_MS}ms waiting for the main thread " +
          "(is the UI thread blocked?)",
      )
    }
    thrown.get()?.let { t ->
      HotLog.e(TAG, "$what failed on the main thread", t)
      return onFailure("the $what failed on the main thread: ${t.javaClass.simpleName}: ${t.message ?: ""}")
    }
    return holder.get() ?: onFailure("the $what produced no result")
  }

  /** `describeThrowable(OutOfMemoryError("…"))` → `"OutOfMemoryError: …"`. */
  private fun describeThrowable(t: Throwable): String =
    t.javaClass.simpleName + (t.message?.let { ": $it" } ?: "")

  /**
   * Reads one frame header and returns `(type, payloadSize)`, or `null` on EOF. The payload is left
   * on the wire: the caller decides whether to read it as bytes ([readPayload]) or stream it
   * ([readAndHandleReload]).
   *
   * @throws IllegalArgumentException on an out-of-range payload size (the caller replies `Failed`).
   */
  private fun readFrameHeader(input: DataInputStream): Pair<Byte, Int>? {
    val type = try {
      input.readByte()
    } catch (_: EOFException) {
      return null
    }
    val payloadSize = input.readInt()
    require(payloadSize in 0..MAX_PAYLOAD_BYTES) {
      "frame payload size $payloadSize for frame type 0x${type.toUByte().toString(16)} " +
        "out of range [0, $MAX_PAYLOAD_BYTES]"
    }
    return type to payloadSize
  }

  /** Materialise a frame body that has already been admitted. */
  private fun readPayload(input: DataInputStream, payloadSize: Int): ByteArray =
    if (payloadSize == 0) EMPTY_PAYLOAD else ByteArray(payloadSize).also { input.readFully(it) }

  /**
   * Reads the `0x11` body straight off the socket and runs the reload, turning either failure into
   * a reply instead of a dead app:
   *  - a decode failure changed nothing, so `Failed` is the whole truth and the next push may
   *    retry;
   *  - a [handleReload] failure may have left the ClassTable partly swapped, so it latches
   *    [RESTART_REQUIRED_SENTINEL] and replies `RestartRequired` (as the buildId-mismatch guard
   *    does); a plain `Failed` would invite a retry against half-applied state.
   * Catches Throwable, not Exception: an `OutOfMemoryError` in HotSwan's own thread must never kill
   * the app.
   */
  private fun readAndHandleReload(input: DataInputStream, payloadSize: Int): Messages.InterpreterReloadResponse {
    val request = try {
      Protocol.readInterpreterReloadRequest(input, payloadSize)
    } catch (t: Throwable) {
      HotLog.e(TAG, "InterpreterReloadRequest decode failed", t)
      return Messages.InterpreterReloadResponse.Failed(
        "InterpreterReloadRequest decode failed (${describeThrowable(t)}); nothing was changed",
      )
    }
    // Every current pusher states its HotSwan version, so this refuses pushers too old to ask the
    // app first (a plugin downgraded while a newer build is installed). Newer pushers refuse
    // earlier.
    if (versionGuardEnabled()) {
      hotswanVersionMismatch(request.compilerPluginVersion, Version.LIBRARY_VERSION)?.let {
        HotLog.w(TAG, it)
        return Messages.InterpreterReloadResponse.Failed(it)
      }
    }
    return try {
      handleReload(request)
    } catch (t: Throwable) {
      HotLog.e(TAG, "reload failed after the request was accepted", t)
      // Under the monitor, like every other write of the latch; `handleReload` has already unwound,
      // so nothing is held.
      synchronized(this) { lastBuildId = RESTART_REQUIRED_SENTINEL }
      Messages.InterpreterReloadResponse.RestartRequired(
        "the reload threw after it had begun applying classes (${describeThrowable(t)}); " +
          "the class table may be half-swapped, so this process is latched until it is reinstalled" +
          // For the one throwable whose remedy is known, say it. A reinstall alone puts the user
          // straight back here: the push that did not fit will not fit next time either.
          if (t is OutOfMemoryError) " — $OUT_OF_HEAP_REMEDY" else "",
      )
    }
  }

  /**
   * Entry point for callers that already hold a fully materialised
   * [Messages.InterpreterReloadRequest] (tests and other non-socket callers). Decodes the Base64 up
   * front, a cost the socket path avoids.
   */
  internal fun handleReload(request: Messages.InterpreterReloadRequest): Messages.InterpreterReloadResponse {
    val decoded = try {
      Protocol.decodeClassBytes(request)
    } catch (e: IllegalArgumentException) {
      return Messages.InterpreterReloadResponse.Failed("Base64 decode failed: ${e.message}")
    }
    return handleReload(decoded)
  }

  @Synchronized
  internal fun handleReload(request: Protocol.DecodedInterpreterReloadRequest): Messages.InterpreterReloadResponse {
    // One request, one analysis: the previews below and the swap share each pushed class's parse and
    // admission (see `ClassTable.beginReloadAnalysis`).
    dispatcher.classTable.beginReloadAnalysis()
    try {
      return reloadWithinAnalysis(request)
    } finally {
      dispatcher.classTable.endReloadAnalysis()?.let { HotLog.i(TAG, it) }
    }
  }

  private fun reloadWithinAnalysis(request: Protocol.DecodedInterpreterReloadRequest): Messages.InterpreterReloadResponse {
    if (request.buildId.isBlank()) {
      return Messages.InterpreterReloadResponse.Failed("buildId is blank")
    }
    // Reactive crash backstop: an earlier reload-attributed resolve failure (a member added by a
    // reload that the interpreter could not resolve, caught at the dispatch boundary) latched a
    // restart reason. Report it through RestartRequired (whose relaunch the IDE already handles)
    // and latch the same sentinel the buildId-mismatch path uses, so a retrying IDE cannot degrade
    // coherence.
    ReloadCrashBackstop.consumeLatchedRestartReason()?.let { reason ->
      lastBuildId = RESTART_REQUIRED_SENTINEL
      HotLog.w(TAG, "reactive crash backstop: latched RESTART_REQUIRED — $reason")
      return Messages.InterpreterReloadResponse.RestartRequired(reason)
    }
    val previous = lastBuildId
    if (previous == RESTART_REQUIRED_SENTINEL) {
      return Messages.InterpreterReloadResponse.RestartRequired(
        "Server is latched after a prior buildId mismatch; APK reinstall required.",
      )
    }
    if (previous != null && previous != request.buildId) {
      // Cache-coherence guard: drop everything, latch the sentinel, and make the IDE reinstall.
      val classNames = dispatcher.classTable.listInternalNames()
      classNames.forEach { dispatcher.classTable.unregister(it) }
      // The delivered set is gone, so advance the epoch ([imageId]). Unobservable while this branch
      // also latches the sentinel, but it keeps the token's contract true for any future wipe path.
      imageEpoch += 1
      lastBuildId = RESTART_REQUIRED_SENTINEL
      HotLog.w(
        TAG,
        "buildId mismatch (was=$previous, got=${request.buildId}); cleared ${classNames.size} classes; " +
          "latched RESTART_REQUIRED until process restart",
      )
      return Messages.InterpreterReloadResponse.RestartRequired(
        "buildId mismatch: was '$previous', got '${request.buildId}'",
      )
    }
    // Validate request shape before mutating any state.
    val overlap = request.interpClasses.keys intersect request.removedClasses
    if (overlap.isNotEmpty()) {
      return Messages.InterpreterReloadResponse.Failed(
        "interpClasses ∩ removedClasses must be empty; overlap = $overlap",
      )
    }
    // Already bytes: the socket path decoded each class as it was read off the wire
    // ([Protocol.readInterpreterReloadRequest]), so no second copy of the push is built here.
    val decodedClasses = request.interpClasses
    for ((requestKey, bytes) in decodedClasses) {
      // The name check only needs the internal name, read from the constant pool via
      // `ClassReader(bytes).className` without building a ClassNode; the one full parse happens in
      // `swapAndCollectComposableKeyDelta`. Malformed bytes reply "ASM parse failed".
      val classNodeName = runCatching { ClassReader(bytes).className }.getOrNull()
        ?: return Messages.InterpreterReloadResponse.Failed("ASM parse failed for key=$requestKey")
      if (classNodeName != requestKey) {
        return Messages.InterpreterReloadResponse.Failed(
          "internalName mismatch: request key=$requestKey, classfile name=$classNodeName",
        )
      }
    }
    // Resource pre-flight: AAPT R ids are baked in at build time and tied to the installed
    // `resources.arsc`, so a pushed class referencing an `R$*` field the installed DEX lacks cannot
    // apply (it would throw NoSuchFieldError mid-composition and surface as a meaningless crash).
    // Per class, not per batch: R-clean classes register normally, R-referencing ones are not
    // registered and are named in `Ok.skippedRClasses`, with every missing field listed so one
    // reinstall fixes them all. See RFieldRefScanner and RGuardPartition.
    val rGuard = RGuardPartition.partition(decodedClasses) { owner, name ->
      artHasField(owner, name)
    }
    // A decline must be atomic, so the whole batch's admission is decided before anything is
    // mutated. When ClassTable declines a method and keeps its old body, the lambda classes
    // compiled out of that body must not install either, or the retained parent would get children
    // from a different compilation. Only here are the batch and the baseline both in scope with
    // nothing written yet.
    val declineClosure = DeclinedClosurePartition.partition(rGuard.cleanClasses) { owner, bytes ->
      dispatcher.classTable.previewDeclinedMethods(owner, bytes).keys
    }
    // The classes we will actually register this reload: the R-clean subset, minus anything a
    // declined method owns (request order preserved for deterministic logging / tests).
    var classesToRegister = declineClosure.cleanClasses
    val withheldLambdaClasses = declineClosure.withheldClasses
    // The lambda revert follows the parent: only where the declined method keeps the installed
    // build's body do its lambdas go back to the installed build; a method keeping a body this
    // session applied already has matching lambdas. See
    // `ClassTable.previewMethodsRetainingBaseline`.
    val revertToInstalledBuild = DeclinedClosurePartition.partition(rGuard.cleanClasses) { owner, bytes ->
      dispatcher.classTable.previewMethodsRetainingBaseline(owner, bytes)
    }.withheldClasses.toSet()
    // ── A re-shaping edit is rebuilt, never withheld ──────────────────────────────────────────
    //
    // A body that wraps or unwraps children the running composition already built, or that now
    // hands a callee a different `$changed` mask (`ClassTable.shiftsCalleeSlotCursor`), cannot be
    // patched into the existing slot table without mis-indexing. Holding the edit back is no answer
    // either (a stale screen looks like broken hot reload). So the classes all install and this
    // reload replaces the affected groups or, when no key is available, uses Compose's structural
    // path (`saveStateAndDisposeForHotReload` -> swap -> `loadStateAndComposeForHotReload`, as Live
    // Edit does), so the new nesting is built rather than patched. `rememberSaveable` state and
    // anything outside the composition (ViewModels, navigation) survive.
    val restructuredByOwner: Map<String, String> = classesToRegister.mapNotNull { (owner, bytes) ->
      dispatcher.classTable.previewRestructuredSourceFile(owner, bytes)?.let { owner to it }
    }.toMap()
    val restructuredFiles: Set<String> = restructuredByOwner.values.toSet()
    // What the messages name (see [shownSourceFile]); holding back below still keys on each class's own file.
    val shownRestructuredFiles: Set<String> = restructuredByOwner.map { (owner, file) ->
      shownSourceFile(owner, file) { outer -> classesToRegister[outer]?.let(::sourceFileOfClassBytes) }
    }.toSet()
    // The keys scope the replacement to the groups that re-nested. One re-shaped class that names
    // no group ([keylessReshaped]) sends the whole reload to the full rebuild, because replacing
    // only the other classes' keys would patch its bodies into slots laid out for their old shape.
    val keysByOwner: List<Pair<String, Set<Int>>> = if (restructuredFiles.isEmpty()) {
      emptyList()
    } else {
      classesToRegister.map { (owner, bytes) -> owner to dispatcher.classTable.previewRestructuredGroupKeys(owner, bytes) }
    }
    val keylessReshaped: List<String> = keylessReshapedOwners(keysByOwner, restructuredByOwner.keys)
    var restructuredKeys: Set<Int> = if (keylessReshaped.isNotEmpty()) {
      emptySet()
    } else {
      keysByOwner.flatMapTo(LinkedHashSet()) { it.second }
    }
    // Whether every re-shaped body names, on every running version, a group of its own (its restart group, or the
    // replace groups that hold its whole re-shape): the groups a slot snapshot can show to be absent (see
    // [nothingLiveReplaced]). Read before the swap, as the keys are.
    val restructureProof: ClassTable.RestructureProof? = if (restructuredKeys.isEmpty()) {
      null
    } else {
      val proofs = classesToRegister.map { (owner, bytes) -> dispatcher.classTable.previewRestructureProof(owner, bytes) }
      ClassTable.RestructureProof(proofs.flatMapTo(LinkedHashSet()) { it.keys }, proofs.all { it.provable })
    }
    //
    // Whether they may install is the Compose runtime's answer, asked before anything is written:
    // without a scoped group replace or the whole-composition pair, a re-nesting body could only be
    // patched in, which crashes, so the file is held back and the reply says so.
    val canRebuild = restructuredFiles.isEmpty() ||
      (restructuredKeys.isNotEmpty() && RecomposerInvalidator.supportsGroupReplace(classLoader)) ||
      RecomposerInvalidator.supportsStructuralHotReload(classLoader)
    var needsStructuralRebuild = restructuredFiles.isNotEmpty() && canRebuild
    // The classes held back below, named in the reply's `refusedClasses` like the withheld ones.
    var heldBackClasses: Set<String> = emptySet()
    if (needsStructuralRebuild) {
      HotLog.w(
        TAG,
        "reload: ${restructuredFiles.size} source file(s) re-shape groups or slots this composition " +
          "already built (${shownRestructuredFiles.sorted().joinToString()}) — installing them and REPLACING the " +
          "affected groups so the new nesting is built, not patched. " +
          if (restructuredKeys.isNotEmpty()) {
            "${restructuredKeys.size} group key(s) to replace; see the next line for what ran."
          } else {
            "No group key is exposed by ${keylessReshaped.joinToString { it.substringAfterLast('/') }}, so the " +
              "whole composition is rebuilt instead."
          },
      )
    } else if (restructuredFiles.isNotEmpty()) {
      val held = classesToRegister.filter { (_, bytes) ->
        runCatching {
          org.objectweb.asm.tree.ClassNode().also {
            org.objectweb.asm.ClassReader(bytes).accept(it, org.objectweb.asm.ClassReader.SKIP_CODE)
          }.sourceFile
        }.getOrNull() in restructuredFiles
      }
      heldBackClasses = held.keys.toSet()
      classesToRegister = classesToRegister.filterKeys { it !in held.keys }
      HotLog.w(
        TAG,
        "reload: this Compose Runtime exposes no structural hot-reload pair, so the ${held.size} " +
          "class(es) of ${shownRestructuredFiles.sorted().joinToString()} are held back rather than " +
          "patched into a tree laid out for the old shape. Every other file in this push applied.",
      )
    }
    if (withheldLambdaClasses.isNotEmpty()) {
      HotLog.w(
        TAG,
        "reload: withholding ${withheldLambdaClasses.size} class(es) nested inside a method this " +
          "push declined — installing them over the retained installed-build body would hand it " +
          "children from a different compilation. Withheld: " +
          "${withheldLambdaClasses.take(5).joinToString()}" +
          (if (withheldLambdaClasses.size > 5) " (+${withheldLambdaClasses.size - 5} more)" else ""),
      )
    }
    val rSkippedClasses = rGuard.skippedClasses
    // Message for `Ok.message`, only when something was skipped: the IDE's signal that those
    // classes need an APK reinstall. Empty on a clean reload.
    val rSkipMessage = rGuard.message
    if (rSkippedClasses.isNotEmpty()) {
      val preview = rGuard.missingFields.take(5).joinToString()
      val tail = if (rGuard.missingFields.size > 5) " (+${rGuard.missingFields.size - 5} more)" else ""
      HotLog.w(
        TAG,
        "reload partial: skipping ${rSkippedClasses.size} class(es) that reference " +
          "${rGuard.missingFields.size} R\$* field(s) missing from the install-time DEX " +
          "(reinstall the APK to pick them up); registering the R-clean remainder " +
          "(${classesToRegister.size} class(es)). Skipped: " +
          "${rSkippedClasses.take(5).joinToString()}${if (rSkippedClasses.size > 5) " (+${rSkippedClasses.size - 5} more)" else ""}. " +
          "Missing fields: $preview$tail",
      )
    }
    // All validation passed: apply atomically (we hold the @Synchronized monitor).
    return try {
      var reloadedCount = 0
      var appliedCount = 0
      // `@FunctionKeyMeta` keys of the composables whose structure changed in this batch (or that
      // are new): their groups are re-created. Everything else re-runs with state kept.
      val detectedChangedKeys = LinkedHashSet<Int>()
      val detectedBodyChangedKeys = LinkedHashSet<Int>()
      val changedCacheOrdinals = LinkedHashMap<Any, MutableSet<Int>>()
      // Classes whose `<clinit>()V` changed: a top-level or companion static may differ, and such
      // an edit leaves every composable body identical, so the consumer below forces a whole-tree
      // restart-scope recompose.
      val staticInitChangedClasses = LinkedHashSet<String>()
      // Classes where a keyless method (a `lambda$N$M` helper, an inner lambda's `invoke`) changed.
      // No key to target, but the change is real (a colour literal often lives in such a helper),
      // so they force the same whole-tree recompose as a `<clinit>` change.
      val keylessBodyChangedClasses = LinkedHashSet<String>()
      // Lambda classes this push edited: the input to the edited-effect restart below. See
      // `ClassTable.ComposableKeyDelta.changedLambdaClasses`.
      val changedLambdaClasses = LinkedHashSet<String>()
      // Methods the table refused, collected so the reply can name them; an invisible refusal is a
      // silent stale. See `ClassTable.ComposableKeyDelta.declinedMethods`.
      val declinedMethods = LinkedHashMap<String, ClassTable.DeclineRemedy>()
      // Methods the table repaired before installing (see `ClassTable.alignSlotWalkToBaseline`). A
      // full success, so not on `message` (which the IDE shows as partial) but in their own reply
      // field, `Messages.InterpreterReloadResponse.Ok.reconciledMethods`.
      val reconciledMethods = LinkedHashSet<String>()
      // Groups the swap says must be replaced rather than patched. Normally already in
      // `restructuredKeys` from the preview (same inputs); collected again so a class the preview
      // could not speak for (no `SourceFile`, an unparseable pre-pass) still gets its groups
      // replaced. Can only turn a patch into a rebuild, the safe direction.
      val swapGroupReplaceKeys = LinkedHashSet<Int>()
      // The classes behind `appliedCount`'s shortfall: refused because ART already resolves them.
      // See `Messages.Ok.refusedClasses`.
      val refusedClasses = LinkedHashSet<String>()
      // Every method whose code this push changed: the code tokens to bump ([CodeInvalidationSignal]).
      val changedCode = LinkedHashSet<CodeKey>()
      val firstInterpretedClasses = LinkedHashSet<String>()
      var revertedToInstalled = false
      // What the tokens cannot carry; see [codeTokenIneligibility].
      var nonComposableChanged = false
      var removedMethods = false
      var superTypesChanged = false
      // A decline rolls the method back to the installed build's body, undoing any earlier reload
      // of it, so a lambda class an earlier reload applied would be newer than the parent
      // constructing it. Putting the withheld classes back to the installed build closes that;
      // usually a no-op, and it never mints an identity the table did not hold.
      for (withheld in withheldLambdaClasses) {
        // ...only where the parent went back to the installed build; see `revertToInstalledBuild`.
        if (withheld !in revertToInstalledBuild) continue
        if (dispatcher.classTable.revertToBaseline(withheld)) {
          revertedToInstalled = true
          HotLog.i(TAG, "reload withhold $withheld — reverted to the installed build's body")
        }
      }
      for ((internalName, bytes) in classesToRegister) {
        // Swaps the class (keeping static fields and `clinitGuard`) and diffs each composable:
        // structural changes re-create groups, body-only changes re-run scopes, and changed
        // `remember {}` initializers are reported for re-initialization.
        val delta = dispatcher.classTable.swapAndCollectComposableKeyDelta(bytes)
        detectedChangedKeys += delta.structuralKeys
        detectedBodyChangedKeys += delta.bodyChangedKeys
        delta.changedCacheOrdinals.forEach { (k, ords) -> changedCacheOrdinals.getOrPut(k) { LinkedHashSet() }.addAll(ords) }
        staticInitChangedClasses += delta.staticInitChangedClasses
        keylessBodyChangedClasses += delta.keylessBodyChangedClasses
        changedLambdaClasses += delta.changedLambdaClasses
        delta.declinedMethods.forEach { declinedMethods.putIfAbsent(it.method, it.remedy) }
        reconciledMethods += delta.reconciledMethods
        swapGroupReplaceKeys += delta.groupReplaceKeys
        delta.codeChangedMethods.forEach { changedCode += CodeKey.of(internalName, it) }
        if (delta.firstInterpreted) firstInterpretedClasses += internalName
        if ((delta.codeChangedMethods + delta.codeAddedMethods).any { !Interpreter.takesComposer(CodeKey.of(internalName, it).desc) }) {
          nonComposableChanged = true
        }
        if (delta.codeRemovedMethods.isNotEmpty()) removedMethods = true
        if (delta.superTypesChanged) superTypesChanged = true
        // `reloadedCount` counts only classes that took effect, so the number the IDE prints is
        // honest; `appliedCount` carries the same value.
        if (delta.installed) {
          reloadedCount += 1
          appliedCount += 1
        } else if (!delta.heldAlready) {
          // ...and name it: the pusher's delivered-class ledger is keyed by name, so without this
          // the refused class's fingerprint would be promoted as delivered and the edit never
          // re-sent.
          refusedClasses += internalName
        }
        HotLog.i(TAG, "reload register $internalName (${bytes.size} bytes)")
      }
      for (removed in request.removedClasses) {
        dispatcher.classTable.unregister(removed)
        HotLog.i(TAG, "reload unregister $removed")
      }
      // The swapped classes carry their literals as freshly baked constants, so every overlay entry
      // they re-bake is superseded; drop those now (after the swap, before the recompose) so a
      // fast-path literal patch cannot shadow the recompiled value. Per key, not a map clear,
      // because `res:*` overlays must survive a class push. See
      // [Interpreter.invalidateLiteralOverlayFor].
      val droppedOverlayKeys = Interpreter.invalidateLiteralOverlayFor(classesToRegister.values)
      if (droppedOverlayKeys.isNotEmpty()) {
        HotLog.i(TAG, "reload dropped ${droppedOverlayKeys.size} stale literal overlay entr(ies) re-baked by this push")
      }
      // Invalidation: a re-shaping push replaces the re-nested groups (or rebuilds the composition
      // when no key is available); a push whose whole effect is changed composable bodies bumps
      // their code tokens; anything else re-runs the changed scopes by key and then forces the
      // whole tree (`invalidateAllPreservingState`), which re-executes scope bodies without
      // touching slot contents.
      if (swapGroupReplaceKeys.isNotEmpty() && keylessReshaped.isEmpty() && !restructuredKeys.containsAll(swapGroupReplaceKeys)) {
        HotLog.w(
          TAG,
          "reload: the swap found ${swapGroupReplaceKeys.size} group key(s) needing replacement that " +
            "the pre-mutation preview did not name — replacing them anyway rather than patching a " +
            "body into a slot layout it did not write.",
        )
      }
      if (swapGroupReplaceKeys.isNotEmpty()) {
        // A keyless re-shape already sends this reload to the whole rebuild, which replaces these groups too.
        if (keylessReshaped.isEmpty()) restructuredKeys = restructuredKeys + swapGroupReplaceKeys
        needsStructuralRebuild = needsStructuralRebuild ||
          RecomposerInvalidator.supportsGroupReplace(classLoader) ||
          RecomposerInvalidator.supportsStructuralHotReload(classLoader)
      }
      lastBuildId = request.buildId
      // The recompose must run on the main thread (slot tables and composers are
      // main-thread-confined). It is posted and `Ok` is replied immediately: the swap is all the
      // reply confirms, and running a slow interpreted recompose inline would block the socket past
      // the IDE's read timeout. The settle reports the outcome.
      val keysToReCreate = (request.changedGroupKeys + detectedChangedKeys).distinct()
      // Body-only edits get no `invalidateGroupsWithKey`: it rewrites the group key, so the group
      // is re-created and every `remember`, scroll and animation state in its children resets. The
      // scope re-run below re-executes the edited body without touching slots, and a changed
      // `remember {}` initializer is re-initialized by the interpreter
      // (`StackInterpreter.hotReloadCacheReinit`).
      val bodyOnlyKeys = detectedBodyChangedKeys.filter { it !in keysToReCreate }.distinct()
      val classesN = reloadedCount
      dispatcher.interpreter.resetPerfCounters()
      // Arm re-initialization of exactly the `remember {}` slots whose initializer changed, for
      // this reload's recompose window only; cleared by the settle.
      dispatcher.interpreter.hotReloadCacheReinit =
        if (changedCacheOrdinals.isEmpty()) null else changedCacheOrdinals.mapValues { it.value.toIntArray() }
      // Same window, same disarm: during this reload's forced recompose no argument in a recompiled
      // body can keep the compiler's `ParamState.Static` promise, so a `remember(...)` keyed on one
      // must see the new value. See [StackInterpreter.composeStaticArgsAreVoid]. Closed by this
      // reload's settle.
      openStaticArgVoidWindow()
      // When groups are re-created, arm writing the recorded `remember {}` values back into them
      // (except the changed ordinals, which re-run their factory). `null` for most reloads; the
      // interpreter applies it only to groups that are actually inserting.
      dispatcher.interpreter.hotReloadCacheRestore =
        if (keysToReCreate.isEmpty()) null else dispatcher.interpreter.snapshotRecordedCacheValues()
      // When a body changed shape, skip that write-back for this recompose: the snapshot cannot
      // detect an ordinal whose meaning shifted, and restoring would put a wrong-typed value in a
      // re-shaped slot. Affected composables' `remember {}` state resets instead; recording
      // continues. See [StackInterpreter.hotReloadSkipCacheRestore].
      dispatcher.interpreter.hotReloadSkipCacheRestore = detectedBodyChangedKeys.isNotEmpty()
      val thisReloadGen = ++reloadGeneration
      val triggerT0 = System.nanoTime()
      val changedCacheSnapshot: Map<Any, Set<Int>> = changedCacheOrdinals.mapValues { it.value.toSet() }
      // Bridge the pre-reload SlotTable snapshot from the invalidation post to the delayed report post.
      val slotSnapshotHolder = java.util.concurrent.atomic.AtomicReference<SlotPreservation.Snapshot?>(null)
      // Carries HotSwan's own invalidation throwable from the main-thread block to the settle
      // (separate posts, hence atomic).
      val ownInvalidationFailure = java.util.concurrent.atomic.AtomicReference("")
      val codeTokenReason = codeTokenIneligibility(
        available = Interpreter.codeSnapshotInvalidationAvailable,
        switchedOn = Interpreter.codeSnapshotInvalidationActive,
        nativeInterpreter = NativeMode.isFull(),
        structural = needsStructuralRebuild || keysToReCreate.isNotEmpty() || restructuredKeys.isNotEmpty(),
        staticInitChanged = staticInitChangedClasses.isNotEmpty(),
        declined = declinedMethods.isNotEmpty(),
        revertedToInstalled = revertedToInstalled,
        cacheReinit = changedCacheOrdinals.isNotEmpty(),
        removedClasses = request.removedClasses.isNotEmpty(),
        firstInterpreted = firstInterpretedClasses.isNotEmpty(),
        nonComposableChanged = nonComposableChanged,
        removedMethods = removedMethods,
        superTypesChanged = superTypesChanged,
        overlaysWithoutLiteralSeam = droppedOverlayKeys.isNotEmpty() && !Interpreter.literalSnapshotInvalidationActive,
        changedMethods = changedCode.size,
      )
      // Set on the main thread when this reload took the code-token path; read by its settle.
      val tookCodeTokens = java.util.concurrent.atomic.AtomicBoolean(false)
      // Set on the main thread when a scoped group replace left the edited-effect restart to the settle; see there.
      val effectRestartAfterSettle = java.util.concurrent.atomic.AtomicBoolean(false)
      // Set on the main thread when a reload that recomposed in place left its edited-effect restart to the settle.
      val effectRestartAfterRecompose = java.util.concurrent.atomic.AtomicBoolean(false)
      // The edited effects the eager restart held back for a capture change; the settle says what became of them.
      val heldForCaptureChange = java.util.concurrent.atomic.AtomicReference<List<EffectRestarter.HeldEffect>>(emptyList())
      mainThread.post {
        // Snapshot every composition's slot table before the invalidation, so the settle can report
        // what the recompose discarded. Main thread only; best-effort.
        val slotSnapshot = runCatching { SlotPreservation.snapshot(classLoader) }
          .onFailure { HotLog.w(TAG, "SlotPreservation.snapshot failed: ${it.message}") }
          .getOrNull()
        slotSnapshotHolder.set(slotSnapshot)
        if (slotSnapshot != null) {
          HotLog.i(
            TAG,
            "SlotPreservation: pre-reload snapshot — ${slotSnapshot.compositions.size} composition(s), " +
              "${slotSnapshot.groupCount} group(s), ${slotSnapshot.nonEmptySlots} non-empty slot(s)" +
              (if (changedCacheSnapshot.isNotEmpty()) "; changed-cache-init keys=${changedCacheSnapshot.keys} ords=$changedCacheSnapshot" else ""),
          )
        }
        // A re-shape is only a hazard where a live group was built with the old layout. The
        // structural path replaces the re-shaped groups and skips every other invalidation, so when
        // none of them is live (a `@Preview` lambda, a screen not displayed) the changed bodies
        // would never re-run. The replace still runs for every key; only the skip depends on this.
        // Kill switch: `adb shell setprop debug.hotswan.liveRestructureOnly false`.
        val noLiveGroupReplaced = nothingLiveReplaced(
          enabled = liveRestructureOnlyEnabled(),
          needsStructuralRebuild = needsStructuralRebuild,
          restructuredKeys = restructuredKeys,
          proof = restructureProof,
          snapshot = slotSnapshot,
        )
        val structuralThisReload = needsStructuralRebuild && !noLiveGroupReplaced
        // Carry saved state across re-created groups: capture every `SaveableHolder`'s saved form
        // now and inject it into each `SaveableStateRegistry`'s `restored` map, so the re-created
        // holders' `consumeRestored(key)` finds it and scroll, lazy-list and `rememberSaveable`
        // state survive. Kill switch: `setprop debug.hotswan.slotRestore false`. Not for a reload
        // that rebuilds the composition: that path captures and injects around its own dispose, and
        // an injection made here would be walked past by the teardown. An earlier reload's
        // unconsumed injection is withdrawn first so records do not mix.
        pendingSavedStateInjection?.let { SaveableRegistryInjector.withdrawUnconsumed(it) }
        pendingSavedStateInjection = null
        if (keysToReCreate.isNotEmpty() && !structuralThisReload) {
          pendingSavedStateInjection = runCatching { SaveableRegistryInjector.snapshotAndInject(classLoader) }
            .onFailure { HotLog.w(TAG, "SaveableRegistryInjector.snapshotAndInject failed: ${it.message}") }
            .getOrNull()
        }
        try {
          // Re-affirm `setHotReloadEnabled(true)` on every reload, in case host code or a test
          // harness turned it off. It does not affect recomposition skipping: it makes
          // `Recomposer.processCompositionError` latch a composition exception as a recoverable
          // live-edit error (readable via `getCurrentErrors()`) instead of tearing down the app.
          // Best-effort.
          runCatching { RecomposerInvalidator.setHotReloadEnabled(classLoader, true) }
            .onFailure { HotLog.w(TAG, "setHotReloadEnabled(true) at reload time failed: ${it.message}") }
          // Structural changes without re-nesting re-run the changed scopes the same
          // non-destructive way as body-only edits, never through `invalidateGroupsWithKey`. That
          // call only rewrites the matched group's key; with the link-buffer slot table it leaves
          // the `RememberObserver` anchors of the surrounding groups pointing at the old child
          // layout, and a later removal of an observer-bearing sibling then trips
          // `runtimeCheck(nextGroup >= 0)` in `visitSlotsInRememberOrder`, an unrecoverable
          // `ComposeRuntimeError`. The read-only scope walk plus `forceRecomposeScopes` /
          // `invalidateAll` never mutates keys or slot metadata, so Compose's own positional diff
          // handles added and removed children with state preserved.
          // Reset Compose's latched live-edit errors so a later read belongs to this reload.
          RecomposerInvalidator.clearCaughtLiveEditErrors(classLoader)
          // Which scopes re-execute: a reload whose whole effect is changed method bodies bumps
          // their code tokens ([CodeInvalidationSignal]); every scope that executed them subscribed
          // itself, per instance, so Compose invalidates exactly those, and
          // [StackInterpreter.composeStaticArgsAreVoid] (armed above) keeps a changed constant
          // argument from being skipped below them. Any other shape forces the whole tree
          // ([codeTokenIneligibility] names why).
          val scopeKeys = (bodyOnlyKeys + keysToReCreate).distinct()
          // Order matters: the per-key scope walk runs before the whole-tree force + invalidateAll;
          // walking after it was observed to re-run the tree with stale output.
          //
          // A push that re-nests groups cannot be patched in. Preferred is replacing only the
          // re-nested groups (`invalidateGroupsWithKey`), leaving every other group, navigation
          // included, standing; disposing the whole composition is the fallback for a re-nesting
          // with no key. There, saved values are read out before `saveStateAndDisposeForHotReload`
          // (whose empty body unregisters every `SaveableHolder`) and injected after it, where the
          // rebuild's `consumeRestored` finds them. A disposed group re-creates every `remember {}`
          // under it, which `rememberReinitCount` does not count, so the log says so.
          val scopedRebuilt = needsStructuralRebuild && restructuredKeys.isNotEmpty() && runCatching {
            // Captured while the groups still stand, injected before the recompose re-creates them; the settle takes
            // back what nothing consumed, as for a remember re-init.
            if (carriesSavedStateAcrossScopedReplace(!noLiveGroupReplaced, scopedSaveableCarryEnabled())) {
              pendingSavedStateInjection = runCatching {
                SaveableRegistryInjector.snapshotAndInject(classLoader, mark = TypedStateKey::isTyped)
              }.onFailure { HotLog.w(TAG, "SaveableRegistryInjector.snapshotAndInject (scoped replace) failed: ${it.message}") }
                .getOrNull()
            }
            for (k in restructuredKeys) RecomposerInvalidator.invalidateGroupsWithKey(classLoader, k)
            if (noLiveGroupReplaced) {
              HotLog.w(
                TAG,
                "reload: none of the ${restructuredKeys.size} re-shaped group key(s) from " +
                  "${shownRestructuredFiles.sorted().joinToString()} is in a live composition (each re-shaped body " +
                  "opens it itself, and the slot snapshot covered every composition), so nothing on screen was " +
                  "built with the old layout. Compose was asked to replace them anyway; this reload also re-runs " +
                  "its changed bodies, as a body edit does.",
              )
            } else {
              HotLog.w(
                TAG,
                "SCOPED GROUP REPLACE — ${restructuredKeys.size} group key(s) from " +
                  "${shownRestructuredFiles.sorted().joinToString()} disposed and re-inserted on the new " +
                  "bytecode: every remember{} inside those groups is re-created, which the reload's " +
                  "rememberReinitCount does not count. Groups that did not re-nest are not named here " +
                  "and keep their slots.",
              )
            }
            true
          }.onFailure {
            HotLog.w(
              TAG,
              "scoped group replace failed (${it::class.java.simpleName}: ${it.message}) — " +
                "falling back to rebuilding the composition",
            )
          }.getOrDefault(false)
          val structuralRebuilt = if (scopedRebuilt) {
            !noLiveGroupReplaced
          } else {
            needsStructuralRebuild && runCatching {
              // A scoped replace that failed after injecting: take that back first, so this rebuild's record is the
              // only one the settle withdraws from.
              pendingSavedStateInjection?.let { SaveableRegistryInjector.withdrawUnconsumed(it) }
              pendingSavedStateInjection = null
              val carried = SaveableRegistryInjector.snapshot(classLoader)
              val saved = RecomposerInvalidator.saveStateAndDisposeForHotReload(classLoader)
              val injection = carried?.let { SaveableRegistryInjector.inject(it) }
              pendingSavedStateInjection = injection
              val carriedBack = injection?.keyCount ?: 0
              RecomposerInvalidator.loadStateAndComposeForHotReload(classLoader, saved)
              HotLog.w(
                TAG,
                "STRUCTURAL REBUILD (fallback) — ${shownRestructuredFiles.sorted().joinToString()} " +
                  "re-nests groups but exposed no group key to replace, so every root composition " +
                  "was disposed and re-composed, carrying $carriedBack saved-state key(s) across the " +
                  "dispose. This is the WIDE path: it can still cost the " +
                  "navigation back stack, because Compose composes an empty body over every root on " +
                  "the way down. The edit reaches the screen, which is why it is preferred to " +
                  "withholding — but a key that could be replaced would have been better.",
              )
              true
            }.onFailure {
              HotLog.w(TAG, "structural rebuild failed (${it::class.java.simpleName}: ${it.message}) — falling back to the surgical invalidation")
            }.getOrDefault(false)
          }
          val scopesReRun = if (structuralRebuilt) {
            0
          } else {
            runCatching { RecomposerInvalidator.invalidateScopesWithKey(classLoader, scopeKeys) }
              .onFailure { HotLog.w(TAG, "invalidateScopesWithKey failed: ${it.message}") }.getOrDefault(0)
          }
          // No `forciblyRecompose` on this path: a composition recomposing with it set re-invokes
          // its whole root content, and invalidating a scope in a subcomposition schedules its
          // parent too, so arming it would make every token reload re-interpret the whole tree.
          val codeBump = if (structuralRebuilt || codeTokenReason != null) {
            null
          } else {
            Interpreter.bumpCode(changedCode)?.takeIf {
              // The literal overlays this push re-baked: their readers must read the baked default now.
              droppedOverlayKeys.isEmpty() || Interpreter.bumpLiteralVersion(droppedOverlayKeys)
            }?.also {
              tookCodeTokens.set(true)
              RecomposerInvalidator.noteComposeRuntime(classLoader)
              val (reached, total) = RecomposerInvalidator.countObserving(classLoader, it.written)
              HotLog.i(
                TAG,
                "code tokens: ${changedCode.size} changed method(s), ${it.precise} bumped precisely, " +
                  "${it.firstTime} first-time (coarse), ${droppedOverlayKeys.size} literal overlay(s) " +
                  "re-read; reached $reached of $total composition(s); whole-tree pass skipped",
              )
              if (reached == 0) {
                HotLog.i(TAG, "code tokens: no composition on screen ran the edited code, so nothing recomposes")
              }
            }
          }
          val invalidatedCompositionCount = if (structuralRebuilt || codeBump != null) {
            0
          } else {
            HotLog.i(
              TAG,
              "whole-tree force+invalidateAll — reason=" +
                (
                  (if (scopeKeys.isEmpty()) "no-keys " else "") +
                    (if (staticInitChangedClasses.isNotEmpty()) "clinit-changed " else "") +
                    (if (keylessBodyChangedClasses.isNotEmpty()) "keyless-body" else "")
                  ).trim() +
                " (code tokens: ${codeTokenReason ?: "bump-failed"})",
            )
            RecomposerInvalidator.invalidateAllPreservingState(classLoader)
          }
          // ── Re-run the effects this push edited ────────────────────────────────────────────────
          //
          // `LaunchedEffect`/`DisposableEffect` restart only on a key change, so an edit to the
          // body alone never runs. [EffectRestarter] re-runs exactly those whose own block class
          // this push changed, through the `RememberObserver` pair (`onForgotten` releases,
          // `onRemembered` relaunches).
          //
          // Skipped after a full rebuild, which already restarted every effect inside the disposed
          // groups. A scoped replace re-created only the groups it named, so edited effects
          // elsewhere are restarted by the settle, once it is known which ones Compose still
          // remembers. The eager restart uses the pre-invalidation snapshot, whose impls all
          // predate this reload.
          if (structuralRebuilt && scopedRebuilt && changedLambdaClasses.isNotEmpty()) effectRestartAfterSettle.set(true)
          if (!structuralRebuilt && changedLambdaClasses.isNotEmpty() && effectRestartAfterRecomposeEnabled()) {
            // After the recompose, as for a scoped replace: restarting before it would run an
            // effect whose key the same edit changed twice (once on the old impl, once on the one
            // Compose starts for the new key).
            effectRestartAfterRecompose.set(true)
          } else if (!structuralRebuilt && changedLambdaClasses.isNotEmpty()) {
            if (slotSnapshot == null) {
              HotLog.w(
                TAG,
                "edited-effect restart SKIPPED — this reload changed ${changedLambdaClasses.size} lambda " +
                  "class(es) but the pre-reload slot walk failed, so any LaunchedEffect/DisposableEffect " +
                  "among them keeps running its OLD body until its key changes or the app restarts",
              )
            } else {
              val effects = EffectRestarter.restartEditedEffects(slotSnapshot, changedLambdaClasses, currentLayout = ::currentFinalFieldLayout)
              // Compose re-creates one whose key changed in this recompose; only the settle can tell which.
              heldForCaptureChange.set(effects.captureChanged)
              if (effects.restarted.isNotEmpty()) {
                HotLog.w(
                  TAG,
                  "edited-effect restart — ${effects.restarted.size} running effect(s) whose body you " +
                    "just edited were cancelled and re-run before the recompose (Compose alone restarts an effect " +
                    "only when its KEY changes): ${effects.restarted.joinToString()}",
                )
              }
              if (effects.disabled) {
                HotLog.w(
                  TAG,
                  "edited-effect restart is OFF (debug.hotswan.effectrestart=false) — this push " +
                    "changed ${changedLambdaClasses.size} lambda class(es); any LaunchedEffect/" +
                    "DisposableEffect among them keeps running its OLD body until its key changes " +
                    "or the app restarts",
                )
              } else if (effects.isEmpty) {
                // Never silent: this reload edited a lambda body, so if no effect was re-run the
                // user is owed the reason (otherwise "nothing to restart" and "did not match" look
                // the same).
                HotLog.w(
                  TAG,
                  "edited-effect restart — nothing matched. This push changed " +
                    "${changedLambdaClasses.size} lambda class(es) ${changedLambdaClasses.take(4)}; " +
                    "the pre-reload walk saw ${effects.effectImplsSeen} LaunchedEffect/DisposableEffect " +
                    "instance(s) holding ${effects.blockIdentities} " +
                    "(compose slot shapes seen: ${effects.slotShapes}). If one of those IS the effect you " +
                    "edited, its body is installed but has NOT run and will not until its key changes " +
                    "or the app restarts",
                )
              }
              if (effects.failed.isNotEmpty()) {
                HotLog.w(
                  TAG,
                  "edited-effect restart FAILED for ${effects.failed.size} effect(s) — their edited body " +
                    "is installed but has NOT run and will not until the key changes or the app is " +
                    "restarted: ${effects.failed.joinToString()}",
                )
              }
            }
          }
          // Changes the regular invalidation above cannot observe:
          //  (1) a `<clinit>`-only change (a top-level `val` value): no composable body changed,
          //      but the next read of the static must see the new value. Handled by
          //      `invalidateAllRestartScopes`, a read-only walk that invalidates every
          //      `RecomposeScope`.
          //  (2) a keyless-body change (a `lambda$N$M` helper or an inner lambda's `invoke`): no
          //      key, yet the scopes that call it must re-run. Handled by the whole-tree pass above
          //      plus a second pass in the settle. `invalidateGroupsWithKey(LIVE_EDIT_INVALID_KEY)`
          //      is not used, since it resets `remember {}` state and corrupts the link-buffer
          //      remember ordering.
          val clinitScopesReRun = if (staticInitChangedClasses.isNotEmpty()) {
            val n = runCatching { RecomposerInvalidator.invalidateAllRestartScopes(classLoader) }
              .onFailure { HotLog.w(TAG, "invalidateAllRestartScopes (clinit-only) failed: ${it.message}") }
              .getOrDefault(0)
            HotLog.w(
              TAG,
              "WHOLE-TREE every-scope invalidation ($n scope(s)) — reason=clinit-changed " +
                "(a <clinit> edit or an ART-guard first-push shadow-register; see preceding swap-diff/shadow-register " +
                "lines for per-class cause): ${staticInitChangedClasses.size}cls $staticInitChangedClasses",
            )
            n
          } else {
            0
          }
          if (keylessBodyChangedClasses.isNotEmpty()) {
            // Compose's `simulateHotReload` is not used here: re-composing hits a
            // `ClassCastException` when an interpreted composable returns an anonymous class
            // implementing an interface (it crosses as a `java.lang.reflect.Proxy`, and the caller
            // casts to the concrete class). TODO: generate a concrete subclass shell at runtime for
            // such boundary crossings, or exclude composables returning anonymous-class instances
            // at compile time. Meanwhile the change propagates through the whole-tree pass above
            // and the second settle pass, though Compose's lambda identity cache may need one user
            // interaction to flush. A module with that pattern can exclude the producing file
            // (`interpreter { exclude("...Foo_androidKt") }`).
            if (codeBump != null) {
              HotLog.i(
                TAG,
                "keyless-body change (${keylessBodyChangedClasses.size}cls $keylessBodyChangedClasses) carried by " +
                  "the code tokens: the scopes that ran the edited bodies were invalidated directly",
              )
            } else {
              HotLog.w(
                TAG,
                "keyless-body change — reason=keyless-body ${keylessBodyChangedClasses.size}cls $keylessBodyChangedClasses — " +
                  "relying on the whole-tree invalidateAllPreservingState above + a second settle pass (may need 1 " +
                  "user-interaction recompose to flush Compose 1.9.0+ lambda stability cache)",
              )
            }
          }
          HotLog.i(
            TAG,
            "reload applied ($classesN classes, $invalidatedCompositionCount compositions, " +
              "${keysToReCreate.size} struct-key(s) re-run no-bash, " +
              "$scopesReRun/${scopeKeys.size} scope(s) re-run state-preservingly (no bash)" +
              (if (staticInitChangedClasses.isNotEmpty()) ", clinit-only=${staticInitChangedClasses.size}cls/$clinitScopesReRun" else "") +
              (if (changedCacheSnapshot.isNotEmpty()) ", remember-reinit ords=$changedCacheSnapshot" else "") +
              (if (detectedChangedKeys.isNotEmpty()) " [server-detected struct: ${detectedChangedKeys.size}]" else "") +
              (if (detectedBodyChangedKeys.isNotEmpty()) " [body-changed keys: ${detectedBodyChangedKeys.size} → cache-restore SUPPRESSED]" else "") +
              ", buildId=${request.buildId})",
          )
        } catch (e: Exception) {
          HotLog.e(TAG, "reload recompose failed (classes already swapped; screen may be stale)", e)
          // Report it to the pusher too: the settle reads Compose's caught-error list, which cannot
          // contain a throwable Compose never saw, and would otherwise confirm this stale reload as
          // clean.
          ownInvalidationFailure.set(describeOwnFailure(e))
        }
      }
      // Poll the main thread until the reload's recompose and apply have drained (Recomposer idle,
      // no composition with invalidations), capped at DRAIN_DELAY_BUDGET_MS. Then, if groups were
      // re-created, run one more state-preserving pass so restored `remember {}` values reach the
      // screen (the restoring pass itself used the fresh factory values), disarm the reload-window
      // hooks, and log diagnostics.
      fun finishReloadSettle(endedIdle: Boolean) {
        // Apply the layout the recompose implies before anything below reads the outcome, as the
        // literal settle does ([RecomposerInvalidator.drainPendingMeasureAndLayout], a no-op when a
        // frame already ran it). The full structural rebuild leaves every `SubcomposeLayout` (a
        // Scaffold body, lazy items) to the next measure; without this the settle could publish
        // before those compose and miss a throw inside them. Only after proven quiescence, and
        // first: the passes below force-arm every composition, and a measure pass over force-armed
        // compositions can freeze the app (see the literal settle's `finishPendingLayout`).
        if (endedIdle) {
          runCatching { RecomposerInvalidator.drainPendingMeasureAndLayout(classLoader) }
            .onFailure { HotLog.w(TAG, "reload settle drainPendingMeasureAndLayout failed: ${it.message}") }
        }
        // Past its recompose, this reload's saved-state injection is withdrawn where unconsumed, so
        // a later re-creation (another reload's group replace included) is not handed these values.
        if (endedIdle && reloadGeneration == thisReloadGen) {
          pendingSavedStateInjection?.let { SaveableRegistryInjector.withdrawUnconsumed(it) }
          pendingSavedStateInjection = null
        }
        val heldEffects = heldForCaptureChange.getAndSet(emptyList())
        if (heldEffects.isNotEmpty()) {
          reportCaptureChangedEffects(endedIdle, superseded = reloadGeneration != thisReloadGen, heldEffects)
        }
        if (effectRestartAfterRecompose.getAndSet(false)) {
          if (reloadGeneration == thisReloadGen) {
            restartEditedEffectsAfterRecompose(endedIdle, slotSnapshotHolder.get(), changedLambdaClasses, scoped = false)
          } else {
            HotLog.w(
              TAG,
              "edited-effect restart SKIPPED: a newer reload arrived before this one settled, so a LaunchedEffect/" +
                "DisposableEffect this push edited keeps running its OLD body until its key changes or the app restarts",
            )
          }
        }
        if (effectRestartAfterSettle.getAndSet(false)) {
          if (reloadGeneration == thisReloadGen) {
            restartEditedEffectsAfterRecompose(endedIdle, slotSnapshotHolder.get(), changedLambdaClasses, scoped = true)
          } else {
            HotLog.w(
              TAG,
              "edited-effect restart SKIPPED after the scoped group replace: a newer reload arrived before this one " +
                "settled, so a LaunchedEffect/DisposableEffect this push edited outside the replaced groups keeps " +
                "running its OLD body until its key changes or the app restarts",
            )
          }
        }
        if (reloadGeneration == thisReloadGen && keysToReCreate.isNotEmpty() && dispatcher.interpreter.hotReloadCacheRestore != null) {
          HotLog.i(TAG, "whole-tree force+invalidateAll — reason=settle/struct-restore (restored remember values need one more pass)")
          runCatching { RecomposerInvalidator.invalidateAllPreservingState(classLoader) }
            .onFailure { HotLog.w(TAG, "post-reload settle recompose failed: ${it.message}") }
        }
        // Keyless-body straggler flush: the whole-tree pass ran against the new bytecode, but
        // Compose recomposes asynchronously and may not have flushed every scope by drain time, so
        // run a second state-preserving pass. Skipped if a newer reload re-armed. Not after a
        // code-token reload: the flush exists for the whole-tree pass, whose re-run can miss a
        // lambda Compose holds by identity, while a token reaches the scope that ran the body.
        if (reloadGeneration == thisReloadGen && keylessBodyChangedClasses.isNotEmpty() && !tookCodeTokens.get()) {
          HotLog.i(TAG, "whole-tree force+invalidateAll — reason=settle/keyless-body straggler flush")
          runCatching { RecomposerInvalidator.invalidateAllPreservingState(classLoader) }
            .onFailure { HotLog.w(TAG, "keyless-body settle recompose failed: ${it.message}") }
        }
        // Native node state is carried by [SaveableRegistryInjector] before the invalidation,
        // through Compose's own `consumeRestored(key)` path, so no reflective write-back is needed
        // here (that would corrupt `RememberObserver` ordering on a later group removal). Disarm,
        // unless a newer reload has re-armed (its own poll will disarm).
        if (reloadGeneration == thisReloadGen) {
          dispatcher.interpreter.hotReloadCacheReinit = null
          dispatcher.interpreter.hotReloadCacheRestore = null
          dispatcher.interpreter.hotReloadSkipCacheRestore = false
          // Drop any literal read probe this reload superseded: the reload re-baked its literals,
          // and an abandoned probe would stay armed for the session, growing on every wrapped
          // literal read.
          Interpreter.takeLiteralReadProbe()
        }
        // A code-token reload whose recompose had not run by the end of the drain (a paused frame
        // clock: the app is in the background) would recompose after this window closes, with no
        // Static-argument repair and no `forciblyRecompose`. Arm the whole-tree pass for it instead.
        if (tookCodeTokens.get() && !endedIdle && reloadGeneration == thisReloadGen) {
          HotLog.w(
            TAG,
            "code tokens: the recompose had not run when the settle ended, so the whole-tree pass is " +
              "armed for when it does",
          )
          runCatching { RecomposerInvalidator.invalidateAllPreservingState(classLoader) }
            .onFailure { HotLog.w(TAG, "whole-tree fallback after a code-token reload failed: ${it.message}") }
        }
        closeStaticArgVoidWindow()
        val itp = dispatcher.interpreter
        val sinceTriggerMs = (System.nanoTime() - triggerT0) / 1_000_000.0
        HotLog.i(
          TAG,
          "perf: ~${"%.0f".format(sinceTriggerMs)}ms after trigger — " +
            "interpretCalls=${itp.interpretCalls} interpretTime=${"%.1f".format(itp.interpretNanos / 1_000_000.0)}ms " +
            "insns=${itp.instructionsExecuted}",
        )
        // Schema-change detection. Read the live-edit errors Compose caught during this reload
        // (cleared at its start). A reload-attributable one (a `NoSuchMethodError` and kin from a
        // stale generated callsite, such as a DI factory still calling an old constructor) leaves
        // the screen blank while Compose's live-edit boundary swallows it, and hot reload cannot
        // rewrite the generated code, so a clean RestartRequired is latched (consumed by the next
        // reload) with an actionable message. A healthy edit recomposes with no caught error, so
        // this never fires on one. Every caught error is logged; the `reloadAttributable` filter
        // applies only to the latch. Skipped if a newer reload re-armed.
        var caughtAtSettle: List<RecomposerInvalidator.CaughtLiveEditError>? = null
        if (reloadGeneration == thisReloadGen) {
          runCatching {
            val caught = RecomposerInvalidator.getCaughtLiveEditErrors(classLoader)
            caughtAtSettle = caught
            caughtLiveEditErrorLogLines(caught).forEach { HotLog.e(TAG, it) }
            val schemaErr = caught.firstOrNull { it.reloadAttributable }
            if (schemaErr != null) {
              // Say what the VM actually reported rather than assuming a signature change.
              HotLog.e(
                TAG,
                "settle: reload-attributable composition error (${schemaErr.exceptionClass}) caught " +
                  "after this reload — ${schemaErr.detail.ifBlank { "cause not derivable" }}; " +
                  "signalling a clean RestartRequired.",
              )
              ReloadCrashBackstop.latchCompositionSchemaChange(schemaErr.exceptionClass, schemaErr.detail)
            }
          }.onFailure { HotLog.w(TAG, "post-reload schema-change check failed: ${it.message}") }
        }
        // Publish what this settle found, so the pusher can ask instead of guessing. After
        // everything the verdict reads, so a waiter never sees a half-built one; `publishSettle`
        // cannot throw.
        publishSettle(
          ReloadSettleRecord(
            generation = thisReloadGen,
            superseded = reloadGeneration != thisReloadGen,
            recomposerIdle = endedIdle,
            settleMs = sinceTriggerMs.toLong(),
            caught = caughtAtSettle,
            invalidationError = ownInvalidationFailure.get(),
            // `restartReason` is filled in by [publishSettle], an invariant of publishing any
            // settle.
          ),
        )
        // How many native cache and state slots the recompose discarded, for diagnostics. After the
        // publish, because it walks every slot table again and only logs; same main-thread turn,
        // same tree.
        val before = slotSnapshotHolder.get()
        if (before != null) {
          runCatching { SlotPreservation.reportPostRecomposeDelta(classLoader, before) }
            .onFailure { HotLog.w(TAG, "SlotPreservation.reportPostRecomposeDelta failed: ${it.message}") }
        }
      }
      val pollMs = reloadDrainPollMs
      // The cap is wall time since the trigger, as for the literal drain: a poll count would
      // rescale with the cadence. The count only bounds an executor whose clock does not advance (a
      // test running `postDelayed` inline).
      val lastAttempt = (DRAIN_DELAY_BUDGET_MS / pollMs).toInt() - 1
      fun pollDrain(attempt: Int) {
        val idle = runCatching { RecomposerInvalidator.recomposerIdle(classLoader) }.getOrDefault(false)
        val waitedMs = (attempt + 1) * pollMs
        val capped = attempt >= lastAttempt || (System.nanoTime() - triggerT0) / 1_000_000 >= DRAIN_DELAY_BUDGET_MS
        // A settle that cannot prove quiescence says what is holding it, twice and at the cap.
        if (!idle && (capped || DRAIN_REPORT_AT_MS.any { it in (waitedMs - pollMs + 1)..waitedMs })) {
          HotLog.i(
            TAG,
            "settle: not quiescent after $waitedMs ms of polling " +
              "(${(System.nanoTime() - triggerT0) / 1_000_000} ms since the trigger): " +
              RecomposerInvalidator.describeQuiescence(classLoader),
          )
        }
        if (idle || capped) {
          // `idle` separates "the recomposer proved quiescence" from "the polls ran out"; the
          // settle reports the difference.
          finishReloadSettle(idle)
        } else {
          mainThread.postDelayed(pollMs) { pollDrain(attempt + 1) }
        }
      }
      mainThread.postDelayed(pollMs) { pollDrain(0) }
      // Partial success: R-clean classes were registered and recomposed; R-referencing ones were
      // skipped and named so the IDE can prompt a reinstall. Empty `skippedRClasses` and `message`
      // keep the `Ok` wire-compatible with older readers. Open the post-reload attribution window:
      // if this reload's recompose or draw hits a reload-attributable resolve failure, the dispatch
      // backstop degrades it to a clean RestartRequired instead of a crash.
      ReloadCrashBackstop.markReloadApplied()
      // Carry the device's own verdict back to the pusher (the structural, body-changed and
      // remember re-init counts below), additive and defaulted so older pushers are unaffected. The
      // refusal sentence sits beside the structured `refusedClasses`: the list is what a consumer
      // walks, the sentence keeps the task from printing a bare success line. Worded per platform;
      // see [refusalNote].
      val refusalMessage = refusalNote(refusedClasses, hostJvm)
      val restructureMessage = restructuredFileNote(shownRestructuredFiles, applied = canRebuild)
      // Clinit-changed classes whose values cannot follow the swap because their single instance is
      // pinned to ART's, from the same facts the pin reads, so the note fires exactly when the
      // stale read does. See [pinnedObjectNote].
      val pinnedObjects = staticInitChangedClasses.filter { internalName ->
        val ic = dispatcher.classTable.findInterpretedClass(internalName) ?: return@filter false
        isPinnedObjectWithEditedInitializer(
          hasSelfInstanceField = ic.selfInstanceFieldName != null,
          staticInitReloaded = ic.staticInitReloaded,
          absentFromArt = ic.absentFromArt,
          composeLambdaHolder = isComposeLambdaHolder(internalName),
        )
      }
      val pinnedObjectMessage = pinnedObjectNote(pinnedObjects)
      Messages.InterpreterReloadResponse.Ok(
        reloadedCount = reloadedCount,
        skippedRClasses = rSkippedClasses.toList(),
        // `imageId` tracks the delivered-set epoch (it also advances on an in-process wipe);
        // `processSessionId` below names the process the pusher probed. Each consumer reads its
        // own.
        imageId = imageId,
        // Per-method refusals ride the same user-visible channel as the R-class skip, joined rather
        // than replaced, since both can occur in one push.
        message = appendDeclinedMethods(
          listOfNotNull(
            rSkipMessage.takeIf { it.isNotBlank() },
            refusalMessage,
            restructureMessage,
            pinnedObjectMessage,
          ).joinToString(" "),
          declinedMethods,
          hostJvm,
          withheldLambdaClasses.size,
        ),
        appliedCount = appliedCount,
        structuralKeyCount = keysToReCreate.size,
        bodyChangedKeyCount = bodyOnlyKeys.size,
        rememberReinitCount = changedCacheOrdinals.values.sumOf { it.size },
        // The process that took these classes. Echoing the session id the pusher probed lets it
        // confirm the app did not restart in between, in which case its record described a dead
        // process and must not be promoted.
        processSessionId = sessionId,
        // The reload this reply belongs to, so the pusher can ask what the composition did with it;
        // a runtime that reports a generation also answers `RELOAD_CONFIRM_REQUEST`.
        reloadGeneration = thisReloadGen,
        // Sorted, so the line is stable across pushes.
        reconciledMethods = reconciledMethods.sorted(),
        // Request order, not sorted: the pusher subtracts this list by name, and its capped preview
        // reads best in send order. Includes the classes withheld with a declined owner and those
        // held back because this runtime cannot rebuild their re-shape: the pusher's
        // delivered-class ledger (`HotReloadTask.promotePendingFingerprints`) subtracts this list,
        // and a class recorded as delivered would never be re-sent once the edit can apply. Those
        // are not fed to [refusalNote], whose sentence describes the already-loaded cause; the
        // decline and held-back notes say why.
        refusedClasses = (refusedClasses + withheldLambdaClasses + heldBackClasses).toList(),
        // The two unkeyed change signals, counts only (see `Messages.Ok.keylessBodyChangedCount`),
        // so a reload that changed only a `lambda$N$M` body or a top-level `val` is not reported as
        // changing nothing.
        keylessBodyChangedCount = keylessBodyChangedClasses.size,
        staticInitChangedCount = staticInitChangedClasses.size,
        invalidation = when {
          needsStructuralRebuild -> "rebuild"
          codeTokenReason == null -> "code-tokens"
          else -> "whole-tree"
        },
      )
    } catch (e: Exception) {
      HotLog.e(TAG, "reload failed", e)
      Messages.InterpreterReloadResponse.Failed(e.message ?: e.javaClass.simpleName)
    }
  }

  /**
   * The edited-effect restart a reload leaves to its settle: restarts only the edited effects
   * Compose still remembers after the recompose. One Compose forgot was re-created on the new body
   * (a changed key, a replaced group) or left the screen; restarting it too would run the new body
   * twice.
   *
   * [scoped] (after a scoped group replace): skipped, and said so, unless the drain ended idle,
   * since an effect in a replaced group the recompose has not reached still reads as remembered.
   * After an in-place recompose it runs either way: what Compose forgot is final. Both skip when
   * the pre-reload slot walk failed.
   */
  private fun restartEditedEffectsAfterRecompose(
    endedIdle: Boolean,
    snapshot: SlotPreservation.Snapshot?,
    changedLambdaClasses: Set<String>,
    scoped: Boolean,
  ) {
    if ((scoped && !endedIdle) || snapshot == null) {
      HotLog.w(
        TAG,
        "edited-effect restart SKIPPED" + (if (scoped) " after the scoped group replace" else "") + " (" +
          (if (snapshot == null) "the pre-reload slot walk failed" else "the recompose did not settle") +
          "), so a LaunchedEffect/DisposableEffect this push edited" +
          (if (scoped) " outside the replaced groups" else "") +
          " keeps running its OLD body until its key changes or the app restarts",
      )
      return
    }
    val outside = if (scoped) " outside the replaced groups" else ""
    val effects = EffectRestarter.restartEditedEffects(
      snapshot,
      changedLambdaClasses,
      onlyLive = true,
      currentLayout = ::currentFinalFieldLayout,
    )
    if (effects.restarted.isNotEmpty()) {
      HotLog.w(
        TAG,
        "edited-effect restart — ${effects.restarted.size} running effect(s)$outside whose body you just edited were " +
          "cancelled and re-run (Compose kept them: their key did not change): ${effects.restarted.joinToString()}",
      )
    }
    if (effects.forgotten > 0) {
      HotLog.i(
        TAG,
        "edited-effect restart — ${effects.forgotten} edited effect(s) were no longer remembered after the recompose " +
          "(Compose re-created them on the new body for a changed key or a replaced group, or their item left the " +
          "screen or was pooled), so they were left alone",
      )
    }
    if (effects.isEmpty && effects.forgotten == 0 && !effects.disabled) {
      // Never silent, as on the eager path: "nothing to restart" and "the walk could not see the effect" must not
      // read the same.
      HotLog.w(
        TAG,
        "edited-effect restart after the recompose — nothing matched. This push changed " +
          "${changedLambdaClasses.size} lambda class(es) ${changedLambdaClasses.take(4)}; the pre-reload walk saw " +
          "${effects.effectImplsSeen} LaunchedEffect/DisposableEffect instance(s) holding ${effects.blockIdentities}",
      )
    }
    if (effects.failed.isNotEmpty()) {
      HotLog.w(
        TAG,
        "edited-effect restart FAILED for ${effects.failed.size} effect(s) — their edited body is installed but has " +
          "NOT run and will not until the key changes or the app is restarted: ${effects.failed.joinToString()}",
      )
    }
    if (effects.disabled) {
      HotLog.w(
        TAG,
        "edited-effect restart is OFF (debug.hotswan.effectrestart=false) — an effect this push edited$outside " +
          "keeps running its OLD body",
      )
    }
    if (effects.captureChanged.isEmpty()) return
    if (endedIdle) {
      warnCaptureChangedStillOld(effects.captureChanged)
    } else {
      HotLog.w(
        TAG,
        "edited-effect restart: ${effects.captureChanged.size} effect(s) whose captures this edit changed were not " +
          "restarted, and the recompose did not settle before Compose could be asked whether it re-created them, so " +
          "their new body may not have run: ${effects.captureChanged.joinToString { it.label }}",
      )
    }
  }

  /**
   * What became of the edited effects the eager restart held back for a capture change ([EffectRestarter.Result
   * .captureChanged]): Compose re-created the ones whose key changed or whose group was replaced, and the rest still hold
   * a block the old version built.
   */
  private fun reportCaptureChangedEffects(
    endedIdle: Boolean,
    superseded: Boolean,
    held: List<EffectRestarter.HeldEffect>,
  ) {
    // A forgotten impl is final whether or not the drain ended idle; a remembered one is a verdict
    // only once the recompose has run (a slow interpreted recompose can outlast the drain).
    val after = EffectRestarter.afterRecompose(held)
    if (after.forgotten > 0) {
      HotLog.i(
        TAG,
        "edited-effect restart: ${after.forgotten} effect(s) whose captures this edit changed were " +
          "forgotten by Compose (re-created on the new body by a key change or a replaced group, or no longer on screen)",
      )
    }
    if (after.unknown.isNotEmpty()) {
      HotLog.w(
        TAG,
        "edited-effect restart: ${after.unknown.size} effect(s) whose captures this edit changed were not restarted, " +
          "and whether Compose still remembers them could not be read, so their new body may not have run: " +
          after.unknown.joinToString { it.label },
      )
    }
    if (after.kept.isEmpty()) return
    if (!endedIdle || superseded) {
      HotLog.w(
        TAG,
        "edited-effect restart: ${after.kept.size} effect(s) whose captures this edit changed were not restarted, and " +
          (if (superseded) "a newer reload arrived" else "the recompose did not settle") + " before Compose could be " +
          "asked whether it re-created them, so their new body may not have run: ${after.kept.joinToString { it.label }}",
      )
      return
    }
    warnCaptureChangedStillOld(after.kept)
  }

  /** [InterpretedClass.finalFieldLayout] of a registered class, for an effect block that is an ART instance. */
  private fun currentFinalFieldLayout(internalName: String): Set<String>? =
    dispatcher.classTable.findInterpretedClass(internalName)?.finalFieldLayout

  private fun warnCaptureChangedStillOld(stillOld: List<EffectRestarter.HeldEffect>) {
    HotLog.w(
      TAG,
      "edited-effect restart NOT done for ${stillOld.size} effect(s): this edit changed what the effect captures, so the " +
        "block Compose holds was built by the old version and cannot run the new body, and Compose kept it because " +
        "its key did not change. The new body is installed but has NOT run, and will not until the key changes, an " +
        "edit gives the effect back the captures it was built with, or the app restarts: ${stillOld.joinToString { it.label }}",
    )
  }

  /**
   * Records this settle's verdict. Never throws: observability must not break a reload. `internal`
   * so the settle-to-confirm contract can be tested without a live Recomposer.
   */
  internal fun publishSettle(record: ReloadSettleRecord) {
    runCatching {
      // Every published settle carries the pending restart demand, whichever path published it (the
      // reload settle or the `0x0F` literal settle), so a literal save after a corrupting reload
      // cannot confirm itself clean. Peek, never consume: the next `handleReload` still needs the
      // latch, and a pusher that cannot act on this reply must not be able to swallow the warning.
      val stamped = if (record.restartReason.isNotBlank()) {
        record
      } else {
        record.copy(restartReason = ReloadCrashBackstop.peekLatchedRestartReason().orEmpty())
      }
      // A literal patch's verdict has its own slot, so it never overwrites a reload's.
      if (stamped.generation >= LITERAL_GENERATION_BASE) lastLiteralSettle = stamped else lastSettle = stamped
    }
  }

  /**
   * Renders one of our own throwables as `<class>[OWN_FAILURE_SEPARATOR]<message>`, the form
   * [buildReloadConfirm] splits apart. Built in one place so both ends agree, and so a throwable
   * with no message still yields a parseable class name.
   */
  internal fun describeOwnFailure(t: Throwable): String {
    val cls = t.javaClass.name
    val msg = t.message?.trim().orEmpty().ifBlank { "no message" }
    // Flattened + capped for the same reason `CaughtLiveEditError.detail` is: this crosses the wire
    // into a single-line IDE log entry, and a multi-line stack message would break the marker.
    val flat = msg.replace('\n', ' ').replace('\r', ' ')
    return cls + OWN_FAILURE_SEPARATOR + flat.take(OWN_FAILURE_MESSAGE_CAP)
  }

  /**
   * Blocks up to [waitMs] for the settle of reload [generation]. Called on a per-connection thread
   * and takes no monitor, so it holds nothing up. A poll rather than a condition variable: the
   * value is published by a `@Volatile` write from the main thread, the wait is bounded, and a
   * condition would add lock ordering against `@Synchronized handleReload`.
   *
   * Returns `null` when nothing for [generation] arrived in time: "unproven", never "failed". An
   * exact match is preferred and waited for, so a newer push publishing first cannot hide the
   * asked-about reload's own record; the `>=` answer is the last resort for pushers that expect it.
   */
  internal fun awaitSettle(generation: Long, waitMs: Long): ReloadSettleRecord? {
    // The literal slot is consulted only by an exact match; see [literalPatchGeneration].
    fun exact(): ReloadSettleRecord? =
      lastLiteralSettle?.takeIf { it.generation == generation }
        ?: lastSettle?.takeIf { it.generation == generation }
    fun fallback(): ReloadSettleRecord? =
      lastSettle?.takeIf { generation < 0 || it.generation >= generation }
    fun candidate(): ReloadSettleRecord? = exact() ?: fallback()
    exact()?.let { return it }
    // Clamp to the runtime's own ceiling, so a host cannot pin a connection thread for longer.
    val budgetMs = waitMs.coerceIn(0L, MAX_SETTLE_WAIT_MS)
    if (budgetMs == 0L) return null
    val deadline = System.nanoTime() + budgetMs * 1_000_000L
    while (System.nanoTime() < deadline) {
      try {
        Thread.sleep(SETTLE_POLL_MS)
      } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        return candidate()
      }
      candidate()?.let { return it }
    }
    return candidate()
  }

  /**
   * Turns a [ReloadSettleRecord] (or its absence) into the wire answer. Pure, so the "unproven vs
   * clean vs threw" decision table is unit-testable.
   */
  internal fun buildReloadConfirm(record: ReloadSettleRecord?): Messages.ReloadConfirm {
    if (record == null) return Messages.ReloadConfirm()
    val caught = record.caught
    val first = caught?.firstOrNull()
    // Our own invalidation throwable is not in Compose's caught-error list, so it is reported two
    // ways: `invalidationError` names it for newer pushers, and `caughtCount` counts it so older
    // pushers still land on "not rendered" instead of a false success. `settled` stays true: the
    // settle did run and read the list.
    val ownFailure = record.invalidationError
    return Messages.ReloadConfirm(
      generation = record.generation,
      // A superseded settle did not read the error list, so it proves nothing about this push;
      // report it as unsettled rather than clean.
      settled = !record.superseded && caught != null,
      recomposerIdle = record.recomposerIdle,
      settleMs = record.settleMs,
      caughtCount = when {
        // Not read at all ⇒ unproven, unchanged. `-1` must never become a count.
        caught == null -> -1
        ownFailure.isNotBlank() -> caught.size + 1
        else -> caught.size
      },
      // Prefer whatever Compose caught (the more specific account of what the composition did),
      // then our own throwable, which is otherwise reported nowhere a user can reach.
      firstErrorClass = first?.exceptionClass?.takeIf { it.isNotBlank() }
        ?: ownFailure.substringBefore(OWN_FAILURE_SEPARATOR).trim(),
      // Prefer the derived account (it names the unresolvable member), then the throwable's own
      // message.
      firstErrorMessage = first?.detail?.takeIf { it.isNotBlank() }
        ?: first?.message?.takeIf { it.isNotBlank() }
        ?: ownFailure.substringAfter(OWN_FAILURE_SEPARATOR, "").trim(),
      invalidationError = ownFailure,
      literalKeysPatched = record.literalKeysPatched,
      literalKeysObserved = record.literalKeysObserved,
      // Reported for a superseded settle too, unlike `settled`: a newer reload says nothing about
      // whether this process runs on a half-applied node tree, and the demand is idempotent
      // (peeked), so repeating it costs at most a duplicate line.
      restartReason = record.restartReason,
    )
  }

  /**
   * Handles a `LITERAL_PATCH` (`0x0F`) frame, the literal fast path: the IDE found a literal-only
   * edit and pushed `{key -> value}`, `{key -> type}` and `affectedGroupKeys`. No bytecode and no
   * Gradle: the typed values are merged into `Interpreter.literalMap`, which the compiler-emitted
   * `Interpreter.literalXxx(key, default)` wrappers read, and the readers are re-run on the main
   * thread. Idempotent; never wipes the map.
   */
  @OptIn(HotSwanV2PoCApi::class)
  @Synchronized
  internal fun handleLiteralPatch(payload: ByteArray): Messages.LiteralPatchResponse {
    val data = try {
      Protocol.decodeLiteralPatchFromPayload(payload)
    } catch (e: Exception) {
      HotLog.e(TAG, "LiteralPatch decode failed", e)
      return Messages.LiteralPatchResponse(ok = false, message = "decode failed: ${e.message}")
    }
    return try {
      val typed = Interpreter.parseLiteralPatchValues(data.patches, data.types)
      val n = Interpreter.applyLiteralPatch(typed)
      HotLog.i(TAG, "literal-patch: applied $n/${data.patches.size} literal(s) ${typed.keys}; affectedGroupKeys=${data.affectedGroupKeys}")
      // Diagnostic only: a pushed key missing from `literalMap` points at key drift between the
      // IDE's analyzer and the compiled bytecode's offsets.
      if (n < data.patches.size) {
        val missedKeys = data.patches.keys - typed.keys
        HotLog.w(
          TAG,
          "literal-patch: key-miss applied=$n/${data.patches.size} keys=$missedKeys",
        )
      }
      // Kept outside the branch so the reply echoes exactly this patch's generation; reading the
      // counter at reply time could report a reload that landed in between.
      var patchGeneration = -1L
      if (n > 0) {
        val affected = data.affectedGroupKeys.distinct()
        // The fast path uses the same confirmation machinery as reloads: a generation to ask about
        // and a settle record to answer from, including whether our own recompose threw and whether
        // any compiler-emitted wrapper actually read the keys just written. Everything below runs
        // after the reply is written.
        val thisGen = ++literalPatchGeneration
        patchGeneration = thisGen
        val triggerT0 = System.nanoTime()
        val patchedKeys = typed.keys.toSet()
        val ownFailure = java.util.concurrent.atomic.AtomicReference("")
        // Whether this patch's post opened its static-argument window, so its drain closes only that one.
        val staticWindowOpened = java.util.concurrent.atomic.AtomicBoolean(false)
        // Arm the read probe for this patch's window; the settle takes it. A superseded window's
        // probe is replaced by the next arm rather than leaking.
        Interpreter.armLiteralReadProbe()
        fun settleLiteralPatch(endedIdle: Boolean) {
          // This settle touches none of `handleReload`'s reload-window state and has its own
          // counter ([literalPatchGeneration]), so it cannot cancel a reload settle's
          // generation-guarded steps.
          val newest = literalPatchGeneration == thisGen
          // Only the newest window may consume the probe: a newer patch re-arms it, and taking it
          // here would report the newer patch's reads as this one's and leave the newer patch with
          // nothing. A superseded patch reports `-1` (not measured).
          val observed = if (newest) Interpreter.takeLiteralReadProbe() else null
          val settleMs = ((System.nanoTime() - triggerT0) / 1_000_000L)
          var caughtAtSettle: List<RecomposerInvalidator.CaughtLiveEditError>? = null
          if (newest) {
            runCatching {
              val caught = RecomposerInvalidator.getCaughtLiveEditErrors(classLoader)
              caughtAtSettle = caught
              caughtLiveEditErrorLogLines(caught).forEach { HotLog.e(TAG, it) }
            }.onFailure { HotLog.w(TAG, "literal-patch settle error read failed: ${it.message}") }
          }
          val hit = observed?.count { it in patchedKeys } ?: -1
          HotLog.i(
            TAG,
            "literal-patch settle: gen=$thisGen ${settleMs}ms idle=$endedIdle " +
              "keys patched=${patchedKeys.size} read-by-a-wrapper=$hit" +
              (if (ownFailure.get().isNotBlank()) " ownFailure=${ownFailure.get()}" else ""),
          )
          publishSettle(
            ReloadSettleRecord(
              generation = thisGen,
              superseded = !newest,
              recomposerIdle = endedIdle,
              settleMs = settleMs,
              caught = caughtAtSettle,
              invalidationError = ownFailure.get(),
              literalKeysPatched = patchedKeys.size,
              literalKeysObserved = hit,
            ),
          )
        }

        /**
         * Finishes the layout the recomposition implies before calling it settled, via
         * [RecomposerInvalidator.drainPendingMeasureAndLayout] (one `Owner.measureAndLayout()` per
         * window, forcing nothing).
         *
         * Runs after the drain, never inside the invalidate block: a measure pass while
         * [RecomposerInvalidator.invalidateAllPreservingState] still has every composition
         * force-armed can pool surplus `SubcomposeLayout` items onto compositions whose
         * `forciblyRecompose` is not yet cleared; the deactivated composition composes anyway and
         * the Recomposer parks permanently in `State.Inactive`, freezing the app. The snapshot path
         * never force-arms, but the fallback does, and the ordering costs nothing.
         */
        fun finishPendingLayout() {
          runCatching { SlotPreservation.diagDumpMeasureSlots(classLoader, "post-drain-pre-layout") }
          val drained = runCatching { RecomposerInvalidator.drainPendingMeasureAndLayout(classLoader) }
            .onFailure { HotLog.w(TAG, "literal-patch drainPendingMeasureAndLayout failed: ${it.message}") }
            .getOrDefault(0)
          HotLog.i(TAG, "literal-patch post-drain layout: $drained owner(s)")
          runCatching { SlotPreservation.diagDumpMeasureSlots(classLoader, "post-layout") }
        }
        fun pollLiteralDrain(attempt: Int) {
          val idle = runCatching { RecomposerInvalidator.recomposerIdle(classLoader) }.getOrDefault(false)
          val elapsedMs = (System.nanoTime() - triggerT0) / 1_000_000L
          if (idle || elapsedMs >= LITERAL_DRAIN_DEADLINE_MS || attempt >= MAX_LITERAL_DRAIN_POLLS) {
            // Close this patch's static-argument window as soon as the recompose is over (or at the
            // deadline, so it can never stay on); ordinary recompositions see the compiler's param
            // states again once no other window is open.
            if (staticWindowOpened.getAndSet(false)) closeStaticArgVoidWindow()
            // Before the settle reads the probe, so a literal only this pass reaches still counts
            // as `read-by-a-wrapper`.
            finishPendingLayout()
            settleLiteralPatch(idle)
          } else {
            mainThread.postDelayed(LITERAL_DRAIN_POLL_MS) { pollLiteralDrain(attempt + 1) }
          }
        }
        mainThread.post {
          try {
            // Clear Compose's latched live-edit errors before this recompose so a non-empty read at
            // the settle belongs to this patch. On the main thread, like the reload path, so it
            // stays ordered after an in-flight reload's settle, which reads that same list.
            RecomposerInvalidator.clearCaughtLiveEditErrors(classLoader)
            runCatching { SlotPreservation.diagDumpMeasureSlots(classLoader, "pre-invalidate") }
            // The patched literal is live from the first re-run, but a `remember(...)` keyed on an
            // argument the compiler marked `ParamState.Static` would keep its old value. Arm the
            // Static-to-Different repair for this pass; the drain closes the window. See
            // [StackInterpreter.composeStaticArgsAreVoid].
            openStaticArgVoidWindow()
            staticWindowOpened.set(true)
            // Compose invalidates the literal's readers; nothing else is invalidated. Every
            // `Interpreter.literalXxx`/`resourceXxx` wrapper takes a snapshot read of one
            // `mutableStateOf` before its lookup, so each reading scope subscribed itself, per
            // instance. Bumping that state here (on the main thread; a write from the socket thread
            // would publish at an arbitrary time) invalidates exactly the scopes that render a
            // literal. See [Interpreter.bumpLiteralVersion]. No whole-tree pass alongside it: that
            // would cost far more than the patch and could reintroduce per-instance staleness. The
            // only fallback is when Compose is not observable in this process at all
            // (`bumped == false`).
            val bumped = Interpreter.bumpLiteralVersion(patchedKeys)
            var scopes = 0
            var comps = 0
            if (!bumped) {
              HotLog.w(
                TAG,
                "literal-patch: snapshot invalidation unavailable (no observable Compose runtime) — " +
                  "falling back to the whole-tree pass",
              )
              scopes = if (affected.isNotEmpty()) {
                runCatching { RecomposerInvalidator.invalidateScopesWithKey(classLoader, affected) }
                  .onFailure { HotLog.w(TAG, "literal-patch invalidateScopesWithKey failed: ${it.message}") }.getOrDefault(0)
              } else {
                runCatching { RecomposerInvalidator.invalidateAllRestartScopes(classLoader) }
                  .onFailure { HotLog.w(TAG, "literal-patch invalidateAllRestartScopes failed: ${it.message}") }.getOrDefault(0)
              }
              comps = runCatching { RecomposerInvalidator.invalidateAllPreservingState(classLoader) }
                .onFailure { HotLog.w(TAG, "literal-patch invalidateAllPreservingState failed: ${it.message}") }.getOrDefault(0)
            }
            // The layout half runs in [finishPendingLayout], after the drain, never here: a measure
            // pass while compositions are force-armed can freeze the app (see there).
            if (bumped) {
              HotLog.i(
                TAG,
                "literal-patch recompose: snapshot-observed — Compose invalidates the literal " +
                  "readers themselves (no whole-tree pass); affectedGroupKeys=${affected.size}; " +
                  "pending layout drained after the recompose",
              )
            } else {
              HotLog.i(
                TAG,
                "literal-patch recompose: $scopes scope(s) " +
                  (if (affected.isNotEmpty()) "for ${affected.size} key(s)" else "(all restart scopes; no keys)") +
                  ", $comps composition(s); pending layout drained after the recompose",
              )
            }
          } catch (e: Exception) {
            HotLog.e(TAG, "literal-patch recompose failed (map updated; screen may be stale)", e)
            // As on the reload path: carry the failure onto the settle so the IDE sees "not
            // rendered" instead of `ok = true`.
            ownFailure.set(describeOwnFailure(e))
          }
        }
        // The literal cadence from the first poll on, so the drain has no 120 ms floor.
        mainThread.postDelayed(LITERAL_DRAIN_POLL_MS) { pollLiteralDrain(0) }
      }
      Messages.LiteralPatchResponse(
        ok = true,
        patched = n,
        // The capability signal and the question key: a pusher that reads a generation here may
        // open the confirm socket. `-1` (the default) is what an older runtime reports.
        reloadGeneration = patchGeneration,
      )
    } catch (e: Exception) {
      HotLog.e(TAG, "literal-patch failed", e)
      Messages.LiteralPatchResponse(ok = false, message = e.message ?: e.javaClass.simpleName)
    }
  }

  /**
   * Whether `<ownerInternalName>.<fieldName>` is declared on the install-time class, via the app
   * class loader. No superclass walk: AAPT `R$*` classes are leaves, and a local check cannot pass
   * by matching an unrelated supertype field. Used by [handleReload]'s pre-flight to catch a
   * resource added since install. A missing class, a missing field or a linkage error all answer
   * `false`; a spurious reject only costs a reinstall.
   */
  private fun artHasField(ownerInternalName: String, fieldName: String): Boolean = try {
    val binary = ownerInternalName.replace('/', '.')
    val klass = Class.forName(binary, false, classLoader)
    klass.getDeclaredField(fieldName)
    true
  } catch (_: ClassNotFoundException) {
    false
  } catch (_: NoSuchFieldException) {
    false
  } catch (_: LinkageError) {
    false
  }
}

/**
 * The open windows that need [StackInterpreter.composeStaticArgsAreVoid]: one per reload until its
 * settle, one per literal patch until its drain. The flag stays on while any is open, so one window
 * closing cannot end another (a literal patch inside a code-token reload would otherwise switch the
 * repair off before that reload's recompose ran).
 */
internal class StaticArgVoidWindows(private val setFlag: (Boolean) -> Unit) {
  private var open = 0

  @Synchronized
  fun open() {
    open += 1
    setFlag(true)
  }

  @Synchronized
  fun close() {
    open = (open - 1).coerceAtLeast(0)
    setFlag(open > 0)
  }
}
