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
import org.jetbrains.org.objectweb.asm.Type
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.LdcInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A literal key must name the file the literal's text lives in, not the file that reads it.
 *
 * A cheap top-level `val`'s initialiser is inlined at every read site, so a read of `Theme.Accent` from
 * `Screen.kt` becomes a copy of `Theme.kt`'s `Hue(4290L)` inside `ScreenKt.Screen`. The copy is made with
 * `deepCopyWithSymbols()`, which preserves offsets, so its `IrConst.startOffset` is an offset into
 * `Theme.kt`, while `currentFileName` is set only in `visitFile`. Without re-anchoring, the key stamped on
 * that copy would be `"Screen.kt:<offset-in-Theme.kt>"`: a name and an offset from two different files.
 *
 * Both consequences are silent-stale:
 *  - The token edit reaches no reader. The IDE derives keys from the file the user edited, so saving
 *    `Theme.kt` sends `"Theme.kt:<offset>"`; every in-module reader carrying the mis-anchored key keeps the
 *    compiled default, while `applyLiteralPatch` still reports the patch applied.
 *  - Two unrelated literals can share one key. The stamped offset is valid in the declaring file, and the
 *    reading file has characters at that offset too, so one overlay entry can feed both wrapper sites.
 *
 * [LiteralWrapTransformer.currentFileName]/`currentFilePath` are re-anchored to the declaring file for the
 * duration of the inlined rewrite, which also routes the key into the declaring file's manifest, where the
 * IDE looks for it.
 *
 * Kill switch: `-Dhotswan.test.inlinedConstValKeyAnchor=false` disables the re-anchoring, and every
 * assertion below is written so that switch turns it red.
 */
class InlinedConstValKeyAnchorTest {

  @get:Rule val tmp = TemporaryFolder()

  private val overrideProperty = "hotswan.test.inlinedConstValKeyAnchor"

  @After fun clearOverride() { System.clearProperty(overrideProperty) }

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      fun literalInt(key: String, default: Int): Int = default
      fun literalLong(key: String, default: Long): Long = default
      fun literalString(key: String, default: String): String = default
      fun literalFloat(key: String, default: Float): Float = default
      fun literalDouble(key: String, default: Double): Double = default
    }
  """.trimIndent()

  // ── The ordinary theme shape: tokens in one file, read from another ──────

  private val theme = """
    package tokens
    @JvmInline value class Hue(val bits: Long)
    @JvmInline value class Size(val v: Int)
    val Accent: Hue = Hue(4290L)
    val Gap: Size = Size(24)
    fun sink(v: Any?) { }
  """.trimIndent()

  private val screen = """
    package tokens
    import androidx.compose.runtime.Composable
    @Composable fun Screen() {
      sink(Accent)
      sink(Gap)
      sink(7777)
    }
  """.trimIndent()

  private fun compile(name: String, sources: Map<String, String>): RealComposeK2Compiler.Result {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(name),
      moduleName = name,
      sources = mapOf("Interpreter.kt" to interpreterStub) + sources,
      hotswanPluginOptions = listOf("literalPatching=true"),
      jvmTarget = "11",
    )
    assertTrue("the corpus must compile: ${r.errors}", r.exitOk)
    return r
  }

  /**
   * Every `Interpreter.literalXxx` key one class carries, in bytecode order.
   *
   * Read off the instruction stream rather than the constant pool: a pool scan cannot tell which key
   * belongs to which wrapper, and this test is about two wrappers being given one key. Every wrapper
   * argument is a single constant push, so with arity A the key's LDC sits exactly A instructions back; A
   * comes off the descriptor.
   */
  private fun keysIn(result: RealComposeK2Compiler.Result, className: String): List<String> {
    val file = result.classesDir.walkTopDown().first { it.isFile && it.name == className }
    val node = ClassNode().also { ClassReader(file.readBytes()).accept(it, 0) }
    val keys = mutableListOf<String>()
    node.methods.orEmpty().forEach { m ->
      val insns = m.instructions.toArray().filter { it.opcode >= 0 }
      insns.forEachIndexed { i, insn ->
        if (insn is MethodInsnNode &&
          insn.owner == "com/skydoves/compose/hotswan/interpreter/runtime/Interpreter" &&
          insn.name.startsWith("literal")
        ) {
          val arity = Type.getArgumentTypes(insn.desc).size
          (insns.getOrNull(i - arity) as? LdcInsnNode)?.cst?.let { if (it is String) keys += it }
        }
      }
    }
    return keys
  }

  private fun manifest(result: RealComposeK2Compiler.Result, fileName: String): List<String> {
    val dir: File = LiteralKeyManifest.dirFor(result.classesDir)
    val f = dir.listFiles().orEmpty().first { it.name.startsWith("$fileName-") }
    return f.readLines().drop(5).filter { it.isNotBlank() }
  }

  // ── Half 1: the key names the file whose text holds the literal ──────────

  @Test fun `a token read from another file is keyed to the file that DECLARES it`() {
    val r = compile("anchor", mapOf("Theme.kt" to theme, "Screen.kt" to screen))
    val keys = keysIn(r, "ScreenKt.class")

    // The keys the IDE derives when the user edits Theme.kt: offsets into Theme.kt's own text.
    val accent = "Theme.kt:${theme.indexOf("4290L")}"
    val gap = "Theme.kt:${theme.indexOf("Size(24)") + "Size(".length}"
    // ...and the one literal Screen.kt really owns.
    val own = "Screen.kt:${screen.indexOf("7777")}"

    assertEquals(
      "the reading class must carry the DECLARING file's keys for both tokens, and only its own " +
        "literal keyed to itself",
      listOf(accent, gap, own).sorted(),
      keys.sorted(),
    )
  }

  @Test fun `the declaring file's manifest is where the token keys land`() {
    // This is the lookup the IDE performs: it hashes the file the user edited and asks that file's
    // manifest whether the key it derived is backed by a wrapper. A key filed under the reader's manifest
    // can never answer that question.
    val r = compile("manifest", mapOf("Theme.kt" to theme, "Screen.kt" to screen))
    val accent = "Theme.kt:${theme.indexOf("4290L")}"
    val gap = "Theme.kt:${theme.indexOf("Size(24)") + "Size(".length}"
    val own = "Screen.kt:${screen.indexOf("7777")}"

    assertEquals(listOf(gap, accent).sorted(), manifest(r, "Theme.kt").sorted())
    assertEquals(listOf(own), manifest(r, "Screen.kt"))
  }

  @Test fun `a same-file read is still keyed to its own file`() {
    // The positive control: re-anchoring must be a no-op when the reader is the declaring file, or the fix
    // would trade one mis-anchoring for another.
    val sameFile = """
      package tokens
      import androidx.compose.runtime.Composable
      @JvmInline value class Hue(val bits: Long)
      val Accent: Hue = Hue(4290L)
      fun sink(v: Any?) { }
      @Composable fun Only() { sink(Accent); sink(7777) }
    """.trimIndent()
    val r = compile("samefile", mapOf("Only.kt" to sameFile))
    assertTrue(
      "every key in a single-file module must name that file",
      keysIn(r, "OnlyKt.class").isNotEmpty() && keysIn(r, "OnlyKt.class").all { it.startsWith("Only.kt:") },
    )
  }

  // ── Half 2: two unrelated literals must never share one key ──────────────

  @Test fun `a foreign token and the reader's own literal at the same offset get DIFFERENT keys`() {
    // Constructed deliberately: the reader's own `5555L` and the token's `4290L` sit at the identical
    // character offset in their respective files, and both wrap to `literalLong`. Without re-anchoring both
    // wrapper sites in `ScreenKt` carry the one string `"Screen.kt:104"`, so a patch of the reader's own
    // literal silently moves the token too.
    val screenPrefix = "package tokens\n" +
      "import androidx.compose.runtime.Composable\n" +
      "@Composable fun Screen() {\n" +
      "  sink(Accent)\n" +
      "  sink("
    val collidingScreen = screenPrefix + "5555L)\n}\n"
    val head = "package tokens\n" +
      "@JvmInline value class Hue(val bits: Long)\n" +
      "fun sink(v: Any?) { }\n" +
      "val Accent: Hue = Hue("
    val collidingTheme = head + " ".repeat(screenPrefix.length - head.length) + "4290L)\n"

    // The fixture is only a proof if the offsets really coincide.
    assertEquals(collidingTheme.indexOf("4290L"), collidingScreen.indexOf("5555L"))

    val r = compile("collide", mapOf("Theme.kt" to collidingTheme, "Screen.kt" to collidingScreen))
    val keys = keysIn(r, "ScreenKt.class")
    assertEquals("both wrappers must still be present", 2, keys.size)
    assertEquals("two unrelated literals shared one overlay key", 2, keys.toSet().size)
  }

  // ── The switch is the thing doing the work ───────────────────────────────

  @Test fun `with the anchor OFF both halves come back — the mutation arm, kept`() {
    // The same two fixtures, one system property apart. Without this the suite above could pass for an
    // unrelated reason, and a refactor could delete the re-anchoring without turning anything red. Read at
    // call time, so setting it here is enough for the in-process compile below.
    System.setProperty(overrideProperty, "false")

    val r = compile("mutation", mapOf("Theme.kt" to theme, "Screen.kt" to screen))
    assertTrue(
      "OFF must reproduce the defect: every key in the reader names the READING file",
      keysIn(r, "ScreenKt.class").let { it.size == 3 && it.all { k -> k.startsWith("Screen.kt:") } },
    )
    assertNotEquals(
      "OFF must file the token keys under the reader's manifest, where the IDE never looks",
      emptyList<String>(),
      manifest(r, "Screen.kt").filter { it != "Screen.kt:${screen.indexOf("7777")}" },
    )
  }
}
