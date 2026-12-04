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

import com.intellij.openapi.project.Project
import com.skydoves.compose.hotswan.IOS_SERIAL_PREFIX
import com.skydoves.compose.hotswan.LogEntry
import java.io.File
import java.util.Properties
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay

data class DeviceInfo(val serial: String, val model: String) {
  val displayName: String
    get() = if (model.isNotEmpty()) "$model ($serial)" else serial

  override fun toString(): String = if (serial.isEmpty()) model else displayName
}

/** Wall-clock budget for one `adb exec-out screencap -p`, enforced. */
internal const val SCREENCAP_TIMEOUT_MS: Long = 10_000L

/** Wall-clock budget for one [DeviceBridge.runCommand] fork (`adb ...` / `xcrun simctl ...`), enforced. */
private const val RUN_COMMAND_TIMEOUT_MS: Long = 30_000L

/**
 * How far into `screencap`'s stdout the image signature is looked for. Only a short `adb` warning can
 * ever precede it; 64 KiB is far past any of them, and a stream whose first 64 KiB carry no signature
 * reports `sampledByMs = -1` (not measured) rather than a fabricated instant.
 */
internal const val SIGNATURE_SCAN_WINDOW: Int = 1 shl 16

/**
 * A device screenshot plus the host-clock instant by which its pixels had provably been sampled.
 *
 * Not a `data class` on purpose: the payload is a `ByteArray`, whose generated `equals` would compare
 * identities and quietly mean the opposite of what a caller reads.
 */
class TimedScreenshot(val bytes: ByteArray, val sampledByMs: Long)

/**
 * Runs [builder] and reads its stdout to end-of-stream under an enforced deadline, reporting the instant the image
 * data began arriving.
 *
 * Takes a [ProcessBuilder] so `ScreencapReadBoundTest` can drive a real child that emits a PNG header and then
 * never exits (a wedged `screencap`) with no adb or device; a blocking bug can only be disproved by a test that
 * would hang without the fix.
 *
 * A daemon watchdog `destroyForcibly()`s the child at the deadline: closing the child's end of the pipe is the
 * only thing that unblocks a reader parked in `read`, which `waitFor(timeout)` cannot do.
 *
 * @return the image bytes and `sampledByMs`, or `null` on every failure (deadline expired, non-zero exit, too few
 *   bytes, no image signature). A timed-out capture yields nothing rather than a truncated image, which would diff
 *   as a screen-wide change.
 */
internal fun readImageStreamBounded(builder: ProcessBuilder, timeoutMs: Long): TimedScreenshot? {
  var started: Process? = null
  return try {
    val deadline = System.currentTimeMillis() + timeoutMs
    val process = builder.start()
    started = process
    val watchdog = Thread({
      try {
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) process.destroyForcibly()
      } catch (_: InterruptedException) {
        // the capture finished first; nothing to bound
      }
    }, "hotswan-screencap-watchdog")
    watchdog.isDaemon = true
    watchdog.start()

    val collected = java.io.ByteArrayOutputStream(1 shl 20)
    val chunk = ByteArray(1 shl 16)
    val head = ByteArray(SIGNATURE_SCAN_WINDOW)
    var headLen = 0
    var sampledByMs = -1L
    process.inputStream.use { stream ->
      while (true) {
        val n = stream.read(chunk)
        if (n < 0) break
        collected.write(chunk, 0, n)
        // Scan only the head, and only until the signature is found: one pass over at most 64 KiB, not a re-scan of
        // a growing multi-megabyte buffer.
        if (sampledByMs < 0 && headLen < head.size) {
          val take = minOf(n, head.size - headLen)
          System.arraycopy(chunk, 0, head, headLen, take)
          headLen += take
          if (imageSignatureIndex(head, headLen) >= 0) sampledByMs = System.currentTimeMillis()
        }
      }
    }
    val exited = process.waitFor(
      (deadline - System.currentTimeMillis()).coerceAtLeast(0L),
      TimeUnit.MILLISECONDS,
    )
    watchdog.interrupt()
    val bytes = collected.toByteArray()
    when {
      !exited -> {
        process.destroyForcibly()
        null
      }
      // A watchdog kill lands here too (128+SIGKILL), so a wedged capture is a null, not an image.
      process.exitValue() != 0 || bytes.size < 100 -> null
      else -> {
        // Strip any prefix before the PNG/JPEG signature: multi-display emulators print a warning to stdout before
        // the image data.
        stripToImageSignature(bytes)?.let { TimedScreenshot(it, sampledByMs) }
      }
    }
  } catch (_: Exception) {
    started?.destroyForcibly()
    null
  }
}

/** Find the PNG or JPEG signature and strip any preceding bytes (e.g., adb warnings). */
private fun stripToImageSignature(bytes: ByteArray): ByteArray? {
  val offset = imageSignatureIndex(bytes, bytes.size)
  return when {
    offset == 0 -> bytes
    offset > 0 -> bytes.copyOfRange(offset, bytes.size)
    else -> bytes
  }
}

/**
 * Index of the first PNG or JPEG signature within `buf[0 until len]`, or `-1`.
 *
 * Pure so the "when were these pixels sampled?" bound is unit-testable without adb. It is the search
 * [DeviceBridge.captureScreenshot] uses to strip a leading `adb` warning, run incrementally so the answer is a
 * time as well as an offset.
 */
internal fun imageSignatureIndex(buf: ByteArray, len: Int): Int {
  val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
  val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
  fun find(needle: ByteArray): Int {
    outer@ for (i in 0..len - needle.size) {
      for (j in needle.indices) {
        if (buf[i + j] != needle[j]) continue@outer
      }
      return i
    }
    return -1
  }
  val p = find(png)
  if (p >= 0) return p
  return find(jpeg)
}

class DeviceBridge(
  private val project: Project,
  private val onLog: (LogEntry) -> Unit,
) {

  private val adbPath: String? by lazy { findAdb() }

  /** Auto-detects the app package and main activity from project files. */
  fun detectAppPackage(): Pair<String, String>? {
    val basePath = project.basePath ?: return null
    var packageName = ""
    var activityName = ""

    for (buildFile in listOf(File(basePath, "app/build.gradle.kts"), File(basePath, "app/build.gradle"))) {
      if (!buildFile.exists()) continue
      buildFile.readLines().forEach { line ->
        Regex("""applicationId\s*=\s*"([^"]+)"""").find(line)?.let {
          packageName = it.groupValues[1]
        }
      }
    }

    val manifest = File(basePath, "app/src/main/AndroidManifest.xml")
    if (manifest.exists()) {
      val content = manifest.readText()
      Regex("""android:name="([^"]+)"[^>]*>[\s\S]*?MAIN[\s\S]*?LAUNCHER""").find(content)?.let {
        activityName = it.groupValues[1]
        if (activityName.startsWith(".") && packageName.isNotEmpty()) {
          activityName = packageName + activityName
        }
      }
    }

    return if (packageName.isNotEmpty()) packageName to activityName else null
  }

  /** Lists connected ADB devices (serial numbers). */
  fun listDevices(): List<String> {
    val adb = adbPath ?: return emptyList()
    val result = runCommand(adb, "devices")
    if (!result.success) return emptyList()
    return result.output.lineSequence()
      .drop(1) // skip "List of devices attached" header
      .map { it.trim() }
      .filter { it.endsWith("device") }
      .map { it.substringBefore('\t').trim() }
      .filter { it.isNotEmpty() }
      .toList()
  }

  /**
   * True if `adb forward --list` shows a device forwarding local `tcp:[port]`, i.e. the server answering
   * `127.0.0.1:[port]` is an Android device bridge, not a JVM-desktop server (both answer the same loopback port).
   * No adb or a command failure answers false.
   */
  fun isPortAdbForwarded(port: Int): Boolean {
    val adb = adbPath ?: return false
    val result = runCommand(adb, "forward", "--list")
    return result.success && result.output.lineSequence().any { it.contains("tcp:$port") }
  }

  /**
   * Lists connected ADB devices with model information, parsing `adb devices -l` output like:
   *   emulator-5556  device product:X model:sdk_gphone64_arm64 device:Y
   */
  fun listDevicesDetailed(): List<DeviceInfo> {
    val adb = adbPath
    if (adb == null) {
      onLog(LogEntry(message = "adb not found — cannot list devices", isError = true))
      return emptyList()
    }
    val result = runCommand(adb, "devices", "-l")
    if (!result.success) {
      onLog(LogEntry(message = "adb devices failed: ${result.output}", isError = true))
      return emptyList()
    }
    val devices = result.output.lineSequence()
      .drop(1) // skip "List of devices attached" header
      .map { it.trim() }
      .filter { it.isNotEmpty() }
      .filter { line ->
        // Match lines with "device" status (tab or space separated)
        val parts = line.split("\\s+".toRegex())
        parts.size >= 2 && parts[1] == "device"
      }
      .mapNotNull { line ->
        val serial = line.split("\\s+".toRegex()).firstOrNull()?.trim()
        if (serial.isNullOrEmpty()) return@mapNotNull null
        val modelMatch = Regex("""model:(\S+)""").find(line)
        val model = modelMatch?.groupValues?.get(1)?.replace('_', ' ') ?: ""
        DeviceInfo(serial, model)
      }
      .toList()
    return devices
  }

  /**
   * Lists booted iOS simulators as pseudo-devices for the tool-window device list: parses each `Booted` entry of
   * `xcrun simctl list devices booted` into a [DeviceInfo] with serial `iossim:<UDID>` and the simulator name as
   * model. Returns an empty list on a non-mac host or when `xcrun` is missing or fails, so Android and Desktop
   * enumeration is never affected.
   */
  fun listBootedSimulators(): List<DeviceInfo> = listBootedSimulatorsOrNull().orEmpty()

  /**
   * The booted simulators, or `null` when `simctl` could not say. A failed enumeration is not "nothing is booted":
   * read that way, the reload path would skip the iOS leg and a live simulator would go stale silently.
   */
  fun listBootedSimulatorsOrNull(): List<DeviceInfo>? {
    if (!isMac) return emptyList()
    val result = runCommand("xcrun", "simctl", "list", "devices", "booted")
    if (!result.success) return null
    return parseBootedSimulators(result.output)
  }

  private data class CommandResult(val exitCode: Int, val output: String, val success: Boolean = exitCode == 0)

  /**
   * Runs every `adb` and `xcrun simctl` fork in this class under an enforced deadline.
   *
   * A read to EOF returns only when the child exits or closes stdout, so reading before `waitFor` would park the
   * caller forever on a wedged child. [listBootedSimulators] runs `xcrun simctl list devices booted` through this
   * on the tool window's 3 s device poll, on the connection poll and on the reload path. [runCommandBounded] drains
   * on a daemon thread and enforces the deadline on this thread. A timeout and a failed spawn are both
   * `exitCode = -1`, the first naming the command that hung.
   */
  private fun runCommand(vararg args: String): CommandResult {
    val outcome = runCommandBounded(
      ProcessBuilder(AdbShell.quoted(args.toList())).redirectErrorStream(true),
      RUN_COMMAND_TIMEOUT_MS,
    )
    return when (outcome.exitCode) {
      COMMAND_TIMED_OUT -> CommandResult(
        exitCode = -1,
        output = "Process timed out after ${RUN_COMMAND_TIMEOUT_MS / 1000}s: ${args.joinToString(" ")}",
      )
      COMMAND_NOT_SPAWNED -> CommandResult(exitCode = -1, output = outcome.output)
      else -> CommandResult(exitCode = outcome.exitCode, output = outcome.output.trim())
    }
  }

  private val isWindows = System.getProperty("os.name").lowercase().contains("win")
  private val isMac = System.getProperty("os.name").lowercase().contains("mac")

  private fun findAdb(): String? {
    val adbName = if (isWindows) "adb.exe" else "adb"
    val sdkDir = findAndroidSdk()
    if (sdkDir != null) {
      val adb = File(sdkDir, "platform-tools${File.separator}$adbName")
      if (adb.exists()) return adb.absolutePath
    }
    return try {
      val cmd = if (isWindows) arrayOf("where", "adb") else arrayOf("which", "adb")
      val process = ProcessBuilder(*cmd).start()
      val path = process.inputStream.bufferedReader().readText().trim().lines().first()
      if (process.waitFor() == 0 && path.isNotEmpty()) path else null
    } catch (_: Exception) { null }
  }

  private fun findAndroidSdk(): String? {
    // 1. Android Studio's own SDK path (via reflection, to avoid a compile-time dependency)
    getIdeSdkPath()?.let { return it }
    // 2. Environment variables
    System.getenv("ANDROID_HOME")?.let { if (File(it).exists()) return it }
    System.getenv("ANDROID_SDK_ROOT")?.let { if (File(it).exists()) return it }
    // 3. local.properties
    val basePath = project.basePath
    if (basePath != null) {
      val localProps = File(basePath, "local.properties")
      if (localProps.exists()) {
        val props = Properties()
        localProps.inputStream().use { props.load(it) }
        props.getProperty("sdk.dir")?.let { if (File(it).exists()) return it }
      }
    }
    // 4. Standard installation paths (macOS, Linux, Windows)
    val home = System.getProperty("user.home")
    val localAppData = System.getenv("LOCALAPPDATA")
    listOfNotNull(
      "$home/Library/Android/sdk",         // macOS default
      "$home/Android/Sdk",                 // Linux default
      localAppData?.let { "$it\\Android\\Sdk" }, // Windows default
      "/usr/local/lib/android/sdk",        // GitHub Actions runners
    ).forEach {
      if (File(it).exists()) return it
    }
    // 5. Derive SDK root from adb in PATH (adb lives in <sdk>/platform-tools/adb)
    getSdkFromAdbInPath()?.let { return it }
    return null
  }

  /**
   * If `adb` is on PATH, derives the SDK root from its location, e.g. `/usr/local/bin/adb` resolving to
   * `<sdk>/platform-tools/adb` gives `<sdk>`.
   */
  private fun getSdkFromAdbInPath(): String? {
    return try {
      val cmd = if (isWindows) arrayOf("where", "adb") else arrayOf("which", "adb")
      val process = ProcessBuilder(*cmd).start()
      val adbPath = process.inputStream.bufferedReader().readText().trim().lines().first()
      if (process.waitFor() != 0 || adbPath.isEmpty()) return null
      // Resolve symlinks to get the real path
      val realAdb = File(adbPath).canonicalFile
      // adb is at <sdk>/platform-tools/adb
      val platformTools = realAdb.parentFile ?: return null
      if (platformTools.name != "platform-tools") return null
      val sdkRoot = platformTools.parentFile ?: return null
      sdkRoot.absolutePath.takeIf { File(it).exists() }
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Retrieves the Android SDK path from Android Studio's [IdeSdks] via reflection. Returns null when running in
   * IntelliJ IDEA without the Android plugin.
   */
  private fun getIdeSdkPath(): String? {
    return try {
      val clazz = Class.forName("com.android.tools.idea.sdk.IdeSdks")
      val instance = clazz.getMethod("getInstance").invoke(null)
      val sdkPath = clazz.getMethod("getAndroidSdkPath").invoke(instance) as? File
      sdkPath?.absolutePath?.takeIf { File(it).exists() }
    } catch (_: Throwable) {
      null
    }
  }

  /**
   * Gets the MD5 hash of the installed APK on the device, using `adb shell pm path` plus `adb shell md5sum`
   * (much faster than `adb pull`). Returns the hex MD5 string, or null if it could not be computed.
   */
  fun getDeviceApkMd5(packageName: String, deviceSerial: String = ""): String? {
    val adb = adbPath ?: return null

    // Step 1: get the APK path on the device.
    val pmCmd = if (deviceSerial.isNotEmpty()) {
      listOf(adb, "-s", deviceSerial, "shell", "pm", "path", packageName)
    } else {
      listOf(adb, "shell", "pm", "path", packageName)
    }
    val pmResult = runCommand(*pmCmd.toTypedArray())
    if (!pmResult.success) return null

    val apkPath = pmResult.output.lines()
      .firstOrNull { it.startsWith("package:") }
      ?.removePrefix("package:")
      ?.trim()
      ?: return null

    // Step 2: compute the MD5 on the device.
    val md5Cmd = if (deviceSerial.isNotEmpty()) {
      listOf(adb, "-s", deviceSerial, "shell", "md5sum", apkPath)
    } else {
      listOf(adb, "shell", "md5sum", apkPath)
    }
    val md5Result = runCommand(*md5Cmd.toTypedArray())
    if (!md5Result.success) return null

    return md5Result.output.trim().split("\\s+".toRegex()).firstOrNull()
  }

  /**
   * Pulls the installed APK from the device to a local temp file (`adb shell pm path`, then `adb pull`).
   *
   * Returns the local file, or null if the APK could not be retrieved. The caller is responsible for cleanup.
   */
  fun pullInstalledApk(packageName: String, deviceSerial: String = ""): File? {
    val adb = adbPath ?: return null

    // Get the APK path on the device.
    val pmCmd = if (deviceSerial.isNotEmpty()) {
      listOf(adb, "-s", deviceSerial, "shell", "pm", "path", packageName)
    } else {
      listOf(adb, "shell", "pm", "path", packageName)
    }
    val pmResult = runCommand(*pmCmd.toTypedArray())
    if (!pmResult.success) return null

    val deviceApkPath = pmResult.output.lines()
      .firstOrNull { it.startsWith("package:") }
      ?.removePrefix("package:")
      ?.trim()
      ?: return null

    // Pull to a temp file.
    val tempApk = File.createTempFile("hotswan-device-", ".apk")
    val pullCmd = if (deviceSerial.isNotEmpty()) {
      listOf(adb, "-s", deviceSerial, "pull", deviceApkPath, tempApk.absolutePath)
    } else {
      listOf(adb, "pull", deviceApkPath, tempApk.absolutePath)
    }
    val pullResult = runCommand(*pullCmd.toTypedArray())
    if (!pullResult.success || !tempApk.exists() || tempApk.length() == 0L) {
      tempApk.delete()
      return null
    }

    onLog(LogEntry(message = "Pulled installed APK from device (${tempApk.length() / 1024}KB)"))
    return tempApk
  }

  /**
   * Force-stops the app and relaunches it.
   *
   * @return the package name actually launched. It may differ from [packageName] when that package was not found
   *   and a matching package (with a suffix) was found on the device; callers should update their settings with it.
   */
  suspend fun restartApp(packageName: String, deviceSerial: String = ""): String {
    val adb = adbPath ?: return packageName
    val serialArgs = if (deviceSerial.isNotEmpty()) listOf("-s", deviceSerial) else emptyList()

    // Force stop.
    runCommand(adb, *serialArgs.toTypedArray(), "shell", "am", "force-stop", packageName)
    onLog(LogEntry(message = "Force stopped $packageName"))

    // Try launching with the given packageName first.
    val launched = tryLaunchPackage(adb, serialArgs, packageName)
    if (launched) {
      delay(3000)
      return packageName
    }

    // Package not found: search the device for a package with a suffix, as AGP appends applicationIdSuffix (build
    // type) and product flavors, e.g. "com.example.app" -> "com.example.app.demo.debug".
    val matchingPackage = findMatchingPackage(adb, serialArgs.toTypedArray(), packageName)
    if (matchingPackage != null) {
      onLog(LogEntry(message = "Package '$packageName' not found — trying '$matchingPackage'"))
      // Force-stop the matching package too.
      runCommand(adb, *serialArgs.toTypedArray(), "shell", "am", "force-stop", matchingPackage)
      val retryLaunched = tryLaunchPackage(adb, serialArgs, matchingPackage)
      if (retryLaunched) {
        onLog(LogEntry(message = "Auto-resolved Application ID: $matchingPackage", isSuccess = true))
        delay(3000)
        return matchingPackage
      }
    }

    onLog(LogEntry(message = "Failed to launch $packageName. Check Application ID in Settings.", isError = true))
    delay(3000)
    return packageName
  }

  /** Attempts to launch a package. Returns true if successful. */
  private suspend fun tryLaunchPackage(adb: String, serialArgs: List<String>, packageName: String): Boolean {
    val launchActivity = resolveLauncherActivity(adb, serialArgs.toTypedArray(), packageName)
    val activityPattern = Regex("^[a-zA-Z0-9._/\$]+$")

    delay(1000) // wait for force-stop to take effect

    if (launchActivity != null && activityPattern.matches(launchActivity)) {
      val launchResult = runCommand(adb, *serialArgs.toTypedArray(), "shell", "am", "start", "-n", launchActivity)
      if (!launchResult.output.contains("Error")) {
        onLog(LogEntry(message = "Relaunched $launchActivity"))
        return true
      }
    }

    // Fallback: launch via the LAUNCHER intent with monkey.
    val monkeyResult = runCommand(adb, *serialArgs.toTypedArray(), "shell", "monkey", "-p", packageName, "-c", "android.intent.category.LAUNCHER", "1")
    if (monkeyResult.output.contains("Events injected: 1")) {
      onLog(LogEntry(message = "Relaunched $packageName (via monkey)"))
      return true
    }

    return false
  }

  /**
   * Resolves the LAUNCHER activity for the given package:
   * 1. `cmd package resolve-activity --brief` (fast, reliable on API 24+)
   * 2. `dumpsys package` parsing (broader compatibility)
   */
  private fun resolveLauncherActivity(adb: String, serialArgs: Array<String>, packageName: String): String? {
    // Strategy 1: resolve-activity --brief.
    try {
      val resolveResult = runCommand(adb, *serialArgs, "shell", "cmd", "package", "resolve-activity", "--brief", packageName)
      val resolved = resolveResult.output.lines().lastOrNull()?.trim()
        ?.takeIf { it.contains("/") && !it.contains("No activity") }
      if (resolved != null) return resolved
    } catch (_: Exception) {}

    // Strategy 2: parse dumpsys package for the LAUNCHER category.
    try {
      val dumpsysResult = runCommand(adb, *serialArgs, "shell", "dumpsys", "package", packageName)
      val lines = dumpsysResult.output.lines()
      for (i in lines.indices) {
        if (lines[i].contains("android.intent.category.LAUNCHER")) {
          // The activity name is typically a few lines above the LAUNCHER line.
          for (j in i downTo maxOf(0, i - 10)) {
            val match = Regex("($packageName/[\\w.]+)").find(lines[j])
            if (match != null) return match.groupValues[1]
          }
        }
      }
    } catch (_: Exception) {}

    return null
  }

  /**
   * Verifies a package exists on the device; if not, searches for a matching package with a suffix
   * (applicationIdSuffix, product flavor).
   *
   * @return the verified package name (the original if it exists, or the discovered match), or null if no
   *   matching package was found on the device.
   */
  fun resolvePackageName(packageName: String, deviceSerial: String = ""): String? {
    val adb = adbPath ?: return null
    val serialArgs = if (deviceSerial.isNotEmpty()) arrayOf("-s", deviceSerial) else emptyArray()

    // Check whether the exact package exists on the device.
    val checkResult = runCommand(adb, *serialArgs, "shell", "pm", "path", packageName)
    if (checkResult.success && checkResult.output.contains("package:")) {
      return packageName // exact match exists
    }

    // Not found: search for matching packages with a suffix.
    return findMatchingPackage(adb, serialArgs, packageName)
  }

  /**
   * Searches installed packages on the device for a base applicationId, handling the applicationIdSuffix (".debug")
   * and product flavors (".demo") that AGP appends at build time.
   */
  private fun findMatchingPackage(adb: String, serialArgs: Array<String>, basePackageName: String): String? {
    return try {
      val result = runCommand(adb, *serialArgs, "shell", "pm", "list", "packages")
      result.output.lines()
        .mapNotNull { it.removePrefix("package:").trim().takeIf { pkg -> pkg.isNotEmpty() } }
        .firstOrNull { it.startsWith("$basePackageName.") && it != basePackageName }
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Installs an APK file on the device via `adb install -r -t`. `-t` allows test-only APKs (common for debug
   * builds).
   */
  fun installApk(apkFile: File, deviceSerial: String = ""): Boolean {
    val adb = adbPath ?: return false
    val cmd = if (deviceSerial.isNotEmpty()) {
      listOf(adb, "-s", deviceSerial, "install", "-r", "-t", apkFile.absolutePath)
    } else {
      listOf(adb, "install", "-r", "-t", apkFile.absolutePath)
    }
    val result = runCommand(*cmd.toTypedArray())
    if (result.success) {
      onLog(LogEntry(message = "APK installed on device"))
    } else {
      onLog(LogEntry(message = "APK install failed: ${result.output}", isError = true))
    }
    return result.success
  }

  /** Searches running processes (`ps`) for one whose name starts with the base package. */
  fun findRunningPackage(basePackageName: String, deviceSerial: String = ""): String? {
    val adb = adbPath ?: return null
    val serialArg = if (deviceSerial.isNotEmpty()) listOf("-s", deviceSerial) else emptyList()
    val cmd = listOf(adb) + serialArg + listOf("shell", "ps", "-A", "-o", "NAME")
    val result = runCommand(*cmd.toTypedArray())
    if (!result.success) return null
    return result.output.lines()
      .map { it.trim() }
      .firstOrNull { it.startsWith(basePackageName) && it.isNotEmpty() }
  }

  /** Checks whether an app is running on the device. */
  fun isAppRunning(packageName: String, deviceSerial: String = ""): Boolean {
    val adb = adbPath ?: return false
    val serialArg = if (deviceSerial.isNotEmpty()) listOf("-s", deviceSerial) else emptyList()
    val cmd = listOf(adb) + serialArg + listOf("shell", "pidof", packageName)
    val result = runCommand(*cmd.toTypedArray())
    return result.success && result.output.trim().isNotEmpty()
  }

  /** Launches HotSwanPreviewActivity on the device to render a specific @Preview composable. */
  fun launchPreview(composableFqName: String, deviceSerial: String, packageName: String): String? {
    val adb = adbPath ?: return "ADB not found"
    val serialArg = if (deviceSerial.isNotEmpty()) listOf("-s", deviceSerial) else emptyList()
    val cmd = listOf(adb) + serialArg + listOf(
      "shell", "am", "start",
      "-n", "$packageName/com.skydoves.compose.hotswan.preview.HotSwanPreviewActivity",
      "-f", "0x04000000",  // FLAG_ACTIVITY_CLEAR_TOP: destroy the existing instance, create a new one with a fresh Intent
      "--es", "composable", composableFqName,
    )
    val result = runCommand(*cmd.toTypedArray())
    if (!result.success || result.output.contains("Error")) {
      val rawError = result.output.trim().ifEmpty { "Unknown error (exit ${result.exitCode})" }
      // Show a user-friendly message when the preview dependency is missing.
      val error = if (rawError.contains("does not exist") && rawError.contains("HotSwanPreviewActivity")) {
        "Preview library not found. Add the preview dependency and check the setup guide: https://hotswan.dev/docs/preview"
      } else {
        rawError
      }
      onLog(LogEntry(message = "Preview launch failed: $error", isError = true))
      return error
    }
    return null
  }

  /**
   * Captures a screenshot from the device via `adb exec-out screencap -p`. Returns raw PNG bytes, or null if the
   * capture failed.
   */
  fun captureScreenshot(deviceSerial: String = ""): ByteArray? =
    captureScreenshotTimed(deviceSerial)?.bytes

  /**
   * [captureScreenshot], plus when the device's pixels were sampled, with the read bounded by the timeout.
   *
   * `readBytes()` returns only at end-of-stream, which a child's stdout reaches only when the child exits or closes
   * it, so a wedged `adb`/`screencap` (an unresponsive device, a hung USB transfer, an `adb` stuck on a dead server)
   * would park the calling thread indefinitely, with any `waitFor(timeout)` after the read unreachable. On the
   * reload path that thread holds the gate in `RELOADING`, so one wedged capture would stop hot reload for the
   * session. [readImageStreamBounded]'s watchdog closes the pipe at the deadline, which is what unblocks the read.
   * Stderr is discarded rather than left undrained, which could otherwise fill its pipe buffer and block `adb`; the
   * multi-display warning this function strips arrives on stdout.
   *
   * `sampledByMs` is the host-clock instant by which the framebuffer had provably been read: the arrival of the
   * first PNG/JPEG signature byte. `screencap` grabs the framebuffer before encoding, so the signature cannot
   * precede the grab; it is a sound upper bound, and much earlier than the process's exit, early enough to prove a
   * "before" shot predates a reload that started while the transfer was still running. `-1` when no signature was
   * seen inside [SIGNATURE_SCAN_WINDOW] bytes, meaning not measured. See
   * [com.skydoves.compose.hotswan.timeline.beforeShotDisposition] for the consumer.
   */
  fun captureScreenshotTimed(
    deviceSerial: String = "",
    timeoutMs: Long = SCREENCAP_TIMEOUT_MS,
  ): TimedScreenshot? {
    val adb = adbPath ?: return null
    val cmd = if (deviceSerial.isNotEmpty()) {
      listOf(adb, "-s", deviceSerial, "exec-out", "screencap", "-p")
    } else {
      listOf(adb, "exec-out", "screencap", "-p")
    }
    return readImageStreamBounded(
      ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD),
      timeoutMs,
    )
  }

  // Device input over adb. All coordinates are screen pixels.

  fun sendTap(x: Int, y: Int, deviceSerial: String = ""): Boolean {
    val adb = adbPath ?: return false
    val serialArg = if (deviceSerial.isNotEmpty()) listOf("-s", deviceSerial) else emptyList()
    val cmd = listOf(adb) + serialArg + listOf("shell", "input", "tap", x.toString(), y.toString())
    return runCommand(*cmd.toTypedArray()).success
  }

  /** Long press: a zero-length swipe held for [durationMs]. */
  fun sendLongPress(x: Int, y: Int, durationMs: Int = 600, deviceSerial: String = ""): Boolean {
    val adb = adbPath ?: return false
    val serialArg = if (deviceSerial.isNotEmpty()) listOf("-s", deviceSerial) else emptyList()
    val cmd = listOf(adb) + serialArg +
      listOf("shell", "input", "swipe", x.toString(), y.toString(), x.toString(), y.toString(), durationMs.toString())
    return runCommand(*cmd.toTypedArray()).success
  }

  fun sendSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 300, deviceSerial: String = ""): Boolean {
    val adb = adbPath ?: return false
    val serialArg = if (deviceSerial.isNotEmpty()) listOf("-s", deviceSerial) else emptyList()
    val cmd = listOf(adb) + serialArg +
      listOf("shell", "input", "swipe", x1.toString(), y1.toString(), x2.toString(), y2.toString(), durationMs.toString())
    return runCommand(*cmd.toTypedArray()).success
  }

  /**
   * Types text via `adb shell input text`. Spaces are encoded as %s (the encoding `input` expects); [runCommand]
   * quotes the rest for the device's shell.
   */
  fun sendText(text: String, deviceSerial: String = ""): Boolean {
    val adb = adbPath ?: return false
    val serialArg = if (deviceSerial.isNotEmpty()) listOf("-s", deviceSerial) else emptyList()
    val encoded = text.replace(" ", "%s")
    val cmd = listOf(adb) + serialArg + listOf("shell", "input", "text", encoded)
    return runCommand(*cmd.toTypedArray()).success
  }

  companion object {

    fun listDevicesDetailed(project: Project): List<DeviceInfo> {
      return DeviceBridge(project) {}.listDevicesDetailed()
    }

    /** See the instance [DeviceBridge.listBootedSimulators]. */
    fun listBootedSimulators(project: Project): List<DeviceInfo> {
      return DeviceBridge(project) {}.listBootedSimulators()
    }

    /** See the instance [DeviceBridge.listBootedSimulatorsOrNull]. */
    fun listBootedSimulatorsOrNull(project: Project): List<DeviceInfo>? =
      DeviceBridge(project) {}.listBootedSimulatorsOrNull()

    /** See the instance [DeviceBridge.isPortAdbForwarded]. */
    fun isPortAdbForwarded(project: Project, port: Int): Boolean =
      DeviceBridge(project) {}.isPortAdbForwarded(port)
  }
}

/**
 * Parses `xcrun simctl list devices booted` (plain-text) output into booted-simulator [DeviceInfo]s (serial
 * `iossim:<UDID>`, model = simulator name). Pure, so it is unit-testable from a captured sample. Each booted device
 * line looks like:
 *
 * ```
 *     iPhone 16 Pro (5B26CAF3-1E3A-4E2A-8F9A-0A1B2C3D4E5F) (Booted)
 * ```
 *
 * OS-version headers (`-- iOS 18.2 --`), the `== Devices ==` banner, unavailable devices and any non-`Booted` state
 * are ignored. Tolerates leading whitespace and a trailing data-class or `(Shutdown)` suffix. Returns an empty list
 * when nothing is booted.
 */
internal fun parseBootedSimulators(simctlOutput: String): List<DeviceInfo> {
  // <name> (<8-4-4-4-12 UDID>) (Booted)
  val regex = Regex(
    """^\s*(.+?)\s+\(([0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12})\)\s+\(Booted\)""",
  )
  return simctlOutput.lineSequence().mapNotNull { line ->
    val m = regex.find(line) ?: return@mapNotNull null
    val name = m.groupValues[1].trim()
    val udid = m.groupValues[2]
    DeviceInfo(serial = "$IOS_SERIAL_PREFIX$udid", model = name)
  }.toList()
}
