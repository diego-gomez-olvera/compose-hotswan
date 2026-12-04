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

import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * **A delta drops the literal-overlay keys of the bodies it installs.**
 *
 * The overlay beats a compiled default, which is the point of a literal patch, so a patch made before a structural
 * edit would otherwise shadow the recompiled body's new default for the rest of the process, and the delta would
 * report green over the previous value. The delta's entry tells the iOS runtime exactly which keys the installed
 * bodies read, as the Android runtime learns them by scanning a pushed class.
 *
 * Driven by running the compiled entry against a recording `Interpreter`, with the expected keys derived from the
 * fixture's own text (the character offset of each literal's opening quote, which is what the wrap pass stamps).
 */
class RealComposeDeltaLiteralOverlayTest {

  @get:Rule val tmp = TemporaryFolder()

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable

    object Sink {
      @JvmField var body: String = ""
      @JvmField var slot: String = ""
      @JvmField var held: String = ""
    }

    @Composable fun Slot(content: @Composable () -> Unit) { content() }

    @Composable fun Plain() { Sink.body = "PLAIN_TEXT" }

    @Composable fun Slotted(seed: Int) {
      // CAPTURE-FREE: Compose hoists this lambda, and the delta carries its own copy of it as an entry local.
      Slot(content = { Sink.slot = "SLOT_TEXT" })
    }

    @Composable fun Held() { Sink.held = "HELD_TEXT" }
  """

  private val source = fixture.trimIndent()

  private fun keyOf(literal: String): String {
    val at = source.indexOf("\"$literal\"")
    check(at >= 0) { "$literal is not in the fixture" }
    return "Screen.kt:$at"
  }

  private val recordingInterpreter = """
    package com.skydoves.compose.hotswan.interpreter.runtime

    object Interpreter {
      @JvmField val drops: ArrayList<String> = ArrayList()
      fun literalString(key: String, default: String): String = default
      fun literalInt(key: String, default: Int): Int = default
      fun literalLong(key: String, default: Long): Long = default
      fun literalFloat(key: String, default: Float): Float = default
      fun literalDouble(key: String, default: Double): Double = default
      fun dropLiteralOverlayKeys(keys: String): Int { drops.add(keys); return 0 }
    }
  """

  /** The shipped runtime can refuse a body at install; the shared stub refuses only above the arity ceiling. */
  private val refusingRuntime: Map<String, String> = RealComposeK2Compiler.hotswanRuntimeStub.mapValues { (_, text) ->
    text
      .replace("object HotSwanBlocks {", "object HotSwanBlocks {\n  @JvmField val refusedKeys: HashSet<Int> = HashSet()")
      .replace("if (valueParamCount > 18) return false", "if (valueParamCount > 18 || key in refusedKeys) return false")
  }

  private val decls = listOf("demo.Plain()", "demo.Slotted(kotlin.Int)", "demo.Held()")

  private fun compile(
    name: String,
    interpreter: String,
    literalPatching: Boolean,
    killSwitch: Boolean = false,
  ): RealComposeK2Compiler.Result {
    check(refusingRuntime.values.any { "refusedKeys" in it && "key in refusedKeys" in it }) { "the stub patch did not apply" }
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(name),
      moduleName = "overlay$name",
      sources = refusingRuntime + ("Interpreter.kt" to interpreter) + ("Screen.kt" to fixture),
      hotswanPluginOptions = listOfNotNull(
        "reloadAdapterBlanket=true",
        "literalPatching=true".takeIf { literalPatching },
        "deltaLiteralOverlayDrop=false".takeIf { killSwitch },
        "deltaInstallDecls=${decls.joinToString(";")}",
      ),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${r.messages}", r.exitOk)
    return r
  }

  /** Runs the entry with `Held` refused, and returns what it installed and what it dropped. */
  private fun run(r: RealComposeK2Compiler.Result, recording: Boolean = true): Pair<Int, List<String>?> {
    val loader = RealComposeK2Compiler.classLoaderFor(r)
    val blocks = loader.loadClass("com.skydoves.compose.hotswan.reload.HotSwanBlocks").getField("INSTANCE").get(null)
    @Suppress("UNCHECKED_CAST")
    (blocks.javaClass.getField("refusedKeys").get(blocks) as HashSet<Int>).add("demo.Held()".hashCode())
    val entryClass = r.emittedClassInternalNames().first { it.startsWith(DELTA_PKG_INTERNAL) }
    val method = loader.loadClass(entryClass.replace('/', '.')).getDeclaredMethod(ENTRY_FN_NAME)
    method.isAccessible = true
    val installed = method.invoke(null) as Int
    if (!recording) return installed to null
    val interpreter = loader.loadClass(INTERPRETER_FQN).getField("INSTANCE").get(null)
    @Suppress("UNCHECKED_CAST")
    return installed to (interpreter.javaClass.getField("drops").get(interpreter) as ArrayList<String>).toList()
  }

  private fun dropCallsIn(r: RealComposeK2Compiler.Result): Int {
    val entryClass = r.emittedClassInternalNames().first { it.startsWith(DELTA_PKG_INTERNAL) }
    val node = ClassNode().also { ClassReader(requireNotNull(r.bytesOf(entryClass))).accept(it, ClassReader.SKIP_FRAMES) }
    return node.methods.first { it.name == ENTRY_FN_NAME }.instructions.toArray()
      .count { it is MethodInsnNode && it.owner == INTERPRETER_INTERNAL && it.name == "dropLiteralOverlayKeys" }
  }

  @Test fun `each installed body drops exactly the keys it reads, a hoisted slot's included, and a refused one none`() {
    val r = compile("drops", recordingInterpreter, literalPatching = true)
    val (installed, drops) = run(r)
    assertEquals("Held was refused at install", 2, installed)
    assertEquals(
      "one drop per INSTALLED body, in install order, each naming the keys that body reads: the slot's literal lives " +
        "in a hoisted lambda the delta carries as an entry local; Held's compiled body still runs, so its patch stays",
      listOf(keyOf("PLAIN_TEXT"), keyOf("SLOT_TEXT")),
      drops,
    )
    assertEquals("emitted for all three bodies, run for the two installed", 3, dropCallsIn(r))
  }

  @Test fun `with literal patching off there is nothing to drop, and nothing is emitted`() {
    val r = compile("nowrap", recordingInterpreter, literalPatching = false)
    val (installed, drops) = run(r)
    assertEquals(2, installed)
    assertEquals(emptyList<String>(), drops)
    assertEquals(0, dropCallsIn(r))
  }

  @Test fun `the kill switch emits the entry exactly as before the drop existed`() {
    // The A/B knob: the same compile with `-PhotswanIosDeltaLiteralOverlayDrop=false` on the Gradle side.
    val r = compile("killed", recordingInterpreter, literalPatching = true, killSwitch = true)
    val (installed, drops) = run(r)
    assertEquals(2, installed)
    assertEquals(emptyList<String>(), drops)
    assertEquals(0, dropCallsIn(r))
  }

  @Test fun `an older runtime without the drop still gets a working delta`() {
    val older = recordingInterpreter.replace("      fun dropLiteralOverlayKeys(keys: String): Int { drops.add(keys); return 0 }\n", "")
    check("dropLiteralOverlayKeys" !in older)
    val r = compile("older", older, literalPatching = true)
    assertEquals(2, run(r).first)
    assertEquals(0, dropCallsIn(r))
  }

  private companion object {
    const val ENTRY_FN_NAME = "hotswanInstallDeltaV1"
    const val DELTA_PKG_INTERNAL = "com/skydoves/compose/hotswan/reload/delta/"
    const val INTERPRETER_FQN = "com.skydoves.compose.hotswan.interpreter.runtime.Interpreter"
    const val INTERPRETER_INTERNAL = "com/skydoves/compose/hotswan/interpreter/runtime/Interpreter"
  }
}
