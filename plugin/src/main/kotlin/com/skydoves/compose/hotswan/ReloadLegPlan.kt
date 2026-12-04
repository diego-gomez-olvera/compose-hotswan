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
package com.skydoves.compose.hotswan

/**
 * Per-leg progress reporting off the one Gradle reload invocation.
 *
 * The legs (Android, Desktop, iOS) run in parallel: they live in different Gradle projects and builds
 * use `org.gradle.parallel`. What is serial is the verdict: `invokeGradleHotReload` has one `waitFor`, so
 * no terminal outcome exists until the slowest leg exits. This file lets a leg that finished early say so,
 * but only when the marker provably belongs to that leg.
 *
 * Two things must hold before a marker may be attributed to a leg:
 *  - attribution: no other leg emits into the marker's namespace. `hotReload:` markers come from
 *    `HotReloadTask`, which serves both the Android and the Desktop leg, so with both present an untagged
 *    marker cannot be named.
 *  - completion: one marker means the whole leg is done. That fails when a namespace has several
 *    emitters: two Android modules each run their own `hotReload<Variant>` task, and the iOS task loops
 *    every UDID of a comma-separated `-PhotswanIosUdid` and prints an outcome per simulator.
 * Neither can be recovered from the stream: under `-q` Gradle prints no per-task boundary, and
 * `Execution failed for task '...'` (read by [legForFailedTask]) is not echoed ([shouldEchoGradleLine]).
 * [ReloadLegSlot.canReportIndependently] decides both from the invocation's own task list plus the
 * simulator count; [perLegVerdict] returns `null` for a marker whose namespace has more than one reporter.
 * Silence beats a note that names the wrong runtime.
 *
 * The Gradle emit site also tags its `hotReload:` markers `leg=android` / `leg=desktop`
 * ([HOT_RELOAD_LEG_TAG]). With a tag, attribution is a fact, and only completion is left to check, per
 * target ([ReloadLegSlot.isSoleReporterForTarget]), so a three-leg reload can report the leg that finished
 * first and name the ones still running, while the multi-emitter cases stay muted. The IDE and the Gradle
 * plugin are published separately, so an untagged marker keeps the namespace rule unchanged; the tag branch
 * is entered only when the token is present.
 *
 * Deliberately not here:
 *  - No early terminal state. `HotSwanService` leaves `RELOADING`, sets `lastReloadResult` /
 *    `ReloadOutcome`, re-anchors the literal fast-path baseline and takes its snapshot exactly once, from
 *    the aggregate. A per-leg [HotReloadService.Result] published mid-stream would let the MCP surface read
 *    a non-terminal answer, and the baseline would record a reload the iOS leg had not finished.
 *  - Only monotone facts are announced. A leg's `applied, reloadedCount=N` can be followed by refinements
 *    (`device-verdict`, `rendered`, `partial`, `withheld`) that move the aggregate from green to amber, so
 *    the note states the leg's own already-echoed fact and which targets are still working, never a
 *    verdict. See [perLegVerdict].
 */
internal enum class ReloadMarkerNamespace {
  /** `hotReload: ...`, emitted by `HotReloadTask`, which serves both the Android and the Desktop leg. */
  HOT_RELOAD,

  /**
   * `hotswan-ios: ...`: within a reload invocation this is `HotReloadIosTask`'s alone. The iOS dynamic
   * cache tasks print `hotswan-ios: cached/delta/linked/klib` into the same namespace, but none of them
   * prints an accepted head, and no Android or Desktop task ever prints it.
   */
  HOTSWAN_IOS,
}

/**
 * One reload target of a single Gradle invocation.
 *
 * Named `...Target` rather than `...Kind` on purpose: `com.skydoves.compose.hotswan.receipt.ReloadLegKind`
 * exists one package down with an overlapping constant set (`ANDROID`, `DESKTOP`, plus `IOS` / `UNKNOWN`),
 * and a root-package twin would let an explicit import silently bind the wrong enum in a file that uses
 * both.
 *
 * [displayName] is what the user is told; [IOS_FAST] and [IOS_FULL] share one because they are two routes
 * to the same simulator and never coexist in one invocation.
 */
internal enum class ReloadLegTarget(val displayName: String, val namespace: ReloadMarkerNamespace) {
  ANDROID("Android", ReloadMarkerNamespace.HOT_RELOAD),
  DESKTOP("Desktop", ReloadMarkerNamespace.HOT_RELOAD),

  /** The link-free socket leg (`...IosSimulatorArm64Fast`). Can finish before the Android push. */
  IOS_FAST("iOS simulator", ReloadMarkerNamespace.HOTSWAN_IOS),

  /** The Kotlin/Native link and framework-copy warm restart (`...IosSimulatorArm64`). The slow one. */
  IOS_FULL("iOS simulator", ReloadMarkerNamespace.HOTSWAN_IOS),
}

/**
 * The suffix `HotReloadService.run` appends to the full iOS reload task to name the link-free fast task.
 * A constant so the producer and [reloadLegTargetForTask] cannot drift apart.
 */
internal const val IOS_FAST_RELOAD_TASK_NAME_SUFFIX: String = "Fast"

/**
 * The suffix of the resident reload task (`hotswanReload<Target>Resident`): a one-file compile of the changed
 * sources in a warm worker, in place of the module compile, delivered through the reload delta.
 */
internal const val IOS_RESIDENT_RELOAD_TASK_NAME_SUFFIX: String = "Resident"

/** The Gradle side's opt-in, without which the resident compile refuses. */
internal const val IOS_RESIDENT_GRADLE_PROPERTY: String = "-PhotswanIosResident=true"

/**
 * The head of a resident reload that did not happen (`HotReloadIosTask`'s own constant, in a separately published
 * module, so a test that reads that source pins it). The save then belongs to the instant reload.
 */
internal const val IOS_RESIDENT_UNAVAILABLE_HEAD: String = "hotswan-ios: resident reload unavailable: "

/**
 * Whether this reload tries a resident save first. Only when the user opted in, the pre-gate kept the instant
 * leg, and iOS is the only leg: a multi-leg invocation's outcome parsing and fallbacks are built around the Fast
 * leg, and a resident miss costs one more Gradle invocation, which an Android leg in the same save would pay too.
 * [unsupported] is this session's finding that the project's Gradle plugin has no resident task, and
 * [deltaTierLatched] is [IosResidentLatch]'s: the app runs a delivered framework, which no delta reaches.
 */
internal fun iosResidentFirst(
  optedIn: Boolean,
  unsupported: Boolean,
  preGateSkipsPhase1: Boolean,
  iosFastTasks: List<String>,
  otherLegs: Boolean,
  deltaTierLatched: Boolean = false,
): Boolean =
  optedIn && !unsupported && !preGateSkipsPhase1 && iosFastTasks.isNotEmpty() && !otherLegs && !deltaTierLatched

/**
 * The resident warm-up task beside a module's iOS compile (`:m:compileKotlinIosSimulatorArm64` ->
 * `:m:hotswanIosResidentWarmupIosSimulatorArm64`), or `null` for a task that is not a Kotlin compile of a target.
 */
internal fun iosResidentWarmupTaskFor(compileTask: String): String? {
  val name = compileTask.substringAfterLast(':')
  val target = name.removePrefix("compileKotlin").takeIf { it != name && it.isNotEmpty() } ?: return null
  return compileTask.substringBeforeLast(':', "") + ":" + IOS_RESIDENT_WARMUP_TASK_PREFIX + target
}

internal const val IOS_RESIDENT_WARMUP_TASK_PREFIX: String = "hotswanIosResidentWarmup"

/**
 * The warm-up's `-P` naming the file the IDE has open, or nothing for no file or one that is not Kotlin. The task
 * warms that file first when the installed build compiled it, since compiling one file warms little of another's.
 */
internal fun iosWarmupSourceArgs(selectedFile: String?): List<String> =
  selectedFile?.takeIf { it.endsWith(".kt") }?.let { listOf("-P$IOS_WARMUP_SOURCE_PROPERTY=$it") }.orEmpty()

/** `InterpreterCompilerGradlePlugin`'s own property name, in a separately published module. */
internal const val IOS_WARMUP_SOURCE_PROPERTY: String = "hotswanIosWarmupSource"

/** The warm-up's lines: `IosResidentCompile.kt`'s own constants in a separately published module (pinned by a test). */
internal const val IOS_RESIDENT_WARMED_HEAD: String = "hotswan-ios: resident compiler warmed in "
internal const val IOS_RESIDENT_WARMUP_SKIPPED_HEAD: String = "hotswan-ios: resident warm-up skipped: "
internal const val IOS_RESIDENT_DELTA_WARMED_HEAD: String = "hotswan-ios: resident delta build warmed in "
internal const val IOS_RESIDENT_DELTA_WARMUP_SKIPPED_HEAD: String = "hotswan-ios: resident delta warm-up skipped: "

/**
 * What the delta compiler's warm-up reports, from its steps' own lines: the unit compile's, then the delta build's.
 * The compiler is the konan worker every iOS delta builds in, a resident save's unit compile too, so the words name
 * it that way whether resident saves are on or off. A missing line means a HotSwan Gradle plugin older than this
 * IDE plugin, or a step that never ran; either way what it would have warmed starts cold.
 */
internal fun iosResidentWarmupNote(secs: Double, gradleOutput: String): String {
  val lines = gradleOutput.lineSequence().map { it.trim() }.toList()
  fun after(head: String) = lines.firstOrNull { it.startsWith(head) }?.removePrefix(head)
  val unit = after(IOS_RESIDENT_WARMED_HEAD)
    ?: return after(IOS_RESIDENT_WARMUP_SKIPPED_HEAD)?.let { "iOS delta compiler warm-up skipped ($it): the first save starts it cold" }
      ?: (
        "iOS delta compiler warm-up ran for ${"%.1f".format(secs)}s and reported nothing (a HotSwan Gradle plugin older " +
          "than this IDE plugin?): the first save starts it cold"
        )
  val delta = after(IOS_RESIDENT_DELTA_WARMED_HEAD)?.let { "a delta build in $it: the first save starts it warm" }
    ?: after(IOS_RESIDENT_DELTA_WARMUP_SKIPPED_HEAD)?.let { "no delta build ($it), so the first save's delta build starts cold" }
    ?: "no delta step reported (a HotSwan Gradle plugin older than this IDE plugin?), so the first save's delta build starts cold"
  return "iOS delta compiler warmed: a unit compile in $unit, $delta"
}

/** One step of the IDE's iOS pre-warm chain. */
internal enum class IosPrewarmStep { WORKER, COMPILE, LINK }

/**
 * The pre-warm chain's order: what the session's first save needs most goes first, because that save cancels
 * whatever is left of the chain. With resident saves on, the first save compiles its unit and builds its delta in
 * the konan worker, so the worker's warm-up leads. With them off, a Fast save's module compile runs in the daemon's
 * own compiler and only its delta build in the worker, so the compile pre-warm leads. The link pre-warm serves a
 * full reload, the rarer route, and goes last either way.
 */
internal fun iosPrewarmChain(residentSaves: Boolean): List<IosPrewarmStep> = if (residentSaves) {
  listOf(IosPrewarmStep.WORKER, IosPrewarmStep.COMPILE, IosPrewarmStep.LINK)
} else {
  listOf(IosPrewarmStep.COMPILE, IosPrewarmStep.WORKER, IosPrewarmStep.LINK)
}

/**
 * Resident saves wait for the app's next launch once a framework was delivered to it. A delivered framework is a
 * second Kotlin world the delta cannot reach, and the device refuses every later delta until the app is launched
 * again (`delta-superseded`). A resident save rides only the delta, so each attempt in between would be refused after
 * its compile and then pay the instant reload as well.
 *
 * Read with the app's launch stamp, its container marker's mtime, which a cold launch rewrites and a warm restart
 * does not. An unknown stamp (`0`) keeps the latch: the save still lands through the instant reload.
 */
internal class IosResidentLatch {
  @Volatile private var deliveredAtMs: Long = 0L

  /** Fold one Gradle invocation's iOS output in. */
  fun record(output: String, nowMs: Long) {
    if (IosOutcomeMarkers.DELIVERED in output) deliveredAtMs = nowMs
  }

  /** Whether the apps a delivery reached may still run it; [launchStampMs] is asked only while one is remembered. */
  fun latched(launchStampMs: () -> Long): Boolean {
    val at = deliveredAtMs
    if (at == 0L) return false
    if (launchStampMs() > at) {
      deliveredAtMs = 0L
      return false
    }
    return true
  }
}

/** What a resident attempt decided; see [iosResidentDecision]. */
internal sealed interface IosResidentDecision {
  /**
   * The attempt stands: it applied, its instant leg missed and the full reload follows as for the Fast leg, or it was
   * cancelled.
   */
  object Took : IosResidentDecision

  /** The instant reload takes the save, for [reason]. */
  data class Fallback(val reason: String) : IosResidentDecision

  /** The project's Gradle plugin has no resident task: fall back, and stop trying for this session. */
  object Unsupported : IosResidentDecision
}

/**
 * What to do after a resident attempt, from its result and its output. A named refusal
 * ([IOS_RESIDENT_UNAVAILABLE_HEAD]) and a failure both hand the save to the instant reload: the resident path is an
 * accelerator and must never be the reason a save does not land. An instant-leg miss the resident task itself
 * reported stands, because the Fast task would miss the same edit, and the full reload follows. So does a
 * cancelled attempt ([message]): the user stopped this save, and nothing may start another build for it.
 */
internal fun iosResidentDecision(ok: Boolean, fastMissed: Boolean, output: String?, message: String = ""): IosResidentDecision {
  if (reloadWasCancelled(message)) return IosResidentDecision.Took
  val text = output.orEmpty()
  if (Regex("""[Tt]ask '[^']*$IOS_RESIDENT_RELOAD_TASK_NAME_SUFFIX' not found""").containsMatchIn(text)) {
    return IosResidentDecision.Unsupported
  }
  text.lineSequence().firstOrNull { IOS_RESIDENT_UNAVAILABLE_HEAD in it }?.let { line ->
    return IosResidentDecision.Fallback(line.substringAfter(IOS_RESIDENT_UNAVAILABLE_HEAD).trim())
  }
  return when {
    ok || fastMissed -> IosResidentDecision.Took
    else -> IosResidentDecision.Fallback("the resident reload did not complete")
  }
}

/**
 * The `-P` property carrying the target simulator UDID(s), comma-separated. `HotReloadService.run` writes it and
 * [iosSimulatorCountFromGradleArgs] reads it back.
 */
internal const val IOS_UDID_GRADLE_PROPERTY_PREFIX: String = "-PhotswanIosUdid="

/**
 * How many simulators this invocation's iOS task will report for, i.e. how many times it can print an outcome
 * head. `HotReloadIosTask` splits [IOS_UDID_GRADLE_PROPERTY_PREFIX] on `,` and delivers to each UDID in turn, so
 * N selected simulators are N independent reporters behind one task path.
 *
 * Absent or blank means 1: `HotReloadIosTask` throws `hotswan-ios: no simulator UDID` before it delivers
 * anything, a task that throws prints no accepted head, and 1 keeps the ordinary single-simulator reload
 * nameable.
 */
internal fun iosSimulatorCountFromGradleArgs(extraArgs: List<String>): Int =
  extraArgs.firstOrNull { it.startsWith(IOS_UDID_GRADLE_PROPERTY_PREFIX) }
    ?.removePrefix(IOS_UDID_GRADLE_PROPERTY_PREFIX)
    ?.split(',')
    ?.count { it.isNotBlank() }
    ?.coerceAtLeast(1)
    ?: 1

/**
 * A leg of the plan: its target, the task path(s) that make it up, and whether it is the sole reporter
 * in its marker namespace.
 *
 * @property canReportIndependently exactly one reporter emits into this leg's marker namespace across the
 *   whole invocation, so a marker from that namespace provably belongs to this leg and means the leg is
 *   finished. False whenever Android and Desktop both run, whenever a leg spans several modules, and
 *   whenever the iOS task targets several simulators. [perLegVerdict] reads this field rather than
 *   re-deriving the rule.
 * @property isSoleReporterForTarget exactly one reporter emits for this target: the completion half of
 *   [canReportIndependently] without the attribution half. Unsound by itself (on a three-leg reload both
 *   Android and Desktop are the sole reporter for their own target, and a bare `hotReload: applied` still
 *   cannot be told apart); sound only for a line that names its leg ([HOT_RELOAD_LEG_TAG]), which is the
 *   only place [perLegVerdict] reads it.
 */
internal data class ReloadLegSlot(
  val target: ReloadLegTarget,
  val tasks: List<String>,
  val canReportIndependently: Boolean,
  val isSoleReporterForTarget: Boolean = canReportIndependently,
)

/**
 * Which reload leg a requested Gradle task path belongs to, or `null` for a task that is no push leg.
 *
 * Reuses [isIosReloadTaskPath] / [legForFailedTask] so the plan and the failure attribution cannot
 * disagree about what `hotswanReload...` vs `hotReload...` means.
 */
internal fun reloadLegTargetForTask(taskPath: String): ReloadLegTarget? = when {
  isIosReloadTaskPath(taskPath) ->
    if (taskPath.substringAfterLast(':').let {
        it.endsWith(IOS_FAST_RELOAD_TASK_NAME_SUFFIX) || it.endsWith(IOS_RESIDENT_RELOAD_TASK_NAME_SUFFIX)
      }
    ) {
      ReloadLegTarget.IOS_FAST
    } else {
      ReloadLegTarget.IOS_FULL
    }

  else -> when (legForFailedTask(taskPath)) {
    ReloadLeg.ANDROID -> ReloadLegTarget.ANDROID
    ReloadLeg.DESKTOP -> ReloadLegTarget.DESKTOP
    ReloadLeg.UNKNOWN -> null
  }
}

/**
 * The pure leg plan. One slot per distinct target present in this invocation's task list, in first-seen
 * order, with [ReloadLegSlot.canReportIndependently] resolved from the reporter count of the slot's whole
 * marker namespace.
 *
 * Several modules can contribute to one leg (a multi-module Android reload runs several
 * `hotReload<Variant>` tasks): they are one slot, because the leg is the target, not the module, but they
 * are several reporters, so the leg loses the right to speak.
 *
 * Non-push tasks (`compileDebugKotlin`, `verify<V>ComposableSiblingShape`, ...) are dropped: they belong to
 * no leg, and counting them would make the plan claim a target that has no runtime.
 *
 * @param iosSimulatorCount reporters behind the single iOS task path; see [iosSimulatorCountFromGradleArgs].
 */
internal fun reloadLegPlan(tasks: List<String>, iosSimulatorCount: Int = 1): List<ReloadLegSlot> {
  val byTarget = LinkedHashMap<ReloadLegTarget, MutableList<String>>()
  for (task in tasks) {
    val target = reloadLegTargetForTask(task) ?: continue
    byTarget.getOrPut(target) { mutableListOf() } += task
  }
  fun reporters(target: ReloadLegTarget, taskCount: Int): Int = when (target.namespace) {
    ReloadMarkerNamespace.HOTSWAN_IOS -> taskCount * iosSimulatorCount.coerceAtLeast(1)
    ReloadMarkerNamespace.HOT_RELOAD -> taskCount
  }
  val reportersPerNamespace = byTarget.entries
    .groupingBy { it.key.namespace }
    .fold(0) { acc, (target, legTasks) -> acc + reporters(target, legTasks.size) }
  return byTarget.map { (target, legTasks) ->
    ReloadLegSlot(
      target = target,
      tasks = legTasks.toList(),
      canReportIndependently = reportersPerNamespace.getValue(target.namespace) == 1,
      isSoleReporterForTarget = reporters(target, legTasks.size) == 1,
    )
  }
}

/**
 * The `leg=<target>` tag the Gradle emit site appends to a `hotReload:` marker.
 *
 * `hotReload:` is shared by the Android and the Desktop leg, which is why
 * [ReloadLegSlot.canReportIndependently] mutes a three-leg reload. When the producer names the leg on the
 * line itself, only the completion half of the rule is left to check ([ReloadLegSlot.isSoleReporterForTarget]).
 *
 * Matched anywhere in the line rather than at a fixed column: the marker's contract is its ASCII head plus
 * its `key=value` tail (`reloadedCount=<N>`), and pinning a position would couple the IDE to a formatting
 * choice in a separately published artifact. End-of-line anchoring is no alternative: `find` is leftmost,
 * so it would be hijacked by free text after the tag instead of before it.
 *
 * The left boundary is whitespace, not `\b`: `\b` also fires next to `/`, `:`, `.` and `-`, so a file path
 * (`/Users/x/leg=desktop`), a Gradle path (`:app:leg=desktop`) or a dotted name (`a.leg=desktop`) would read
 * as the producer naming a leg.
 *
 * The value is captured whole (`\S*`), so a malformed value (`leg=desktop/app`) reaches
 * [hotReloadLegTargetForTag] and is refused. Matching nothing instead would fall through to the untagged
 * inference, which on an Android-only plan reports the line's own `desktop` as Android. Pinned by
 * `ReloadResponsivenessTest`.
 *
 * Whitespace-delimiting is sound only while the applied line carries no free text that could contain another
 * `leg=` token: `HotReloadMarkers.applied` states that invariant and `HotReloadMarkerContractTest` enforces it
 * on the producer side. The two artifacts are published separately, so each end must hold on its own.
 */
private val HOT_RELOAD_LEG_TAG: Regex = Regex("""(?<![^\s])leg=(\S*)""")

/**
 * The [ReloadLegTarget] a [HOT_RELOAD_LEG_TAG] token names, or `null` for a spelling this IDE build does
 * not know.
 *
 * `null` deliberately does not fall back to the untagged rule. A line that names a leg this build cannot
 * map is evidence against the untagged inference: an Android-only plan would otherwise attribute a
 * `leg=jvm` marker to Android. Refusing costs one progress note.
 *
 * An empty value (`leg=`) and a malformed one (`leg=desktop/app`) reach here for the same reason: the
 * producer wrote the key, so the line is making a claim about its origin, and a claim this build cannot
 * read is not licence to guess.
 */
private fun hotReloadLegTargetForTag(tag: String): ReloadLegTarget? = when (tag.lowercase()) {
  "android" -> ReloadLegTarget.ANDROID
  "desktop" -> ReloadLegTarget.DESKTOP
  else -> null
}

/**
 * One leg's stream-observable terminal outcome.
 *
 * @property leg the leg the marker provably belongs to. An unattributable marker yields no [LegVerdict].
 * @property summary the already-echoed fact the marker carries, in the user's words.
 */
internal data class LegVerdict(val leg: ReloadLegTarget, val summary: String)

/** `hotReload: applied ... reloadedCount=<N>` on one line, anchored on the ASCII head like [parseReloadSignals]. */
private val LEG_APPLIED_COUNT: Regex =
  Regex(Regex.escape(HotReloadOutcomeMarkers.APPLIED_HEAD) + """[^\n]*?reloadedCount=(\d+)""")

/**
 * Per-leg verdict from a single streamed line: the streaming twin of [parseReloadSignals], which can only
 * answer once the whole output is in hand.
 *
 * Returns non-null only when all three hold:
 *  1. the head is terminal for its leg: the leg has finished the work the user is waiting on;
 *  2. it is monotone: no later line in the same invocation can retract it;
 *  3. the leg can be named ([ReloadLegSlot.canReportIndependently], or a [HOT_RELOAD_LEG_TAG] plus
 *     [ReloadLegSlot.isSoleReporterForTarget]), read from the plan rather than re-derived.
 *
 * So the accepted head set is small:
 *  - [HotReloadOutcomeMarkers.APPLIED_HEAD] with a count: the fast legs' success. The count is a fact about
 *    classes that were registered; the later `partial` / `withheld` / `not-rendered` riders speak about other
 *    classes and about the composition, and never take it back. `reloadedCount=0` is accepted because
 *    `parseReloadOutcome` keeps that shape a plain green (`reloaded (0 class(es))`).
 *  - [IosOutcomeMarkers.RELOADED] with `instantly (N update(s)` and N > 0: a socket push that landed, the one
 *    iOS shape that can beat the Android push. Either iOS task prints it (the full task's own socket attempt
 *    returns immediately when it succeeds), so it is terminal for whichever leg is in the plan. `N == 0` is
 *    refused: the aggregate treats an accepted push that installed nothing as not having reached the
 *    simulator (`IOS_ZERO_UPDATE_NOTE` in the mixed composer; `nothingApplied` when iOS is the only leg).
 *  - Nothing else. `hotReload: partial` carries no reloaded count, and is printed only after `applied`.
 *
 * [IosOutcomeMarkers.DELIVERED] is excluded because it is retractable: the iOS task loops every UDID of a
 * comma-separated `-PhotswanIosUdid`, and one simulator's `delivered` can be followed by another's
 * `delivery NOT consumed`. The remaining heads (`nothing-applied`, `no-classes`, `instant reload unavailable`,
 * `delivery NOT consumed`) are already echoed live by [shouldEchoGradleLine] and owned by the aggregate;
 * restating them under a ⚡ would read as a success for outcomes that are not one.
 *
 * [plan] gates both families the way `iosInvolved` gates [parseIosLegSignals]: a marker whose namespace has
 * no leg in this invocation is inert, so a stray substring can never invent a target.
 */
internal fun perLegVerdict(line: String, plan: List<ReloadLegSlot>): LegVerdict? {
  // Gradle prefixes a failure cause with `> `. No accepted head is printed as a failure cause, so stripping
  // one is defensive only.
  val head = line.trim().removePrefix("> ").trimStart()

  /**
   * The leg this marker provably belongs to, or null when it cannot be named.
   *
   * The tag is read only for [ReloadMarkerNamespace.HOT_RELOAD], the namespace with an attribution problem
   * (Android and Desktop share it) and the one the producer tags. No Android or Desktop task prints
   * `hotswan-ios:`, so a stray tag on an iOS line must not change what it reports. With no tag present,
   * the namespace rule applies.
   */
  fun namedLeg(namespace: ReloadMarkerNamespace): ReloadLegTarget? {
    if (namespace == ReloadMarkerNamespace.HOT_RELOAD) {
      val tag = HOT_RELOAD_LEG_TAG.find(head)?.groupValues?.get(1)
      if (tag != null) {
        val tagged = hotReloadLegTargetForTag(tag) ?: return null
        // The tag settles attribution; the plan still has to settle completion: a leg spanning two modules
        // prints two `applied` markers, both tagged the same, and the first must not retire it. The
        // namespace check keeps a foreign tag from inventing a target in the wrong family.
        return plan.firstOrNull {
          it.target == tagged && it.target.namespace == namespace && it.isSoleReporterForTarget
        }?.target
      }
    }
    return plan.firstOrNull { it.target.namespace == namespace && it.canReportIndependently }?.target
  }

  if (head.startsWith(HotReloadOutcomeMarkers.APPLIED_HEAD)) {
    val leg = namedLeg(ReloadMarkerNamespace.HOT_RELOAD) ?: return null
    val count = LEG_APPLIED_COUNT.find(head)?.groupValues?.get(1)?.toIntOrNull() ?: return null
    return LegVerdict(leg, "applied $count class(es)")
  }
  if (head.startsWith(IosOutcomeMarkers.RELOADED)) {
    val leg = namedLeg(ReloadMarkerNamespace.HOTSWAN_IOS) ?: return null
    val updates = IOS_INSTANT_UPDATE_COUNT.find(head)?.groupValues?.get(1)?.toIntOrNull() ?: return null
    if (updates == 0) return null
    return LegVerdict(leg, "reloaded instantly ($updates update(s))")
  }
  return null
}

/**
 * The tool-window line for one leg's report, or `null` when there is nothing to say.
 *
 * `null` on an empty [stillPending] is the minimality rule: the note tells the user who they are still
 * waiting for, so the last leg to report never produces one. That keeps every single-reporter invocation
 * silent (Android-only, Desktop-only, iOS-only, the phase-2 iOS fallback, and Android plus Desktop, whose
 * shared namespace never reports).
 *
 * A leg that cannot report stays in [stillPending]: the IDE does not learn when it finished.
 *
 * Keyword-free on purpose: [classifyLogColor] reads prose, and `failed` / `error` / `partial` / `skipped` /
 * `nothing applied` in this line would repaint a progress note as a verdict.
 */
internal fun legProgressLine(verdict: LegVerdict, stillPending: List<ReloadLegTarget>): String? {
  if (stillPending.isEmpty()) return null
  val pending = stillPending.map { it.displayName }.distinct().joinToString(", ")
  return "⚡ ${verdict.leg.displayName} ${verdict.summary} — still running: $pending…"
}

/**
 * Where a leg's verdict goes. Injected so the reader's behaviour is unit-testable with a deterministic fake;
 * the production sink renders through [legProgressLine] into the tool-window `log`.
 */
internal fun interface LegVerdictSink {
  /**
   * @param verdict the leg that just reported.
   * @param stillPending every leg of the plan that has not reported yet, in plan order. May be empty for
   *   the last reporter, which [legProgressLine] renders as nothing to say.
   */
  fun onLegReported(verdict: LegVerdict, stillPending: List<ReloadLegTarget>)
}

/**
 * One Gradle invocation, per-leg reporting: the impure half of this file.
 *
 * Driven line by line from the existing stdout reader thread ([readGradleStdout]), with no new thread or
 * process and no change to the command line. It turns the first terminal marker of each nameable leg into
 * one [LegVerdictSink] call.
 *
 * Claiming the leg and reading off who is left must be one atomic step: a bare `compareAndSet` would latch
 * correctly and still let two threads each see the other's claim and both conclude nobody is left, losing
 * the note. The monitor is held only for that step, never across the sink callback, and the pure
 * [perLegVerdict] runs outside it, so lines that match nothing never take the lock.
 *
 * A leg reports at most once.
 */
internal class ReloadLegProgressReader(
  private val plan: List<ReloadLegSlot>,
  private val sink: LegVerdictSink,
) {
  private val allLegs: List<ReloadLegTarget> = plan.map { it.target }
  private val reported: MutableSet<ReloadLegTarget> = LinkedHashSet()

  /** Feeds one raw stdout line. Cheap for the lines that match nothing. */
  fun onLine(rawLine: String) {
    val verdict = perLegVerdict(rawLine, plan) ?: return
    val stillPending = synchronized(this) {
      if (!reported.add(verdict.leg)) return
      allLegs.filterNot { it in reported }
    }
    sink.onLegReported(verdict, stillPending)
  }
}
