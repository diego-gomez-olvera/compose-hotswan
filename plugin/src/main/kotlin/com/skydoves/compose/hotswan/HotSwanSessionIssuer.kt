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

import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The `-PhotswanSession=<token>` argument the hot-reload command carries, only so Gradle plugin 2.0.0 to
 * 2.2.0 keep accepting reloads from this IDE plugin. Those releases verify an HMAC token before every push
 * and refuse a reload without one; later versions ignore it.
 *
 * The secret ships in those released jars, so it is public and this has no security role. Do not rotate or
 * "fix" it: any other secret, property name or token format makes every pinned 2.0.0 to 2.2.0 Gradle plugin
 * refuse every reload. `LegacyGradleSessionCompatTest` checks the argument against a frozen copy of their
 * verifier.
 */
internal object HotSwanSessionIssuer {

  /** The secret Gradle plugin 2.0.0 to 2.2.0 verify with. */
  const val SHARED_SECRET: String = "hotswan-v2-session-6f4b1c9e"

  /** The Gradle property those versions read the token from. */
  const val PROPERTY: String = "hotswanSession"

  /**
   * How wide a window shares one token (see [gradleArg]): half of the 10-minute window those verifiers
   * accept, so the oldest token a bucket hands out is still only halfway through it.
   */
  const val BUCKET_MILLIS: Long = 5 * 60 * 1000L

  /** Set to any off-value to go back to a fresh token per invocation. */
  const val BUCKET_PROPERTY: String = "hotswan.session.bucket"

  /**
   * Set to any off-value to drop the session argument from the reload command, to A/B what Gradle plugin
   * 2.0.0 to 2.2.0 do without it on a real project. Off makes those versions refuse every reload.
   */
  const val LEGACY_TOKEN_PROPERTY: String = "hotswan.session.legacyToken"

  private val OFF_VALUES = setOf("false", "0", "off", "no", "disable", "disabled")

  /** Absent or unrecognised ⇒ bucketing ON; only an explicit off-value turns it off. */
  internal fun bucketingEnabled(): Boolean =
    System.getProperty(BUCKET_PROPERTY)?.trim()?.lowercase() !in OFF_VALUES

  /** Absent or unrecognised ⇒ the session argument is sent; only an explicit off-value drops it. */
  internal fun legacyTokenEnabled(): Boolean =
    System.getProperty(LEGACY_TOKEN_PROPERTY)?.trim()?.lowercase() !in OFF_VALUES

  /**
   * `-PhotswanSession=<token>` bound to [projectId], or `null` when there is nothing to bind to.
   *
   * The timestamp is quantised for the configuration cache. Some builds fingerprint the whole `-P` map,
   * not only the keys they read, so a value that changed on every invocation would miss the cache on every
   * save, even under a Gradle plugin that ignores it. Within one bucket the argument is byte-identical, the
   * same rule `HotReloadService` applies to the device port and `-Dorg.gradle.vfs.watch`; crossing a bucket
   * boundary is one miss that mints a fresh token.
   */
  fun gradleArg(projectId: String?, nowMillis: Long = System.currentTimeMillis()): String? {
    val bound = projectId?.trim().orEmpty()
    if (bound.isEmpty()) return null
    val issuedAt = if (bucketingEnabled()) nowMillis - Math.floorMod(nowMillis, BUCKET_MILLIS) else nowMillis
    val payload = "$issuedAt.$bound"
    return "-P$PROPERTY=$payload.${sign(payload)}"
  }

  private fun sign(payload: String): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(SHARED_SECRET.toByteArray(Charsets.UTF_8), "HmacSHA256"))
    return Base64.getUrlEncoder().withoutPadding()
      .encodeToString(mac.doFinal(payload.toByteArray(Charsets.UTF_8)))
  }
}
