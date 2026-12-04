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
@file:OptIn(org.jetbrains.kotlin.K1Deprecation::class)

package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.config.addKotlinSourceRoot
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.cli.jvm.config.addJvmClasspathRoots
import org.jetbrains.kotlin.cli.jvm.config.configureJdkClasspathRoots
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.ApiVersion
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.JVMConfigurationKeys
import org.jetbrains.kotlin.config.JvmTarget
import org.jetbrains.kotlin.config.LanguageVersion
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.util.fileOrNull
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The op-19 id must not embed a source position. This is the producer half; the injector half is
 * `MakeLambdaIdStabilityTest` in `:interpreter-compiler`.
 *
 * An absolute `startOffset` in the id would re-key every capturing lambda below any edit earlier in the
 * file, even untouched ones: the producer would emit an id whose factory the installed baseline registered
 * under the old offset, `isLambdaRegistered` would return false, and the whole enclosing composable's
 * op-stream would be refused at install. Since edits land all over a file, that would cost the fast path on
 * most edits (a comment above one composable re-keys every lambda below it).
 *
 * The three properties, all required:
 *  1. an untouched lambda survives an edit earlier in its file: its id is unchanged.
 *  2. an edited lambda still moves its own id: the interpreter must never run edited code, so an edited
 *     lambda has to miss its baseline factory and force the fallback.
 *  3. two byte-identical lambda texts in one file get distinct ids. With position gone from the key they
 *     would otherwise collide, and byte-identical text does not imply an equivalent compiled body
 *     (`lambdaCaptureSig` renders a capture's classifier only; `{}` carries no capture info and stands for
 *     any arity). Each text widens left until its window names exactly one place. A rank-based
 *     disambiguator does not work: ranks are not stable across builds, so a plain declaration reorder would
 *     swap two ids while both stay registered, a cross-wire the host reports as success.
 *
 * Property 1 is asserted together with a witness that the lambdas' absolute offsets really did shift, so it
 * cannot pass vacuously on a fixture that happens not to move.
 */
class MakeLambdaIdStabilityTest {

  /**
   * One file, three variants via three placeholders. Everything under test sits below `EditSite`, so widening
   * `EditSite`'s label shifts every later `startOffset`.
   *  - `<<LABEL>>`: the "edit earlier in the file" knob (property 1). A plain string const in a different
   *    declaration, so no lambda under test changes by a single character.
   *  - `<<EXTRA>>`: the "edit the lambda itself" knob (property 2), inside `Untouched`'s lambda body.
   *  - `<<DUPEA>>`: makes `DupeA`'s lambda text identical to `DupeB`'s, or not (property 3).
   */
  private val template = """
    package com.skydoves.compose.hotswan.reload

    import androidx.compose.runtime.Composable

    @Composable fun Button(onClick: () -> Unit, label: String) { }
    fun sink(s: String) { }
    // Public, NOT @Stable — a bare ctor STATEMENT sits outside the PLAIN grammar (op-47's data form
    // refuses it), so a `{ Widget(…) }` body stays on the op-19 REGISTERED band this test pins. (A plain
    // registered-call body like `{ sink("x") }` rides op-47 as DATA — no fp, nothing for this test.)
    class Widget(val tag: String)

    // The EDIT SITE — earlier in the file than every lambda under test, and not a lambda itself.
    @Composable fun EditSite() { Button(onClick = { sink("site") }, label = "<<LABEL>>") }

    // (1) a CAPTURING lambda, the band the defect actually killed. Four arguments are past op-50's arity, so the
    // call has no plain route and the lambda stays op-19 under the op-47 precedence too.
    @Composable fun Untouched(onBack: (Int, Int, Int, Int) -> Unit) {
      Button(onClick = { onBack(1, 2, 3, 4)<<EXTRA>> }, label = "Go")
    }

    // (2) a ZERO-capture lambda — the Stage-1 band, same property.
    @Composable fun UntouchedZeroCap() { Button(onClick = { Widget("zero") }, label = "Go") }

    // (3) the DUPLICATED pair — byte-identical texts, which must not be keyed at all.
    @Composable fun DupeA() { Button(onClick = { Widget("<<DUPEA>>") }, label = "Go") }
    @Composable fun DupeB() { Button(onClick = { Widget("dupe") }, label = "Go") }
  """.trimIndent()

  /** `dupeA = "dupe"` makes the pair byte-identical; anything else makes both texts unique. */
  private fun source(label: String = "A", extra: String = "", dupeA: String = "unique"): String =
    template.replace("<<LABEL>>", label).replace("<<EXTRA>>", extra).replace("<<DUPEA>>", dupeA)

  /** host declaration -> the capture signature the producer signs its lambda with. */
  private val subjects = mapOf(
    "Untouched" to "onBack:kotlin.Function4",
    "UntouchedZeroCap" to "",
    "DupeA" to "",
    "DupeB" to "",
  )

  /**
   * Property 1: an edit earlier in the file leaves every untouched lambda's op-19 id unchanged, while the
   * lambdas' absolute positions moved.
   */
  @Test
  fun anEditEarlierInTheFileLeavesAnUntouchedLambdaSIdUnchanged() {
    val base = compile("stab-base", source())
    // 16 extra characters in a different declaration's label ⇒ every offset below it shifts by 16.
    val earlier = compile("stab-earlier", source(label = "AAAAAAAAAAAAAAAAA"))

    for ((host, sig) in subjects) {
      val b = base.of(host)
      val e = earlier.of(host)

      // Witness: the edit really did move these lambdas' absolute offsets, so nothing below can pass
      // vacuously. A position-based id would re-key the lambda on this alone and refuse its stream.
      assertNotEquals(
        "$host's lambda startOffset must actually SHIFT under the earlier edit, or this test proves nothing",
        b.startOffset,
        e.startOffset,
      )
      // Production parity: the emitted id is the mirror's formula over this compile's own file. Asserted per
      // compile, so the identity comparison below rests on production's own output, not on the mirror alone.
      assertEquals("$host: emitted id must equal the mirror's formula (base)", b.mirrorId(sig), b.makeLambdaId)
      assertEquals("$host: emitted id must equal the mirror's formula (after)", e.mirrorId(sig), e.makeLambdaId)

      // Same file, same characters, same captures ⇒ same id. (Two compiles cannot share a work directory,
      // because the producer is an `object` that caches file text by absolute path for the life of the JVM,
      // so `<path>` unavoidably differs here while in reality it is one file. Everything else in the key is
      // compared directly.)
      assertEquals("$host is untouched, so its span text must be identical", b.span, e.span)
      assertEquals(
        "$host is untouched, so its op-19 id must survive an edit earlier in the same file (its startOffset " +
          "moved ${b.startOffset} -> ${e.startOffset}, which must not re-key it)",
        canonicalId(b, sig),
        canonicalId(e, sig),
      )
    }
  }

  /** Property 2: editing the lambda itself still moves its own id, so the edited body cannot run. */
  @Test
  fun editingALambdaStillMovesItsOwnId() {
    val base = compile("stab-self-base", source())
    val edited = compile("stab-self-edited", source(extra = "; onBack(5, 6, 7, 8)"))

    val sig = subjects.getValue("Untouched")
    assertNotEquals(
      "an EDITED lambda must MISS its baseline factory — the interpreter may never run edited code",
      canonicalId(base.of("Untouched"), sig),
      canonicalId(edited.of("Untouched"), sig),
    )
    // …and the edit is surgical: the untouched neighbours below it keep their ids.
    for (host in listOf("UntouchedZeroCap", "DupeA", "DupeB")) {
      assertEquals(
        "$host sits BELOW the edited lambda and must keep its id",
        canonicalId(base.of(host), ""),
        canonicalId(edited.of(host), ""),
      )
    }
  }

  /**
   * Property 3: two byte-identical lambda texts in one file each widen to a window naming exactly one place,
   * so both keep an op-19 and their ids differ. The control is the same fixture with the duplicate broken.
   */
  @Test
  fun twoByteIdenticalLambdasInOneFileGetDistinctIdsViaWidenedWindows() {
    val unique = compile("stab-dupe-unique", source(dupeA = "unique"))
    assertNotEquals(
      "CONTROL: with distinct texts the pair must be keyed, and distinctly",
      unique.of("DupeA").makeLambdaId,
      unique.of("DupeB").makeLambdaId,
    )

    val duplicated = compile("stab-dupe-identical", source(dupeA = "dupe"))
    val a = duplicated.of("DupeA")
    val b = duplicated.of("DupeB")
    assertEquals("the fixture's two lambdas must be byte-identical for this test to mean anything", a.span, b.span)
    val text = File(a.filePath).readText()
    assertTrue(
      "the bare duplicated text must NOT be unique, or this test proves nothing",
      !MakeLambdaFingerprintMirror.spanTextIsUniqueInFile(text, a.span),
    )
    // Each widens to a window naming exactly one place, so both stay covered and their ids stay apart: one
    // baseline factory can never be handed to two lambdas whose compiled bodies could differ.
    assertNotEquals("the widened windows must differ", a.window(), b.window())
    assertNotEquals("…so the two duplicated lambdas must NOT share an id", a.makeLambdaId, b.makeLambdaId)
    assertEquals("DupeA must still emit its op-19", a.mirrorId(""), a.makeLambdaId)
    assertEquals("DupeB must still emit its op-19", b.mirrorId(""), b.makeLambdaId)
    // The neighbours with unique texts are unaffected: the gate is per-lambda, not per-file.
    assertEquals(
      "a lambda with a UNIQUE text keeps its id even when another pair in the same file is duplicated",
      canonicalId(unique.of("UntouchedZeroCap"), ""),
      canonicalId(duplicated.of("UntouchedZeroCap"), ""),
    )
  }

  /**
   * The cross-module pin: this module's [MakeLambdaFingerprintMirror] and `:interpreter-compiler`'s
   * `MakeLambdaFingerprintOracle` are independent re-derivations of one formula, so both assert these same
   * literals. If either drifts, one of the two modules goes red; since neither module depends on the other,
   * this is the only check that can catch a drift between the halves.
   */
  @Test
  fun theFingerprintMirrorMatchesTheCrossModuleGolden() {
    val m = MakeLambdaFingerprintMirror
    assertEquals(m.GOLDEN_SPAN_KEY, m.spanKey(m.GOLDEN_PATH, m.GOLDEN_SPAN_TEXT))
    assertEquals(m.GOLDEN_FP_STRING, m.fpString(m.GOLDEN_PATH, m.GOLDEN_SPAN_TEXT, m.GOLDEN_CAPTURE_SIG))
    // The hashed form too, so a drift in the hashing step cannot hide behind matching strings.
    val end = m.GOLDEN_SPAN_START + m.GOLDEN_SPAN_TEXT.length
    assertEquals(
      m.GOLDEN_FP_ID,
      m.fingerprint(m.GOLDEN_PATH, m.GOLDEN_SRC, m.GOLDEN_SPAN_START, end, m.GOLDEN_CAPTURE_SIG),
    )
    // …and the left extension itself: a unique span keys as itself, a duplicated one widens until it names one
    // place. Pinning the widened literal stops the two modules' extension rules from drifting apart.
    assertEquals(m.GOLDEN_SPAN_TEXT, m.uniqueSpanText(m.GOLDEN_SRC, m.GOLDEN_SPAN_START, end))
    assertEquals(
      m.GOLDEN_DUP_WIDENED,
      m.uniqueSpanText(m.GOLDEN_SRC, m.GOLDEN_DUP_SPAN_START, m.GOLDEN_SRC.length),
    )
  }

  // ── Harness ─────────────────────────────────────────────────────────────────────────────────────────────

  /** What one compile recorded for one top-level `@Composable`. */
  internal data class Subject(
    val ops: IntArray,
    val filePath: String,
    val startOffset: Int,
    val span: String,
  ) {
    /** The op-19 factory id the producer emitted, or null when it emitted none (the fixtures carry ≤ 1). */
    val makeLambdaIdOrNull: Int?
      get() {
        val at = ops.indexOfFirst { it == 19 }
        if (at < 0) return null
        require(ops.count { it == 19 } == 1) {
          "the fixture must emit at most one OP_MAKE_LAMBDA per subject; ops = ${ops.toList()}"
        }
        return ops[at + 1]
      }

    val makeLambdaId: Int
      get() = makeLambdaIdOrNull ?: error("no OP_MAKE_LAMBDA emitted; ops = ${ops.toList()}")

    /** The mirror's id for this subject, computed over this compile's own file: the production parity check. */
    fun mirrorId(captureSig: String): Int = File(filePath).readText().let { text ->
      MakeLambdaFingerprintMirror.fingerprint(filePath, text, startOffset, startOffset + span.length, captureSig)
    }

    /** The unique window production keyed this lambda by: its own text, widened left only if duplicated. */
    fun window(): String = File(filePath).readText().let { text ->
      requireNotNull(MakeLambdaFingerprintMirror.uniqueSpanText(text, startOffset, startOffset + span.length)) {
        "no unique span window for `$span`"
      }
    }
  }

  private class Compiled(private val subjects: Map<String, Subject>) {
    fun of(name: String): Subject = subjects[name] ?: error("nothing captured for $name; had ${subjects.keys}")

    /**
     * [name]'s produced op-stream, or null when the producer bailed for it (for example a lambda with no
     * unique window: the arg cannot convert, so the whole body is uncovered).
     */
    fun opStreamOrNull(name: String): IntArray? = subjects[name]?.ops
  }

  /**
   * [s]'s id recomputed against a single canonical path, so two compiles whose only unavoidable difference is
   * their temp-directory path become directly comparable (in reality both are the same file). Every other
   * ingredient is production's own (`span`), and [Subject.mirrorId] pins that production agrees with the mirror.
   */
  private fun canonicalId(s: Subject, captureSig: String): Int =
    MakeLambdaFingerprintMirror.fpString(CANONICAL, s.window(), captureSig).hashCode()

  private fun compile(name: String, appSource: String): Compiled {
    val workDir = File("build/op-stream-producer-test/$name-${System.nanoTime()}")
      .apply {
        deleteRecursively()
        mkdirs()
      }
    val srcDir = File(workDir, "src").apply { mkdirs() }
    val outDir = File(workDir, "classes").apply { mkdirs() }
    File(srcDir, "ComposeRuntimeStubs.kt").writeText(
      """
      package androidx.compose.runtime

      @Target(
        AnnotationTarget.FUNCTION, AnnotationTarget.TYPE, AnnotationTarget.PROPERTY_GETTER,
        AnnotationTarget.PROPERTY, AnnotationTarget.PROPERTY_SETTER, AnnotationTarget.TYPE_PARAMETER,
      )
      annotation class Composable
      """.trimIndent(),
    )
    File(srcDir, "IdStabilityFixtures.kt").writeText(appSource)

    val messages = mutableListOf<String>()
    val collector = object : MessageCollector {
      override fun clear() {}
      override fun hasErrors(): Boolean = messages.any { it.startsWith("ERROR:") }
      override fun report(
        severity: CompilerMessageSeverity,
        message: String,
        location: CompilerMessageSourceLocation?,
      ) {
        messages += "${severity.name}: $message"
      }
    }

    val captured = LinkedHashMap<String, Subject>()
    val disposable = Disposer.newDisposable("MakeLambdaIdStabilityTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-id-stability-test-module")
        put(JVMConfigurationKeys.OUTPUT_DIRECTORY, outDir)
        put(JVMConfigurationKeys.JVM_TARGET, JvmTarget.JVM_17)
        put(
          CommonConfigurationKeys.LANGUAGE_VERSION_SETTINGS,
          LanguageVersionSettingsImpl(LanguageVersion.LATEST_STABLE, ApiVersion.LATEST_STABLE),
        )
        addJvmClasspathRoots(
          System.getProperty("java.class.path").orEmpty()
            .split(File.pathSeparator).filter { it.isNotBlank() }.map { File(it) }.filter { it.exists() },
        )
        addKotlinSourceRoot(srcDir.absolutePath)
        put(JVMConfigurationKeys.JDK_HOME, File(System.getProperty("java.home")))
        configureJdkClasspathRoots()
      }
      configuration.registerIrExtensionsForTest(IdStabilityExtension(captured))
      val ok = compileForTest(configuration, disposable)
      assertTrue("compile failed: $messages", ok)
      return Compiled(captured.toMap())
    } finally {
      Disposer.dispose(disposable)
    }
  }

  private companion object {
    const val CANONICAL = "/canonical/Fixture.kt"
  }
}

/**
 * Records, per top-level fn, the producer's emitted op-stream plus the raw source coordinates of that body's
 * first eligible non-composable lambda literal, so the test can compare production's emitted id against the
 * mirror and witness that the absolute offsets moved.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private class IdStabilityExtension(
  private val sink: MutableMap<String, MakeLambdaIdStabilityTest.Subject>,
) : IrGenerationExtension {

  override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
    for (file in moduleFragment.files) {
      for (decl in file.declarations) {
        if (decl !is IrSimpleFunction) continue
        val model = OpStreamProducer.bodyToOpStream(decl) ?: continue
        val lambda = firstNonComposableLambda(decl) ?: continue
        val path = runCatching { lambda.function.fileOrNull?.fileEntry?.name }.getOrNull() ?: continue
        val text = runCatching { File(path).readText() }.getOrNull() ?: continue
        val start = lambda.startOffset
        val end = lambda.endOffset
        if (start < 0 || end <= start || end > text.length) continue
        sink[decl.name.asString()] =
          MakeLambdaIdStabilityTest.Subject(model.ops, path, start, text.substring(start, end))
      }
    }
  }

  private fun firstNonComposableLambda(fn: IrSimpleFunction): IrFunctionExpression? {
    var found: IrFunctionExpression? = null
    fn.body?.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: org.jetbrains.kotlin.ir.IrElement) {
        if (found == null) element.acceptChildrenVoid(this)
      }

      override fun visitFunctionExpression(expression: IrFunctionExpression) {
        val fq = expression.type.classFqName?.asString()
        if (found == null &&
          !expression.function.isSuspend &&
          fq != null &&
          !fq.startsWith("androidx.compose.runtime.internal.ComposableFunction")
        ) {
          found = expression
          return
        }
        if (found == null) expression.acceptChildrenVoid(this)
      }
    })
    return found
  }
}
