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

import com.skydoves.compose.hotswan.receipt.int
import com.skydoves.compose.hotswan.receipt.parseJson
import com.skydoves.compose.hotswan.receipt.string
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/** `.hotswan/bridge.json`: the bridge's only credential, so who can read it is the whole point. */
class BridgeFileManagerTest {

  private lateinit var projectDir: File
  private val token = BridgeAuth.newToken()

  @Before fun setUp() {
    projectDir = Files.createTempDirectory("hotswan-bridge-file").toFile()
  }

  @After fun tearDown() {
    projectDir.deleteRecursively()
  }

  private val dir get() = File(projectDir, ".hotswan")
  private val bridgeFile get() = File(dir, "bridge.json")

  private fun permissions(file: File): String =
    PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath()))

  private fun assumePosix() =
    assumeTrue("POSIX permissions only", "posix" in FileSystems.getDefault().supportedFileAttributeViews())

  @Test fun `the file is 0600 and the directory 0700`() {
    assumePosix()
    BridgeFileManager.writeBridgeFile(projectDir.path, 4242, token, "demo")
    assertEquals("rw-------", permissions(bridgeFile))
    assertEquals("rwx------", permissions(dir))
  }

  @Test fun `a directory left 0755 by an older version is tightened, and a rewrite stays 0600`() {
    assumePosix()
    dir.mkdirs()
    Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
    bridgeFile.writeText("""{"port":1}""")
    Files.setPosixFilePermissions(bridgeFile.toPath(), PosixFilePermissions.fromString("rw-r--r--"))

    BridgeFileManager.writeBridgeFile(projectDir.path, 4242, token, "demo")

    assertEquals("rwx------", permissions(dir))
    assertEquals("rw-------", permissions(bridgeFile))
    assertEquals("no temp file is left behind", setOf("bridge.json", ".gitignore"), dir.list()!!.toSet())
  }

  @Test fun `the nested gitignore ignores everything`() {
    BridgeFileManager.writeBridgeFile(projectDir.path, 4242, token, "demo")
    assertEquals("*", File(dir, ".gitignore").readText().trim())
  }

  @Test fun `the user's own gitignore is not modified`() {
    val userIgnore = File(projectDir, ".gitignore")
    val original = "build/\n*.iml".toByteArray()
    userIgnore.writeBytes(original)
    BridgeFileManager.writeBridgeFile(projectDir.path, 4242, token, "demo")
    assertArrayEquals(original, userIgnore.readBytes())
  }

  @Test fun `a project name with a quote and a backslash still yields valid JSON carrying the token`() {
    val name = "my \"odd\" \\ project\n"
    BridgeFileManager.writeBridgeFile(projectDir.path, 4242, token, name)
    val json = parseJson(bridgeFile.readText())
    assertNotNull("bridge.json must be valid JSON: ${bridgeFile.readText()}", json)
    assertEquals(token, json.string("token"))
    assertEquals(4242, json.int("port"))
    assertEquals(name, json.string("projectName"))
  }

  @Test fun `a symlinked hotswan directory is refused and its target is left alone`() {
    val target = Files.createTempDirectory("hotswan-link-target").toFile()
    try {
      File(target, ".gitignore").writeText("mine\n")
      val posix = "posix" in FileSystems.getDefault().supportedFileAttributeViews()
      if (posix) Files.setPosixFilePermissions(target.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
      Files.createSymbolicLink(dir.toPath(), target.toPath())
      try {
        BridgeFileManager.writeBridgeFile(projectDir.path, 4242, token, "demo")
        fail("a symlinked .hotswan must be refused")
      } catch (e: IOException) {
        assertTrue(e.message, e.message!!.contains("symbolic link"))
      }
      assertEquals("mine\n", File(target, ".gitignore").readText())
      assertFalse(File(target, "bridge.json").exists())
      if (posix) assertEquals("the target's mode must be untouched", "rwxr-xr-x", permissions(target))
      BridgeFileManager.deleteBridgeFile(projectDir.path)
      assertTrue("delete must not act through the link", File(target, ".gitignore").exists())
    } finally {
      target.deleteRecursively()
    }
  }

  @Test fun `links committed inside hotswan are replaced, never written through`() {
    val victim = File(projectDir.parentFile, "victim-${System.nanoTime()}.txt").apply { writeText("keep me") }
    try {
      dir.mkdirs()
      Files.createSymbolicLink(File(dir, ".gitignore").toPath(), victim.toPath())
      Files.createSymbolicLink(File(dir, "bridge.json").toPath(), victim.toPath())
      BridgeFileManager.writeBridgeFile(projectDir.path, 4242, token, "demo")
      assertEquals("keep me", victim.readText())
      assertFalse(Files.isSymbolicLink(File(dir, ".gitignore").toPath()))
      assertFalse(Files.isSymbolicLink(bridgeFile.toPath()))
      assertEquals("*", File(dir, ".gitignore").readText().trim())
      assertEquals(token, parseJson(bridgeFile.readText()).string("token"))
    } finally {
      victim.delete()
    }
  }

  @Test fun `a hotswan path that is a plain file is refused`() {
    dir.writeText("not a directory")
    try {
      BridgeFileManager.writeBridgeFile(projectDir.path, 4242, token, "demo")
      fail("a non-directory .hotswan must be refused")
    } catch (e: IOException) {
      assertTrue(e.message, e.message!!.contains("not a directory"))
    }
    assertEquals("not a directory", dir.readText())
  }

  @Test fun `delete removes the file, our gitignore and the directory when nothing else lives there`() {
    BridgeFileManager.writeBridgeFile(projectDir.path, 4242, token, "demo")
    BridgeFileManager.deleteBridgeFile(projectDir.path)
    assertFalse(dir.exists())
  }

  @Test fun `delete keeps the directory when something else lives there`() {
    BridgeFileManager.writeBridgeFile(projectDir.path, 4242, token, "demo")
    File(dir, "other").writeText("x")
    BridgeFileManager.deleteBridgeFile(projectDir.path)
    assertFalse(bridgeFile.exists())
    assertTrue(File(dir, "other").exists())
  }
}
