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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The Compose runtime advisory in `:interpreter-runtime-core`.
 *
 * Expectations are grounded in disassembly of the real `runtime-android` AARs: `LinkComposer.class` is
 * byte-identical across 1.11.0-1.11.4 with the unguarded `updatedNodeCount` at source line 2158,
 * 1.12.0-alpha01 adds the `isNode` guard, and 1.10.x ships no link-buffer composer at all.
 */
class ComposeRuntimeAdvisoryTest {

  // ───────────────────────────────────────────────────────────────────────────
  // composer identification
  // ───────────────────────────────────────────────────────────────────────────

  @Test
  fun `the link buffer composer is identified by its runtime class name`() {
    assertTrue(ComposeRuntimeAdvisory.isLinkComposer("androidx.compose.runtime.LinkComposer"))
  }

  @Test
  fun `the gap buffer composer is not mistaken for the link buffer one`() {
    for (name in listOf(
      "androidx.compose.runtime.GapComposer",
      "androidx.compose.runtime.ComposerImpl",
      "androidx.compose.runtime.InternalComposer",
    )) {
      assertFalse(name, ComposeRuntimeAdvisory.isLinkComposer(name))
    }
  }

  /** Substring matching would misfire on a nested or similarly-named class. */
  @Test
  fun `identification matches the simple name exactly`() {
    assertFalse(ComposeRuntimeAdvisory.isLinkComposer("com.example.NotALinkComposerAtAll"))
    assertFalse(ComposeRuntimeAdvisory.isLinkComposer("androidx.compose.runtime.LinkComposerKt"))
  }

  // ───────────────────────────────────────────────────────────────────────────
  // reading the real runtime version
  // ───────────────────────────────────────────────────────────────────────────

  /** The shipped resource is `"1.11.0\n"`: 7 bytes, trailing newline. */
  @Test
  fun `readVersion returns the trimmed version shipped in the runtime jar`() {
    assertEquals("1.11.0", ComposeRuntimeAdvisory.readVersion(loaderWith("1.11.0\n")))
    assertEquals("1.12.0-alpha01", ComposeRuntimeAdvisory.readVersion(loaderWith("1.12.0-alpha01\n")))
  }

  @Test
  fun `readVersion returns null when the resource is absent, blank, or unreadable`() {
    assertNull(ComposeRuntimeAdvisory.readVersion(loaderWithout()))
    assertNull(ComposeRuntimeAdvisory.readVersion(loaderWith("  \n")))
    assertNull(ComposeRuntimeAdvisory.readVersion(null))
  }

  // ───────────────────────────────────────────────────────────────────────────
  // the affected line
  // ───────────────────────────────────────────────────────────────────────────

  @Test
  fun `every disassembly-verified version is flagged`() {
    for (v in listOf("1.11.0", "1.11.1", "1.11.2", "1.11.3", "1.11.4", "1.11.0-alpha05")) {
      assertTrue(v, ComposeRuntimeAdvisory.hasLinkComposerNodeIndexDefect(v))
    }
  }

  @Test
  fun `unverified releases on the affected line are still flagged`() {
    assertTrue(ComposeRuntimeAdvisory.hasLinkComposerNodeIndexDefect("1.11.5"))
    assertTrue(ComposeRuntimeAdvisory.hasLinkComposerNodeIndexDefect("1.11.12"))
  }

  @Test
  fun `the fixed line and everything before the link buffer composer are not flagged`() {
    for (v in listOf("1.12.0-alpha01", "1.12.0", "2.0.0", "1.10.6", "1.10.0", "1.9.0")) {
      assertFalse(v, ComposeRuntimeAdvisory.hasLinkComposerNodeIndexDefect(v))
    }
  }

  @Test
  fun `unparseable versions never fire the advisory`() {
    for (v in listOf("", "   ", "abc", "1.11", "1", "x.y.z", "1.x.0", "1.11.x")) {
      assertFalse("[$v]", ComposeRuntimeAdvisory.hasLinkComposerNodeIndexDefect(v))
      assertNull("[$v]", ComposeRuntimeAdvisory.advisoryFor(v))
    }
  }

  // ───────────────────────────────────────────────────────────────────────────
  // the advisory text
  // ───────────────────────────────────────────────────────────────────────────

  @Test
  fun `an unknown version never produces an advisory`() {
    assertNull("an advisory that cannot name a version is not actionable", ComposeRuntimeAdvisory.advisoryFor(null))
  }

  @Test
  fun `the advisory names the version in use, what was verified, and the fix`() {
    val advisory = ComposeRuntimeAdvisory.advisoryFor("1.11.2")

    assertNotNull(advisory)
    assertTrue(advisory!!.contains("compose-runtime 1.11.2"))
    assertTrue(advisory.contains(ComposeRuntimeAdvisory.VERIFIED_AFFECTED))
    assertTrue(advisory.contains(ComposeRuntimeAdvisory.FIXED_IN_VERSION))
  }

  /** "upgrade to 1.12.0-alpha01" alone reads as "pin to that alpha". */
  @Test
  fun `the remedy does not read as pinning to an alpha`() {
    val advisory = ComposeRuntimeAdvisory.advisoryFor("1.11.0")!!

    assertTrue(advisory, advisory.contains("${ComposeRuntimeAdvisory.FIXED_IN_VERSION} or later"))
  }

  /**
   * A closed "affects 1.11.0-1.11.4" range would read to a 1.11.5 user as "I am outside it", reassuring
   * the very person being warned.
   */
  @Test
  fun `the advisory never prints a closed affected range`() {
    val advisory = ComposeRuntimeAdvisory.advisoryFor("1.11.5")!!

    assertFalse(advisory, advisory.contains("Affects compose-runtime 1.11.0-1.11.4"))
    assertTrue(advisory, advisory.contains("1.11.x line"))
  }

  @Test
  fun `the advisory is advice, never a refusal — supporting LinkComposer is the goal`() {
    val advisory = ComposeRuntimeAdvisory.advisoryFor("1.11.0")!!

    assertTrue(advisory, advisory.contains("HotSwan keeps reloading normally"))
    for (word in listOf("ERROR", "disabled", "unsupported", "aborted")) {
      assertFalse("must not read as a gate ($word): $advisory", advisory.contains(word))
    }
  }

  @Test
  fun `the advertised verified endpoints are covered by the predicate`() {
    assertEquals("1.11.0-1.11.4", ComposeRuntimeAdvisory.VERIFIED_AFFECTED)
    val (first, last) = ComposeRuntimeAdvisory.VERIFIED_AFFECTED.split("-", limit = 2)
    assertTrue(ComposeRuntimeAdvisory.hasLinkComposerNodeIndexDefect(first))
    assertTrue(ComposeRuntimeAdvisory.hasLinkComposerNodeIndexDefect(last))
    assertFalse(ComposeRuntimeAdvisory.hasLinkComposerNodeIndexDefect(ComposeRuntimeAdvisory.FIXED_IN_VERSION))
  }

  @Test
  fun `the resource name matches what androidx actually ships`() {
    assertEquals(
      "META-INF/androidx.compose.runtime_runtime.version",
      ComposeRuntimeAdvisory.VERSION_RESOURCE,
    )
  }

  // ───────────────────────────────────────────────────────────────────────────
  // helpers
  // ───────────────────────────────────────────────────────────────────────────

  private fun loaderWith(content: String): ClassLoader =
    jarLoader(mapOf(ComposeRuntimeAdvisory.VERSION_RESOURCE to content))

  private fun loaderWithout(): ClassLoader = jarLoader(mapOf("META-INF/other.txt" to "x"))

  /** Jar-backed loader with a null parent, so only [entries] are visible. */
  private fun jarLoader(entries: Map<String, String>): ClassLoader {
    val jar = File(Files.createTempDirectory("hotswan-advisory").toFile(), "runtime-fixture.jar")
    jar.deleteOnExit()
    ZipOutputStream(jar.outputStream()).use { zip ->
      entries.forEach { (name, content) ->
        zip.putNextEntry(ZipEntry(name))
        zip.write(content.toByteArray())
        zip.closeEntry()
      }
    }
    return URLClassLoader(arrayOf(jar.toURI().toURL()), null)
  }
}
