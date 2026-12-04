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
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * **`OpStreamWireTable` is a hand transcription of the Kotlin/Native interpreter's dispatch.**
 *
 * Its own KDoc says every entry is checkable against a `when (op)` branch of the runtime's `Interpreter`,
 * and names both ways a divergence hurts: a wrong width silently desynchronises a stream walk and turns
 * unrelated operands into fabricated findings, and a missing opcode makes the walk decline (every stream
 * declining is a vacuous zero, indistinguishable from a clean bill of health).
 *
 * The two files live in separate Gradle builds, so no compiler ever compares them. This test does it
 * mechanically.
 *
 * ## Why the authority is the `when` branches and not the constants
 *
 * The interpreter declares one more `OP_*` constant than it dispatches on: `OP_FOREACH_NO_GROUP = 0` is
 * not an opcode but the sentinel value of `OP_FOREACH`'s `groupKey` operand meaning "no enclosing group".
 * Comparing constant names would report a phantom gap, and "fixing" it would register a 4-wide shape for
 * opcode 0. Branch labels are the set that actually reaches `shapeAt`, so they are what this compares.
 */
class OpStreamWireTableTranscriptionTest {

  @Test fun `every opcode the KN interpreter dispatches on has a shape on this side`() {
    val kn = knInterpreterSource() ?: return
    val dispatched = dispatchedOpcodes(kn)
    assumeTrue("could not read any dispatch branch — the extraction, not the table, is broken", dispatched.size > 20)

    val known = dispatched.filterNot { OpStreamWireTable.shapeAt(intArrayOf(valueOf(kn, it), 0, 0, 0, 0).toList(), 0) != null }
    // `shapeAt` answers for the two variable-width opcodes in its own body rather than from the map, so
    // asking it, not the map, is what makes this an assertion about the shipped behaviour.
    assertEquals(
      "these opcodes reach the KN dispatch but `OpStreamWireTable` has no shape for them, so every " +
        "stream containing one DECLINES the id-parity walk and reports a comfortable zero: $known",
      emptyList<String>(),
      known,
    )
  }

  @Test fun `no opcode value disagrees across the build boundary`() {
    val kn = knInterpreterSource() ?: return
    val theirs = constantsIn(kn)
    assumeTrue("no OP_* constants found in the KN source", theirs.isNotEmpty())
    val ours = constantsIn(File(wireTablePath()).readText())
    val shared = theirs.keys intersect ours.keys
    assertTrue("the two files share no opcode names at all — the extraction is broken", shared.size > 20)
    val disagreements = shared.filter { theirs[it] != ours[it] }.map { "$it: KN=${theirs[it]} JVM=${ours[it]}" }
    assertEquals(
      "an opcode renumbered on one side of the build boundary makes every JVM copy green while the " +
        "device misreads every stream carrying it",
      emptyList<String>(),
      disagreements,
    )
  }

  private fun valueOf(source: String, name: String): Int =
    constantsIn(source)[name] ?: error("no value for $name")

  private fun constantsIn(source: String): Map<String, Int> =
    Regex("""const val (OP_[A-Z0-9_]+)\s*:\s*Int\s*=\s*(\d+)""").findAll(source)
      .associate { it.groupValues[1] to it.groupValues[2].toInt() }

  /** Opcodes the dispatch actually branches on (see the class KDoc for why this, not the constants). */
  private fun dispatchedOpcodes(source: String): List<String> =
    Regex("""^\s*((?:OP_[A-Z0-9_]+\s*,\s*)*OP_[A-Z0-9_]+)\s*->""", RegexOption.MULTILINE).findAll(source)
      .flatMap { Regex("OP_[A-Z0-9_]+").findAll(it.groupValues[1]).map { m -> m.value } }
      .distinct().toList()

  private fun wireTablePath(): String =
    repoRoot().resolve(
      "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/" +
        "gradle/OpStreamWireTable.kt",
    ).path

  /**
   * The KN interpreter, or `null` when this checkout has no `hotswan-ios/` beside it (the two are
   * separate builds and a consumer may have only one). A missing authority is not a failure; a
   * divergence from it is.
   */
  private fun knInterpreterSource(): String? = repoRoot().resolve(
    "hotswan-ios/interpreter-runtime-compose/src/commonMain/kotlin/com/skydoves/compose/hotswan/reload/" +
      "OpStreamInterpreter.kt",
  ).takeIf { it.isFile }?.readText()

  private fun repoRoot(): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      if (File(dir, "hotswan-ios").isDirectory || File(dir, "interpreter-compiler-gradle").isDirectory) return dir
      dir = dir.parentFile
    }
    error("repository root not found from ${System.getProperty("user.dir")}")
  }
}
