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
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Checks the consumer's merged `AndroidManifest.xml` for shapes the interpreter does not support,
 * and warns or fails the build depending on [strict].
 *
 * Reported shapes:
 *  - More than one `<activity>`: user code is dispatched through one `setContentInterpreted` call on
 *    the host Activity.
 *  - `<application android:name="...">` with a custom Application class: its body runs at process
 *    attach, before the interpreter is initialised, so it is not hot-reloadable.
 *  - `<provider>`, `<receiver>` and `<service>` declarations: the framework invokes their bodies
 *    outside the interpreter's dispatch entry points.
 *
 * Always writes `manifest-lint-report.txt`, even when clean, so its presence can be checked.
 * Parses with the JDK's `DocumentBuilderFactory` to avoid a dependency on Android lint and a
 * transitive AGP version pin.
 */
@Deprecated("No build registers this task. It will be removed in a future major version.")
@DisableCachingByDefault(because = "Parses one merged manifest into a short report; cheaper to rerun than to fetch from a cache")
public abstract class ManifestLintTask : DefaultTask() {

  @get:InputFile
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val manifestFile: RegularFileProperty

  @get:OutputFile
  public abstract val reportFile: RegularFileProperty

  /** Fails the build on any finding when true; otherwise findings are logged as warnings. */
  @get:Input
  public abstract val strict: Property<Boolean>

  @TaskAction
  internal fun lint() {
    val manifest = manifestFile.get().asFile
    val findings = mutableListOf<String>()

    val doc = DocumentBuilderFactory.newInstance().apply {
      isNamespaceAware = false
      isValidating = false
    }.newDocumentBuilder().parse(manifest)

    val activityCount = doc.getElementsByTagName("activity").length
    if (activityCount > 1) {
      findings += "$activityCount <activity> declarations (v2 prefers single-activity)"
    }

    val appNodes = doc.getElementsByTagName("application")
    if (appNodes.length > 0) {
      val appAttrs = appNodes.item(0).attributes
      val appName = appAttrs?.getNamedItem("android:name")?.nodeValue
      if (!appName.isNullOrBlank() && appName != ".Application" && appName != "android.app.Application") {
        findings += "Application class declared (android:name=\"$appName\") — Application body code runs before v2 init, not hot-reloadable"
      }
    }

    val providerCount = doc.getElementsByTagName("provider").length
    if (providerCount > 0) {
      findings += "$providerCount <provider> declaration(s) — ContentProvider bodies invoked outside v2 dispatch, not interpretable"
    }

    val receiverCount = doc.getElementsByTagName("receiver").length
    if (receiverCount > 0) {
      findings += "$receiverCount <receiver> declaration(s) — BroadcastReceiver bodies invoked outside v2 dispatch, not interpretable"
    }

    val serviceCount = doc.getElementsByTagName("service").length
    if (serviceCount > 0) {
      findings += "$serviceCount <service> declaration(s) — Service bodies run on framework-managed threads outside v2 dispatch contract"
    }

    val report = buildString {
      appendLine("# HotSwan v2 ManifestLint report")
      appendLine("manifest: ${manifest.path}")
      appendLine("findings: ${findings.size}")
      findings.forEach { appendLine("  - $it") }
      if (findings.isEmpty()) appendLine("(clean)")
    }
    reportFile.get().asFile.apply {
      parentFile.mkdirs()
      writeText(report)
    }

    if (findings.isNotEmpty()) {
      val message = "HotSwan v2 ManifestLint: ${findings.size} finding(s) — see ${reportFile.get().asFile.path}"
      if (strict.get()) {
        throw GradleException(message)
      } else {
        logger.warn(message)
        findings.forEach { logger.warn("  - $it") }
      }
    }
  }
}
