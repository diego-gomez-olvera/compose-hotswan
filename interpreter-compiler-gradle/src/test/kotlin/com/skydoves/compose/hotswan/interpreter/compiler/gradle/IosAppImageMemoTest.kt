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

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The installed app's image, remembered across saves: `simctl get_app_container … app` costs ~110 ms per call, and
 * its answer moves only on a reinstall, which a remembered image must notice by itself on disk.
 */
class IosAppImageMemoTest {

  @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

  @Before fun cold() = resetHotReloadDaemonStateForTesting()

  @After fun reset() {
    resetHotReloadDaemonStateForTesting()
    System.clearProperty("hotswan.test.iosAppImageMemo")
  }

  /** `<root>/Bundle/Application/<id>/<App>.app/<App>`, a simulator's installed bundle. */
  private fun installed(id: String, root: File = tmp.root): File =
    File(root, "Bundle/Application/$id/Example.app/Example").apply {
      parentFile.mkdirs()
      writeText("mach-o")
      setLastModified(1_790_000_000_000L)
    }

  @Test fun `a remembered image proves itself while it is unchanged and the only bundle of its name`() {
    val image = installed("A")
    assertTrue(iosAppImageMemoProves(IosAppImageMemo(image, image.lastModified())))
    // Other apps' bundles on the same simulator do not count.
    File(tmp.root, "Bundle/Application/B/Other.app").mkdirs()
    assertTrue(iosAppImageMemoProves(IosAppImageMemo(image, image.lastModified())))
  }

  @Test fun `a relinked, removed or duplicated bundle is not believed`() {
    val image = installed("A")
    val memo = IosAppImageMemo(image, image.lastModified())
    image.setLastModified(image.lastModified() + 60_000)
    assertFalse("relinked", iosAppImageMemoProves(memo))
    image.setLastModified(memo.linkedAtMs)
    installed("C")
    assertFalse("a reinstall that left the old bundle behind makes two", iosAppImageMemoProves(memo))
    File(tmp.root, "Bundle/Application/C").deleteRecursively()
    assertTrue(iosAppImageMemoProves(memo))
    image.delete()
    assertFalse("removed", iosAppImageMemoProves(memo))
  }

  @Test fun `the memo answers what a spawn named, drops what no longer proves itself, and turns off`() {
    val image = installed("A")
    assertNull("nothing remembered yet", iosAppImageMemoOrNull("U", "b"))
    keepIosAppImageMemo("U", "b", image)
    assertEquals(image, iosAppImageMemoOrNull("U", "b")?.image)
    assertNull("another simulator or app is another key", iosAppImageMemoOrNull("V", "b"))
    assertNull("a failed proof drops it", iosAppImageMemoOrNull("U", "b") { false })
    assertNull("and it stays dropped", iosAppImageMemoOrNull("U", "b"))
    System.setProperty("hotswan.test.iosAppImageMemo", "false")
    keepIosAppImageMemo("U", "b", image)
    assertNull("the kill switch reads and writes nothing", iosAppImageMemoOrNull("U", "b"))
    System.clearProperty("hotswan.test.iosAppImageMemo")
    assertNull(iosAppImageMemoOrNull("U", "b"))
  }
}
