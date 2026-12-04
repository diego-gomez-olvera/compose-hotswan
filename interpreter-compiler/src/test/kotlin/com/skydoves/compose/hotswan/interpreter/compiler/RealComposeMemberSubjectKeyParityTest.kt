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
package com.skydoves.compose.hotswan.interpreter.compiler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Adapter half of member subject keys: the member key the producer mints is the one this module registers.
 *
 * `:interpreter-compiler-pre`'s manifest walk descends into classes, so a `@Composable` declared in a class,
 * an `object`, a `companion object` or a nested class is a producer subject with an op-stream. An op-stream is
 * installed by funKey. If the producer's key string differs from the one this module writes into
 * `op-stream-adapter-subjects.json` (the file the iOS gate intersects with the producer's `covered` set, and
 * the file that stands next to the `HotSwanBlocks.blockFor` site the stream is installed at), the
 * intersection empties and every member edit silently falls back, or (with a hash collision) lands on the
 * wrong body.
 *
 * The two halves are separate compiler plugins on separate classpaths; this module's test source set has no
 * dependency on `:interpreter-compiler-pre` and cannot call `OpStreamProducer.stableKey`. So the fixture and
 * the expected keys are one literal ([MemberSubjectKeyOracle], byte-identical to the producer side's
 * `MemberSubjectKeyMirror` and held to it on disk by [MemberSubjectKeyCrossBuildParityTest]), and each module
 * asserts its own production output against its own copy. A drift on either side then fails on exactly that
 * side, which a per-module fixture could never manage: each suite would check its own copy, both would stay
 * green, and the two halves would still disagree.
 *
 * A member's dispatch receiver is deliberately absent from the signature (its `fqName` already carries the
 * declaring class, see [hotswanReceiverParams]), so the golden is `demo.Card.Content(kotlin.String)` and not
 * `demo.Card.Content(demo.Card,kotlin.String)`. Widening either side's receiver filter is the specific drift
 * this file exists to catch.
 */
class RealComposeMemberSubjectKeyParityTest {

  @get:Rule val tmp = TemporaryFolder()

  /**
   * Every golden member key must be published as an adapter subject, verbatim.
   *
   * Non-vacuity has two guards: the top-level control must be published too (so the assertion cannot pass
   * on an empty file), and the exclusion sidecar is printed on failure so a decline is legible as a decline
   * rather than as an absence.
   */
  @Test fun `every member shape the producer keys is published as an adapter subject under the same string`() {
    val r = compile("member-keys")
    val subjects = subjectsOf(r)

    for (key in MemberSubjectKeyOracle.GOLDEN_MEMBER_KEYS) {
      assertTrue(
        "`$key` must be an adapter subject: the producer files this member's op-stream under exactly this " +
          "string, and a stream whose key no `blockFor` site publishes is install-rejected on device and " +
          "reported as a successful reload. Subjects were:\n$subjects\nDeclines were:\n${exclusionsOf(r)}",
        "\"$key\"" in subjects,
      )
    }
    assertTrue(
      "…and the TOP-LEVEL control must be published too, or the file is simply empty and every assertion " +
        "above passed for the wrong reason. Subjects were:\n$subjects",
      "\"${MemberSubjectKeyOracle.GOLDEN_TOP_LEVEL_KEY}\"" in subjects,
    )
  }

  /**
   * The funKey ints, pinned. The key string is what a human reads; the `hashCode()` is what the device
   * installs by, so a change to the hashing side of the formula has to fail here too.
   */
  @Test fun `the pinned funKeys are the golden strings' hashCodes`() {
    assertEquals(
      "the oracle's two literals must agree with each other, or a formula drift can hide behind an edited " +
        "string",
      MemberSubjectKeyOracle.GOLDEN_MEMBER_KEYS.map { it.hashCode() },
      MemberSubjectKeyOracle.GOLDEN_MEMBER_FUN_KEYS,
    )
  }

  // ── harness ──────────────────────────────────────────────────────────────────────────────────────────

  private fun compile(dir: String): RealComposeK2Compiler.Result {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(dir),
      moduleName = "memberkey${dir.replace("-", "")}",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to MemberSubjectKeyOracle.FIXTURE),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return r
  }

  private fun subjectsOf(r: RealComposeK2Compiler.Result): String =
    File(r.moduleBuildDir, AdapterSubjectsManifestWriter.RELATIVE_PATH)
      .takeIf { it.isFile }?.readText() ?: ""

  private fun exclusionsOf(r: RealComposeK2Compiler.Result): String =
    File(r.moduleBuildDir, AdapterSubjectsManifestWriter.EXCLUSIONS_RELATIVE_PATH)
      .takeIf { it.isFile }?.readText() ?: ""
}
