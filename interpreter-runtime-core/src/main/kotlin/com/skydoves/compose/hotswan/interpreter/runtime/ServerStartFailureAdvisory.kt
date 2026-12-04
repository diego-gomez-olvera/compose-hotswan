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
 * Explains what a failed reload-server start costs the user, and names the one cause that is silent,
 * total and fixable: a missing `android.permission.INTERNET`.
 *
 * [HotSwanV2Server.start] does not throw on a busy port (it scans and then retries in the
 * background), so a failure that reaches the caller's `catch` is one nothing will recover from. The
 * app still launches and looks healthy; the only symptom is that edits never arrive, so the message
 * must say the push path is off and must not blame a port conflict.
 *
 * An Android process without `android.permission.INTERNET` cannot call `socket(2)` at all, loopback
 * included: the failure is `java.net.SocketException: socket failed: EPERM (Operation not
 * permitted)` from `ServerSocket.setReuseAddress`, before any bind. `:interpreter-runtime`'s
 * manifest does not declare the permission, so an app that declares none of its own inherits none.
 *
 * The message names what is missing, what it costs and the single edit that fixes it, and explains
 * why a loopback-only dev tool needs `INTERNET`. This only reports and never throws: it runs inside a
 * `catch` on the app's startup path, where an exception would turn a degraded dev tool into a launch
 * crash.
 */
@InternalHotSwanApi
public object ServerStartFailureAdvisory {

  /**
   * The permission whose absence produces `EPERM`. Android gates `socket(2)` on it for every address,
   * loopback included.
   */
  public const val REQUIRED_PERMISSION: String = "android.permission.INTERNET"

  /**
   * Whether [t]'s cause chain carries the "the OS refused to create a socket" signal.
   *
   * Deliberately narrow: on Android a missing `INTERNET` permission surfaces as `EPERM`, in the
   * `SocketException` message or the `android.system.ErrnoException` beneath it, and `EPERM` on an
   * unprivileged loopback port has no other realistic cause. `EACCES` is not matched: that is what a
   * privileged port (< 1024) yields, and HotSwan's ports start at
   * [com.skydoves.compose.hotswan.protocol.Protocol.DEFAULT_INTERPRETER_PORT] (8601). Anything else
   * falls through to [genericMessage].
   *
   * The walk has a hop budget so a cyclic `cause` cannot hang the startup thread.
   */
  public fun isSocketPermissionDenied(t: Throwable?): Boolean {
    var current: Throwable? = t
    var hops = 0
    while (current != null && hops < MAX_CAUSE_HOPS) {
      val message = current.message
      if (message != null && message.contains(EPERM_TOKEN)) return true
      current = current.cause.takeIf { it !== current }
      hops++
    }
    return false
  }

  /**
   * The line a user sees when the reload server could not start: [missingPermissionMessage] when the
   * cause chain says the OS refused the socket, [genericMessage] otherwise. Log it at ERROR, since the
   * process has lost its push path for good and nothing later says so.
   */
  public fun describe(t: Throwable?): String =
    if (isSocketPermissionDenied(t)) missingPermissionMessage() else genericMessage(t)

  /**
   * Names the permission, what its absence costs, why a loopback-only tool needs it, and the exact
   * line to add to the debug manifest, so it is clear this does not ship to release users.
   */
  public fun missingPermissionMessage(): String =
    "hotswan: HOT RELOAD IS OFF for this run — this app does not hold $REQUIRED_PERMISSION, and " +
      "Android refused the socket() call itself (EPERM) before HotSwan could bind. There is no " +
      "on-device reload server, so every `hotReload` push will fail to connect and no edit you " +
      "make will reach the screen — the app otherwise launches and runs normally, which is why " +
      "nothing else looks wrong. HotSwan only ever talks to your IDE over loopback (127.0.0.1) and " +
      "sends nothing off the device, but Android gates socket() on this permission regardless of " +
      "the address. To fix it, add `<uses-permission android:name=\"$REQUIRED_PERMISSION\" />` to " +
      "`src/debug/AndroidManifest.xml` and reinstall the debug build; declaring it in the debug " +
      "source set keeps it out of your release manifest. Release builds are unaffected either way: " +
      "HotSwan instruments debug variants only."

  /** The fallback: what broke, what it costs, and that a busy port is not the cause. */
  public fun genericMessage(t: Throwable?): String =
    "hotswan: HOT RELOAD IS OFF for this run — the on-device reload server could not start " +
      "(${describeThrowable(t)}). No `hotReload` push will reach this process until the app is " +
      "restarted; nothing else about the app is affected. This is NOT a busy port: a port already " +
      "in use is retried in the background and never surfaces here. The stack trace follows."

  /** `ClassName: message`, or just `ClassName` when there is no message. Never throws. */
  private fun describeThrowable(t: Throwable?): String {
    if (t == null) return "cause unavailable"
    val name = t.javaClass.name
    val message = t.message
    return if (message.isNullOrBlank()) name else "$name: $message"
  }

  /** Cause-chain hop budget, against a cyclic `cause` on a startup thread. */
  private const val MAX_CAUSE_HOPS = 16

  /**
   * The errno Android reports when a process outside the `inet` group calls `socket(2)`. Matched as a
   * substring of the message, where both `SocketException` and `ErrnoException` put it.
   */
  private const val EPERM_TOKEN = "EPERM"
}
