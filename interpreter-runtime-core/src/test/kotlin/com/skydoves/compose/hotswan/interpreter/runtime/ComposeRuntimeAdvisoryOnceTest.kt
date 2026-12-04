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
package com.skydoves.compose.hotswan.interpreter.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * `noteComposer` is called for every composition on every reload, so the advisory must be emitted once per
 * process, not once per reload.
 *
 * The fixture is a real classloader over a real jar holding an ASM-generated
 * `androidx.compose.runtime.LinkComposer` and `META-INF/androidx.compose.runtime_runtime.version` with the exact
 * bytes AndroidX ships (`"1.11.0\n"`). That reproduces the two things [ComposeRuntimeAdvisory.noteComposer]
 * actually reads (the composer's class name and its classloader) without adding anything to this module's
 * shared test classpath, which three other tests here enumerate.
 *
 * Kept in its own class because [ComposeRuntimeAdvisory] latches for the whole JVM: no other test may call
 * `noteComposer`.
 */
class ComposeRuntimeAdvisoryOnceTest {

  @Test
  fun `the advisory is emitted once per process, not once per reload`() {
    val composer = fakeLinkComposerOn("1.11.0\n")
    // Sanity: the fixture must really exercise the affected path, otherwise "exactly 1" below
    // could pass because nothing could ever be emitted.
    assertTrue(ComposeRuntimeAdvisory.isLinkComposer(composer.javaClass.name))
    assertEquals("1.11.0", ComposeRuntimeAdvisory.readVersion(composer.javaClass.classLoader))

    val captured = ByteArrayOutputStream()
    val originalErr = System.err
    val originalOut = System.out
    val output: String
    try {
      System.setErr(PrintStream(captured, true))
      System.setOut(PrintStream(captured, true))
      // `resolveComposer` can fail transiently, and a null composer must not consume the one-shot: a later reload
      // may still identify the composer. If it latched here, the advisory below would never appear.
      repeat(3) { ComposeRuntimeAdvisory.noteComposer(null) }
      // Stand-in for the reload path: many compositions, many reloads.
      repeat(5) { ComposeRuntimeAdvisory.noteComposer(composer) }
    } finally {
      System.setErr(originalErr)
      System.setOut(originalOut)
      output = captured.toString()
    }

    val advisories = output.lines().filter { it.contains("LinkComposer.kt:2158") }
    assertEquals(
      "3 null notes then 5 real notes must produce exactly 1 advisory, got: $advisories",
      1,
      advisories.size,
    )
    assertTrue(
      "the advisory must name the runtime it read: ${advisories.first()}",
      advisories.first().contains("compose-runtime 1.11.0"),
    )
  }

  /**
   * A jar containing an empty `androidx.compose.runtime.LinkComposer` plus the version resource,
   * loaded in isolation so `javaClass.classLoader` is the one serving that resource.
   */
  private fun fakeLinkComposerOn(version: String): Any {
    val internalName = "androidx/compose/runtime/LinkComposer"
    val writer = ClassWriter(0)
    writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
    writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
      visitCode()
      visitVarInsn(Opcodes.ALOAD, 0)
      visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
      visitInsn(Opcodes.RETURN)
      visitMaxs(1, 1)
      visitEnd()
    }
    writer.visitEnd()

    val jar = File(Files.createTempDirectory("hotswan-advisory-once").toFile(), "runtime.jar")
    jar.deleteOnExit()
    ZipOutputStream(jar.outputStream()).use { zip ->
      zip.putNextEntry(ZipEntry("$internalName.class"))
      zip.write(writer.toByteArray())
      zip.closeEntry()
      zip.putNextEntry(ZipEntry(ComposeRuntimeAdvisory.VERSION_RESOURCE))
      zip.write(version.toByteArray())
      zip.closeEntry()
    }
    // null parent => bootstrap only, so the generated class cannot resolve against the test
    // classpath and its loader is unambiguously the jar's.
    val loader = URLClassLoader(arrayOf(jar.toURI().toURL()), null)
    return loader.loadClass("androidx.compose.runtime.LinkComposer")
      .getDeclaredConstructor()
      .newInstance()
  }
}
