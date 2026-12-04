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

import org.gradle.api.file.DirectoryProperty
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.OperationCompletionListener
import org.gradle.tooling.events.task.TaskFailureResult
import org.gradle.tooling.events.task.TaskFinishEvent
import org.gradle.tooling.events.task.TaskSkippedResult
import org.gradle.tooling.events.task.TaskSuccessResult
import java.io.File
import java.util.UUID

/**
 * The Gradle-side writer of the machine-readable reload receipt.
 *
 * The IDE-side reader (`com.skydoves.compose.hotswan.receipt.ReloadReceipt` in `:plugin`) is the specification, and
 * every key, token and default here is what `parseReloadReceipt` parses. The two modules cannot depend on each other
 * (`:plugin` must not see the Gradle API), so the schema is duplicated in both places and pinned from both sides by
 * tests. The receipt carries the outcome as typed fields so the IDE does not have to infer it from the task's prose
 * output.
 *
 * Three properties the writer owes the reader:
 *
 * 1. One receipt per Gradle invocation, describing every leg of it. The reader's `reloadResultFromReceipt` reduces
 *    `legs` the way the prose path reduces one combined stdout (max, never sum, of the accepted counts;
 *    `iosFastMissed` carried whatever else happened; a stale leg beside an applied one demotes the whole result to
 *    partial). A per-leg file could not express that and would let an iOS leg mask an Android failure, so the legs of
 *    one invocation are accumulated in one document, keyed by task path.
 *
 * 2. Freshness. The reader rejects a receipt whose mtime predates the moment the IDE launched Gradle
 *    (`HotReloadService.gradleLaunchedAtMs`, minus a 2 s filesystem-granularity tolerance). This writer only writes
 *    from inside a running build, so its receipts pass, and a build that never reaches a reload task writes nothing and
 *    leaves the previous receipt to be rejected as stale. A leg is therefore never carried over from a file this
 *    invocation did not write: the document is rendered from in-memory legs held by this build service, which Gradle
 *    scopes to exactly one invocation. Nothing is read back from the receipt file; it is overwritten whole.
 *
 * 3. Atomicity. [atomicWriteText] writes a uniquely named temp file and renames it over the target, so a concurrent
 *    reader sees either the old document or the new one, never a truncated prefix (the IDE polls the file while the
 *    last leg may be writing it).
 *
 * The receipt is a deliberately undeclared side effect, not a task output (`ReloadReceiptWriterTest` pins each reason):
 *  - it is written to the root project's `build/` while the producing task usually lives in a subproject, and a task
 *    may not declare an output outside its own project;
 *  - several tasks (Android, Desktop and iOS legs) write the same file in one build, and two tasks declaring one output
 *    file is a Gradle error;
 *  - declaring it would enrol the file in Gradle's stale-output cleanup, which would delete the receipt at the start of
 *    the build that is about to write it (`HotswanSideEffectOutputsTest` keeps `op-stream-baseline.json` undeclared for
 *    the same reason).
 * Both producing tasks are `outputs.upToDateWhen { false }`, so no up-to-date path skips the write, and nothing is
 * added to the Gradle command line, so the configuration-cache entry is unchanged.
 */
internal object ReloadReceiptWriterContract {
  /**
   * Schema generation this writer emits. Must be `>= 1`, or the reader rejects the document (`parseReloadReceipt`
   * returns `null` for `schema < 1`). Mirrors `ReloadReceiptContract.SCHEMA`.
   */
  const val SCHEMA: Int = 1

  /** Mirrors `ReloadReceiptContract.RELATIVE_PATH`; resolved against the root project directory. */
  const val RELATIVE_PATH: String = "build/hotswan/reload-receipt.json"

  /** The shared build-service name; daemon-unique like `registerIfAbsent` requires. */
  const val RECORDER_SERVICE_NAME: String = "hotswanReloadReceiptRecorder"
}

/**
 * Which leg produced a [ReceiptLeg]. The wire token is [name] lowercased, which is what the reader's
 * `when (leg.string("leg").lowercase())` matches; anything else lands on its `UNKNOWN`.
 *
 * Mirrors `com.skydoves.compose.hotswan.receipt.ReloadLegKind` minus its `UNKNOWN`, a reader-side concept ("a leg name
 * this reader does not know yet") that must never be written.
 */
internal enum class ReceiptLegKind {
  ANDROID,
  DESKTOP,
  IOS,
  ;

  val wire: String get() = name.lowercase()
}

/**
 * The terminal outcome of one leg. Mirrors `com.skydoves.compose.hotswan.receipt.ReloadLegOutcome` one-for-one; the
 * wire token is the enum name verbatim.
 *
 * Written in `UPPER_SNAKE` rather than the prose spelling (`nothing-applied`), although the reader accepts both: it
 * keeps the receipt's vocabulary distinct from the marker prose it replaces, and keeps every outcome token clear of the
 * `hotReload: …` literals that `HotReloadMarkerContractTest` requires to exist only inside `HotReloadMarkers`.
 */
internal enum class ReceiptLegOutcome {
  /** Classes were pushed and the runtime installed them. Prose twin: `hotReload: applied`. */
  APPLIED,

  /** The push landed but every class was skipped, so the edit did not take effect. */
  NOTHING_APPLIED,

  /** Installed, but some classes were skipped and need a reinstall. Still a success. */
  PARTIAL,

  /** Benign: this leg had nothing to push (a comment-only edit, an unrelated module). */
  NO_CLASSES,

  /** iOS full leg: the framework was delivered and a reload container consumed it. */
  DELIVERED,

  /** iOS full leg: delivered, but nothing hosted it, so the edit is stale. Never a success. */
  UNCONSUMED,

  /**
   * iOS fast leg: the in-place path applied (the socket push was accepted, or a reload delta was installed).
   * `acceptedClasses` is the update count; see its doc for which side attests it.
   */
  INSTANT,

  /** iOS fast leg: refused the in-place path and fell back; the IDE must run the full leg. */
  FAST_MISS,

  /** An incompatible class change: this leg needs a real process restart. */
  RESTART_REQUIRED,

  /** The leg's task failed. `failure` carries the reason. */
  FAILED,

  /** The runtime answered something the task does not understand (version skew). */
  UNRECOGNIZED,

  /**
   * This leg ran and reached no terminal decision this writer recognizes.
   *
   * The initial value of every [ReloadReceiptLegDraft], and never a success: the reader turns a leg that is neither
   * green nor stale into a "nothing reached the app" report. Defaulting to `APPLIED` instead would report
   * success for any code path that forgets to set an outcome.
   */
  UNKNOWN,
}

/**
 * One leg's typed outcome; field-for-field the reader's `ReloadReceiptLeg`.
 *
 * @property module the leg's Gradle project path (`:app`), used by the reader's `label()`.
 * @property task the full task path (`:app:hotReloadDebug`), the fallback when [module] is blank.
 * @property pushedClasses what the task sent (the diff size).
 * @property acceptedClasses how many updates the edit actually became. Which side counted it depends on the leg: the
 *   JVM legs and the iOS socket push report the runtime's own installed count (iOS reads it off the `0x1C` trailer).
 *   The iOS reload-delta arm cannot, since its wire carries no count (`delta-installed` attests only that at least one
 *   body reached the registry, zero being the separate `delta-zero-install`), so it reports the host-side set that
 *   routing proved the image carries and this save moved.
 * @property declinedClasses updates the runtime refused; a latent coverage gap, not a failure.
 * @property revertedPrevious a previous push was applied and then reverted on device.
 * @property reachedScreen whether anything from this edit became visible on this leg; `null` when the leg cannot tell,
 *   which is the case for every runtime that does not report a render verdict.
 * @property renderedClasses how many of the accepted updates the app's composition provably re-ran, or `null` when
 *   nothing measured it. A separate field from [acceptedClasses] because it answers a different question: accepted is
 *   "the runtime took the code", rendered is "the composition then executed it" (the device consuming the post-settle
 *   reload gate it armed for that key). It is not a pixel check: `renderedClasses == acceptedClasses` means every
 *   installed body ran, not that every change is visible.
 * @property renderCaveat the message that makes this leg amber, or `null`: the iOS render verdict the prose channel
 *   prints under `hotswan-ios: render check`. A separate field because [reachedScreen] cannot carry it: "nothing
 *   answered" and "nothing was on screen" are both `null` there, and only the first is amber.
 * @property stages where this leg's milliseconds went, in the `k=<long>` grammar of its stdout stage marker
 *   (`androidStageSegments`' output, the marker line without its head). `null` for a leg whose task does not time
 *   itself, which is why nothing may derive a verdict from it: it is diagnostic only.
 *
 *   Carried as the marker's own string rather than typed fields: one producer feeds both channels, so the receipt and
 *   the stdout line cannot disagree; the "a stage that did not run has no key" rule holds for free; and the reader
 *   already has a parser for this grammar.
 */
internal data class ReceiptLeg(
  val leg: ReceiptLegKind,
  val outcome: ReceiptLegOutcome,
  val module: String,
  val task: String,
  val pushedClasses: Int = 0,
  val acceptedClasses: Int = 0,
  val declinedClasses: Int = 0,
  val revertedPrevious: Boolean = false,
  val reachedScreen: Boolean? = null,
  val renderedClasses: Int? = null,
  val renderCaveat: String? = null,
  val message: String = "",
  val stages: String? = null,
  val failure: String? = null,
  /** Declarations this leg's edit changed and did not reload (#41): name to why. Null when not checked. */
  val notReloadable: List<Pair<String, String>>? = null,
  /** Declarations an earlier edit changed, still running their installed code. Null when not checked. */
  val pendingRebuild: List<String>? = null,
)

/**
 * A mutable leg under construction, owned by one task execution.
 *
 * The task action creates one at the top, updates it at each terminal decision, and hands it to
 * [HotReloadReceiptRecorder.record] from a `finally`, so a leg that throws still lands in the receipt (as
 * [ReceiptLegOutcome.FAILED] with the exception's message). That lets a `--continue` multi-leg build report "one leg
 * applied, another failed because …" instead of only the green half.
 */
internal class ReloadReceiptLegDraft(
  private val leg: ReceiptLegKind,
  private val taskPath: String,
) {
  var outcome: ReceiptLegOutcome = ReceiptLegOutcome.UNKNOWN
  var pushedClasses: Int = 0
  var acceptedClasses: Int = 0
  var declinedClasses: Int = 0
  var revertedPrevious: Boolean = false
  var reachedScreen: Boolean? = null
  var renderedClasses: Int? = null
  var renderCaveat: String? = null
  var message: String = ""

  /**
   * This leg's stage segments; see [ReceiptLeg.stages]. Set from the task's `finally`, where the clock is readable, and
   * blank-guarded in [build] like [failure]: a leg whose instrument produced nothing must carry `null`, never `""`.
   */
  var stages: String? = null
  var failure: String? = null

  /** See [ReceiptLeg.notReloadable]. */
  var notReloadable: List<Pair<String, String>>? = null

  /** See [ReceiptLeg.pendingRebuild]. */
  var pendingRebuild: List<String>? = null

  /** `:app:hotReloadDebug` becomes `:app`; a root-project task (`:hotReloadDebug`) becomes `:`. */
  val module: String get() = taskPath.substringBeforeLast(':').ifEmpty { ":" }

  val task: String get() = taskPath

  /**
   * Records a thrown failure, unless a terminal outcome that already explains the throw was set first.
   *
   * [ReceiptLegOutcome.RESTART_REQUIRED] is the case that matters: the task reports it by throwing a `GradleException`,
   * and it must reach the reader as `RESTART_REQUIRED` (which the reader answers by falling back to prose, so the
   * restart routing keeps running) rather than being flattened into a generic `FAILED`.
   */
  fun failedWith(throwable: Throwable) {
    if (outcome == ReceiptLegOutcome.RESTART_REQUIRED) return
    outcome = ReceiptLegOutcome.FAILED
    if (failure.isNullOrBlank()) failure = throwable.message?.takeIf { it.isNotBlank() } ?: "the reload leg failed"
  }

  fun build(): ReceiptLeg = ReceiptLeg(
    leg = leg,
    outcome = outcome,
    module = module,
    task = task,
    pushedClasses = pushedClasses,
    acceptedClasses = acceptedClasses,
    declinedClasses = declinedClasses,
    revertedPrevious = revertedPrevious,
    reachedScreen = reachedScreen,
    renderedClasses = renderedClasses,
    renderCaveat = renderCaveat?.takeIf { it.isNotBlank() },
    message = message,
    stages = stages?.takeIf { it.isNotBlank() },
    failure = failure?.takeIf { it.isNotBlank() },
    notReloadable = notReloadable,
    pendingRebuild = pendingRebuild,
  )
}

/**
 * Whether the edit reached the screen: the receipt's typed twin of the render-confirmation line.
 *
 * Mirrors `HotReloadMarkers.renderConfirmation`'s branch order exactly, because the two must never disagree: that
 * function turns the same inputs into `not-rendered` / `render-unconfirmed` / `rendered`, and the IDE reads it to
 * decide whether to append its "your edit is NOT on screen" caveat.
 *
 * `null` means "the app did not say", which is not "the app said no": an older runtime, a backgrounded app, or a newer
 * reload that overtook this one all land here, and reporting them as `false` would mark every such reload as stale.
 */
internal fun receiptReachedScreen(
  settled: Boolean,
  caughtCount: Int,
  invalidationError: String,
): Boolean? = when {
  // HotSwan's own invalidation threw: the classes were applied and the screen never recomposed.
  invalidationError.isNotBlank() -> false
  // Never settled, or a runtime too old to report a count: unknown, as `render-unconfirmed`.
  !settled || caughtCount < 0 -> null
  // The app's composition threw while re-composing this reload.
  caughtCount > 0 -> false
  else -> true
}

/**
 * Renders one receipt document. Pure (no clock, no filesystem), so the schema is unit-testable without Gradle and the
 * same bytes can be asserted against the reader's parser from the `:plugin` side.
 *
 * [exitCode] is derived from the legs, since the Gradle process's real exit status is not knowable from inside the
 * build. That is sound for the reader, whose failure branch is `exitCode != 0 || failedLegs.isNotEmpty()`: a failed
 * leg alone already selects it.
 */
internal fun renderReloadReceipt(
  invocationId: String,
  startedAtMs: Long,
  finishedAtMs: Long,
  legs: List<ReceiptLeg>,
): String = buildString {
  append("{\n")
  append("  \"schema\": ").append(ReloadReceiptWriterContract.SCHEMA).append(",\n")
  append("  \"invocationId\": ").append(HotReloadTask.jsonString(invocationId)).append(",\n")
  append("  \"exitCode\": ").append(receiptExitCode(legs)).append(",\n")
  append("  \"startedAtMs\": ").append(startedAtMs).append(",\n")
  append("  \"finishedAtMs\": ").append(finishedAtMs).append(",\n")
  append("  \"legs\": [")
  legs.forEachIndexed { index, leg ->
    if (index > 0) append(',')
    append("\n    {\n")
    append("      \"leg\": ").append(HotReloadTask.jsonString(leg.leg.wire)).append(",\n")
    append("      \"outcome\": ").append(HotReloadTask.jsonString(leg.outcome.name)).append(",\n")
    append("      \"module\": ").append(HotReloadTask.jsonString(leg.module)).append(",\n")
    append("      \"task\": ").append(HotReloadTask.jsonString(leg.task)).append(",\n")
    append("      \"pushedClasses\": ").append(leg.pushedClasses).append(",\n")
    append("      \"acceptedClasses\": ").append(leg.acceptedClasses).append(",\n")
    append("      \"declinedClasses\": ").append(leg.declinedClasses).append(",\n")
    append("      \"revertedPrevious\": ").append(leg.revertedPrevious).append(",\n")
    append("      \"reachedScreen\": ").append(leg.reachedScreen?.toString() ?: "null").append(",\n")
    // Additive and optional, under the no-schema-bump rule stated at `stages` below: `null` means nothing measured it,
    // which is what every leg except the iOS socket arm writes.
    append("      \"renderedClasses\": ").append(leg.renderedClasses?.toString() ?: "null").append(",\n")
    // Additive and optional, under the rule at `stages` below. Non-null only when the device's render verdict makes the
    // leg amber (the prose channel's `hotswan-ios: render check` line); an older reader ignores it.
    append("      \"renderCaveat\": ")
      .append(leg.renderCaveat?.let { HotReloadTask.jsonString(it) } ?: "null").append(",\n")
    append("      \"message\": ").append(HotReloadTask.jsonString(leg.message)).append(",\n")
    // Additive, deliberately without a `schema` bump: the reader looks fields up leniently and already accepts a higher
    // generation as a superset (`ReloadReceiptReaderTest` parses `SCHEMA + 7`), so a new optional field costs an older
    // IDE nothing. A generation is spent only when the meaning of an existing field changes.
    append("      \"stages\": ")
      .append(leg.stages?.let { HotReloadTask.jsonString(it) } ?: "null").append(",\n")
    append("      \"failure\": ")
      .append(leg.failure?.let { HotReloadTask.jsonString(it) } ?: "null").append(",\n")
    // Additive, under the rule at `stages`: edited declarations this leg did not reload (#41), `null` when
    // the leg did not check, `[]` when it checked and found none.
    append("      \"notReloadable\": ")
    append(
      leg.notReloadable?.joinToString(", ", "[", "]") { (name, why) ->
        "{\"declaration\": ${HotReloadTask.jsonString(name)}, \"reason\": ${HotReloadTask.jsonString(why)}}"
      } ?: "null",
    ).append(",\n")
    append("      \"pendingRebuild\": ")
      .append(leg.pendingRebuild?.joinToString(", ", "[", "]") { HotReloadTask.jsonString(it) } ?: "null").append('\n')
    append("    }")
  }
  if (legs.isNotEmpty()) append('\n').append("  ")
  append("],\n")
  // Not read by anything: it tells a human inspecting a receipt which half of the pipeline wrote it.
  append("  \"writer\": \"interpreter-compiler-gradle\"\n")
  append("}\n")
}

/**
 * `1` if a leg proves this invocation could not have exited 0.
 *
 * [ReceiptLegOutcome.UNRECOGNIZED] is deliberately not included: the task logs that outcome and returns normally
 * (exit 0), and claiming otherwise would make the receipt disagree with the process. The reader treats an
 * `UNRECOGNIZED` leg as a failure through `failedLegs` regardless.
 */
private fun receiptExitCode(legs: List<ReceiptLeg>): Int =
  if (
    legs.any {
      it.outcome == ReceiptLegOutcome.FAILED || it.outcome == ReceiptLegOutcome.RESTART_REQUIRED
    }
  ) {
    1
  } else {
    0
  }

/**
 * The legs a receipt may publish, given what else failed in the build.
 *
 * The receipt describes reload legs, but the IDE reads it as the outcome of the whole invocation. A leg whose own task
 * fails is recorded (its draft is handed over from a `finally` as `FAILED` with the reason). A leg whose upstream fails
 * (the iOS Kotlin/Native link, an extractor, a compile) never executes, so it is absent. Under `--continue`, which the
 * IDE passes for every multi-leg reload, a receipt of `[android APPLIED]` while the iOS link failed would read as a
 * plain success while the prose path correctly reports a partial reload with a failed leg.
 *
 * So if any task failed that is not one of the recorded legs, the receipt publishes no legs. The reader answers a
 * leg-less receipt with `null`, its "fall back to prose parsing" contract, and the prose path reports the failure with
 * the real reason from Gradle's own output, which is more than this writer could reconstruct.
 *
 * Pure, so the rule is unit-testable without a build.
 */
internal fun receiptLegsToPublish(
  legs: List<ReceiptLeg>,
  failedTaskPaths: Set<String>,
): List<ReceiptLeg> {
  val explained = legs.mapTo(HashSet()) { it.task }
  return if (failedTaskPaths.any { it !in explained }) emptyList() else legs
}

/**
 * The per-invocation accumulator that owns the receipt file.
 *
 * A `BuildService` is used for its lifetime: Gradle creates the instance on first use and discards it at the end of the
 * build, so the legs this instance holds are exactly the legs of this Gradle invocation, something a file on disk
 * cannot provide (two reloads a second apart are indistinguishable by mtime, and the IDE's iOS fallback starts a second
 * Gradle invocation within milliseconds whose receipt must not inherit the first's legs).
 *
 * Registered from each producing task's `init` via `registerIfAbsent`, so every reload task in the build shares one
 * instance, and bound through `@ServiceReference` so Gradle tracks the dependency and stays configuration-cache clean.
 *
 * It is also an [OperationCompletionListener]; see [receiptLegsToPublish] for why.
 */
public abstract class HotReloadReceiptRecorder :
  BuildService<HotReloadReceiptRecorder.Params>,
  OperationCompletionListener {

  /** Build-service parameters. Public because the service type is. */
  public interface Params : BuildServiceParameters {
    /**
     * The root project directory the receipt is written under, captured at configuration time as plain data because
     * `Project` is unreachable at execution under the configuration cache. Every task resolves the same root, so it
     * does not matter which registration wins the `registerIfAbsent` race.
     */
    public val rootDir: DirectoryProperty
  }

  /** Minted once per instance, i.e. once per Gradle invocation. Opaque; for CI / MCP correlation only. */
  private val invocationId: String = UUID.randomUUID().toString()

  private val startedAtMs: Long = System.currentTimeMillis()

  /**
   * Task path → that task's leg. A task path executes at most once per invocation, so this both keys the
   * legs and makes a re-record idempotent. Insertion-ordered so the document is stable to diff.
   */
  private val legs = LinkedHashMap<String, ReceiptLeg>()

  /** Every task in this build that failed, by path: the input to [receiptLegsToPublish]. */
  private val failedTaskPaths = LinkedHashSet<String>()

  /**
   * Task path to `[startTime, endTime]` in epoch millis, for every task this build ran.
   *
   * Lets the iOS stage line split its `upstream=` composite (gradlew launch, daemon connect, configuration and every
   * upstream task) into its parts. With `-q` Gradle prints no task headers, and a header carries no timestamp anyway;
   * `TaskFinishEvent` carries exact epoch boundaries regardless of log level, and this service already listens to it.
   *
   * Costs one map entry per task, populated on a listener thread Gradle already runs; read only when a reload task asks
   * in its `finally`.
   */
  private val taskWalls = LinkedHashMap<String, LongArray>()

  /**
   * A copy of [taskWalls], for the reload task to attribute its own `upstream` with.
   *
   * `TaskFinishEvent` delivery is asynchronous, so a task can finish before this service observes it. The compile and
   * the link are direct `dependsOn` predecessors and are in practice delivered by the time a reload task's action runs,
   * but the caller must treat a missing entry as "not measured" and omit the key, never as zero.
   */
  internal fun taskWallsSnapshot(): Map<String, LongArray> = synchronized(this) { LinkedHashMap(taskWalls) }

  /**
   * Task path to how that task finished, for every task this build ran.
   *
   * With `-q` Gradle hides `FROM-CACHE`, so a build-cache hit would otherwise read as "the compile got fast" on the
   * timing line. Same asynchrony caveat as [taskWalls]: a missing entry means "not observed", never "executed".
   */
  private val taskOutcomes = LinkedHashMap<String, IosTaskOutcome>()

  /** A copy of [taskOutcomes]; see [taskWallsSnapshot] for the delivery caveat. */
  internal fun taskOutcomesSnapshot(): Map<String, IosTaskOutcome> =
    synchronized(this) { LinkedHashMap(taskOutcomes) }

  /**
   * Adds [leg] and rewrites the whole receipt.
   *
   * Rewriting on every leg rather than once at the end of the build makes the receipt survive a leg that kills the
   * build: the document on disk always describes every leg finished so far, and the IDE reads it only after the process
   * exits. It also means the writer needs no build-completion hook, which the configuration cache would disallow.
   */
  internal fun record(leg: ReceiptLeg) {
    synchronized(this) {
      legs[leg.task] = leg
      writeNow()
    }
  }

  /**
   * A task finished; records its timing and outcome, and whether it failed.
   *
   * The rewrite is what makes the [receiptLegsToPublish] degrade take effect: a failing task can finish after the last
   * green leg already wrote a green receipt, so the failure has to retract it. It only rewrites when something was
   * already published; with no legs recorded this build has written no receipt, and the previous one is rejected as
   * stale by the reader's freshness check.
   */
  override fun onFinish(event: FinishEvent) {
    if (event !is TaskFinishEvent) return
    val result = event.result
    synchronized(this) {
      // Every task, not only failures (see [taskWalls]). Recorded before the failure filter so a failing upstream task
      // is still attributable.
      taskWalls[event.descriptor.taskPath] = longArrayOf(result.startTime, result.endTime)
      iosTaskOutcomeOf(result)?.let { taskOutcomes[event.descriptor.taskPath] = it }
      if (result !is TaskFailureResult) return
      failedTaskPaths += event.descriptor.taskPath
      if (legs.isNotEmpty()) writeNow()
    }
  }

  /**
   * Never throws: the receipt is an optimisation over prose parsing, so an unwritable `build/` directory degrades to
   * "no receipt" (the IDE parses prose) and can never fail a reload.
   */
  private fun writeNow() {
    runCatching {
      val target = File(parameters.rootDir.get().asFile, ReloadReceiptWriterContract.RELATIVE_PATH)
      atomicWriteText(
        target,
        renderReloadReceipt(
          invocationId = invocationId,
          startedAtMs = startedAtMs,
          finishedAtMs = System.currentTimeMillis(),
          legs = receiptLegsToPublish(legs.values.toList(), failedTaskPaths),
        ),
      )
    }
  }
}

/** How one task finished, as far as the reload's timing line needs to know. */
internal enum class IosTaskOutcome { EXECUTED, FROM_CACHE, UP_TO_DATE, SKIPPED, FAILED }

/**
 * Classifies a task result. `FROM-CACHE` is checked before `UP-TO-DATE` because Gradle reports a cache hit as up to
 * date as well. `null` for a result type this version of the tooling API does not name: unknown stays unknown.
 */
internal fun iosTaskOutcomeOf(result: Any?): IosTaskOutcome? = when (result) {
  is TaskSuccessResult -> when {
    result.isFromCache -> IosTaskOutcome.FROM_CACHE
    result.isUpToDate -> IosTaskOutcome.UP_TO_DATE
    else -> IosTaskOutcome.EXECUTED
  }
  is TaskSkippedResult -> IosTaskOutcome.SKIPPED
  is TaskFailureResult -> IosTaskOutcome.FAILED
  else -> null
}
