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

import org.gradle.tooling.BuildCancelledException
import org.gradle.tooling.BuildException
import org.gradle.tooling.GradleConnectionException
import org.gradle.tooling.GradleConnector
import org.gradle.tooling.ProjectConnection
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The kept Tooling API connections, one per project directory. The only file that names the Tooling API,
 * whose classes come from the IDE's bundled Gradle plugin (an optional dependency,
 * `hotswan-gradle-tooling.xml`): when they are missing, loading this object fails and [startGradleBuild]
 * spawns `./gradlew` instead. A connection is a client-side handle to the project, not a daemon, so it is
 * kept for the IDE's life and dropped only when it fails.
 */
internal object GradleToolingLauncher {
  private val connections = ConcurrentHashMap<String, ProjectConnection>()

  fun start(
    projectDir: File,
    invocation: ToolingInvocation,
    environment: Map<String, String>,
    outputFile: File?,
    fallback: () -> Process,
    onFallback: (String) -> Unit,
  ): Process {
    val key = projectDir.canonicalPath
    val connection = connections.computeIfAbsent(key) { GradleConnector.newConnector().forProjectDirectory(projectDir).connect() }
    val token = GradleConnector.newCancellationTokenSource()
    return ToolingApiProcess(outputFile, cancel = { token.cancel() }, fallback, onFallback) { out ->
      try {
        val launcher = connection.newBuild()
          .forTasks(*invocation.tasks.toTypedArray())
          .withArguments(invocation.arguments)
          .setEnvironmentVariables(environment)
          .setStandardOutput(out)
          .setStandardError(out)
          .setColorOutput(false)
          .withCancellationToken(token.token())
        // The JDK `gradlew` would run: JAVA_HOME when the IDE's environment sets it, else the Tooling API's choice.
        environment["JAVA_HOME"]?.takeIf { it.isNotBlank() }?.let { launcher.setJavaHome(File(it)) }
        launcher.run()
      } catch (failure: GradleConnectionException) {
        // A failed or cancelled build is the build's own outcome. Anything else is the Tooling API failing to run one
        // (a daemon that could not start, a version it cannot drive): drop the connection so the next save connects
        // again, and let this save spawn `./gradlew`.
        if (failure is BuildException || failure is BuildCancelledException) throw failure
        connections.remove(key, connection)
        runCatching { connection.close() }
        throw ToolingUnavailable(failure)
      }
    }
  }
}
