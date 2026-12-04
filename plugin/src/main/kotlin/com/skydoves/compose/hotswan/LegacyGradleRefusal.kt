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
package com.skydoves.compose.hotswan

/** The first Gradle plugin release whose reload task does not check the session argument. */
internal const val FIRST_SESSIONLESS_GRADLE_PLUGIN_VERSION: String = "2.3.0"

/**
 * What the user reads in place of the session refusal of Gradle plugin 2.0.0 to 2.2.0. Their own wording
 * talks about a licence and about starting the reload from the IDE, neither of which is the remedy.
 */
internal val LEGACY_GRADLE_REFUSAL_REMEDY: String =
  "Your project uses HotSwan Gradle plugin 2.0.0 to 2.2.0, which refused this reload. Update " +
    "`com.github.skydoves.compose.hotswan.compiler` to $FIRST_SESSIONLESS_GRADLE_PLUGIN_VERSION or newer, " +
    "sync Gradle, then run the app once (for Desktop, restart the app)."

/**
 * The refusal those versions throw from `HotReloadTask.push()`, `hotReload: refused <U+2014> <reason>`, to the
 * end of its line. Only they print it, and only for a session they could not verify: a clock more than
 * ten minutes off, an IDE project path Gradle sees under another name, or the session argument switched
 * off ([HotSwanSessionIssuer.LEGACY_TOKEN_PROPERTY]).
 *
 * The separator is matched in every spelling a charset round-trip can leave ([MARKER_SEPARATOR_SPELLINGS]):
 * on a Windows code page Gradle prints `?` for U+2014, and the head alone already names those versions.
 */
private val LEGACY_GRADLE_REFUSAL: Regex = Regex(
  "hotReload: refused[ \t]+(?:" + MARKER_SEPARATOR_SPELLINGS.joinToString("|") { Regex.escape(it) } + ")[^\r\n]*",
)

/**
 * [text] with each legacy refusal replaced by [LEGACY_GRADLE_REFUSAL_REMEDY]; anything else on the line
 * (Gradle's `> ` prefix, a task path in front) and every other line are kept as they are.
 */
internal fun rewriteLegacyGradleRefusal(text: String): String =
  LEGACY_GRADLE_REFUSAL.replace(text, Regex.escapeReplacement(LEGACY_GRADLE_REFUSAL_REMEDY))
