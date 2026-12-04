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
package com.skydoves.compose.hotswan.analyzer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Characterization tests for [LiteralDiffAnalyzer.analyzeFileDiff], the host-side decision
 * that routes a save through the sub-second 0x0F literal fast path or a full Gradle reload.
 *
 * This is a silent-risk surface: a wrong accept pushes a patch the device reports as applied
 * while the screen stays stale. These lock the current envelope (accepts, rejects and the
 * tokenizer edge cases) so any future broadening is provably additive.
 *
 * Fixtures are wrapped in a `@Composable fun` ([ComposableFixtures.wrap]). The analyzer models the
 * compiler's `insideComposable` / `insideRememberInit` / `insideAnnotation` scopes
 * ([LiteralPatchRules]), because the device counts a patch as *applied* when its value parses, not
 * when its key names a wrapper, so a key from a line the compiler never wrapped is reported green
 * and the edit goes silently stale. A bare one-line fixture does not describe a patchable site.
 */
class LiteralDiffAnalyzerTest {

  /** Analyze [old] vs [new] as the body of a `@Composable`, where a wrapped UI literal actually lives. */
  private fun analyze(old: String, new: String, path: String = "/proj/app/src/Foo.kt") =
    LiteralDiffAnalyzer.analyzeFileDiff(path, ComposableFixtures.wrap(old), ComposableFixtures.wrap(new))

  /** Analyze [old] vs [new] verbatim, for fixtures whose whole point is their file-level position. */
  private fun analyzeRaw(old: String, new: String, path: String = "/proj/app/src/Foo.kt") =
    LiteralDiffAnalyzer.analyzeFileDiff(path, old, new)

  /** Same, but with a compile baseline distinct from the diff baseline: the state the analyzer is
   *  actually in after any literal patch (the diff baseline advances, the compile baseline does not). */
  private fun analyze(compile: String, old: String, new: String, path: String = "/proj/app/src/Foo.kt") =
    // Wraps, for the same reason as [analyzeKnown]: the scope gate refuses a literal that sits in no
    // `@Composable`, and a bare fragment has none. Keys shift by 27.
    LiteralDiffAnalyzer.analyzeFileDiff(
      path,
      ComposableFixtures.wrap(old),
      ComposableFixtures.wrap(new),
      ComposableFixtures.wrap(compile),
    )

  // ---- Accepts (literal-only → fast path) ---------------------------------------------------

  @Test fun stringLiteralChange_isLiteral() {
    val r = analyze("""    Text("Hello")""", """    Text("World")""")
    assertTrue(r.isLiteralOnly)
    assertEquals(1, r.changes.size)
    assertEquals("string", r.changes[0].type)
    assertEquals("World", r.changes[0].newValue)
  }

  @Test fun intLiteralChange_isLiteral() {
    val r = analyze("""    padding(16)""", """    padding(24)""")
    assertTrue(r.isLiteralOnly)
    assertEquals("int", r.changes.single().type)
    assertEquals("24", r.changes.single().newValue)
  }

  @Test fun floatLiteralChange_isLiteral() {
    val r = analyze("""    alpha = 0.5f""", """    alpha = 0.8f""")
    assertTrue(r.isLiteralOnly)
    assertEquals("float", r.changes.single().type)
    assertEquals("0.8", r.changes.single().newValue)
  }


  // ---- Rejects the compiler forces (a phantom key is reported `applied`, so it goes silently stale) ----


  @Test fun trivialZeroOrOneIntChange_rejected() {
    // `padding(0.dp)` → `padding(8.dp)`: the compiler skips Int `0`/`1` as control-flow flags, so there is
    // no wrapper at the `0`. Directional: see the reverse case below.
    assertFalse(analyze("""    padding(0.dp)""", """    padding(8.dp)""").isLiteralOnly)
    assertFalse(analyze("""    lines(1)""", """    lines(3)""").isLiteralOnly)
    assertFalse(analyze("""    delay(1L)""", """    delay(3L)""").isLiteralOnly)
    // …and the rule is Int/Long only: the compiler does not exclude a trivial Float/Double.
    assertTrue(analyze("""    alpha(1f)""", """    alpha(0.3f)""").isLiteralOnly)
  }

  @Test fun editingAwayFromZeroIsRejectedButTowardsZeroIsNot() {
    // The wrapper exists at the compiled constant, so `8` → `0` keeps the fast path while `0` → `8` cannot.
    assertTrue(analyze("""    padding(8.dp)""", """    padding(0.dp)""").isLiteralOnly)
    assertFalse(analyze("""    padding(0.dp)""", """    padding(8.dp)""").isLiteralOnly)
  }

  @Test fun literalOutsideAComposable_rejected() {
    // `LiteralWrapTransformer` wraps nothing outside a composable body, so this key does not exist.
    val old = "fun label(): String = \"Hi\"\n@Composable\nfun Screen() {\n    Text(\"x\")\n}\n"
    val new = "fun label(): String = \"Yo\"\n@Composable\nfun Screen() {\n    Text(\"x\")\n}\n"
    assertFalse(analyzeRaw(old, new).isLiteralOnly)
  }

  @Test fun literalInsideAMultiLineRemember_rejected() {
    // The single-line `REMEMBER_LIKE_LINE_PATTERN` never saw this; the compiler's depth counter always did.
    val old = ComposableFixtures.wrap("    val s = remember {\n        Holder(padding = 16)\n    }")
    val new = ComposableFixtures.wrap("    val s = remember {\n        Holder(padding = 24)\n    }")
    assertFalse(analyzeRaw(old, new).isLiteralOnly)
  }

  @Test fun literalInsideAnnotationArguments_rejected() {
    // Annotation arguments must stay compile-time constants; the compiler never wraps them.
    val old = "@Preview(widthDp = 320)\n@Composable\nfun ScreenPreview() {\n    Text(\"x\")\n}\n"
    val new = "@Preview(widthDp = 480)\n@Composable\nfun ScreenPreview() {\n    Text(\"x\")\n}\n"
    assertFalse(analyzeRaw(old, new).isLiteralOnly)
  }

  @Test fun anUnbalancedFileFailsClosed() {
    // A file the scanner cannot balance yields no verdict, and guessing is the silent-stale direction.
    assertFalse(analyzeRaw("""@Composable fun S() { Text("a")""", """@Composable fun S() { Text("b")""").isLiteralOnly)
  }

  @Test fun aComposableWithALambdaDefaultStillRidesTheFastPath() {
    // Anti-over-decline: the `{}` default inside the parameter list must not consume the pending body,
    // which would leave the real body unmarked and cost every such composable its fast path.
    val old = "@Composable\nfun Screen(onClick: () -> Unit = {}) {\n    Text(\"Hi\")\n}\n"
    val new = "@Composable\nfun Screen(onClick: () -> Unit = {}) {\n    Text(\"Yo\")\n}\n"
    assertTrue(analyzeRaw(old, new).isLiteralOnly)
  }

  @Test fun anExpressionBodiedComposableStillRidesTheFastPath() {
    val old = "@Composable\nfun Screen() = Text(\"Hi\")\n"
    val new = "@Composable\nfun Screen() = Text(\"Yo\")\n"
    assertTrue(analyzeRaw(old, new).isLiteralOnly)
  }

  @Test fun `a literal inside an effect block is refused without a manifest`() {
    // The compiler leaves an effect's block unwrapped (it runs once per launch), so a key offered from it
    // is a phantom the device counts as applied while the effect keeps running the old block.
    for (call in listOf("LaunchedEffect(Unit)", "DisposableEffect(k)")) {
      val old = ComposableFixtures.wrap("    $call {\n        log(\"v1\")\n    }")
      val new = ComposableFixtures.wrap("    $call {\n        log(\"v2\")\n    }")
      assertFalse(call, analyzeRaw(old, new).isLiteralOnly)
    }
    // Control: the same literal outside the effect rides the fast path.
    assertTrue(analyzeRaw(ComposableFixtures.wrap("    log(\"v1\")"), ComposableFixtures.wrap("    log(\"v2\")")).isLiteralOnly)
  }

  @Test fun `a remember with ARGUMENTS still poisons its trailing lambda`() {
    // `remember(key) { … }`: the arg list closes before the lambda opens, so a naive scanner would re-open
    // the fast path for the block body. The compiler wraps nothing inside the whole call.
    val old = ComposableFixtures.wrap("    val s = remember(k) {\n        Holder(padding = 16)\n    }")
    val new = ComposableFixtures.wrap("    val s = remember(k) {\n        Holder(padding = 24)\n    }")
    assertFalse(analyzeRaw(old, new).isLiteralOnly)
  }

  @Test fun `an EXPLICIT TYPE ARGUMENT does not smuggle a remember past the scan`() {
    // `remember<T> { … }` / `mutableStateOf<T>(…)` / `produceState<T>(…)`: the type-argument list sits
    // between the callee name and its argument list, so an arming test that wants `(`/`{` sees `<`, the
    // call never opens a remember scope, and its interior stays marked patchable. The compiler gates on
    // the resolved callee, which no type argument can hide from, so every key offered from inside such a
    // call is a phantom: reported `applied` by the device and silently stale on screen. The compiler side
    // is pinned in `:interpreter-compiler`'s `RealComposeLiteralWrapParityTest`.
    assertFalse(
      "remember<String> { }",
      analyzeRaw(
        ComposableFixtures.wrap("    val s = remember<String> {\n        Holder(padding = 16)\n    }"),
        ComposableFixtures.wrap("    val s = remember<String> {\n        Holder(padding = 24)\n    }"),
      ).isLiteralOnly,
    )
    assertFalse(
      "mutableStateOf<Int>(…)",
      analyze("""    val s = mutableStateOf<Int>(16)""", """    val s = mutableStateOf<Int>(24)""")
        .isLiteralOnly,
    )
    // …including a nested type argument and a function type, neither of which may end the list early.
    assertFalse(
      "mutableStateMapOf<String, List<Int>>(…) — nested type argument",
      analyze(
        """    val s = mutableStateMapOf<String, List<Int>>("a" to 16)""",
        """    val s = mutableStateMapOf<String, List<Int>>("a" to 24)""",
      ).isLiteralOnly,
    )
    assertFalse(
      "remember<() -> Unit> { } — function type argument",
      analyzeRaw(
        ComposableFixtures.wrap("    val s = remember<() -> Unit> {\n        { pad(16) }\n    }"),
        ComposableFixtures.wrap("    val s = remember<() -> Unit> {\n        { pad(24) }\n    }"),
      ).isLiteralOnly,
    )
  }

  @Test fun `a lone less-than after a remember-like NAME does not invent a remember scope`() {
    // Anti-over-decline for the type-argument skip: `key` is in the remember-like name set, so a plain
    // comparison on a variable called `key` must not arm a remember and swallow the following block,
    // which would cost every such composable its fast path. `typeArgumentEnd` returns null here.
    val old = ComposableFixtures.wrap("    if (key < limit) {\n        Text(\"Hi\")\n    }")
    val new = ComposableFixtures.wrap("    if (key < limit) {\n        Text(\"Yo\")\n    }")
    assertTrue(analyzeRaw(old, new).isLiteralOnly)
  }

  @Test fun `a body-less composable declaration does not donate its scope to the next function`() {
    // An `interface` / `abstract` / `expect` composable has no body to consume the pending header.
    // Without a reset it would donate that pending state to the next plain `fun` at the same depth,
    // marking an ordinary function's body patchable: the over-accept direction.
    val old = "interface Screen {\n  @Composable fun Content()\n  fun helper() { val s = \"Hi\" }\n}\n"
    val new = "interface Screen {\n  @Composable fun Content()\n  fun helper() { val s = \"Yo\" }\n}\n"
    assertFalse(analyzeRaw(old, new).isLiteralOnly)
  }

  @Test fun `an expect composable declaration does not donate its scope either`() {
    val old = "@Composable expect fun A()\nfun label(): String = \"Hi\"\n"
    val new = "@Composable expect fun A()\nfun label(): String = \"Yo\"\n"
    assertFalse(analyzeRaw(old, new).isLiteralOnly)
  }

  @Test fun `a multi-line composable signature still opens its body`() {
    // Anti-over-decline for the reset above: a parameter list broken across lines must not read as a
    // body-less declaration, or every wrapped composable in real code loses its fast path.
    val old = "@Composable\nfun Screen(\n  a: Int,\n  b: Int,\n) {\n    Text(\"Hi\")\n}\n"
    val new = "@Composable\nfun Screen(\n  a: Int,\n  b: Int,\n) {\n    Text(\"Yo\")\n}\n"
    assertTrue(analyzeRaw(old, new).isLiteralOnly)
  }

  @Test fun `a nested block comment cannot leak commented-out code into the scan`() {
    val old = "/* outer /* inner */ still comment */\n@Composable\nfun S() {\n    Text(\"Hi\")\n}\n"
    val new = "/* outer /* inner */ still comment */\n@Composable\nfun S() {\n    Text(\"Yo\")\n}\n"
    assertTrue(analyzeRaw(old, new).isLiteralOnly)
  }

  @Test fun `a char literal inside a string template does not run the scanner away`() {
    val old = ComposableFixtures.wrap("    Text(\"a${'$'}{'${'$'}'}b\")\n    Text(\"Hi\")")
    val new = ComposableFixtures.wrap("    Text(\"a${'$'}{'${'$'}'}b\")\n    Text(\"Yo\")")
    assertTrue(analyzeRaw(old, new).isLiteralOnly)
  }

  @Test fun aComposableAnnotationOnALambdaTypeDoesNotLeakOntoTheNextFunction() {
    // `val x: @Composable () -> Unit` must not mark the following plain `fun` composable: that is the
    // over-accept direction and the one that goes silently stale.
    val old = "val slot: @Composable () -> Unit = { }\nfun label(): String = \"Hi\"\n"
    val new = "val slot: @Composable () -> Unit = { }\nfun label(): String = \"Yo\"\n"
    assertFalse(analyzeRaw(old, new).isLiteralOnly)
  }

  @Test fun hexColorLong_isLiteral_typedLong() {
    // Color(0xFF...) > Int.MAX ⇒ long. Documented: hex must be read before digit (#tokenizer).
    val r = analyze("""    Color(0xFF0000FF)""", """    Color(0xFFFF0000)""")
    assertTrue(r.isLiteralOnly)
    assertEquals("long", r.changes.single().type)
  }

  @Test fun dpMemberAccess_patchesIntLiteral_not_dp() {
    // `320.dp` ⇒ int literal `320` + member access `.dp` (the '.' is not a decimal point).
    val r = analyze("""    padding(320.dp)""", """    padding(240.dp)""")
    assertTrue(r.isLiteralOnly)
    assertEquals("int", r.changes.single().type)
    assertEquals("240", r.changes.single().newValue)
  }

  @Test fun stringTemplateFixedTextChange_isLiteral() {
    // Only the fixed fragment changes; the $variable position is unchanged.
    val r = analyze("""    Text("Count: ${'$'}n!")""", """    Text("Total: ${'$'}n!")""")
    assertTrue(r.isLiteralOnly)
    assertTrue(r.changes.isNotEmpty())
  }

  // ---- Rejects (must fall through to full Gradle reload) ------------------------------------

  @Test fun lineCountChange_isStructural() {
    val r = analyze("""    Text("Hi")""", "    Text(\"Hi\")\n    Spacer()")
    assertFalse(r.isLiteralOnly)
  }

  @Test fun rememberLine_rejected() {
    // Literal inside a remember{} init can't be invalidated by a map patch → must full-reload.
    val r = analyze("""        val s = remember { mutableStateOf(0) }""",
      """        val s = remember { mutableStateOf(1) }""")
    assertFalse(r.isLiteralOnly)
  }

  @Test fun topLevelValInitializer_rejected() {
    // File-scope val baked into <clinit> static final; map patch has no effect → full-reload.
    // Raw (unwrapped) on purpose: the whole point is its file-level position. Doubly enforced:
    // TOP_LEVEL_PROPERTY_PATTERN and the composable-scope model both reject it.
    val r = analyzeRaw("""val PrimaryPadding = 16""", """val PrimaryPadding = 24""")
    assertFalse(r.isLiteralOnly)
  }

  @Test fun indentationChange_isStructural() {
    val r = analyze("""    Text("Hi")""", """      Text("Hi")""")
    assertFalse(r.isLiteralOnly)
  }

  @Test fun identifierWithTrailingDigitChange_rejected() {
    // `text1`→`text2`: identifier-with-digit must read as one token (not ident+int), or the
    // tokenizer sees a phantom int 1→2 literal and pushes a stale patch.
    val r = analyze("""    style = typography.text1""", """    style = typography.text2""")
    assertFalse(r.isLiteralOnly)
  }

  @Test fun identifierCallChange_rejected() {
    val r = analyze("""    onValue(foo())""", """    onValue(bar())""")
    assertFalse(r.isLiteralOnly)
  }

  @Test fun templateVariableRename_rejected() {
    // The $variable itself changed (structure), not just a fixed fragment.
    val r = analyze("""    Text("Hi ${'$'}user")""", """    Text("Hi ${'$'}name")""")
    assertFalse(r.isLiteralOnly)
  }

  @Test fun mixedLiteralAndIdentifierChange_rejected() {
    // A literal and a non-literal token both changed on the line → not literal-only.
    val r = analyze("""    foo(16)""", """    bar(24)""")
    assertFalse(r.isLiteralOnly)
  }

  @Test fun noChange_notLiteralOnly() {
    val r = analyze("""    Text("Hi")""", """    Text("Hi")""")
    assertFalse(r.isLiteralOnly)
    assertTrue(r.changes.isEmpty())
  }

  // ---- literals the compiler provably never wraps --------------------------------------------
  //
  // `LiteralWrapTransformer.visitConst` skips every Boolean, every Char, and Int/Long 0 and 1
  // (`Interpreter.literalBoolean`/`literalChar` are declared but emitted by no compiler pass).
  // `applyLiteralPatch` counts map writes, so a change emitted for one of them would be answered
  // `patched=1`, pass the IDE's `applied >= changes.size` gate, skip the Gradle fallback, and leave
  // the screen stale under a green log. Such literals are a large share of real apps' literal edits.
  //
  // These edits must fall through to the full reload, which is what actually lands them. Nothing that
  // worked is lost: by construction no wrapper exists for these keys, so the fast path never applied
  // them either.

  @Test fun booleanLiteralChange_rejected() {
    // `is Boolean -> return expression` in the wrap pass means no `literalBoolean` wrapper exists
    // anywhere, in any app.
    val r = analyze("""    enabled = true""", """    enabled = false""")
    assertFalse("a boolean is never wrapped — the patch would be a write nobody reads", r.isLiteralOnly)
  }

  @Test fun intZeroCompiledConstant_rejected() {
    // `padding(0.dp)` → `padding(8.dp)`: the compiled constant was Int 0, which the wrap pass skips.
    val r = analyze("""    Modifier.padding(0.dp)""", """    Modifier.padding(8.dp)""")
    assertFalse(r.isLiteralOnly)
  }

  @Test fun intOneCompiledConstant_rejected() {
    val r = analyze("""    border(width = 1.dp)""", """    border(width = 4.dp)""")
    assertFalse(r.isLiteralOnly)
  }

  @Test fun longOneCompiledConstant_rejected() {
    val r = analyze("""    delayMillis = 1L""", """    delayMillis = 250L""")
    assertFalse(r.isLiteralOnly)
  }

  @Test fun hexZeroCompiledConstant_rejected() {
    // `0x00000000` decodes to Int 0: the rule reads the value, not the spelling.
    val r = analyze("""    Color(0x00000000)""", """    Color(0x0000FF00)""")
    assertFalse(r.isLiteralOnly)
  }

  @Test fun intTwoCompiledConstant_stillAccepted() {
    // The positive control that keeps the rule from being "reject every small number". A real app
    // build's javap shows iconst_2 / iconst_3 / iconst_4 in front of `literalInt` sites, and not one
    // iconst_0 / iconst_1: 2 is wrapped, so it must keep the sub-second path.
    val r = analyze("""    Modifier.padding(2.dp)""", """    Modifier.padding(8.dp)""")
    assertTrue(r.isLiteralOnly)
    assertEquals("8", r.changes.single().newValue)
  }

  @Test fun zeroPointZeroDouble_stillAccepted() {
    // `0.0` is a Double, and the compiler's skip is Int/Long-only; a type-blind "is it 0?" rule
    // would wrongly send this to Gradle.
    val r = analyze("""    alpha = 0.0""", """    alpha = 0.6""")
    assertTrue(r.isLiteralOnly)
    assertEquals("double", r.changes.single().type)
  }

  @Test fun zeroFloat_stillAccepted() {
    val r = analyze("""    alpha = 0f""", """    alpha = 0.6f""")
    assertTrue(r.isLiteralOnly)
    assertEquals("float", r.changes.single().type)
  }

  // ---- the rule reads the compiled token, never the edit-in-progress one ----------------------

  @Test fun compiledTwoPatchedToOne_isStillAccepted() {
    // The false-failure guard. After one fast-path patch the diff baseline says `1` while the
    // bytecode still holds the compiled `2`, so a wrapper does exist. Reading the old line here
    // would refuse a literal that is genuinely patchable, i.e. turn a working sub-second reload
    // into a full Gradle build. Reading the compile baseline keeps the rule from refusing what works.
    val r = analyze(compile = """    Box(2.dp)""", old = """    Box(1.dp)""", new = """    Box(5.dp)""")
    assertTrue("the compiled constant was 2, so the wrapper exists and the fast path must stay", r.isLiteralOnly)
    assertEquals("5", r.changes.single().newValue)
  }

  @Test fun theDeviceProbeLine_turnsOnTheCompiledConstantAlone() {
    // A grid card's `Modifier.padding(...)` line: built as `1.dp` the device answers
    // `{ok:true,patched:1}` and the card bounds do not move (the false green); built as `2.dp` the
    // identical frame moves them. Nothing about the edit differs between the two, only the constant
    // kotlinc compiled, so this is the host-side half of that behaviour.
    assertFalse(analyze("""        .padding(1.dp)""", """        .padding(60.dp)""").isLiteralOnly)
    assertTrue(analyze("""        .padding(2.dp)""", """        .padding(60.dp)""").isLiteralOnly)
  }

  @Test fun compiledOnePatchedToSeven_isRejected() {
    // The mirror image: the bytecode holds `1`, so no wrapper was ever emitted no matter what the
    // diff baseline has drifted to.
    val r = analyze(compile = """    Box(1.dp)""", old = """    Box(7.dp)""", new = """    Box(9.dp)""")
    assertFalse(r.isLiteralOnly)
  }

  @Test fun keyIsAnchoredToTheCompileLineNotTheDriftedOldLine() {
    // A second literal on a line whose first literal a previous patch widened (`2` → `200`). The key
    // has to name the offset kotlinc stamped into the wrapper, which is the compile line's.
    val r = analyze(
      compile = """    Row(2.dp, 4.dp)""",
      old = """    Row(200.dp, 4.dp)""",
      new = """    Row(200.dp, 9.dp)""",
    )
    assertTrue(r.isLiteralOnly)
    // `    Row(2.dp, 4.dp)`: the `4` sits at absolute char 14. Mixing the compile line's char offset
    // with the old line's in-line position would produce 16, which points at `p` and names no
    // wrapper at all.
    assertEquals("Foo.kt:41", r.changes.single().key)
  }

  @Test fun aMisalignedCompileLineFallsOpen() {
    // The compile baseline cannot be aligned to the old line (different token grid). Nothing may be
    // refused on a guess, and the key arithmetic falls back to the old line's.
    val r = analyze(
      compile = """    Box(2.dp, 3.dp)""",
      old = """    Box(1.dp)""",
      new = """    Box(5.dp)""",
    )
    assertTrue("an unprovable case must behave exactly as before, never become a refusal", r.isLiteralOnly)
    assertEquals("Foo.kt:35", r.changes.single().key)
  }

  @Test fun stringTemplateKeysAlsoAnchorToTheCompileLine() {
    // A template fragment behind a literal that a previous patch widened (`2` → `200`). The string
    // itself is unchanged, so its fragment offsets are provably the compiled ones and the whole key
    // can be re-anchored.
    val r = analyze(
      compile = """    pad(2, "ab ${'$'}n cd")""",
      old = """    pad(200, "ab ${'$'}n cd")""",
      new = """    pad(200, "ab ${'$'}n ef")""",
    )
    assertTrue(r.isLiteralOnly)
    // compile line: indent 4, the string token opens at 7 (content at 8), and the ` cd` fragment
    // starts 5 chars into the content ⇒ 4 + 7 + 6 = 17. Old-line arithmetic would produce 19.
    assertEquals("Foo.kt:44", r.changes.single().key)
  }

  @Test fun aStringThatItselfDriftedKeepsTheOldArithmetic() {
    // Residual, stated rather than hidden: when a previous patch changed a fragment's length inside
    // the same string, the fragment offset measured on the old line no longer maps onto the compiled
    // string. There is no provable anchor, so the key keeps the old-line arithmetic rather than
    // becoming a different guess.
    val r = analyze(
      compile = """    Text("ab ${'$'}n cd")""",
      old = """    Text("abXX ${'$'}n cd")""",
      new = """    Text("abXX ${'$'}n ef")""",
    )
    assertTrue(r.isLiteralOnly)
    // 17 is the old-line arithmetic. (The offset kotlinc actually stamped is 15; closing that gap
    // needs the compiled string's own fragment split, which is deliberately not guessed at here.)
    assertEquals("Foo.kt:44", r.changes.single().key)
  }

  // ---- the `remember`-scope half: the build-time key manifest -------------------------------
  //
  // `LiteralWrapTransformer` runs post-Compose and skips every literal under a
  // `remember`/`Composer.cache` call, i.e. inside whatever lambdas the Compose compiler chose to
  // memoize. That is not a source property, so `REMEMBER_LIKE_LINE_PATTERN` (line-local) catches
  // only the declaring line; every other line of the lambda still reaches the key site and is sent
  // as a literal patch that names no wrapper. `knownKeys` is the compiler writing that decision
  // down. These drive the seam directly, with the manifest lookup itself covered by
  // `LiteralKeyManifestReaderTest`.

  /**
   * Wraps its fixtures, like [analyze]: a literal outside any `@Composable` is exactly what the scope
   * gate exists to refuse, and a bare fragment has no composable at all. In production the analyzer
   * is only ever handed a whole file. Wrapping shifts every key by the wrapper's 27-char prefix
   * (`@Composable\nfun Screen() {\n`).
   */
  private fun analyzeKnown(
    compile: String,
    old: String,
    new: String,
    knownKeys: Set<String>?,
    path: String = "/proj/app/src/Foo.kt",
  ) = LiteralDiffAnalyzer.analyzeFileDiff(
    path,
    ComposableFixtures.wrap(old),
    ComposableFixtures.wrap(new),
    ComposableFixtures.wrap(compile),
    knownKeys,
  )

  @Test fun noManifest_behavesExactlyAsBefore() {
    // The fail-open contract. Everything below this line only matters because this is the default.
    // Both sides use a wrapping helper so the equality compares one coordinate space, which is also
    // what production does: the analyzer is only ever handed a whole file.
    val without = analyze("""    Box(2.dp)""", """    Box(5.dp)""")
    val withNull = analyzeKnown("""    Box(2.dp)""", """    Box(2.dp)""", """    Box(5.dp)""", null)
    assertTrue(withNull.isLiteralOnly)
    assertEquals(without.changes, withNull.changes)
  }

  @Test fun aKeyTheManifestNAMES_staysOnTheFastPath() {
    // Positive control: the gate must not simply refuse everything.
    val r = analyzeKnown("""    Box(2.dp)""", """    Box(2.dp)""", """    Box(5.dp)""", setOf("Foo.kt:35"))
    assertTrue(r.isLiteralOnly)
    assertEquals("Foo.kt:35", r.changes.single().key)
  }

  @Test fun THE_POINT_aLiteralInsideAMemoizedLambdaIsRefused() {
    // The device shape: a `.dp` on a line inside `Canvas { … }` / `remember { … }`. The line itself
    // carries no remember-like token, so the scan alone would accept it and push it, and a device that
    // counts map writes would answer `patched:1` while the screen never moves. The manifest says the
    // compiler wrapped `Foo.kt:126` in this file and nothing else, so `Foo.kt:35` provably names no wrapper.
    val r = analyzeKnown("""    Box(2.dp)""", """    Box(2.dp)""", """    Box(5.dp)""", setOf("Foo.kt:126"))
    assertFalse("a key naming no wrapper must fall through to the full reload", r.isLiteralOnly)
  }

  @Test fun anEmptyManifestIsAPROOF_notAnUnknown() {
    // A file the compiler visited and wrapped nothing in. `emptySet()` must refuse; only `null`
    // means "unknown". Conflating the two would make the whole artifact unable to state its
    // strongest fact.
    val r = analyzeKnown("""    Box(2.dp)""", """    Box(2.dp)""", """    Box(5.dp)""", emptySet())
    assertFalse(r.isLiteralOnly)
  }

  @Test fun oneUnknownKeyRefusesTheWHOLE_save() {
    // All-or-nothing, like every other rule here: a partially-applicable fast path would leave the
    // screen half-updated with a green log, which is the defect this gate exists for.
    val r = analyzeKnown(
      compile = """    Row(2.dp, 4.dp)""",
      old = """    Row(2.dp, 4.dp)""",
      new = """    Row(3.dp, 9.dp)""",
      knownKeys = setOf("Foo.kt:35"), // names the first literal only
    )
    assertFalse(r.isLiteralOnly)
  }

  @Test fun theDriftedTemplateResidualNowFallsThroughInsteadOfMissing() {
    // `aStringThatItselfDriftedKeepsTheOldArithmetic` documents a key the analyzer cannot anchor:
    // it emits `Foo.kt:44` where kotlinc stamped `Foo.kt:42`. That push could never have landed.
    // With the manifest present it stops being a silent no-op and becomes a full reload.
    val r = analyzeKnown(
      compile = """    Text("ab ${'$'}n cd")""",
      old = """    Text("abXX ${'$'}n cd")""",
      new = """    Text("abXX ${'$'}n ef")""",
      knownKeys = setOf("Foo.kt:37", "Foo.kt:42"),
    )
    assertFalse(r.isLiteralOnly)
  }

  // ---- the manifest outranks the scan --------------------------------------------------------

  @Test fun theSetContentShape_theManifestAdmitsWhatTheScanCannot() {
    // `RealComposeLiteralWrapParityTest` measures both halves against the real Compose plugin and
    // pins two shapes the compiler wraps and the scanner refuses:
    //   - a composable lambda inside a plain fun, i.e. every `MainActivity.setContent { }`
    //   - a composable default parameter value
    // A scanner cannot admit the first: `setContent` is an ordinary function name, and whether its
    // trailing lambda is `@Composable` lives in the resolved signature, which no char walk reaches.
    // So it must refuse the shape, and a refusal ANDed on top of the manifest would win: every literal
    // edit inside a `setContent { }` would pay a full reload it does not owe.
    val compile = "fun main() {\n  setContent {\n    Text(\"hi\")\n  }\n}\n"
    val new = compile.replace("\"hi\"", "\"yo\"")
    val offset = compile.indexOf("\"hi\"")

    // 1. The scan refuses the offset, and is right to on its own evidence.
    assertFalse(
      "fixture no longer exercises the seam: the scan now admits this offset by itself",
      LiteralPatchRules.scan(compile)!!.isPatchable(offset),
    )

    // 2. With no manifest that refusal stands, and must: nothing else can vouch for the wrapper.
    //    Slower than necessary, never wrong.
    assertFalse(
      "with no manifest the scan is the only evidence and must fail closed",
      LiteralDiffAnalyzer.analyzeFileDiff(PATH, compile, new, compile, null).isLiteralOnly,
    )

    // 3. The manifest names the key, so the compiler has already answered. The manifest decides.
    val r = LiteralDiffAnalyzer.analyzeFileDiff(PATH, compile, new, compile, setOf("Foo.kt:$offset"))
    assertTrue("the manifest names a wrapper at this key; refusing it is a needless full reload", r.isLiteralOnly)
    assertEquals("Foo.kt:$offset", r.changes.single().key)
  }

  @Test fun theManifestOutrankingTheScanDoesNotOPEN_theSilentStaleDirection() {
    // The precedence flip must not become "trust anything". A key the manifest does not name is
    // still refused, including one the scan happily admits, which is the phantom-key shape that
    // makes the device answer `patched:1` over an unchanged screen.
    val compile = ComposableFixtures.wrap("""    Box(2.dp)""")
    val new = ComposableFixtures.wrap("""    Box(5.dp)""")
    val offset = compile.indexOf("2.dp")
    assertTrue("fixture no longer exercises the seam", LiteralPatchRules.scan(compile)!!.isPatchable(offset))
    assertFalse(
      LiteralDiffAnalyzer.analyzeFileDiff(PATH, compile, new, compile, setOf("Foo.kt:99999")).isLiteralOnly,
    )
  }

  @Test fun aTopLevelValRidesTheFastPathWhenTheManifestNamesIt() {
    // A top-level colour token edited on every save. Two gates had to move for this to land:
    // `TOP_LEVEL_PROPERTY_PATTERN` steps aside when a manifest can answer per-key, and the
    // manifest outranks the scan (which cannot type-check a file-scope initialiser).
    //
    // What makes it safe is on the compiler side, not here: `LiteralWrapTransformer` rewrites every
    // read of such a property (the declaring file's `getstatic`, other files' getter calls, and the
    // getter's own body for a separately compiled module) and refuses the property outright when a
    // field initialiser reads it, since that value really is frozen in `<clinit>`. A property it
    // refused has no key, so the per-key gate below refuses the edit and the full reload lands it.
    val compile = "val Accent = Color(0xFF6650A4)\n" + ComposableFixtures.wrap("""    Surface(Accent) { }""")
    val new = compile.replace("0xFF6650A4", "0xFF00FF00")
    val offset = compile.indexOf("0xFF6650A4")

    val r = LiteralDiffAnalyzer.analyzeFileDiff(PATH, compile, new, compile, setOf("Foo.kt:$offset"))
    assertTrue("the manifest names a wrapper for this token; it must ride the fast path", r.isLiteralOnly)
    assertEquals("Foo.kt:$offset", r.changes.single().key)
  }

  @Test fun aTopLevelValIsStillRefusedWithNoManifestToAnswer() {
    // Nothing else can decide it. The line-local regex cannot tell a patchable colour token from a
    // `var`, a delegate, or a token some other initialiser froze: that needs resolved types and
    // whole-module visibility. With no manifest the unconditional refusal is still the only
    // safe answer: one full reload, never a stale.
    val compile = "val Accent = Color(0xFF6650A4)\n" + ComposableFixtures.wrap("""    Surface(Accent) { }""")
    val new = compile.replace("0xFF6650A4", "0xFF00FF00")
    assertFalse(
      LiteralDiffAnalyzer.analyzeFileDiff(PATH, compile, new, compile, null).isLiteralOnly,
    )
  }

  @Test fun aTopLevelVarIsRefusedEvenWhenTheManifestIsPresent() {
    // The narrowing must not become "top-level lines are fine now". The compiler never wraps a `var`
    // (`LiteralWrapTransformer` refuses `isVar`), so no manifest names it, and the per-key gate is
    // what refuses the edit once the line-level one has stepped aside.
    val compile = "var Accent = 4283\n" + ComposableFixtures.wrap("""    Surface(Accent) { }""")
    val new = compile.replace("4283", "4284")
    assertFalse(
      LiteralDiffAnalyzer.analyzeFileDiff(PATH, compile, new, compile, emptySet()).isLiteralOnly,
    )
  }

  // ---- the decline reason -------------------------------------------------------------------

  /**
   * **The three-way split of the masking reason, one arm each.**
   *
   * `line-count-changed` is the first decline in the function, ahead of any literal analysis, so
   * whatever it reports hides every other reason. As one code it would make the decline histogram
   * useless: adding a whole composable and adding a blank line would come back identical. Splitting
   * it on the code lines is only worth anything if the three cases actually come out different, so
   * all three are pinned here.
   */
  @Test fun `a blank line alone is cosmetic, not a structural decline`() {
    val r = analyze("""    Text("Hello")""", "\n    Text(\"Hello\")")
    assertFalse(r.isLiteralOnly)
    assertEquals("line-count-cosmetic", r.declineReason)
  }

  @Test fun `a literal change beside an added COMMENT keeps the code lines aligned`() {
    // The population a diff-based alignment would win: the code lines still correspond one-to-one, and
    // only the index-based diff stops this from riding the socket.
    val r = analyze("""    Text("Hello")""", "    // a note\n    Text(\"World\")")
    assertFalse(r.isLiteralOnly)
    assertEquals("line-count-changed-aligned", r.declineReason)
  }

  @Test fun `an added CODE line is the structural case and keeps the plain reason`() {
    val r = analyze("""    Text("Hello")""", "    Text(\"Hello\")\n    Text(\"Extra\")")
    assertFalse(r.isLiteralOnly)
    assertEquals("line-count-changed", r.declineReason)
  }

  /**
   * **The observable must discriminate, or it is a constant wearing a field's clothes.**
   *
   * A reason is only worth anything if two different declines say two different things, and an
   * accept says nothing at all. One arm each.
   */
  @Test fun aStructuralEditDeclinesWithItsOwnReason() {
    val r = analyze("""    Text("Hello")""", "    Text(\"Hello\")\n    Text(\"Extra\")")
    assertFalse(r.isLiteralOnly)
    assertEquals("line-count-changed", r.declineReason)
  }

  @Test fun aNonLiteralEditOnOneLineDeclinesWithADIFFERENTReason() {
    // Compared against the other decline's own reason, not against a literal string: an inequality
    // with `"line-count-changed"` would survive collapsing every reason to one constant.
    val structural = analyze("""    Text("Hello")""", "    Text(\"Hello\")\n    Text(\"Extra\")")
    val nonLiteral = analyze("""    Text("Hello")""", """    Label("Hello")""")
    assertFalse(nonLiteral.isLiteralOnly)
    assertNotNull("every decline carries a reason", nonLiteral.declineReason)
    assertNotEquals(
      "two different declines must not collapse to one code, or the histogram says nothing",
      structural.declineReason,
      nonLiteral.declineReason,
    )
  }

  @Test fun `a save that changes no code at all is named, and a REAL edit still is not`() {
    // A comment-only edit at an unchanged line count must not report `non-literal-line-change`,
    // indistinguishable from an identifier change: every such save would pay a full leg for an edit
    // the compiler cannot see.
    val commentOnly = analyze("""    Text("A") // old note""", """    Text("A") // new note""")
    assertEquals("no-code-change", commentOnly.declineReason)
    // Not a blank-line case: adding a line changes the count, which the branch above already names
    // `line-count-cosmetic`. This code is only for the population nothing named, where the count is
    // unchanged.
    val reindented = analyze("""    Text("A")""", """        Text("A")""")
    assertEquals("no-code-change", reindented.declineReason)

    // The control, and the whole safety argument: a change inside a string is real code, and
    // must never be declared null. The stripper blanks string interiors with a fixed-length
    // placeholder precisely so an interior edit still registers as a change rather than vanishing.
    val stringEdited = analyze("""    Text("A")""", """    Text("B")""")
    assertNotEquals("no-code-change", stringEdited.declineReason)
    assertTrue("a literal edit must still be ACCEPTED, not swallowed", stringEdited.isLiteralOnly)
  }

  @Test fun `a comment marker inside a raw string is code, not a comment`() {
    // Why this cannot use `codeLines`' regex: that one drops any line whose trimmed form starts
    // with `//`, which inside a raw string is live content, and wrongly calling it a comment
    // declares a real edit null, so the save never lands and the user is told nothing. A lexer that
    // walks the string is the only thing that gets this right.
    val old = "    val doc = \"\"\"\n// keep\n\"\"\""
    val new = "    val doc = \"\"\"\n// KEEP\n\"\"\""
    val r = analyze(old, new)
    assertNotEquals(
      "an edit inside a raw string must never be reported as changing no code",
      "no-code-change",
      r.declineReason,
    )
  }

  @Test fun tenMechanismsMustNotCollapseIntoOneDeclineCode() {
    // No `return null` inside `extractLiteralChanges` and `findLiteralDiffs` may reach the caller as
    // the single code `non-literal-line-change`: ten mechanisms in one bucket would leave the decline
    // histogram nearly half unreadable.
    //
    // Set equality on the codes, not membership: a shape that quietly falls out of scope would make a
    // membership assertion vacuous with nothing turning red.
    val shapes = linkedMapOf(
      "token-count-differs" to (
        """    Text(text = t)""" to """    Text(text = t, maxLines = 1)"""
        ),
      "non-literal-token-changed" to (
        """    Text("Hello")""" to """    Label("Hello")"""
        ),
      "remember-like-line" to (
        """    val n = remember { mutableStateOf(1) }""" to """    val n = remember { mutableStateOf(2) }"""
        ),
    )
    val got = shapes.mapValues { (_, pair) -> analyze(pair.first, pair.second).declineReason }
    got.forEach { (expected, actual) -> assertEquals("shape declined with the wrong code", expected, actual) }
    assertEquals(
      "every mechanism must name itself, or the histogram cannot rank what to fix",
      shapes.keys.toSet(),
      got.values.toSet(),
    )
  }

  @Test fun anACCEPTEDEditCarriesNoReasonAtAll() {
    val r = analyze("""    Text("Hello")""", """    Text("World")""")
    assertTrue(r.isLiteralOnly)
    assertNull("a reason on an accept would poison every histogram built from these", r.declineReason)
  }

  private companion object {
    const val PATH = "/proj/app/src/Foo.kt"
  }

  // ---- the decline reasons the histogram is keyed on ------------------------------------------

  /**
   * **The histogram is keyed on these strings, so each one is pinned.**
   *
   * Every decline has a short code so the literal path's refusals can be counted. A bucket nobody
   * asserts can be renamed, merged into its neighbour, or quietly stop being emitted, and the
   * histogram would still look plausible: it would simply describe a different partition of the
   * same saves.
   *
   * The reasons are split across three entry points: this one, which is pure and unit-reachable,
   * `analyze(changedFiles, project)` which needs an IntelliJ VFS, and `analyzeResourceXmlDiff` which
   * it dispatches to. This one is pinned here and the resource-XML codes further below.
   */
  @Test fun `an edit with no literal in it declines as non-literal-token-changed`() {
    // This shape reports its specific code; the generic `non-literal-line-change` remains only as
    // the fallback for a decline site that names nothing.
    val r = analyze("""    Text("A")""", """    Label("A")""")
    assertFalse(r.isLiteralOnly)
    assertEquals("non-literal-token-changed", r.declineReason)
  }

  @Test fun `an edit that changes nothing at all declines as no-literal-change`() {
    val r = analyze("""    Text("A")""", """    Text("A")""")
    assertFalse(r.isLiteralOnly)
    assertEquals("no-literal-change", r.declineReason)
  }

  /**
   * **Set equality on the reasons this function can emit, read out of the source.**
   *
   * Membership would let a new decline site appear with an unpinned code and change the histogram's
   * partition silently. The frozen set below is the oracle; the source is the subject.
   *
   * Scope: this covers only `analyzeFileDiff`. The reasons owned by `analyze(...)` need a real
   * `Project` and VFS and are not covered here; the resource-XML codes are pinned below.
   */
  @Test fun `the pure entry point's decline codes are exactly these, as a SET`() {
    fun repoFile(rel: String): java.io.File {
      var d: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
      while (d != null) { val f = java.io.File(d, rel); if (f.isFile) return f; d = d.parentFile }
      error("not found: $rel")
    }
    val src = repoFile("plugin/src/main/kotlin/com/skydoves/compose/hotswan/analyzer/LiteralDiffAnalyzer.kt")
      .readText()
    val body = src.substring(src.indexOf("fun analyzeFileDiff("))
    // Two emission forms: `declineReason = "..."` and the `onDecline("...")` callback. A scanner that
    // knew only the first would go blind to every code emitted through the second while the frozen
    // set stayed green.
    //
    // The `onDecline` arm walks to the matching paren rather than regexing the call, because two of
    // the codes are chosen by an `if` inside the argument list and a line-anchored pattern misses the
    // branch that shares a line with its condition.
    fun codesInOnDeclineCalls(text: String): List<String> = buildList {
      var from = 0
      while (true) {
        val at = text.indexOf("onDecline(", from)
        if (at < 0) break
        var i = at + "onDecline(".length
        var depth = 1
        while (i < text.length && depth > 0) {
          when (text[i]) { '(' -> depth++; ')' -> depth-- }
          i++
        }
        addAll(Regex(""""([a-z0-9]+(?:-[a-z0-9]+)+)"""").findAll(text.substring(at, i)).map { it.groupValues[1] })
        from = i
      }
    }
    val found = (
      Regex("""declineReason = "([a-z0-9-]+)"""").findAll(body).map { it.groupValues[1] } +
        Regex("""-> "(line-count-[a-z-]+)"""").findAll(body).map { it.groupValues[1] } +
        codesInOnDeclineCalls(src) +
        // The fallback for a decline site that names nothing: still reachable, so still in the partition.
        Regex("""\?: "(non-literal-line-change)"""").findAll(body).map { it.groupValues[1] }
      ).toSortedSet()
    assertEquals(
      "a decline code was added, renamed or removed in analyzeFileDiff. Row 14's histogram is keyed " +
        "on these strings, so update the frozen set AND whatever reads the histogram, together.",
      sortedSetOf(
        "line-count-changed", "line-count-changed-aligned", "line-count-cosmetic",
        "no-literal-change", "no-patchable-offsets", "non-literal-line-change",
        // Split out of `non-literal-line-change`, which covered ten separate mechanisms. It survives
        // as the fallback for a site that names nothing.
        "compiler-never-wraps-flag", "compiler-never-wraps-trivial-int", "key-not-in-manifest",
        "literal-type-changed", "non-literal-token-changed", "offset-not-patchable",
        "remember-like-line", "template-structure-changed", "token-count-differs",
        "top-level-property-no-manifest",
        // The population nothing named: an edit the compiler cannot see, at an unchanged line count.
        "no-code-change",
      ),
      found,
    )
  }


  // ---- the resource-XML decline codes (five of nine) --------------------------------------------

  private fun xml(body: String) = "<resources>\n$body\n</resources>\n"
  private fun xmlDiff(old: String, new: String, path: String = "/proj/app/src/res/values/dims.xml") =
    LiteralDiffAnalyzer.analyzeResourceXmlDiff(path, old, new)

  /**
   * Control, and it comes first on purpose. Every decline below is only meaningful if this path can
   * accept; otherwise the five assertions would pass on a function that refuses everything.
   */
  @Test fun `CONTROL — a parseable dimen change is accepted as a literal`() {
    val r = xmlDiff(xml("""<dimen name="a">1dp</dimen>"""), xml("""<dimen name="a">2dp</dimen>"""))
    assertTrue("the XML path must be able to say yes, or the declines below prove nothing", r.isLiteralOnly)
    assertNull(r.declineReason)
  }

  @Test fun `a drawable path declines as drawable-resource`() {
    val r = xmlDiff("<vector/>", "<vector><path/></vector>", "/proj/app/src/res/drawable-v24/ic.xml")
    assertFalse(r.isLiteralOnly)
    assertEquals("drawable-resource", r.declineReason)
  }

  @Test fun `an added resource entry declines as resource-set-changed`() {
    val r = xmlDiff(
      xml("""<dimen name="a">1dp</dimen>"""),
      xml("""<dimen name="a">1dp</dimen>\n<dimen name="b">2dp</dimen>"""),
    )
    assertFalse(r.isLiteralOnly)
    assertEquals("resource-set-changed", r.declineReason)
  }

  @Test fun `an unparseable color declines as color-unparseable`() {
    val r = xmlDiff(xml("""<color name="a">#ffffff</color>"""), xml("""<color name="a">puce</color>"""))
    assertFalse(r.isLiteralOnly)
    assertEquals("color-unparseable", r.declineReason)
  }

  @Test fun `an unparseable dimen declines as dimen-unparseable`() {
    val r = xmlDiff(xml("""<dimen name="a">1dp</dimen>"""), xml("""<dimen name="a">wide</dimen>"""))
    assertFalse(r.isLiteralOnly)
    assertEquals("dimen-unparseable", r.declineReason)
  }

  @Test fun `an XML edit that moves no value declines as no-literal-change-xml`() {
    val r = xmlDiff(xml("""<dimen name="a">1dp</dimen>"""), xml("""<dimen name="a">1dp</dimen>   """))
    assertFalse(r.isLiteralOnly)
    assertEquals("no-literal-change-xml", r.declineReason)
  }

  /** The same set-equality guard, for the XML function's own codes. See the pure one for why SET. */
  @Test fun `the resource-XML decline codes are exactly these, as a SET`() {
    fun repoFile(rel: String): java.io.File {
      var d: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
      while (d != null) { val f = java.io.File(d, rel); if (f.isFile) return f; d = d.parentFile }
      error("not found: $rel")
    }
    val src = repoFile("plugin/src/main/kotlin/com/skydoves/compose/hotswan/analyzer/LiteralDiffAnalyzer.kt")
      .readText()
    val from = src.indexOf("fun analyzeResourceXmlDiff(")
    val body = src.substring(from, src.indexOf("\n  fun ", from).takeIf { it > from } ?: src.length)
    val found = Regex("""declineReason = "([a-z0-9-]+)"""").findAll(body)
      .map { it.groupValues[1] }.toSortedSet()
    assertEquals(
      "a decline code moved in analyzeResourceXmlDiff; row 14's histogram is keyed on these strings",
      sortedSetOf(
        "color-unparseable", "dimen-unparseable", "drawable-resource",
        "no-literal-change-xml", "resource-set-changed",
      ),
      found,
    )
  }

}
