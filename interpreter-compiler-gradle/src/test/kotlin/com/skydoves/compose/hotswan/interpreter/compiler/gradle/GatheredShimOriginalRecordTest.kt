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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File

/**
 * **An unchanged coroutine shim original is sent once, not on every push.**
 *
 * The push gathers the extractor's classes and the coroutine shim's originals, so the record that lets the app-own
 * filter drop an unchanged class must cover both. An original nested in an `_INTERP` sibling has a name no extractor
 * class has, so without it in the record it would be re-sent on every push the held-class query skipped. These tests
 * run the real gather helper, the real promote and the real app-own filter over two and three pushes to one app process.
 */
class GatheredShimOriginalRecordTest {

  @get:Rule val tmp = TemporaryFolder()

  private val session = "app-session-1"
  private val sibling = "com/app/HeadlineViewModel\$getHeadlines\$1"
  private val original = "com/app/HeadlineViewModel_INTERP\$getHeadlines\$1"

  private fun classBytes(name: String, variant: Int = 0): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    if (variant != 0) cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, "v$variant", "I", null, null).visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun writeClass(root: File, name: String, bytes: ByteArray): File =
    File(root, "$name.class").apply {
      parentFile.mkdirs()
      writeBytes(bytes)
    }

  private class Layout(val mirror: File, val interp: File, val coroutine: File, val committed: File)

  /** The app module's dirs: the extractor's output and its mirror's sidecar, the shim originals, the record. */
  private fun layout(): Layout {
    val l = Layout(
      mirror = tmp.newFolder("interp-crossmodule", "debug"),
      interp = tmp.newFolder("interp", "debug"),
      coroutine = tmp.newFolder("interp-coroutine", "debug"),
      committed = File(tmp.newFolder("emitted-fingerprint"), "debug.txt"),
    )
    val siblingBytes = classBytes(sibling)
    writeClass(l.interp, sibling, siblingBytes)
    File(l.mirror, EmittedClassFingerprint.PENDING_SIDECAR_NAME).writeText(
      EmittedClassFingerprint.serializePending(
        l.committed.absolutePath,
        mapOf(sibling to EmittedClassFingerprint.hash(siblingBytes)),
      ),
    )
    return l
  }

  private fun gathered(l: Layout): List<File> =
    listOf(l.interp, l.coroutine).flatMap { root -> root.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.toList() }

  /** One push: what the app-own filter lets through, then the promote with what the app took (sent, or held per its own answer). */
  private fun push(
    l: Layout,
    delivered: Collection<String>,
    recordWholeGather: Boolean = true,
    skipped: Collection<String> = emptyList(),
  ): List<String> {
    val stale = staleDeliveredAppOwnWithSurvivorBytes(l.mirror, gathered(l), session).stalePaths
    val sent = gathered(l).filter { it.absolutePath !in stale }.map { it.name }
    val misses = if (recordWholeGather) appOwnClassesTheRecordMisses(l.mirror, listOf(l.interp, l.coroutine)) else emptyMap()
    promotePendingFingerprintIn(l.mirror, skipped, delivered, session, misses)
    return sent
  }

  @Test fun `the record names a gathered original the extractor does not emit, and only that`() {
    val l = layout()
    val originalBytes = classBytes(original)
    writeClass(l.coroutine, original, originalBytes)
    // A shim original whose name the extractor also emits is already named; nothing to add.
    writeClass(l.coroutine, sibling, classBytes(sibling))
    assertEquals(
      mapOf(original to EmittedClassFingerprint.hash(originalBytes)),
      appOwnClassesTheRecordMisses(l.mirror, listOf(l.interp, l.coroutine)),
    )
  }

  @Test fun `an unchanged original is sent once, then dropped on every later push`() {
    val l = layout()
    writeClass(l.coroutine, original, classBytes(original))
    // Push 1: no record yet, everything goes; the app takes both.
    val first = push(l, delivered = listOf(sibling, original))
    assertTrue("the first push carries the original: $first", first.any { "INTERP" in it })
    // Pushes 2 and 3: nothing changed; the record now names the original, so the app-own filter drops it, and keeps it named.
    assertEquals("the second push re-sends nothing", emptyList<String>(), push(l, delivered = emptyList()))
    assertEquals("nor does the third", emptyList<String>(), push(l, delivered = emptyList()))
  }

  @Test fun `an edited original is still sent`() {
    val l = layout()
    writeClass(l.coroutine, original, classBytes(original))
    push(l, delivered = listOf(sibling, original))
    writeClass(l.coroutine, original, classBytes(original, variant = 1))
    assertTrue("the edited body must reach the app", push(l, delivered = listOf(original)).any { "INTERP" in it })
    assertFalse("and once delivered it is dropped again", push(l, delivered = emptyList()).any { "INTERP" in it })
  }

  @Test fun `an original the app did not take stays out of the record`() {
    val l = layout()
    writeClass(l.coroutine, original, classBytes(original))
    // Push 1 delivered the sibling only (the original was refused or withheld): the record must not claim it.
    push(l, delivered = listOf(sibling))
    assertTrue("the original goes again", push(l, delivered = emptyList()).any { "INTERP" in it })
  }

  /** A refusal arrives as production sends it: the class was in the payload, and the promote is told it was refused. */
  @Test fun `an original the app refused stays out of the record`() {
    val l = layout()
    writeClass(l.coroutine, original, classBytes(original))
    push(l, delivered = listOf(sibling, original), skipped = listOf(original))
    assertTrue("the refused original goes again", push(l, delivered = emptyList()).any { "INTERP" in it })
  }

  @Test fun `with the switch off the original rides every push, as before`() {
    val l = layout()
    writeClass(l.coroutine, original, classBytes(original))
    push(l, delivered = listOf(sibling, original), recordWholeGather = false)
    assertTrue(push(l, delivered = emptyList(), recordWholeGather = false).any { "INTERP" in it })
    assertTrue(push(l, delivered = emptyList(), recordWholeGather = false).any { "INTERP" in it })
  }
}
