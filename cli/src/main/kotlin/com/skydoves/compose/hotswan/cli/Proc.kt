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

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** One finished child process. [stdout] is raw bytes because `screencap` output is binary. */
internal class ProcResult(
  val command: List<String>,
  val exitCode: Int,
  val stdout: ByteArray,
  val stderr: String,
  val timedOut: Boolean,
  val startError: String? = null,
) {
  val ok: Boolean get() = exitCode == 0 && !timedOut && startError == null
  val text: String get() = stdout.toString(Charsets.UTF_8)

  /** What went wrong, in one line a user can act on; `null` when the process succeeded. */
  fun failureSummary(): String? = when {
    startError != null -> "could not start `${command.first()}`: $startError"
    timedOut -> "`${command.joinToString(" ")}` timed out"
    exitCode != 0 -> "`${command.joinToString(" ")}` exited $exitCode: " +
      (stderr.ifBlank { text }).trim().lines().lastOrNull { it.isNotBlank() }.orEmpty()
    else -> null
  }
}

internal object Proc {

  /**
   * Runs [command] to completion. Both streams are drained on their own threads, so a child that fills
   * one pipe while we wait on the other cannot deadlock. Never throws: a missing binary becomes
   * [ProcResult.startError].
   */
  fun run(
    command: List<String>,
    timeoutMs: Long = 30_000,
    env: Map<String, String?> = emptyMap(),
    dir: File? = null,
    stdin: ByteArray? = null,
  ): ProcResult {
    val builder = ProcessBuilder(command)
    if (dir != null) builder.directory(dir)
    applyEnv(builder, env)
    val process = try {
      builder.start()
    } catch (e: Exception) {
      return ProcResult(command, -1, ByteArray(0), "", timedOut = false, startError = e.message ?: e.javaClass.simpleName)
    }
    if (stdin != null) {
      runCatching { process.outputStream.use { it.write(stdin) } }
    } else {
      runCatching { process.outputStream.close() }
    }
    val out = drain(process.inputStream)
    val err = drain(process.errorStream)
    val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
    if (!finished) {
      process.destroyForcibly()
      process.waitFor(2, TimeUnit.SECONDS)
    }
    out.join(2_000)
    err.join(2_000)
    return ProcResult(
      command = command,
      exitCode = if (finished) process.exitValue() else -1,
      stdout = out.bytes(),
      stderr = err.bytes().toString(Charsets.UTF_8),
      timedOut = !finished,
    )
  }

  /** `null` values remove the variable from the child's environment. */
  fun applyEnv(builder: ProcessBuilder, env: Map<String, String?>) {
    if (env.isEmpty()) return
    val target = builder.environment()
    for ((key, value) in env) {
      if (value == null) target.remove(key) else target[key] = value
    }
  }

  private class Drainer(private val input: InputStream) : Thread("hotswan-drain") {
    private val buffer = ByteArrayOutputStream()

    init {
      isDaemon = true
      start()
    }

    override fun run() {
      try {
        input.use { it.copyTo(buffer) }
      } catch (_: Exception) {
        // The process was destroyed mid-read; whatever arrived is kept.
      }
    }

    fun bytes(): ByteArray = synchronized(buffer) { buffer.toByteArray() }
  }

  private fun drain(input: InputStream): Drainer = Drainer(input)

  /** Quotes [arg] for the device's `/system/bin/sh`, which re-parses everything `adb shell` sends. */
  fun shellQuote(arg: String): String =
    if (arg.isNotEmpty() && arg.all { it.isLetterOrDigit() || it in "@%+=:,./-_" }) {
      arg
    } else {
      "'" + arg.replace("'", "'\\''") + "'"
    }

  /** Finds [name] on `PATH`, or `null`. */
  fun which(name: String, path: String? = System.getenv("PATH")): String? {
    val dirs = path?.split(File.pathSeparatorChar).orEmpty()
    val exts = if (Platform.isWindows) listOf(".exe", ".bat", ".cmd", "") else listOf("")
    for (dir in dirs) {
      if (dir.isBlank()) continue
      for (ext in exts) {
        val f = File(dir, name + ext)
        if (f.isFile && f.canExecute()) return f.absolutePath
      }
    }
    return null
  }
}

internal object Platform {
  private val os = System.getProperty("os.name").orEmpty().lowercase()
  val isWindows: Boolean = os.contains("win")
  val isMac: Boolean = os.contains("mac") || os.contains("darwin")
  val userHome: String = System.getProperty("user.home").orEmpty()
}
