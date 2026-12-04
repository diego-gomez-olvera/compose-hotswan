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

import java.io.File

/** One screenshot with the wall-clock window it was taken in (to prove it predates a push). */
internal class Shot(val image: Img?, val startedAtMs: Long, val finishedAtMs: Long, val error: String?)

/** One semantics dump with its timing; [tree] is `null` when the app could not be asked. */
internal class TreeShot(val tree: UiTree?, val finishedAtMs: Long, val error: String?)

internal object Capture {

  /**
   * Android screenshot. The raw `screencap` (no PNG encode on the device) is tried first because it is
   * the fast one; `screencap -p` is the fallback for a device whose raw layout we do not read.
   */
  fun android(adb: Adb, serial: String): Shot {
    val started = System.currentTimeMillis()
    // Compressed on the device: adb's transfer, not the device's CPU, is the cost of a screenshot.
    val gz = adb.execOut(serial, "screencap | gzip -1")
    if (gz.ok) {
      Img.fromGzippedRawScreencap(gz.stdout)?.let { return Shot(it, started, System.currentTimeMillis(), null) }
    }
    val raw = adb.execOut(serial, "screencap")
    if (raw.ok) {
      Img.fromRawScreencap(raw.stdout)?.let { return Shot(it, started, System.currentTimeMillis(), null) }
    }
    val png = adb.execOut(serial, "screencap -p")
    val image = if (png.ok) Img.fromPng(png.stdout) else null
    return Shot(
      image,
      started,
      System.currentTimeMillis(),
      if (image == null) (png.failureSummary() ?: raw.failureSummary() ?: "the device returned an unreadable screenshot") else null,
    )
  }

  fun ios(udid: String, scratch: File): Shot {
    val started = System.currentTimeMillis()
    val result = Simctl.screenshot(udid, scratch)
    val image = if (result.ok && scratch.isFile) Img.fromPng(scratch.readBytes()) else null
    scratch.delete()
    return Shot(image, started, System.currentTimeMillis(), if (image == null) result.failureSummary() ?: "simctl returned no image" else null)
  }

  fun semantics(socket: AppSocket): TreeShot = when (val reply = socket.semantics()) {
    is FrameReply.Data -> {
      val tree = runCatching { UiTree.parse(reply.text) }.getOrNull()
      TreeShot(tree, System.currentTimeMillis(), if (tree == null) "the semantics reply was not valid JSON" else null)
    }
    is FrameReply.Unsupported -> TreeShot(
      null,
      System.currentTimeMillis(),
      "the app's HotSwan runtime predates the semantics frame; rebuild it with a current HotSwan",
    )
    is FrameReply.Unavailable -> TreeShot(null, System.currentTimeMillis(), reply.reason)
  }
}
