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
import java.io.PrintWriter
import java.util.concurrent.TimeUnit

/** A compiler diagnostic pulled out of Gradle's output. */
internal data class CompileError(val file: String, val line: Int?, val column: Int?, val message: String) {
  fun display(root: File?): String {
    val shown = root?.let { relativize(file, it) } ?: file
    val pos = listOfNotNull(line, column).joinToString(":")
    return if (pos.isEmpty()) "$shown: $message" else "$shown:$pos $message"
  }
}

internal class GradleRun(
  val command: List<String>,
  val exitCode: Int,
  val timedOut: Boolean,
  val lines: List<String>,
  val startedAtMs: Long,
  val finishedAtMs: Long,
  /** Wall-clock time each task started, by path, from `> Task :x` lines. */
  val taskStarts: Map<String, Long>,
) {
  val ok: Boolean get() = exitCode == 0 && !timedOut
  val elapsedMs: Long get() = finishedAtMs - startedAtMs
  val compileErrors: List<CompileError> by lazy { GradleOutput.compileErrors(lines) }
  val whatWentWrong: String? by lazy { GradleOutput.whatWentWrong(lines) }
  val failedTasks: List<String> by lazy { GradleOutput.failedTasks(lines) }

  /** Lines a reload task prints for people (`hotReload: …`, `hotswan-ios: …`). */
  val hotswanLines: List<String> by lazy {
    lines.filter { it.startsWith("hotReload:") || it.startsWith("hotswan-ios:") || it.startsWith("hotswan-android:") }
  }
}

internal object Gradle {

  /**
   * `--no-watch-fs`: with file-system watching, a daemon that has not yet received the event for an edit made right
   * after the previous build reuses its old snapshot and skips the compile, so a reload reported "no code change" for
   * an edit it never compiled. The IDE plugin keeps watching on because its reloads share Android Studio's
   * configuration-cache entry; the CLI shares none.
   */
  internal val BASE_ARGS: List<String> = listOf("--console=plain", "--no-watch-fs")

  /**
   * Runs Gradle in [root] and streams each output line to [onLine] as it arrives, so the caller can show
   * which task is running. Output goes to [logFile] in full. Plain console, no `-q`: the `> Task` lines are
   * the progress signal and the compile errors print at the same level.
   */
  fun run(
    root: File,
    args: List<String>,
    logFile: File?,
    env: Map<String, String?> = emptyMap(),
    timeoutMs: Long = 15 * 60_000L,
    onLine: (String) -> Unit = {},
  ): GradleRun {
    val command = ProjectLocator.gradleCommand(root) + BASE_ARGS + args
    val started = System.currentTimeMillis()
    val builder = ProcessBuilder(command).directory(root).redirectErrorStream(true)
    Proc.applyEnv(builder, env)
    val lines = ArrayList<String>()
    val taskStarts = LinkedHashMap<String, Long>()
    logFile?.parentFile?.mkdirs()
    val writer = logFile?.let { PrintWriter(it.bufferedWriter()) }
    writer?.println("$ ${command.joinToString(" ")}")
    val process = try {
      builder.start()
    } catch (e: Exception) {
      writer?.println("could not start Gradle: ${e.message}")
      writer?.close()
      return GradleRun(command, -1, false, listOf("could not start Gradle: ${e.message}"), started, System.currentTimeMillis(), emptyMap())
    }
    runCatching { process.outputStream.close() }
    // Ctrl-C, or an agent killing the CLI, must not leave a Gradle client pushing into the app on its own.
    val reaper = Thread {
      if (process.isAlive) {
        process.descendants().forEach { it.destroy() }
        process.destroy()
      }
    }
    runCatching { Runtime.getRuntime().addShutdownHook(reaper) }
    val reader = Thread {
      try {
        process.inputStream.bufferedReader().useLines { seq ->
          for (line in seq) {
            synchronized(lines) { lines += line }
            if (line.startsWith("> Task ")) {
              val path = line.removePrefix("> Task ").substringBefore(' ')
              synchronized(taskStarts) { taskStarts.putIfAbsent(path, System.currentTimeMillis()) }
            }
            writer?.println(line)
            onLine(line)
          }
        }
      } catch (_: Exception) {
        // The process was destroyed; the lines read so far stand.
      }
    }.apply {
      isDaemon = true
      start()
    }
    val finished = try {
      process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (e: InterruptedException) {
      // A cancelled MCP call: the build must stop with it, not keep pushing into the app.
      process.descendants().forEach { it.destroy() }
      process.destroy()
      runCatching { Runtime.getRuntime().removeShutdownHook(reaper) }
      writer?.close()
      throw e
    }
    if (!finished) process.destroyForcibly()
    reader.join(5_000)
    runCatching { Runtime.getRuntime().removeShutdownHook(reaper) }
    val ended = System.currentTimeMillis()
    writer?.println("# exit=${if (finished) process.exitValue() else "timeout"} elapsed=${ended - started}ms")
    writer?.close()
    return GradleRun(
      command = command,
      exitCode = if (finished) process.exitValue() else -1,
      timedOut = !finished,
      lines = synchronized(lines) { lines.toList() },
      startedAtMs = started,
      finishedAtMs = ended,
      taskStarts = synchronized(taskStarts) { taskStarts.toMap() },
    )
  }
}

internal object GradleOutput {
  // K2: `e: file:///abs/Foo.kt:12:5 message`; K1: `e: /abs/Foo.kt: (12, 5): message`.
  // On Windows the URI form is `file:///C:/x/A.kt`; the drive letter's colon is part of the path.
  private val KOTLIN_K2 = Regex("^e: (?:file://)?/?([A-Za-z]:/[^:]+|/[^:]+):(\\d+):(\\d+) (.+)$")
  private val KOTLIN_K1 = Regex("^e: (?:file://)?(/[^:]+|[A-Za-z]:[^:]+): \\((\\d+), (\\d+)\\): (.+)$")
  private val KOTLIN_FILE_ONLY = Regex("^e: (?:file://)?(/[^:]+\\.kts?|[A-Za-z]:[^:]+\\.kts?): (.+)$")
  private val JAVA = Regex("^(/[^:]+\\.java|[A-Za-z]:[^:]+\\.java):(\\d+): error: (.+)$")

  fun compileErrors(lines: List<String>): List<CompileError> {
    val out = ArrayList<CompileError>()
    for (raw in lines) {
      val line = raw.trimEnd()
      val k2 = KOTLIN_K2.find(line)
      val k1 = if (k2 == null) KOTLIN_K1.find(line) else null
      val fileOnly = if (k2 == null && k1 == null) KOTLIN_FILE_ONLY.find(line) else null
      val java = if (k2 == null && k1 == null && fileOnly == null) JAVA.find(line) else null
      val error = when {
        k2 != null -> CompileError(k2.groupValues[1], k2.groupValues[2].toInt(), k2.groupValues[3].toInt(), k2.groupValues[4])
        k1 != null -> CompileError(k1.groupValues[1], k1.groupValues[2].toInt(), k1.groupValues[3].toInt(), k1.groupValues[4])
        fileOnly != null -> CompileError(fileOnly.groupValues[1], null, null, fileOnly.groupValues[2])
        java != null -> CompileError(java.groupValues[1], java.groupValues[2].toInt(), null, java.groupValues[3])
        else -> null
      }
      if (error != null) out += error
    }
    return out.distinct()
  }

  /** The `* What went wrong:` block, joined, without Gradle's `>` quoting. */
  fun whatWentWrong(lines: List<String>): String? {
    val start = lines.indexOfFirst { it.trim() == "* What went wrong:" }
    if (start < 0) return null
    val body = ArrayList<String>()
    for (line in lines.drop(start + 1)) {
      val t = line.trim()
      if (t.startsWith("* Try:") || t.startsWith("* Exception is:") || t.startsWith("* Get more help") ||
        t.startsWith("BUILD FAILED") || t.startsWith("* Where:")
      ) {
        break
      }
      if (t.isNotEmpty()) body += t.removePrefix("> ").trim()
    }
    return body.joinToString("\n").takeIf { it.isNotBlank() }
  }

  fun failedTasks(lines: List<String>): List<String> = lines
    .filter { it.startsWith("> Task ") && it.trimEnd().endsWith(" FAILED") }
    .map { it.removePrefix("> Task ").substringBefore(' ') }

  /** A short label for the task Gradle is running now, for the progress line. */
  fun progressLabel(taskPath: String): String {
    val name = taskPath.substringAfterLast(':')
    val module = taskPath.substringBeforeLast(':').ifEmpty { ":" }
    val verb = when {
      name.startsWith("hotReload") || name.startsWith("hotswanReload") -> "pushing"
      name.contains("Kotlin", ignoreCase = true) || name.startsWith("compile") -> "compiling"
      name.startsWith("ksp") || name.startsWith("kapt") -> "processing annotations"
      name.startsWith("install") -> "installing"
      name.startsWith("dex") || name.contains("Dex") -> "dexing"
      name.contains("Resources") || name.contains("Manifest") -> "processing resources"
      name.startsWith("link") -> "linking"
      else -> "running $name"
    }
    return "$verb $module"
  }
}

internal fun relativize(path: String, root: File): String {
  val rootPath = root.canonicalFile.path + File.separator
  val canonical = runCatching { File(path).canonicalFile.path }.getOrDefault(path)
  return if (canonical.startsWith(rootPath)) canonical.removePrefix(rootPath) else path
}
