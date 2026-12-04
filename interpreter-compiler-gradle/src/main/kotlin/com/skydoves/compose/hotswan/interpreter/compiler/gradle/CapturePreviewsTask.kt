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
import org.gradle.api.GradleException
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/** The outcome of [chooseCaptureDevice]: a named device, or a refusal that says why. */
internal sealed class CaptureDeviceChoice {
  internal data class Chosen(val serial: String) : CaptureDeviceChoice()
  internal data class Refused(val reason: String) : CaptureDeviceChoice()
}

/**
 * Chooses the device this task drives. It must be named, never guessed.
 *
 * The task force-launches `HotSwanPreviewActivity`, turns System UI Demo Mode on and screenshots the device it drives,
 * so picking the wrong one of several attached devices would capture the wrong screen (or refuse an app that is running
 * on the other device). The device is named through `ANDROID_SERIAL`, the variable `adb` itself honours, that
 * `HotReloadTask` reads and that the IDE exports onto its Gradle invocation
 * (`HotReloadService.gradleAndroidSerialOrNull`); an environment variable carries a device identity into a Gradle build
 * without splitting the configuration-cache entry.
 *
 * Pure, so every branch is unit-tested without `adb`. The two rules that matter:
 *  - one attached device and no `ANDROID_SERIAL` simply uses that device;
 *  - ambiguity refuses by name, as `HotReloadService.gradleAndroidSerialOrNull` does.
 */
internal fun chooseCaptureDevice(attached: List<String>, androidSerial: String?): CaptureDeviceChoice {
  val requested = androidSerial?.trim().orEmpty()
  if (attached.isEmpty()) {
    return CaptureDeviceChoice.Refused(
      "No connected devices found." +
        if (requested.isEmpty()) "" else " (ANDROID_SERIAL=$requested is set, but `adb devices` lists nothing.)",
    )
  }
  if (requested.isNotEmpty()) {
    return if (requested in attached) {
      CaptureDeviceChoice.Chosen(requested)
    } else {
      CaptureDeviceChoice.Refused(
        "ANDROID_SERIAL=$requested is not attached — `adb devices` lists ${attached.joinToString(", ")}. " +
          "Nothing was captured: driving a different device than the one you named would have flipped " +
          "System UI Demo Mode on it and screenshotted the wrong app.",
      )
    }
  }
  if (attached.size > 1) {
    return CaptureDeviceChoice.Refused(
      "More than one device is attached (${attached.joinToString(", ")}) and none was named, so this " +
        "task refuses to guess: it force-launches a preview Activity, turns System UI Demo Mode ON " +
        "and screenshots whichever device it drives. Set `ANDROID_SERIAL=<serial>` (see `adb devices`) " +
        "and re-run, or detach the others.",
    )
  }
  return CaptureDeviceChoice.Chosen(attached.single())
}

@DisableCachingByDefault(because = "Drives a connected device over adb; the screenshots depend on device state Gradle does not track")
public abstract class CapturePreviewsTask : DefaultTask() {

  @get:Input
  public var applicationId: String = ""

  @get:Input
  public abstract val outputDir: Property<String>

  @get:Input
  public abstract val renderDelayMs: Property<Long>

  /**
   * Optional capture filter: when non-empty, only previews whose tags include any requested label are captured. Set by
   * `-Photswan.preview.tags=a,b` (see `registerCapturePreviewsTask`).
   *
   * Empty (the default) captures everything. An untagged preview is therefore captured in an unfiltered run and skipped
   * in a filtered one, as the annotation's KDoc documents.
   */
  @get:Input
  @get:Optional
  public abstract val tags: ListProperty<String>

  @get:Input
  public abstract val sdkMode: Property<Boolean>

  @get:Input
  public abstract val demoMode: Property<Boolean>

  @get:Input
  public abstract val projectRootDir: Property<String>

  init {
    group = "hotswan"
    description = "Capture screenshots of all @Preview composables and generate an HTML catalog"
  }

  @TaskAction
  public fun execute() {
    val projectDir = File(projectRootDir.get())
    val outputDirPath = outputDir.getOrElse(".hotswan/preview-captures")
    val captureDir = File(projectDir, outputDirPath)
    captureDir.mkdirs()

    // Find ADB
    val adb = findAdb() ?: run {
      logger.error("ADB not found. Set ANDROID_HOME or add adb to PATH.")
      return
    }

    // Resolve application ID
    val appId = applicationId.ifEmpty { detectApplicationId() }
    if (appId.isEmpty()) {
      logger.error("Application ID not set. Configure it in interpreter { preview { … } } or pass -PappId=...")
      return
    }

    // Check device connected. The device is named, never guessed; see [chooseCaptureDevice].
    val serial = when (val choice = chooseCaptureDevice(listDevices(adb), System.getenv("ANDROID_SERIAL"))) {
      is CaptureDeviceChoice.Refused -> {
        logger.error(choice.reason)
        return
      }
      is CaptureDeviceChoice.Chosen -> choice.serial
    }
    logger.lifecycle("Using device: $serial")

    // Resolve actual package name (handles flavor suffixes like .demo.debug)
    val resolvedAppId = resolvePackageName(adb, serial, appId)
    logger.lifecycle("Resolved package: $resolvedAppId")

    // Check app is running
    if (!isAppRunning(adb, serial, resolvedAppId)) {
      logger.error("App '$resolvedAppId' is not running on device. Please run the app first.")
      return
    }

    // Scan for @Preview functions
    val allPreviews = scanPreviews(projectDir)
    if (allPreviews.isEmpty()) {
      logger.lifecycle("No @Preview functions found in project.")
      return
    }
    // The filter is reported even when it matches nothing, so a run narrowed to zero by a misspelled tag does not read
    // like a project with no previews.
    val requestedTags = tags.getOrElse(emptyList()).filter { it.isNotBlank() }
    val previews = allPreviews.filter { matchesPreviewTags(it.tags, requestedTags) }
    if (requestedTags.isEmpty()) {
      logger.lifecycle("Found ${allPreviews.size} @Preview function(s)")
    } else if (previews.isEmpty()) {
      logger.lifecycle(
        "No previews match tags $requestedTags (scanned ${allPreviews.size}). " +
          "Tags come from @PreviewScreenshot(tags = [...]), directly or inherited from a multipreview.",
      )
      return
    } else {
      logger.lifecycle(
        "Found ${previews.size} preview(s) matching tags $requestedTags (of ${allPreviews.size})",
      )
    }

    // Enable System UI Demo Mode for consistent status bar across captures.
    // Fixes clock, battery, signal to static values so screenshots are deterministic.
    if (demoMode.getOrElse(true)) {
      enableDemoMode(adb, serial)
    }

    // Capture each preview
    val captured = mutableListOf<CapturedPreview>()
    val launchFailures = mutableListOf<String>()
    for ((index, preview) in previews.withIndex()) {
      logger.lifecycle("[${index + 1}/${previews.size}] Capturing: ${preview.displayName}")
      try {
        // Launch preview Activity
        val launchCmd = listOf(
          adb, "-s", serial, "shell", "am", "start",
          "-S",
          "-n", "$resolvedAppId/com.skydoves.compose.hotswan.preview.HotSwanPreviewActivity",
          "--es", "composable", preview.fqName,
        )
        val launch = exec(launchCmd)
        val launchError = previewLaunchFailure(launch.exitCode, launch.output)
        if (launchError != null) {
          // Recorded rather than thrown so one bad preview does not abandon the rest of the run; the task still fails
          // below, because a catalog of screens that were never launched is worse than a red build.
          launchFailures += "${preview.displayName}: $launchError"
          logger.error("  Launch FAILED — not captured: $launchError")
          continue
        }
        val delay = if (preview.renderDelay > 0) preview.renderDelay else renderDelayMs.getOrElse(2500L)
        Thread.sleep(delay)

        // Capture screenshot
        val imageFile = File(captureDir, "${preview.displayName}.png")
        val screencapCmd = listOf(adb, "-s", serial, "exec-out", "screencap", "-p")
        val process = ProcessBuilder(screencapCmd).start()
        val rawBytes = process.inputStream.readBytes()
        process.waitFor()
        // Strip adb warnings before PNG signature (multi-display emulators)
        val bytes = stripToImageSignature(rawBytes)
        if (bytes != null && bytes.size > 100) {
          imageFile.writeBytes(bytes)
          // Extract module from source path (e.g., "feature/home/src/..." → "feature:home")
          val module = preview.sourceFile.substringBefore("/src/").replace("/", ":")
          captured.add(
            CapturedPreview(
              preview.displayName,
              preview.fqName,
              preview.sourceFile,
              imageFile.name,
              module = module,
              fileSizeKb = bytes.size / 1024,
              kdoc = preview.kdoc,
              parameters = preview.parameters,
              innerComposableName = preview.innerComposableName,
            ),
          )
          logger.lifecycle("  Saved: ${imageFile.name} (${bytes.size / 1024}KB)")
        } else {
          logger.warn("  Screenshot too small, skipping")
        }
      } catch (e: Exception) {
        logger.warn("  Failed: ${e.message}")
      }
    }

    // Disable Demo Mode to restore normal status bar
    if (demoMode.getOrElse(true)) {
      disableDemoMode(adb, serial)
    }

    // Go back to the app after all captures. Ask the device for its launcher Activity: `resolve-activity --brief`
    // returns the `pkg/.Name` form `am start` wants, and `.MainActivity` is only the fallback for a device or shell
    // that does not answer.
    try {
      val launcher = resolveLauncherActivity(adb, serial, resolvedAppId) ?: "$resolvedAppId/.MainActivity"
      exec(listOf(adb, "-s", serial, "shell", "am", "start", "-n", launcher))
    } catch (_: Exception) {
    }

    // Get device model for HTML
    val deviceModel = try {
      val p = ProcessBuilder(adb, "-s", serial, "shell", "getprop", "ro.product.model").start()
      p.inputStream.bufferedReader().readText().trim().also { p.waitFor() }
    } catch (_: Exception) { serial }

    // Generate HTML
    val htmlFile = File(captureDir, "index.html")
    val sdkModeEnabled = sdkMode.getOrElse(false)
    generateHtml(htmlFile, captured, appId, deviceModel, sdkModeEnabled)
    logger.lifecycle("")
    logger.lifecycle("Captured ${captured.size}/${previews.size} preview(s)")
    logger.lifecycle("HTML catalog: ${htmlFile.absolutePath}")
    logger.lifecycle("Images: ${captureDir.absolutePath}")
    // After the catalog is written, so the previews that did capture are still usable, and before returning, so a run
    // that launched nothing cannot leave a green build behind.
    if (launchFailures.isNotEmpty()) {
      throw GradleException(
        buildString {
          append("captureAllPreviews: ")
          append(launchFailures.size)
          append(" of ")
          append(previews.size)
          append(" preview(s) could not be launched, so they were NOT captured:\n")
          for (failure in launchFailures) append("  - ").append(failure).append('\n')
        }.trimEnd(),
      )
    }
  }

  /**
   * The `pkg/.Activity` the launcher icon starts, or null when the device will not say.
   *
   * `cmd package resolve-activity --brief` prints the component on its last line; anything else
   * (an older shell, a package with no launcher, a stopped user) is a null rather than a guess.
   */
  private fun resolveLauncherActivity(adb: String, serial: String, appId: String): String? {
    val result = exec(
      listOf(
        adb, "-s", serial, "shell", "cmd", "package", "resolve-activity",
        "--brief", "-c", "android.intent.category.LAUNCHER", appId,
      ),
    )
    if (result.exitCode != 0) return null
    val component = result.output.trim().lines().lastOrNull { it.isNotBlank() }?.trim()
    return component?.takeIf { it.startsWith("$appId/") }
  }

  private fun detectApplicationId(): String {
    // applicationId is set at configuration time via the plugin; this is a fallback
    return ""
  }

  private data class ParamInfo(
    val name: String,
    val type: String,
    val defaultValue: String = "",
    val kdocDescription: String = "",
  )

  private data class PreviewInfo(
    val fqName: String,
    val displayName: String,
    val sourceFile: String,
    val kdoc: String = "",
    val parameters: List<ParamInfo> = emptyList(),
    val annotations: List<String> = emptyList(),
    val innerComposableName: String = "",
    val renderDelay: Long = 0,
    /**
     * `@PreviewScreenshot(tags = [...])`: the union of the labels declared directly on the function and those inherited
     * from every multipreview annotation it bears, as `PreviewScreenshot`'s KDoc states.
     */
    val tags: List<String> = emptyList(),
  )

  private data class CapturedPreview(
    val displayName: String,
    val fqName: String,
    val sourceFile: String,
    val imageFileName: String,
    val module: String = "",
    val fileSizeKb: Int = 0,
    val kdoc: String = "",
    val parameters: List<ParamInfo> = emptyList(),
    val innerComposableName: String = "",
  )

  /**
   * Index of all composable function definitions in the project.
   * Maps function name → list of (file, KDoc, parameters).
   */
  private data class ComposableDef(
    val file: File,
    val name: String,
    val kdoc: String,
    val parameters: List<ParamInfo>,
  )

  private fun buildComposableIndex(projectDir: File): Map<String, List<ComposableDef>> {
    val index = mutableMapOf<String, MutableList<ComposableDef>>()
    val composableFunRegex = Regex("""@Composable\s+(?:@\w+[^\n]*\n\s*)*(?:(?:public|private|internal)\s+)?fun\s+(?:\w+\.)?\s*(\w+)""")

    projectDir.walkTopDown()
      .filter { it.extension == "kt" && !it.path.contains("/build/") && it.path.contains("/src/") }
      .forEach { file ->
        try {
          val content = file.readText()
          if (!content.contains("@Composable")) return@forEach
          composableFunRegex.findAll(content).forEach { match ->
            val funcName = match.groupValues[1]
            // Skip preview functions themselves
            val beforeFunc = content.substring(0, match.range.first)
            if (beforeFunc.trimEnd().endsWith("@Preview")) return@forEach

            // Extract KDoc before this function
            val kdocRegex = Regex("""/\*\*[\s\S]*?\*/""")
            val kdocMatch = kdocRegex.findAll(beforeFunc).lastOrNull()
            val kdoc = if (kdocMatch != null && match.range.first - kdocMatch.range.last < 80) {
              kdocMatch.value
                .removePrefix("/**").removeSuffix("*/")
                .lines().joinToString("\n") { it.trim().removePrefix("*").trim() }
                .trim()
            } else {
              ""
            }

            // Extract parameters
            val sigStart = content.indexOf("(", match.range.last)
            val params = if (sigStart >= 0) {
              val sigEnd = findMatchingParen(content, sigStart)
              parseParameters(content.substring(sigStart + 1, sigEnd), kdoc)
            } else {
              emptyList()
            }

            index.getOrPut(funcName) { mutableListOf() }.add(ComposableDef(file, funcName, kdoc, params))
          }
        } catch (_: Exception) {}
      }
    return index
  }

  private fun scanPreviews(projectDir: File): List<PreviewInfo> {
    val previews = mutableListOf<PreviewInfo>()
    val multipreviewTags = indexMultipreviewTags(projectDir)
    // The head is `@Preview` or any known multipreview, so a function that bears only `@SmokePreview` is discovered,
    // and the name is followed by `\b` so `@PreviewScreenshot` alone is not read as `@Preview`.
    val regex = previewFunctionRegex(multipreviewTags.keys)

    // Build composable index for SDK mode inner-composable tracking
    val composableIndex = buildComposableIndex(projectDir)

    projectDir.walkTopDown()
      .filter { it.extension == "kt" && !it.path.contains("/build/") && it.path.contains("/src/") }
      .forEach { file ->
        try {
          val content = file.readText()
          // Cheap pre-filter, including the multipreview names.
          if (content.contains("@Preview") || multipreviewTags.keys.any { content.contains("@$it") }) {
            val packageName = Regex("""^package\s+([\w.]+)""", RegexOption.MULTILINE)
              .find(content)?.groupValues?.get(1) ?: ""
            val fileClassName = file.nameWithoutExtension + "Kt"

            regex.findAll(content).forEach { match ->
              val funcName = match.groupValues[1]
              val fqName = if (packageName.isNotEmpty()) {
                "$packageName.$fileClassName.$funcName"
              } else {
                "$fileClassName.$funcName"
              }
              val relPath = file.relativeTo(projectDir).path

              // Parse @PreviewScreenshot(renderDelay = N) if present. The annotation run before the match is included:
              // the regex starts at the preview annotation, so a `@PreviewScreenshot` written above it would be missed.
              val annotationBlock = annotationRunBefore(content, match.range.first) + "\n" + match.value
              val renderDelayRegex = Regex("""@PreviewScreenshot\s*\(\s*renderDelay\s*=\s*(\d+)""")
              val perPreviewDelay = renderDelayRegex.find(annotationBlock)?.groupValues?.get(1)?.toLongOrNull() ?: 0L

              // Find preview function body and extract inner composable call
              val bodyStart = content.indexOf("{", match.range.last)
              val bodyEnd = if (bodyStart >= 0) findMatchingBrace(content, bodyStart) else -1
              val body = if (bodyStart >= 0 && bodyEnd > bodyStart) content.substring(bodyStart + 1, bodyEnd) else ""

              // Find the main composable call inside the preview body: the first PascalCase call that is not a theme
              // wrapper (a call whose name ends in `Theme`) or another preview.
              val callRegex = Regex("""\b([A-Z]\w+)\s*\(""")
              var innerName = ""
              var innerKdoc = ""
              var innerParams = emptyList<ParamInfo>()
              callRegex.findAll(body).forEach findInner@{ callMatch ->
                val calledName = callMatch.groupValues[1]
                if (calledName.endsWith("Theme") || calledName.startsWith("Preview")) return@findInner
                if (innerName.isNotEmpty()) return@findInner // take first non-wrapper composable
                val defs = composableIndex[calledName]
                if (defs != null && defs.isNotEmpty()) {
                  // Prefer definition from same file, fallback to first
                  val def = defs.find { it.file == file } ?: defs.first()
                  innerName = calledName
                  innerKdoc = def.kdoc
                  innerParams = def.parameters
                }
              }

              // If inner composable found with docs, use those; otherwise fall back to preview's own
              val previewStart = match.range.first
              val beforePreview = content.substring(0, previewStart)
              val kdocRegex = Regex("""/\*\*[\s\S]*?\*/""")
              val kdocMatch = kdocRegex.findAll(beforePreview).lastOrNull()
              val ownKdoc = if (kdocMatch != null && previewStart - kdocMatch.range.last < 50) {
                kdocMatch.value
                  .removePrefix("/**").removeSuffix("*/")
                  .lines().joinToString("\n") { it.trim().removePrefix("*").trim() }
                  .trim()
              } else {
                ""
              }

              val finalKdoc = innerKdoc.ifEmpty { ownKdoc }
              val finalParams = innerParams.ifEmpty {
                val sigStart = content.indexOf("(", match.range.last)
                if (sigStart >= 0) {
                  val sigEnd = findMatchingParen(content, sigStart)
                  parseParameters(content.substring(sigStart + 1, sigEnd), finalKdoc)
                } else {
                  emptyList()
                }
              }

              // The captured tags are the union of direct and inherited labels, as `PreviewScreenshot`'s KDoc states.
              val directTags = parsePreviewScreenshotTags(annotationBlock)
              val inheritedTags = multipreviewTags
                .filterKeys { name -> Regex("""@$name\b""").containsMatchIn(annotationBlock) }
                .values.flatten()
              val previewTags = (directTags + inheritedTags).distinct()

              previews.add(
                PreviewInfo(
                  fqName,
                  funcName,
                  relPath,
                  finalKdoc,
                  finalParams,
                  innerComposableName = innerName,
                  renderDelay = perPreviewDelay,
                  tags = previewTags,
                ),
              )
            }
          }
        } catch (_: Exception) {
        }
      }

    return previews
  }

  private fun parseParameters(sig: String, kdoc: String): List<ParamInfo> {
    if (sig.isBlank()) return emptyList()
    val params = mutableListOf<ParamInfo>()
    var depth = 0
    var start = 0
    for ((i, c) in sig.withIndex()) {
      when (c) {
        '(', '<', '{' -> depth++
        ')', '>', '}' -> depth--
        ',' -> if (depth == 0) {
          parseOneParam(sig.substring(start, i).trim(), kdoc)?.let { params.add(it) }
          start = i + 1
        }
      }
    }
    parseOneParam(sig.substring(start).trim(), kdoc)?.let { params.add(it) }
    return params
  }

  private fun parseOneParam(param: String, kdoc: String): ParamInfo? {
    if (param.isBlank()) return null
    val parts = param.split(":", limit = 2)
    if (parts.size < 2) return null
    val name = parts[0].trim()
    val typeAndDefault = parts[1].trim()
    val eqIndex = findTopLevelEquals(typeAndDefault)
    val type = if (eqIndex >= 0) typeAndDefault.substring(0, eqIndex).trim() else typeAndDefault
    val default = if (eqIndex >= 0) typeAndDefault.substring(eqIndex + 1).trim() else ""
    val paramDoc = Regex("""@param\s+${Regex.escape(name)}\s+(.+?)(?=@param|@return|${'$'})""", RegexOption.DOT_MATCHES_ALL)
      .find(kdoc)?.groupValues?.get(1)?.trim() ?: ""
    return ParamInfo(name, type, default, paramDoc)
  }

  private fun findTopLevelEquals(s: String): Int {
    var depth = 0
    for ((i, c) in s.withIndex()) {
      when (c) { '(', '<', '{' -> depth++
        ')', '>', '}' -> depth-- }
      if (c == '=' && depth == 0) return i
    }
    return -1
  }

  private fun findMatchingParen(content: String, openIndex: Int): Int {
    var depth = 1
    for (i in (openIndex + 1) until content.length) {
      when (content[i]) { '(' -> depth++
        ')' -> {
          depth--
          if (depth == 0) return i
        } }
    }
    return content.length
  }

  private fun findMatchingBrace(content: String, openIndex: Int): Int {
    var depth = 1
    for (i in (openIndex + 1) until content.length) {
      when (content[i]) { '{' -> depth++
        '}' -> {
          depth--
          if (depth == 0) return i
        } }
    }
    return content.length
  }

  private fun generateHtml(htmlFile: File, captures: List<CapturedPreview>, appId: String, deviceModel: String, sdkModeEnabled: Boolean = false) {
    val timestamp = java.time.LocalDateTime.now().toString().substringBefore('.')

    // Group by module
    val grouped = captures.groupBy { it.module.ifEmpty { "app" } }.toSortedMap()

    // Build sections
    val sections = grouped.entries.joinToString("\n") { (module, items) ->
      val cards = items.joinToString("\n") { c ->
        val docsSection = if (sdkModeEnabled && (c.kdoc.isNotEmpty() || c.parameters.isNotEmpty() || c.innerComposableName.isNotEmpty())) {
          val composableLabel = if (c.innerComposableName.isNotEmpty()) {
            "<div class=\"card-composable\"><span class=\"composable-chip\">${escapeHtml(c.innerComposableName)}</span></div>"
          } else {
            ""
          }

          val kdocHtml = if (c.kdoc.isNotEmpty()) {
            val desc = c.kdoc.lines().filter { !it.startsWith("@") }.joinToString(" ").trim()
            if (desc.isNotEmpty()) "<p class=\"card-doc\">${escapeHtml(desc)}</p>" else ""
          } else {
            ""
          }

          val paramsHtml = if (c.parameters.isNotEmpty()) {
            val rows = c.parameters.joinToString("") { p ->
              val defaultBadge = if (p.defaultValue.isNotEmpty()) "<code class=\"default\">${escapeHtml(p.defaultValue)}</code>" else ""
              val desc = if (p.kdocDescription.isNotEmpty()) "<span class=\"param-desc\">${escapeHtml(p.kdocDescription)}</span>" else ""
              "<tr><td class=\"param-name\">${escapeHtml(p.name)}</td><td class=\"param-type\"><code>${escapeHtml(p.type)}</code> $defaultBadge</td><td>$desc</td></tr>"
            }
            val collapsible = c.parameters.size > 5
            val wrapperClass = if (collapsible) "params-wrapper collapsed" else "params-wrapper"
            val toggle = if (collapsible) "<span class=\"params-toggle\" onclick=\"toggleParams(this)\">Show all ${c.parameters.size} parameters</span>" else ""
            "<div class=\"$wrapperClass\"><table class=\"params\"><thead><tr><th>Parameter</th><th>Type</th><th>Description</th></tr></thead><tbody>$rows</tbody></table>$toggle</div>"
          } else {
            ""
          }

          "$composableLabel$kdocHtml$paramsHtml"
        } else {
          ""
        }

        """
        <div class="card" data-name="${c.displayName.lowercase()}" data-module="${module.lowercase()}">
          <div class="image-container" onclick="openModal('${c.imageFileName}', '${c.displayName}')">
            <img src="${c.imageFileName}" alt="${c.displayName}" loading="lazy" />
          </div>
          <div class="card-info">
            <div class="card-name">${c.displayName}</div>
            <div class="card-meta">
              <span class="card-source">${c.sourceFile.substringAfterLast("/")}</span>
              <span class="card-size">${c.fileSizeKb}KB</span>
            </div>
            $docsSection
          </div>
        </div>
        """.trimIndent()
      }
      """
      <div class="section" data-module="${module.lowercase()}">
        <h2 class="section-title">:$module <span class="section-count">${items.size}</span></h2>
        <div class="grid">$cards</div>
      </div>
      """.trimIndent()
    }

    val sdkCss = if (sdkModeEnabled) {
      """
    .card-doc { color: var(--text2); font-size: 13px; line-height: 1.5; padding: 8px 14px 0; }
    .card-composable { padding: 8px 14px 0; }
    .composable-chip { display: inline-block; background: var(--accent); color: white; font-size: 11px; font-weight: 600; padding: 2px 10px; border-radius: 10px; font-family: 'SF Mono', Monaco, monospace; }
    .params-wrapper.collapsed tbody tr:nth-child(n+6) { display: none; }
    .params-toggle { display: block; text-align: center; padding: 6px; font-size: 12px; color: var(--accent); cursor: pointer; font-weight: 500; }
    .params-toggle:hover { text-decoration: underline; }
    .params { width: 100%; border-collapse: collapse; font-size: 12px; margin: 8px 0; }
    .params th { text-align: left; padding: 6px 14px; color: var(--text2); font-weight: 500; border-bottom: 1px solid var(--border); }
    .params td { padding: 5px 14px; border-bottom: 1px solid var(--border); }
    .param-name { font-weight: 600; font-family: 'SF Mono', Monaco, monospace; }
    .param-type code { background: var(--img-bg); padding: 1px 6px; border-radius: 4px; font-size: 11px; }
    .param-desc { color: var(--text2); }
    .default { background: #fff3cd; color: #856404; margin-left: 4px; padding: 1px 4px; border-radius: 3px; font-size: 10px; }
    .dark .default { background: #4a3f1f; color: #ffd93d; }
    """
    } else {
      ""
    }

    val titleSuffix = if (sdkModeEnabled) " — SDK Documentation" else ""
    val moduleCount = grouped.size

    val hotswanSvgRaw = """<svg xmlns="http://www.w3.org/2000/svg" width="40" height="40" fill="none" viewBox="0 0 250 250"><path d="m176 82.9c-8.79-12.83-4.1-29.61 7.75-34.54 4.3 6.62 9.43 10.8 26.15 15.36l27.18 18.53c2.79 1.54 4.97 1.67 4.53-0.26-0.43-1.92-11.63-17.58-15.58-28.65l1.85-8.63c-4.61-16.4-17.05-29.35-38.86-29.71h-1.22c-25.35 0-41.93 21.72-41.93 44.97 0 11.84 3.88 22.91 8.28 32.74l32.8 72.05-54.68-51.83-119.3-50.62 24.94 52.66-26.86-8.08 37.38 47.32h-40.08l54.43 79.08h127.1c23.32 0 46.8-21.17 46.8-48.52 0-11.16-4.23-23.94-9.98-32.62l-50.67-69.25z" fill="url(#p0)"/><path d="m226.1 53.34 1.85-8.63c-0.34-1.18-0.73-2.34-1.17-3.48l-6.54 2.98-17.14-9.08 6.12 12.68v15.91l5.9-10.38h10.98z" fill="#73264A"/><path d="m237.1 82.25c2.79 1.54 4.97 1.67 4.53-0.26-0.43-1.92-11.63-17.58-15.58-28.65h-10.98l24 29.65-1.97-0.74z" fill="url(#p1)"/><path d="m179.6 29.73c-1.39 2.5-5.93 9.25-9.61 14.75-3.26 10.39-2.95 22.76 4.41 36.51l57.27 124.6 0.49-0.89c2.94-5.98 4.52-12.71 4.52-19.95 0-11.16-4.24-23.94-9.99-32.62l-50.67-69.25c-6.92-9.89-5.05-26.58 7.75-34.54-4.53-6.34-4.17-13.13-4.17-18.63z" fill="url(#p2)"/><path d="m147.9 75.06c2.4-10.1 6.37-19.34 18.92-28.91l12.81-16.42c-1.59 2.76-5.56 8.68-9.61 14.75-3.12 10.03-2.7 22.76 4.41 36.51l57.27 124.6-44.7-40.85-32.8-72.05c-3.27-7.27-5.1-12.25-6.3-17.65z" fill="url(#p3)"/><path d="m8.35 154.2 54.43 79.08 48.5-38.03h-8.94c-12.71 0-24.22-5.49-31.63-14.2l-22.28-26.85h-40.08z" fill="url(#p4)"/><path d="m8.35 154.2 69.27 34.05-6.91-7.2-11.59-12.74-10.69-14.11h-40.08z" fill="url(#p5)"/><path d="m11.05 106.9 48.07 61.43 38.95-28.88-10.06-9.51-50.1-14.96-26.86-8.08z" fill="url(#p6)"/><path d="m12.97 62.31 75.04 67.62-50.1-14.96-24.94-52.66z" fill="url(#p7)"/><path d="m13.14 62.31 119.2 50.62-0.67 58.35-2.63-2.26-115.9-106.7z" fill="url(#p8)"/><path d="m59.12 168.3 38.95-28.88 59.72 55.82h-55.45c-12.71 0-24.22-5.49-31.63-14.2l-11.59-12.74z" fill="url(#p9)"/><path d="m132.3 112.9 34.6 82.33h-9.12l-26.15-23.98 0.67-58.35z" fill="url(#p10)"/><path d="m187 164.8-43.45 68.53h46.35c18.02 0 34.6-12.32 41.8-27.68l-44.7-40.85z" fill="url(#p11)"/><path d="m62.78 233.3 48.5-38.03h55.63l-23.37 38.03h-80.76z" fill="url(#p12)"/><defs><linearGradient id="p0" x1="125" x2="125" y1="15" y2="233.3" gradientUnits="userSpaceOnUse"><stop stop-color="#F6904A"/><stop stop-color="#F79A53" offset="1"/></linearGradient><linearGradient id="p1" x1="228.5" x2="228.5" y1="53.34" y2="83.43" gradientUnits="userSpaceOnUse"><stop stop-color="#F16131"/><stop stop-color="#F0592B" offset="1"/></linearGradient><linearGradient id="p2" x1="199.5" x2="199.5" y1="29.73" y2="205.6" gradientUnits="userSpaceOnUse"><stop stop-color="#F7929C"/><stop stop-color="#F0729A" offset="1"/></linearGradient><linearGradient id="p3" x1="189.8" x2="189.8" y1="29.73" y2="205.6" gradientUnits="userSpaceOnUse"><stop stop-color="#EC5A8F"/><stop stop-color="#F0729A" offset="1"/></linearGradient><linearGradient id="p4" x1="59.81" x2="59.81" y1="154.2" y2="233.3" gradientUnits="userSpaceOnUse"><stop stop-color="#F15D2A"/><stop stop-color="#F0562B" offset="1"/></linearGradient><linearGradient id="p5" x1="42.99" x2="42.99" y1="154.2" y2="188.3" gradientUnits="userSpaceOnUse"><stop stop-color="#F79A51"/><stop stop-color="#F79752" offset="1"/></linearGradient><linearGradient id="p6" x1="54.56" x2="54.56" y1="106.9" y2="168.3" gradientUnits="userSpaceOnUse"><stop stop-color="#F0729A"/><stop stop-color="#F37C98" offset="1"/></linearGradient><linearGradient id="p7" x1="50.49" x2="50.49" y1="62.31" y2="129.9" gradientUnits="userSpaceOnUse"><stop stop-color="#F0542B"/><stop stop-color="#E84828" offset="1"/></linearGradient><linearGradient id="p8" x1="72.72" x2="72.72" y1="62.31" y2="169" gradientUnits="userSpaceOnUse"><stop stop-color="#F68B48"/><stop stop-color="#F79251" offset="1"/></linearGradient><linearGradient id="p9" x1="108.5" x2="108.5" y1="139.4" y2="195.3" gradientUnits="userSpaceOnUse"><stop stop-color="#E83E74"/><stop stop-color="#E83E76" offset="1"/></linearGradient><linearGradient id="p10" x1="144.8" x2="144.8" y1="112.9" y2="195.3" gradientUnits="userSpaceOnUse"><stop stop-color="#F16034"/><stop stop-color="#F0582C" offset="1"/></linearGradient><linearGradient id="p11" x1="187.6" x2="187.6" y1="164.8" y2="233.3" gradientUnits="userSpaceOnUse"><stop stop-color="#E83572"/><stop stop-color="#E83E76" offset="1"/></linearGradient><linearGradient id="p12" x1="114.8" x2="114.8" y1="195.3" y2="233.3" gradientUnits="userSpaceOnUse"><stop stop-color="#F2748F"/><stop stop-color="#F37691" offset="1"/></linearGradient></defs></svg>"""
    val faviconBase64 = java.util.Base64.getEncoder().encodeToString(hotswanSvgRaw.toByteArray())

    val hotswanSvg = """<svg width="44" height="44" viewBox="0 0 250 250" xmlns="http://www.w3.org/2000/svg" fill="none"><path d="m176 82.9c-8.79-12.83-4.1-29.61 7.75-34.54 4.3 6.62 9.43 10.8 26.15 15.36l27.18 18.53c2.79 1.54 4.97 1.67 4.53-0.26-0.43-1.92-11.63-17.58-15.58-28.65l1.85-8.63c-4.61-16.4-17.05-29.35-38.86-29.71h-1.22c-25.35 0-41.93 21.72-41.93 44.97 0 11.84 3.88 22.91 8.28 32.74l32.8 72.05-54.68-51.83-119.3-50.62 24.94 52.66-26.86-8.08 37.38 47.32h-40.08l54.43 79.08h127.1c23.32 0 46.8-21.17 46.8-48.52 0-11.16-4.23-23.94-9.98-32.62l-50.67-69.25z" fill="url(#hs0)"/><path d="m226.1 53.34 1.85-8.63c-0.34-1.18-0.73-2.34-1.17-3.48l-6.54 2.98-17.14-9.08 6.12 12.68v15.91l5.9-10.38h10.98z" fill="#73264A"/><path d="m237.1 82.25c2.79 1.54 4.97 1.67 4.53-0.26-0.43-1.92-11.63-17.58-15.58-28.65h-10.98l24 29.65-1.97-0.74z" fill="url(#hs1)"/><path d="m179.6 29.73c-1.39 2.5-5.93 9.25-9.61 14.75-3.26 10.39-2.95 22.76 4.41 36.51l57.27 124.6 0.49-0.89c2.94-5.98 4.52-12.71 4.52-19.95 0-11.16-4.24-23.94-9.99-32.62l-50.67-69.25c-6.92-9.89-5.05-26.58 7.75-34.54-4.53-6.34-4.17-13.13-4.17-18.63z" fill="url(#hs2)"/><path d="m147.9 75.06c2.4-10.1 6.37-19.34 18.92-28.91l12.81-16.42c-1.59 2.76-5.56 8.68-9.61 14.75-3.12 10.03-2.7 22.76 4.41 36.51l57.27 124.6-44.7-40.85-32.8-72.05c-3.27-7.27-5.1-12.25-6.3-17.65z" fill="url(#hs3)"/><path d="m8.35 154.2 54.43 79.08 48.5-38.03h-8.94c-12.71 0-24.22-5.49-31.63-14.2l-22.28-26.85h-40.08z" fill="url(#hs4)"/><path d="m8.35 154.2 69.27 34.05-6.91-7.2-11.59-12.74-10.69-14.11h-40.08z" fill="url(#hs5)"/><path d="m11.05 106.9 48.07 61.43 38.95-28.88-10.06-9.51-50.1-14.96-26.86-8.08z" fill="url(#hs6)"/><path d="m12.97 62.31 75.04 67.62-50.1-14.96-24.94-52.66z" fill="url(#hs7)"/><path d="m13.14 62.31 119.2 50.62-0.67 58.35-2.63-2.26-115.9-106.7z" fill="url(#hs8)"/><path d="m59.12 168.3 38.95-28.88 59.72 55.82h-55.45c-12.71 0-24.22-5.49-31.63-14.2l-11.59-12.74z" fill="url(#hs9)"/><path d="m132.3 112.9 34.6 82.33h-9.12l-26.15-23.98 0.67-58.35z" fill="url(#hs10)"/><path d="m187 164.8-43.45 68.53h46.35c18.02 0 34.6-12.32 41.8-27.68l-44.7-40.85z" fill="url(#hs11)"/><path d="m62.78 233.3 48.5-38.03h55.63l-23.37 38.03h-80.76z" fill="url(#hs12)"/><defs><linearGradient id="hs0" x1="125" x2="125" y1="15" y2="233.3" gradientUnits="userSpaceOnUse"><stop stop-color="#F6904A"/><stop stop-color="#F79A53" offset="1"/></linearGradient><linearGradient id="hs1" x1="228.5" x2="228.5" y1="53.34" y2="83.43" gradientUnits="userSpaceOnUse"><stop stop-color="#F16131"/><stop stop-color="#F0592B" offset="1"/></linearGradient><linearGradient id="hs2" x1="199.5" x2="199.5" y1="29.73" y2="205.6" gradientUnits="userSpaceOnUse"><stop stop-color="#F7929C"/><stop stop-color="#F0729A" offset="1"/></linearGradient><linearGradient id="hs3" x1="189.8" x2="189.8" y1="29.73" y2="205.6" gradientUnits="userSpaceOnUse"><stop stop-color="#EC5A8F"/><stop stop-color="#F0729A" offset="1"/></linearGradient><linearGradient id="hs4" x1="59.81" x2="59.81" y1="154.2" y2="233.3" gradientUnits="userSpaceOnUse"><stop stop-color="#F15D2A"/><stop stop-color="#F0562B" offset="1"/></linearGradient><linearGradient id="hs5" x1="42.99" x2="42.99" y1="154.2" y2="188.3" gradientUnits="userSpaceOnUse"><stop stop-color="#F79A51"/><stop stop-color="#F79752" offset="1"/></linearGradient><linearGradient id="hs6" x1="54.56" x2="54.56" y1="106.9" y2="168.3" gradientUnits="userSpaceOnUse"><stop stop-color="#F0729A"/><stop stop-color="#F37C98" offset="1"/></linearGradient><linearGradient id="hs7" x1="50.49" x2="50.49" y1="62.31" y2="129.9" gradientUnits="userSpaceOnUse"><stop stop-color="#F0542B"/><stop stop-color="#E84828" offset="1"/></linearGradient><linearGradient id="hs8" x1="72.72" x2="72.72" y1="62.31" y2="169" gradientUnits="userSpaceOnUse"><stop stop-color="#F68B48"/><stop stop-color="#F79251" offset="1"/></linearGradient><linearGradient id="hs9" x1="108.5" x2="108.5" y1="139.4" y2="195.3" gradientUnits="userSpaceOnUse"><stop stop-color="#E83E74"/><stop stop-color="#E83E76" offset="1"/></linearGradient><linearGradient id="hs10" x1="144.8" x2="144.8" y1="112.9" y2="195.3" gradientUnits="userSpaceOnUse"><stop stop-color="#F16034"/><stop stop-color="#F0582C" offset="1"/></linearGradient><linearGradient id="hs11" x1="187.6" x2="187.6" y1="164.8" y2="233.3" gradientUnits="userSpaceOnUse"><stop stop-color="#E83572"/><stop stop-color="#E83E76" offset="1"/></linearGradient><linearGradient id="hs12" x1="114.8" x2="114.8" y1="195.3" y2="233.3" gradientUnits="userSpaceOnUse"><stop stop-color="#F2748F"/><stop stop-color="#F37691" offset="1"/></linearGradient></defs></svg>"""

    htmlFile.writeText(
      """
<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8">
  <meta name="viewport" content="width=device-width, initial-scale=1.0">
  <title>Compose HotSwan Preview Catalog$titleSuffix — $appId</title>
  <link rel="icon" type="image/svg+xml" href="data:image/svg+xml;base64,$faviconBase64"/>
  <style>
    :root { --bg: #ffffff; --card-bg: #f8f8f8; --text: #1a1a1a; --text2: #888; --border: #e0e0e0; --img-bg: #f0f4ff; --shadow: rgba(0,0,0,0.08); --shadow-hover: rgba(0,0,0,0.15); --accent: #4080ff; --accent-light: #e8f0ff; }
    .dark { --bg: #1e1e1e; --card-bg: #2a2a2a; --text: #e0e0e0; --text2: #888; --border: #444; --img-bg: #252a35; --shadow: rgba(0,0,0,0.3); --shadow-hover: rgba(0,0,0,0.5); --accent: #5090ff; --accent-light: #2a3a50; }
    * { margin: 0; padding: 0; box-sizing: border-box; }
    body { font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif; background: var(--bg); color: var(--text); line-height: 1.5; max-width: 1400px; margin: 0 auto; padding: 0 20px 40px; transition: background 0.3s, color 0.3s; }

    /* Hero header */
    .hero { position: relative; text-align: center; padding: 40px 0 28px; border-bottom: 1px solid var(--border); margin-bottom: 28px; }
    .hero-logo { display: flex; align-items: center; justify-content: center; gap: 12px; text-decoration: none; color: var(--text); margin-bottom: 8px; }
    .hero-logo:hover { opacity: 0.85; }
    .hero-logo svg { flex-shrink: 0; }
    .hero-title { font-size: 26px; font-weight: 800; letter-spacing: -0.5px; }
    .hero-title .accent { color: inherit; }
    .hero-meta { color: var(--text2); font-size: 13px; margin-top: 4px; }
    .hero-stats { display: flex; justify-content: center; gap: 24px; margin-top: 16px; }
    .stat { display: flex; flex-direction: column; align-items: center; }
    .stat-value { font-size: 24px; font-weight: 700; color: var(--accent); }
    .stat-label { font-size: 11px; color: var(--text2); text-transform: uppercase; letter-spacing: 0.5px; font-weight: 500; }
    .toggle-btn { position: absolute; top: 16px; right: 0; padding: 8px 14px; border: 1px solid var(--border); border-radius: 8px; font-size: 13px; background: var(--card-bg); color: var(--text); cursor: pointer; transition: all 0.2s; }
    .toggle-btn:hover { border-color: var(--accent); }

    /* Toolbar */
    .toolbar { display: flex; justify-content: flex-start; gap: 10px; align-items: center; margin-bottom: 24px; }
    .search { padding: 8px 14px; border: 1px solid var(--border); border-radius: 8px; font-size: 14px; background: var(--card-bg); color: var(--text); width: 260px; outline: none; transition: border 0.2s; }
    .search:focus { border-color: var(--accent); }
    .group-btn { padding: 7px 14px; border: 1px solid var(--border); border-radius: 8px; font-size: 13px; background: var(--card-bg); color: var(--text); cursor: pointer; transition: all 0.2s; white-space: nowrap; }
    .group-btn:hover { border-color: var(--accent); }
    .group-btn.active { background: var(--accent); color: white; border-color: var(--accent); }
    .flat-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(260px, 1fr)); gap: 16px; display: none; }
    body.flat-mode .section { display: none !important; }
    body.flat-mode .flat-grid { display: grid; }

    .section { margin-bottom: 36px; }
    .section-title { font-size: 18px; font-weight: 600; margin-bottom: 14px; color: var(--text); padding-bottom: 6px; border-bottom: 2px solid var(--accent); display: inline-block; }
    .section-count { font-size: 12px; font-weight: 500; color: var(--text2); margin-left: 6px; }
    .grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(260px, 1fr)); gap: 16px; }
    .card { background: var(--card-bg); border-radius: 12px; overflow: hidden; box-shadow: 0 1px 3px var(--shadow); transition: transform 0.2s, box-shadow 0.2s; }
    .card:hover { transform: translateY(-2px); box-shadow: 0 4px 12px var(--shadow-hover); }
    .card.hidden { display: none; }
    .image-container { background: var(--img-bg); display: flex; align-items: center; justify-content: center; min-height: 180px; border-bottom: 1px solid var(--border); cursor: pointer; position: relative; }
    .image-container::after { content: 'Click to expand'; position: absolute; bottom: 8px; right: 10px; font-size: 10px; color: var(--text2); opacity: 0; transition: opacity 0.2s; }
    .image-container:hover::after { opacity: 1; }
    .image-container img { max-width: 100%; max-height: 400px; object-fit: contain; }
    .card-info { padding: 12px 14px; }
    .card-name { font-weight: 600; font-size: 14px; margin-bottom: 4px; }
    .card-meta { display: flex; justify-content: space-between; align-items: center; }
    .card-source { color: var(--text2); font-size: 11px; font-family: 'SF Mono', Monaco, 'Cascadia Code', monospace; }
    .card-size { color: var(--text2); font-size: 10px; }
    .footer { margin-top: 40px; text-align: center; color: var(--text2); font-size: 12px; line-height: 1.6; }
    .footer a { color: var(--accent); text-decoration: none; font-weight: 600; }
    .footer a:hover { text-decoration: underline; }
    /* Modal */
    .modal { display: none; position: fixed; top: 0; left: 0; width: 100%; height: 100%; background: rgba(0,0,0,0.85); z-index: 1000; justify-content: center; align-items: center; cursor: pointer; }
    .modal.active { display: flex; }
    .modal img { max-width: 90vw; max-height: 90vh; object-fit: contain; border-radius: 8px; }
    .modal-title { position: fixed; top: 20px; left: 50%; transform: translateX(-50%); color: white; font-size: 16px; font-weight: 600; }
    .modal-close { position: fixed; top: 20px; right: 24px; color: white; font-size: 24px; cursor: pointer; z-index: 1001; }
    .no-results { text-align: center; padding: 60px 20px; color: var(--text2); font-size: 15px; display: none; }
    $sdkCss
  </style>
</head>
<body class="dark">

  <div class="hero">
    <button class="toggle-btn" onclick="toggleTheme()" id="themeBtn">☀️</button>
    <a href="https://hotswan.dev/" target="_blank" rel="noopener" class="hero-logo">
      $hotswanSvg
      <span class="hero-title">Compose <span class="accent">HotSwan</span> Preview Catalog</span>
    </a>
    <p class="hero-meta">$appId &middot; $deviceModel &middot; $timestamp</p>
    <div class="hero-stats">
      <div class="stat"><span class="stat-value">${captures.size}</span><span class="stat-label">Previews</span></div>
      <div class="stat"><span class="stat-value">$moduleCount</span><span class="stat-label">Modules</span></div>
    </div>
  </div>

  <div class="toolbar">
    <input type="text" class="search" id="search" placeholder="Search previews..." oninput="filterCards()" />
    <button class="group-btn active" id="groupBtn" onclick="toggleGrouping()">Group by Module</button>
  </div>

  $sections

  <div class="flat-grid" id="flatGrid">
    ${captures.joinToString("\n") { c ->
        """<div class="card" data-name="${c.displayName.lowercase()}" data-module="${c.module.lowercase().ifEmpty { "app" }}">
          <div class="image-container" onclick="openModal('${c.imageFileName}', '${c.displayName}')">
            <img src="${c.imageFileName}" alt="${c.displayName}" loading="lazy" />
          </div>
          <div class="card-info">
            <div class="card-name">${c.displayName}</div>
            <div class="card-meta">
              <span class="card-source">${c.sourceFile.substringAfterLast("/")}</span>
              <span class="card-size">${c.fileSizeKb}KB</span>
            </div>
          </div>
        </div>"""
      }}</div>

  <div class="no-results" id="noResults">No previews match your search.</div>

  <!-- Fullscreen Modal -->
  <div class="modal" id="modal" onclick="closeModal()">
    <span class="modal-close" onclick="closeModal()">×</span>
    <span class="modal-title" id="modalTitle"></span>
    <img id="modalImg" src="" alt="" />
  </div>

  <div class="footer">
    Generated by <a href="https://hotswan.dev/" target="_blank" style="color:var(--text2);text-decoration:underline;font-weight:600;">Compose HotSwan</a> · $timestamp<br/>
    $deviceModel · ${captures.size} preview(s) captured
  </div>

  <script>
    function filterCards() {
      const q = document.getElementById('search').value.toLowerCase();
      let total = 0;
      // Filter grouped sections
      document.querySelectorAll('.section').forEach(s => {
        let visible = 0;
        s.querySelectorAll('.card').forEach(c => {
          const match = c.dataset.name.includes(q) || c.dataset.module.includes(q);
          c.classList.toggle('hidden', !match);
          if (match) visible++;
        });
        s.style.display = visible > 0 ? '' : 'none';
        total += visible;
      });
      // Filter flat grid
      document.querySelectorAll('.flat-grid .card').forEach(c => {
        const match = c.dataset.name.includes(q) || c.dataset.module.includes(q);
        c.classList.toggle('hidden', !match);
      });
      document.getElementById('noResults').style.display = total === 0 ? 'block' : 'none';
    }

    function toggleGrouping() {
      const btn = document.getElementById('groupBtn');
      document.body.classList.toggle('flat-mode');
      btn.classList.toggle('active');
      btn.textContent = document.body.classList.contains('flat-mode') ? 'Group by Module' : 'Group by Module';
    }

    function toggleTheme() {
      document.body.classList.toggle('dark');
      document.getElementById('themeBtn').textContent = document.body.classList.contains('dark') ? '🌙' : '☀️';
    }

    // Init theme button to match default dark mode
    document.getElementById('themeBtn').textContent = '🌙';

    function toggleParams(el) {
      const wrapper = el.parentElement;
      const collapsed = wrapper.classList.toggle('collapsed');
      const count = wrapper.querySelectorAll('tbody tr').length;
      el.textContent = collapsed ? 'Show all ' + count + ' parameters' : 'Show less';
    }

    function openModal(src, name) {
      document.getElementById('modalImg').src = src;
      document.getElementById('modalTitle').textContent = name;
      document.getElementById('modal').classList.add('active');
      document.body.style.overflow = 'hidden';
    }

    function closeModal() {
      document.getElementById('modal').classList.remove('active');
      document.body.style.overflow = '';
    }

    document.addEventListener('keydown', e => { if (e.key === 'Escape') closeModal(); });
  </script>
</body>
</html>
      """.trimIndent(),
    )
  }

  private fun escapeHtml(text: String): String = text
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")

  private fun findAdb(): String? {
    // ANDROID_HOME
    System.getenv("ANDROID_HOME")?.let {
      val adb = File(it, "platform-tools/adb")
      if (adb.exists()) return adb.absolutePath
    }
    System.getenv("ANDROID_SDK_ROOT")?.let {
      val adb = File(it, "platform-tools/adb")
      if (adb.exists()) return adb.absolutePath
    }
    // local.properties
    val localProps = File(projectRootDir.get(), "local.properties")
    if (localProps.exists()) {
      val props = java.util.Properties()
      localProps.inputStream().use { props.load(it) }
      props.getProperty("sdk.dir")?.let {
        val adb = File(it, "platform-tools/adb")
        if (adb.exists()) return adb.absolutePath
      }
    }
    // Default paths
    val home = System.getProperty("user.home")
    listOf("$home/Library/Android/sdk", "$home/Android/Sdk").forEach {
      val adb = File(it, "platform-tools/adb")
      if (adb.exists()) return adb.absolutePath
    }
    // PATH
    return try {
      val isWindows = System.getProperty("os.name").lowercase().contains("win")
      val cmd = if (isWindows) arrayOf("where", "adb") else arrayOf("which", "adb")
      val process = ProcessBuilder(*cmd).start()
      val path = process.inputStream.bufferedReader().readText().trim().lines().first()
      if (process.waitFor() == 0 && path.isNotEmpty()) path else null
    } catch (_: Exception) {
      null
    }
  }

  private fun listDevices(adb: String): List<String> {
    val process = ProcessBuilder(adb, "devices").start()
    val output = process.inputStream.bufferedReader().readText()
    process.waitFor()
    return output.lineSequence()
      .drop(1)
      .map { it.trim() }
      .filter { it.endsWith("device") }
      .map { it.substringBefore('\t').trim() }
      .filter { it.isNotEmpty() }
      .toList()
  }

  /** Check if an app is running. Supports flavor suffixes (e.g., base.demo.debug). */
  private fun isAppRunning(adb: String, serial: String, packageName: String): Boolean {
    // 1. Exact match via pidof
    val pidof = ProcessBuilder(adb, "-s", serial, "shell", "pidof", packageName).start()
    val pidofOut = pidof.inputStream.bufferedReader().readText().trim()
    pidof.waitFor()
    if (pidofOut.isNotEmpty()) return true
    // 2. Fuzzy match via ps (handles flavor suffixes)
    val ps = ProcessBuilder(adb, "-s", serial, "shell", "ps", "-A", "-o", "NAME").start()
    val psOut = ps.inputStream.bufferedReader().readText()
    ps.waitFor()
    return psOut.lines().any { it.trim().startsWith(packageName) && it.trim().isNotEmpty() }
  }

  /** Resolve the actual running package name (handles flavor/buildType suffixes). */
  private fun resolvePackageName(adb: String, serial: String, basePackageName: String): String {
    // 1. Check exact match first
    val pidof = ProcessBuilder(adb, "-s", serial, "shell", "pidof", basePackageName).start()
    val pidofOut = pidof.inputStream.bufferedReader().readText().trim()
    pidof.waitFor()
    if (pidofOut.isNotEmpty()) return basePackageName
    // 2. Find running process that starts with base name (most reliable)
    val ps = ProcessBuilder(adb, "-s", serial, "shell", "ps", "-A", "-o", "NAME").start()
    val psOut = ps.inputStream.bufferedReader().readText()
    ps.waitFor()
    val running = psOut.lines().map { it.trim() }
      .firstOrNull { it.startsWith(basePackageName) && it.isNotEmpty() }
    if (running != null) return running
    // 3. Fallback to installed package with matching prefix
    val list = ProcessBuilder(adb, "-s", serial, "shell", "pm", "list", "packages").start()
    val listOut = list.inputStream.bufferedReader().readText()
    list.waitFor()
    return listOut.lines()
      .mapNotNull { it.removePrefix("package:").trim().takeIf { pkg -> pkg.isNotEmpty() } }
      .firstOrNull { it.startsWith("$basePackageName.") }
      ?: basePackageName
  }

  /**
   * Runs [cmd] and returns its exit code and output.
   *
   * The result must be checked: a failed `am start` would otherwise let the loop sleep and then `screencap` whatever is
   * on screen under the preview's name. The plugin does not auto-add `:preview` ([registerCapturePreviewsTask]'s KDoc),
   * so a missing Activity is a common case.
   */
  private fun exec(cmd: List<String>): ExecResult {
    val process = ProcessBuilder(cmd).redirectErrorStream(true).start()
    val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
    val finished = process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
    if (!finished) {
      process.destroyForcibly()
      // A timeout is a failure with no exit code of its own; -1 is not an `am` code, so it cannot be confused with one,
      // and the output still carries whatever was printed before the stall.
      return ExecResult(exitCode = -1, output = output)
    }
    return ExecResult(exitCode = process.exitValue(), output = output)
  }

  /** One `adb`/`am` invocation's result. */
  private class ExecResult(val exitCode: Int, val output: String)

  /**
   * Enables Android System UI Demo Mode for a deterministic status bar: clock at 12:00, battery at 100%, full signal,
   * no notifications, so screenshots are identical across runs.
   */
  private fun enableDemoMode(adb: String, serial: String) {
    try {
      val cmds = listOf(
        listOf(adb, "-s", serial, "shell", "settings", "put", "global", "sysui_demo_allowed", "1"),
        listOf(adb, "-s", serial, "shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "enter"),
        listOf(adb, "-s", serial, "shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "clock", "-e", "hhmm", "1200"),
        listOf(adb, "-s", serial, "shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "battery", "-e", "plugged", "false", "-e", "level", "100"),
        listOf(adb, "-s", serial, "shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "network", "-e", "wifi", "show", "-e", "level", "4"),
        listOf(adb, "-s", serial, "shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "network", "-e", "mobile", "show", "-e", "datatype", "none", "-e", "level", "4"),
        listOf(adb, "-s", serial, "shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "notifications", "-e", "visible", "false"),
      )
      cmds.forEach { exec(it) }
      logger.lifecycle("Demo mode enabled (deterministic status bar)")
    } catch (e: Exception) {
      logger.warn("Failed to enable demo mode: ${e.message}")
    }
  }

  /** Strip bytes before PNG/JPEG signature (adb multi-display warning). */
  private fun stripToImageSignature(bytes: ByteArray): ByteArray? {
    val pngSig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    val pngOffset = indexOf(bytes, pngSig)
    if (pngOffset == 0) return bytes
    if (pngOffset > 0) return bytes.copyOfRange(pngOffset, bytes.size)
    val jpegSig = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
    val jpegOffset = indexOf(bytes, jpegSig)
    if (jpegOffset == 0) return bytes
    if (jpegOffset > 0) return bytes.copyOfRange(jpegOffset, bytes.size)
    return bytes
  }

  private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
    outer@ for (i in 0..haystack.size - needle.size) {
      for (j in needle.indices) {
        if (haystack[i + j] != needle[j]) continue@outer
      }
      return i
    }
    return -1
  }

  /** Disable Demo Mode and restore normal status bar. */
  private fun disableDemoMode(adb: String, serial: String) {
    try {
      exec(listOf(adb, "-s", serial, "shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "exit"))
      logger.lifecycle("Demo mode disabled")
    } catch (_: Exception) {}
  }
}

/**
 * Whether this `am start` actually started something: `null` when it did, else the message to show. Pure, so it is
 * testable without a device.
 *
 * Both the exit code and the output are consulted:
 *  - a missing Activity exits 1 and prints `Error: Activity class {…} does not exist.`
 *  - a good launch exits 0 and prints only `Starting: Intent { … }`
 * `am` may still report a refusal on stdout under a zero exit (a permission denial, a stopped user), which is why
 * [DeviceBridge.launchPreview]'s rule is `!success || output.contains("Error")`; this is deliberately the same rule.
 *
 * The missing-dependency case gets its own message because the Gradle plugin does not auto-add `:preview`, so a
 * missing dependency is the most likely reason a run captures nothing, and "Error type 3" does not tell the user that.
 */
internal fun previewLaunchFailure(exitCode: Int, output: String): String? {
  if (exitCode == 0 && !output.contains("Error")) return null
  val raw = output.trim().lines().lastOrNull { it.isNotBlank() }?.trim().orEmpty()
  if (output.contains("does not exist") && output.contains("HotSwanPreviewActivity")) {
    return "the app does not contain HotSwanPreviewActivity — add the preview dependency " +
      "(debugImplementation \"com.github.skydoves.compose.hotswan:preview:<version>\") and reinstall. " +
      "See https://hotswan.dev/docs/preview"
  }
  return raw.ifEmpty { "am start failed with exit code $exitCode and printed nothing" }
}

/**
 * `@PreviewScreenshot(tags = [...])`, read from a source annotation run.
 *
 * Pure, so it is testable without a project, device or compile. Tolerates the forms Kotlin allows: `tags = ["a", "b"]`,
 * `tags=["a"]`, and a `renderDelay` on either side.
 *
 * The scanner is source-based (it needs no variant and no prior compile), so a tag spelled with a `const val` instead
 * of a string literal is not seen. A literal is what the KDoc documents and what every example uses.
 */
internal fun parsePreviewScreenshotTags(annotationBlock: String): List<String> {
  val call = Regex("""@PreviewScreenshot\s*\(([\s\S]*?)\)""").find(annotationBlock) ?: return emptyList()
  val arg = Regex("""tags\s*=\s*\[([^\]]*)\]""").find(call.groupValues[1]) ?: return emptyList()
  return Regex(""""([^"]*)"""").findAll(arg.groupValues[1])
    .map { it.groupValues[1].trim() }
    .filter { it.isNotEmpty() }
    .distinct()
    .toList()
}

/**
 * Whether this preview passes the `-Photswan.preview.tags=` filter.
 *
 * No filter captures everything. With a filter, any overlap is enough, and an untagged preview is skipped, as
 * documented: "Empty (default) means the preview is captured only in an unfiltered (capture-all) run."
 */
internal fun matchesPreviewTags(previewTags: List<String>, requestedTags: List<String>): Boolean {
  val requested = requestedTags.filter { it.isNotBlank() }
  if (requested.isEmpty()) return true
  return previewTags.any { it in requested }
}

/**
 * The contiguous run of annotation lines immediately preceding [index].
 *
 * The function regex starts at `@Preview`, so anything written above it (commonly `@PreviewScreenshot(tags = […])`,
 * which the annotation allows above or below) is outside `match.value`. Walking backwards makes the rule
 * order-independent.
 */
internal fun annotationRunBefore(content: String, index: Int): String {
  val run = mutableListOf<String>()
  for (line in content.substring(0, index).lines().asReversed()) {
    val trimmed = line.trim()
    if (trimmed.isEmpty()) continue
    if (!trimmed.startsWith("@")) break
    run += trimmed
  }
  return run.asReversed().joinToString("\n")
}

/**
 * Multipreview annotation classes declared in this project, and the tags they lend.
 *
 * A custom multipreview is an `annotation class X` that is itself `@Preview`; every function bearing `@X` is a preview
 * and inherits any `@PreviewScreenshot(tags = […])` on `X`. Without this, a function bearing only `@SmokePreview` (the
 * KDoc's example) has no literal `@Preview` and would never be found.
 *
 * Seeded with AndroidX's built-ins: their annotation classes live in a dependency AAR, so no scan of this project can
 * find them. They carry no tags; they only make functions discoverable.
 */
internal fun indexMultipreviewTags(projectDir: File): Map<String, List<String>> {
  val index = mutableMapOf<String, List<String>>(
    "PreviewLightDark" to emptyList(),
    "PreviewScreenSizes" to emptyList(),
    "PreviewFontScale" to emptyList(),
    "PreviewDynamicColors" to emptyList(),
  )
  val declRegex = Regex("""annotation\s+class\s+(\w+)""")
  projectDir.walkTopDown()
    .filter { it.extension == "kt" && !it.path.contains("/build/") && it.path.contains("/src/") }
    .forEach { file ->
      try {
        val content = file.readText()
        if (!content.contains("annotation class") || !content.contains("@Preview")) return@forEach
        declRegex.findAll(content).forEach { match ->
          val run = annotationRunBefore(content, match.range.first)
          // `@Preview` on the annotation class is what makes it a multipreview. `@PreviewScreenshot` alone does not:
          // that is a tag carrier, and Compose would not treat it as a preview.
          if (!Regex("""@Preview\b""").containsMatchIn(run)) return@forEach
          index[match.groupValues[1]] = parsePreviewScreenshotTags(run)
        }
      } catch (_: Exception) {
      }
    }
  return index
}

/**
 * The regex that decides what counts as a preview, extracted so it can be tested.
 *
 * Group 1 is the function name. The head is `@Preview` or any known multipreview, so a function that bears only
 * `@SmokePreview` is found. `\b` follows the name, so `@PreviewScreenshot` alone is not read as `@Preview` (which would
 * capture a function Compose does not render as a preview).
 *
 * Note that interpolating the head into a raw string needs a real template: writing `${'$'}{'$'}head` produces the
 * literal text `${'$'}head`, and the pattern would match nothing.
 */
internal fun previewFunctionRegex(multipreviewNames: Collection<String>): Regex {
  val head = (listOf("Preview") + multipreviewNames).joinToString("|")
  return Regex("""@(?:$head)\b[^\n]*\n\s*(?:@\w+[^\n]*\n\s*)*(?:(?:public|private|internal)\s+)?fun\s+(\w+)""")
}
