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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.IOS_DYNAMIC_CACHE_ROOT_DIR
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosReloadFrameworkSharedWorldArgs
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosSharedWorldReloadEnabled
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The shared-world reload link: the argument, and the switch that withholds it.
 *
 * The delta tier is superseded for the rest of a process's life by its first full leg, because the
 * delivered reload framework is a second Kotlin world carrying its own `HotSwanBlocks`. The change
 * that could lift that is a link change on this side: the reload framework reading the same `deps/`
 * caches a delta binds into.
 *
 * Every assertion here is on the `konanc` argv, which is what [IosKonanInvocation] exists to make
 * assertable without a Kotlin/Native toolchain. Whether `konanc` accepts the combination, and whether
 * the resulting image loads and renders, needs a real link and a simulator; these tests pin only the
 * argument and the gate, and are not evidence that the shared-world path works.
 */
class IosSharedWorldReloadTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  private val cacheRoot get() = File(tmp.root, "$IOS_DYNAMIC_CACHE_ROOT_DIR/iosSimulatorArm64")

  /**
   * `deps/` alone, which is the whole point: the two existing purposes each name a second directory
   * and each would be wrong here.
   *
   *  - [IosCachePurpose.LINK] is `app/` then `deps/`. This link keeps KGP's `-Xinclude` of the app
   *    module, so naming `app/` too would put that module on the path twice.
   *  - [IosCachePurpose.RELOAD] is `reload/` then `deps/`, and a purpose's first directory is the
   *    write target. This link must produce no cache at all.
   *
   * Asserted as equality against the whole list rather than as "contains deps", so borrowing either
   * purpose turns this red instead of quietly passing with an extra entry.
   */
  @Test
  fun `the reload framework reads deps and names no other cache directory`() {
    val layout = IosDynamicCacheLayout(cacheRoot)
    assertEquals(
      listOf("-Xcache-directory=${File(cacheRoot, "deps").path}"),
      IosKonanInvocation.reloadFrameworkExtraArguments(layout),
    )
    // The two wrong answers, spelled out, so the assertion above is known to discriminate rather
    // than to be one that would agree with whatever it was handed.
    assertEquals(
      listOf(
        "-Xcache-directory=${File(cacheRoot, "app").path}",
        "-Xcache-directory=${File(cacheRoot, "deps").path}",
      ),
      layout.cacheDirectoryArgs(IosCachePurpose.LINK),
    )
    assertEquals(
      listOf(
        "-Xcache-directory=${File(cacheRoot, "reload").path}",
        "-Xcache-directory=${File(cacheRoot, "deps").path}",
      ),
      layout.cacheDirectoryArgs(IosCachePurpose.RELOAD),
    )
  }

  /**
   * A borrowed-deps view (a leaf module building its delta inside the app module's topology) stands
   * in for `deps/` on every path the layout composes, so it has to stand in here too. A reload
   * framework that read the lender's real `deps/` while the delta bound into the view would be two
   * worlds again, which is the exact failure this argument exists to remove.
   */
  @Test
  fun `a borrowed deps view is what the reload framework reads`() {
    val view = File(tmp.root, "borrowed-view")
    val layout = IosDynamicCacheLayout(cacheRoot, depsView = view)
    assertEquals(
      listOf("-Xcache-directory=${view.path}"),
      IosKonanInvocation.reloadFrameworkExtraArguments(layout),
    )
  }

  /**
   * The kill switch, and its default.
   *
   * Unlike every neighbouring iOS gate this one is opt-in, because the path it guards is unfinished
   * in a way that fails silently: a shared registry hands the swapped-in image the previous world's
   * installed bodies, and nothing clears them yet. Unset, empty or unrecognised must mean off.
   */
  @Test
  fun `the shared-world switch is off unless it is deliberately turned on`() {
    assertFalse("unset means OFF", iosSharedWorldReloadEnabled(null))
    assertFalse("empty means OFF", iosSharedWorldReloadEnabled(""))
    assertFalse("blank means OFF", iosSharedWorldReloadEnabled("   "))
    assertFalse("an unrecognised value means OFF", iosSharedWorldReloadEnabled("maybe"))
    assertFalse("and so does the word that closes the other gates", iosSharedWorldReloadEnabled("false"))

    assertTrue(iosSharedWorldReloadEnabled("true"))
    assertTrue(iosSharedWorldReloadEnabled("1"))
    assertTrue(iosSharedWorldReloadEnabled("yes"))
    assertTrue(iosSharedWorldReloadEnabled("on"))
    assertTrue("case is ignored", iosSharedWorldReloadEnabled("TRUE"))
    assertTrue("surrounding whitespace is ignored", iosSharedWorldReloadEnabled("  on  "))
  }

  /**
   * Off must leave the reload link byte-identical, and this is the assertion that says so.
   *
   * The switch's whole effect on the reload link is the list returned here, so "off changes nothing"
   * is "off returns an empty list", and that needs no toolchain to settle. Asserting on the composed
   * function rather than on the gate alone is deliberate: a call site that branched around the `+=`
   * itself would leave nothing for a test to hold, and deleting the gate would survive the suite.
   */
  @Test
  fun `the switch off contributes no argument at all`() {
    for (off in listOf(null, "", "   ", "false", "0", "no", "off", "maybe")) {
      assertEquals(
        "with the switch at '${off ?: "unset"}' the reload link must be byte-identical to a link without it",
        emptyList<String>(),
        iosReloadFrameworkSharedWorldArgs(off, cacheRoot, dynamicCacheGateOpen = true),
      )
    }
  }

  /** On contributes exactly the one argument, and it is the `deps/` one. */
  @Test
  fun `the switch on contributes exactly the deps cache directory`() {
    assertEquals(
      listOf("-Xcache-directory=${File(cacheRoot, "deps").path}"),
      iosReloadFrameworkSharedWorldArgs("true", cacheRoot, dynamicCacheGateOpen = true),
    )
  }

  /**
   * `deps/` only exists because the dynamic-cache leg built it.
   *
   * With `-PhotswanIosDynamicCache=false` nothing ever creates that tree, so a shared-world link
   * would name a `-Xcache-directory` for a directory that was never built. The two conditions are
   * independent and both are required: turning the internal knob on must not be able to break a link
   * for someone who deliberately switched the topology off.
   */
  @Test
  fun `the dynamic-cache leg being off withholds the argument however the switch is set`() {
    for (on in listOf("true", "1", "yes", "on", "TRUE")) {
      assertEquals(
        "the switch at '$on' must still contribute nothing while the topology that builds deps/ is off",
        emptyList<String>(),
        iosReloadFrameworkSharedWorldArgs(on, cacheRoot, dynamicCacheGateOpen = false),
      )
    }
    // ...and the gate alone does not turn it on either: both, or nothing.
    assertEquals(
      emptyList<String>(),
      iosReloadFrameworkSharedWorldArgs(null, cacheRoot, dynamicCacheGateOpen = true),
    )
  }

  /**
   * The call site, pinned: a correct pure function that nothing calls is the failure mode above it.
   *
   * Same technique `IosDynamicCacheWiringTest` uses on the dynamic-cache gate: every assertion above
   * pins what the gate computes, and none of them would notice the reload binary getting the argument
   * some other way, or getting it unconditionally.
   */
  @Test
  fun `the reload binary gets the argument only through the gated function`() {
    val body = functionBody(pluginCode(), "private fun registerIosReloadForTarget")
    assertTrue(
      "the reload binary must take its shared-world argument from the gated composition",
      body.contains("binary.freeCompilerArgs += iosReloadFrameworkSharedWorldArgs("),
    )
    assertTrue(
      "…reading the switch it is gated on",
      body.contains("rawProperty = System.getProperty(PROP_IOS_SHARED_WORLD_RELOAD)"),
    )
    assertTrue(
      "…and asking the dynamic-cache gate whether deps/ was ever built",
      body.contains("dynamicCacheGateOpen = iosDynamicCacheGateOpen("),
    )
    // A second caller is a second door, and the off graph would then depend on whoever added it
    // having thought about the switch. Two mentions repo-wide: this call and the declaration.
    assertEquals(
      "the gated composition must have exactly one caller",
      2,
      Regex(Regex.escape("iosReloadFrameworkSharedWorldArgs(")).findAll(pluginCode()).count(),
    )
  }

  /**
   * One derivation of the cache root, because the two readers sit far apart in the plugin.
   *
   * The reload binary and the dynamic-cache leg must resolve the same `deps/`, or the framework would
   * read caches no delta ever binds into while looking applied. Pinned as a literal count rather than
   * by comparing two expressions, because the way this drifts is someone spelling the path inline again.
   *
   * Counted as a bare substring, not as a quoted literal: an inline re-spelling looks like
   * `"hotswan-ios-dyncache/$targetName"`, whose closing quote is nowhere near the name.
   */
  @Test
  fun `the dynamic-cache root is spelled exactly once`() {
    assertEquals(
      "`hotswan-ios-dyncache` must appear only in IOS_DYNAMIC_CACHE_ROOT_DIR — every reader derives " +
        "it from there, or the reload link and the delta can point at different deps/",
      1,
      Regex(Regex.escape(IOS_DYNAMIC_CACHE_ROOT_DIR)).findAll(pluginCode()).count(),
    )
    assertEquals("hotswan-ios-dyncache", IOS_DYNAMIC_CACHE_ROOT_DIR)
  }

  // ── Source-reading helpers, mirroring IosDynamicCacheWiringTest's ───────────────────────────────

  /** The plugin source with comment lines stripped, so a `contains` cannot match prose. */
  private fun pluginCode(): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var source: File? = null
    while (dir != null && source == null) {
      source = File(dir, PLUGIN_SOURCE_REL).takeIf { it.isFile }
        ?: File(dir, "interpreter-compiler-gradle/$PLUGIN_SOURCE_REL").takeIf { it.isFile }
      dir = dir.parentFile
    }
    assertTrue(
      "InterpreterCompilerGradlePlugin.kt not found from user.dir=${System.getProperty("user.dir")}",
      source != null,
    )
    return buildString {
      for (raw in source!!.readLines()) {
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
        val slash = raw.indexOf("//")
        append(if (slash > 0 && raw.take(slash).count { it == '"' } % 2 == 0) raw.take(slash) else raw)
        append('\n')
      }
    }
  }

  private fun functionBody(code: String, signature: String): String {
    val from = code.indexOf(signature)
    assertTrue("`$signature` must still exist — did it get renamed?", from > 0)
    val to = Regex("""\n  (?:@|private |internal |public |fun |val |var |companion )""")
      .find(code, from + signature.length)?.range?.first ?: code.length
    return code.substring(from, to).replace(Regex("""\s+"""), " ")
  }

  private companion object {
    const val PLUGIN_SOURCE_REL =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/" +
        "InterpreterCompilerGradlePlugin.kt"
  }
}
