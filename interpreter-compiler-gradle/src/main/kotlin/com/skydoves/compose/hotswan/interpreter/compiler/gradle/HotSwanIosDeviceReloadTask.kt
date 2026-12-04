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

import org.gradle.api.DefaultTask
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * The task an `iosArm64` target gets in place of a reload task. Hot reload on a physical device is not
 * implemented, so this task reloads nothing; it does two things, in this order:
 *  1. prints the standing refusal ([IosDeviceReload.iosDeviceReloadRefusal]);
 *  2. runs the device transport probe ([probeIosDeviceTransport]): enumerate the device, forward the
 *     reload port over usbmux, send the existing `0x1D` health frame, and report a three-way verdict.
 *
 * It is a diagnostic only: wired into no reload path, depends on no compilation, introduces no wire frame,
 * and never fails the build. Everything it spawns is bounded in time.
 */
@DisableCachingByDefault(because = "Probes a physical iOS device; the result depends on hardware state Gradle does not track")
public abstract class HotSwanIosDeviceReloadTask : DefaultTask() {

  /** The device UDID, when the caller supplied one. Only ever quoted back in the refusal. */
  @get:Input
  @get:Optional
  public abstract val udid: Property<String>

  /** The app's bundle id, when resolvable. Quoted back in the refusal, and used to read the port file. */
  @get:Input
  @get:Optional
  public abstract val bundleId: Property<String>

  /**
   * Arming flag for the wildcard-bind experiment (`-PhotswanIosProbeWildcardBind=true`).
   *
   * Set it only when the app was rebuilt with the runtime's loopback-only bind widened. It does not change
   * what is sent, only how a reply is interpreted (see [IosDeviceProbeVerdict.REPLY_FROM_NON_LOOPBACK]).
   * Defaults to false (the stock build).
   */
  @get:Input
  @get:Optional
  public abstract val wildcardBind: Property<Boolean>

  @TaskAction
  public fun explain() {
    // `lifecycle`, not `warn`: the developer asked for this by running the task.
    // The refusal comes first so the probe verdict is the last thing on screen.
    logger.lifecycle(
      IosDeviceReload.iosDeviceReloadRefusal(
        udid = udid.orNull,
        bundleId = bundleId.orNull,
        forwarderPresent = forwarderOnPath(),
      ),
    )
    logger.lifecycle("")
    // Never throws by construction; the guard keeps a probe fault from ever failing the build.
    val report = runCatching {
      probeIosDeviceTransport(
        requestedUdid = udid.orNull,
        bundleId = bundleId.orNull,
        wildcardBindAssumed = wildcardBind.getOrElse(false),
      )
    }.getOrElse { failure ->
      logger.lifecycle(
        "hotswan-ios: the iOS device transport probe itself failed and measured NOTHING — " +
          (failure.message ?: failure.javaClass.simpleName) +
          ". This is a probe fault, not a platform verdict; please report it.",
      )
      return
    }
    logger.lifecycle(renderIosDeviceProbeReport(report))
  }

  /**
   * Is `iproxy` on `PATH`? Read from `PATH` directly rather than by spawning: the refusal must stay cheap
   * and must never fail, and a missing tool is exactly the case being detected.
   */
  private fun forwarderOnPath(): Boolean =
    System.getenv("PATH").orEmpty().split(File.pathSeparatorChar)
      .any { dir -> dir.isNotBlank() && File(dir, "iproxy").let { it.isFile && it.canExecute() } }
}
