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
package com.skydoves.compose.hotswan.bridge

import com.skydoves.compose.hotswan.palette.paletteEditsOutsideProject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Which files a bridge caller can make the IDE write (palette edits) or serve (palette screenshots). */
class BridgePathGuardTest {

  private lateinit var root: File
  private lateinit var project: File
  private lateinit var sibling: File
  private lateinit var outside: File

  @Before fun setUp() {
    root = Files.createTempDirectory("hotswan-path-guard").toFile()
    project = File(root, "proj").apply { mkdirs() }
    // Shares the project's name as a string prefix: the shape a startsWith on strings gets wrong.
    sibling = File(root, "proj-evil").apply { mkdirs() }
    outside = File(root, "outside").apply { mkdirs() }
    File(project, "app/src").mkdirs()
    File(project, "app/src/Theme.kt").writeText("val Primary = Color(0xFF6650A4)\n")
    File(sibling, "Theme.kt").writeText("x")
    File(outside, "secret.txt").writeText("secret")
  }

  @After fun tearDown() {
    root.deleteRecursively()
  }

  @Test fun `a file inside the project is inside`() {
    assertTrue(BridgePathGuard.isInside(project, File(project, "app/src/Theme.kt")))
    assertNull(paletteEditsOutsideProject(project, listOf(File(project, "app/src/Theme.kt").path)))
  }

  @Test fun `a not-yet-existing file inside the project is inside`() {
    assertTrue(BridgePathGuard.isInside(project, File(project, "app/src/New.kt")))
  }

  @Test fun `a dot-dot escape is outside`() {
    val escape = File(project, "app/../../outside/secret.txt")
    assertFalse(BridgePathGuard.isInside(project, escape))
    assertNotNull(paletteEditsOutsideProject(project, listOf(escape.path)))
  }

  @Test fun `a symlink inside the project that points outside is outside`() {
    val link = File(project, "app/src/Link.kt").toPath()
    Files.createSymbolicLink(link, File(outside, "secret.txt").toPath())
    assertFalse(BridgePathGuard.isInside(project, link.toFile()))
  }

  @Test fun `a symlinked directory inside the project that points outside is outside`() {
    val linkDir = File(project, "linked").toPath()
    Files.createSymbolicLink(linkDir, outside.toPath())
    assertFalse(BridgePathGuard.isInside(project, File(linkDir.toFile(), "secret.txt")))
  }

  @Test fun `a dangling symlink is refused rather than treated as a new file`() {
    val link = File(project, "app/src/Dangling.kt").toPath()
    Files.createSymbolicLink(link, File(outside, "not-yet.txt").toPath())
    assertFalse(BridgePathGuard.isInside(project, link.toFile()))
  }

  @Test fun `a not-yet-existing path that climbs out with dot-dot is outside`() {
    assertFalse(BridgePathGuard.isInside(project, File(project, "nope/../../outside/new.txt")))
  }

  @Test fun `a sibling directory sharing the name prefix is outside`() {
    assertFalse(BridgePathGuard.isInside(project, File(sibling, "Theme.kt")))
  }

  @Test fun `the project root itself is not a file inside it`() {
    assertFalse(BridgePathGuard.isInside(project, project))
  }

  @Test fun `a project reached through a symlink still contains its own files`() {
    val projectLink = File(root, "proj-link").toPath()
    Files.createSymbolicLink(projectLink, project.toPath())
    assertTrue(BridgePathGuard.isInside(projectLink.toFile(), File(project, "app/src/Theme.kt")))
  }

  @Test fun `one outside edit refuses the whole request and names the file`() {
    val inside = File(project, "app/src/Theme.kt").path
    val bad = File(outside, "secret.txt").path
    val refusal = paletteEditsOutsideProject(project, listOf(inside, bad))
    assertNotNull(refusal)
    assertTrue(refusal!!, refusal.contains(bad))
    assertFalse("only the offending file is named: $refusal", refusal.contains(inside))
  }

  @Test fun `image types are judged by their magic bytes`() {
    val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0)
    val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
    val webp = "RIFF".toByteArray() + byteArrayOf(0, 0, 0, 0) + "WEBP".toByteArray()
    val riffNotWebp = "RIFF".toByteArray() + byteArrayOf(0, 0, 0, 0) + "WAVE".toByteArray()
    assertEquals("image/png", BridgePathGuard.imageContentType(png))
    assertEquals("image/jpeg", BridgePathGuard.imageContentType(jpeg))
    assertEquals("image/webp", BridgePathGuard.imageContentType(webp))
    assertNull(BridgePathGuard.imageContentType(riffNotWebp))
    assertNull(BridgePathGuard.imageContentType(ByteArray(0)))
  }

  @Test fun `a non-image file is refused by the screenshot check, whatever its name`() {
    val key = File(outside, "id_ed25519.png").apply { writeText("-----BEGIN OPENSSH PRIVATE KEY-----\n") }
    assertNull(BridgePathGuard.readImage(key))
    assertNull(BridgePathGuard.readImage(outside))
  }

  @Test fun `a real png file passes the screenshot check, and its bytes are the ones served`() {
    val shot = File(outside, "shot.bin")
    val bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4, 5) + ByteArray(70_000) { it.toByte() }
    shot.writeBytes(bytes)
    val image = BridgePathGuard.readImage(shot)
    assertEquals("image/png", image?.contentType)
    assertArrayEquals(bytes, image?.bytes)
  }

  private val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)

  private fun sessionShot(id: Int, file: File) = BridgePathGuard.SessionShot(id, file.path)

  @Test fun `the screenshot endpoint serves a session snapshot by id only when it is an image`() {
    val shot = File(outside, "snap.png").apply { writeBytes(pngBytes) }
    val notImage = File(outside, "secret.txt")
    val timeline = mapOf(1 to shot, 2 to notImage)
    val session = listOf(sessionShot(1, shot), sessionShot(2, notImage))
    val served = BridgePathGuard.paletteScreenshot(mapOf("id" to "1"), { timeline[it] }, { session })
    assertEquals("image/png", served?.contentType)
    assertArrayEquals(pngBytes, served?.bytes)
    assertNull("in the session but not an image", BridgePathGuard.paletteScreenshot(mapOf("id" to "2"), { timeline[it] }, { session }))
    assertNull(BridgePathGuard.paletteScreenshot(mapOf("id" to "9"), { timeline[it] }, { session }))
    assertNull(BridgePathGuard.paletteScreenshot(mapOf("id" to "x"), { timeline[it] }, { session }))
  }

  /** The palette token reaches this route, and the timeline holds every reload's screenshot, not just Palette's. */
  @Test fun `a timeline snapshot outside the palette session is 404, image or not`() {
    val variant = File(outside, "variant.png").apply { writeBytes(pngBytes) }
    val unrelated = File(outside, "reload-17.png").apply { writeBytes(pngBytes) }
    val timeline = mapOf(1 to variant, 17 to unrelated)
    val session = listOf(sessionShot(1, variant))
    assertEquals("image/png", BridgePathGuard.paletteScreenshot(mapOf("id" to "1"), { timeline[it] }, { session })?.contentType)
    assertNull("a real image the session never recorded", BridgePathGuard.paletteScreenshot(mapOf("id" to "17"), { timeline[it] }, { session }))
    assertNull("no session at all", BridgePathGuard.paletteScreenshot(mapOf("id" to "1"), { timeline[it] }, { emptyList() }))
    // A cleared timeline numbers from 1 again: the id the session recorded now names another reload's file.
    val reused = mapOf(1 to unrelated)
    assertNull("a reused id", BridgePathGuard.paletteScreenshot(mapOf("id" to "1"), { reused[it] }, { session }))
  }

  @Test fun `the screenshot endpoint serves a path only when the session registered it and it is an image`() {
    val shot = File(outside, "variant.png").apply { writeBytes(pngBytes) }
    val secret = File(outside, "secret.txt")
    val registered = listOf(sessionShot(-1, shot), sessionShot(-1, secret))
    val none: (Int) -> File? = { null }
    assertEquals("image/png", BridgePathGuard.paletteScreenshot(mapOf("path" to shot.path), none, { registered })?.contentType)
    assertNull("registered but not an image", BridgePathGuard.paletteScreenshot(mapOf("path" to secret.path), none, { registered }))
    assertNull("an image the session never registered", BridgePathGuard.paletteScreenshot(mapOf("path" to shot.path), none, { emptyList() }))
    assertNull("no parameter", BridgePathGuard.paletteScreenshot(emptyMap(), none, { registered }))
  }

  @Test fun `only a path the session registered is served, by canonical match`() {
    val shot = File(outside, "shot.png").apply { writeText("x") }
    val registered = listOf("", shot.path)
    assertEquals(shot.canonicalFile, BridgePathGuard.registeredFile(shot.path, registered))
    assertEquals(
      "a spelling with `..` that resolves to the registered file is the same file",
      shot.canonicalFile,
      BridgePathGuard.registeredFile(File(outside, "../outside/shot.png").path, registered),
    )
    assertNull(BridgePathGuard.registeredFile(File(outside, "secret.txt").path, registered))
    assertNull("an empty request never matches an empty registration", BridgePathGuard.registeredFile("", registered))
  }
}
