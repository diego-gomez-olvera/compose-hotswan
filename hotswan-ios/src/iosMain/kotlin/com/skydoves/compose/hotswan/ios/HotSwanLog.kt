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
package com.skydoves.compose.hotswan.ios

import platform.Foundation.NSLog

/**
 * `NSLog`s a line that may contain arbitrary text, such as an exception message, a file name or a
 * refusal reason. Every log line carrying text HotSwan did not write must go through this function.
 *
 * A Kotlin string in a variadic slot (`NSLog("%@", s)`) traps on Kotlin/Native, so this uses
 * single-argument `NSLog`, which treats its argument as a format string. [hotSwanEscapeNSLogFormat]
 * escapes `%` first so the message cannot read nonexistent varargs.
 */
internal fun hotSwanLogLiteral(line: String) {
    NSLog(hotSwanEscapeNSLogFormat(line))
}

/** Escapes `%` as `%%` so [line] is inert as an `NSLog` format string. */
internal fun hotSwanEscapeNSLogFormat(line: String): String = line.replace("%", "%%")

