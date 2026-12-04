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
package com.skydoves.compose.hotswan.palette

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.skydoves.compose.hotswan.HotSwanService
import com.skydoves.compose.hotswan.HotSwanSettings
import com.skydoves.compose.hotswan.LogEntry
import com.skydoves.compose.hotswan.bridge.BridgePathGuard
import com.skydoves.compose.hotswan.pickAdbSerialOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * Orchestrates the Palette explore loop.
 *
 * Auto mode rewrites the theme's source and lets the ordinary hot-reload pipeline carry each variant,
 * the same route manual mode, preview, apply and reset use. The literal fast path cannot carry this
 * shape: `LiteralWrapTransformer` only wraps constants inside a `@Composable` body, and a top-level
 * `val X = Color(0x...)` initializer is baked into a static field, so no literal key exists for it
 * (`LiteralDiffAnalyzer` refuses the shape for the same reason; see `PaletteThemeDetector`). The device
 * would still acknowledge such a patch, because `Interpreter.applyLiteralPatch` counts map insertions,
 * not screen changes.
 *
 * A rewrite landing in the document does not prove the screen moved: the app may not be running,
 * HotSwan may be stopped, or the theme's module may lack the Gradle plugin. So every variant is
 * compared against the baseline frame with [PaletteScreenSignature], each snapshot carries its own
 * `screenChanged` verdict, and an explore in which no variant moved the screen is refused by name.
 *
 * Flow:
 *  1. [explore] validates the caller's parameters ([PaletteRequestRules]), resolves the theme's
 *     colour declarations, captures a baseline frame, and remembers each target file's pristine text.
 *  2. For each variant: rewrite every target file from the pristine baseline (never from the previous
 *     variant, or offsets would drift), save, wait for the screen to move, capture, record a verdict.
 *  3. Restore the baseline text in a `finally`, so a refusal never leaves the user's theme on the
 *     last variant tried.
 *  4. Return the live web URL, the per-variant verdicts, and any parameter notes.
 *
 * [apply] commits the pick and then clears the session, so the web UI's `beforeunload` reset cannot
 * revert what the user just committed.
 */
@Service(Service.Level.PROJECT)
class PaletteService(private val project: Project) {

  private val activeSession = AtomicReference<Session?>(null)

  /** Palette declining to do something, with a reason meant for the caller. Never a crash. */
  class PaletteRefusal(message: String) : IllegalStateException(message)

  /** A boolean plus the reason it is false, so a caller never has to report a failure without one. */
  data class ActionResult(val ok: Boolean, val reason: String = "") {
    companion object {
      val OK = ActionResult(true)
      fun failed(reason: String) = ActionResult(false, reason)
    }
  }

  /**
   * The text Palette itself last wrote to each file it owns in this session.
   *
   * Every write is checked against this map. Without it, `resetToBaseline` (which the web grid fires
   * from `beforeunload`, with no user intent) would overwrite the file with a baseline captured minutes
   * earlier, reverting edits the user made in the meantime.
   */
  private val lastWritten = AtomicReference<Map<String, String>>(emptyMap())

  /**
   * One explore at a time.
   *
   * `BridgeClient.request` retries a failed POST, and its 120s read timeout is inside the worst case of
   * a five-variant explore. A retry landing mid-explore would capture the first explore's variant text as
   * the second one's baseline, and the last `finally` to run would restore that, leaving the user's
   * theme on a palette they never picked.
   */
  private val exploring = java.util.concurrent.atomic.AtomicBoolean(false)

  data class VariantSnapshot(
    val variantId: String,
    val name: String,
    val description: String,
    val screenshotPath: String,
    val screenshotId: Int,
    /** Up to 4 hex color strings for the palette swatch row. */
    val swatches: List<String> = emptyList(),
    /**
     * Auto sessions: whether the device screen actually differed from the baseline frame.
     * Null in manual sessions, where the caller owns the screenshots and Palette measured nothing.
     */
    val screenChanged: Boolean? = null,
    /** Human-readable form of [screenChanged], including the measured distance. */
    val verdict: String = "",
  )

  data class Session(
    val manual: Boolean,
    val themeRelativePath: String,
    val literals: List<PaletteThemeDetector.ColorLiteral>,
    val variants: List<PaletteVariantGenerator.Variant>,
    val snapshots: List<VariantSnapshot>,
    val startedAt: Long = System.currentTimeMillis(),
    /** Manual mode only. variantId -> ordered edits to apply when picking that variant. */
    val manualEdits: Map<String, List<ManualEdit>> = emptyMap(),
    /** Absolute file path -> text when the session opened. Used by [resetToBaseline] and by every rewrite. */
    val baselineContents: Map<String, String> = emptyMap(),
  )

  data class ManualEdit(
    /** Absolute path to the .kt source file. */
    val file: String,
    /** Original text to find. Should be unique enough within the file. */
    val find: String,
    /** New text to replace it with. */
    val replace: String,
  )

  data class ExploreResult(
    val sessionId: String,
    val themeFile: String,
    val variantCount: Int,
    /** How many variants were proven to change the device screen. */
    val confirmedCount: Int,
    val webUrl: String,
    val snapshots: List<VariantSnapshot>,
    /** How each caller-supplied parameter was treated. Never empty when a parameter was not honoured. */
    val notes: List<String> = emptyList(),
  )

  fun currentSession(): Session? = activeSession.get()

  /**
   * Registers a manually prepared list of variants (typically built by an MCP agent that made its own
   * source edits and screenshots) so they can be shown in the palette comparison grid.
   *
   * Unlike [explore], this does not touch the device, rewrite source or detect a theme file; it only
   * serves the grid. `screenChanged` is null on every snapshot because Palette measured nothing here.
   *
   * When the user picks a variant in the web UI, the selection is recorded in the decision history
   * (`hotswan_get_decision_history`), and the caller re-applies the corresponding source edit unless
   * the variant was registered with `edits`.
   */
  fun showManualVariants(variants: List<ManualVariant>): ExploreResult {
    // Before anything is read or registered: the whole request is refused if one edit leaves the project.
    editsOutsideProjectRefusal(variants.flatMap { it.edits }.map { it.file })?.let { refuse(it) }
    val captured = variants.mapIndexed { idx, v ->
      VariantSnapshot(
        variantId = v.id ?: "manual-$idx",
        name = v.name,
        description = v.description,
        screenshotPath = v.screenshotPath,
        screenshotId = -1,
        swatches = v.swatches,
        screenChanged = null,
        verdict = "manual session — screenshots supplied by the caller, not measured by Palette",
      )
    }

    val editsByVariantId = mutableMapOf<String, List<ManualEdit>>()
    val baselineContents = mutableMapOf<String, String>()
    for ((idx, v) in variants.withIndex()) {
      val variantId = v.id ?: "manual-$idx"
      if (v.edits.isNotEmpty()) editsByVariantId[variantId] = v.edits
      for (edit in v.edits) {
        if (edit.file !in baselineContents) {
          val f = File(edit.file)
          // Normalized for the same reason the auto baseline is: this text is fed back through
          // `Document.setText` on reset, and a Document rejects `\r`.
          if (f.exists()) baselineContents[edit.file] = normalizeLineSeparators(f.readText())
        }
      }
    }

    val session = Session(
      manual = true,
      themeRelativePath = MANUAL_MARKER,
      literals = emptyList(),
      variants = emptyList(),
      snapshots = captured,
      manualEdits = editsByVariantId,
      baselineContents = baselineContents,
    )
    activeSession.set(session)
    lastWritten.set(baselineContents)
    log("Palette: manual session registered with ${captured.size} variants, ${editsByVariantId.size} with edits")

    return ExploreResult(
      sessionId = session.startedAt.toString(),
      themeFile = MANUAL_MARKER,
      variantCount = captured.size,
      confirmedCount = 0,
      webUrl = webUrl(),
      snapshots = captured,
    )
  }

  data class ManualVariant(
    val id: String?,
    val name: String,
    val description: String,
    val screenshotPath: String,
    val edits: List<ManualEdit> = emptyList(),
    /** Optional palette swatches as hex strings (e.g. "#E8F4FA"). Up to 4 used by the grid UI. */
    val swatches: List<String> = emptyList(),
  )

  // Auto mode

  fun explore(request: PaletteExploreRequest): ExploreResult {
    if (!exploring.compareAndSet(false, true)) {
      refuse(
        "a palette explore is already running for this project. It rewrites the theme's source " +
          "files and restores them at the end, so a second one would capture the first one's " +
          "variant colours as its baseline. Wait for it to finish.",
      )
    }
    try {
      return exploreLocked(request)
    } finally {
      exploring.set(false)
    }
  }

  private fun exploreLocked(request: PaletteExploreRequest): ExploreResult {
    val baseDir = project.basePath?.let(::File)
      ?: refuse("the project's base path is not available, so Palette cannot locate a theme file")

    // Refuse before touching any source file: without a running watcher no save reaches the device,
    // and the refusal would only arrive after every variant had been rewritten.
    if (HotSwanService.getInstance(project).fileWatcher == null) {
      refuse(
        "HotSwan is not started for this project, so a source edit cannot reach the device and " +
          "every variant would look identical. Press Start (or Toggle HotSwan) and re-run.",
      )
    }

    // A refused explore must not leave the previous session live: its grid is still served at the
    // same webUrl, and its `beforeunload` reset would restore an older baseline over current files.
    activeSession.set(null)
    lastWritten.set(emptyMap())

    val allVariants = PaletteVariantGenerator.generate()
    val accepted = when (val verdict = PaletteRequestRules.validate(request, allVariants.size)) {
      is PaletteRequestVerdict.Rejected -> refuse(verdict.reason)
      is PaletteRequestVerdict.Accepted -> verdict
    }

    val scopeFile = accepted.scopeFile?.let(::File)
    if (scopeFile != null && !scopeFile.isFile) {
      refuse("scopeFile='${accepted.scopeFile}' is not a file that exists — pass an absolute path to a .kt source file, or omit it to auto-detect the theme.")
    }

    val themeInfo = PaletteThemeDetector.detect(baseDir, scopeFile)
      ?: refuse(
        if (scopeFile != null) {
          "no Material 3 colour declarations found in '${accepted.scopeFile}'. Palette needs " +
            "`val Name = Color(0xAARRGGBB)` declarations whose names appear as named arguments to a " +
            "lightColorScheme(...) / darkColorScheme(...) call somewhere in the project."
        } else {
          "no Material 3 theme detected. Palette needs a lightColorScheme(...) / darkColorScheme(...) " +
            "call whose named arguments refer to `val Name = Color(0xAARRGGBB)` declarations (they may " +
            "live in a different file, e.g. Theme.kt + Color.kt). Custom theme data classes, " +
            "colorResource(R.color.X) themes and KMP shared theme libraries do not match — generate " +
            "variants yourself and publish them with hotswan_show_palette_grid."
        },
      )

    val literals = themeInfo.literals.filter { it.tokenName != null }
    if (literals.isEmpty()) {
      refuse("theme file ${themeInfo.primaryFile.name} was found but none of its Color declarations map to a ColorScheme parameter")
    }

    val settings = HotSwanSettings.getInstance(project)
    val serial = pickAdbSerialOrNull(emptyList(), settings.getSelectedSerials())
      ?: refuse(
        "Palette auto mode needs an adb-attached device. It proves each variant by comparing the " +
          "device screen, and a Desktop (JVM) or iOS-simulator target has no adb screen. Capture " +
          "your own screenshots and publish them with hotswan_show_palette_grid instead.",
      )

    // Checked before anything is captured or written: a theme reached through a symlink to outside the
    // project would otherwise be refused at every write, restore included, and read as "not restored".
    editsOutsideProjectRefusal(literals.map { it.absolutePath }.distinct())?.let { refuse(it) }
    val baselineContents = readBaselineTexts(literals.map { it.absolutePath }.distinct())
    ensureScreenshotDir()

    val baselineBytes = grabScreen(serial)
      ?: refuse("could not capture a screenshot from device '${serial.ifEmpty { "<adb default>" }}' — is the device awake and authorized?")
    val baselineSignature = PaletteScreenSignature.of(baselineBytes)
      ?: refuse("the device screenshot could not be decoded as an image, so Palette cannot prove a variant changed anything")

    log("Palette: theme ${themeInfo.primaryFile.name}, ${literals.size} mapped tokens across ${baselineContents.size} file(s); exploring ${accepted.variantCount} variant(s)")

    val notes = accepted.notes.toMutableList()
    literals.groupBy { it.tokenName }.filterValues { it.size > 1 }.forEach { (token, group) ->
      // Both light and dark schemes are harvested, so several declarations can feed the same token. A
      // variant has one value per token, so applying it makes them equal; say so before `apply`.
      notes.add(
        "${group.joinToString(", ") { it.varName }} all feed the '$token' token (light and dark " +
          "schemes), so every variant gives them the same colour — applying one makes them identical.",
      )
    }
    val captured = mutableListOf<VariantSnapshot>()
    val chosen = allVariants.take(accepted.variantCount)

    val loopError: Throwable? = try {
      var reference = baselineSignature
      for (variant in chosen) {
        val targets = targetTexts(baselineContents, literals, variant)
        if (targets.none { it.value != baselineContents[it.key] }) {
          notes.add("variant '${variant.id}' was skipped: every mapped declaration already holds this variant's colour.")
          continue
        }
        val write = writeTexts(targets)
        if (!write.ok) {
          val why = write.refusal ?: "its source rewrite could not be written to the editor document."
          notes.add("variant '${variant.id}' was skipped: $why")
          continue
        }

        // The first variant pays for a cold compile. Both loops exit as soon as the screen moves, so the
        // larger budget only keeps a slow first reload from being reported as "this variant did nothing".
        val budget = if (captured.isEmpty()) FIRST_RELOAD_BUDGET_MS else RELOAD_BUDGET_MS
        val settled = awaitScreenChange(serial, reference, budget)
        val signature = settled?.second
        val distanceFromBaseline = PaletteScreenSignature.distance(signature, baselineSignature)
        val changed = signature != null && distanceFromBaseline >= PaletteScreenSignature.DISTINCT_THRESHOLD
        val entry = settled?.first?.let(::recordSnapshot)

        captured.add(
          VariantSnapshot(
            variantId = variant.id,
            name = variant.name,
            description = variant.description,
            screenshotPath = entry?.first ?: "",
            screenshotId = entry?.second ?: -1,
            swatches = swatchesForVariant(variant),
            screenChanged = changed,
            // Locale.ROOT: the default locale would render `Δ=3,5` in half of Europe.
            verdict = when {
              signature == null -> "no screenshot could be captured for this variant"
              changed -> "screen changed (Δ=%.1f vs baseline)".format(java.util.Locale.ROOT, distanceFromBaseline)
              else -> "screen did NOT change (Δ=%.1f vs baseline, below the %.1f threshold)"
                .format(java.util.Locale.ROOT, distanceFromBaseline, PaletteScreenSignature.DISTINCT_THRESHOLD)
            },
          ),
        )
        if (signature != null) reference = signature
      }
      null
    } catch (t: Throwable) {
      t
    }

    // Restore the project and know whether that succeeded: a restore that silently threw would leave
    // the user's theme on the last variant while the caller read an unrelated error.
    val restored = runCatching { writeTexts(baselineContents).ok }.getOrDefault(false)
    lastWritten.set(if (restored) baselineContents else emptyMap())
    val leftModified = if (restored) {
      ""
    } else {
      " ⚠ ${baselineContents.keys.joinToString(", ") { File(it).name }} could NOT be restored and may " +
        "still hold the last variant's colours — check them before continuing."
    }
    if (loopError != null) {
      if (loopError is PaletteRefusal && restored) throw loopError
      refuse("palette explore aborted: ${loopError.message ?: loopError::class.java.simpleName}.$leftModified")
    }
    if (!restored) refuse("palette explore finished but could not restore the theme file(s).$leftModified")

    // Attribution: each measured difference is between two frames in time, and the screen can move
    // for other reasons (a dialog, an animation, an unrelated save). A screen that returns to its
    // baseline once the source is restored shows the movement tracked the source.
    if (captured.any { it.screenChanged == true }) {
      val returned = awaitScreenReturn(serial, baselineSignature, RELOAD_BUDGET_MS)
      if (!returned) {
        refuse(
          "Palette restored ${themeInfo.primaryFile.name} but the device screen did not return to " +
            "the frame it started from, so the differences it captured cannot be attributed to the " +
            "variants — something else was changing the screen (a dialog, an animation, another " +
            "save, or a navigation). Leave the app on a static screen and re-run.",
        )
      }
      notes.add("attribution confirmed: the screen returned to its baseline once the source was restored.")
    }

    paletteExploreRefusal(themeInfo.primaryFile.name, captured, notes)?.let { refuse(it) }

    val confirmed = captured.count { it.screenChanged == true }
    val session = Session(
      manual = false,
      themeRelativePath = literals.first().relativePath,
      literals = literals,
      variants = chosen,
      snapshots = captured,
      baselineContents = baselineContents,
    )
    activeSession.set(session)
    if (confirmed < captured.size) {
      notes.add("$confirmed of ${captured.size} variants were proven to change the screen; the rest are reported with screenChanged=false.")
    }
    log("Palette: ${captured.size} variant snapshots, $confirmed proven to change the screen")

    return ExploreResult(
      sessionId = session.startedAt.toString(),
      themeFile = themeInfo.primaryFile.name,
      variantCount = captured.size,
      confirmedCount = confirmed,
      webUrl = webUrl(),
      snapshots = captured,
      notes = notes,
    )
  }

  /**
   * Pushes the variant as a live preview by rewriting source and letting the hot-reload pipeline carry
   * it, the same route [explore] and manual mode use.
   *
   * Returns true when the documents now hold exactly this variant's text. It does not claim the screen
   * changed; only [explore] measures that.
   */
  fun preview(variantId: String): ActionResult {
    val session = activeSession.get()
      ?: return ActionResult.failed("no active palette session")
    guardOwnership()?.let { return ActionResult.failed(it) }
    return if (session.manual) {
      applyManualVariant(session, variantId)
    } else {
      val variant = session.variants.firstOrNull { it.id == variantId }
        ?: return ActionResult.failed("unknown variantId '$variantId'")
      commitTexts(targetTexts(session.baselineContents, session.literals, variant))
    }
  }

  /**
   * Restores every file the session touched to the text captured when the session opened.
   *
   * A session already committed via [apply] is gone, so this is then a no-op: the web UI fires reset on
   * `beforeunload`, and reverting a committed pick would be silent damage. [guardOwnership] likewise
   * stops it from reverting an edit the user made after the session opened.
   */
  fun resetToBaseline(): ActionResult {
    val session = activeSession.get() ?: return ActionResult.failed("no active palette session")
    guardOwnership()?.let { return ActionResult.failed(it) }
    if (session.baselineContents.isEmpty()) {
      return ActionResult.failed("this session captured no source baseline, so there is nothing to restore")
    }
    return commitTexts(session.baselineContents)
  }

  /**
   * Commits a variant: rewrites source to it permanently, records the pick in decision history, and
   * ends the session so nothing can revert it afterwards.
   *
   * Manual sessions re-apply the caller's edits for the picked variant; variants registered without
   * edits are a static comparison, and the pick is recorded without a source change.
   *
   * The session is taken with `getAndSet(null)` so a concurrent [resetToBaseline] cannot restore the
   * baseline over the pick between the write and the clear.
   */
  fun apply(variantId: String, reason: String = ""): ActionResult {
    val session = activeSession.getAndSet(null)
      ?: return ActionResult.failed("no active palette session")
    val snap = session.snapshots.firstOrNull { it.variantId == variantId }
      ?: return ActionResult.failed("unknown variantId '$variantId'")
    guardOwnership()?.let {
      activeSession.set(session) // nothing was committed; leave the session usable
      return ActionResult.failed(it)
    }

    val committed: ActionResult
    if (session.manual) {
      val edits = session.manualEdits[variantId]
      committed = if (edits != null) applyManualVariant(session, variantId) else ActionResult.OK
      // `SnapshotManager.selectVariant` deletes every other snapshot and its files on disk. Manual
      // snapshots carry id -1, so it finds nothing and only records the decision. Do not call it for
      // auto sessions, whose snapshots have real ids: a palette pick must not purge the reload history.
      HotSwanService.getInstance(project).snapshotManager
        .selectVariant(snap.screenshotId, reason.ifBlank { "Manual palette: ${snap.name}" })
      log("Palette (manual): applied ${snap.name} (variantId=$variantId, edits=${edits?.size ?: 0}, committed=${committed.ok})")
    } else {
      val variant = session.variants.firstOrNull { it.id == variantId }
      if (variant == null) {
        activeSession.set(session)
        return ActionResult.failed("unknown variantId '$variantId'")
      }
      committed = commitTexts(targetTexts(session.baselineContents, session.literals, variant))
      log("Palette: applied ${variant.name} to ${session.themeRelativePath} (committed=${committed.ok}${if (reason.isBlank()) "" else ", reason=$reason"})")
    }

    if (!committed.ok) {
      activeSession.set(session) // uncommitted: the baseline must stay reachable
      return committed
    }
    // The pick is now the project's source; the session stays cleared so no later reset can revert it.
    lastWritten.set(emptyMap())
    return ActionResult.OK
  }

  fun clearSession() {
    activeSession.set(null)
    lastWritten.set(emptyMap())
  }

  /** Re-applies a manual variant's edits from the session baseline, all or nothing. */
  private fun applyManualVariant(session: Session, variantId: String): ActionResult {
    val edits = session.manualEdits[variantId]
      ?: return ActionResult.failed(
        "'$variantId' is a static comparison: it was registered without `edits`, so there is " +
          "nothing for the plugin to apply on the device.",
      )
    val texts = mutableMapOf<String, String>()
    for ((file, fileEdits) in edits.groupBy { it.file }) {
      val baseline = session.baselineContents[file]
        ?: return ActionResult.failed("no baseline was captured for ${File(file).name}")
      val pairs = fileEdits.map { it.find to normalizeLineSeparators(it.replace) }
      texts[file] = applyEditsToText(baseline, pairs)
        ?: return ActionResult.failed(
          "an edit for '$variantId' does not match ${File(file).name} exactly once — refusing to " +
            "apply it partially or to guess which occurrence was meant.",
        )
    }
    // Files the variant does not touch go back to baseline, so switching variants never leaves the
    // previous one's edits behind.
    val full = session.baselineContents + texts
    return commitTexts(full)
  }

  /** Writes, and remembers what was written so the next call can tell Palette's text from the user's. */
  private fun commitTexts(texts: Map<String, String>): ActionResult {
    val outcome = writeTexts(texts)
    outcome.refusal?.let { return ActionResult.failed(it) }
    if (!outcome.ok) {
      return ActionResult.failed(
        "the rewrite could not be written — ${texts.keys.joinToString(", ") { File(it).name }} has " +
          "no editor document in this project",
      )
    }
    lastWritten.set(texts)
    return ActionResult.OK
  }

  /**
   * Refuses to write over anything Palette did not itself write.
   *
   * The session baseline is captured once and used minutes later; in between the user can edit the same
   * file, and `resetToBaseline` fires from the web grid's `beforeunload` with no user intent.
   */
  private fun guardOwnership(): String? {
    val expected = lastWritten.get()
    if (expected.isEmpty()) return null
    for ((path, text) in expected) {
      val now = documentTextOrNull(File(path))
        ?: return "${File(path).name} is no longer open in this project"
      if (now != text) {
        return "${File(path).name} has changed since Palette last wrote it. Palette will not " +
          "overwrite an edit it did not make — undo it yourself, or run explore again to start " +
          "from the file as it is now."
      }
    }
    return null
  }

  // Source rewriting

  /** The text each target file should hold for [variant], always derived from the pristine baseline. */
  private fun targetTexts(
    baselineContents: Map<String, String>,
    literals: List<PaletteThemeDetector.ColorLiteral>,
    variant: PaletteVariantGenerator.Variant,
  ): Map<String, String> = baselineContents.mapValues { (path, baseline) ->
    PaletteSourceRewriter.rewrite(baseline, literals.filter { it.absolutePath == path }, variant.tokens)
      ?: baseline
  }

  /** [refusal] is set when nothing was written because a target lies outside the project. */
  private data class WriteOutcome(val ok: Boolean, val modified: Int, val refusal: String? = null)

  /**
   * Makes each document hold exactly the given text, then saves it, which fires the VFS events
   * `FileChangeWatcher` turns into an ordinary hot reload.
   *
   * A file already holding its target text is left untouched and still counts as ok: the success
   * condition is "the source is this variant", not "an edit was performed".
   */
  private fun writeTexts(texts: Map<String, String>): WriteOutcome {
    if (texts.isEmpty()) return WriteOutcome(false, 0)
    // Checked again at write time: a registered path can be replaced by a symlink after registration.
    editsOutsideProjectRefusal(texts.keys)?.let { reason ->
      log("Palette refused: $reason")
      return WriteOutcome(false, 0, reason)
    }
    // Resolve outside the write action: `refreshAndFindFileByIoFile` runs a synchronous VFS refresh,
    // which `RefreshQueueImpl` rejects while a read lock is held.
    val resolved = texts.mapNotNull { (path, text) ->
      LocalFileSystem.getInstance().refreshAndFindFileByIoFile(File(path))?.let { it to text }
    }
    var modified = 0
    var missing = texts.size - resolved.size
    // `ModalityState.any()`: with the default NON_MODAL, any open modal dialog would park this HTTP
    // thread until the client's 120s timeout, and the bridge has only four of them.
    ApplicationManager.getApplication().invokeAndWait(
      {
        WriteCommandAction.runWriteCommandAction(project) {
          for ((virtualFile, text) in resolved) {
            val document = FileDocumentManager.getInstance().getDocument(virtualFile)
            if (document == null) {
              missing++
            } else if (document.text != text) {
              document.setText(text)
              FileDocumentManager.getInstance().saveDocument(document)
              modified++
            }
          }
        }
      },
      ModalityState.any(),
    )
    return WriteOutcome(ok = missing == 0, modified = modified)
  }

  /** Current editor-document text for a file, or null when the project has no document for it. */
  private fun documentTextOrNull(file: File): String? {
    val virtualFile = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file) ?: return null
    return ApplicationManager.getApplication().runReadAction<String?> {
      FileDocumentManager.getInstance().getDocument(virtualFile)?.text
    }
  }

  /**
   * Snapshots each target file's text as the session baseline.
   *
   * Detector offsets were taken against the text on disk, so a file with unsaved editor changes is
   * refused: `document.setText` would discard the user's edit and apply offsets that no longer describe
   * the buffer.
   */
  private fun readBaselineTexts(paths: List<String>): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    for (path in paths) {
      val file = File(path)
      val diskText = runCatching { normalizeLineSeparators(file.readText()) }.getOrNull()
        ?: refuse("could not read ${file.name} to snapshot its baseline")
      val editorText = documentTextOrNull(file)
      if (editorText != null && editorText != diskText) {
        refuse("${file.name} has unsaved changes in the editor. Save it and re-run — Palette will not overwrite an unsaved buffer.")
      }
      out[path] = diskText
    }
    return out
  }

  // Device

  /**
   * Polls the device until its screen differs from [reference], or until the budget expires.
   *
   * A compile and push takes a variable time, so a fixed sleep would either waste time on every variant
   * or report a slow one as unchanged; polling also stops the moment the screen moves.
   *
   * Returns the last frame captured with its signature, even on timeout, so the caller can record the
   * "did not change" evidence.
   */
  private fun awaitScreenChange(serial: String, reference: IntArray, budgetMs: Long): Pair<ByteArray, IntArray>? {
    val deadline = System.currentTimeMillis() + budgetMs
    var last: Pair<ByteArray, IntArray>? = null
    Thread.sleep(INITIAL_SETTLE_MS)
    while (true) {
      val bytes = grabScreen(serial)
      val signature = PaletteScreenSignature.of(bytes)
      if (bytes != null && signature != null) {
        last = bytes to signature
        if (PaletteScreenSignature.isDistinct(signature, reference)) return last
      }
      if (System.currentTimeMillis() >= deadline) return last
      Thread.sleep(POLL_INTERVAL_MS)
    }
  }

  /**
   * Polls until the screen is back within [PaletteScreenSignature.DISTINCT_THRESHOLD] of [baseline].
   *
   * The attribution test: a screen that comes back when the source is restored was tracking the source.
   * One that does not was being moved by something else, and none of the captured differences can be
   * credited to a variant.
   */
  private fun awaitScreenReturn(serial: String, baseline: IntArray, budgetMs: Long): Boolean {
    val deadline = System.currentTimeMillis() + budgetMs
    Thread.sleep(INITIAL_SETTLE_MS)
    while (true) {
      val signature = PaletteScreenSignature.of(grabScreen(serial))
      if (signature != null && !PaletteScreenSignature.isDistinct(signature, baseline)) return true
      if (System.currentTimeMillis() >= deadline) return false
      Thread.sleep(POLL_INTERVAL_MS)
    }
  }

  /** Raw screen bytes, with no snapshot-gallery entry, so polling does not flood the timeline. */
  private fun grabScreen(serial: String): ByteArray? {
    val bridge = HotSwanService.getInstance(project).deviceBridge ?: return null
    return runCatching { bridge.captureScreenshot(serial) }.getOrNull()
  }

  /** Files the accepted frame in the snapshot gallery. Returns (path, id). */
  private fun recordSnapshot(bytes: ByteArray): Pair<String, Int>? {
    val entry = HotSwanService.getInstance(project).snapshotManager
      .addSnapshot(bytes, emptyList(), emptyMap(), 0, 0L) ?: return null
    return entry.screenshotFile to entry.id
  }

  private fun ensureScreenshotDir() {
    val settings = HotSwanSettings.getInstance(project)
    if (settings.timelineScreenshotDir.isEmpty()) {
      val basePath = project.basePath ?: refuse("the project's base path is not available, so Palette has nowhere to file screenshots")
      settings.timelineScreenshotDir = File(basePath, "snapshots").absolutePath
    }
  }

  /** Picks four representative tokens for the swatch row. */
  private fun swatchesForVariant(variant: PaletteVariantGenerator.Variant): List<String> {
    val tokens = listOf("primaryContainer", "secondaryContainer", "primary", "tertiary")
    return tokens.mapNotNull { name ->
      variant.tokens[name]?.let { argb -> "#%06X".format(argb.toInt() and 0xFFFFFF) }
    }
  }

  private fun webUrl(): String {
    val service = HotSwanService.getInstance(project)
    return paletteWebUrl(service.bridgeServerPortOrNull() ?: 0, service.bridgeServerPaletteTokenOrNull())
  }

  /**
   * Why [paths] may not be written, or null when every one resolves inside the project base path (with
   * `..` and symlinks resolved). A bridge caller names these files, so they are never trusted as given.
   */
  private fun editsOutsideProjectRefusal(paths: Collection<String>): String? {
    if (paths.isEmpty()) return null
    val basePath = project.basePath
      ?: return "the project's base path is not available, so Palette cannot confirm the edited files are inside the project"
    return paletteEditsOutsideProject(File(basePath), paths)
  }

  private fun refuse(reason: String): Nothing {
    log("Palette refused: $reason")
    throw PaletteRefusal(reason)
  }

  private fun log(message: String) {
    HotSwanService.getInstance(project).addLogEntry(LogEntry(message = message))
  }

  companion object {
    /** Marker the bridge and web UI use to label a manual session. */
    const val MANUAL_MARKER: String = "(manual)"

    /** Grace period before the first poll: the watcher debounces, then compiles. */
    private const val INITIAL_SETTLE_MS = 800L

    /**
     * How long one variant's rewrite gets to reach the screen before it is called unchanged.
     *
     * The whole loop must finish inside `BridgeClient`'s 120s read timeout even when nothing changes:
     * 30s + 4 x 12s leaves room for the captures around them.
     */
    private const val RELOAD_BUDGET_MS = 12_000L

    /** The first variant also pays for a cold Gradle daemon and first incremental compile. */
    private const val FIRST_RELOAD_BUDGET_MS = 30_000L

    private const val POLL_INTERVAL_MS = 600L

    fun getInstance(project: Project): PaletteService =
      project.getService(PaletteService::class.java)
  }
}

/**
 * The refusal for edits whose files do not all resolve inside [projectRoot], or null when they all do. Pure,
 * so the containment rule is tested without a project.
 */
internal fun paletteEditsOutsideProject(projectRoot: File, paths: Collection<String>): String? {
  val outside = paths.distinct().filterNot { BridgePathGuard.isInside(projectRoot, File(it)) }
  if (outside.isEmpty()) return null
  return "Palette edits only files inside this project ($projectRoot). Refusing the whole request because " +
    "${outside.joinToString(", ") { "'$it'" }} ${if (outside.size == 1) "resolves" else "resolve"} outside it " +
    "(after following `..` and symlinks). Only source files under the project root can be edited."
}

/**
 * The palette grid's URL, or "" before the bridge has started. [paletteToken] is the page's narrow token, not
 * the bridge token. It rides in the fragment, which the browser never sends to a server or in a Referer; the
 * page moves it into its request headers.
 */
internal fun paletteWebUrl(port: Int, paletteToken: String?): String =
  if (port > 0 && !paletteToken.isNullOrEmpty()) "http://127.0.0.1:$port/palette#token=$paletteToken" else ""

/**
 * Decides whether an explore's snapshots are a result, kept out of [PaletteService.explore] so it can be
 * tested without a project, a device or an IDE.
 *
 * Snapshots in which no variant moved the screen are one screen photographed N times, not N variants,
 * so such a set becomes a refusal that names what to check rather than a result with a warning.
 *
 * @return the refusal reason, or null when at least one variant was proven to change the screen.
 */
internal fun paletteExploreRefusal(
  themeFileName: String,
  snapshots: List<PaletteService.VariantSnapshot>,
  notes: List<String> = emptyList(),
): String? {
  if (snapshots.isEmpty()) {
    return ("no variant could be applied to $themeFileName. " + notes.joinToString(" ")).trim()
  }
  if (snapshots.any { it.screenChanged == true }) return null
  val n = snapshots.size
  return "Palette rewrote $themeFileName for $n variant(s) and the device screen never changed, so " +
    "these are $n identical screenshots, not $n variants. The source edit landed but nothing reached " +
    "the screen — check that the app is running with HotSwan started, that the module owning " +
    "$themeFileName has the HotSwan Gradle plugin applied, and the Console tab for the reload result " +
    "of that save. Refusing to present them as variants."
}
