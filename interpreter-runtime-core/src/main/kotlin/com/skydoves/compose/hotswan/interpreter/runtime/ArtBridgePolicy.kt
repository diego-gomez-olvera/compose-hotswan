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
package com.skydoves.compose.hotswan.interpreter.runtime

/**
 * Policy for an ART call target that does not exist.
 *
 * The Compose compiler emits calls into the Compose runtime (`Composer.startReplaceGroup`,
 * `ComposerKt.traceEventStart`, …), and with version drift between the two, interpreted code can call
 * a method the app's runtime does not have.
 *
 * Default: fail fast. `NoSuchMethodError` from [ReflectionArtBridge] propagates out of the dispatch
 * loop, naming the missing method.
 *
 * With the JVM system property `hotswan.v2.ignoreUnknownArt=true`, the interpreter instead pushes a
 * type default (0 / 0L / 0.0 / `false` / `null`) and continues, silently dropping the call. That can
 * help while a Compose upgrade is ahead of the runtime, and is harmless for diagnostic calls such as
 * `traceEventStart`, but a call with a meaningful return value (a group key, a hash) will then
 * miscompose silently.
 *
 * Read once at class init, so a change takes effect on the next process start.
 */
internal object ArtBridgePolicy {

  /**
   * Whether to return a type default when an ART method or field lookup fails, from
   * `System.getProperty("hotswan.v2.ignoreUnknownArt")`. Read once at class init.
   */
  val ignoreUnknownArt: Boolean = run {
    val raw = System.getProperty(SYSTEM_PROPERTY_KEY)
    raw != null && raw.equals("true", ignoreCase = true)
  }

  /**
   * Type default for the first character of a JVM return descriptor, used when [ignoreUnknownArt] is
   * set and an ART lookup fails. Void yields `Unit`, which the caller never pushes.
   */
  fun defaultForReturnDescriptor(returnDesc: String): Any? = when (returnDesc[0]) {
    'V' -> Unit
    'B', 'S', 'I', 'C' -> 0
    'Z' -> false
    'J' -> 0L
    'F' -> 0f
    'D' -> 0.0
    else -> null
  }

  internal const val SYSTEM_PROPERTY_KEY: String = "hotswan.v2.ignoreUnknownArt"
}
