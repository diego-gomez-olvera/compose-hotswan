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

import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import java.util.concurrent.ConcurrentHashMap

/**
 * Host-side reload cache with daemon lifetime, exposed as a configuration-cache-safe `BuildService`.
 *
 * Every `:module:hotReload<V>` push would otherwise spawn two `adb` processes that are almost always
 * redundant across reloads in the same Gradle daemon:
 *  - `adb shell run-as <appId> cat files/hotswan_v2_port` (server port discovery): the port only changes
 *    when the app process restarts (`HotSwanV2Server` re-scans on boot);
 *  - `adb forward tcp:<p> tcp:<p>`: a forward persists for the adb server's lifetime.
 *
 * A `BuildService` instance is not daemon-scoped: `registerIfAbsent` means "absent from this build",
 * and every hot reload is its own Gradle invocation, so instance fields would be empty on every save.
 * The state therefore lives in the JVM static [DaemonState], and this service is only the handle to it.
 * The configuration cache cannot own a map captured at configuration time, but a static read at
 * execution time is not a configuration-cache problem. Memoized:
 *  - [discoveredPort] keyed by `"<appId>|<serial>"`: skips `run-as` discovery on a hit;
 *  - [establishedForwards] keyed by `"<serial>:<port>"`: skips re-issuing `adb forward`;
 *  - [refusals]: what the running app refused, keyed to the app process that refused it. It is a claim
 *    about a live process that must not outlive the daemon that observed it, and losing it costs one
 *    push of redundant work. See [refusedFingerprints] for why a refusal is not recorded as delivered.
 *
 * Self-heal: the cache only speeds up the unchanged discover/forward/connect logic. When the socket
 * connect fails (the app restarted on a different port, or the adb server restarted and dropped every
 * forward), [HotReloadTask.push] calls [invalidate] for that `(appId, serial)`, so the next push
 * rediscovers and re-forwards from cold. A stale entry never persists past one failed attempt.
 *
 * All state is in plain concurrent collections and the operations are pure, so the decision logic is
 * unit-tested directly in `HotReloadSessionCacheTest`.
 */

public abstract class HotReloadSessionCache : BuildService<BuildServiceParameters.None> {

  /** `"<appId>|<serial>"` to the discovered device server port. Lives in [DaemonState]. */
  private val discoveredPort get() = DaemonState.discoveredPort

  /** `"<serial>:<port>"` for every forward already issued in this daemon. */
  private val establishedForwards get() = DaemonState.establishedForwards

  /**
   * What the app refused, remembered against the process that refused it. One record per
   * `(appId, serial)`; see [RefusalRecord] and [refusedFingerprints]. Immutable snapshots are swapped
   * under [ConcurrentHashMap.compute], so a reader never sees a half-updated map and two `hotReload`
   * tasks pushing to the same app in one build cannot lose an update.
   */
  private val refusals get() = DaemonState.refusals

  /**
   * The refusals of one app process. [sessionId] is `Messages.Heartbeat.sessionId`, a fresh UUID per app
   * process, and [fingerprints] maps a refused class's internal name to the SHA-256 of the exact bytes
   * that were refused.
   *
   * [reArmed] holds the names that must not go quiet again in this process (see [recordPushOutcome]).
   * The two are disjoint: a name enters [reArmed] and leaves [fingerprints] in the same update, so
   * [refusedFingerprints] never offers a re-armed class to the thinning.
   */
  internal class RefusalRecord(
    val sessionId: String,
    val fingerprints: Map<String, String>,
    val reArmed: Set<String>,
  )

  /**
   * Drops every memo. Test only: [DaemonState] is a JVM static, so in a test JVM one test's writes would
   * be visible to the next. Tests call this in `@Before` to start from a fresh daemon's cold state.
   * Production code must use [invalidate], which is scoped to one `(appId, serial)`.
   */
  internal fun resetForTesting(): Unit = resetHotReloadDaemonStateForTesting()

  private fun portKey(appId: String, serial: String): String = "$appId|$serial"
  private fun forwardKey(serial: String, port: Int): String = "$serial:$port"

  /** The cached server port for this `(appId, serial)`, or `null` on a miss (discover it). */
  public fun cachedPort(appId: String, serial: String): Int? = discoveredPort[portKey(appId, serial)]

  /** Memoize a freshly discovered port for this `(appId, serial)`. */
  public fun putPort(appId: String, serial: String, port: Int) {
    discoveredPort[portKey(appId, serial)] = port
  }

  /** True iff `adb forward` for this `(serial, port)` was already issued in this daemon. */
  public fun isForwarded(serial: String, port: Int): Boolean =
    forwardKey(serial, port) in establishedForwards

  /** Records that `adb forward tcp:<port> tcp:<port>` was issued, so it is not re-issued. */
  public fun markForwarded(serial: String, port: Int) {
    establishedForwards += forwardKey(serial, port)
  }

  /**
   * The classes this app process has already refused, with the bytes it refused.
   *
   * `internalName` to `sha256(bytes)`. Empty whenever nothing can be proven: an unknown [sessionId]
   * (`null`/blank, the pusher could not probe the app) or a record written against a different app
   * process. Empty means "assume nothing, send everything", the same fail-safe direction as the
   * delivered-record filter, so a reinstall (a new process with a new session id) is never starved of
   * classes it can now take.
   *
   * This is a separate record from the delivered fingerprint on purpose. A refused class must not be
   * promoted into the committed emitted fingerprint: that record means "the app holds these bytes", so
   * the next build would consider the class unchanged and the edit would be lost silently (see
   * `HotReloadTask.promotePendingFingerprints`). The opposite fact, "the app was offered these exact
   * bytes and refused them", is what stops identical bytes being re-sent and re-refused on every save.
   *
   * Memory only, with daemon lifetime: losing it costs one re-sent (and re-refused) push, never a dropped
   * edit.
   *
   * Re-armed refusals (see [recordPushOutcome]) are excluded, so the thinning can never silence them.
   */
  public fun refusedFingerprints(appId: String, serial: String, sessionId: String?): Map<String, String> {
    if (sessionId.isNullOrBlank()) return emptyMap()
    val record = refusals[portKey(appId, serial)] ?: return emptyMap()
    return if (record.sessionId == sessionId) record.fingerprints else emptyMap()
  }

  /**
   * Reconciles the refusal record with what one push learned.
   *
   * [refused] are the classes the reply named as refused, keyed to the SHA-256 of the refused bytes;
   * [delivered] is every class the push carried. Three rules:
   *
   * 1. Record [refused]. DEX-resident classes (`$$serializer`s, a `BroadcastReceiver`, DI contributions)
   *    ride every gather, because a refused class's committed fingerprint is never promoted. Recording
   *    the refusal makes it reported once instead of on every save.
   *
   * 2. Drop every [delivered] class that was not refused this time, so a stale entry cannot outlive the
   *    refusal. Otherwise a class refused at bytes `b1`, then re-pushed and applied at `b2`, would still
   *    be "refused at `b1`", and reverting the edit back to `b1` would be silently withheld. This is also
   *    the only way out of rule 3.
   *
   * 3. Re-arm a refusal whose bytes changed while this process was alive. Without this, a mixed push
   *    hides an edit: one save edits `Flags.kt` (whose DEX-resident `$$serializer` is refused) and a
   *    screen; the screen applies and the serializer is memoized. The next save leaves the serializer's
   *    bytes unchanged, so it is thinned and never mentioned again while the app stays stale with
   *    respect to `Flags.kt`.
   *
   *    The discriminator is a different digest for the same internal name, offered to the same app
   *    process. Compiled bytes change under a live app only through recompilation, so a refusal at new
   *    bytes is a refusal of an edit made during this app's lifetime, as opposed to a structural class
   *    that has ridden every push with the same digest. Such a name leaves [refusedFingerprints] for
   *    good: it keeps being offered, refused and reported until rule 2 clears it or the record dies with
   *    the process.
   *
   *    Both failure modes over-report. The first offer inside a process cannot be classified (there is
   *    no earlier digest), so an edit made before the first push is reported once by that push and not
   *    re-armed unless edited again. A structural class that recompiles non-deterministically re-arms
   *    and keeps being reported: one class per push and a visible warning, never a silence.
   *
   * A `null`/blank [sessionId] records nothing: the pusher could not prove which process answered (the
   * app restarted between probe and reply, or the runtime has no session id), and a claim that cannot
   * be attributed to a process must not be made.
   */
  public fun recordPushOutcome(
    appId: String,
    serial: String,
    sessionId: String?,
    refused: Map<String, String>,
    delivered: Collection<String>,
  ) {
    if (sessionId.isNullOrBlank()) return
    refusals.compute(portKey(appId, serial)) { _, prior ->
      // A record from a different app process describes a dead one: start from nothing.
      val known = prior?.takeIf { it.sessionId == sessionId }
      val quiet = LinkedHashMap<String, String>(known?.fingerprints.orEmpty())
      val reArmed = LinkedHashSet<String>(known?.reArmed.orEmpty())
      // Rule 2: carried and not refused, so the app took it; neither remembered nor re-armed.
      for (name in delivered) {
        if (name !in refused) {
          quiet.remove(name)
          reArmed.remove(name)
        }
      }
      for ((name, digest) in refused) {
        // Rule 3: once re-armed it stays re-armed, even if its bytes stop changing; a digest different
        // from the one this process already refused is what arms it.
        val priorDigest = known?.fingerprints?.get(name)
        if (name in reArmed || (priorDigest != null && priorDigest != digest)) {
          reArmed += name
          quiet.remove(name)
        } else {
          quiet[name] = digest
        }
      }
      RefusalRecord(sessionId, quiet, reArmed)
    }
  }

  /**
   * Self-heal on connect failure. Evicts the cached port for `(appId, serial)`, any established forward
   * for that port, and the forward for [hadPort] (the port actually tried, which can differ after a stale
   * cache hit). The next push rediscovers and re-forwards. A no-op for absent entries.
   *
   * The refusal record goes too. It is already session-gated, but a connect failure is evidence that the
   * process it describes is gone, and nothing cached survives that. Being wrong costs one push that
   * re-sends classes the app will refuse again.
   */
  public fun invalidate(appId: String, serial: String, hadPort: Int?) {
    val staleCachedPort = discoveredPort.remove(portKey(appId, serial))
    staleCachedPort?.let { establishedForwards.remove(forwardKey(serial, it)) }
    hadPort?.let { establishedForwards.remove(forwardKey(serial, it)) }
    refusals.remove(portKey(appId, serial))
  }
}

/**
 * The state [HotReloadSessionCache] exposes, held where it survives between builds.
 *
 * A JVM static, so it lives as long as its class loader. Gradle caches the buildscript classpath's loader
 * in the daemon, so this survives build after build and is reset by a daemon stop or a plugin version
 * change, both of which should reset it. It is never touched at configuration time, so it raises no
 * configuration-cache concern.
 */
private object DaemonState {
  val discoveredPort = ConcurrentHashMap<String, Int>()
  val establishedForwards: MutableSet<String> =
    java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
  val refusals = ConcurrentHashMap<String, HotReloadSessionCache.RefusalRecord>()

  /** `"<udid>\u0000<bundleId>"` to the last proven app data-container path. See [takeIosAppContainerMemo]. */
  val iosAppContainers = ConcurrentHashMap<String, IosAppContainerMemo>()

  /** `"<udid>\u0000<bundleId>"` to the installed app's image as a spawn last named it. See [iosAppImageMemoOrNull]. */
  val iosAppImages = ConcurrentHashMap<String, IosAppImageMemo>()

  /** `"<documents path>"` to the op-stream blocks this host installed there. See [readIosInstalledBlocks]. */
  val iosInstalledBlocks = ConcurrentHashMap<String, IosInstalledBlockMemo>()

  /** `"<documents path>"` to what the last ledger read of that app process saw. See [takeIosLateContainmentNote]. */
  val iosLedgerSeen = ConcurrentHashMap<String, IosLedgerSeen>()

  /** `"<delta task path>"` to what that task spent and produced. See [takeIosReloadDeltaStage]. */
  val iosDeltaStages = ConcurrentHashMap<String, IosDeltaStageRecord>()

  /**
   * `"<documents path>"` to the Mach-O image a warm restart put in front of the delta tier. See
   * [iosWarmRestartedImageOrNull].
   */
  val iosWarmRestartImages = ConcurrentHashMap<String, String>()

  /**
   * `"<delta task path>"` to the app data container(s) that task's delta would be loaded into: the
   * reverse direction of [iosDeltaStages], over the same key. See [takeIosDeltaTargetDocuments].
   */
  val iosDeltaTargets = ConcurrentHashMap<String, Set<String>>()
}

// ── The delta's cost, reported on the reload's own line ──────────────────────────────────────────
//
// The reload delta is produced by a separate Gradle task upstream of the reload task, so its time would
// otherwise vanish into the IDE's `upstream` segment ("everything Gradle did before the reload task
// ran"). Both tasks run in one build in one daemon, so the producer leaves the number in [DaemonState],
// where the reload task picks it up (a `BuildService` field would not survive).

/**
 * What one reload-delta build spent, what it produced, and what it carries.
 *
 * [producedBytes] is `null` when the task ran and produced nothing; without that distinction `delta=3`
 * would read as "a delta was built in 3 ms" (the same absent-versus-zero rule as [IosStageClock]).
 *
 * [installedDecls] travels on this record, written by the task that ran `konanc`, so the coverage check
 * in [iosDeltaRouteFor] reads the carried set from the producer. A separate call-site argument could be
 * re-derived from the candidate and turn the check into `modified ⊆ modified`.
 *
 * The set is the requested one: [HotSwanIosReloadDeltaTask.buildDelta] reads the `-PhotswanIosDeltaDecls`
 * request before `konanc` starts. `DeltaInstallEntryInjector` can still drop keys it cannot carry (one it
 * cannot adapt, one two composables share, one over the arity ceiling, one that escapes a reference),
 * reporting each as a `STRONG_WARNING` (`reload delta cannot carry ...`), but that count reaches no file
 * the host reads; see [iosDeltaRouteFor] for what the host catches instead. Closing the gap needs a
 * compiler-written sidecar with its own freshness witness, like `op-stream-adapter-subjects.json`.
 *
 * @property installedDecls the subject keys the image was asked to install; empty whenever [producedBytes]
 *   is `null`, so a record never names declarations it has no image for. Empty by default, so a record
 *   built without it fails closed (no carried set, no ship).
 */
internal data class IosDeltaStageRecord(
  val millis: Long,
  val producedBytes: Long?,
  val installedDecls: List<String> = emptyList(),
  /**
   * The `konanc` wall time inside [millis] (not in addition to it), or `null` when nobody measured it.
   * The upstream-task recorder below cannot observe it, so it records absent rather than a zero that
   * would read as "konanc was free".
   */
  val konanMillis: Long? = null,
)

/**
 * Records what [HotSwanIosReloadDeltaTask] spent, keyed by that task's Gradle path.
 *
 * The path (`:app:shared:hotswanIosReloadDeltaIosSimulatorArm64`) is unique per project and target, so a
 * parallel build of two modules cannot cross-attribute, and the reload task receives the same string at
 * the one site that creates the dependency edge ([InterpreterCompilerGradlePlugin.iosDeltaReloadGraphEdge]),
 * so producer and reader cannot drift apart.
 *
 * Recorded whether the delta was produced or refused, since a refusal still costs a task execution. A
 * blank key is ignored. [installedDecls] is forced empty when nothing was produced (see
 * [IosDeltaStageRecord]).
 */
internal fun recordIosReloadDeltaStage(
  taskPath: String,
  millis: Long,
  producedBytes: Long?,
  installedDecls: List<String> = emptyList(),
) {
  if (taskPath.isBlank()) return
  DaemonState.iosDeltaStages[taskPath] = IosDeltaStageRecord(
    millis = millis,
    producedBytes = producedBytes,
    installedDecls = if (producedBytes == null) emptyList() else installedDecls,
  )
}

/**
 * Consumes the record for [taskPath], like [takeIosAppContainerMemo].
 *
 * Consume-once is the safety argument: the daemon outlives the build, so a leftover record would be
 * reported again by the next reload, which may not have produced a delta at all. A null [taskPath] (the
 * flag is off, so no edge was wired) reads nothing.
 */
internal fun takeIosReloadDeltaStage(taskPath: String?): IosDeltaStageRecord? =
  taskPath?.takeIf { it.isNotBlank() }?.let { DaemonState.iosDeltaStages.remove(it) }

// ── What this host installed, and into which image ────────────────────────────────────────────────
//
// `HotSwanBlocks` has `install`/`installNative` and only a global `clear()`; an individually installed
// op-stream block cannot be removed. So the device's state is
//
//     device = install-time baseline + every block ever pushed into this app image
//
// while the fast-reload gate compares the freshly compiled manifest against the baseline alone. Undoing
// an edit would make the two agree, the gate would report `0 update(s)`, and the screen would keep the
// abandoned edit. This memo is the missing second term.
//
// It is the fallback. The app itself is asked first ([pollIosInstalledBlocks], the `0x13` stats frame),
// because a device count is true regardless of which host, daemon or session installed the blocks. This
// memo names the declarations, and still answers when the app's runtime is too old for `0x13`.

/**
 * The decl keys this host installed into the app whose data container is the map key, and [imageId]: the
 * `image=` token of the Kotlin/Native image that owned the registry they went into, or null when the app
 * publishes none.
 *
 * A reload image is a complete second Kotlin world with its own `HotSwanBlocks` (see the runtime's
 * `HotSwanImageIdentity`), so a memo taken against image A says nothing about image B.
 * [readIosInstalledBlocks] refuses to answer across an image change, and the device's own zero retires
 * the record when a process restarts under the same token.
 */
internal class IosInstalledBlockMemo(
  val imageId: String?,
  val declKeys: Set<String>,
  /**
   * The session half, see [IosSessionInstalls]. `null` whenever the last proof point could not produce
   * one. This half is only read to let a reload do less, so an unprovable record must read as "nothing is
   * known", never as "nothing changed".
   */
  val session: IosSessionInstalls? = null,
)

/**
 * What this app process runs on top of its compiled build, and at which source: the second term of
 * `device = install-time baseline + every block ever pushed`, in a form that lets a reload subtract
 * instead of only refuse.
 *
 * [IosInstalledBlockMemo.declKeys] answers "is the device running something this build is not
 * sending?", a refusal where over-recording costs one slow reload. Reading it the other way (to let a
 * delta skip a declaration) would turn every over-record into a stale screen, so this record carries
 * what that question needs:
 *
 *  - [fingerprints]: `declKey` to the fingerprint as installed. "Already live" is only true at a source:
 *    edit `CardTag`, install it, edit it again, and a key-only record would vouch for the first version.
 *    A key is subtractable only while the compiled manifest's fingerprint still equals the installed one.
 *  - [containerStamp]: the app's launch stamp, the mtime of `Documents/` [HOTSWAN_CONTAINER_MARKER_NAME].
 *    The cold-launch reset deletes that marker and the hosting container recreates it in `viewDidLoad`
 *    (`HotSwanReloadContainer`), which a reload never re-runs, so the stamp moves on every relaunch and
 *    nothing else. A delta install lives as long as the process, so a relaunch must discard the record.
 *  - [revertedCount]: the device's cumulative revert counter at install time. `HotSwanBlocks` can discard
 *    an installed block when a later recomposition finds the slot shape diverging, possibly several saves
 *    after the push (an off-screen composable recomposed later). Ignoring it would vouch for what the
 *    device already discarded.
 *  - [imageId]: a warm restart puts a different Kotlin world with its own `HotSwanBlocks` in front of the
 *    app, so a record taken against image A says nothing about image B.
 *
 * [carriedAdditions] is `declKey` to fingerprint for every declaration a delta added (carried in its own
 * image, absent from the last full build). An addition has no reload site of its own; its callers are the
 * bodies this record vouches for, bound to the copy that image carried. So when an addition's source
 * moves, those callers are live at their own source but still wrong, and [iosSessionLiveDecls] must
 * vouch for nothing.
 *
 * Written only from a proof point where the device attested the install and answered its health ledger;
 * [iosSessionInstallsOrNull] refuses to build one from anything less.
 */
internal class IosSessionInstalls(
  val imageId: String,
  val containerStamp: Long,
  val revertedCount: Long,
  val fingerprints: Map<String, String>,
  val carriedAdditions: Map<String, String> = emptyMap(),
  /**
   * `declKey` to `iosLiteralReadsDigest` for every declaration an instant push installed: the literal keys
   * its stream reads, which a fingerprint does not see (they are offsets). A key a later delta re-installs
   * leaves this map, since its compiled body reads no interpreted key.
   */
  val literalReads: Map<String, String> = emptyMap(),
)

/**
 * What this host believes it installed into the app at [documentsPath], for [imageId].
 *
 * Empty on a miss and across an image change: two present and different tokens prove that the registry
 * these keys went into is not the one answering now. If either token is absent the keys are returned.
 * This is deliberately the opposite split from `iosImageMismatchOrNull`: an unnecessary answer costs one
 * slow but correct reload, while a missing one costs a silently stale screen.
 *
 * Not a `take`, unlike [takeIosAppContainerMemo]: forgetting costs correctness, so the record is dropped
 * only where something proves it spent. [forgetIosInstalledBlocks] is called at the refusal it causes
 * (whose remedy, the full reload, leaves a fresh image with an empty registry) and wherever the app
 * reports an empty registry. The zero-update branch also drops it, but only after establishing that the
 * pass means "nothing is installed" rather than "this task is not accountable for what is"; dropping it
 * unconditionally would let one module's save erase another module's evidence.
 *
 * Scoped to the app, not the module, so callers must not diff the raw result against their own changed
 * set. Every module's task reloads the same container, and a task only sees its own module and its
 * transitive dependencies. `pushOpStreamReloadOverSocket` intersects the result with the keys its
 * manifests declare (`accountableInstalls`) before comparing; otherwise an upstream module's ordinary edit
 * would read as a revert of a downstream one.
 */
internal fun readIosInstalledBlocks(documentsPath: String, imageId: String?): Set<String> {
  val memo = DaemonState.iosInstalledBlocks[documentsPath] ?: return emptySet()
  if (memo.imageId != null && imageId != null && memo.imageId != imageId) return emptySet()
  return memo.declKeys
}

/**
 * Records decl keys the device answered `Ok` for. The only writer, called only from a proof point.
 *
 * Unions with what is remembered, as the device does: `install` overwrites one key and leaves every other
 * block in place. A record taken against a different image starts over (see [IosInstalledBlockMemo]).
 * Blank paths and empty key sets are ignored.
 */
internal fun keepIosInstalledBlocks(
  documentsPath: String,
  imageId: String?,
  declKeys: Set<String>,
  /**
   * The session half of the same proof, or `null` when this proof point could not establish one (an
   * unidentifiable image, no container marker, a device that did not answer its health ledger).
   *
   * `null` drops the remembered session half rather than leaving it beside a newer key set: the keys just
   * installed would be missing from a record a later reload may subtract from, so the record would
   * under-describe what the device runs. The key set is unaffected, so refusals keep every key.
   */
  session: IosSessionInstalls? = null,
) {
  if (documentsPath.isBlank() || declKeys.isEmpty()) return
  DaemonState.iosInstalledBlocks.compute(documentsPath) { _, previous ->
    val superseded = previous?.imageId != null && imageId != null && previous.imageId != imageId
    val carried = if (previous == null || superseded) emptySet() else previous.declKeys
    IosInstalledBlockMemo(
      imageId = imageId,
      declKeys = LinkedHashSet(carried).apply { addAll(declKeys) },
      // Merged only across proofs taken against the same image, the same app launch and the same revert
      // generation; anything else starts over. `install` overwrites one key and leaves the rest, which is
      // a map merge, but only within one Kotlin world, one process, and a stretch in which the device did
      // not discard anything the earlier entries claim.
      //
      // The revert term keeps the merge from hiding a revert. [iosSessionLiveDecls] refuses to subtract
      // once `revertedCount` has moved, but only when reading. A revert that lands between the gate
      // computing `alreadyLive` and the delta's `shippedAtUnixMs` (taken after `konanc`) is invisible to
      // `iosHealthVerdict` and to `HotSwanDeltaPoll.settleWatchedInstall` (which only watches the keys
      // this delta wrote). Merging the new count beside the old keys would make them agree from then on,
      // and every later save would subtract a declaration the device had thrown away. Starting over is
      // cheap: the refusal half ([IosInstalledBlockMemo.declKeys]) keeps its evidence, and the next save
      // only carries keys it might not have needed.
      session = session?.let { fresh ->
        val continues = previous?.session != null &&
          previous.session.imageId == fresh.imageId &&
          previous.session.containerStamp == fresh.containerStamp &&
          previous.session.revertedCount == fresh.revertedCount
        if (continues) {
          IosSessionInstalls(
            imageId = fresh.imageId,
            containerStamp = fresh.containerStamp,
            revertedCount = fresh.revertedCount,
            fingerprints = LinkedHashMap(previous.session.fingerprints).apply {
              putAll(fresh.fingerprints)
            },
            carriedAdditions = LinkedHashMap(previous.session.carriedAdditions).apply {
              putAll(fresh.carriedAdditions)
            },
            // A key the fresh proof installed takes the fresh answer, absent included: a delta over a stream is compiled.
            literalReads = LinkedHashMap(previous.session.literalReads).apply {
              keys.removeAll(fresh.fingerprints.keys)
              putAll(fresh.literalReads)
            },
          )
        } else {
          fresh
        }
      },
    )
  }
}

/**
 * What this host can prove the app at [documentsPath] already runs, as the raw record.
 *
 * Unfiltered, unlike [readIosInstalledBlocks]: every admission test (image, launch stamp, revert counter,
 * per-key fingerprint) lives in the pure decision [iosSessionLiveDecls], so the whole "may a reload do
 * less?" argument is testable in one place.
 */
internal fun readIosSessionInstalls(documentsPath: String): IosSessionInstalls? =
  DaemonState.iosInstalledBlocks[documentsPath]?.session

/**
 * Retires [declKeys] from the record because the device confirmed they run their compiled bodies again.
 *
 * The narrow sibling of [forgetIosInstalledBlocks]: an uninstall removes exactly these blocks, so only
 * these keys leave the refusal half and the session half. Left in the session half, a later edit back to
 * the body a key was installed at would read as "already live" and be withheld from the push that has to
 * restore it.
 */
internal fun forgetIosUninstalledBlocks(documentsPath: String, declKeys: Set<String>) {
  if (documentsPath.isBlank() || declKeys.isEmpty()) return
  DaemonState.iosInstalledBlocks.computeIfPresent(documentsPath) { _, memo ->
    val session = memo.session?.let {
      IosSessionInstalls(
        it.imageId,
        it.containerStamp,
        it.revertedCount,
        it.fingerprints - declKeys,
        it.carriedAdditions,
        it.literalReads - declKeys,
      )
    }
    IosInstalledBlockMemo(imageId = memo.imageId, declKeys = memo.declKeys - declKeys, session = session)
  }
}

/**
 * Drops the record for [documentsPath]. This self-heal is why a stale record costs at most one reload.
 */
internal fun forgetIosInstalledBlocks(documentsPath: String) {
  DaemonState.iosInstalledBlocks.remove(documentsPath)
}

// ── The warm restart that turns the delta tier off ────────────────────────────────────────────────
//
// `HotSwanReloadContainer` latches `warmRestarted = true` once a delivered `.framework` is embedded, and
// `HotSwanDeltaPoll.judge` then answers `delta-superseded` to every delta for the rest of the process: a
// warm-restart framework is a separate Kotlin world, while a delta binds into the shared dynamic-cache one
// and would install into a registry nothing renders. Building, publishing and waiting for `deltaack` on
// every save after that is pure loss.
//
// The key is the image that is answering, not a flag. At the start of every reload the host can cheaply
// read the `image=` line of `<Documents>/hotswan_v2_port`. After a warm restart the swapped-in image
// rewrites it with its own `0x<hash>@<mach-o file name>` token (last writer wins; see the runtime's
// `HotSwanImageIdentity`), and the Mach-O file name is the `<base>` this host chose for the framework it
// delivered. So "has this process warm-restarted?" becomes "is the answering image one we delivered?",
// which needs no invalidation rule: after a relaunch the app's own image rewrites the port file and the
// answer is `false`.
//
// A flag would need an invalidation rule, and every candidate fails: the container marker and both ack
// files are cleared by the cold-launch reset (so they cannot be read before it), and the ack files' image
// token is the base image's, which does not move on a warm restart.

/**
 * Remembers that [image] is a Kotlin world a delta cannot reach, for the app whose data container is
 * [documentsPath].
 *
 * Two writers, both recording facts:
 *  1. a framework delivery this host proved consumed (the container writes `IosDeliveryProof.Consumed`
 *     right after the embed that latches `warmRestarted`), recording the `<base>` name the swapped-in
 *     image will report;
 *  2. a `delta-superseded` ack, recording the port file's own token. This also covers a warm restart
 *     this daemon did not perform, such as a full reload fired by the IDE plugin.
 *
 * One slot per container, last writer wins: only the newest delivered framework can be the answering
 * image, and (2) always names the image answering now. A stale slot cannot cause a wrong refusal, because
 * the check compares against the live port file and a slot naming an image no longer in front never
 * matches.
 */
internal fun keepIosWarmRestartedImage(documentsPath: String, image: String?) {
  val named = image?.trim()?.takeIf { it.isNotEmpty() } ?: return
  if (documentsPath.isBlank()) return
  DaemonState.iosWarmRestartImages[documentsPath] = named
}

/**
 * The image in front of the delta tier at [documentsPath], or `null` when nothing says there is one (a
 * delta may still be shipped).
 *
 * [liveImageId] is the port file's `image=` token as of this reload (`0x<hash>@<mach-o file name>`), so
 * the answer is about the process answering now. It is matched against the remembered value both whole (a
 * token recorded from an ack) and by Mach-O file name (a `<base>` recorded from a delivery), because the
 * two writers know the image by different halves of the same string.
 *
 * When this daemon remembers nothing (a restarted daemon, a full reload run by another process), the
 * container answers instead through its `consumed` delivery verdict written in this launch.
 *
 * `null` when there is no live token or neither witness names it. A runtime that publishes no `image=`
 * line cannot answer, so such a project keeps paying the ack: a speed cost, not a correctness one.
 */
internal fun iosWarmRestartedImageOrNull(documentsPath: String, liveImageId: String?): String? {
  val live = liveImageId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
  val known = DaemonState.iosWarmRestartImages[documentsPath]
  if (known != null && (known == live || known == live.substringAfterLast('@'))) return live
  // The same fact read from the device, which a Gradle daemon restart cannot lose. The container latches
  // `warmRestarted` on the embed that writes its `consumed` verdict (`<Documents>/`[HOTSWAN_CONTAINER_ACK_NAME]),
  // and a verdict file no older than the container marker (recreated by every cold launch) was written in
  // this launch: two device file mtimes, no host clock. The delivered framework's presence cannot serve as
  // the witness, because the container deletes every delivery right after loading it
  // (`hotSwanReclaimDelivery`). An ack from an earlier launch is older than its marker.
  if (!iosLatchFromDeviceEnabled()) return null
  val documents = java.io.File(documentsPath)
  val launch = iosContainerLaunchStamp(documents)
  if (launch <= 0L) return null
  val ackFile = java.io.File(documents, HOTSWAN_CONTAINER_ACK_NAME)
  val ack = ackFile.takeIf { it.isFile }?.let { runCatching { parseDeliveryAck(it.readText()) }.getOrNull() }
    ?: return null
  return live.takeIf { ack.verdict == IosDeliveryVerdict.CONSUMED && ackFile.lastModified() >= launch }
}

/** Kill switch: `-Dhotswan.test.iosLatchFromDevice=false` reads the latch from the daemon's record alone. */
internal fun iosLatchFromDeviceEnabled(): Boolean = System.getProperty("hotswan.test.iosLatchFromDevice") != "false"

// ── Skip building a delta the warm-restart refusal has already decided against ─────────────────────
//
// Without this, every save after a warm restart still builds the delta (several seconds of `konanc`)
// until the app is relaunched, only for the reload to refuse it.
//
// The producer cannot see the device: `HotSwanIosReloadDeltaTask` runs upstream of the reload task and
// knows nothing about a simulator, container or image. A host latch without a sound invalidation rule
// could take the tier offline permanently, so this is deliberately not a latch:
//
//  - what crosses the build boundary is a path, never a verdict: the app data container(s) the last
//    reload of this delta task's reload leg targeted, which only the reload task knows;
//  - the verdict is re-derived live by the consumer from the same fact the reload's warm-restart refusal
//    uses one task later: the port file's `image=` token, matched by [iosWarmRestartedImageOrNull]. A
//    relaunched app rewrites that file, so the remedy the refusal prescribes needs no invalidation rule;
//  - the record is consumed on read, so even a stale path can mislead at most one build;
//  - every uncertainty answers "build" ([iosDeltaSupersededRefusal]). Wasted seconds are recoverable;
//    silently never producing a delta again is not.

/**
 * Remembers which app container(s) the delta of this reload leg would be loaded into, keyed by the delta
 * task's Gradle path (the same key as [recordIosReloadDeltaStage], handed to both sides from
 * [InterpreterCompilerGradlePlugin.iosDeltaReloadGraphEdge]). The two records travel in opposite
 * directions over the same key: the delta task states what it built, the reload task what it was built for.
 *
 * A blank key (the flag is off, or this is the full leg, which never gets the edge) or a blank path records
 * nothing, so without `-PhotswanIosDynamicCache` this is never written.
 *
 * A union, not a slot: the IDE passes every selected simulator as one comma-separated `-PhotswanIosUdid`
 * and the reload task resolves a container per simulator, so a single slot would let the last one decide
 * for all. [iosDeltaSupersededRefusal] refuses only when every remembered container is superseded. Growth
 * is bounded by the containers one daemon reloads and by consume-on-read; accumulating can only add
 * targets, which only moves the answer towards "build".
 */
internal fun keepIosDeltaTargetDocuments(deltaTaskPath: String?, documentsPath: String) {
  val key = deltaTaskPath?.trim()?.takeIf { it.isNotEmpty() } ?: return
  val path = documentsPath.trim().takeIf { it.isNotEmpty() } ?: return
  DaemonState.iosDeltaTargets.compute(key) { _, previous ->
    if (previous == null) setOf(path) else LinkedHashSet(previous).apply { add(path) }
  }
}

/**
 * Consumes the containers a delta built by [deltaTaskPath] would be loaded into, like
 * [takeIosReloadDeltaStage] and [takeIosAppContainerMemo].
 *
 * The daemon outlives the build, so a leftover record would be trusted by a later build whose reload may
 * target another simulator. Consuming bounds that to one build, and the caller's live re-check bounds
 * what it can conclude. Empty on a miss, which means "build".
 */
internal fun takeIosDeltaTargetDocuments(deltaTaskPath: String): Set<String> =
  deltaTaskPath.takeIf { it.isNotBlank() }?.let { DaemonState.iosDeltaTargets.remove(it) }.orEmpty()

/**
 * Why this reload should not spend seconds building a delta nothing can load, or `null` to build it.
 *
 * Pure: [warmRestartedImageOf] is [iosWarmRestartedImageOrNull] over one container's live port file, the
 * same check the reload's warm-restart refusal makes one task later; this function only quantifies over
 * the targets.
 *
 * It fails towards building in every direction:
 *  - no targets (no reload has run in this daemon, the reload task never reached a container, another
 *    daemon, `-x`, a first build): build;
 *  - any target whose live port file is absent, unreadable, imageless, or names an image this host never
 *    delivered (the relaunched app, which is the refusal's own remedy): build;
 *  - one live simulator among several superseded ones: build.
 *
 * The only refusal is "every app this delta could be loaded into has already warm-restarted", which is
 * the device's own standing verdict (`HotSwanDeltaPoll.judge`, latched on
 * `HotSwanReloadContainer.warmRestarted`), confirmed against the live port file. Being wrong costs one
 * unaccelerated save; being wrong the other way costs a `konanc` run on every save of the session.
 */
internal fun iosDeltaSupersededRefusal(
  targetDocuments: Set<String>,
  warmRestartedImageOf: (String) -> String?,
): String? {
  if (targetDocuments.isEmpty()) return null
  val images = ArrayList<String>(targetDocuments.size)
  for (documents in targetDocuments) {
    images += warmRestartedImageOf(documents) ?: return null
  }
  return "the app it would be loaded into has already warm-restarted onto a delivered framework " +
    "(${namedOrSummarised(images)}), which is a different Kotlin world a delta cannot reach — so building " +
    "one would cost seconds the device has already decided to refuse. Restart the app to go back to the " +
    "in-place reload path. The reload takes the full leg, which applies every change."
}

/**
 * [iosDeltaSupersededRefusal] against the daemon's records and the live port files.
 *
 * Consumes the record first and unconditionally, before any other refusal can short-circuit it, so the
 * "at most one build" bound holds regardless of the caller's order of checks.
 *
 * `getOrElse { null }` is fail-open here on purpose, unlike the freshness witness at [iosDeltaRouteFor]'s
 * call site. There, "I could not read your inputs" must not ship an image onto a device; here, "I could
 * not read the port file" must not withhold an accelerator the reload re-checks one task later. Nothing
 * downstream trusts this decision, so the worst outcome of a throw is a delta that is built and then
 * refused.
 *
 * [warmRestartedImageOf] is injectable so the decision is unit-tested without filesystem or daemon state.
 */
internal fun iosDeltaSupersededRefusalFor(
  deltaTaskPath: String,
  warmRestartedImageOf: (String) -> String? = { documents ->
    iosWarmRestartedImageOrNull(documents, iosPortFileImageOrNull(java.io.File(documents)))
  },
): String? {
  val targets = runCatching { takeIosDeltaTargetDocuments(deltaTaskPath) }.getOrElse { return null }
  return runCatching { iosDeltaSupersededRefusal(targets, warmRestartedImageOf) }.getOrElse { null }
}

// ── The `get_app_container` memo ──────────────────────────────────────────────────────────────────
//
// `xcrun simctl get_app_container <udid> <bundleId> data` is one process spawn per simulator per reload,
// a noticeable share of an iOS save, for a path that only changes when the app is reinstalled. This is
// the Gradle leg's twin of the IDE's per-save prep memo (`HotReloadService.iosContainerCache`), with the
// same hazard analysis.

/**
 * One remembered container lookup: [path] is what `get_app_container` answered and [spawnedAtUnixMs] the
 * wall clock of that spawn. Never refreshed by a later hit, so the entry lives at most
 * [IOS_APP_CONTAINER_MEMO_TTL_MS] past the last `simctl` process that named this path.
 */
internal class IosAppContainerMemo(val path: String, val spawnedAtUnixMs: Long)

/**
 * How long a remembered container path may be reused after the spawn that produced it.
 *
 * Mirrors the IDE's `IOS_CONTAINER_MEMO_TTL_MS` (30 s) for the same residual: a lingering data-container
 * directory would pass the on-disk check while naming a port file that may now belong to another app's
 * server. The window bounds the added staleness to seconds, and a burst of saves still costs one spawn.
 */
internal const val IOS_APP_CONTAINER_MEMO_TTL_MS: Long = 30_000L

private fun iosAppContainerKey(udid: String, bundleId: String): String = "$udid\u0000$bundleId"

/** The on-disk half of the admission test: `simctl uninstall` deletes the whole data container. */
internal fun iosContainerDocumentsExist(path: String): Boolean =
  path.isNotBlank() && java.io.File(path, "Documents").isDirectory

/**
 * The identity half of the admission test: does this container's port file name an image?
 *
 * See [keepIosAppContainerMemo] for why `false` costs the memo, not the reload. An absent container, an
 * absent or unreadable port file, and a missing or blank `image=` line are one answer: this container
 * publishes no identity, so nothing downstream could tell a push through it from a push into another app.
 */
internal fun iosContainerPortFileNamesImage(path: String): Boolean =
  path.isNotBlank() && iosPortFileImageOrNull(java.io.File(path, "Documents")) != null

/**
 * Consumes the remembered container path for `(udid, bundleId)`, or returns null (spawn `simctl`).
 *
 * `take`, not `get`, which is the whole invalidate-on-failure discipline: the memo is consumed by the
 * attempt that reads it and re-issued only by [keepIosAppContainerMemo], which the reload calls exactly
 * where the app has proven it answered through this container. Every other outcome (a refused fast
 * path, an unproven delivery, a shut-down simulator, an exception) leaves nothing behind without any exit
 * path having to evict. A stale path costs one attempt, never a silent wrong answer.
 *
 * A hit is also refused when:
 *  - `<path>/Documents` is no longer a directory. `simctl uninstall` deletes the data container and a
 *    reinstall creates a new one, so the hazard that actually occurs costs one `stat`;
 *  - more than [IOS_APP_CONTAINER_MEMO_TTL_MS] has passed since the spawn, for what the `stat` cannot see.
 *
 * A container whose port file names no image is never remembered in the first place (enforced at
 * admission in [keepIosAppContainerMemo], since refusing here would already have spent the spawn).
 *
 * [nowMs] and [containerIsLive] are injectable so the decision is unit-tested without clock or filesystem.
 */
internal fun takeIosAppContainerMemo(
  udid: String,
  bundleId: String,
  nowMs: Long = System.currentTimeMillis(),
  containerIsLive: (String) -> Boolean = ::iosContainerDocumentsExist,
): IosAppContainerMemo? {
  val memo = DaemonState.iosAppContainers.remove(iosAppContainerKey(udid, bundleId)) ?: return null
  if (nowMs - memo.spawnedAtUnixMs !in 0..IOS_APP_CONTAINER_MEMO_TTL_MS) return null
  if (!containerIsLive(memo.path)) return null
  return memo
}

/**
 * Re-issues the memo. The only writer, called only from a proof point.
 *
 * [spawnedAtUnixMs] is carried through from the resolution rather than restamped, so a proof extends
 * nothing: the TTL keeps counting from the last `simctl` spawn that named this path, like the IDE's memo.
 * A blank path is never remembered.
 *
 * Identity admission ([namesImage]): a push that reaches an app is checked against the image the
 * container's port file names (`iosImageMismatchOrNull`), and that check fails open when the file names
 * no image, so a runtime too old to publish its identity still reloads. Fail-open is only safe while the
 * port file belongs to the resolved app, which the `simctl` spawn guaranteed by failing (exit 149) on a
 * simulator that is not running. The memo removes that spawn, so a container remembered while its
 * simulator was booted and read after it shut down could name a port that another booted simulator's app
 * now holds (8601 is the first port every app scans), and the wrong app would answer `Ok`.
 *
 * So the memo refuses to remember what it could not verify later:
 *  - the refusal is at admission, never in [takeIosAppContainerMemo], where it would already have spent
 *    the spawn this memo exists to save;
 *  - failing closed only costs the slow path (the next reload spawns `get_app_container` again); it is
 *    not an error and must not be reported as one;
 *  - decisions made without the memo are untouched.
 *
 * Residual: admission reads the port file at the proof point, so an app that names an image now but not
 * on the next reload (an in-place downgrade to a runtime without identity) is believed once more, bounded
 * by [IOS_APP_CONTAINER_MEMO_TTL_MS]. The hazard itself needs a shut-down simulator, which rewrites nothing.
 *
 * [namesImage] is injectable so the decision is unit-tested without a filesystem.
 */
internal fun keepIosAppContainerMemo(
  udid: String,
  bundleId: String,
  path: String,
  spawnedAtUnixMs: Long,
  namesImage: (String) -> Boolean = ::iosContainerPortFileNamesImage,
) {
  if (path.isBlank()) return
  if (!namesImage(path)) return
  DaemonState.iosAppContainers[iosAppContainerKey(udid, bundleId)] =
    IosAppContainerMemo(path, spawnedAtUnixMs)
}

/** One answer of `simctl get_app_container <udid> <bundle> app`: the installed app's Mach-O and its mtime then. */
internal class IosAppImageMemo(val image: java.io.File, val linkedAtMs: Long)

/**
 * The installed app's image for `(udid, bundleId)` as a spawn last named it, or null (spawn `simctl`).
 *
 * The spawn costs about 100 ms and would run on every save (twice on a resident save: the baseline seed
 * and the image check). The answer only moves when the app is reinstalled, so a remembered image is
 * trusted only while it proves itself on disk ([iosAppImageMemoProves]); otherwise it is dropped and the
 * spawn runs. Unlike [takeIosAppContainerMemo] it needs no TTL, because its answer can be checked at read
 * time. Off with `-Dhotswan.test.iosAppImageMemo=false`.
 */
internal fun iosAppImageMemoOrNull(
  udid: String,
  bundleId: String,
  proves: (IosAppImageMemo) -> Boolean = ::iosAppImageMemoProves,
): IosAppImageMemo? {
  if (!iosAppImageMemoEnabled()) return null
  val key = iosAppContainerKey(udid, bundleId)
  val memo = DaemonState.iosAppImages[key] ?: return null
  if (proves(memo)) return memo
  DaemonState.iosAppImages.remove(key, memo)
  return null
}

/** Remembers what a spawn just named ([image] is the Mach-O `iosAppBundleImage` picked), with its current mtime. */
internal fun keepIosAppImageMemo(udid: String, bundleId: String, image: java.io.File) {
  if (!iosAppImageMemoEnabled()) return
  val linkedAt = image.lastModified().takeIf { it > 0L } ?: return
  DaemonState.iosAppImages[iosAppContainerKey(udid, bundleId)] = IosAppImageMemo(image, linkedAt)
}

/**
 * Whether a remembered image still names the installed app: it exists with the link time the spawn saw,
 * and its `.app` is the only one of that name under the simulator's `Bundle/Application`. A reinstall
 * relinks (new mtime) or replaces the bundle directory; if an old directory were left behind there would
 * be two bundles of that name, and this refuses rather than guess.
 */
internal fun iosAppImageMemoProves(memo: IosAppImageMemo): Boolean {
  if (!memo.image.isFile || memo.image.lastModified() != memo.linkedAtMs) return false
  val app = generateSequence(memo.image.parentFile) { it.parentFile }.firstOrNull { it.name.endsWith(".app") } ?: return false
  val applications = app.parentFile?.parentFile ?: return false
  return applications.listFiles().orEmpty().count { java.io.File(it, app.name).isDirectory } == 1
}

internal fun iosAppImageMemoEnabled(): Boolean = System.getProperty("hotswan.test.iosAppImageMemo") != "false"

/** What one ledger read of an app process saw: the process (its [launchStamp]) and its cumulative containments. */
internal data class IosLedgerSeen(val launchStamp: Long, val containedCount: Long)

internal fun iosLedgerSeenOrNull(documentsPath: String): IosLedgerSeen? = DaemonState.iosLedgerSeen[documentsPath]

internal fun keepIosLedgerSeen(documentsPath: String, seen: IosLedgerSeen) {
  DaemonState.iosLedgerSeen[documentsPath] = seen
}

/**
 * Cold-daemon reset for tests, top-level so a test can call it without owning a service.
 *
 * [DaemonState] survives between Gradle invocations by design, so it also survives between tests and
 * test classes in one JVM. Every test class that touches it must start from a fresh daemon's cold state,
 * or one class's leftovers become another's fixture.
 */
internal fun resetHotReloadDaemonStateForTesting() {
  DaemonState.discoveredPort.clear()
  DaemonState.establishedForwards.clear()
  DaemonState.refusals.clear()
  DaemonState.iosAppContainers.clear()
  DaemonState.iosAppImages.clear()
  DaemonState.iosLedgerSeen.clear()
  DaemonState.iosInstalledBlocks.clear()
  DaemonState.iosDeltaStages.clear()
  DaemonState.iosWarmRestartImages.clear()
  DaemonState.iosDeltaTargets.clear()
}
