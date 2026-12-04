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
import org.jetbrains.org.objectweb.asm.tree.LdcInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The build-time literal key manifest, producer half.
 *
 * `LiteralWrapTransformer` skips every literal under a `remember`/`Composer.cache` call, which is a
 * post-Compose, scope-based decision the IDE's line-local regex cannot predict. Without the manifest the
 * IDE would emit keys naming no wrapper, the device would count map writes and answer `patched:1`, and the
 * user would be told a reload succeeded over an unchanged screen.
 *
 * These tests drive the real extension through the in-process K2 compiler and then compare the
 * manifest against the actual emitted bytecode, so a drift between what the pass stamps and
 * what it writes down is a test failure.
 */
class LiteralKeyManifestTest {

  @get:Rule val tmp = TemporaryFolder()

  /** Minimal runtime so `Interpreter.literalXxx` resolves and the pass is `available`. */
  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
      @JvmStatic fun literalString(key: String, default: String): String = default
      @JvmStatic fun literalInt(key: String, default: Int): Int = default
      @JvmStatic fun literalLong(key: String, default: Long): Long = default
      @JvmStatic fun literalFloat(key: String, default: Float): Float = default
      @JvmStatic fun literalDouble(key: String, default: Double): Double = default
    }
  """.trimIndent()

  /**
   * Minimal Compose surface. `remember` must live in `androidx.compose.runtime`: that package
   * check is half of `isRememberLikeCall`, and a stub in any other package would make this
   * suite pass for the wrong reason.
   *
   * The fixtures below mark a composable the way the pass's primary detector does, by carrying
   * a `Composer` parameter, which is what Compose's IR phase leaves behind and what
   * `isComposableContext` looks for first. They deliberately do not use `@Composable`: the
   * annotation without a `$composer` parameter is the shape the extension's sentinel throws on,
   * and Kotlin will not let a source-level parameter be named `$composer`.
   */
  private val composeStub = """
    package androidx.compose.runtime
    class Composer
    fun <T> remember(calculation: () -> T): T = calculation()
  """.trimIndent()

  private val screenSrc = """
    package sample

    import androidx.compose.runtime.Composer
    import androidx.compose.runtime.remember

    fun Screen(composer: Composer?) {
      val direct = "TOP-LEVEL-LITERAL"
      val size = 42
      val memo = remember {
        "INSIDE-REMEMBER"
      }
      println(direct + size + memo + composer)
    }
  """.trimIndent()

  /** Every literal here is one the pass provably skips (Boolean, and Int 1). */
  private val quietSrc = """
    package sample

    import androidx.compose.runtime.Composer

    fun Quiet(composer: Composer?) {
      val flag = true
      val one = 1
      if (flag && one == 1) return
    }
  """.trimIndent()

  private fun compile(dirName: String, sidecarBuildDir: File? = null, literalKeysScope: String? = null): InProcessKotlinCompiler.Result =
    InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder(dirName),
      sources = mapOf(
        "Interpreter.kt" to interpreterStub,
        "Compose.kt" to composeStub,
        "Screen.kt" to screenSrc,
        "Quiet.kt" to quietSrc,
      ),
      dispatchRewriteEnabled = false,
      literalPatchingEnabled = true,
      sidecarBuildDir = sidecarBuildDir,
      literalKeysScope = literalKeysScope,
    )

  private fun manifestFor(result: InProcessKotlinCompiler.Result, fileName: String): List<String>? =
    result.literalKeyManifests().entries.firstOrNull { it.key.endsWith("/$fileName") }?.value

  /** Every key the emitted bytecode actually carries, read off `Interpreter.literalXxx` sites. */
  private fun keysInBytecode(result: InProcessKotlinCompiler.Result, fileName: String): Set<String> {
    val keys = sortedSetOf<String>()
    result.classesDir.walkTopDown().filter { it.isFile && it.extension == "class" }.forEach { f ->
      val node = ClassNode().also { ClassReader(f.readBytes()).accept(it, 0) }
      node.methods.orEmpty().forEach { m ->
        val insns = m.instructions.toArray().filter { it.opcode >= 0 }
        insns.forEachIndexed { i, insn ->
          if (insn is MethodInsnNode &&
            insn.owner == "com/skydoves/compose/hotswan/interpreter/runtime/Interpreter" &&
            insn.name.startsWith("literal")
          ) {
            // Every argument of a `literalXxx` wrapper is a single constant push, so with
            // arity A the key's LDC sits exactly A instructions back. Arity is read off the
            // descriptor, never guessed.
            val arity = org.jetbrains.org.objectweb.asm.Type.getArgumentTypes(insn.desc).size
            val ldc = insns.getOrNull(i - arity) as? LdcInsnNode
            val key = ldc?.cst as? String
            if (key != null && key.startsWith("$fileName:")) keys += key
          }
        }
      }
    }
    return keys
  }

  // ── The format itself ────────────────────────────────────────────────────

  @Test
  fun `a manifest states its schema, its source, its source hash and its keys`() {
    val text = LiteralKeyManifest.render("/x/Foo.kt", "abc123", listOf("Foo.kt:9", "Foo.kt:3"))
    assertEquals(
      """
      # HotSwan v2 literal key manifest
      version: 1
      source: /x/Foo.kt
      sourceHash: abc123
      count: 2
      Foo.kt:3
      Foo.kt:9

      """.trimIndent(),
      text,
    )
  }

  @Test
  fun `two same-named sources in one module get DIFFERENT manifest files`() {
    // The false-refusal shape this guards: one overwriting the other silently drops a whole
    // file's keys, and the consumer then refuses a literal that is genuinely patchable.
    assertFalse(
      LiteralKeyManifest.fileNameFor("/m/src/main/Foo.kt") ==
        LiteralKeyManifest.fileNameFor("/m/src/demoDebug/Foo.kt"),
    )
    assertTrue(LiteralKeyManifest.fileNameFor("/m/src/main/Foo.kt").startsWith("Foo.kt-"))
    assertTrue(LiteralKeyManifest.fileNameFor("/m/src/main/Foo.kt").endsWith(".keys"))
  }

  @Test
  fun `the source hash is stable across BOM and line-separator differences only`() {
    val lf = "@Composable\nfun A() {}\n"
    assertEquals(LiteralKeyManifest.sourceHash(lf), LiteralKeyManifest.sourceHash("${Char(0xFEFF)}$lf"))
    assertEquals(
      LiteralKeyManifest.sourceHash(lf),
      LiteralKeyManifest.sourceHash("@Composable\r\nfun A() {}\r\n"),
    )
    // …and not across a real content change, otherwise it could not prove anything.
    assertFalse(LiteralKeyManifest.sourceHash(lf) == LiteralKeyManifest.sourceHash("$lf// x\n"))
    // Golden: plain SHA-256 of the normalized UTF-8 bytes. The IDE plugin shares no code with
    // this module and pins the same value in `LiteralKeyManifestReaderTest`; that pair is the
    // contract, so a normalization change on one side turns exactly one of them red.
    assertEquals("8e6809b445bebd8bec67b28287966096b23c14fc0a4a834624319a7de7fc4691", LiteralKeyManifest.sourceHash(lf))
  }

  @Test
  fun `an unreadable source writes NO manifest rather than an unverifiable one`() {
    val dir = tmp.newFolder("unreadable")
    val written = LiteralKeyManifest.writeAll(
      dir,
      mapOf("/no/such/path/Ghost.kt" to setOf("Ghost.kt:1")),
    )
    assertEquals(0, written)
    assertNull(dir.listFiles()?.firstOrNull())
  }

  @Test
  fun `a second compilation of the SAME source UNIONS its keys instead of overwriting`() {
    // debug+release, and a KMP module's android+desktop compilations of one `commonMain` file, all
    // write here. Last-writer-wins would let one erase a key another really did wrap, the one way
    // this artifact could manufacture a false refusal. A union can only ever fail open.
    val dir = tmp.newFolder("union")
    val src = File(tmp.newFolder("union-src"), "Shared.kt").apply { writeText("val a = 1\n") }
    LiteralKeyManifest.writeAll(dir, mapOf(src.path to setOf("Shared.kt:1")))
    LiteralKeyManifest.writeAll(dir, mapOf(src.path to setOf("Shared.kt:2")))
    val body = File(dir, LiteralKeyManifest.fileNameFor(src.path)).readLines()
    assertEquals(listOf("Shared.kt:1", "Shared.kt:2"), body.drop(5))
    assertEquals("count: 2", body[4])
  }

  @Test
  fun `a DIFFERENT source text replaces the manifest outright — the union never resurrects a key`() {
    val dir = tmp.newFolder("replace")
    val src = File(tmp.newFolder("replace-src"), "Shared.kt")
    src.writeText("val a = 1\n")
    LiteralKeyManifest.writeAll(dir, mapOf(src.path to setOf("Shared.kt:1")))
    src.writeText("val a = 2\nval b = 3\n")
    LiteralKeyManifest.writeAll(dir, mapOf(src.path to setOf("Shared.kt:9")))
    val body = File(dir, LiteralKeyManifest.fileNameFor(src.path)).readLines()
    assertEquals(listOf("Shared.kt:9"), body.drop(5))
    assertEquals("sourceHash: ${LiteralKeyManifest.sourceHash(src.readText())}", body[3])
  }

  @Test
  fun `dirFor anchors on the module build dir, exactly like SkipLogWriter`() {
    val out = File("/proj/feature/home/build/tmp/kotlin-classes/debug")
    assertEquals(
      File("/proj/feature/home/build/${LiteralKeyManifest.RELATIVE_DIR}").path,
      LiteralKeyManifest.dirFor(out).path,
    )
  }

  // ── The compiler actually writing it ─────────────────────────────────────

  @Test
  fun `the manifest lists exactly the keys the EMITTED bytecode carries`() {
    val r = compile("parity")
    assertTrue(r.messages.joinToString("\n"), r.success)
    val manifest = manifestFor(r, "Screen.kt")
    assertNotNull("no manifest was written for Screen.kt", manifest)
    assertEquals(keysInBytecode(r, "Screen.kt"), manifest!!.toSortedSet())
    assertTrue("the fixture must wrap something or this proves nothing", manifest.isNotEmpty())
  }

  @Test
  fun `THE POINT — a literal inside remember is in NEITHER the bytecode nor the manifest`() {
    val r = compile("remember")
    assertTrue(r.messages.joinToString("\n"), r.success)
    val manifest = manifestFor(r, "Screen.kt")!!
    // The offsets the IDE's analyzer would compute for these three literals: an IrConst's
    // startOffset is the offset of the token's first character in the source text.
    val topKey = "Screen.kt:${screenSrc.indexOf("\"TOP-LEVEL-LITERAL\"")}"
    val intKey = "Screen.kt:${screenSrc.indexOf("42")}"
    val rememberKey = "Screen.kt:${screenSrc.indexOf("\"INSIDE-REMEMBER\"")}"

    assertTrue("positive control: a plain composable literal must be wrapped", topKey in manifest)
    assertTrue("positive control: a non-trivial Int must be wrapped", intKey in manifest)
    assertFalse(
      "a literal the compiler skipped must NOT be claimed as patchable",
      rememberKey in manifest,
    )
    // …and the manifest agrees with the bytes, so this is a statement about the compiler and
    // not about the manifest writer.
    assertFalse(rememberKey in keysInBytecode(r, "Screen.kt"))
  }

  @Test
  fun `a visited file that wraps NOTHING gets an EMPTY manifest, not no manifest`() {
    // "no manifest" must mean "unknown, fail open"; a file with no patchable literal has to be
    // able to say so, or the consumer can never refuse the one class it is most sure about.
    val r = compile("empty")
    val manifest = manifestFor(r, "Quiet.kt")
    assertNotNull("Quiet.kt was compiled, so it must be covered", manifest)
    assertEquals(emptyList<String>(), manifest)
  }

  @Test
  fun `the recorded sourceHash is the hash of the source the compiler read`() {
    val r = compile("hash")
    val dir = r.literalKeyManifestDir
    val f = dir.listFiles()!!.first { it.name.startsWith("Screen.kt-") }
    val lines = f.readLines()
    val source = lines.first { it.startsWith("source: ") }.removePrefix("source: ")
    val hash = lines.first { it.startsWith("sourceHash: ") }.removePrefix("sourceHash: ")
    assertEquals(LiteralKeyManifest.sourceHash(File(source).readText()), hash)
  }

  @Test
  fun `a scope gets the same manifests and frozen table in the compile's own directory, beside the shared ones`() {
    val r = compile("scoped", literalKeysScope = "compileKotlinIosSimulatorArm64")
    assertTrue(r.messages.joinToString("\n"), r.success)
    val shared = r.literalKeyManifestDir
    val scoped = File(shared, "compileKotlinIosSimulatorArm64")
    val sharedKeys = shared.listFiles()!!.filter { it.isFile && it.name.endsWith(LiteralKeyManifest.FILE_SUFFIX) }
    assertTrue("positive control: the shared manifests are written", sharedKeys.any { it.name.startsWith("Screen.kt-") })
    assertEquals(
      "every manifest, byte for byte",
      sharedKeys.associate { it.name to it.readText() },
      scoped.listFiles()!!.filter { it.name.endsWith(LiteralKeyManifest.FILE_SUFFIX) }.associate { it.name to it.readText() },
    )
    assertEquals(
      "the frozen table too, inside the scope",
      File(shared.parentFile, LiteralFrozenTable.FILE_NAME).readText(),
      File(scoped, LiteralFrozenTable.FILE_NAME).readText(),
    )
    assertTrue("no scope, no subdirectory", compile("unscoped").literalKeyManifestDir.listFiles()!!.none { it.isDirectory })
  }

  @Test
  fun `a scope must be one path segment`() {
    val dir = File("/m/build/generated/hotswan-v2/literal-keys")
    assertEquals(File(dir, "compileKotlinJvm"), LiteralKeyManifest.scopedDir(dir, "compileKotlinJvm"))
    for (bad in listOf(null, "", " ", ".", "..", "a/b", "a\\b")) assertNull("'$bad'", LiteralKeyManifest.scopedDir(dir, bad))
  }

  @Test
  fun `sidecarBuildDir takes the manifests and the module's own directory gets none`() {
    // The resident one-file compile compiles the real source paths, so its one-file view of these
    // manifests must land in its scratch directory, never over the module's.
    assertNotNull("positive control: the module's own directory is written", manifestFor(compile("control"), "Screen.kt"))

    val scratch = tmp.newFolder("resident-scratch")
    val r = compile("override", sidecarBuildDir = scratch)
    assertTrue(r.messages.joinToString("\n"), r.success)
    assertEquals(emptyMap<String, List<String>>(), r.literalKeyManifests())
    val moved = File(scratch, LiteralKeyManifest.RELATIVE_DIR).listFiles()?.map { it.name }.orEmpty()
    assertTrue("Screen.kt's manifest is under the override: $moved", moved.any { it.startsWith("Screen.kt-") })
  }

  @Test
  fun `literalPatching OFF writes no manifest at all — absence is the fail-open signal`() {
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder("off"),
      sources = mapOf(
        "Interpreter.kt" to interpreterStub,
        "Compose.kt" to composeStub,
        "Screen.kt" to screenSrc,
      ),
      dispatchRewriteEnabled = false,
      literalPatchingEnabled = false,
    )
    assertTrue(r.messages.joinToString("\n"), r.success)
    assertEquals(emptyMap<String, List<String>>(), r.literalKeyManifests())
  }
}
