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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Pins [PackageInterpAssetsTaskJvm] (Desktop-KMP baseline packager): it flattens the extracted
 * `_INTERP` baseline into `hotswan-v2/classes/<dotted-fqn>.bytes` (identical to the Android asset
 * layout) and writes the `hotswan-v2/classes.index` enumeration index the classpath loader needs
 * (an APK can be `AssetManager.list`-ed; a jar resource cannot).
 */
class PackageInterpAssetsTaskJvmTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun task(): PackageInterpAssetsTaskJvm =
    ProjectBuilder.builder().build().tasks
      .register("packageJvmMainInterpAssets", PackageInterpAssetsTaskJvm::class.java).get()

  /** Writes `bytes` to `root/<internalName>.class` (creating package dirs). */
  private fun writeClass(root: File, internalName: String, bytes: ByteArray) {
    root.resolve("$internalName.class").apply { parentFile.mkdirs() }.writeBytes(bytes)
  }

  @Test fun `flattens classes to dotted-fqn and writes a sorted index`() {
    val interp = tmp.newFolder("interp")
    val out = tmp.newFolder("out")
    val foo = byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 1)
    val bar = byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 2)
    writeClass(interp, "com/example/Foo", foo)
    writeClass(interp, "com/example/Bar\$1", bar) // nested/synthetic: `$` must be preserved

    val t = task()
    t.interpClassDir.set(interp)
    t.outputDir.set(out)
    t.pack()

    val classesDir = out.resolve(PackageInterpAssetsTaskJvm.CLASSES_DIR)
    assertArrayEqualsMsg(foo, classesDir.resolve("com.example.Foo.bytes").readBytes())
    assertArrayEqualsMsg(bar, classesDir.resolve("com.example.Bar\$1.bytes").readBytes())

    // Index lists JVM internal names (slashes, `$` preserved), sorted, one per line.
    val index = out.resolve(PackageInterpAssetsTaskJvm.INDEX_RESOURCE_PATH).readText()
    assertEquals(listOf("com/example/Bar\$1", "com/example/Foo"), index.lines().filter { it.isNotBlank() })
  }

  @Test fun `merges the coroutine-originals dir alongside the interp dir`() {
    val interp = tmp.newFolder("interp")
    val coroutine = tmp.newFolder("coroutine")
    val out = tmp.newFolder("out")
    writeClass(interp, "com/example/Screen", byteArrayOf(1))
    writeClass(coroutine, "com/example/Screen\$load\$1", byteArrayOf(2)) // SuspendLambda original

    val t = task()
    t.interpClassDir.set(interp)
    t.interpCoroutineDir.set(coroutine)
    t.outputDir.set(out)
    t.pack()

    val names = out.resolve(PackageInterpAssetsTaskJvm.INDEX_RESOURCE_PATH).readText()
      .lines().filter { it.isNotBlank() }.toSet()
    assertEquals(setOf("com/example/Screen", "com/example/Screen\$load\$1"), names)
  }

  @Test fun `an absent baseline writes an empty index, never fails`() {
    val out = tmp.newFolder("out")
    val t = task()
    t.outputDir.set(out) // no interpClassDir / interpCoroutineDir set
    t.pack()

    val index = out.resolve(PackageInterpAssetsTaskJvm.INDEX_RESOURCE_PATH)
    assertTrue("an empty index file must still be written", index.isFile)
    assertTrue("and be empty", index.readText().isBlank())
  }

  @Test fun `stale output from a prior run is cleared`() {
    val interp = tmp.newFolder("interp")
    val out = tmp.newFolder("out")
    // A leftover class from a previous build that is no longer part of the baseline.
    out.resolve("${PackageInterpAssetsTaskJvm.CLASSES_DIR}/com.example.Gone.bytes")
      .apply { parentFile.mkdirs() }.writeBytes(byteArrayOf(9))
    writeClass(interp, "com/example/Kept", byteArrayOf(1))

    val t = task()
    t.interpClassDir.set(interp)
    t.outputDir.set(out)
    t.pack()

    val classesDir = out.resolve(PackageInterpAssetsTaskJvm.CLASSES_DIR)
    assertTrue(classesDir.resolve("com.example.Kept.bytes").isFile)
    assertFalse("a class dropped from the baseline must not linger", classesDir.resolve("com.example.Gone.bytes").isFile)
  }

  @Test fun `the packaged paths match the runtime BaselineClassNaming constants`() {
    // The plugin cannot depend on :interpreter-runtime-core, so these are duplicated; pin them so a
    // drift from BaselineClassNaming.CLASSES_DIR / INDEX_RESOURCE_PATH is caught here.
    assertEquals("hotswan-v2/classes", PackageInterpAssetsTaskJvm.CLASSES_DIR)
    assertEquals("hotswan-v2/classes.index", PackageInterpAssetsTaskJvm.INDEX_RESOURCE_PATH)
  }

  private fun assertArrayEqualsMsg(expected: ByteArray, actual: ByteArray) =
    org.junit.Assert.assertArrayEquals(expected, actual)
}
