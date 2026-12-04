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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.effectiveDeltaLiteralOverlayDrop
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.nativeHotReloadCompilerArgs
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The delta entry's three-way contract, pinned.
 *
 * Every constant here is matched by exact string equality outside this module (the Kotlin/Native
 * cache selector against the klib's recorded file path, and `dlsym` against the image's export
 * table), so each is a golden value read off a real artifact, not a value this module is free to
 * choose. A change that looks harmless here silently produces a delta the device refuses.
 */
class IosDeltaEntryTest {

  @get:Rule
  val tmp = TemporaryFolder()

  @Test
  fun `the klib file path is the package-qualified one Fir2Ir records, not the bare name`() {
    // A real klib's `ir/fileEntries.knf` records the generated file package-qualified. The bare name
    // `hotswanInstallDeltaV1.kt` makes `konanc` fail with "No file with path ... is found in klib",
    // which is why this is pinned rather than derived loosely.
    assertEquals(
      "com/skydoves/compose/hotswan/reload/delta/hotswanInstallDeltaV1.kt",
      IosDeltaEntry.KLIB_FILE_PATH,
    )
    assertFalse(
      "a bare file name can never equal what the klib records",
      IosDeltaEntry.KLIB_FILE_PATH == "${IosDeltaEntry.FUNCTION}.kt",
    )
    assertTrue(IosDeltaEntry.KLIB_FILE_PATH.startsWith(IosDeltaEntry.PACKAGE.replace('.', '/')))
  }

  @Test
  fun `the mangled symbol is the one the runtime dlsyms, and nm renders it with a leading underscore`() {
    // Verified with `nm -gU` against a real `-p dynamic_cache` image; mirrored by
    // `HotSwanNativeDelta.ENTRY_SYMBOL` in the iOS runtime.
    assertEquals(
      "kfun:com.skydoves.compose.hotswan.reload.delta#hotswanInstallDeltaV1(){}kotlin.Int",
      IosDeltaEntry.MANGLED_SYMBOL,
    )
    assertEquals("_" + IosDeltaEntry.MANGLED_SYMBOL, IosDeltaEntry.NM_SYMBOL)
  }

  @Test
  fun `the install-decls option joins subject keys with the separator the compiler splits on`() {
    val args = IosDeltaEntry.installDeclsOption(
      "com.example.plugin",
      listOf("a.B(kotlin.Int)", "c.D()"),
    )
    assertEquals(
      listOf("-P", "plugin:com.example.plugin:deltaInstallDecls=a.B(kotlin.Int);c.D()"),
      args,
    )
  }

  @Test
  fun `a MULTI-PARAMETER key must survive the option, which is most of them`() {
    // `-P` is `pluginOptions`, which inherits `@Argument(delimiter = ",")`, so the compiler's own
    // argument parser splits the value before any plugin sees it. An unescaped multi-parameter key
    // arrives as fragments and the compile fails with `wrong plugin option format: null`. Most real
    // composables take two or more parameters, so this is the common case.
    val key = "com.example.app.App(com.example.app.AppGraph,kotlin.Function1)"
    val value = IosDeltaEntry.installDeclsOption("p", listOf(key, "x.Y(kotlin.Int,kotlin.String)"))[1]
    assertFalse(
      "no comma may reach the CLI, or it splits the value into malformed options: $value",
      value.contains(','),
    )
    assertEquals(
      "…and the keys must come back exactly as they went in",
      listOf(key, "x.Y(kotlin.Int,kotlin.String)"),
      IosDeltaEntry.decodeOptionValue(value.substringAfter("deltaInstallDecls=")),
    )
  }

  @Test
  fun `the escape is TOTAL, not merely enough for today's inputs`() {
    // `%` is escaped first and always. Without it, a key that already read `%2C` would decode into a
    // comma that was never in it: the encoding would be lossy for exactly the input that looks like
    // its own escape. These are the adversarial cases; each must round-trip to itself.
    for (key in listOf(
      "a.B(x,y)",
      "a.B(100%)",
      "a.B(%2C)",
      "a.B(%25)",
      "a.B(%252C)",
      "a.B(%,%)",
      "a.B()",
      "%",
      ",",
    )) {
      val encoded = IosDeltaEntry.encodeOptionValue(listOf(key))
      assertFalse("`$key` encoded to something with a comma: $encoded", encoded.contains(','))
      assertEquals("`$key` did not survive the round trip", listOf(key), IosDeltaEntry.decodeOptionValue(encoded))
    }
    // And the separator still separates, with escaped keys on both sides of it.
    val many = listOf("a.B(x,y)", "c.D()", "e.F(g,h,i)")
    assertEquals(many, IosDeltaEntry.decodeOptionValue(IosDeltaEntry.encodeOptionValue(many)))
  }

  @Test
  fun `the decoder unescapes in the REVERSE order of the encoder`() {
    // Decoding `%25` before `%2C` turns the literal key `a.B(%2C)` into `a.B(,)`: the escape character
    // is restored first and then re-read as the start of an escape sequence. It corrupts only the
    // inputs that look like the encoding, so the order is asserted directly rather than left to the
    // round trip to notice.
    val encoder = sourceOf("IosDeltaEntry.kt", "fun encodeOptionValue")
    val decoder = sourceOf("IosDeltaEntry.kt", "fun decodeOptionValue")
    assertTrue("the encoder escapes % before ,", encoder.indexOf("\"%\"") < encoder.indexOf("\",\""))
    assertTrue("the decoder unescapes %2C before %25", decoder.indexOf("%2C") < decoder.indexOf("%25"))
  }

  @Test
  fun `WIRE PARITY — the compiler plugin's decoder is the same algorithm, in the same order`() {
    // The two live in modules that cannot see each other (`:interpreter-compiler` is `compileOnly` on
    // the compiler and depends on nothing of ours), so the codec is written twice on purpose. What
    // must not drift is the pair of replacements and their order: a divergence would not fail a
    // build, it would produce a delta carrying declaration names nobody asked for.
    // On the compiler side the algorithm lives in `parseOptionListValue` (shared with
    // `excludePatterns`), so this reads that function and then pins that the delta entry point routes
    // through it: exactly one copy per module, and the two copies must not drift.
    val theirs = sourceOf(
      "InterpreterCommandLineProcessor.kt",
      "internal fun parseOptionListValue",
      module = "interpreter-compiler",
    )
    for (step in listOf(""".replace("%2C", ",")""", """.replace("%25", "%")""")) {
      assertTrue("the plugin-side decoder must apply $step", theirs.contains(step))
    }
    assertTrue(
      "…in the same order as this module's mirror",
      theirs.indexOf("%2C") < theirs.indexOf("%25"),
    )
    assertTrue("…and split on the same separator", theirs.contains("""split(';')"""))
    // …and the delta option still decodes through that one copy rather than a second one that could
    // drift from it. A delegating one-liner is the only shape that passes both halves.
    val deltaEntry = sourceOf(
      "InterpreterCommandLineProcessor.kt",
      "internal fun parseDeltaInstallDecls",
      module = "interpreter-compiler",
    )
    assertTrue(
      "parseDeltaInstallDecls must route through parseOptionListValue, not re-implement it: $deltaEntry",
      deltaEntry.contains("parseOptionListValue(value)"),
    )
  }

  /** [signature]'s body from a source file, comments stripped and whitespace collapsed. */
  private fun sourceOf(
    fileName: String,
    signature: String,
    module: String = "interpreter-compiler-gradle",
  ): String {
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    var root: java.io.File? = null
    while (dir != null && root == null) {
      root = dir.takeIf { java.io.File(it, "settings.gradle.kts").isFile }
      dir = dir.parentFile
    }
    assertTrue("repo root not found", root != null)
    val source = java.io.File(root, module).walkTopDown()
      .firstOrNull { it.isFile && it.name == fileName && "/src/main/" in it.path }
    assertTrue("$module/**/$fileName not found", source != null)
    val code = buildString {
      for (raw in source!!.readLines()) {
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
        append(raw)
        append('\n')
      }
    }
    val from = code.indexOf(signature)
    assertTrue("`$signature` must still exist in $fileName — was it renamed?", from > 0)
    val to = Regex("""\n\s{0,4}(?:@|private fun |internal fun |public fun |fun |\})""")
      .find(code, from + signature.length)?.range?.first ?: code.length
    return code.substring(from, to).replace(Regex("""\s+"""), " ")
  }

  @Test
  fun `no declarations means no option at all, so an ordinary compile is untouched`() {
    assertEquals(emptyList<String>(), IosDeltaEntry.installDeclsOption("x", emptyList()))
  }

  @Test
  fun `parsing tolerates spacing and drops blanks rather than passing an empty key on`() {
    // A blank key would make the FIR extension qualify no module: the entry would be absent and the
    // delta build would fail late, on a path that reads like "the compiler is broken".
    assertEquals(listOf("a.B()", "c.D()"), IosDeltaEntry.parseDecls(" a.B() ; c.D() ;; "))
    assertEquals(emptyList<String>(), IosDeltaEntry.parseDecls(null))
    assertEquals(emptyList<String>(), IosDeltaEntry.parseDecls("   "))
  }

  @Test
  fun `a delta build asks the compiler for the entry, and nothing else does`() {
    val delta = nativeHotReloadCompilerArgs(
      m0PrologueEnabled = false,
      m1AdapterEnabled = true,
      reloadAdapterBlanketEnabled = true,
      literalPatchingEnabled = false,
      deltaInstallDecls = listOf("com.example.app.App()"),
    )
    assertTrue(
      "plugin:com.github.skydoves.compose.hotswan.compiler:deltaInstallDecls=" +
        "com.example.app.App()" in delta,
    )
    val ordinary = nativeHotReloadCompilerArgs(
      m0PrologueEnabled = false,
      m1AdapterEnabled = true,
      reloadAdapterBlanketEnabled = true,
      literalPatchingEnabled = false,
      deltaInstallDecls = emptyList(),
    )
    assertTrue(
      "an ordinary iOS-sim compile must carry no delta option — the entry disables incremental " +
        "compilation for the module it is generated into (KT-66735)",
      ordinary.none { it.contains(IosDeltaEntry.OPTION_KEY) },
    )
  }

  @Test
  fun `the 4-arg form emits exactly what the longer form emits with no declarations`() {
    // Existing call sites must stay byte-identical: the delta option is additive, never a change to
    // the args every KN consumer already gets.
    assertEquals(
      nativeHotReloadCompilerArgs(true, true, true, true),
      nativeHotReloadCompilerArgs(true, true, true, true, emptyList()),
    )
    assertEquals(emptyList<String>(), nativeHotReloadCompilerArgs(false, false, false, false))
  }

  @Test
  fun `promotion is its own option, and it is NOT emitted by naming declarations`() {
    // The whole safety argument of the promotion in one assertion: the ordinary app build (which names
    // no declarations) and the delta build (which names one) must promote identically, because the app
    // image on the device exports the promoted symbols and the delta imports them by name. If naming a
    // declaration switched promotion on, every reload would rename symbols the running image does not
    // have, and the delta would `dlopen` against a definition nobody provides.
    val deltaBuild = nativeHotReloadCompilerArgs(true, true, true, true, listOf("a.B()"), true)
    val appBuild = nativeHotReloadCompilerArgs(true, true, true, true, emptyList(), true)
    assertTrue(
      "an ordinary app build under the dynamic-cache flag must still promote: $appBuild",
      appBuild.any { it.contains(InterpreterCompilerGradlePlugin.OPTION_PROMOTE_FILE_LOCAL_REFS) },
    )
    assertTrue(deltaBuild.any { it.contains(InterpreterCompilerGradlePlugin.OPTION_PROMOTE_FILE_LOCAL_REFS) })
    assertEquals(
      "…and the two must differ ONLY by the declaration set — the delta build is the app build plus one " +
        "`-P <decls>` pair, so the promoted names it compiles against are the ones already in the image",
      appBuild,
      deltaBuild.filterIndexed { i, arg ->
        !arg.contains(IosDeltaEntry.OPTION_KEY) &&
          !(arg == "-P" && deltaBuild.getOrNull(i + 1)?.contains(IosDeltaEntry.OPTION_KEY) == true)
      },
    )
    val namedOnly = nativeHotReloadCompilerArgs(true, true, true, true, listOf("a.B()"), false)
    assertTrue(
      "naming declarations may NOT imply promotion: $namedOnly",
      namedOnly.none { it.contains(InterpreterCompilerGradlePlugin.OPTION_PROMOTE_FILE_LOCAL_REFS) },
    )
  }

  @Test
  fun `the literal-overlay drop is on unless switched off, and the switch reaches the delta a real reload builds`() {
    val option = ":${InterpreterCompilerGradlePlugin.OPTION_DELTA_LITERAL_OVERLAY_DROP}=false"
    // On by default with no option at all, so every existing command line, and its cache key, is unchanged.
    for (decls in listOf(emptyList(), listOf("a.B()"))) {
      val on = nativeHotReloadCompilerArgs(true, true, true, true, decls, true)
      assertEquals(on, nativeHotReloadCompilerArgs(true, true, true, true, decls, true, deltaLiteralOverlayDrop = true))
      assertTrue(on.none { it.contains(InterpreterCompilerGradlePlugin.OPTION_DELTA_LITERAL_OVERLAY_DROP) })
    }
    // A real reload's set arrives on the lazy auto-derivation path, so the manual list is empty. The switch must
    // not be gated on that list, or "off" would still run the drop; the empty row is that shape.
    for (decls in listOf(emptyList(), listOf("a.B()"))) {
      val off = nativeHotReloadCompilerArgs(true, true, true, true, decls, true, deltaLiteralOverlayDrop = false)
      assertTrue("the kill switch reaches the compiler with manual decls $decls: $off", off.any { it.endsWith(option) })
    }
    // The property, through the channel -P uses (a real gradle.properties; `providers.gradleProperty` does not see
    // an extra property), scoped to the simulator compile.
    fun projectWith(value: String?): Project {
      val dir = tmp.newFolder()
      if (value != null) {
        File(dir, "gradle.properties").writeText("${InterpreterCompilerGradlePlugin.PROP_IOS_DELTA_LITERAL_OVERLAY_DROP}=$value\n")
      }
      return ProjectBuilder.builder().withProjectDir(dir).build()
    }
    val off = projectWith("false")
    assertFalse("`false` turns it off on the simulator", effectiveDeltaLiteralOverlayDrop(off, isIosSim = true))
    assertTrue("…and never elsewhere: no delta is built there", effectiveDeltaLiteralOverlayDrop(off, isIosSim = false))
    for (raw in listOf(null, "", "true", "no", "False")) {
      assertTrue("`$raw` keeps it on", effectiveDeltaLiteralOverlayDrop(projectWith(raw), isIosSim = true))
    }
    // …under the name the compiler plugin reads.
    val processor = sourceOf("InterpreterCommandLineProcessor.kt", "OPTION_DELTA_LITERAL_OVERLAY_DROP ->", "interpreter-compiler")
    assertTrue(processor, processor.contains("KEY_DELTA_LITERAL_OVERLAY_DROP"))
    assertEquals("deltaLiteralOverlayDrop", InterpreterCompilerGradlePlugin.OPTION_DELTA_LITERAL_OVERLAY_DROP)
  }

  @Test
  fun `promotion OFF leaves the args byte-identical to a plugin without the pass`() {
    assertEquals(
      nativeHotReloadCompilerArgs(true, true, true, true, listOf("a.B()")),
      nativeHotReloadCompilerArgs(true, true, true, true, listOf("a.B()"), false),
    )
    assertEquals(
      "with every pass off AND promotion off there is no option at all — the plugin jar is not even " +
        "attached, which is what makes the OFF state the absence of the feature",
      emptyList<String>(),
      nativeHotReloadCompilerArgs(false, false, false, false, emptyList(), false),
    )
    assertTrue(
      "…and promotion ALONE is enough to need the plugin, so the arg list may not be empty then",
      nativeHotReloadCompilerArgs(false, false, false, false, emptyList(), true).isNotEmpty(),
    )
  }

  @Test
  fun `declarations alone are enough to attach the plugin, even with every other pass off`() {
    // The delta build's own compile must load the plugin for the entry even if a consumer turned the
    // adapter off; otherwise the option is passed to a plugin that is not on the classpath.
    val args = nativeHotReloadCompilerArgs(false, false, false, false, listOf("a.B()"))
    assertTrue(args.isNotEmpty())
    assertTrue(args.any { it.contains(IosDeltaEntry.OPTION_KEY) })
  }
}
