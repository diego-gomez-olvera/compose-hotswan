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
import java.io.PrintStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * `hotswan watch`: reloads on every save, the IDE's save-to-screen loop in a terminal.
 *
 * It polls the source trees of the project's modules for newer files (the JDK's file watcher polls on
 * macOS too, with a two-second floor), waits until saves stop for the debounce window, then runs the same
 * reload `hotswan reload` does, in this process. Saves made while a reload runs are picked up by the next
 * one. With `--json` it prints one reload document per line (NDJSON).
 */
internal class WatchCommand(private val s: Session, private val stdout: PrintStream, private val stderr: PrintStream) {
  fun run(): Int {
    val args = s.args
    args.requireKnown("watch", setOf("no-verify", "debounce", "app", "target", "max-width", "restart", "variant", "udid", "bundle-id", "ios-entry"))
    val out = s.out
    val root = s.requireRoot()
    val model = s.model()
    // Check now, rather than printing the same refusal after every save.
    val target = s.target()
    if (args.has("restart") && target != Target.ANDROID) {
      throw UsageException("--restart rebuilds and relaunches an Android app; for ${target.name.lowercase()}, restart the app yourself")
    }
    if (target == Target.ANDROID) s.androidApp(s.device().serial, model)
    val debounce = args.durationMs("debounce") ?: 300L
    val dirs = model.modules.filter { it.hasHotswan }.map { File(it.dir, "src") }.filter { it.isDirectory }
    if (dirs.isEmpty()) throw CliFailure(ExitCode.NOT_READY, "No module with HotSwan has a src/ directory to watch.")
    val passThrough = buildList {
      add("--project")
      add(root.absolutePath)
      listOf("device", "app", "target", "max-width", "variant", "udid", "bundle-id", "ios-entry").forEach { k ->
        args.value(k)?.let {
          add("--$k")
          add(it)
        }
      }
      listOf("no-verify", "restart", "no-color", "verbose", "quiet").forEach { k -> if (args.has(k)) add("--$k") }
      if (out.json) add("--json")
    }
    out.progress("Watching ${dirs.size} source folder(s) in ${root.name}; save a file to reload, Ctrl-C to stop.")
    var seen = snapshot(dirs)
    var reloads = 0
    while (true) {
      Thread.sleep(POLL_MS)
      val now = snapshot(dirs)
      if (now == seen) continue
      // Debounce: an editor's save (or a formatter after it) can touch several files in a burst.
      var settled = now
      while (true) {
        Thread.sleep(debounce)
        val again = snapshot(dirs)
        if (again == settled) break
        settled = again
      }
      seen = settled
      reloads++
      if (!out.json) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date())
        stderr.println(out.dim("── $stamp  reload #$reloads"))
      }
      Cli(stdout, stderr, root).run(listOf("reload") + passThrough)
      // The reload itself may rewrite nothing, but it can take seconds: anything saved meanwhile is newer
      // than the snapshot taken before it and triggers the next round.
    }
  }

  /**
   * Per watched tree: the newest modification time and a hash of the file paths, so an edit, an added or
   * deleted file and a rename (which keeps the mtime) all change it. New modules need a restart of `watch`.
   */
  private fun snapshot(dirs: List<File>): List<Long> = dirs.flatMap { dir ->
    var newest = 0L
    var paths = 0L
    dir.walkTopDown().onEnter { it.name != "build" && !it.name.startsWith(".") }.forEach { f ->
      if (f.isFile) {
        paths = paths * 31 + f.path.hashCode()
        val m = f.lastModified()
        if (m > newest) newest = m
      }
    }
    listOf(newest, paths)
  }

  companion object {
    const val POLL_MS: Long = 300
  }
}
