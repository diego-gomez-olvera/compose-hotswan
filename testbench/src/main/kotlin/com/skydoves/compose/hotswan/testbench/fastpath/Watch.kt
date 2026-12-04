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
package com.skydoves.compose.hotswan.testbench.fastpath

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * `./gradlew :testbench:watch`: keeps one headless composition alive and, on every save under `testbench/fixtures/`,
 * compiles with the real plugins, installs the delta through `hotswanInstallDeltaV1()` and prints the tree diff.
 *
 * ```
 * ./gradlew :testbench:watch --console=plain
 * ./gradlew :testbench:watch --console=plain --args="MyRoot"     # a different root composable
 * ./gradlew :testbench:watch -Dhotswan.testbench.fixtures=/tmp/f # an untracked fixture directory
 * ```
 *
 * A failed compile costs a message, not the session, and quiescence is observed (`Harness.settle()`), never slept for.
 * It polls instead of using `WatchService`: on macOS that is a slow polling implementation, a deleted directory kills it
 * permanently, and `OVERFLOW` events carry a null context. Scanning a few files every 150 ms is cheap and also debounces
 * multi-write saves.
 */
private const val SCAN_MILLIS = 150L

public fun main(args: Array<String>) {
  val projectDir = File(System.getProperty("hotswan.testbench.projectDir") ?: ".")
  val fixtureDir = File(
    System.getProperty("hotswan.testbench.fixtures") ?: File(projectDir, "fixtures").absolutePath,
  ).absoluteFile
  val workRoot = File(
    System.getProperty("hotswan.testbench.work")
      ?: File(projectDir, "build/fastpath-watch").absolutePath,
  ).absoluteFile
  val root = args.firstOrNull() ?: "Root"

  if (!fixtureDir.isDirectory) {
    System.err.println("[testbench] no fixture directory at $fixtureDir")
    exitProcess(2)
  }
  // The work root is deleted recursively, so refuse anything outside a `build` directory.
  if (generateSequence(workRoot) { it.parentFile }.none { it.name == "build" }) {
    System.err.println("[testbench] refusing to use $workRoot as a work root: it is not under a `build` directory")
    exitProcess(2)
  }
  // One session per work root: a second watcher would delete the first one's live class directories.
  val lock = acquire(File(workRoot.parentFile, workRoot.name + ".lock"))
  if (lock == null) {
    System.err.println(
      "[testbench] another :testbench:watch is already using $workRoot. Stop it, or run this one with " +
        "-Dhotswan.testbench.work=<other dir under a build/ directory>.",
    )
    exitProcess(3)
  }
  workRoot.deleteRecursively()
  workRoot.mkdirs()

  println("[testbench] in-process fast path — no device, no emulator, no adb.")
  println("[testbench] watching $fixtureDir")

  val session = ReloadSession(fixtureDir, workRoot, rootComposable = root)
  // Snapshot before the boot, so saves made during the boot are not absorbed into the baseline.
  var seen = scan(fixtureDir)
  cycle(first = true) { session.start() }

  // Enter forces a cycle; `q` quits.
  thread(isDaemon = true, name = "testbench-stdin") {
    generateSequence(::readlnOrNull).forEach { line ->
      if (line.trim().equals("q", ignoreCase = true)) {
        session.dispose()
        exitProcess(0)
      }
      cycle(first = false) { session.reload() }
    }
  }

  Runtime.getRuntime().addShutdownHook(
    Thread {
      runCatching { session.dispose() }
      runCatching { lock.release() }
    },
  )

  while (true) {
    Thread.sleep(SCAN_MILLIS)
    val now = scan(fixtureDir)
    if (now != seen) {
      seen = now
      cycle(first = false) { session.reload() }
      // Re-scan after the cycle, so a save made during the compile triggers the next one.
      seen = scan(fixtureDir)
    }
  }
}

/** Every `.kt` under [dir], as relative path to (size, modified). Cheap, complete, and platform-independent. */
private fun scan(dir: File): Map<String, Pair<Long, Long>> =
  dir.walkTopDown().filter { it.isFile && it.extension == "kt" }
    .associate { it.relativeTo(dir).path to (it.length() to it.lastModified()) }

/** The single-session guard. Held for the life of the process; `null` when someone else holds it. */
private fun acquire(lockFile: File): FileLock? = runCatching {
  lockFile.parentFile?.mkdirs()
  RandomAccessFile(lockFile, "rw").channel.tryLock()
}.getOrNull()

/** Serializes cycles from the scanner and stdin: the harness and compiler are not thread-safe. */
private val cycleLock = Any()

/**
 * One cycle, guarded: a throw (endless recomposition, a body failing on its first run) costs the save, not the session.
 * The session has already dropped its composition, so the next save re-boots.
 */
private inline fun cycle(first: Boolean, body: () -> CycleResult) {
  synchronized(cycleLock) {
    try {
      report(body(), first)
    } catch (t: Throwable) {
      println()
      println("[testbench] ✗ the cycle threw — the composition is dropped; the next save re-boots it.")
      println("  ${t::class.java.name}: ${t.message?.take(400)}")
      println("[testbench] still watching.")
    }
  }
}

/** One cycle, printed. The tree diff is the headline because the tree is the verdict. */
private fun report(result: CycleResult, first: Boolean) {
  println()
  if (!result.ok) {
    println("[testbench] ✗ compile failed in ${result.compileMillis} ms — the composition is untouched.")
    result.errors.forEach { println("  $it") }
    println("[testbench] still watching.")
    return
  }
  if (result.booted) {
    val what = if (first) "composition live" else "composition RE-BOOTED"
    println("[testbench] ✓ $what in ${result.timings()} · ${result.requested} reloadable subjects")
    if (result.refusals.isNotEmpty()) {
      println("  ! the delta could carry nothing, so this save took the loop's full leg — a re-boot:")
      result.refusals.forEach { println("    $it") }
    }
    // Listed by name: a composable missing here can never reload.
    result.subjects.forEach { println("    · $it") }
    // A re-boot still prints the diff against the dropped composition.
    if (!first && result.reflected) println(result.unified.prependIndent("  ")) else println(result.treeAfter.prependIndent("  "))
    if (first) println("[testbench] save a fixture to reload. Enter forces a cycle, `q` quits.")
    return
  }
  println("[testbench] ✓ reloaded in ${result.timings()} · installed ${result.installed}/${result.requested}")
  if (result.refusals.isNotEmpty()) result.refusals.forEach { println("  ! $it") }
  if (result.reflected) {
    println(result.unified.prependIndent("  "))
    if (result.neededInvalidation) {
      // Reached the screen only through the forced recomposition.
      println(
        "  ⓘ reached the screen only after the forced recomposition (${result.forceVerdict}); " +
          "the block swap alone moved ${result.swapTreeChanges.size} line(s) with " +
          "${result.swapBodyRuns} body run(s)",
      )
    }
  } else {
    // Bodies ran but the tree did not change: the skippable-wrapper symptom.
    println("  (no tree change — bodyRuns=${result.bodyRuns}, happened=${result.happened})")
  }
  if (result.groupDelta != 0) {
    println("  ⚠ group shape moved: delta=${result.groupDelta} keyDelta=${result.keyDelta}")
  }
  // Only snapshot state and removed slots: raw replacements happen on every correct reload.
  if (result.replacedStates.isNotEmpty() || result.stateRemoved > 0) {
    println(
      "  ⚠ state lost: replaced=${result.replacedStates} removed=${result.stateRemoved} " +
        "(of ${result.stateReplaced} replaced slots: ${result.stateReplacedTypes})",
    )
  }
}
