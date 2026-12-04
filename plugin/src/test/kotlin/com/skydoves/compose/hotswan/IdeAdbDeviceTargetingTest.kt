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
package com.skydoves.compose.hotswan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * **The IDE's own `adb` must name the device too, and the one failure it cannot avoid must carry the
 * remedy the user can actually act on.**
 *
 * The Gradle side's `adb` spawns are serial-qualified, and the IDE exports `ANDROID_SERIAL` for them
 * ([gradleAndroidSerialOrNull]). The IDE's own `adb` spawns (`adbForward`, `performAppRestart`) must not
 * fall back to a bare `adb` (`listOf<String?>(null)`) whenever nothing is selected, because with a phone
 * beside an emulator:
 *  - `adb forward` exits 1 with *"more than one device/emulator"*, so the forward never happens and the
 *    push that follows dies on a connect error whose own remedy tells the user to check that very
 *    forward;
 *  - `am force-stop` / `monkey` on a `RESTART_REQUIRED` do the same, i.e. the restart silently does
 *    nothing.
 *
 * Two rules, both pinned here:
 *  1. **the fallback is [gradleAndroidSerialOrNull]**, the decision the service already makes for
 *     Gradle, so the IDE's forward and the build it launches cannot disagree about which device they
 *     mean. For 0 and 2+ devices it returns `null`, i.e. a bare `adb`; the 1-device case is named rather
 *     than implied.
 *  2. **[adbAmbiguousDeviceRemedyOrEmpty]** attaches the remedy only when adb's own text says the
 *     devices were ambiguous. That gating is the whole point: a remedy printed for a cause that is not
 *     there is its own defect.
 */
class IdeAdbDeviceTargetingTest {

  // ── the remedy fires only on the cause it names ────────────────────────────────────────────────

  @Test fun `adb's own ambiguity complaint gets the remedy`() {
    val out = adbAmbiguousDeviceRemedyOrEmpty("adb: more than one device/emulator")
    assertTrue("must not be silent on the one case it exists for: '$out'", out.isNotEmpty())
    assertTrue("names the lever the IDE user actually has: $out", out.contains("HotSwan tool window"))
    assertTrue("names the alternative: $out", out.contains("detach"))
  }

  @Test fun `the older adb spelling is matched too`() {
    // adb has shipped both "more than one device/emulator" and "more than one device and emulator".
    assertTrue(adbAmbiguousDeviceRemedyOrEmpty("error: more than one device and emulator").isNotEmpty())
    assertTrue(adbAmbiguousDeviceRemedyOrEmpty("MORE THAN ONE DEVICE").isNotEmpty())
  }

  /**
   * The plus-only half. Every other `adb` failure must read exactly as without this remedy: a remedy
   * about device selection printed over "device offline" or "device not found" sends the user to change
   * the one thing that was already right.
   */
  @Test fun `no other adb failure gains a device-selection remedy`() {
    for (other in listOf(
      "error: device offline",
      "error: no devices/emulators found",
      "error: device '(null)' not found",
      "adb: error: failed to get feature set: device unauthorized",
      "cannot bind listener: cannot bind to 127.0.0.1:8601",
      "",
    )) {
      assertEquals("must stay byte-identical for: '$other'", "", adbAmbiguousDeviceRemedyOrEmpty(other))
    }
  }

  // ── the wiring, which is what actually rots ────────────────────────────────────────────────────

  /**
   * A source-policy scan, in the style of `DurableLogContractTest`: what fails here is not a branch
   * but a deletion. One `listOf<String?>(null)` restored in either spot and the IDE is back to a
   * bare `adb` with no test going red: the change is invisible to every behavioural test, because
   * spawning `adb` at all is what the unit suite cannot do.
   */
  @Test fun `neither adb caller may fall back to an unqualified adb`() {
    // Scoped to the two functions that matter. `detectForegroundPackage` keeps one deliberate
    // `listOf<String?>(null)` for the `online.isEmpty()` last-ditch case (adb listed nothing, so
    // there is no serial to name); it already refuses to guess for 2+, and a blanket file scan
    // would have to be relaxed to tolerate it, which is how a policy test rots into a formality.
    val code = hotReloadServiceSource()
    for (fn in listOf("private fun adbForward(", "private fun performAppRestart(")) {
      val body = functionBody(code, fn)
      assertFalse(
        "an unqualified `adb` fallback is back in `$fn` — with two devices attached it exits 1 and " +
          "the forward/restart silently does not happen. Use " +
          "`gradleAndroidSerialOrNull(selected, online)`, which returns null only where naming a " +
          "device would be a guess.",
        body.contains("listOf<String?>(null)"),
      )
      assertTrue(
        "`$fn` must route its serial fallback through the same decision the exported " +
          "ANDROID_SERIAL uses, or the IDE's own adb and the Gradle build it launches can target " +
          "different devices",
        body.contains("gradleAndroidSerialOrNull("),
      )
    }
  }

  /** Guards the guard: a scan that silently found no source would pass for free. */
  @Test fun `the remedy is attached at every adb failure log`() {
    val code = hotReloadServiceSource()
    assertTrue(
      "expected the remedy on both the forward and the restart failure lines",
      Regex("""adbAmbiguousDeviceRemedyOrEmpty\(out\)""").findAll(code).count() >= 2,
    )
    assertFalse("source not found / empty", code.isBlank())
  }

  private companion object {
    const val SERVICE_SOURCE_REL = "src/main/kotlin/com/skydoves/compose/hotswan/HotReloadService.kt"

    /** Same up-walk + comment strip the Gradle-side policy tests use. Hard-fails when not found. */
    fun hotReloadServiceSource(): String {
      var dir: File? = File(System.getProperty("user.dir")).absoluteFile
      while (dir != null) {
        val direct = File(dir, SERVICE_SOURCE_REL)
        if (direct.isFile) return stripComments(direct.readText())
        val nested = File(dir, "plugin/$SERVICE_SOURCE_REL")
        if (nested.isFile) return stripComments(nested.readText())
        dir = dir.parentFile
      }
      fail("HotReloadService.kt not found from user.dir=${System.getProperty("user.dir")}")
      error("unreachable")
    }

    /**
     * The (comment-stripped) source of one function, from its signature to the brace that closes it.
     * Hard-fails when the name is not found, so a rename cannot turn this into a vacuous pass.
     */
    fun functionBody(code: String, signature: String): String {
      val at = code.indexOf(signature)
      assertTrue("`$signature` not found in HotReloadService.kt — did it get renamed?", at >= 0)
      var depth = 0
      var i = code.indexOf('{', at)
      assertTrue("no body brace after `$signature`", i >= 0)
      val start = i
      while (i < code.length) {
        when (code[i]) {
          '{' -> depth++
          '}' -> if (--depth == 0) return code.substring(start, i + 1)
        }
        i++
      }
      fail("unbalanced braces after `$signature`")
      error("unreachable")
    }

    /** KDoc above both call sites quotes `listOf<String?>(null)`; without this the scan trips on prose. */
    fun stripComments(src: String): String = src.lineSequence()
      .filterNot { val t = it.trim(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
      .joinToString("\n")
  }
}
