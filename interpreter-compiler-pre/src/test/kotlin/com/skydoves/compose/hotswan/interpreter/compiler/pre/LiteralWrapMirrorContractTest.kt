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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * The producer keys an interpreted body's literals the way `LiteralWrapTransformer` (`:interpreter-compiler`) wraps the
 * compiled body's, and the two cannot share code (this module runs before Compose, that one after). A literal the
 * producer keys and the wrap does not is read through the overlay by an installed stream, so a patch to it counts as
 * applied; inside an effect's block, which never runs again, the screen would stay stale. This reads the wrap's source
 * and fails when the producer's name sets have drifted from it. `OpStreamProducerLiteralReadsGoldenTest` checks the
 * behaviour.
 */
class LiteralWrapMirrorContractTest {

  private companion object {
    const val TRANSFORMER_REL =
      "interpreter-compiler/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/LiteralWrapTransformer.kt"
  }

  private fun transformerSource(): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, TRANSFORMER_REL).takeIf { it.isFile }?.let { return it.readText() }
      dir = dir.parentFile
    }
    fail("$TRANSFORMER_REL not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  private fun namesOf(set: String): Set<String> {
    val block = Regex("""$set:\s*Set<String>\s*=\s*setOf\(([^)]*)\)""").find(transformerSource())?.groupValues?.get(1)
      ?: fail("could not locate $set in $TRANSFORMER_REL").let { error("unreachable") }
    return Regex(""""([^"]+)"""").findAll(block).map { it.groupValues[1] }.toSet()
      .also { assertTrue("the wrap's $set must not be empty", it.isNotEmpty()) }
  }

  @Test fun `the remember-like names match the wrap's`() {
    assertEquals(namesOf("REMEMBER_LIKE_NAMES").sorted(), OpStreamProducer.WRAP_REMEMBER_LIKE_NAMES.sorted())
  }

  @Test fun `the effect names match the wrap's`() {
    // Also the effects the call groups name by their block: an effect whose literals are left to the structural
    // reload must be one that reload restarts.
    assertEquals(namesOf("EFFECT_NAMES").sorted(), OpStreamProducer.EFFECT_CALLEES.sorted())
  }
}
