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
package com.skydoves.compose.hotswan.timeline

/*
 * The two questions a before/after pixel diff must answer before its number means anything.
 *
 * A `changedPercent` is trustworthy only if the two PNGs are the screen before the reload and the screen
 * after it settled. Both are claims about time, decided here as pure functions:
 *
 *  - [beforeShotDisposition]: may this image be called a "before"? Only if the device's pixels were
 *    provably sampled before the reload could have reached the screen.
 *  - [classifyAfterAnchor]: what timed the "after"? The device's own settle report for this reload, or
 *    only "the reload call returned".
 *
 * Every negative answer is a named reason that travels with the snapshot and out through
 * `/api/snapshots/diff`, so a caller learns which clock failed and whether the screen had finished moving.
 */

/**
 * Why a reload snapshot carries no "before" image, or `""` when it carries one.
 *
 * These strings are the caller's error-recovery vocabulary: they say what happened and imply the remedy.
 */
object BeforeShotReason {
  /** The pair is complete. */
  const val NONE: String = ""

  /**
   * No adb device in the selection. A Desktop (JVM) or iOS-simulator target has no adb screen, and
   * falling back to adb's default device would file an unrelated screen as this reload's "before".
   */
  // ASCII only, all of them: these travel through on-disk metadata and an HTTP body and are matched by a
  // machine, and non-ASCII punctuation can be mangled by a charset hop.
  const val NO_ADB_DEVICE: String =
    "no adb device in this session - a Desktop (JVM) or iOS-simulator target has no adb screen to capture"

  /** `adb exec-out screencap` returned nothing, failed, or hit its deadline. */
  const val CAPTURE_FAILED: String =
    "the pre-reload screencap produced no image (device busy, adb error, or the capture deadline expired)"

  /**
   * The capture produced an image but no PNG/JPEG signature was seen inside the scan window, so the
   * instant its pixels were sampled was not measured and cannot be ordered against the reload.
   */
  const val SAMPLE_INSTANT_UNKNOWN: String =
    "the pre-reload screencap carried no image signature, so the instant its pixels were sampled " +
      "could not be measured"

  /**
   * The capture was still sampling when the reload reached the device. An image taken during the change
   * would diff as "nothing moved" and could lead a caller to revert a correct edit.
   */
  const val RACE_LOST: String =
    "the pre-reload screencap was still sampling when the reload reached the device, so this image " +
      "cannot be proven to predate the change"

  /** Defensive: the reload recorded no push instant, so there is nothing to order the shot against. */
  const val NO_PUSH_INSTANT: String =
    "the reload recorded no instant at which it reached the device, so the shot could not be ordered " +
      "against it"
}

/**
 * Decides whether a captured pre-reload image may be paired as a "before".
 *
 * @param captured `false` when [com.skydoves.compose.hotswan.device.DeviceBridge.captureScreenshotTimed]
 *   returned null.
 * @param sampledByMs the host-clock instant by which the device's pixels had provably been sampled;
 *   `-1` = not measured.
 * @param pixelChangeFloorMs the earliest instant this reload could have changed the screen, recorded just
 *   before the push/compile call, so it is a conservative lower bound.
 * @return [BeforeShotReason.NONE] when the image may be paired, otherwise the named reason it may not.
 */
fun beforeShotDisposition(
  captured: Boolean,
  sampledByMs: Long,
  pixelChangeFloorMs: Long,
): String = when {
  !captured -> BeforeShotReason.CAPTURE_FAILED
  sampledByMs < 0L -> BeforeShotReason.SAMPLE_INSTANT_UNKNOWN
  pixelChangeFloorMs <= 0L -> BeforeShotReason.NO_PUSH_INSTANT
  // `<=`, not `<`: equal instants mean the sample completed no later than the floor. Ties are safe because
  // the floor is conservative; real pixel change is strictly later than the recorded push start.
  sampledByMs <= pixelChangeFloorMs -> BeforeShotReason.NONE
  else -> BeforeShotReason.RACE_LOST
}

/**
 * What timed the "after" screenshot, i.e. how much a `visiblyChanged:false` is worth.
 *
 * The literal fast path asks the running app, over the `0x1F`/`0x20` render-confirm frame, whether the
 * composition settled for this reload's generation. That round trip completes inside `runLiteralPatch`,
 * so the device has already reported by the time the after-capture is scheduled. These constants record
 * which of its three answers arrived.
 */
object AfterAnchor {
  /**
   * The device reported that its composition went quiescent for this reload. A `visiblyChanged:false`
   * under this anchor is a real finding: the reload settled and the screen still did not move.
   */
  const val SETTLED: String = "render-confirm-settled"

  /**
   * The device answered, but its composition had not gone quiescent when it stopped waiting. The reported
   * duration is a floor, so a `visiblyChanged:false` may simply be early.
   */
  const val NOT_QUIESCENT: String = "render-confirm-not-quiescent"

  /**
   * No settle was reported for this reload: the full-Gradle path (whose render confirmation reaches the
   * IDE as streamed log text, not a result field), an older runtime that names no generation, or a
   * failed confirm. The after-shot is timed only by the reload call returning plus the configured capture
   * delay, so a `visiblyChanged:false` is not evidence the edit is dead.
   */
  const val RELOAD_RETURNED: String = "reload-returned"
}

/**
 * The exact substring `literalSettleNote` writes when the device reported a real settle.
 *
 * Reading a verdict out of prose is fragile, so `SnapshotPairingTest` feeds the real
 * `literalSettleNote(...)` output through [classifyAfterAnchor] and fails if either token stops matching.
 */
internal const val SETTLE_NOTE_QUIESCENT_TOKEN: String = " (settled in "

/** The exact substring `literalSettleNote` writes when the drain ended at the poll cap. */
internal const val SETTLE_NOTE_POLL_CAP_TOKEN: String = "had not gone quiescent when the app stopped waiting"

/**
 * Classifies a reload's outcome message into the [AfterAnchor] that timed its after-screenshot.
 *
 * The poll-cap wording is checked first because it is the weaker claim, so a message carrying both
 * tokens reads as the weaker one.
 */
fun classifyAfterAnchor(reloadMessage: String): String = when {
  reloadMessage.contains(SETTLE_NOTE_POLL_CAP_TOKEN) -> AfterAnchor.NOT_QUIESCENT
  reloadMessage.contains(SETTLE_NOTE_QUIESCENT_TOKEN) -> AfterAnchor.SETTLED
  else -> AfterAnchor.RELOAD_RETURNED
}

/**
 * What a caller must not conclude from a `visiblyChanged:false` taken under [anchor].
 *
 * Emitted only for anchors weaker than [AfterAnchor.SETTLED], so no caveat means the device confirmed
 * this reload's composition went quiescent before the pixels were read.
 */
fun afterAnchorCaveat(anchor: String): String = when (anchor) {
  AfterAnchor.NOT_QUIESCENT ->
    "the app's composition had NOT gone quiescent when it stopped waiting, so the after-shot may " +
      "have been taken mid-recompose. visiblyChanged=false is not evidence the edit is dead - " +
      "screenshot again, or re-run the reload, before concluding anything."
  else ->
    "no settle was reported for this reload (the full-Gradle path confirms rendering Gradle-side, " +
      "and an older runtime names no generation), so the after-shot is timed only by the reload " +
      "returning plus the configured capture delay. visiblyChanged=false may simply be early."
}

/**
 * Percentage of pixels that must differ (each by more than [DiffCapture.DIFF_THRESHOLD] summed over RGB)
 * before a screen counts as visibly changed. 0.1 is one pixel in a thousand: deliberately low, because
 * the question is whether any of the edit reached the screen, not whether the screen is mostly different.
 */
const val VISIBLY_CHANGED_PERCENT: Double = 0.1
