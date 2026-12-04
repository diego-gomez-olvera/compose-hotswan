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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

/**
 * Device-side (`iosArm64`) reload support: what it would take, stated explicitly instead of silently
 * doing nothing.
 *
 * The instant (socket) path is the one that could work on a device:
 *  - the reload server lives in `hotswan-ios/src/iosMain`, which builds for both `iosArm64` and
 *    `iosSimulatorArm64`, so it is already compiled into a device build;
 *  - it pushes op-stream data frames and loads no code, so unlike the warm-restart leg (which `dlopen`s
 *    a delivered framework) it has no code-signing dependency.
 *
 * Two host-side pieces are missing, both named by [iosDeviceReloadRefusal]:
 *  1. the port file: on a simulator the host reads `<container>/Documents/hotswan_v2_port` after
 *     `simctl get_app_container`; a device has no such command and needs `devicectl device copy from`;
 *  2. the transport: the host connects to `127.0.0.1:<port>`, which works because a simulator shares the
 *     host's loopback. A device needs a usbmuxd forward, and the usual tool (`iproxy`, from
 *     libimobiledevice) is not part of Xcode.
 *
 * The command construction is unit-tested; its behaviour on hardware is unverified, and the refusal says
 * so. The constructors are what the refusal quotes, so the developer gets the concrete commands.
 */
internal object IosDeviceReload {

  /** `iosArm64`, the physical-device target. Kept separate from the simulator set on purpose. */
  internal val IOS_DEVICE_TARGET_NAMES: Set<String> = setOf("iosarm64")

  /** True iff [targetName] is the iOS **device** target on a Kotlin/Native platform. Pure. */
  internal fun isIosDeviceReloadTarget(isNative: Boolean, targetName: String): Boolean =
    isNative && targetName.lowercase() in IOS_DEVICE_TARGET_NAMES

  /**
   * `xcrun devicectl device copy from …`: pulls one file out of the app's data container.
   *
   * The device analogue of `simctl get_app_container <udid> <bundle> data` plus a filesystem read: no device
   * command returns a container path the host can open, so the file is copied out instead.
   * `--domain-type appDataContainer` is the container the app's `Documents` lives in.
   */
  internal fun containerFileCopyCommand(
    udid: String,
    bundleId: String,
    sourceRelativePath: String,
    destination: String,
  ): List<String> = listOf(
    "xcrun", "devicectl", "device", "copy", "from",
    "--device", udid.trim(),
    "--domain-type", "appDataContainer",
    "--domain-identifier", bundleId.trim(),
    "--source", sourceRelativePath,
    "--destination", destination,
  )

  /**
   * `iproxy <hostPort> <devicePort> -u <udid>`: the usbmuxd forward the socket push would use.
   *
   * Argument order is local then remote, the opposite of `adb forward`'s reading; a test pins it.
   */
  internal fun portForwardCommand(udid: String, hostPort: Int, devicePort: Int): List<String> =
    listOf("iproxy", hostPort.toString(), devicePort.toString(), "-u", udid.trim())

  /**
   * The full answer a device target gets: what HotSwan can do, what it cannot, and the exact commands
   * involved. With no `iproxy` on `PATH` ([forwarderPresent] false) the advice starts with the install.
   */
  internal fun iosDeviceReloadRefusal(
    udid: String?,
    bundleId: String?,
    forwarderPresent: Boolean,
  ): String {
    val device = udid?.trim().orEmpty().ifEmpty { "<device-udid>" }
    val bundle = bundleId?.trim().orEmpty().ifEmpty { "<bundle-id>" }
    return buildString {
      append("hotswan-ios: hot reload on a physical device is NOT implemented — this task exists so that ")
      append("a device target answers instead of doing nothing.\n")
      append("  What is already true: the reload server is compiled into your device build (it lives in a ")
      append("source set that builds for iosArm64), and the instant path pushes data frames rather than ")
      append("loading code, so it carries no code-signing dependency.\n")
      append("  What is missing is host-side, and it is two things:\n")
      append("    1. reading the app's port file, which on a device means:\n")
      append("       ")
      append(containerFileCopyCommand(device, bundle, "Documents/hotswan_v2_port", "<tmp>").joinToString(" "))
      append("\n    2. forwarding the port over usbmuxd, which means:\n")
      append("       ")
      append(portForwardCommand(device, HOST_FORWARD_PORT_EXAMPLE, DEVICE_PORT_EXAMPLE).joinToString(" "))
      append("\n")
      if (!forwarderPresent) {
        append("  `iproxy` is not on your PATH — it ships with libimobiledevice, not with Xcode ")
        append("(`brew install libimobiledevice`).\n")
      }
      append("  ⚠ None of this has been run against an iPhone: the commands above are constructed and ")
      append("unit-tested, their behaviour on hardware is unverified. Use the simulator for hot reload ")
      append("today.")
    }
  }

  /** Illustrative ports for the refusal text; the real ones come from the app's own port file. */
  private const val HOST_FORWARD_PORT_EXAMPLE: Int = 8601
  private const val DEVICE_PORT_EXAMPLE: Int = 8601
}
