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
 * A frozen copy of `HotSwanSessionToken` as Gradle plugin 2.0.0 to 2.2.0 ship it: the check their
 * `HotReloadTask` runs before every push, and the line it prints when the check fails.
 *
 * Those releases stay in users' builds, so this is the oracle the IDE's session argument is tested
 * against. Never edit it to make a test pass: a change here hides a change in what released Gradle
 * plugins accept.
 */
internal object LegacySessionTokenVerifier {

  // Public in the released 2.0.0-2.2.0 jars; it only keeps those versions talking to this IDE and has no security role.
  const val SHARED_SECRET: String = "hotswan-v2-session-6f4b1c9e"

  const val PROPERTY: String = "hotswanSession"

  const val TTL_MILLIS: Long = 10 * 60 * 1000L

  /** The head `HotReloadTask.push()` puts in front of [refusal] in the `GradleException` it throws. */
  const val REFUSAL_HEAD: String = "hotReload: refused — "

  enum class Verdict { OK, ABSENT, MALFORMED, BAD_SIGNATURE, WRONG_PROJECT, EXPIRED }

  fun issue(secret: String, projectId: String, nowMillis: Long): String {
    val payload = "$nowMillis.$projectId"
    return "$payload.${sign(secret, payload)}"
  }

  fun verify(token: String?, secret: String, projectId: String, nowMillis: Long): Verdict {
    if (token.isNullOrBlank()) return Verdict.ABSENT
    val lastDot = token.lastIndexOf('.')
    if (lastDot <= 0) return Verdict.MALFORMED
    val payload = token.substring(0, lastDot)
    val signature = token.substring(lastDot + 1)
    val issuedAt = payload.substringBefore('.').toLongOrNull() ?: return Verdict.MALFORMED
    val signedProject = payload.substringAfter('.', "")
    if (signedProject.isEmpty()) return Verdict.MALFORMED
    if (!constantTimeEquals(sign(secret, payload), signature)) return Verdict.BAD_SIGNATURE
    if (!sameProject(signedProject, projectId)) return Verdict.WRONG_PROJECT
    if (nowMillis - issuedAt > TTL_MILLIS || issuedAt - nowMillis > TTL_MILLIS) return Verdict.EXPIRED
    return Verdict.OK
  }

  fun refusal(verdict: Verdict): String = when (verdict) {
    Verdict.OK -> ""
    Verdict.ABSENT ->
      "this reload was not started by Compose HotSwan. The hot-reload tasks are driven by the IDE " +
        "plugin, which is where your licence lives — start the reload from the IDE rather than from " +
        "Gradle."
    Verdict.MALFORMED, Verdict.BAD_SIGNATURE ->
      "the session this reload presented could not be verified. Restart the IDE plugin's reload " +
        "session; if it keeps happening the plugin and this Gradle plugin are different versions."
    Verdict.WRONG_PROJECT ->
      "the session presented belongs to a different project. One IDE session cannot drive another " +
        "project's reload — start the reload from the IDE window that has THIS project open."
    Verdict.EXPIRED ->
      "the session this reload presented has expired. The IDE refreshes it on every reload, so this " +
        "usually means the task was invoked outside the IDE, or the machine's clock moved."
  }

  /** The released task compares the token's project with `rootProject.rootDir.absolutePath`. */
  fun sameProject(signed: String, actual: String): Boolean {
    val a = signed.replace('\\', '/').trimEnd('/')
    val b = actual.replace('\\', '/').trimEnd('/')
    if (a.isEmpty() || b.isEmpty()) return false
    return a == b || a.endsWith("/$b") || b.endsWith("/$a")
  }

  private fun sign(secret: String, payload: String): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
    return Base64.getUrlEncoder().withoutPadding()
      .encodeToString(mac.doFinal(payload.toByteArray(Charsets.UTF_8)))
  }

  private fun constantTimeEquals(a: String, b: String): Boolean {
    if (a.length != b.length) return false
    var diff = 0
    for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
    return diff == 0
  }
}
