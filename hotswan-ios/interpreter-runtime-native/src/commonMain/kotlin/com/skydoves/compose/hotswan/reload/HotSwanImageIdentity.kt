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
package com.skydoves.compose.hotswan.reload

import kotlin.concurrent.Volatile

/**
 * Which Kotlin/Native image is answering this socket, and whether it still owns the port file.
 *
 * A warm restart `dlopen`s a new framework, a complete second Kotlin world with its own objects and its own
 * [HotSwanIosSocketServer]; the last writer of `Documents/hotswan_v2_port` decides which one the host talks
 * to. Without an identity, a superseded image could install a push into its own registry and report a
 * reload that never reaches the screen.
 *
 * [token] derives from this image's own copy of this object, so each image has a distinct token (the shell
 * refines it with the Mach-O name via [install]). It is checked through [ownershipVerdict] against the port
 * file and through the wire (`expectedImageId`, see [OpStreamReloadCodec]). Both checks allow the push when
 * information is missing.
 */
object HotSwanImageIdentity {

  /** Per-image token used until the shell [install]s one; same `<identity>@<image>` shape. */
  private val fallbackToken: String by lazy {
    "0x" + hashCode().toUInt().toString(16) + "@<unnamed-image>"
  }

  @Volatile
  private var installedTokenRef: String? = null

  @Volatile
  private var ownerProbeRef: (() -> String?)? = null

  /** The installed token, or null; lets the `0x1E` health JSON omit the field when none was installed. */
  val installedToken: String? get() = installedTokenRef

  /** This image's token: the installed one, else [fallbackToken]. Never blank. */
  val token: String get() = installedTokenRef ?: fallbackToken

  /** Publishes this image's identity before the socket binds; a blank [token] is ignored. */
  fun install(token: String) {
    if (token.isNotBlank()) installedTokenRef = token
  }

  /** Installs the probe that reads the owning image token from the port file (null when unknown). */
  fun installOwnerProbe(probe: (() -> String?)?) {
    ownerProbeRef = probe
  }

  /** Whether this image still owns the port file; a missing or throwing probe answers [HotSwanImageOwnership.Unknown]. */
  fun ownershipVerdict(): HotSwanImageOwnership {
    val probe = ownerProbeRef ?: return HotSwanImageOwnership.Unknown
    val owner = try {
      probe()
    } catch (_: Throwable) {
      null // a diagnostic read must never be able to fail a reload
    } ?: return HotSwanImageOwnership.Unknown
    if (owner.isBlank()) return HotSwanImageOwnership.Unknown
    return if (owner == token) HotSwanImageOwnership.Owner else HotSwanImageOwnership.Superseded(owner)
  }

  /** Test-only reset (process singleton would otherwise leak an identity across unit tests). */
  fun resetForTest() {
    installedTokenRef = null
    ownerProbeRef = null
  }
}

/** The verdict of [HotSwanImageIdentity.ownershipVerdict]. */
sealed interface HotSwanImageOwnership {

  /** The port file names this image. */
  data object Owner : HotSwanImageOwnership

  /** Unknown (no probe, unreadable file, or no image line): proceed normally. */
  data object Unknown : HotSwanImageOwnership

  /** The port file names [ownerToken]: a warm restart superseded this server, so pushes here must be refused. */
  data class Superseded(val ownerToken: String) : HotSwanImageOwnership
}
