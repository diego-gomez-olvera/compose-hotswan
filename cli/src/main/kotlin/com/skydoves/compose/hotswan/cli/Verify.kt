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
package com.skydoves.compose.hotswan.cli

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.CompletableFuture

/** What the screen did across a reload, observed from outside the app. */
internal class ScreenCheck(
  /** `null` when there was no before/after pair to compare. */
  val diff: DiffResult?,
  val text: TextDiff?,
  /** `true` when both before-captures provably finished before the push could start; `null` = unknown. */
  val orderProven: Boolean?,
  val images: Map<String, File>,
  val elapsedMs: Long,
  val problems: List<String>,
) {
  val pixelsChanged: Boolean? get() = diff?.changed
  val textChanged: Boolean? get() = text?.changed

  /** The one line to flag, if any. */
  val warning: String?
    get() = when {
      orderProven == false -> "the before-screenshot may have been taken after the push; the screen diff is not evidence"
      diff != null && !diff.changed && text?.changed != true ->
        "no visible change on the current screen (fine if the edited code is not on this screen)"
      else -> null
    }

  fun toJson(rel: (File) -> String): JsonObject = buildJsonObject {
    // `changed` is only evidence when a before/after pair was compared and the before-shot predates the push.
    put("compared", diff != null)
    if (diff == null) put("changed", JsonNull)
    diff?.let { d ->
      put("changed", d.changed)
      put("changedPercent", d.percentText())
      put("changedPixels", d.changedPixels)
      d.box?.let { b -> put("box", b.toJson()) }
      if (d.regions.size > 1) put("regions", JsonArray(d.regions.take(5).map { it.toJson() }))
      if (d.noisyCells > 0) put("ignoredNoiseCells", d.noisyCells)
    }
    text?.let { t ->
      put("textAdded", JsonArray(t.added.take(20).map { JsonPrimitive(it) }))
      put("textRemoved", JsonArray(t.removed.take(20).map { JsonPrimitive(it) }))
    }
    orderProven?.let { put("beforeCapturedBeforePush", it) }
    put("images", buildJsonObject { images.forEach { (k, f) -> put(k, rel(f)) } })
    put("verifyMs", elapsedMs)
    if (problems.isNotEmpty()) put("problems", JsonArray(problems.map { JsonPrimitive(it) }))
  }

  fun humanLines(out: Out): List<String> = buildList {
    val d = diff
    val pieces = ArrayList<String>()
    if (d != null) {
      pieces += when {
        d.sizeMismatch -> "screen size changed"
        d.changed -> "screen changed ${d.percentText()}" + (d.regions.firstOrNull()?.let { " in $it" } ?: "") +
          (if (d.regions.size > 1) " (+${d.regions.size - 1} more area${if (d.regions.size > 2) "s" else ""})" else "")
        else -> "no pixel change"
      }
    }
    text?.takeIf { it.changed }?.let { t ->
      val added = t.added.take(3).joinToString(" ") { "+\"${it.take(40)}\"" }
      val removed = t.removed.take(3).joinToString(" ") { "−\"${it.take(40)}\"" }
      pieces += listOf(added, removed).filter { it.isNotEmpty() }.joinToString(" ")
    }
    if (pieces.isNotEmpty()) add(pieces.joinToString(out.dim("  ·  ")))
    val shown = listOfNotNull(images["compare"], images["zoom"]).joinToString("  ") { it.name }
    images["compare"]?.let { add(out.cyan("→ ${it.parentFile.path.substringAfter(".hotswan/").let { p -> ".hotswan/$p" }}/") + out.cyan(shown)) }
    problems.forEach { add(out.dim("($it)")) }
  }
}

internal class ScreenVerifier(private val out: Out) {

  /**
   * Compares the screen before and after a reload.
   *
   * [beforeShots] are consecutive shots of the untouched screen. The one compared is the latest that
   * provably finished before [pushStartedAtMs]; the differences between them are what moves on its own,
   * subtracted from the before/after diff. A changed region that lies inside the status bar band
   * ([statusBarPx]) and holds none of the newly shown text is the system's clock or icons and is dropped.
   */
  @Suppress("LongParameterList")
  fun verify(
    run: File,
    beforeShots: List<Shot>,
    treeBefore: TreeShot,
    statusBarPx: Int,
    pushStartedAtMs: Long?,
    maxWidth: Int,
    captureAfter: () -> Shot,
    treeAfter: () -> TreeShot,
  ): ScreenCheck {
    val started = System.currentTimeMillis()
    val problems = ArrayList<String>()
    val usable = beforeShots.filter { it.image != null }
    beforeShots.firstOrNull { it.image == null }?.error?.let { problems += "a before-screenshot failed: $it" }
    val proven = if (pushStartedAtMs != null) usable.filter { it.finishedAtMs <= pushStartedAtMs } else emptyList()
    val before = proven.lastOrNull() ?: usable.lastOrNull()
    val order = when {
      pushStartedAtMs == null -> null
      before == null -> null
      else -> before.finishedAtMs <= pushStartedAtMs && (treeBefore.tree == null || treeBefore.finishedAtMs <= pushStartedAtMs)
    }
    // Only shots that predate the push may say what moves on its own: a later one could already show the
    // edit, and masking those cells would hide it.
    val noiseSource = if (pushStartedAtMs != null) proven else usable
    val noise = noiseSource.zipWithNext().mapNotNull { (a, b) -> ImageDiff.noiseCells(a.image!!, b.image!!) }
      .reduceOrNull { acc, bits -> acc.also { it.or(bits) } }

    // The reload task returns after the device confirmed the recompose; give the next frame time to draw.
    Thread.sleep(FIRST_FRAME_GRACE_MS)
    var (after, tree) = captureBoth(captureAfter, treeAfter)
    var text = textDiff(treeBefore, tree)
    var diff = compare(before, after, noise, statusBarPx, tree, text)
    if (diff != null && !diff.changed && text?.changed != true) {
      // A slow renderer can still be on the old frame; one later look before calling it unchanged.
      Thread.sleep(LATE_FRAME_RETRY_MS)
      val retried = captureBoth(captureAfter, treeAfter)
      after = retried.first
      tree = retried.second
      text = textDiff(treeBefore, tree)
      diff = compare(before, after, noise, statusBarPx, tree, text)
    }
    after.error?.let { problems += "after-screenshot failed: $it" }
    if (treeBefore.tree == null && treeBefore.error != null) problems += "no semantics: ${treeBefore.error}"

    val images = LinkedHashMap<String, File>()
    val writes = ArrayList<CompletableFuture<Void>>()
    val b = before?.image
    val a = after.image
    if (a != null) {
      val f = File(run, "after.png")
      images["after"] = f
      writes += CompletableFuture.runAsync { ImageDiff.writePng(ImageDiff.scaled(a.toBufferedImage(), maxWidth), f) }
    }
    if (b != null && a != null && diff != null && !diff.sizeMismatch) {
      val compare = File(run, "compare.png")
      images["compare"] = compare
      val d = diff
      writes += CompletableFuture.runAsync {
        ImageDiff.writePng(ImageDiff.composite(b, a, d, panelWidth = (maxWidth / 2).coerceAtLeast(240)), compare)
      }
      d.regions.firstOrNull()?.let { box ->
        val zoom = File(run, "zoom.png")
        images["zoom"] = zoom
        writes += CompletableFuture.runAsync { ImageDiff.writePng(ImageDiff.zoom(b, a, box), zoom) }
      }
    }
    writes.forEach { runCatching { it.join() }.onFailure { e -> problems += "could not write an image: ${e.message}" } }
    return ScreenCheck(diff, text, order, images, System.currentTimeMillis() - started, problems)
  }

  private fun compare(before: Shot?, after: Shot, noise: java.util.BitSet?, statusBarPx: Int, tree: TreeShot, text: TextDiff?): DiffResult? {
    val b = before?.image ?: return null
    val a = after.image ?: return null
    val raw = ImageDiff.diff(b, a, noise = noise)
    if (statusBarPx <= 0 || raw.regions.isEmpty()) return raw
    val addedBounds = tree.tree?.nodes.orEmpty()
      .filter { n -> text?.added?.contains(n.text) == true && n.bounds.size == 4 }
      .map { Box(it.bounds[0], it.bounds[1], it.bounds[2], it.bounds[3]) }
    val systemUi = raw.regions.filter { r ->
      r.bottom <= statusBarPx + ImageDiff.CELL && addedBounds.none { t -> t.left < r.right && r.left < t.right && t.top < r.bottom && r.top < t.bottom }
    }
    return raw.without(systemUi, a.width)
  }

  private fun captureBoth(shot: () -> Shot, tree: () -> TreeShot): Pair<Shot, TreeShot> {
    val t = CompletableFuture.supplyAsync { tree() }
    val s = shot()
    return s to t.join()
  }

  private fun textDiff(before: TreeShot, after: TreeShot): TextDiff? {
    val b = before.tree?.takeIf { it.available } ?: return null
    val a = after.tree?.takeIf { it.available } ?: return null
    return TextDiff.of(b.texts(), a.texts())
  }

  companion object {
    const val FIRST_FRAME_GRACE_MS: Long = 120
    const val LATE_FRAME_RETRY_MS: Long = 450

    /** Shots of the untouched screen taken while Gradle compiles; their differences are the noise floor. */
    const val BEFORE_SHOTS: Int = 3
    const val BEFORE_SHOT_GAP_MS: Long = 150
  }
}

private fun Box.toJson(): JsonObject = buildJsonObject {
  put("left", left)
  put("top", top)
  put("width", width)
  put("height", height)
}
