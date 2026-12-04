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

import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The Xcode capture runs as a finalizer of every Xcode build, device builds and archives included, and the dependency
 * modules' manifests it keeps are built by their SIMULATOR compiles, which such a build never runs. Reading those files
 * must not depend on their producers having run.
 *
 * It did once: the files were fed through a provider mapped from the file collection, and Gradle refuses to read a
 * mapped provider before its producer tasks completed, so every device build of a multi-module app failed at this
 * finalizer. The control below shows that hazard is real, so the first assertion is not vacuous.
 */
class XcodeBuildCaptureDeviceBuildTest {

  @get:Rule val tmp = TemporaryFolder()

  @Test
  fun `the capture reads a dependency manifest whose simulator compile never ran`() {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val simulatorCompile = project.tasks.register("compileKotlinIosSimulatorArm64")
    val dependencyManifest = project.files(project.layout.buildDirectory.file("dep/op-stream-manifest.json"))
      .builtBy(simulatorCompile)

    val capture = project.tasks.register("hotswanCapture", HotSwanIosXcodeBuildCaptureTask::class.java).get()
    capture.manifestFiles.from(project.layout.buildDirectory.file("own/op-stream-manifest.json"))
    capture.manifestFiles.from(dependencyManifest)
    capture.capture()

    try {
      dependencyManifest.elements.map { it.size }.get()
      fail("control: a provider mapped from the files must be unreadable before its producer ran, or this test proves nothing")
    } catch (expected: Exception) {
      assertTrue(
        "control failed for another reason: $expected",
        generateSequence<Throwable>(expected) { it.cause }.any { "has completed is not supported" in it.message.orEmpty() },
      )
    }
  }
}
