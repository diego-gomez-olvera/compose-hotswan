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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The registrar registers no composable exit for a member `@Composable`, read off the artifact.
 *
 * This is the adapter-side half of the producer's `(2·F)` gate
 * (`ProducerSkipReasonCode.MEMBER_COMPOSABLE_CALLEE`). An op-stream's `OP_INVOKE_COMPOSABLE` carries a
 * callee id and nothing else; the runtime resolves it through the generated exit registrar, whose invoker
 * is a receiverless static call. A callee with a dispatch receiver therefore has no registration, and a
 * stream that names one is false-covered: pushed on every reload, rejected on every reload, reported as a
 * reload the screen never performs.
 *
 * Once a member `@Composable` is a producer subject, a member whose body calls a sibling member would emit
 * exactly such an id. The producer refuses that body, and this file checks the refusal against the generated
 * registrar rather than against a reading of its source.
 *
 * The assertion is on the constant pool of the generated registrar class, not on a log line: the
 * "N composable EXIT(s)" line is a count and cannot say which callee registered, while the baked
 * `IrConst<Int>` is the id the device will look up. `demo.Leaf`'s id is the positive control; without it the
 * absence assertion would pass on any class file at all.
 */
class MemberComposableExitAbsenceTest {

  @get:Rule val tmp = TemporaryFolder()

  /**
   * `Obj.CallsSibling` calls `Obj.CallsTopLevel` (a member callee); `Obj.CallsTopLevel` calls `Leaf` (a
   * top-level one). Both members are final and neither reads `this` beyond the object dispatch the adapter
   * rewrites, so both are adapter subjects, which makes the missing exit the only difference.
   */
  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable

    @Composable fun Leaf(tag: String) { }

    object Obj {
      @Composable fun CallsSibling(tag: String) { CallsTopLevel(tag) }
      @Composable fun CallsTopLevel(tag: String) { Leaf(tag) }
    }
  """

  @Test fun `a member composable callee gets no EXIT registration while a top-level one does`() {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("member-exit"),
      moduleName = "memberexit",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to fixture),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)

    // Both members are adapter subjects, so a producer that covered `CallsSibling` would clear the
    // `covered ∧ adapterEligible` gate and the push would go out.
    val subjects = File(r.moduleBuildDir, AdapterSubjectsManifestWriter.RELATIVE_PATH).readText()
    assertTrue(
      "`demo.Obj.CallsSibling(kotlin.String)` must be an adapter subject, or this test proves nothing " +
        "about a reachable push. Subjects were:\n$subjects",
      "\"demo.Obj.CallsSibling(kotlin.String)\"" in subjects,
    )

    val registrar = registrarBytes(r)
    assertTrue(
      "positive control: the TOP-LEVEL callee `demo.Leaf(kotlin.String)` MUST be registered — without it " +
        "the absence assertion below would hold for an empty class file. Census was: ${r.registrarCensusLine}",
      constantPoolHasInt(registrar, "demo.Leaf(kotlin.String)".hashCode()),
    )
    assertFalse(
      "`demo.Obj.CallsTopLevel(kotlin.String)` must NOT be registered as an EXIT: the invoker is a " +
        "receiverless static call and this callee has a dispatch receiver. This absence is exactly why " +
        "`OpStreamProducer`'s (2·F) gate refuses a member callee — a stream naming this id installs " +
        "against nothing. Census was: ${r.registrarCensusLine}",
      constantPoolHasInt(registrar, "demo.Obj.CallsTopLevel(kotlin.String)".hashCode()),
    )
  }

  // ── harness ──────────────────────────────────────────────────────────────────────────────────────────

  /** The bytes of the generated exit registrar's file class, found by internal name among the emitted set. */
  private fun registrarBytes(r: RealComposeK2Compiler.Result): ByteArray {
    val name = r.emittedClassInternalNames().singleOrNull {
      it.substringAfterLast('/').startsWith("HotSwanGeneratedExitRegistrar") && it.endsWith("Kt")
    } ?: error(
      "no generated EXIT registrar class was emitted — the pass did not run, so nothing here is " +
        "measurable. Emitted: ${r.emittedClassInternalNames()}",
    )
    return r.bytesOf(name) ?: error("could not read $name")
  }

  /**
   * `true` iff [bytes] carries [value] as a `CONSTANT_Integer` (tag `0x03`) constant-pool entry, the shape
   * an `IrConst<Int>` baked into the registrar body takes. A raw scan rather than an ASM parse because this
   * module's test classpath has no bytecode library on this path, and the two-sided assertion (a control
   * that must be found, a subject that must not) makes a stray coincidental match visible rather than silent.
   */
  private fun constantPoolHasInt(bytes: ByteArray, value: Int): Boolean {
    val b0 = (value ushr 24).toByte()
    val b1 = (value ushr 16).toByte()
    val b2 = (value ushr 8).toByte()
    val b3 = value.toByte()
    for (i in 0 until bytes.size - 4) {
      if (bytes[i] == 0x03.toByte() &&
        bytes[i + 1] == b0 && bytes[i + 2] == b1 && bytes[i + 3] == b2 && bytes[i + 4] == b3
      ) {
        return true
      }
    }
    return false
  }
}
