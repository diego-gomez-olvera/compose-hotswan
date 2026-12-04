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
 * **The cross-module mirror is reconciled against its own sidecar, never trusted past an interrupted run**
 * ([BytecodeExtractorTask.reconcileMirror]).
 *
 * The mirror must hold exactly the candidate set and its sidecar after every build: a class that lingers from an
 * earlier one is a stale class in the push, the silent stale this project treats as its worst outcome. The saving
 * comes from trusting the previous sidecar's hashes instead of reading the files, which is only allowed while the
 * sidecar describes them; the interrupted-run test is the one that guards that.
 */
class MirrorReconcileTest {

  @get:Rule val tmp = TemporaryFolder()

  private val task: BytecodeExtractorTask by lazy {
    ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
      .tasks.register("extractUnderTest", BytecodeExtractorTask::class.java).get()
  }

  private fun sidecarFor(classes: Map<String, ByteArray>): String =
    EmittedClassFingerprint.serializePending("/committed.txt", classes.mapValues { EmittedClassFingerprint.hash(it.value) })

  /** One build of the mirror holding [classes] (internal name to content). */
  private fun build(dir: File, vararg classes: Pair<String, String>) {
    val bytes = LinkedHashMap<String, ByteArray>().apply { classes.forEach { (n, v) -> put(n, v.toByteArray()) } }
    task.reconcileMirror(dir, bytes, bytes.mapValues { EmittedClassFingerprint.hash(it.value) }, sidecarFor(bytes))
  }

  private fun snapshot(dir: File): Map<String, String> =
    dir.walkTopDown().filter { it.isFile }.associate { it.relativeTo(dir).path to it.readText() }

  private fun expected(vararg classes: Pair<String, String>): Map<String, String> {
    val bytes = LinkedHashMap<String, ByteArray>().apply { classes.forEach { (n, v) -> put(n, v.toByteArray()) } }
    return classes.associate { (n, v) -> "$n.class" to v } + (EmittedClassFingerprint.PENDING_SIDECAR_NAME to sidecarFor(bytes))
  }

  @Test
  fun `THE_POINT a save rewrites only what changed and ends exactly at the new set`() {
    val dir = tmp.newFolder()
    build(dir, "p/A" to "a1", "p/B" to "b1", "p/C" to "c1")
    dir.walkTopDown().filter { it.isFile }.forEach { it.setLastModified(1_000_000L) }
    build(dir, "p/A" to "a1", "p/B" to "b2", "p/D" to "d1")
    assertEquals(expected("p/A" to "a1", "p/B" to "b2", "p/D" to "d1"), snapshot(dir))
    assertEquals("an unchanged class is not written again", 1_000_000L, File(dir, "p/A.class").lastModified())
    assertTrue("a changed class is", File(dir, "p/B.class").lastModified() != 1_000_000L)
  }

  @Test
  fun `a run that stopped halfway leaves no sidecar, and the next run repairs from bytes`() {
    val dir = tmp.newFolder()
    build(dir, "p/A" to "a1", "p/B" to "b1")
    // The next save writes A's new bytes, then fails on a class it cannot write.
    val readOnly = File(dir, "ro").apply {
      mkdirs()
      setWritable(false)
    }
    try {
      build(dir, "p/A" to "a2", "p/B" to "b1", "ro/D" to "d1")
    } catch (expected: Exception) {
      // An IO failure is what stops a real run halfway.
    } finally {
      readOnly.setWritable(true)
    }
    assertFalse("a stopped run must not leave a sidecar claiming the files", File(dir, EmittedClassFingerprint.PENDING_SIDECAR_NAME).exists())
    // Back to the first set: A's half-done bytes must not survive under the hash the first set gives it.
    build(dir, "p/A" to "a1", "p/B" to "b1")
    assertEquals(expected("p/A" to "a1", "p/B" to "b1"), snapshot(dir))
  }

  @Test
  fun `a sidecar that does not parse is not trusted`() {
    val dir = tmp.newFolder()
    build(dir, "p/A" to "a1")
    File(dir, EmittedClassFingerprint.PENDING_SIDECAR_NAME).writeText("not a sidecar")
    File(dir, "p/A.class").writeText("zz")
    File(dir, "p/Stray.class").writeText("s")
    build(dir, "p/A" to "a1")
    assertEquals(expected("p/A" to "a1"), snapshot(dir))
  }

  @Test
  fun `a class gone from disk under a matching hash is written again`() {
    val dir = tmp.newFolder()
    build(dir, "p/A" to "a1", "p/B" to "b1")
    File(dir, "p/B.class").delete()
    build(dir, "p/A" to "a1", "p/B" to "b1")
    assertEquals(expected("p/A" to "a1", "p/B" to "b1"), snapshot(dir))
  }

  @Test
  fun `a package the deletions emptied goes with them`() {
    val dir = tmp.newFolder()
    build(dir, "p/A" to "a1", "p/q/Only" to "o1")
    build(dir, "p/A" to "a1")
    assertFalse(File(dir, "p/q").exists())
    assertEquals(expected("p/A" to "a1"), snapshot(dir))
  }
}
