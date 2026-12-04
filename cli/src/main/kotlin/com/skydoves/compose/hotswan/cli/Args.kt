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

/** A usage mistake: printed with the command's help hint and exit code [ExitCode.USAGE]. */
internal class UsageException(message: String) : RuntimeException(message)

/**
 * Parsed command line. Options may appear anywhere after the command; `--name=value`, `--name value`
 * and the short aliases in [SHORT] are accepted, and `--` ends option parsing.
 */
internal class Args private constructor(
  val positionals: List<String>,
  private val values: Map<String, String>,
  private val flags: Set<String>,
) {
  /** Every option name the user passed, to reject typos with [requireKnown]. */
  val passedOptions: Set<String> get() = values.keys + flags

  fun value(name: String): String? = values[name]

  fun has(name: String): Boolean = name in flags || name in values

  fun int(name: String): Int? = values[name]?.let {
    it.toIntOrNull() ?: throw UsageException("--$name expects a whole number, got '$it'")
  }

  /** Durations accept `500ms`, `5s`, `2m` or a bare number of seconds. */
  fun durationMs(name: String): Long? = values[name]?.let { parseDurationMs(it) ?: throw UsageException("--$name expects a duration like 5s or 500ms, got '$it'") }

  /** Fails with a suggestion when an option the command does not know was passed. */
  fun requireKnown(command: String, allowed: Set<String>) {
    val known = allowed + GLOBAL_OPTIONS
    for (name in passedOptions) {
      if (name in known) continue
      val hint = known.minByOrNull { editDistance(it, name) }
        ?.takeIf { editDistance(it, name) <= 2 }
        ?.let { " (did you mean --$it?)" }
        .orEmpty()
      val dash = if (name.firstOrNull()?.isDigit() == true) " (a value starting with '-' goes after `--`: `hotswan $command -- -5`)" else ""
      throw UsageException("`hotswan $command` has no option --$name$hint$dash")
    }
  }

  fun positional(index: Int): String? = positionals.getOrNull(index)

  companion object {
    /** Options that take a value. Everything else that starts with `-` is a boolean flag. */
    val VALUE_OPTIONS: Set<String> = setOf(
      "project", "device", "app", "module", "variant", "task", "target", "out", "max-width",
      "timeout", "since", "index", "text", "lines", "distance", "id", "tag", "desc", "udid", "bundle-id",
      "scale", "port", "for", "jar", "dir", "name", "delay", "debounce", "journey", "ios-entry",
      "plugin-version",
    )

    val GLOBAL_OPTIONS: Set<String> = setOf("project", "device", "app", "json", "verbose", "no-color", "help", "quiet", "version")

    private val SHORT = mapOf(
      "s" to "device",
      "o" to "out",
      "p" to "project",
      "h" to "help",
      "v" to "verbose",
      "q" to "quiet",
    )

    fun parse(tokens: List<String>): Args {
      val positionals = ArrayList<String>()
      val values = LinkedHashMap<String, String>()
      val flags = LinkedHashSet<String>()
      var i = 0
      var optionsEnded = false
      while (i < tokens.size) {
        val token = tokens[i]
        when {
          optionsEnded || token == "-" || !token.startsWith("-") -> positionals += token
          token == "--" -> optionsEnded = true
          else -> {
            val body = if (token.startsWith("--")) token.removePrefix("--") else token.removePrefix("-")
            val rawName = body.substringBefore('=')
            val name = if (token.startsWith("--")) rawName else SHORT[rawName] ?: rawName
            val inline = if ('=' in body) body.substringAfter('=') else null
            when {
              name.isEmpty() -> throw UsageException("empty option '$token'")
              name in VALUE_OPTIONS -> {
                // The next token is not taken as the value when it is itself an option (`--timeout --json`);
                // a value that starts with `--` can still be given as `--name=--value`.
                val value = inline ?: tokens.getOrNull(i + 1)?.takeUnless { it.startsWith("--") }?.also { i++ }
                  ?: throw UsageException("--$name needs a value")
                values[name] = value
              }
              inline != null -> throw UsageException("--$name does not take a value")
              else -> flags += name
            }
          }
        }
        i++
      }
      return Args(positionals, values, flags)
    }

    internal fun parseDurationMs(raw: String): Long? {
      val s = raw.trim().lowercase()
      val match = Regex("^(\\d+(?:\\.\\d+)?)(ms|s|m)?$").find(s) ?: return null
      val number = match.groupValues[1].toDouble()
      return when (match.groupValues[2]) {
        "ms" -> number.toLong()
        "m" -> (number * 60_000).toLong()
        else -> (number * 1_000).toLong()
      }
    }

    internal fun editDistance(a: String, b: String): Int {
      val dp = IntArray(b.length + 1) { it }
      for (i in 1..a.length) {
        var prev = dp[0]
        dp[0] = i
        for (j in 1..b.length) {
          val tmp = dp[j]
          dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
          prev = tmp
        }
      }
      return dp[b.length]
    }
  }
}
