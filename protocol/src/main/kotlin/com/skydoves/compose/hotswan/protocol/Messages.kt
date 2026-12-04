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
package com.skydoves.compose.hotswan.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Wire messages exchanged between the IDE/Gradle side and the on-device runtime.
 *
 * The `@Serializable` messages are JSON, read with `ignoreUnknownKeys = true` and written with
 * `encodeDefaults = true`, so a new field with a default is wire-additive: older readers ignore it and older
 * writers omit it. Such fields use a sentinel (`-1`, `""` or `null`) for "not reported", which consumers
 * must keep distinct from a real value.
 */
public object Messages {

  @Serializable
  public data class ReloadRequest(
    val dexBytes: ByteArray = ByteArray(0),
    val dexBytesBase64: String? = null,
    val classNames: List<String>,
    val groupKeys: List<Int> = emptyList(),
    val useStructuralRedefine: Boolean = false,
  ) {
    override fun equals(other: Any?): Boolean {
      if (this === other) return true
      if (other !is ReloadRequest) return false
      return dexBytes.contentEquals(other.dexBytes) &&
        dexBytesBase64 == other.dexBytesBase64 &&
        classNames == other.classNames &&
        groupKeys == other.groupKeys &&
        useStructuralRedefine == other.useStructuralRedefine
    }

    override fun hashCode(): Int {
      var result = dexBytes.contentHashCode()
      result = 31 * result + (dexBytesBase64?.hashCode() ?: 0)
      result = 31 * result + classNames.hashCode()
      result = 31 * result + groupKeys.hashCode()
      result = 31 * result + useStructuralRedefine.hashCode()
      return result
    }
  }

  @Serializable
  public data class ReloadResponse(
    val success: Boolean,
    val reloadedCount: Int = 0,
    val errorMessage: String? = null,
  )

  @Serializable
  public data class Heartbeat(
    val timestamp: Long = System.currentTimeMillis(),
    /**
     * Constant for the life of one app process and different in the next; only equality is meaningful.
     * `""` means the runtime does not report one.
     *
     * The pusher's "already delivered" record describes one process: after a reinstall, force-stop, crash
     * or OS kill the app starts again from the install-time DEX. The pusher therefore filters against its
     * record only when this id equals the one the record was stamped with; a different id, no id, or no
     * answer means nothing is dropped.
     */
    val sessionId: String = "",
    /**
     * The running process's `Context.packageName` (the installed `applicationId`, flavor and build-type
     * suffix included), or `""` when the runtime does not report one (an older runtime, or the desktop
     * shell).
     *
     * A port is not an identity: a `hotReload` task in a library module has no `applicationId` and targets
     * the default port, and the `<filesDir>/hotswan_v2_port` file survives process death, so it can name a
     * port another app has since taken. The pusher refuses to deliver when this value is not an
     * `applicationId` its own build produces. For `""` it must still deliver: an unprovable identity never
     * becomes a refusal.
     */
    val packageName: String = "",
    /**
     * The HotSwan version the app was built with ([Version.LIBRARY_VERSION] of its runtime). The pusher refuses to
     * deliver classes compiled by another HotSwan version: the two do not compile the app's code alike (2.2.0 renamed
     * nested sibling classes and typed `rememberSaveable`), and a push compiled for one cannot be applied to an app
     * built by the other.
     *
     * Unlike [packageName], `""` in an answered heartbeat is a verdict: every runtime since this field reports it, so
     * a runtime that omits it was built with an older HotSwan than any pusher that reads it.
     */
    val hotswanVersion: String = "",
  )

  /**
   * Pre-push query: "here is what I am about to send; which of it do you already hold?"
   *
   * JVM internal name → SHA-256 hex of the exact bytes the pusher would send (the digest
   * `EmittedClassFingerprint.hash` records, so both sides compare one function's output). A session's
   * first push carries the whole module and can be too large for the app, while the device already holds
   * most of those classes from its APK. The comparand is the content digest, never the name: a class held
   * under the same name with different bytes is the edit and must still be sent.
   */
  @Serializable
  public data class HeldClassQuery(
    val digests: Map<String, String> = emptyMap(),
  )

  /**
   * Reply to [HeldClassQuery]: the subset of [HeldClassQuery.digests] the device already holds at that
   * exact digest, i.e. the classes the pusher may skip. "Holds" means what the device would resolve for
   * that name (the last reload's bytes, else the APK baseline), so undoing an edit still pushes the
   * reverted bytes.
   *
   * A skip list on purpose: every failure of this exchange (an older runtime, a truncated or garbled
   * reply, an unreachable app, a timeout) degrades to the empty list, i.e. a full push, never a withheld
   * edit. [sessionId] is [Heartbeat.sessionId]; if it differs from the pusher's identity probe, or is
   * `""`, the pusher skips nothing.
   */
  @Serializable
  public data class HeldClassReply(
    val sessionId: String = "",
    val held: List<String> = emptyList(),
  )

  @Serializable
  public data class VersionResponse(
    val version: String,
  )

  @Serializable
  public data class ResourceReloadRequest(
    val resourceApkBase64: String,
    val sizeBytes: Int,
  )

  @Serializable
  public data class ResourceReloadResponse(
    val success: Boolean,
    val errorMessage: String? = null,
  )

  @Serializable
  public data class PostReloadStatus(
    val needsFullRebuild: Boolean = false,
  )

  @Serializable
  public data class InspectorTreeNode(
    val groupIndex: Int,
    val key: Int,
    val parentIndex: Int,
    val size: Int,
    val sourceInfo: String = "",
    val name: String = "",
    val recomposed: Boolean = false,
  )

  @Serializable
  public data class InspectorData(
    val compositionCount: Int,
    val totalGroups: Int,
    val nodes: List<InspectorTreeNode>,
    val timestamp: Long = System.currentTimeMillis(),
  )

  /**
   * A node in the Compose semantics tree (the accessibility / UI-interaction view of the
   * composition). Unlike [InspectorTreeNode] (slot-table structure), this carries what an
   * agent needs to target and act on the UI: labels, testTag, screen bounds, and actions.
   * Flat list joined by [parentId]; [id] is the stable SemanticsNode id used as a target.
   */
  @Serializable
  public data class SemanticsTreeNode(
    val id: Int,
    val parentId: Int,
    val text: String = "",
    val contentDescription: String = "",
    val testTag: String = "",
    val role: String = "",
    /** Screen-space bounds in pixels: [left, top, right, bottom]. Empty if unavailable. */
    val bounds: List<Int> = emptyList(),
    /** Available semantics actions, e.g. ["OnClick", "OnLongClick", "ScrollBy", "SetText", "ScrollToIndex"]. */
    val actions: List<String> = emptyList(),
  )

  @Serializable
  public data class SemanticsTreeData(
    val nodeCount: Int,
    val nodes: List<SemanticsTreeNode>,
    val timestamp: Long = System.currentTimeMillis(),
  )

  /**
   * Request to invoke a semantics action on a node (in-app input path).
   * [action] is one of: "click", "longClick", "setText", "scroll", "scrollToIndex".
   * [args] carries action parameters as strings (e.g. text, dx, dy, index).
   */
  @Serializable
  public data class InputActionRequest(
    val nodeId: Int,
    val action: String,
    val args: Map<String, String> = emptyMap(),
  )

  @Serializable
  public data class InputActionResponse(
    val success: Boolean,
    val errorMessage: String? = null,
  )

  /**
   * Data payload for BATCH_END frame. Contains key remapping for SlotTable surgery.
   * Empty lists = no remapping.
   * remappingOldKeys[i] → remappingNewKeys[i] (paired by index, same length).
   */
  @Serializable
  public data class BatchEndData(
    val remappingOldKeys: List<Int> = emptyList(),
    val remappingNewKeys: List<Int> = emptyList(),
    /** Two-phase structural reload: 0=normal, 1=phase1_empty, 2=phase2_real */
    val twoPhaseMode: Int = 0,
    /** Group keys from structurally-changed classes. Client uses these to selectively
     *  dispose only subcompositions containing these keys, preserving state in others. */
    val structuralGroupKeys: List<Int> = emptyList(),
    /** True when the structural change is purely a composable call reorder (same set of
     *  call identities, different order). Client uses invalidateAll + key patching instead
     *  of Activity.recreate(), preserving remember{} state via movable group matching. */
    val isReorderOnly: Boolean = false,
  )

  /**
   * Literal patch data: key-value pairs for instant literal hot reload.
   * Sent via LITERAL_PATCH frame, bypassing Gradle compilation entirely.
   * Key format: "{sourceFileName}:{lineNumber}:{literalIndex}"
   */
  @Serializable
  public data class LiteralPatchData(
    /** Map of literal key → new value (serialized as String for all types) */
    val patches: Map<String, String> = emptyMap(),
    /** Type of each patched literal: "string", "int", "float", "long", "double", "boolean" */
    val types: Map<String, String> = emptyMap(),
    /** Compose group keys affected by the patched literals, for targeted invalidation */
    val affectedGroupKeys: List<Int> = emptyList(),
  )

  // ─── Interpreter reload ──────────────────────────────────────────────────────

  /**
   * Interpreter reload request (frame `0x11`): interpreter `.class` bytes for a set of user classes,
   * plus the group keys of composables that changed.
   */
  @Serializable
  public data class InterpreterReloadRequest(
    /**
     * Fingerprint of the build the classes come from. On a change the device drops its cache and replies
     * [InterpreterReloadResponse.RestartRequired] until the process restarts.
     *
     * Two pushes carrying bytecode-compatible classes must share the id: a per-build fingerprint works,
     * and so does a per-IDE-launch id if every save re-runs the build. A per-save value such as
     * `System.currentTimeMillis()` makes every push a mismatch, so the user would have to reinstall after
     * every edit. It must change after `adb install -r`.
     */
    val buildId: String,
    /**
     * The pushing HotSwan's version: every Gradle plugin since 2.0.0 sends its own here, despite the name. The app
     * refuses a push stating another version than its runtime's ([Heartbeat.hotswanVersion] is the other direction).
     */
    val compilerPluginVersion: String,
    /**
     * JVM internal class name (for example `com/foo/BarKt`) → Base64-encoded `.class` bytes. Each key must
     * equal the bytecode's own internal name (take it from `ClassReader#getClassName`, not from a file
     * path); otherwise the server fails the push with `"internalName mismatch"`.
     */
    val interpClasses: Map<String, String> = emptyMap(),
    /** JVM-internal class names the user removed from their source. Drop from ClassTable. */
    val removedClasses: Set<String> = emptySet(),
    /**
     * Compose `@FunctionKeyMeta(key=...)` values of composables whose body changed, when the pusher can
     * identify them. The server adds them to the keys its own bytecode diff detects; pushers normally
     * leave this empty and let the server detect.
     */
    val changedGroupKeys: List<Int> = emptyList(),
    /** Class names to route through the ART path instead of the interpreter. Currently always sent empty. */
    val routedToArt: Set<String> = emptySet(),
  )

  /**
   * Interpreter reload response (frame `0x12`), sealed for exhaustive handling on the IDE side.
   *
   * `@SerialName` fixes each subclass's wire discriminator independently of its class name. A new
   * subclass cannot be added compatibly (kotlinx.serialization throws on an unknown discriminator, which
   * `ignoreUnknownKeys` does not cover), so evolve by adding defaulted fields or a new frame type.
   */
  @Serializable
  @SerialName("interpreter_reload_response")
  public sealed class InterpreterReloadResponse {
    /**
     * Successful swap. [reloadedCount] counts the pushed classes the server registered; see
     * [appliedCount]. Every later field has a default, so this reply grows without a new discriminator.
     */
    @Serializable
    @SerialName("ok")
    public data class Ok(
      val reloadedCount: Int,
      /**
       * JVM-internal names of classes skipped because they reference `R$*` ids missing from the
       * install-time DEX (resource ids are fixed at install, so they cannot be pushed). A skipped class is
       * not registered, so it cannot fail with `NoSuchFieldError`; the rest of the batch still applies, and
       * [message] tells the user to reinstall.
       */
      val skippedRClasses: List<String> = emptyList(),
      /** Human message for IDE display when [skippedRClasses] is non-empty; `""` otherwise. */
      val message: String = "",
      /**
       * Which app process (delivered-set epoch) answered: an opaque token, stable for one server epoch and
       * different across processes; compare it for equality, never parse it. `null` (an older runtime)
       * means unknown, never "same" and never "restarted".
       *
       * The host's delivered-class record is only valid for the process it was delivered into; after a
       * restart every swapped class is back to its install-time body. Only
       * `stored != null && received != null && stored != received` proves a restart and may invalidate the
       * record. [processSessionId] serves the same purpose through a separate reader path.
       */
      val imageId: String? = null,
      /**
       * How many of the pushed classes the device actually registered (see [refusedClasses] for the
       * rest). Earlier runtimes also counted refused classes in [reloadedCount], so a consumer that needs
       * the applied number reads this field. `-1` = not reported, which must not be treated as a failed
       * reload. Not proof that the edit reached the screen; see [reloadGeneration].
       */
      val appliedCount: Int = -1,
      /**
       * The device's own count of `@FunctionKeyMeta` keys whose `@Composable` changed shape, from its
       * bytecode diff plus any [InterpreterReloadRequest.changedGroupKeys]. These re-run through the same
       * non-bashing `invalidateScopesWithKey` path as a body-only edit, so a non-zero value is not by itself
       * a state loss.
       *
       * This and the next two counters let the pusher report what the app found rather than guess. They
       * are decided at swap time, before the recompose runs; `-1` = not reported.
       */
      val structuralKeyCount: Int = -1,
      /** Keys whose body changed but whose shape did not (state-preserving); `-1` = not reported. */
      val bodyChangedKeyCount: Int = -1,
      /**
       * `remember{}` / `cache` slots this reload deliberately re-initialized, the only state this path
       * discards on purpose; `-1` = not reported.
       */
      val rememberReinitCount: Int = -1,
      /**
       * [Heartbeat.sessionId] of the process that took this push, or `""` when not reported. The pusher
       * stamps it into its delivered record; if it differs from the id its pre-push probe saw, the app
       * restarted in between, so the pusher does not record the push as delivered.
       */
      val processSessionId: String = "",
      /**
       * The reload generation this reply belongs to, so the pusher can ask about it afterwards.
       *
       * This reply is sent before the recompose runs, because the recompose must run on the main thread
       * (SlotTables are main-thread-confined) and waiting for it would exceed the pusher's read timeout.
       * Whether the composition then ran or threw is answered by a second round-trip
       * ([Protocol.FRAME_TYPE_RELOAD_CONFIRM_REQUEST]) naming this generation. `-1` means the runtime
       * does not answer that frame, and the pusher must not send it.
       */
      val reloadGeneration: Long = -1,
      /**
       * Methods whose pushed body the runtime rewrote before installing it.
       *
       * When the APK came from a full compile and the reload from an incremental one, kotlinc can emit a
       * `$dirty` short circuit around a `remember{}`/`cache` key that the APK's body runs unconditionally,
       * so the pushed body would read the wrong slot. The runtime re-routes each bypass through a discarded
       * copy of the same call so the slot cursor matches the APK's body, and verifies that before
       * installing.
       *
       * Kept out of [message] on purpose: the pusher renders [message] as a partial failure, while a
       * reconciled method is live. Empty on ordinary pushes.
       */
      val reconciledMethods: List<String> = emptyList(),
      /**
       * Pushed classes the device did not install: mostly classes ART can already resolve from the DEX (a
       * `data class`, `sealed` subclass or `enum`) that cannot be shadowed without creating a second
       * identity `instanceof` rejects, plus classes the runtime held back from this install.
       *
       * The pusher's delivered-class record is keyed by name, so these must be named or they would be
       * recorded as delivered and never re-sent. `emptyList()` also comes from older runtimes, which is
       * harmless because consumers only act on names that are present.
       */
      val refusedClasses: List<String> = emptyList(),
      /**
       * Number of classes whose body changed without any `@FunctionKeyMeta`: a composable-lambda helper
       * (`lambda$N$M`) or an inner `Function` class's `invoke`, for which Compose 1.9 and later emit no key.
       * Such an edit (in a click handler or an effect, for example) shows up in neither key counter, yet the
       * runtime re-runs the whole tree for it, so without this count the pusher would report that nothing
       * could have changed. `-1` = not reported, which must be shown as unknown rather than as `0`.
       */
      val keylessBodyChangedCount: Int = -1,
      /**
       * Number of classes whose `<clinit>()V` changed in this swap (for example a top-level
       * `val PrimaryColor = Color(0x…)` edit) or that were shadow-registered on a first push. Like
       * [keylessBodyChangedCount], it explains a whole-tree re-run that the key counters cannot see.
       *
       * It means "this swap flagged it", never "you edited it": the two cases are not distinguishable
       * here, so a consumer must not raise a warning on it. `-1` = not reported.
       */
      val staticInitChangedCount: Int = -1,
      /**
       * How the app made this reload re-run: `"code-tokens"`, `"whole-tree"` or `"rebuild"`.
       *
       * `"code-tokens"`: only the scopes that ran an edited composable recompose (the runtime's
       * `CodeInvalidationSignal`); `"whole-tree"`: every composition is forced and invalidated;
       * `"rebuild"`: a re-nesting edit's groups are replaced or the composition is rebuilt. Decided before
       * this reply is sent; if the main thread has to fall back (a failed token bump, or a rebuild whose
       * groups are in no live composition), the device log says so. `""` = an older runtime, which always
       * ran the whole-tree pass.
       */
      val invalidation: String = "",
    ) : InterpreterReloadResponse()

    /**
     * Server detected a build-fingerprint mismatch (`buildId` changed since the
     * last `installNew*`), or the cache was wiped. IDE should re-run a full
     * `assembleDebug` + `adb install -r` cycle.
     */
    @Serializable
    @SerialName("restart_required")
    public data class RestartRequired(val reason: String) : InterpreterReloadResponse()

    /** Reload failed. `message` is for IDE-side display + telemetry. */
    @Serializable
    @SerialName("failed")
    public data class Failed(val message: String) : InterpreterReloadResponse()
  }

  /**
   * Confirmation request (frame `0x1F`): "did reload [generation] settle, and did its composition throw?"
   * Sent after the reload's `Ok` has been consumed, so nothing on the reload path depends on it.
   */
  @Serializable
  public data class ReloadConfirmRequest(
    /**
     * The [InterpreterReloadResponse.Ok.reloadGeneration] this question is about. The device answers
     * about the newest settle whose generation is >= this and echoes which one that was. `-1` = "whatever
     * you have", for diagnostic callers.
     */
    val generation: Long = -1,
    /**
     * How long (ms) the device may block waiting for that reload's settle, clamped to the device's own
     * ceiling. `0` = answer with whatever is already recorded.
     */
    val waitMs: Long = 0,
  )

  /**
   * What the app's composition did after a reload (frame `0x20`), measured by the device at settle time.
   *
   *  - [caughtCount] > 0: Compose caught a throwable while recomposing this reload, so the reply said
   *    `Ok` while the screen is stale or blank. The list is cleared at reload start, so a non-empty read
   *    belongs to this reload.
   *  - [settled] `false`: the device could not answer in time. This means "unproven", not a failure, and
   *    must never be rendered as one.
   */
  @Serializable
  public data class ReloadConfirm(
    /** The reload generation this describes; `-1` when the device has no settle recorded yet. */
    val generation: Long = -1,
    /** True when a settle for [generation] completed, i.e. the recompose ran and was read. */
    val settled: Boolean = false,
    /**
     * True when the drain ended because every `Recomposer` reported Idle, false when it ended at
     * the poll cap. A cap-ended drain still settles (and still reads the error list); it just could
     * not prove the composition was quiescent, so a consumer must not upgrade it to a promise.
     */
    val recomposerIdle: Boolean = false,
    /** Milliseconds from the start of the reload to the end of its settle. `-1` when unknown. */
    val settleMs: Long = -1,
    /** How many throwables Compose caught while re-composing this reload. `-1` = not read. */
    val caughtCount: Int = -1,
    /** Class name of the first caught throwable, `""` when there was none. */
    val firstErrorClass: String = "",
    /** Detail message of the first caught throwable (newline-flattened, capped), `""` when none. */
    val firstErrorMessage: String = "",
    /**
     * `<ThrowableClass>: <msg>` when HotSwan's own invalidation threw, which means the edit did not reach
     * the screen; `""` otherwise (or from an older runtime). Such a throwable is not in Compose's
     * caught-error list, so the runtime also counts it in [caughtCount] for pushers that do not read this
     * field.
     */
    val invalidationError: String = "",
    /**
     * How many of the literal keys a `0x0F` patch pushed; compare with [literalKeysObserved].
     * [LiteralPatchResponse.patched] only counts map insertions, so a literal the compiler never wrapped
     * (one inside a `remember{}` lambda, for example) would otherwise look applied over an unchanged
     * screen. The compiler-emitted literal wrappers record the keys they read while a probe is armed, and
     * the probe is read at settle.
     *
     * `-1` on both means "not a literal patch" or not measured. `observed < patched` is not an error (an
     * edit to a screen not being shown reads nothing); it only means "this many were proven live".
     */
    val literalKeysPatched: Int = -1,
    /** See [literalKeysPatched]. Keys a wrapper actually read during the settle; `-1` = not measured. */
    val literalKeysObserved: Int = -1,
    /**
     * The runtime's human-readable reason when this reload left the app in a state only a restart can fix
     * (an applier failure left the node tree half-applied); `""` otherwise or from an older runtime. The
     * throwable is also in [caughtCount] / [firstErrorClass].
     *
     * Reporting does not clear the runtime's restart latch: a pusher that cannot act (plain `./gradlew`,
     * CI, a dropped socket) must not swallow the warning, so it repeats on every reload until a restart.
     */
    val restartReason: String = "",
  )

  /**
   * Reply to a [LiteralPatchData] push (frame `0x10`): whether the literal map was updated and a
   * recompose scheduled. `patched` counts map insertions (every key that parsed), not anything reaching
   * the screen; [ReloadConfirm] answers that (see [reloadGeneration]). `message` is for IDE display on
   * `!ok`.
   */
  @Serializable
  public data class LiteralPatchResponse(
    val ok: Boolean,
    val patched: Int = 0,
    val message: String = "",
    /**
     * The reload generation this patch became, so it can be confirmed like a reload (see
     * [InterpreterReloadResponse.Ok.reloadGeneration]). `-1` means the runtime does not answer the
     * confirm frame for a literal patch.
     */
    val reloadGeneration: Long = -1,
  )

  /**
   * Reply to a `STATS_REQUEST` (`0x13`) frame: the in-process dispatch counters (`DispatchStats` in the
   * interpreter runtime), polled by the IDE while connected. `total` is the cumulative
   * `Interpreter.dispatch(...)` count since process start (or the last `reset()`), `tracked` the number of
   * distinct user classes seen, and `topN` the busiest classes (count descending, at most 10) by
   * JVM-internal name (`com/example/HomeContent`).
   */
  @Serializable
  public data class StatsResponse(
    val total: Long,
    val tracked: Int = 0,
    val topN: List<StatsClassEntry> = emptyList(),
  )

  @Serializable
  public data class StatsClassEntry(
    @SerialName("class") val className: String,
    val count: Long,
  )

  // ─── iOS op-stream interpreter transport (frames 0x1B/0x1C) ─────────────────────────────────
  //
  // Not `@Serializable`: the Kotlin/Native runtime has no kotlinx-serialization, so these travel through
  // the binary [OpStreamCodec]. Structural `equals`/`hashCode` are hand-written because of the `IntArray`.

  /**
   * A single reloadable op-stream on the wire: the serialized mirror of the Kotlin/Native runtime's
   * `OpStream(ops, consts)` (and the producer's `OpStreamModel`). [ops] is the opcode/operand int
   * sequence; [consts] the typed constant pool ([SerializedConst]); [valueParamCount] selects the
   * runtime `interpretBlock`/`interpretBlock2` arity at install time.
   */
  public class SerializedOpStream(
    public val ops: IntArray,
    public val consts: List<SerializedConst>,
    public val valueParamCount: Int,
  ) {
    override fun equals(other: Any?): Boolean {
      if (this === other) return true
      if (other !is SerializedOpStream) return false
      return ops.contentEquals(other.ops) &&
        consts == other.consts &&
        valueParamCount == other.valueParamCount
    }

    override fun hashCode(): Int {
      var result = ops.contentHashCode()
      result = 31 * result + consts.hashCode()
      result = 31 * result + valueParamCount
      return result
    }

    override fun toString(): String =
      "SerializedOpStream(ops=${ops.toList()}, consts=$consts, valueParamCount=$valueParamCount)"
  }

  /**
   * A constant-pool element: a typed literal ([IntConst]/[BoolConst]/[StringConst]), a value-class literal
   * ([ValueClassConst], e.g. a `Color` carried as `(kind, bits)`), or a nested op-stream ([NestedConst], the
   * interpreted body of a `@Composable ()->Unit` content lambda). The JVM mirror of an entry in the Kotlin/Native
   * `OpStream.consts: Array<Any?>` (Int | Boolean | String | RawValueClassConst | OpStream).
   */
  public sealed interface SerializedConst {
    public data class IntConst(val value: Int) : SerializedConst
    public data class BoolConst(val value: Boolean) : SerializedConst
    public data class StringConst(val value: String) : SerializedConst
    public data class NestedConst(val stream: SerializedOpStream) : SerializedConst

    /**
     * A value-class literal: [kind] selects the family (1=Color, 2=Dp, 3=Sp, mirroring the producer's
     * `VC_*` and the wire `TAG_VALUE_CLASS` payload); [bits] carries the underlying literal (for a Color, the
     * source ARGB `Long`). The Kotlin/Native decoder materializes this as a `RawValueClassConst` placeholder in
     * the const pool; the shipping runtime hydrates it to the real value class.
     */
    public data class ValueClassConst(val kind: Int, val bits: Long) : SerializedConst

    /**
     * A raw `Float` literal (`Modifier.weight(1f)`, `alpha = 0.3f`), as opposed to a Float wrapped in a value
     * class ([ValueClassConst]). Wire tag `0x06`: `Float.toRawBits()` → int32 BE (bit-exact, incl. NaN/±0).
     * The Kotlin/Native codec decodes it to a real Kotlin `Float`, so `OP_LOAD_CONST` pushes it as-is.
     */
    public data class FloatConst(val value: Float) : SerializedConst

    /** A raw `Long` literal: wire tag `0x07`, int64 BE (bit-exact). Decodes to a real Kotlin `Long`. */
    public data class LongConst(val value: Long) : SerializedConst

    /**
     * A raw `Double` literal: wire tag `0x08`, `Double.toRawBits()` → int64 BE (bit-exact, incl. NaN/±0).
     * Decodes to a real Kotlin `Double`.
     */
    public data class DoubleConst(val value: Double) : SerializedConst
  }

  /**
   * Op-stream reload request (frame `0x1B`): ship a set of produced op-streams keyed by composable
   * funKey to the device interpreter. [buildId]/[pluginVersion] gate compatibility exactly like
   * [InterpreterReloadRequest]. Binary-encoded by [OpStreamCodec] (no JSON, for Kotlin/Native parity).
   */
  public class OpStreamReloadRequest(
    public val buildId: String,
    public val pluginVersion: String,
    public val streams: Map<Int, SerializedOpStream>,
    /**
     * The image this push is meant for (the `image=` token from the app's `Documents/hotswan_v2_port`), or
     * `null` when unknown, in which case the device installs as usual. A device refuses a push meant for
     * another image (`OpStreamReloadHandler.refuseIfNotThisImage`) instead of installing it into a
     * registry nothing renders. Sent as an optional trailer, and only when non-blank; see [OpStreamCodec].
     */
    public val expectedImageId: String? = null,
    /**
     * The wire-grammar generation this push announces; see [Protocol.WIRE_PROTOCOL_VERSION]. When building
     * a request, `null` means "stamp this codec's version" and a non-null value overrides it (tests use this
     * to trigger the device's refusal). When decoding, `null` means the peer announced nothing, which
     * [Protocol.wireProtocolDiagnosis] reports but never refuses. Written only after an [expectedImageId].
     */
    public val wireProtocolVersion: Int? = null,
  ) {
    override fun equals(other: Any?): Boolean {
      if (this === other) return true
      if (other !is OpStreamReloadRequest) return false
      return buildId == other.buildId &&
        pluginVersion == other.pluginVersion &&
        streams == other.streams &&
        expectedImageId == other.expectedImageId &&
        wireProtocolVersion == other.wireProtocolVersion
    }

    override fun hashCode(): Int {
      var result = buildId.hashCode()
      result = 31 * result + pluginVersion.hashCode()
      result = 31 * result + streams.hashCode()
      result = 31 * result + (expectedImageId?.hashCode() ?: 0)
      result = 31 * result + (wireProtocolVersion ?: 0)
      return result
    }

    override fun toString(): String =
      "OpStreamReloadRequest(buildId=$buildId, pluginVersion=$pluginVersion, streams=$streams, " +
        "expectedImageId=$expectedImageId, wireProtocolVersion=$wireProtocolVersion)"
  }

  /**
   * Op-stream reload response (frame `0x1C`), sealed for exhaustive IDE-side handling. Mirrors the
   * [InterpreterReloadResponse] shape (Ok / RestartRequired / Failed) but binary-encoded.
   */
  public sealed interface OpStreamReloadResponse {
    /**
     * Successful install; [installedCount] is how many op-streams were applied.
     *
     * [rejectedFunKeys] names the funKeys the device did not install (for example a stream whose op ids
     * are not registered in the runtime), so the host never reports a partly discarded push as clean.
     * `null` means not reported (an older runtime), which is distinct from an empty list: the host must
     * then compare [installedCount] with what it pushed rather than assume success.
     */
    public data class Ok(
      val installedCount: Int,
      val rejectedFunKeys: List<Int>? = null,
      /**
       * Which Kotlin/Native image answered (`HotSwanImageIdentity.token`, `<identityHash>@<mach-o name>`),
       * or `null` when not reported, meaning unknown, never "mismatch". A warm restart loads a second
       * Kotlin world with its own socket, so a superseded image could accept a push that nothing renders;
       * the host compares this with the port file's `image=` token.
       */
      val imageId: String? = null,
      /**
       * `funKey → why this device refused its stream`, for a subset of [rejectedFunKeys] (a funKey with no
       * recorded reason has no entry, so an empty map is normal). Produced by the runtime's
       * `IosReloadRejectionRecorder`; typically an op index plus a sentence.
       */
      val rejectionReasons: Map<Int, String> = emptyMap(),
      /**
       * The wire-grammar generation the device runtime speaks, with the same `null` semantics as
       * [OpStreamReloadRequest.wireProtocolVersion]. Pass it to [Protocol.wireProtocolDiagnosis]. Written
       * only inside the `Ok` extension, so a clean `Ok` never carries it.
       */
      val wireProtocolVersion: Int? = null,
    ) : OpStreamReloadResponse

    /** Build-fingerprint mismatch or cache wipe: the IDE must rebuild and reinstall. */
    public data class RestartRequired(val reason: String) : OpStreamReloadResponse

    /** Install failed; [message] is for IDE-side display. */
    public data class Failed(val message: String) : OpStreamReloadResponse
  }
}
