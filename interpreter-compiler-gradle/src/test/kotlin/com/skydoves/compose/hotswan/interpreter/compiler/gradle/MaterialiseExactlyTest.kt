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
 * **The extract output is reconciled, not wiped, and the end state must be indistinguishable.**
 *
 * The task writes only what differs instead of deleting its output and writing every class back, which
 * saves a measurable slice of a whole-screen reload.
 *
 * That saving is only allowed to exist if the directory afterwards is exactly what the wipe produces.
 * The dangerous half is deletion: a class that leaves the set and is merely not rewritten would
 * linger from an earlier build, and a stale `.class` in the push baseline is the silent stale this
 * project treats as its worst outcome.
 */
class MaterialiseExactlyTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun task(): BytecodeExtractorTask =
    ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
      .tasks.register("extractUnderTest", BytecodeExtractorTask::class.java).get()

  private fun bytesOf(vararg pairs: Pair<String, String>): Map<String, ByteArray> =
    pairs.associate { (k, v) -> k to v.toByteArray() }

  private fun snapshot(dir: File): Map<String, String> =
    dir.walkTopDown().filter { it.isFile }
      .associate { it.relativeTo(dir).path to it.readText() }

  @Test fun `an empty directory is filled`() {
    val dir = tmp.newFolder()
    task().materialiseExactly(dir, bytesOf("a/A.class" to "1", "manifest.txt" to "m"))
    assertEquals(mapOf("a/A.class" to "1", "manifest.txt" to "m"), snapshot(dir))
  }

  @Test fun `THE_POINT a class that left the set is DELETED, not left behind`() {
    val dir = tmp.newFolder()
    val t = task()
    t.materialiseExactly(dir, bytesOf("a/Gone.class" to "old", "a/Stays.class" to "s"))
    t.materialiseExactly(dir, bytesOf("a/Stays.class" to "s"))
    assertEquals(mapOf("a/Stays.class" to "s"), snapshot(dir))
    assertFalse("a stale class in the baseline is the silent stale", File(dir, "a/Gone.class").exists())
  }

  @Test fun `changed bytes are rewritten`() {
    val dir = tmp.newFolder()
    val t = task()
    t.materialiseExactly(dir, bytesOf("a/A.class" to "before"))
    t.materialiseExactly(dir, bytesOf("a/A.class" to "after"))
    assertEquals("after", File(dir, "a/A.class").readText())
  }

  @Test fun `an unchanged file is left alone — that is where the saving comes from`() {
    val dir = tmp.newFolder()
    val t = task()
    t.materialiseExactly(dir, bytesOf("a/A.class" to "same"))
    val f = File(dir, "a/A.class")
    f.setLastModified(1_000_000L)
    t.materialiseExactly(dir, bytesOf("a/A.class" to "same"))
    assertEquals("the file must not have been rewritten", 1_000_000L, f.lastModified())
    assertEquals("same", f.readText())
  }

  @Test fun `a same-length but different file is still rewritten`() {
    // The length check is a shortcut, not the decision: two classes of equal size differ often.
    val dir = tmp.newFolder()
    val t = task()
    t.materialiseExactly(dir, bytesOf("a/A.class" to "aaaa"))
    t.materialiseExactly(dir, bytesOf("a/A.class" to "bbbb"))
    assertEquals("bbbb", File(dir, "a/A.class").readText())
  }

  @Test fun `directories emptied by deletion do not linger`() {
    val dir = tmp.newFolder()
    val t = task()
    t.materialiseExactly(dir, bytesOf("deep/nest/A.class" to "1", "B.class" to "2"))
    t.materialiseExactly(dir, bytesOf("B.class" to "2"))
    assertEquals(mapOf("B.class" to "2"), snapshot(dir))
    assertFalse(File(dir, "deep").exists())
  }

  @Test fun `the end state equals what a wipe-and-rewrite produces`() {
    // The whole licence for this optimisation, asserted directly rather than argued.
    val reconciled = tmp.newFolder()
    val wiped = tmp.newFolder()
    val t = task()
    val first = bytesOf("a/A.class" to "1", "a/B.class" to "2", "manifest.txt" to "m1")
    val second = bytesOf("a/A.class" to "1", "c/C.class" to "3", "manifest.txt" to "m2")
    t.materialiseExactly(reconciled, first)
    t.materialiseExactly(reconciled, second)
    wiped.deleteRecursively()
    wiped.mkdirs()
    second.forEach { (rel, b) -> File(wiped, rel).also { it.parentFile.mkdirs() }.writeBytes(b) }
    assertEquals(snapshot(wiped), snapshot(reconciled))
    assertTrue(snapshot(reconciled).isNotEmpty())
  }
}
