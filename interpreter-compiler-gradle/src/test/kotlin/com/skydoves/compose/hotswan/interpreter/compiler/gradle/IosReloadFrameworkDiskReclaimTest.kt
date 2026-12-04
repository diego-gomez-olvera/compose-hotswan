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
import java.io.File

/**
 * **Host-side disk reclaim for iOS reload frameworks.**
 *
 * Every full iOS reload links a fresh, uniquely named framework plus its `.dSYM` (over 100 MB per reload
 * in a large app), and nothing else removes the previous one.
 *
 * Gradle does not clean these up on its own: `KotlinNativeLink` declares the framework's parent directory
 * as its `@OutputDirectory` (`destinationDirectory = binary.outputDirectoryProperty`) and puts the
 * per-reload uniqueness in `outputFile`, which is `@Internal`. Gradle empties a task's output directory
 * before re-execution only for tasks that consume `InputChanges`
 * (`TaskExecution.shouldCleanupOutputsOnNonIncrementalExecution()` is exactly
 * `executionBehavior == INCREMENTAL`), and the link task's `@TaskAction compile()` takes none. So
 * `RemovePreviousOutputsStep` deletes nothing and the bundles accumulate.
 *
 * `registerIosReloadForTarget` gives each reload its own link output directory `<family>/<baseName>/`, so
 * the previous reloads' directories sit outside any task's declared output. That is why
 * [reclaimStaleIosReloadOutputs] may delete them without creating an overlapping output, disturbing the
 * link task's up-to-date check, or changing its cache key.
 *
 * The fail-closed guard is the load-bearing part: if that per-reload directory wiring ever changed, the
 * "family" directory this walks would be `bin/<target>/`, whose siblings are the app's own real build
 * output. It must delete nothing at all in that case.
 */
class IosReloadFrameworkDiskReclaimTest {

  @get:Rule val tmp = TemporaryFolder()

  /** `<family>/<name>/<name>.framework` plus its dSYM: one reload's link output, as KGP lays it down. */
  private fun linkOutput(family: File, name: String): File {
    val dir = File(family, name)
    File(dir, "$name.framework/Headers").mkdirs()
    File(dir, "$name.framework/$name").writeText("mach-o")
    File(dir, "$name.framework.dSYM/Contents").mkdirs()
    return dir
  }

  @Test
  fun `every previous reload's output directory is reclaimed, the current one is kept`() {
    val family = tmp.newFolder("hotswanReloadDebugFramework")
    linkOutput(family, "hotswanreloadmslldsc61")
    linkOutput(family, "hotswanreloadmslldsc62")
    val current = linkOutput(family, "hotswanreloadmslldsc63")

    val removed = reclaimStaleIosReloadOutputs(current, "hotswanreloadmslldsc63")

    assertEquals(
      listOf("hotswanreloadmslldsc61", "hotswanreloadmslldsc62"),
      removed.sorted(),
    )
    assertEquals(listOf("hotswanreloadmslldsc63"), family.list()!!.toList())
    assertTrue(File(current, "hotswanreloadmslldsc63.framework/hotswanreloadmslldsc63").isFile)
  }

  @Test
  fun `a reload is bounded — N reloads leave exactly one directory behind`() {
    val family = tmp.newFolder("hotswanReloadDebugFramework")
    repeat(12) { n ->
      val current = linkOutput(family, "hotswanreload$n")
      reclaimStaleIosReloadOutputs(current, "hotswanreload$n")
      assertEquals("after reload $n", 1, family.list()!!.size)
    }
  }

  @Test
  fun `bundles left directly in the family dir by an older plugin are reclaimed too`() {
    // The older layout: `<family>/<base>.framework` with no per-reload directory. A machine that has run
    // an older HotSwan carries these; the first reload after upgrading must clear them.
    val family = tmp.newFolder("hotswanReloadDebugFramework")
    File(family, "hotswanreload1.framework/Headers").mkdirs()
    File(family, "hotswanreload1.framework.dSYM/Contents").mkdirs()
    File(family, "hotswanreload2.framework/Headers").mkdirs()
    val current = linkOutput(family, "hotswanreloadok1786271142")

    val removed = reclaimStaleIosReloadOutputs(current, "hotswanreloadok1786271142")

    assertEquals(
      listOf("hotswanreload1.framework", "hotswanreload1.framework.dSYM", "hotswanreload2.framework"),
      removed.sorted(),
    )
    assertEquals(listOf("hotswanreloadok1786271142"), family.list()!!.toList())
  }

  @Test
  fun `FAIL-CLOSED — a shared output dir deletes nothing, never the app's own debugFramework`() {
    // The case this guards: `frameworkParentDir` pointing at the shared `hotswanReloadDebugFramework/`.
    // Its parent is then `bin/<target>/`, whose siblings are the app's real build output.
    val bin = tmp.newFolder("iosSimulatorArm64")
    val appOwn = File(bin, "debugFramework/shared.framework/Headers")
    appOwn.mkdirs()
    val shared = File(bin, "hotswanReloadDebugFramework")
    File(shared, "hotswanreload1.framework").mkdirs()

    val removed = reclaimStaleIosReloadOutputs(shared, "hotswanreload1")

    assertTrue("nothing may be deleted", removed.isEmpty())
    assertTrue("the app's own framework must survive", appOwn.isDirectory)
    assertEquals(listOf("hotswanreload1.framework"), shared.list()!!.toList())
  }

  @Test
  fun `FAIL-CLOSED — a blank base name deletes nothing`() {
    val family = tmp.newFolder("hotswanReloadDebugFramework")
    linkOutput(family, "hotswanreload1")
    assertTrue(reclaimStaleIosReloadOutputs(File(family, ""), "").isEmpty())
    assertEquals(listOf("hotswanreload1"), family.list()!!.toList())
  }

  @Test
  fun `an absent or empty family dir is not an error`() {
    val family = tmp.newFolder("hotswanReloadDebugFramework")
    val current = File(family, "hotswanreload1")
    assertTrue(reclaimStaleIosReloadOutputs(current, "hotswanreload1").isEmpty())

    val only = linkOutput(family, "hotswanreload1")
    assertTrue(reclaimStaleIosReloadOutputs(only, "hotswanreload1").isEmpty())
    assertFalse(family.list()!!.isEmpty())
  }
}
