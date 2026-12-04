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
package com.skydoves.compose.hotswan.device

import java.io.File

/**
 * `adb shell` joins its arguments with spaces and hands the line to the device's `/system/bin/sh`, which parses it
 * again. Every argument after `shell` is therefore shell syntax on the device unless it is quoted: a package name
 * from an untrusted project, typed text with a `;`, or an activity `.Main$Inner` whose `$Inner` the shell expands.
 */
internal object AdbShell {

  /** [command] (`adb [-s serial] shell <args>`) with each argument after `shell` quoted for the device's shell. */
  fun quoted(command: List<String>): List<String> {
    if (command.isEmpty() || !File(command.first()).name.startsWith("adb")) return command
    val shell = command.indexOf("shell")
    if (shell < 0) return command
    return command.subList(0, shell + 1) + command.subList(shell + 1, command.size).map(::quote)
  }

  /** [arg] as the device's shell reads it back: unchanged when it has no special characters, else single-quoted. */
  fun quote(arg: String): String =
    if (arg.isNotEmpty() && arg.all { it.isLetterOrDigit() || it in SAFE }) arg else "'" + arg.replace("'", "'\\''") + "'"

  private const val SAFE = "@%+=:,./-_"
}
